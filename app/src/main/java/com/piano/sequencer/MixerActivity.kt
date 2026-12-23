package com.piano.sequencer

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Bundle
import android.os.IBinder
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import com.piano.sequencer.service.PlaybackService
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

/**
 * Audio Mixer screen: shared master, per-group masters, per-instrument
 * levels (Main channels 1..16), with mute switches and live dB meters.
 *
 * Levels map linearly: SeekBar 0..1000 → master [0,1]; 0..1500 → group and
 * instrument [0,1.5]. Meters show held peak in dBFS, polled from the engine
 * at 500 ms (no timers in the audio path; the engine holds the values).
 * JNI calls run on the screen's worker thread per AGENTS.md.
 */
class MixerActivity : AppCompatActivity() {

    private val meterLabels = HashMap<Int, TextView>()   // key: group*1000+ch scheme below
    private val muteButtons = HashMap<Int, Button>()     // key: MASTER=0, GROUP=1000+g, INST=10000+ch
    private lateinit var statusText: TextView
    @Volatile private var service: PlaybackService? = null
    @Volatile private var observing = false
    private var meterPoll: ScheduledFuture<*>? = null

    private val prefs by lazy { getSharedPreferences("piano_prefs", Context.MODE_PRIVATE) }
    private val executor: ScheduledExecutorService =
        Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "MixerScreen").apply { isDaemon = true } }

    private val serviceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder) {
            if (isFinishing || isDestroyed) return
            service = (binder as PlaybackService.PlaybackBinder).getService()
            executor.execute {
                service?.let { svc -> MixerPreferences.applyAll(prefs, svc) }
                runOnUiThread { if (!isFinishing && !isDestroyed) syncFromEngine() }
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

        val scroll = android.widget.ScrollView(this).apply {
            isFillViewport = false
        }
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
        root.addView(card(listOf(
            heading(getString(R.string.mixer_master)),
            levelRow(getString(R.string.mixer_master),
                read = { MixerPreferences.readMasterLevel(prefs) },
                write = { v -> MixerPreferences.saveMasterLevel(prefs, v); applyMasterLevel(v) },
                max = 1000),
            meterAndMute(masterKey, "mixer_meter_master")
        )))

        // ── Group masters ──
        root.addView(sectionHeading(getString(R.string.mixer_groups)))
        for (g in 0 until MixerPreferences.GROUP_COUNT) {
            val label = "Group ${g + 1} (ch ${g * 16 + 1}-${g * 16 + 16})"
            root.addView(card(listOf(
                levelRow(label,
                    read = { MixerPreferences.readGroupLevel(prefs, g) },
                    write = { v -> MixerPreferences.saveGroupLevel(prefs, g, v); applyGroupLevel(g, v) },
                    max = 1500),
                meterAndMute(groupKey(g), label)
            )))
        }

        // ── Main instruments (channels 0..15) ──
        root.addView(sectionHeading(getString(R.string.mixer_main_instruments)))
        val instCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = getDrawable(R.drawable.card_frame)
            setPadding(dp(8), dp(4), dp(8), dp(4))
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(16) }
        }
        for (ch in 0 until 16) {
            val label = "Ch ${ch + 1}"
            instCard.addView(levelRow(label,
                read = { MixerPreferences.readInstrumentLevel(prefs, ch) },
                write = { v -> MixerPreferences.saveInstrumentLevel(prefs, ch, v); applyInstrumentLevel(ch, v) },
                max = 1500))
            instCard.addView(meterAndMute(instKey(ch), label))
        }
        root.addView(instCard)

        scroll.addView(root)
        setContentView(scroll)

        Intent(this, PlaybackService::class.java).also { intent ->
            bindService(intent, serviceConnection, Context.BIND_AUTO_CREATE)
        }
    }

    private val masterKey = 0
    private fun groupKey(g: Int) = 1000 + g
    private fun instKey(ch: Int) = 10000 + ch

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

    private fun meterAndMute(key: Int, label: String): View {
        val meter = TextView(this).apply {
            text = "\u2014"  // em dash
            textSize = 11f
            gravity = Gravity.CENTER_VERTICAL
            tag = label
        }
        meterLabels[key] = meter
        val mute = Button(this).apply {
            isAllCaps = false
            text = muteLabel(muteState(key))
            textSize = 12f
            minWidth = dp(64)
            setOnClickListener {
                val muted = !muteState(key)
                when (key) {
                    masterKey -> {
                        MixerPreferences.saveMasterMute(prefs, muted)
                        service?.setMixerMasterMute(muted)
                    }
                    in 1000..1999 -> {
                        val g = key - 1000
                        MixerPreferences.saveGroupMute(prefs, g, muted)
                        service?.setMixerGroupMute(g, muted)
                    }
                    else -> {
                        val ch = key - 10000
                        MixerPreferences.saveInstrumentMute(prefs, ch, muted)
                        service?.setMixerInstrumentMute(ch, muted)
                    }
                }
                text = muteLabel(muted)
            }
        }
        muteButtons[key] = mute
        return LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(-1, -2)
            addView(meter, LinearLayout.LayoutParams(0, -2, 1f))
            addView(mute, LinearLayout.LayoutParams(-2, -2))
        }
    }

    private fun muteLabel(muted: Boolean) = if (muted) "Unmute" else "Mute"

    private fun muteState(key: Int): Boolean = when (key) {
        masterKey -> MixerPreferences.readMasterMute(prefs)
        in 1000..1999 -> MixerPreferences.readGroupMute(prefs, key - 1000)
        else -> MixerPreferences.readInstrumentMute(prefs, key - 10000)
    }

    private fun levelRow(label: String, read: () -> Float, write: (Float) -> Unit, max: Int): View {
        val value = TextView(this).apply {
            textSize = 11f
            gravity = Gravity.END or Gravity.CENTER_VERTICAL
            minWidth = dp(56)
        }
        val slider = SeekBar(this).apply {
            this.max = max
            layoutParams = LinearLayout.LayoutParams(0, -2, 1f)
        }
        val startLevel = read()
        slider.progress = (startLevel * max).toInt().coerceIn(0, max)
        value.text = levelText(startLevel)
        slider.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                value.text = levelText(progress.toFloat() / max)
            }
            override fun onStartTrackingTouch(sb: SeekBar?) {}
            override fun onStopTrackingTouch(sb: SeekBar?) {
                val level = (sb?.progress ?: 0).toFloat() / max
                write(level)
                value.text = levelText(level)
            }
        })
        val caption = TextView(this).apply {
            text = label
            textSize = 12f
            gravity = Gravity.CENTER_VERTICAL
            minWidth = dp(120)
        }
        return LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(2) }
            addView(caption, LinearLayout.LayoutParams(-2, -2))
            addView(slider)
            addView(value)
        }
    }

    private fun levelText(level: Float): String = when {
        level <= 0f -> "muted"
        else -> "%.0f%%".format(level * 100f)
    }

    private fun applyMasterLevel(v: Float) { service?.setMixerMasterLevel(v) }
    private fun applyGroupLevel(g: Int, v: Float) { service?.setMixerGroupLevel(g, v) }
    private fun applyInstrumentLevel(ch: Int, v: Float) { service?.setMixerInstrumentLevel(ch, v) }

    private fun syncFromEngine() {
        val svc = service ?: return
        muteButtons.forEach { (key, btn) ->
            val muted = when (key) {
                masterKey -> svc.isMixerMasterMuted()
                in 1000..1999 -> svc.isMixerGroupMuted(key - 1000)
                else -> svc.isMixerInstrumentMuted(key - 10000)
            }
            btn.text = muteLabel(muted)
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
                val lines = HashMap<Int, String>()
                for (g in 0 until MixerPreferences.GROUP_COUNT) {
                    lines[groupKey(g)] = dbLabel(svc.getMixerGroupPeak(g))
                }
                for (ch in 0 until 16) {
                    lines[instKey(ch)] = dbLabel(svc.getMixerInstrumentPeak(ch))
                }
                lines[masterKey] = dbLabel(svc.getMasterPeakMeter())
                runOnUiThread {
                    if (observing && !isFinishing && !isDestroyed) {
                        lines.forEach { (key, text) -> meterLabels[key]?.text = text }
                    }
                }
            }
            if (observing) meterPoll =
                executor.schedule({ pollMeters() }, 500, TimeUnit.MILLISECONDS)
        }
    }

    private fun dbLabel(peak: Float): String {
        if (peak <= 0.0001f) return "\u2013\u2013"
        val db = 20.0 * Math.log10(peak.toDouble())
        return "%.1f dB".format(if (db > 0.0) 0.0 else db)
    }

    override fun onSupportNavigateUp(): Boolean {
        finish()
        return true
    }
}
