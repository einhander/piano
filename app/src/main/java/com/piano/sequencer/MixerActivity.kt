package com.piano.sequencer

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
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
 * Audio Mixer screen: one shared master, eight group masters, and a fader for
 * every MIDI channel (all 128), each strip with its own mute and live meter.
 *
 * Layout is a tree of collapsible rows. A group header (label, meter, level,
 * mute) expands to the channel strips it holds; each strip expands to show
 * its fader. Channels 1..16 (the Main set) are shown by default; the rest of
 * a group are revealed through an "Add channel" picker and can be hidden
 * again with ✕ — hidden channels keep their settings (◆ in the picker).
 *
 * Meters are horizontal bars on a dB scale (floor -60 dBFS), polled from the
 * engine at 500 ms — the engine peak-holds its meters with a fixed release,
 * so the bars fall back on their own. JNI calls run on the screen's worker
 * thread per AGENTS.md; the UI thread only paints worker-published snapshots.
 */
class MixerActivity : AppCompatActivity() {

    private companion object {
        const val TAG_MASTER = 0
        const val TAG_GROUP_BASE = 1000      // group g → 1000+g
        const val TAG_CHANNEL_BASE = 10000   // channel ch → 10000+ch
        const val MAIN_CHANNELS = 16
    }

    private val prefs by lazy { getSharedPreferences("piano_prefs", Context.MODE_PRIVATE) }
    private val executor: ScheduledExecutorService =
        Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "MixerScreen").apply { isDaemon = true } }

    @Volatile private var service: PlaybackService? = null
    @Volatile private var observing = false
    private var meterPoll: ScheduledFuture<*>? = null

    // UI state
    private val expandedGroups = HashSet<Int>()
    private val expandedChannels = HashSet<Int>()
    private val addedChannels = HashSet<Int>().apply { addAll(0 until MAIN_CHANNELS) }

    // Latest engine observations (worker writes; UI reads inside runOnUiThread)
    private val chPeak = FloatArray(MixerPreferences.CHANNEL_COUNT)
    private val grpPeak = FloatArray(MixerPreferences.GROUP_COUNT)
    @Volatile private var masterPeak = 0f

    // Group/channel views, rebuilt on every structural change (master is not
    // in these maps: its card is built once in onCreate, see the fields).
    private val meters = HashMap<Int, MeterView>()
    private val muteButtons = HashMap<Int, Button>()
    private val levelLabels = HashMap<Int, TextView>()

    // Master card views
    private lateinit var masterMeter: MeterView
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
                service?.let { svc ->
                    MixerPreferences.sanitize(prefs)
                    MixerPreferences.applyAll(prefs, svc)
                }
                refreshPresetNames()
                runOnUiThread {
                    if (!isFinishing && !isDestroyed) { buildRows(); syncFromEngine() }
                }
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

        // ── Master card ──
        val masterRows = ArrayList<View>()
        masterRows.add(heading(getString(R.string.mixer_master)))
        masterLevelLabel = levelLabel(MixerPreferences.readMasterLevel(prefs), 56)
        val masterFader = faderFor(
            read = { MixerPreferences.readMasterLevel(prefs) },
            write = { v -> MixerPreferences.saveMasterLevel(prefs, v); service?.setMixerMasterLevel(v) },
            max = 1000, labelView = masterLevelLabel
        )
        val masterCaption = TextView(this).apply {
            text = getString(R.string.mixer_master)
            textSize = 12f
            gravity = Gravity.CENTER_VERTICAL
            minWidth = dp(72)
        }
        masterRows.add(linearRow(listOf(masterCaption, masterFader, masterLevelLabel), weightChild = masterFader))
        masterMeter = meterView(dp(160), dp(14))
        masterMuteBtn = muteButton(TAG_MASTER)
        masterRows.add(linearRow(listOf(masterMeter, masterMuteBtn), weightChild = masterMeter))
        root.addView(card(masterRows))

        // ── Group sections ──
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

    // ── Row model ──

    /** Rebuild the group tree from the current visibility state (keeps master card). */
    private fun buildRows() {
        content.removeAllViews()
        meters.clear(); muteButtons.clear(); levelLabels.clear()
        for (g in 0 until MixerPreferences.GROUP_COUNT) {
            content.addView(card(groupRows(g)))
        }
        paintAll()
    }

    private fun groupRows(g: Int): List<View> {
        val expanded = expandedGroups.contains(g)
        val rows = ArrayList<View>()
        rows.add(groupHeaderRow(g, expanded))
        if (!expanded) {
            if (groupHidden(g).isNotEmpty()) rows.add(moreChannelsButton(g))
            return rows
        }
        for (ch in groupChannels(g)) {
            if (addedChannels.contains(ch)) rows.add(channelRow(ch))
        }
        if (groupHidden(g).isNotEmpty()) rows.add(addChannelButton(g))
        return rows
    }

    private fun groupChannels(g: Int) = (g * 16 until g * 16 + 16).toList()

    private fun groupHidden(g: Int) = (g * 16 + MAIN_CHANNELS until g * 16 + 16)
        .filter { !addedChannels.contains(it) }

    /** Group header: tap toggles expansion; the mute button consumes its tap. */
    private fun groupHeaderRow(g: Int, expanded: Boolean): View {
        val chevron = TextView(this).apply {
            text = if (expanded) "\u25BE" else "\u25B8"   // ▾ / ▸
            textSize = 14f
            setTextColor(getColor(R.color.ui_muted))
            setPadding(dp(4), 0, dp(6), 0)
        }
        val label = TextView(this).apply {
            text = getString(R.string.mixer_group_label, g + 1, g * 16 + 1, g * 16 + 16)
            textSize = 13f
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            gravity = Gravity.CENTER_VERTICAL
        }
        val meter = meterView(dp(96), dp(14))
        val pct = levelLabel(MixerPreferences.readGroupLevel(prefs, g), 52)
        val mute = muteButton(TAG_GROUP_BASE + g)

        val row = linearRow(listOf(chevron, label, meter, pct, mute), weightChild = label)
        row.setOnClickListener {
            toggle(expandedGroups, g)
            buildRows()
        }
        meters[TAG_GROUP_BASE + g] = meter
        levelLabels[TAG_GROUP_BASE + g] = pct
        muteButtons[TAG_GROUP_BASE + g] = mute
        return row
    }

    /** Collapsed-group shortcut: reveal all hidden channels of the group at once. */
    private fun moreChannelsButton(g: Int): View = Button(this).apply {
        text = getString(R.string.mixer_more_channels, groupHidden(g).size)
        isAllCaps = false
        textSize = 12f
        minWidth = 0; minHeight = 0
        setPadding(dp(10), dp(6), dp(10), dp(6))
        setOnClickListener {
            addedChannels.addAll(groupHidden(g))
            expandedGroups.add(g)
            buildRows()
        }
    }

    private fun addChannelButton(g: Int): View = Button(this).apply {
        text = getString(R.string.mixer_channel_add)
        isAllCaps = false
        textSize = 12f
        minWidth = 0; minHeight = 0
        setPadding(dp(10), dp(6), dp(10), dp(6))
        setOnClickListener { showAddChannelDialog(g) }
    }

    /** Multi-select picker of the group's non-Main channels; ◆ marks saved settings. */
    private fun showAddChannelDialog(g: Int) {
        val candidates = (g * 16 + MAIN_CHANNELS until g * 16 + 16).toList()
        if (candidates.isEmpty()) return
        val labels = candidates.map { ch ->
            val saved = MixerPreferences.readInstrumentLevel(prefs, ch) != 1f ||
                MixerPreferences.readInstrumentMute(prefs, ch)
            (if (saved) "\u25C6 " else "") + getString(R.string.multi_channel, ch + 1) + nameSuffix(ch)
        }.toTypedArray()
        val checked = candidates.map { addedChannels.contains(it) }.toBooleanArray()
        AlertDialog.Builder(this)
            .setTitle(R.string.mixer_channel_add)
            .setMultiChoiceItems(labels, checked) { _, which, isChecked -> checked[which] = isChecked }
            .setPositiveButton(android.R.string.ok) { _, _ ->
                candidates.forEachIndexed { i, ch ->
                    if (checked[i]) addedChannels.add(ch) else addedChannels.remove(ch)
                }
                buildRows()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    /** Channel strip: header row (name, meter, %, mute, ✕, chevron); fader below when open. */
    private fun channelRow(ch: Int): View {
        val wrap = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(2) }
        }
        val expanded = expandedChannels.contains(ch)

        val name = TextView(this).apply {
            text = channelLabel(ch)
            textSize = 12f
            gravity = Gravity.CENTER_VERTICAL
            setSingleLine(true)
            ellipsize = android.text.TextUtils.TruncateAt.END
        }
        val meter = meterView(dp(96), dp(12))
        val pct = levelLabel(MixerPreferences.readInstrumentLevel(prefs, ch), 48)
        val mute = muteButton(TAG_CHANNEL_BASE + ch)
        val chevron = TextView(this).apply {
            text = if (expanded) "\u25B4" else "\u25B5"    // ▴ / ▵
            textSize = 13f
            setTextColor(getColor(R.color.ui_muted))
            setPadding(dp(6), 0, dp(2), 0)
        }

        val children = ArrayList<View>()
        children.add(name)
        children.add(meter)
        children.add(pct)
        children.add(mute)
        if (ch >= MAIN_CHANNELS) {
            children.add(Button(this).apply {
                text = "\u2715"   // ✕ — hide this channel (settings are kept)
                contentDescription = getString(R.string.mixer_channel_hide_desc, ch + 1)
                textSize = 12f
                minWidth = dp(40); minHeight = 0
                setPadding(dp(8), dp(2), dp(8), dp(2))
                setOnClickListener {
                    addedChannels.remove(ch)
                    expandedChannels.remove(ch)
                    buildRows()
                    toast(getString(R.string.mixer_channel_hidden, ch + 1))
                }
            })
        }
        children.add(chevron)

        val header = linearRow(children, weightChild = name)
        header.setOnClickListener {
            toggle(expandedChannels, ch)
            buildRows()
        }
        wrap.addView(header)

        if (expanded) {
            val fader = faderFor(
                read = { MixerPreferences.readInstrumentLevel(prefs, ch) },
                write = { v ->
                    MixerPreferences.saveInstrumentLevel(prefs, ch, v)
                    service?.setMixerInstrumentLevel(ch, v)
                },
                max = 1500, labelView = pct
            )
            wrap.addView(fader, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(2) })
        }
        meters[TAG_CHANNEL_BASE + ch] = meter
        levelLabels[TAG_CHANNEL_BASE + ch] = pct
        muteButtons[TAG_CHANNEL_BASE + ch] = mute
        return wrap
    }

    // ── Shared row widgets ──

    private fun meterView(w: Int, h: Int) = MeterView(this).apply {
        layoutParams = LinearLayout.LayoutParams(w, h).apply {
            marginStart = dp(6); marginEnd = dp(6); gravity = Gravity.CENTER_VERTICAL
        }
    }

    private fun levelLabel(level: Float, minWidthDp: Int) = TextView(this).apply {
        text = levelText(level)
        textSize = 11f
        gravity = Gravity.END or Gravity.CENTER_VERTICAL
        minWidth = dp(minWidthDp)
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

    private fun setMuteLabel(tag: Int, muted: Boolean) {
        val label = muteLabel(muted)
        if (tag == TAG_MASTER) masterMuteBtn.text = label else muteButtons[tag]?.text = label
    }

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
        setMuteLabel(tag, muted)
    }

    private fun muteState(tag: Int): Boolean = when (tag) {
        TAG_MASTER -> MixerPreferences.readMasterMute(prefs)
        in TAG_GROUP_BASE until TAG_GROUP_BASE + MixerPreferences.GROUP_COUNT ->
            MixerPreferences.readGroupMute(prefs, tag - TAG_GROUP_BASE)
        else -> MixerPreferences.readInstrumentMute(prefs, tag - TAG_CHANNEL_BASE)
    }

    private fun faderFor(
        read: () -> Float,
        write: (Float) -> Unit,
        max: Int,
        labelView: TextView,
    ): SeekBar = SeekBar(this).apply {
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

    private fun resetAllToUnity() {
        MixerPreferences.resetAll(prefs)
        service?.let { MixerPreferences.applyAll(prefs, it) }
        buildRows()
        syncFromEngine()
        toast(getString(R.string.mixer_reset_done))
    }

    // ── Labeling (no JNI on the UI thread: worker snapshots only) ──

    private fun channelLabel(ch: Int): String {
        val base = if (ch == 9) getString(R.string.instrument_channel_drums)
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

    private fun linearRow(children: List<View>, weightChild: View? = null): View =
        LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(-1, -2)
            children.forEach { child ->
                val lp = if (child === weightChild)
                    LinearLayout.LayoutParams(0, -2, 1f)
                else LinearLayout.LayoutParams(-2, -2)
                addView(child, lp)
            }
        }

    private fun heading(text: String) = TextView(this).apply {
        this.text = text
        textSize = 14f
        setTypeface(typeface, android.graphics.Typeface.BOLD)
        setPadding(0, dp(4), 0, dp(4))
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

    private fun toast(text: String) =
        android.widget.Toast.makeText(this, text, android.widget.Toast.LENGTH_SHORT).show()

    // ── Live updates ──

    /** Push the latest known state into (freshly built) rows. */
    private fun paintAll() {
        masterMeter.level = masterPeak
        masterLevelLabel.text = levelText(MixerPreferences.readMasterLevel(prefs))
        masterMuteBtn.text = muteLabel(MixerPreferences.readMasterMute(prefs))
        for ((tag, meter) in meters) meter.level = peakFor(tag)
        for ((tag, label) in levelLabels) label.text = levelText(levelFor(tag))
        for ((tag, btn) in muteButtons) btn.text = muteLabel(muteState(tag))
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
        val muted = svc.isMixerMasterMuted()
        masterMuteBtn.text = muteLabel(muted)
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
                        masterMeter.level = masterPeak
                        for ((tag, meter) in meters) meter.level = peakFor(tag)
                        if (needNames) refreshPresetNames()
                    }
                }
            }
            if (observing) meterPoll =
                executor.schedule({ pollMeters() }, 500, TimeUnit.MILLISECONDS)
        }
    }

    private fun toggle(set: HashSet<Int>, value: Int) {
        if (!set.add(value)) set.remove(value)
    }

    // ── Peak meter widget ──
    // Horizontal bar on a dB scale (floor -60 dBFS). The engine value is
    // already a peak-hold with a fixed release, so the bar snaps up and
    // slides down with the engine's decay. Colour encodes headroom.

    private class MeterView(context: Context) : View(context) {
        private val density = resources.displayMetrics.density
        var level: Float = 0f
            set(value) {
                field = if (value.isFinite()) value.coerceIn(0f, 1f) else 0f
                invalidate()
            }
        private val bg = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFFDED9E7.toInt() }
        private val fg = Paint(Paint.ANTI_ALIAS_FLAG)
        private val rect = RectF()

        override fun onDraw(canvas: Canvas) {
            val w = width.toFloat(); val h = height.toFloat()
            val r = 3 * density
            rect.set(0f, 0f, w, h)
            canvas.drawRoundRect(rect, r, r, bg)
            val v = level
            if (v <= 0f) return
            val db = 20.0 * Math.log10(v.toDouble())
            val frac = ((if (db < -60.0) -60.0 else db) + 60.0) / 60.0
            fg.color = when {
                v > 0.98f -> 0xFFB32636.toInt()   // ui_danger
                v > 0.85f -> 0xFFE8A200.toInt()   // amber
                else -> 0xFF008578.toInt()        // ui_active
            }
            rect.set(0f, 0f, w * frac.toFloat(), h)
            canvas.drawRoundRect(rect, r, r, fg)
        }
    }

    override fun onSupportNavigateUp(): Boolean {
        finish()
        return true
    }
}
