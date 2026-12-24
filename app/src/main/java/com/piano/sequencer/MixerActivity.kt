package com.piano.sequencer

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Bundle
import android.os.IBinder
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import com.piano.sequencer.service.PlaybackService
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

/**
 * Audio Mixer screen: one shared master plus the sections the sequencer
 * actually defines — the Main instruments group and one group per loaded
 * MIDI file — each with its own group fader, mute, and a fader for every
 * channel the file uses.
 *
 * Section model (MixerSections): groups are no longer a static row of eight.
 * A file owns its 16-channel engine group exclusively (channelBase/16 — the
 * engine maps channels to groups by /16), so one card = one engine group =
 * one file set, titled with the file's own name. Channels the file does not
 * use are hidden, and their stored settings are purged (MixerPreferences.
 * purgeUnused) at every recompute, so a recycled channel base never inherits
 * a previous file's mix. The Main section shows channels that sequencer
 * cells route onto it, plus ones the user picked (persisted in "mixer_ui");
 * ✕ hides a channel and keeps its settings, a picker brings unused Main
 * channels back, and a file section's hidden-used channels return through
 * "Show hidden" after a reload (import/delete re-runs the purge too, see
 * SequencerActivity.refreshMixerAfterCellChange).
 *
 * Rendering discipline (learned the hard way on-device, 24.12): the two cuts
 * that blanked the whole screen shared one pattern — a TextView given
 * LayoutParams(0, wrap, weight) inside a horizontal row measured before the
 * row width was known. Such a TextView lays its text out one word per line at
 * width zero: the row inflates to hundreds of px and the text never paints.
 * The master card of both builds used the plain shapes and always rendered.
 * So this screen uses ONLY the shapes proven on the owner's phone in the
 * first release (164b1e4): full-width heading TextViews, rows of
 * caption(wrap) + SeekBar(weight) + value(wrap), and rows of
 * readout(TextView, weight) + buttons(wrap). No weighted TextView label,
 * no custom-View meter.
 *
 * Meters are dBFS readouts polled from the engine at 500 ms; the engine
 * peak-holds them with a fixed release, so the numbers fall back on their
 * own. JNI calls run on the screen's worker thread per AGENTS.md; the UI
 * thread only paints worker-published snapshots. Everything at unity/muted-
 * off keeps the original signal path bit-identical (engine bypass).
 */
class MixerActivity : AppCompatActivity() {

    private companion object {
        const val TAG_MASTER = 0
        const val TAG_GROUP_BASE = 1000      // group g → 1000+g
        const val TAG_CHANNEL_BASE = 10000   // channel ch → 10000+ch
    }

    private val prefs by lazy { getSharedPreferences("piano_prefs", Context.MODE_PRIVATE) }
    private val uiPrefs by lazy { getSharedPreferences("mixer_ui", Context.MODE_PRIVATE) }
    private val executor: ScheduledExecutorService =
        Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "MixerScreen").apply { isDaemon = true } }

    @Volatile private var service: PlaybackService? = null
    @Volatile private var observing = false
    private var meterPoll: ScheduledFuture<*>? = null

    // UI state
    private val expandedGroups = HashSet<Int>()
    private val picked = HashSet<Int>()      // user-shown Main channels beyond policy
    private val hidden = HashSet<Int>()      // user-hidden channels (settings kept)
    private var sections: List<MixerSection> = emptyList()

    // Latest engine observations (worker writes; UI reads inside runOnUiThread)
    private val chPeak = FloatArray(MixerPreferences.CHANNEL_COUNT)
    private val grpPeak = FloatArray(MixerPreferences.GROUP_COUNT)
    @Volatile private var masterPeak = 0f

    // View registries keyed by TAG_* above; rebuilt on every structural change.
    private val meterLabels = HashMap<Int, TextView>()
    private val muteButtons = HashMap<Int, Button>()
    private val levelLabels = HashMap<Int, TextView>()

    // Master card views
    private lateinit var masterMeter: TextView
    private lateinit var masterMuteBtn: Button
    private lateinit var masterLevelLabel: TextView

    // SoundFont context for channel labels, filled on the worker thread
    private val presetNames = HashMap<Long, String>()
    private val programs = IntArray(MixerPreferences.CHANNEL_COUNT) { -1 }
    @Volatile private var presetsLoaded = false

    private lateinit var content: LinearLayout
    private lateinit var statusText: TextView

    private val serviceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder) {
            if (isFinishing || isDestroyed) return
            service = (binder as PlaybackService.PlaybackBinder).getService()
            executor.execute {
                service?.let { MixerPreferences.sanitize(prefs) }
                rebuildSections(purge = true, applyAll = true)
            }
        }
        override fun onServiceDisconnected(name: ComponentName?) { service = null }
    }

    private fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setSupportActionBar(findViewById(R.id.toolbar))
        supportActionBar?.apply {
            setDisplayHomeAsUpEnabled(true)
            setDisplayShowHomeEnabled(true)
        }
        expandedGroups.add(0)  // the Main group starts open
        uiPrefs.getStringSet("picked", emptySet())?.forEach { it.toIntOrNull()?.let(picked::add) }
        uiPrefs.getStringSet("hidden", emptySet())?.forEach { it.toIntOrNull()?.let(hidden::add) }

        val scroll = android.widget.ScrollView(this)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(8), dp(8), dp(8), dp(32))
        }
        statusText = TextView(this).apply {
            text = getString(R.string.mixer_hint)
            textSize = 13f
            setTextColor(getColor(R.color.ui_muted))
        }
        root.addView(statusText)

        // ── Master card: the shape every card below copies ──
        val masterRows = ArrayList<View>()
        masterRows.add(heading(getString(R.string.mixer_master)))
        masterLevelLabel = levelLabel(MixerPreferences.readMasterLevel(prefs))
        masterRows.add(levelRow(
            getString(R.string.mixer_master),
            read = { MixerPreferences.readMasterLevel(prefs) },
            write = { v -> MixerPreferences.saveMasterLevel(prefs, v); service?.setMixerMasterLevel(v) },
            max = 1000, labelView = masterLevelLabel))
        masterMeter = meterLabel()
        masterMuteBtn = muteButton(TAG_MASTER)
        masterRows.add(readoutAndMute(masterMeter, masterMuteBtn))
        root.addView(card(masterRows))

        // ── Sections the sequencer defines ──
        root.addView(sectionHeading(getString(R.string.mixer_groups)))
        content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(-1, -2)
        }
        root.addView(content)
        root.addView(Button(this).apply {
            text = getString(R.string.mixer_reset)
            isAllCaps = false
            textSize = 13f
            setOnClickListener { resetAllToUnity() }
        }, LinearLayout.LayoutParams(-2, -2).apply { topMargin = dp(8); gravity = Gravity.END })

        scroll.addView(root)
        setContentView(scroll)
        buildRows()

        Intent(this, PlaybackService::class.java).also { intent ->
            bindService(intent, serviceConnection, Context.BIND_AUTO_CREATE)
        }
    }

    override fun onResume() {
        super.onResume()
        // Cells can be added/removed/reimported while this screen is only paused;
        // the purge re-check belongs to the same place the sections are computed.
        executor.execute { rebuildSections(purge = true, applyAll = false) }
    }

    // ── Section model (worker thread; UI only paints the published list) ──

    /** Compute sections, optionally purge unused stored levels, publish, rebuild. */
    private fun rebuildSections(purge: Boolean, applyAll: Boolean) {
        val svc = service
        val next = try {
            val s = MixerSections.active(this@MixerActivity, getString(R.string.mixer_main_section))
            if (purge) {
                val keepChannels = MixerSections.keepChannels(s, picked)
                val keepGroups = MixerSections.keepGroups(s)
                if (MixerPreferences.purgeUnused(prefs, keepChannels, keepGroups)) {
                    svc?.let { MixerPreferences.applyAll(prefs, it) }
                }
            }
            if (applyAll) svc?.let { MixerPreferences.applyAll(prefs, it) }
            s
        } catch (t: Throwable) {
            AppLogger.warn("MixerActivity", "Sections unavailable: ${t.javaClass.simpleName}")
            emptyList()
        }
        runOnUiThread {
            if (isFinishing || isDestroyed) return@runOnUiThread
            sections = next
            buildRows()
            syncFromEngine()
        }
        refreshPresetNames()
    }

    private fun persistUiSets() {
        uiPrefs.edit()
            .putStringSet("picked", picked.map { it.toString() }.toSet())
            .putStringSet("hidden", hidden.map { it.toString() }.toSet())
            .apply()
    }

    /** Channels to paint for a section right now: policy ∪ picked, minus user-hidden. */
    private fun visibleChannels(s: MixerSection): Set<Int> {
        val base = HashSet(MixerSections.displayChannels(s, picked))
        base.removeAll(hidden)
        return base
    }

    // ── Row model ──

    /** Rebuild the section tree from the published sections (keeps master card). */
    private fun buildRows() {
        content.removeAllViews()
        meterLabels.clear(); muteButtons.clear(); levelLabels.clear()
        for (s in sections) content.addView(card(sectionRows(s)))
        paintAll()
    }

    private fun sectionRows(s: MixerSection): List<View> {
        val expanded = expandedGroups.contains(s.group)
        val rows = ArrayList<View>()

        val header = heading((if (expanded) "\u25BE " else "\u25B8 ") + sectionTitle(s))
        header.setOnClickListener {
            toggle(expandedGroups, s.group)
            buildRows()
        }
        rows.add(header)

        if (!expanded) return rows

        // Group's own fader + readout/mute (same shapes as the master card).
        val grpPct = levelLabel(MixerPreferences.readGroupLevel(prefs, s.group))
        levelLabels[TAG_GROUP_BASE + s.group] = grpPct
        rows.add(levelRow(
            getString(R.string.mixer_group_fader_caption),
            read = { MixerPreferences.readGroupLevel(prefs, s.group) },
            write = { v -> MixerPreferences.saveGroupLevel(prefs, s.group, v); service?.setMixerGroupLevel(s.group, v) },
            max = 1500, labelView = grpPct))
        val grpMeter = meterLabel()
        val grpMute = muteButton(TAG_GROUP_BASE + s.group)
        meterLabels[TAG_GROUP_BASE + s.group] = grpMeter
        muteButtons[TAG_GROUP_BASE + s.group] = grpMute
        rows.add(readoutAndMute(grpMeter, grpMute))

        val visible = visibleChannels(s)
        for (ch in s.fullRange) if (visible.contains(ch)) rows.addAll(channelRows(s, ch))

        val hiddenUsed = s.used.count { hidden.contains(it) }
        if (hiddenUsed > 0) rows.add(Button(this).apply {
            text = getString(R.string.mixer_show_hidden, hiddenUsed)
            isAllCaps = false
            textSize = 12f
            minWidth = 0; minHeight = 0
            setPadding(dp(10), dp(6), dp(10), dp(6))
            setOnClickListener {
                s.used.forEach { hidden.remove(it) }
                persistUiSets()
                buildRows()
            }
        })
        if (!s.fileSet && s.fullRange.any { !visible.contains(it) }) rows.add(addChannelButton(s))
        return rows
    }

    /** Section card title: file name for file sets (suffix trimmed), localized for Main. */
    private fun sectionTitle(s: MixerSection): String =
        if (s.fileSet) s.label.removeSuffix(" instruments") else s.label

    /** Channel strip: name header, fader row, readout/mute row + ✕ (hide keeps settings). */
    private fun channelRows(s: MixerSection, ch: Int): List<View> {
        val rows = ArrayList<View>()
        rows.add(subheading(channelLabel(s, ch)))

        val pct = levelLabel(MixerPreferences.readInstrumentLevel(prefs, ch))
        levelLabels[TAG_CHANNEL_BASE + ch] = pct
        rows.add(levelRow(
            getString(R.string.multi_channel, ch + 1),
            read = { MixerPreferences.readInstrumentLevel(prefs, ch) },
            write = { v ->
                MixerPreferences.saveInstrumentLevel(prefs, ch, v)
                service?.setMixerInstrumentLevel(ch, v)
            },
            max = 1500, labelView = pct))

        val meter = meterLabel()
        val mute = muteButton(TAG_CHANNEL_BASE + ch)
        meterLabels[TAG_CHANNEL_BASE + ch] = meter
        muteButtons[TAG_CHANNEL_BASE + ch] = mute
        val extras = ArrayList<View>()
        extras.add(Button(this).apply {
            text = "\u2715"   // ✕ — hide this channel (settings are kept)
            contentDescription = getString(R.string.mixer_channel_hide_desc, ch + 1)
            textSize = 12f
            minWidth = dp(40); minHeight = 0
            setPadding(dp(8), dp(2), dp(8), dp(2))
            setOnClickListener {
                if (s.used.contains(ch)) hidden.add(ch) else picked.remove(ch)
                persistUiSets()
                buildRows()
                toast(getString(R.string.mixer_channel_hidden, ch + 1))
            }
        })
        rows.add(readoutAndMute(meter, mute, extras))
        return rows
    }

    /** Multi-select picker of unused Main channels; ◆ marks saved settings. */
    private fun addChannelButton(s: MixerSection): View = Button(this).apply {
        text = getString(R.string.mixer_channel_add)
        isAllCaps = false
        textSize = 12f
        minWidth = 0; minHeight = 0
        setPadding(dp(10), dp(6), dp(10), dp(6))
        setOnClickListener { showAddChannelDialog(s) }
    }

    private fun showAddChannelDialog(s: MixerSection) {
        val candidates = visibleCandidateChannels(s)
        if (candidates.isEmpty()) return
        val labels = candidates.map { ch ->
            val saved = MixerPreferences.readInstrumentLevel(prefs, ch) != 1f ||
                MixerPreferences.readInstrumentMute(prefs, ch)
            (if (saved) "\u25C6 " else "") + getString(R.string.multi_channel, ch + 1) + nameSuffix(ch)
        }.toTypedArray()
        val checked = BooleanArray(candidates.size)
        AlertDialog.Builder(this)
            .setTitle(R.string.mixer_channel_add)
            .setMultiChoiceItems(labels, checked) { _, which, isChecked -> checked[which] = isChecked }
            .setPositiveButton(android.R.string.ok) { _, _ ->
                candidates.forEachIndexed { i, ch ->
                    if (checked[i]) { picked.add(ch); hidden.remove(ch) }
                }
                persistUiSets()
                buildRows()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    /** Main channels not currently shown (unused, and unused-but-hidden ones are back through ✕-undo instead). */
    private fun visibleCandidateChannels(s: MixerSection): List<Int> =
        (0..15).filter { !s.used.contains(it) && !picked.contains(it) }

    // ── Row shapes, proven on-device by release 164b1e4 ──

    private fun levelRow(caption: String, read: () -> Float, write: (Float) -> Unit,
                         max: Int, labelView: TextView): View {
        val cap = TextView(this).apply {
            text = caption
            textSize = 12f
            gravity = Gravity.CENTER_VERTICAL
            minWidth = dp(64)
        }
        val fader = SeekBar(this).apply {
            this.max = max
            progress = (read() * max).toInt().coerceIn(0, max)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                    labelView.text = levelText(progress.toFloat() / max)
                }
                override fun onStartTrackingTouch(sb: SeekBar?) {}
                override fun onStopTrackingTouch(sb: SeekBar?) {
                    val level = (sb?.progress ?: 0).toFloat() / max
                    write(level)
                    labelView.text = levelText(level)
                }
            })
        }
        labelView.text = levelText(read())
        return LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(2) }
            addView(cap)
            addView(fader, LinearLayout.LayoutParams(0, -2, 1f))
            addView(labelView)
        }
    }

    private fun meterLabel(): TextView = TextView(this).apply {
        text = "\u2013\u2013"
        textSize = 11f
        gravity = Gravity.CENTER_VERTICAL or Gravity.END
        setTextColor(getColor(R.color.ui_muted))
    }

    private fun readoutAndMute(meter: TextView, mute: Button, extra: List<View> = emptyList()): View =
        LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(-1, -2)
            addView(meter, LinearLayout.LayoutParams(0, -2, 1f))
            addView(mute)
            extra.forEach { addView(it) }
        }

    private fun levelLabel(level: Float) = TextView(this).apply {
        text = levelText(level)
        textSize = 11f
        gravity = Gravity.CENTER_VERTICAL
        minWidth = dp(48)
    }

    private fun muteButton(tag: Int): Button = Button(this).apply {
        isAllCaps = false
        text = muteLabel(muteState(tag))
        contentDescription = null
        textSize = 11f
        minWidth = dp(56); minHeight = 0
        setPadding(dp(8), dp(4), dp(8), dp(4))
        setOnClickListener { toggleMute(tag) }
    }

    private fun muteLabel(muted: Boolean) =
        getString(if (muted) R.string.mixer_unmute else R.string.mixer_mute)

    private fun toggleMute(tag: Int) {
        val muted = !muteState(tag)
        when (tag) {
            TAG_MASTER -> {
                MixerPreferences.saveMasterMute(prefs, muted)
                service?.setMixerMasterMute(muted)
            }
            in TAG_GROUP_BASE until TAG_GROUP_BASE + MixerPreferences.GROUP_COUNT -> {
                val g = tag - TAG_GROUP_BASE
                MixerPreferences.saveGroupMute(prefs, g, muted)
                service?.setMixerGroupMute(g, muted)
            }
            else -> {
                val ch = tag - TAG_CHANNEL_BASE
                val level = MixerPreferences.readInstrumentLevel(prefs, ch)
                MixerPreferences.writeInstrumentState(prefs, ch, level, muted)
                service?.setMixerInstrumentMute(ch, muted)
            }
        }
        muteButtons[tag]?.text = muteLabel(muted)
        if (tag == TAG_MASTER) masterMuteBtn.text = muteLabel(muted)
    }

    private fun muteState(tag: Int): Boolean = when (tag) {
        TAG_MASTER -> MixerPreferences.readMasterMute(prefs)
        in TAG_GROUP_BASE until TAG_GROUP_BASE + MixerPreferences.GROUP_COUNT ->
            MixerPreferences.readGroupMute(prefs, tag - TAG_GROUP_BASE)
        else -> MixerPreferences.readInstrumentMute(prefs, tag - TAG_CHANNEL_BASE)
    }

    private fun resetAllToUnity() {
        MixerPreferences.resetAll(prefs)
        service?.let { MixerPreferences.applyAll(prefs, it) }
        buildRows()
        syncFromEngine()
        toast(getString(R.string.mixer_reset_done))
    }

    // ── Labeling (no JNI on the UI thread: worker snapshots only) ──

    private fun channelLabel(s: MixerSection, ch: Int): String {
        val base = if (!s.fileSet && ch == 9) getString(R.string.instrument_channel_drums)
                   else getString(R.string.instrument_channel, ch + 1)
        return base + nameSuffix(ch)
    }

    /** " · Acoustic Grand" when the channel's program resolves against the loaded bank. */
    private fun nameSuffix(ch: Int): String {
        val packed = programs.getOrElse(ch) { -1 }
        if (packed < 0) return ""
        val name = presetNames[(packed shr 8).toLong() * 128 + (packed and 0xFF)]
        return if (name != null) " \u00B7 $name" else ""
    }

    /** Fetch the bank preset list and per-channel programs (worker thread). */
    private fun refreshPresetNames() {
        val svc = service ?: return
        try {
            if (!svc.isEngineInitialized() || svc.getSoundFontCount() == 0) {
                presetNames.clear(); presetsLoaded = false; return
            }
            val parsed = Json.parseToJsonElement(svc.getInstruments()).jsonArray
            val next = HashMap<Long, String>()
            for (el in parsed) {
                val obj = el.jsonObject
                val name = obj["name"]?.jsonPrimitive?.content ?: continue
                val bank = obj["bank"]?.jsonPrimitive?.intOrNull ?: 0
                val program = obj["program"]?.jsonPrimitive?.intOrNull ?: 0
                next.putIfAbsent(bank.toLong() * 128 + program.toLong(), name)
            }
            val progs = IntArray(MixerPreferences.CHANNEL_COUNT) {
                runCatching { svc.getChannelProgram(it) }.getOrDefault(-1)
            }
            runOnUiThread {
                presetNames.clear(); presetNames.putAll(next)
                progs.copyInto(programs)
                presetsLoaded = true
                if (!isFinishing && !isDestroyed) { buildRows(); syncFromEngine() }
            }
        } catch (t: Throwable) {
            AppLogger.warn("MixerActivity", "Preset names unavailable: ${t.javaClass.simpleName}")
        }
    }

    // ── Layout helpers ──

    private fun heading(text: String) = TextView(this).apply {
        this.text = text
        textSize = 14f
        setTypeface(typeface, android.graphics.Typeface.BOLD)
        setPadding(0, dp(4), 0, dp(4))
    }

    private fun subheading(text: String) = TextView(this).apply {
        this.text = text
        textSize = 12f
        setTextColor(getColor(R.color.ui_muted))
        setPadding(dp(4), dp(4), 0, 0)
    }

    private fun sectionHeading(text: String) = TextView(this).apply {
        this.text = text
        textSize = 13f
        setTypeface(typeface, android.graphics.Typeface.BOLD)
        setTextColor(getColor(R.color.ui_muted))
        setPadding(dp(4), dp(8), 0, dp(4))
    }

    private fun card(children: List<View>) = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        background = getDrawable(R.drawable.card_frame)
        setPadding(dp(8), dp(4), dp(8), dp(4))
        layoutParams = LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(8) }
        children.forEach { addView(it) }
    }

    private fun levelText(level: Float): String = "%.0f%%".format(level.coerceIn(0f, 9f) * 100f)

    private fun dbLabel(peak: Float): String {
        if (!peak.isFinite() || peak <= 0.0001f) return "\u2013\u2013"
        val db = 20.0 * Math.log10(peak.toDouble())
        return "%.1f dB".format(if (db > 0.0) 0.0 else db)
    }

    private fun toast(text: String) =
        android.widget.Toast.makeText(this, text, android.widget.Toast.LENGTH_SHORT).show()

    // ── Live updates ──

    /** Push the latest known state into (freshly built) rows. */
    private fun paintAll() {
        masterMeter.text = dbLabel(masterPeak)
        masterLevelLabel.text = levelText(MixerPreferences.readMasterLevel(prefs))
        masterMuteBtn.text = muteLabel(MixerPreferences.readMasterMute(prefs))
        for ((tag, label) in levelLabels) label.text = levelText(levelFor(tag))
        for ((tag, btn) in muteButtons) btn.text = muteLabel(muteState(tag))
        paintMeters()
    }

    private fun paintMeters() {
        masterMeter.text = dbLabel(masterPeak)
        for ((tag, label) in meterLabels) label.text = dbLabel(peakFor(tag))
    }

    private fun peakFor(tag: Int): Float = when (tag) {
        in TAG_GROUP_BASE until TAG_GROUP_BASE + MixerPreferences.GROUP_COUNT ->
            grpPeak[tag - TAG_GROUP_BASE]
        else -> chPeak[tag - TAG_CHANNEL_BASE]
    }

    private fun levelFor(tag: Int): Float = when (tag) {
        in TAG_GROUP_BASE until TAG_GROUP_BASE + MixerPreferences.GROUP_COUNT ->
            MixerPreferences.readGroupLevel(prefs, tag - TAG_GROUP_BASE)
        else -> MixerPreferences.readInstrumentLevel(prefs, tag - TAG_CHANNEL_BASE)
    }

    private fun syncFromEngine() {
        val svc = service ?: return
        masterMuteBtn.text = muteLabel(svc.isMixerMasterMuted())
        for (tag in muteButtons.keys) {
            val m = when (tag) {
                in TAG_GROUP_BASE until TAG_GROUP_BASE + MixerPreferences.GROUP_COUNT ->
                    svc.isMixerGroupMuted(tag - TAG_GROUP_BASE)
                else -> svc.isMixerInstrumentMuted(tag - TAG_CHANNEL_BASE)
            }
            muteButtons[tag]?.text = muteLabel(m)
        }
        statusText.text = if (svc.isMixerBypassed())
            getString(R.string.mixer_status_bypassed)
        else
            getString(R.string.mixer_status_active)
    }

    private fun toggle(set: HashSet<Int>, value: Int) {
        if (!set.add(value)) set.remove(value)
    }

    override fun onStart() {
        super.onStart()
        observing = true
        pollMeters()
    }

    override fun onStop() {
        observing = false
        meterPoll?.cancel(false)
        meterPoll = null
        super.onStop()
    }

    private fun pollMeters() {
        if (!observing) return
        executor.execute {
            val svc = service
            if (svc != null && svc.isEngineInitialized()) {
                for (g in 0 until MixerPreferences.GROUP_COUNT) grpPeak[g] = svc.getMixerGroupPeak(g)
                for (ch in 0 until MixerPreferences.CHANNEL_COUNT) chPeak[ch] = svc.getMixerInstrumentPeak(ch)
                masterPeak = svc.getMasterPeakMeter()
                val needNames = !presetsLoaded && svc.getSoundFontCount() > 0
                runOnUiThread {
                    if (observing && !isFinishing && !isDestroyed) {
                        paintMeters()
                        if (needNames) refreshPresetNames()
                    }
                }
            }
            if (observing) meterPoll =
                executor.schedule({ pollMeters() }, 500, TimeUnit.MILLISECONDS)
        }
    }

    override fun onSupportNavigateUp(): Boolean {
        finish()
        return true
    }
}
