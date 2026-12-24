package com.piano.sequencer.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Build
import android.os.Binder
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.widget.Toast
import java.util.concurrent.Executors
import java.util.concurrent.FutureTask
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicBoolean
import com.piano.sequencer.AppLogger
import com.piano.sequencer.MainActivity
import com.piano.sequencer.NativeEngineBridge
import com.piano.sequencer.audio.DiagnosticsProfile
import com.piano.sequencer.audio.ProfileActivation
import com.piano.sequencer.audio.ManualStreamCloseState
import com.piano.sequencer.audio.AudioDiagnosticSnapshot
import com.piano.sequencer.audio.AudioStreamCloseResult
import com.piano.sequencer.audio.Mp3Decoder
import com.piano.sequencer.audio.Mp3PcmCache
import com.piano.sequencer.audio.applyProfileBeforeFirstOpen
import com.piano.sequencer.audio.allowAudioOpen
import com.piano.sequencer.audio.markManualCloseBeforeNativeClose
import com.piano.sequencer.audio.markManualStopBeforeNativeStop
import com.piano.sequencer.audio.allowAudioStart
import com.piano.sequencer.audio.canStopOrCloseForDiagnostics

class PlaybackService : Service(), AudioManager.OnAudioFocusChangeListener {
    private val profileActivation get() = ProcessAudioDiagnosticState.profileActivation
    private val manualStreamCloseState get() = ProcessAudioDiagnosticState.manualStreamCloseState
    private val audioOperationSequence = AtomicLong(0)
    private val recoveryRequestSequence = AtomicLong(0)
    private val recoveryPending = AtomicBoolean(false)
    @Volatile private var recordingCache = false
    @Volatile private var recordingCacheReady = false
    @Volatile private var audioRecordingCache = false

    private val binder = PlaybackBinder()

    /** Worker-only lifecycle trace. Stream diagnostics snapshot generation, actual state and error owner. */
    private fun traceAudioOperation(operation: String, call: () -> Int): Int {
        val id = audioOperationSequence.incrementAndGet()
        val thread = Thread.currentThread().name
        fun snapshot(): String = "cached_state=${NativeEngineBridge.nativeGetAudioState()} " +
            "error=${NativeEngineBridge.nativeGetAudioStreamError()} stream={${NativeEngineBridge.nativeGetStreamDiagnostics()}}"
        fun callbackProgress(): String = "cb=${NativeEngineBridge.nativeGetCallbackCount()} processed=${NativeEngineBridge.nativeGetProcessedFrames()} " +
            "midi_q=${NativeEngineBridge.nativeGetMidiQueueDepth()}"
        fun field(snapshot: String, key: String): String? = snapshot.substringAfter("$key=", "")
            .takeIf { it.isNotEmpty() }?.substringBefore(',')?.substringBefore('}')
        val before = snapshot()
        val closing = operation.startsWith("open:") &&
            (before.contains("cached_state=Closed") || before.contains("cached_state=Disconnected"))
        if (closing) AppLogger.info("PlaybackService", "audio_lifecycle op_id=$id phase=close-begin op=dead-stream-reopen thread=$thread generation=${field(before, "generation") ?: "unknown"} ${callbackProgress()} $before")
        AppLogger.info("PlaybackService", "audio_lifecycle op_id=$id phase=begin op=$operation thread=$thread ${callbackProgress()} $before")
        val result = call()
        val after = snapshot()
        if (closing) AppLogger.info("PlaybackService", "audio_lifecycle op_id=$id phase=close-end op=dead-stream-reopen thread=$thread result=${field(after, "last_close_result") ?: "unknown"} closed_generation=${field(after, "last_closed_generation") ?: "unknown"} ${callbackProgress()} $after")
        AppLogger.info("PlaybackService", "audio_lifecycle op_id=$id phase=end op=$operation thread=$thread result=$result ${callbackProgress()} $after")
        return result
    }
    private var audioFocusRequest: AudioFocusRequest? = null
    private var audioManager: AudioManager? = null
    private val mainHandler = Handler(Looper.getMainLooper())
    private val audioWorker = Executors.newSingleThreadExecutor { r ->
        Thread(r, "AudioFocusWorker").apply { isDaemon = true; audioWorkerThread = this }
    }
    @Volatile private var audioWorkerThread: Thread? = null

    private fun <T> onAudioWorkerSync(block: () -> T): T {
        if (Thread.currentThread() === audioWorkerThread) return block()
        val task = FutureTask(block)
        audioWorker.execute(task)
        return task.get()
    }
    @Volatile private var resumeAfterFocus = false
    @Volatile private var audioFocusGranted = false
    @Volatile private var intentionalStop = false
    @Volatile private var startWhenFocusGained = false
    @Volatile private var duckedForFocus = false

    inner class PlaybackBinder : Binder() {
        fun getService(): PlaybackService = this@PlaybackService

        fun setPolyphony(value: Int) = this@PlaybackService.setPolyphony(value)
        fun getPolyphony(): Int = this@PlaybackService.getPolyphony()
        fun setMasterGain(gain: Float) = this@PlaybackService.setMasterGain(gain)
        fun getMasterGain(): Float = this@PlaybackService.getMasterGain()

        // Master effect chain (LSP). Worker thread only.
        fun loadMasterEffectBundle(soPath: String): Int =
            this@PlaybackService.loadMasterEffectBundle(soPath)
        fun isMasterEffectChainAvailable(): Boolean =
            this@PlaybackService.isMasterEffectChainAvailable()
        fun getMasterEffectCount(): Int =
            this@PlaybackService.getMasterEffectCount()
        fun setMasterEffectEnabled(slot: Int, enabled: Boolean) =
            this@PlaybackService.setMasterEffectEnabled(slot, enabled)
        fun isMasterEffectEnabled(slot: Int): Boolean =
            this@PlaybackService.isMasterEffectEnabled(slot)
        fun isMasterEffectAvailable(slot: Int): Boolean =
            this@PlaybackService.isMasterEffectAvailable(slot)
        fun setSpectrumCaptureEnabled(enabled: Boolean) = this@PlaybackService.setSpectrumCaptureEnabled(enabled)
        fun readSpectrumCapture(output: FloatArray, maxFrames: Int): Int = this@PlaybackService.readSpectrumCapture(output, maxFrames)
        fun getSpectrumCaptureDropped(): Int = this@PlaybackService.getSpectrumCaptureDropped()
        fun setMasterEffectParameter(slot: Int, parameterId: Int, value: Float) =
            this@PlaybackService.setMasterEffectParameter(slot, parameterId, value)
        fun getMasterEffectParameter(slot: Int, parameterId: Int): Float =
            this@PlaybackService.getMasterEffectParameter(slot, parameterId)
        fun getMasterEffectStableId(slot: Int): String =
            this@PlaybackService.getMasterEffectStableId(slot)
        fun getMasterEffectLoadError(): String =
            this@PlaybackService.getMasterEffectLoadError()
        fun getMasterEffectParamCount(slot: Int): Int =
            this@PlaybackService.getMasterEffectParamCount(slot)
        fun getMasterEffectParamInfo(slot: Int, index: Int): FloatArray? =
            this@PlaybackService.getMasterEffectParamInfo(slot, index)
        fun getMasterEffectParamName(slot: Int, index: Int): String =
            this@PlaybackService.getMasterEffectParamName(slot, index)
        fun loadSoundFont(filePath: String): Int = this@PlaybackService.loadSoundFont(filePath)
        fun unloadSoundFonts() = this@PlaybackService.unloadSoundFonts()
        fun unloadSoundFont(sfId: Int): Boolean = this@PlaybackService.unloadSoundFont(sfId)
        fun getSoundFontCount(): Int = this@PlaybackService.getSoundFontCount()
        fun getSoundFontPath(): String = this@PlaybackService.getSoundFontPath()
        fun getLoadedSoundFonts(): String = this@PlaybackService.getLoadedSoundFonts()
        fun isAudioPlaying(): Boolean = this@PlaybackService.isAudioPlaying()
        fun getInstruments(): String = this@PlaybackService.getInstruments()
        fun setChannelProgram(channel: Int, bank: Int, program: Int): Boolean =
            this@PlaybackService.setChannelProgram(channel, bank, program)
        fun getChannelProgram(channel: Int): Int = this@PlaybackService.getChannelProgram(channel)
        fun setChannelVolume(channel: Int, value: Int): Boolean = this@PlaybackService.setChannelVolume(channel, value)
        fun setChannelRelease(channel: Int, value: Float): Boolean = this@PlaybackService.setChannelRelease(channel, value)
        fun getChannelRelease(channel: Int): Float = this@PlaybackService.getChannelRelease(channel)
        fun setChannelVibrato(channel: Int, enabled: Boolean, rateHz: Float, depthCents: Float, delayMs: Float): Boolean =
            this@PlaybackService.setChannelVibrato(channel, enabled, rateHz, depthCents, delayMs)
        fun getChannelVibrato(channel: Int): FloatArray? = this@PlaybackService.getChannelVibrato(channel)
        fun getChannelVolume(channel: Int): Int = this@PlaybackService.getChannelVolume(channel)

        // Recording control
        fun startRecording() = this@PlaybackService.startRecording()
        fun stopRecording() = this@PlaybackService.stopRecording()
        fun isRecording(): Boolean = this@PlaybackService.isRecording()
        fun startAudioRecording(fd: Int): Boolean = this@PlaybackService.startAudioRecording(fd)
        fun stopAudioRecording(): Boolean = this@PlaybackService.stopAudioRecording()
        fun isAudioRecording(): Boolean = this@PlaybackService.isAudioRecording()
        fun audioRecordingState(): Int = this@PlaybackService.audioRecordingState()
        fun getBPM(): Double = this@PlaybackService.getBPM()
        fun getPpq(): Int = this@PlaybackService.getPpq()

        // MIDI file slot playback
        fun loadMidiFileSlot(slot: Int, filePath: String, tempo: Double, loop: Boolean, selectedTracks: IntArray, trackChannels: IntArray, startAfterLoad: Boolean): Int =
            this@PlaybackService.loadMidiFileSlot(slot, filePath, tempo, loop, selectedTracks, trackChannels, startAfterLoad)

        fun preloadMidiFile(filePath: String): Int =
            this@PlaybackService.preloadMidiFile(filePath)

        fun startMidiFileSlot(slot: Int): Int =
            this@PlaybackService.startMidiFileSlot(slot)

        fun stopMidiFileSlot(slot: Int): Int =
            this@PlaybackService.stopMidiFileSlot(slot)

        fun isMidiFileSlotPlaying(slot: Int): Boolean =
            this@PlaybackService.isMidiFileSlotPlaying(slot)

        fun setMidiFileSlotLoop(slot: Int, loop: Boolean) =
            this@PlaybackService.setMidiFileSlotLoop(slot, loop)

        fun setMidiFileSlotTempo(slot: Int, bpm: Double) =
            this@PlaybackService.setMidiFileSlotTempo(slot, bpm)

        fun getMidiFileSlotInfo(slot: Int): String =
            this@PlaybackService.getMidiFileSlotInfo(slot)

        fun freeMidiFileSlot(slot: Int) =
            this@PlaybackService.freeMidiFileSlot(slot)

        // Recorded MIDI export
        fun getRecordedEventCount(): Int =
            this@PlaybackService.getRecordedEventCount()

        fun writeRecordedMidiFile(filePath: String, ppq: Int, tempo: Int): Boolean =
            this@PlaybackService.writeRecordedMidiFile(filePath, ppq, tempo)
    }

    override fun onCreate() {
        super.onCreate()
        (application as? com.piano.sequencer.PianoApp)?.playbackServiceCreated(this)
        audioManager = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        audioWorker.execute {
            recordingCache = NativeEngineBridge.nativeIsRecording()
            recordingCacheReady = true
            audioRecordingCache = NativeEngineBridge.nativeIsAudioRecording()
        }
        audioWorker.execute { requestAudioFocus() }
        startForeground(NOTIFICATION_ID, buildNotification())
        // Part A: start the 1Hz [perf] logger (daemon; logs while audio plays).
        perfLoggerThread.start()
    }

    override fun onDestroy() {
        // m6: stop the 1Hz [perf] logger daemon. It loops forever (Thread.sleep
        // 1000ms); interrupt() makes the sleep throw InterruptedException, which
        // the loop already handles by breaking out (see perfLoggerThread).
        // Non-blocking — the daemon exits on its own; no join needed.
        perfLoggerThread.interrupt()
        stopForeground(true)
        // Keep direct JNI calls off the service/main thread. Closing output
        // first quiesces Oboe callbacks so recorder stop can drain/finalize.
        audioWorker.execute {
            intentionalStop = true
            startWhenFocusGained = false
            releaseAudioFocus()
            traceAudioOperation("stop:service-destroy") { NativeEngineBridge.nativeStopAudio() }
            if (NativeEngineBridge.nativeIsAudioRecording()) {
                val stopped = NativeEngineBridge.nativeStopAudioRecording()
                if (!stopped) AppLogger.error("PlaybackService", "Audio recording finalization failed during service teardown")
                audioRecordingCache = NativeEngineBridge.nativeIsAudioRecording()
            }
        }
        audioWorker.shutdown()
        super.onDestroy()
        (application as? com.piano.sequencer.PianoApp)?.playbackServiceDestroyed()
    }

    fun startAudio() {
        val result = onAudioWorkerSync<Int?> {
            if (!allowAudioStart(manualStreamCloseState)) {
                AppLogger.warn("PlaybackService", "Audio start refused: manually stopped or closed; restart app to resume playback")
                return@onAudioWorkerSync null
            }
            if (!audioFocusGranted) {
                startWhenFocusGained = true
                requestAudioFocus()
                if (!audioFocusGranted) {
                    AppLogger.warn("PlaybackService", "Audio start refused: audio focus not granted")
                    return@onAudioWorkerSync null
                }
            }
            startWhenFocusGained = false
            intentionalStop = false
            traceAudioOperation("start:user") { NativeEngineBridge.nativeStartAudio() }
        }
        if (result == null) return
        if (result != 0) {
            AppLogger.error("PlaybackService", "Start audio failed: $result")
            mainHandler.post {
                Toast.makeText(this, "Start failed: $result", Toast.LENGTH_SHORT).show()
            }
        } else {
            AppLogger.info("PlaybackService", "Audio started")
            // One-time [perf] init dump now that the stream is live (buffer
            // size, latency, sharing/performance mode, burst, device, SF2 load
            // time are all meaningful). initDump=true adds the init fields.
            logPerfSnapshot(initDump = true)
        }
    }

    // ── [perf] diagnostics (Part A) ──
    // Reads the native diagnostics (atomics / benign ints) and logs ONE line.
    // Called from a worker thread (never the audio callback). The periodic
    // 1Hz logger below calls this while audio is playing, and also emits an
    // event line when the underrun count increases.
    // [perf] diagnostics. Every line carries the base fields + the 1 Hz dynamic
    // fields (clips, midi queue depth). initDump=true (the one-time dump on
    // startAudio) additionally appends the init fields: burst, device info, and
    // the SF2 load time. All reads are atomics/benign ints on a worker thread —
    // never the audio callback.
    fun logPerfSnapshot(initDump: Boolean = false) {
        val rate = NativeEngineBridge.nativeGetSampleRate()
        val bufSize = NativeEngineBridge.nativeGetBufferSizeInFrames()
        val bufCap = NativeEngineBridge.nativeGetBufferCapacityInFrames()
        val latency = NativeEngineBridge.nativeGetLatencyMillis()
        val sharing = NativeEngineBridge.nativeGetSharingMode()
        val perf = NativeEngineBridge.nativeGetPerformanceMode()
        val stream = NativeEngineBridge.nativeGetStreamDiagnostics()
        val autoTune = NativeEngineBridge.nativeIsAutoTune()
        val underruns = NativeEngineBridge.nativeGetUnderrunCount()
        val callbacks = NativeEngineBridge.nativeGetCallbackCount()
        val processed = NativeEngineBridge.nativeGetProcessedFrames()
        val midiDrops = NativeEngineBridge.nativeGetMidiQueueDrops()
        val cmdDrops = NativeEngineBridge.nativeGetSynthCmdQueueDrops()
        val voices = NativeEngineBridge.nativeGetActiveVoices()
        val poly = NativeEngineBridge.nativeGetPolyphony()
        val gain = NativeEngineBridge.nativeGetMasterGain()
        val reverb = NativeEngineBridge.nativeGetReverb()
        val chorus = NativeEngineBridge.nativeGetChorus()
        val interps = NativeEngineBridge.nativeGetInterps()
        // 1 Hz dynamic fields (appended to every line).
        val clips = NativeEngineBridge.nativeGetActiveClipCount()
        val midiQ = NativeEngineBridge.nativeGetMidiQueueDepth()
        val gateHeldUs = NativeEngineBridge.nativeGetWorkerGateHeldMicros()
        val gatedCallbacks = NativeEngineBridge.nativeGetGatedCallbackCount()
        val timing = NativeEngineBridge.nativeTakeCallbackTiming()

        var line = "[perf] rate=${rate}Hz buf=${bufSize}/${bufCap}F lat=${latency}ms " +
            "share=${if (sharing == 0) "Excl" else "Shared"} audio_policy=shared-only perf=$perf stream={$stream} " +
            "autoTune=$autoTune underruns=${if (underruns < 0) "unavailable" else underruns} cb=$callbacks processed=$processed " +
            "midiDrops=$midiDrops cmdDrops=$cmdDrops voices=$voices poly=$poly " +
            "gain=${gain} reverb=$reverb chorus=$chorus interps=$interps " +
            "clips=$clips midi_q=$midiQ gate_us=$gateHeldUs gated_cb=$gatedCallbacks " +
            "diag=${if (timing.getOrElse(5) { 0L } != 0L) "on" else "off"} cb_wall_max_us=${timing.getOrElse(2) { 0L }} " +
            "cb_gap_max_us=${timing.getOrElse(3) { 0L }} cb_over_budget=${timing.getOrElse(4) { 0L }} " +
            "cb_frames=${timing.getOrElse(1) { 0L }} cb_diag_count=${timing.getOrElse(0) { 0L }} " +
            // First callback and every 64 thereafter: synth wall covers renderChannels;
            // engine CPU covers NativeEngine callback body. Stage marker/counts are cumulative progress.
            "engine_sample_count=${timing.getOrElse(6) { 0L }} synth_wall_max_us=${timing.getOrElse(7) { 0L }} " +
            "engine_cpu_max_us=${timing.getOrElse(8) { 0L }} " +
            "cb_enter_total=${timing.getOrElse(9) { 0L }} cb_exit_total=${timing.getOrElse(10) { 0L }} " +
            "cb_stage=${callbackStageName(timing.getOrElse(11) { 0L })} " +
            // Paired breakdown from most recent completed sampled engine callback, in thread-CPU µs.
            "sample_engine_cpu_us=${timing.getOrElse(12) { 0L }} sample_synth_cpu_us=${timing.getOrElse(13) { 0L }} " +
            "sample_instfx_cpu_us=${timing.getOrElse(14) { 0L }} sample_delay_cpu_us=${timing.getOrElse(15) { 0L }} " +
            "sample_bus_cpu_us=${timing.getOrElse(16) { 0L }} sample_mix_cpu_us=${timing.getOrElse(17) { 0L }} " +
            "sample_master_cpu_us=${timing.getOrElse(18) { 0L }} sample_other_cpu_us=${timing.getOrElse(19) { 0L }} " +
            "sample_synth_wall_us=${timing.getOrElse(20) { 0L }} " +
            "cb_frames_min=${timing.getOrElse(21) { 0L }} cb_frames_max=${timing.getOrElse(22) { 0L }}"

        // One-time init dump: append burst + device info + SF2 load time.
        if (initDump) {
            val burst = NativeEngineBridge.nativeGetFramesPerBurst()
            val buildId = try {
                @Suppress("DEPRECATION")
                packageManager.getPackageInfo(packageName, 0).versionName ?: "unknown"
            } catch (_: Exception) {
                "unknown"
            }
            // Build.SOC_MODEL requires API 31; minSdk is 26.
            val soc = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) Build.SOC_MODEL else "unknown"
            line += " build=$buildId burst=$burst model=${Build.MODEL} sdk=${Build.VERSION.SDK_INT} " +
                "soc=$soc cores=${Runtime.getRuntime().availableProcessors()}"
            val sf2Path = NativeEngineBridge.nativeGetSoundFontPath()
            if (sf2Path.isNotEmpty()) {
                val sf2Ms = NativeEngineBridge.nativeGetSf2LoadMs()
                line += " sf2=${sf2Path.substringAfterLast('/')} ${sf2Ms}ms"
            }
        }

        AppLogger.info("PlaybackService", line)
    }

    private fun callbackStageName(stage: Long): String = when (stage) {
        1L -> "ENTER"
        2L -> "ENGINE"
        3L -> "XRUN"
        4L -> "TUNER"
        5L -> "EXIT"
        else -> "IDLE"
    }

    // Periodic 1Hz [perf] logger (daemon thread, worker — NOT the audio
    // callback). Logs a snapshot each second while audio is playing, plus an
    // event line when the underrun count increases.
    private val perfLoggerThread: Thread by lazy {
        Thread {
            var lastUnderruns = 0
            var lastStreamError = 0
            var lastNonPlayingSnapshot: String? = null
            while (true) {
                try {
                    Thread.sleep(1000)
                } catch (e: InterruptedException) {
                    break
                }
                val actualState = NativeEngineBridge.nativeGetActualAudioState()
                val terminalStream = actualState == 12 || actualState == 13 // Closed / Disconnected
                if (!NativeEngineBridge.nativeIsAudioPlaying() || terminalStream) {
                    val state = NativeEngineBridge.nativeGetAudioState()
                    val error = NativeEngineBridge.nativeGetAudioStreamError()
                    if (error != 0 && error != lastStreamError) {
                        AppLogger.warn("PlaybackService", "Oboe stream closed state=$state error=$error")
                    }
                    lastStreamError = error
                    val nonPlaying = "state=$state error=$error focus=$audioFocusGranted " +
                        "startPending=$startWhenFocusGained resumePending=$resumeAfterFocus " +
                        "intentionalStop=$intentionalStop midi_q=${NativeEngineBridge.nativeGetMidiQueueDepth()} " +
                        "cb=${NativeEngineBridge.nativeGetCallbackCount()} processed=${NativeEngineBridge.nativeGetProcessedFrames()} " +
                        "gated_cb=${NativeEngineBridge.nativeGetGatedCallbackCount()} " +
                        "stream={${NativeEngineBridge.nativeGetStreamDiagnostics()}} " +
                        "gate_us=${NativeEngineBridge.nativeGetWorkerGateHeldMicros()}"
                    if (nonPlaying != lastNonPlayingSnapshot) {
                        AppLogger.info("PlaybackService", "Audio non-playing snapshot $nonPlaying")
                        lastNonPlayingSnapshot = nonPlaying
                    }
                    if (com.piano.sequencer.audio.allowRecovery(manualStreamCloseState, terminalStream) && !intentionalStop && audioFocusGranted) {
                        val requestId = recoveryRequestSequence.incrementAndGet()
                        if (recoveryPending.compareAndSet(false, true)) {
                            AppLogger.warn("PlaybackService", "audio_recovery request=$requestId phase=queued cached_state=$state actual_state=$actualState error=$error cb=${NativeEngineBridge.nativeGetCallbackCount()} processed=${NativeEngineBridge.nativeGetProcessedFrames()} midi_q=${NativeEngineBridge.nativeGetMidiQueueDepth()}")
                            try {
                                audioWorker.execute {
                                    AppLogger.info("PlaybackService", "audio_recovery request=$requestId phase=begin thread=${Thread.currentThread().name} cb=${NativeEngineBridge.nativeGetCallbackCount()} processed=${NativeEngineBridge.nativeGetProcessedFrames()} midi_q=${NativeEngineBridge.nativeGetMidiQueueDepth()} ${NativeEngineBridge.nativeGetStreamDiagnostics()}")
                                    var outcome = "skipped"
                                    try {
                                        if (intentionalStop || !audioFocusGranted) {
                                            outcome = "cancelled focus_or_intentional_stop"
                                            return@execute
                                        }
                                        if (manualStreamCloseState.isSuspendedByUser()) {
                                            outcome = "suppressed manual stream stop/close"
                                            return@execute
                                        }
                                        val open = openAudioOnWorker("open:recovery")
                                        if (open == 0) {
                                            val start = traceAudioOperation("start:recovery") { NativeEngineBridge.nativeStartAudio() }
                                            outcome = "open=0 start=$start"
                                        } else {
                                            outcome = "open=$open"
                                        }
                                    } finally {
                                        try {
                                            AppLogger.info("PlaybackService", "audio_recovery request=$requestId phase=end outcome=$outcome thread=${Thread.currentThread().name} cb=${NativeEngineBridge.nativeGetCallbackCount()} processed=${NativeEngineBridge.nativeGetProcessedFrames()} midi_q=${NativeEngineBridge.nativeGetMidiQueueDepth()} state=${NativeEngineBridge.nativeGetAudioState()} ${NativeEngineBridge.nativeGetStreamDiagnostics()}")
                                        } finally {
                                            recoveryPending.set(false)
                                        }
                                    }
                                }
                            } catch (e: java.util.concurrent.RejectedExecutionException) {
                                recoveryPending.set(false)
                                AppLogger.warn("PlaybackService", "audio_recovery request=$requestId phase=enqueue-failed reason=${e.javaClass.simpleName}")
                            }
                        } else {
                            AppLogger.info("PlaybackService", "audio_recovery request=$requestId phase=coalesced reason=prior-request-pending")
                        }
                    }
                    lastUnderruns = 0
                    continue
                }
                logPerfSnapshot()
                val underruns = NativeEngineBridge.nativeGetUnderrunCount()
                if (underruns >= 0 && underruns > lastUnderruns) {
                    AppLogger.warn("PlaybackService", "[perf] UNDERRUN: total=$underruns")
                }
                lastUnderruns = underruns
            }
        }.apply { isDaemon = true; name = "perf-logger" }
    }

    fun isAudioPlaying(): Boolean = NativeEngineBridge.nativeIsAudioPlaying()

    // Direct JNI passthroughs. Call only from a worker thread. Native assumes
    // ownership of fd iff start returns true; on false the caller closes it.
    fun startAudioRecording(fd: Int): Boolean {
        val started = NativeEngineBridge.nativeStartAudioRecording(fd)
        if (started) audioRecordingCache = true
        return started
    }

    fun stopAudioRecording(): Boolean {
        val stopped = NativeEngineBridge.nativeStopAudioRecording()
        if (stopped) audioRecordingCache = false
        return stopped
    }

    fun isAudioRecording(): Boolean {
        val recording = NativeEngineBridge.nativeIsAudioRecording()
        audioRecordingCache = recording
        return recording
    }

    fun audioRecordingState(): Int = NativeEngineBridge.nativeGetAudioRecordingState()

    fun isEngineInitialized(): Boolean = NativeEngineBridge.nativeIsEngineInitialized()

    private fun configureFirstOpenProfile(): Boolean {
        val requested = DiagnosticsProfile.load(getSharedPreferences("piano_prefs", MODE_PRIVATE))
        val result = applyProfileBeforeFirstOpen(profileActivation, requested) { api, rate, callbackFrames ->
            NativeEngineBridge.nativeConfigureDiagnosticAudioProfile(api, rate, callbackFrames)
        }
        val active = profileActivation.activeProfile()
        val decision = com.piano.sequencer.audio.profileLogSnapshot(requested, active, result)
        val activeProfileText = decision.active?.let { "${it.api.storedValue}/${it.sampleRate.storedValue}/callback=${it.callbackFrames}" } ?: "unknown"
        AppLogger.info("PlaybackService", "Audio diagnostic profile requested_api=${decision.requested.api.storedValue} requested_rate=${decision.requested.sampleRate.storedValue} requested_callback=${decision.requested.callbackFrames} decision=${decision.decision} active_profile=$activeProfileText active_now=${com.piano.sequencer.audio.isProfileActuallyActive(decision.decision)}")
        return com.piano.sequencer.audio.isProfileConfigurationAccepted(result)
    }

    fun openAudio(): Int = onAudioWorkerSync {
        if (!allowAudioOpen(manualStreamCloseState)) return@onAudioWorkerSync -1001
        if (!configureFirstOpenProfile()) {
            AppLogger.error("PlaybackService", "Audio open refused: diagnostic profile was not accepted by native stream")
            return@onAudioWorkerSync -1002
        }
        traceAudioOperation("open:activity") { NativeEngineBridge.nativeOpenAudio() }
    }

    private fun openAudioOnWorker(operation: String): Int {
        if (!configureFirstOpenProfile()) return -1002
        return traceAudioOperation(operation) { NativeEngineBridge.nativeOpenAudio() }
    }

    /** Menu-facing backend operation. Closes Oboe only; engine/SF2/preferences remain alive. */
    fun closeAudioStreamForDiagnostics(): AudioStreamCloseResult = onAudioWorkerSync {
        if (!canStopOrCloseForDiagnostics(NativeEngineBridge.nativeIsAudioRecording())) {
            return@onAudioWorkerSync AudioStreamCloseResult(false, "Stop audio recording before closing stream", diagnosticSnapshot())
        }
        intentionalStop = true
        startWhenFocusGained = false
        recoveryPending.set(false)
        var stop = -1
        var closeFailure: Throwable? = null
        try {
            markManualCloseBeforeNativeClose(manualStreamCloseState,
                { stop = traceAudioOperation("stop:diagnostic-close") { NativeEngineBridge.nativeStopAudio() } },
                { NativeEngineBridge.nativeCloseAudioForDiagnostics() })
        } catch (failure: Throwable) {
            closeFailure = failure
            AppLogger.error("PlaybackService", "Audio diagnostic close threw ${failure.javaClass.simpleName}")
        }
        val actual = NativeEngineBridge.nativeGetActualAudioState()
        val diagnostics = NativeEngineBridge.nativeGetStreamDiagnostics()
        val closed = closeFailure == null && actual == 12
        AppLogger.info("PlaybackService", "Audio diagnostic close complete stop=$stop actual_state=$actual close_failure=${closeFailure?.javaClass?.simpleName ?: "none"} focus_retained=$audioFocusGranted $diagnostics")
        AudioStreamCloseResult(closed, if (closed) "Audio stream closed; app state retained" else "Audio stream close failed: state=$actual", diagnosticSnapshot())
    }

    /** Stop output but retain open stream, NativeEngine, SoundFont, and focus. */
    fun stopAudioStreamForDiagnostics(): AudioStreamCloseResult = onAudioWorkerSync {
        if (!canStopOrCloseForDiagnostics(NativeEngineBridge.nativeIsAudioRecording())) {
            return@onAudioWorkerSync AudioStreamCloseResult(false, "Stop audio recording before stopping stream", diagnosticSnapshot())
        }
        intentionalStop = true
        startWhenFocusGained = false
        resumeAfterFocus = false
        recoveryPending.set(false)
        var stop = -1
        var failure: Throwable? = null
        try {
            markManualStopBeforeNativeStop(manualStreamCloseState) {
                stop = traceAudioOperation("stop:diagnostic-stop") { NativeEngineBridge.nativeStopAudio() }
            }
        } catch (error: Throwable) {
            failure = error
            AppLogger.error("PlaybackService", "Audio diagnostic stop threw ${error.javaClass.simpleName}")
        }
        val actual = NativeEngineBridge.nativeGetActualAudioState()
        val stopped = failure == null && stop == 0
        val snapshot = diagnosticSnapshot()
        AppLogger.info("PlaybackService", "Audio diagnostic stop complete stop=$stop actual_state=$actual focus_retained=$audioFocusGranted failure=${failure?.javaClass?.simpleName ?: "none"} ${snapshot.streamDiagnostics}")
        AudioStreamCloseResult(stopped, if (stopped) "Audio stopped; stream and app state retained" else "Audio stop failed: result=$stop state=$actual", snapshot)
    }

    private fun diagnosticSnapshot(): AudioDiagnosticSnapshot {
        val metrics = NativeEngineBridge.nativeGetMasterAudioMetrics()
        return AudioDiagnosticSnapshot(
        NativeEngineBridge.nativeGetActualAudioState(), audioFocusGranted,
        manualStreamCloseState.isClosedByUser(), NativeEngineBridge.nativeGetStreamDiagnostics(),
        manualStreamCloseState.isStoppedByUser(),
        NativeEngineBridge.nativeGetSampleRate(), NativeEngineBridge.nativeGetBufferCapacityInFrames(), NativeEngineBridge.nativeGetDeviceId(),
        NativeEngineBridge.nativeGetUnderrunCount(),
        masterSamplePeak = metrics?.getOrNull(0)?.div(1_000_000.0)?.toFloat(),
        masterBlockRms = metrics?.getOrNull(1)?.div(1_000_000.0)?.toFloat(),
        preLimiterClipSamples = metrics?.getOrNull(2),
        nonFiniteSamples = metrics?.getOrNull(3),
        )
    }

    fun resetMasterDiagnostics(): Boolean = onAudioWorkerSync { NativeEngineBridge.nativeResetMasterDiagnostics() }

    fun getAudioDiagnosticStreamSnapshot(): AudioDiagnosticSnapshot = onAudioWorkerSync {
        diagnosticSnapshot()
    }

    fun getAudioDiagnosticStreamSnapshotAsync(callback: (AudioDiagnosticSnapshot, Boolean) -> Unit) {
        audioWorker.execute { val value = diagnosticSnapshot(); val focus = audioFocusGranted; mainHandler.post { callback(value, focus) } }
    }

    /** Explicit diagnostic resume only; closed streams reopen without changing engine/profile. */
    fun resumeAudioAfterDiagnostics(callback: (Boolean, String) -> Unit) {
        audioWorker.execute {
            val streamState = NativeEngineBridge.nativeGetActualAudioState()
            if (streamState != 12 && streamState != 13 && manualStreamCloseState.isStoppedByUser()) {
                // Stream remains open after Stop; same-rate/capacity checks still gate start.
            }
            if (NativeEngineBridge.nativeIsAudioRecording()) {
                mainHandler.post { callback(false, "Stop audio recording before resuming") }
                return@execute
            }
            if (!audioFocusGranted) requestAudioFocus()
            if (!audioFocusGranted) {
                mainHandler.post { callback(false, "Audio resume failed: audio focus not granted") }
                return@execute
            }
            val reopening = streamState == 12 || streamState == 13
            if (reopening && !NativeEngineBridge.nativeIsEngineInitialized()) {
                mainHandler.post { callback(false, "restart required: audio engine is not initialized") }
                return@execute
            }
            if (reopening) {
                val openResult = traceAudioOperation("open:diagnostic-reopen") { NativeEngineBridge.nativeReopenAudioForDiagnostics() }
                if (openResult != 0) {
                    mainHandler.post { callback(false, "Audio reopen failed: $openResult") }
                    return@execute
                }
            }
            val rate = NativeEngineBridge.nativeGetSampleRate()
            val capacity = NativeEngineBridge.nativeGetBufferCapacityInFrames()
            val decision = com.piano.sequencer.audio.diagnosticReopenDecision(
                NativeEngineBridge.nativeIsEngineInitialized(), NativeEngineBridge.nativeGetEngineSampleRate(), rate,
                NativeEngineBridge.nativeGetMaxSynthFrames(), capacity,
            )
            if (!decision.allowed) {
                if (reopening) NativeEngineBridge.nativeCloseAudioForDiagnostics()
                mainHandler.post { callback(false, decision.reason) }
                return@execute
            }
            manualStreamCloseState.clearForDiagnosticResume()
            val result = traceAudioOperation(if (reopening) "start:diagnostic-reopen" else "start:diagnostic-resume") { NativeEngineBridge.nativeStartAudio() }
            if (result != 0) {
                // Keep manual suspension honest after failed explicit start.
                if (reopening) manualStreamCloseState.close() else manualStreamCloseState.stop()
            }
            val message = if (result == 0) "Audio resumed" else "Audio resume failed: $result"
            AppLogger.info("PlaybackService", message)
            mainHandler.post { callback(result == 0, message) }
        }
    }

    fun isAudioManuallySuspendedForDiagnostics(): Boolean = manualStreamCloseState.isSuspendedByUser()

    fun stopAudioForMaintenance() {
        onAudioWorkerSync {
            intentionalStop = true
            traceAudioOperation("stop:maintenance") { NativeEngineBridge.nativeStopAudio() }
        }
        AppLogger.info("PlaybackService", "Audio stopped for maintenance")
    }

    /** Stop recovery/start paths and audio before explicit process termination. */
    fun prepareForExplicitExit(onStopped: () -> Unit) {
        audioWorker.execute {
            intentionalStop = true
            startWhenFocusGained = false
            val result = traceAudioOperation("stop:explicit-exit") { NativeEngineBridge.nativeStopAudio() }
            if (result != 0) AppLogger.warn("PlaybackService", "Audio stop during explicit exit returned $result; process termination will release stream")
            onStopped()
        }
    }

    fun restartAfterMaintenance() {
        onAudioWorkerSync {
            if (manualStreamCloseState.isSuspendedByUser()) return@onAudioWorkerSync
            if (!audioFocusGranted) return@onAudioWorkerSync
            intentionalStop = false
            val open = openAudioOnWorker("open:maintenance-resume")
            if (open != 0) { AppLogger.warn("PlaybackService", "Audio reopen failed: $open"); return@onAudioWorkerSync }
            val result = traceAudioOperation("start:maintenance-resume") { NativeEngineBridge.nativeStartAudio() }
            AppLogger.info("PlaybackService", "Audio restart result=$result")
        }
    }

    fun initEngine(sampleRate: Int, bufferSize: Int): Boolean =
        NativeEngineBridge.nativeInitEngine(sampleRate, bufferSize)

    fun loadSoundFont(filePath: String): Int = NativeEngineBridge.nativeLoadSoundFont(filePath)
    fun noteOn(channel: Int, note: Int, velocity: Int) =
        NativeEngineBridge.nativeNoteOn(channel, note, velocity)

    fun noteOff(channel: Int, note: Int) = NativeEngineBridge.nativeNoteOff(channel, note)

    fun panic() {
        com.piano.sequencer.midi.HeldMidiNotes.process.clear()
        NativeEngineBridge.nativePanic()
    }

    fun sendMidiMessage(status: Int, data1: Int, data2: Int) =
        NativeEngineBridge.nativeSendMidiMessage(status, data1, data2)

    /**
     * Programmatic (non-keyboard) MIDI: same as [sendMidiMessage] but marked
     * non-live via a non-zero [timestamp]. The synth plays the event without
     * touching the held-note bitmap, so a subsequent note-off re-arms a keyboard
     * note still held on the same (channel, note) instead of silencing it.
     */
    fun sendMidiMessageTimed(status: Int, data1: Int, data2: Int, timestamp: Long) =
        NativeEngineBridge.nativeSendMidiMessageTimed(status, data1, data2, timestamp)

    fun setMasterGain(gain: Float) = NativeEngineBridge.nativeSetMasterGain(gain)

    // ── Audio mixer (master → group → instrument) ──
    // Direct JNI passthroughs; per AGENTS.md invoke from a worker thread.
    // The parameter writes are atomic, so they are safe on any thread.
    fun setMixerMasterLevel(level: Float) = NativeEngineBridge.nativeSetMixerMasterLevel(level)
    fun getMixerMasterLevel(): Float = NativeEngineBridge.nativeGetMixerMasterLevel()
    fun setMixerMasterMute(mute: Boolean) {
        NativeEngineBridge.nativeSetMixerMasterMute(mute)
        if (mute) flushLiveNotes()
    }    fun isMixerMasterMuted(): Boolean = NativeEngineBridge.nativeIsMixerMasterMuted()
    fun setMixerInstrumentLevel(channel: Int, level: Float) =
        NativeEngineBridge.nativeSetMixerInstrumentLevel(channel, level)
    fun getMixerInstrumentLevel(channel: Int): Float =
        NativeEngineBridge.nativeGetMixerInstrumentLevel(channel)
    fun setMixerInstrumentMute(channel: Int, mute: Boolean) {
        NativeEngineBridge.nativeSetMixerInstrumentMute(channel, mute)
        if (mute) flushLiveNotes()
    }
    fun isMixerInstrumentMuted(channel: Int): Boolean =
        NativeEngineBridge.nativeIsMixerInstrumentMuted(channel)
    fun setMixerGroupLevel(group: Int, level: Float) =
        NativeEngineBridge.nativeSetMixerGroupLevel(group, level)
    fun getMixerGroupLevel(group: Int): Float = NativeEngineBridge.nativeGetMixerGroupLevel(group)
    fun setMixerGroupMute(group: Int, mute: Boolean) {
        NativeEngineBridge.nativeSetMixerGroupMute(group, mute)
        if (mute) flushLiveNotes()
    }

    /**
     * All-notes-off on every channel (CC 123 + CC 120, synth-wide). On mute
     * the ladder stops accepting the channel's DRY signal immediately, but
     * notes already inside the synth keep producing until released — without
     * this flush a mute pressed mid-note kept a quiet but audible voice
     * (owner report 24.12: "замютил дорожки ... всё равно слышал, тихо но
     * слышно"). The sequencer keeps sending its timeline, so on unmute
     * notes struck from then on sound normally; a note held across the mute
     * needs a re-trigger, the standard trade-off of a pre-fader mute.
     * Enqueued, realtime-safe.
     */
    private fun flushLiveNotes() {
        for (ch in 0 until 16) {
            NativeEngineBridge.nativeSendMidiMessage(0xB0 + ch, 123, 0)
            NativeEngineBridge.nativeSendMidiMessage(0xB0 + ch, 120, 0)
        }
    }
    fun isMixerGroupMuted(group: Int): Boolean = NativeEngineBridge.nativeIsMixerGroupMuted(group)
    fun isMixerBypassed(): Boolean = NativeEngineBridge.nativeIsMixerBypassed()
    fun getMasterPeakMeter(): Float = NativeEngineBridge.nativeGetMasterPeakMeter()
    fun getMixerGroupPeak(group: Int): Float = NativeEngineBridge.nativeGetMixerGroupPeak(group)
    fun getMixerInstrumentPeak(channel: Int): Float =
        NativeEngineBridge.nativeGetMixerInstrumentPeak(channel)

    fun getUnderrunCount(): Int = NativeEngineBridge.nativeGetUnderrunCount()

    fun setPolyphony(value: Int) = NativeEngineBridge.nativeSetPolyphony(value)
    fun getPolyphony(): Int = NativeEngineBridge.nativeGetPolyphony()
    fun getMasterGain(): Float = NativeEngineBridge.nativeGetMasterGain()

    // ── Master effect chain (LSP) — worker thread only ──
    // dlopen + LADSPA instantiate happen in loadMasterEffectBundle(); the
    // parameter setters are atomic but, per AGENTS.md, all PlaybackService
    // methods are direct JNI calls and must be invoked off the main thread.
    fun loadMasterEffectBundle(soPath: String): Int =
        NativeEngineBridge.nativeLoadMasterEffectBundle(soPath)
    fun isMasterEffectChainAvailable(): Boolean =
        NativeEngineBridge.nativeIsMasterEffectChainAvailable()
    fun getMasterEffectCount(): Int =
        NativeEngineBridge.nativeGetMasterEffectCount()
    fun setMasterEffectEnabled(slot: Int, enabled: Boolean) =
        NativeEngineBridge.nativeSetMasterEffectEnabled(slot, enabled)
    fun isMasterEffectEnabled(slot: Int): Boolean =
        NativeEngineBridge.nativeIsMasterEffectEnabled(slot)
    fun isMasterEffectAvailable(slot: Int): Boolean =
        NativeEngineBridge.nativeIsMasterEffectAvailable(slot)
    /** Worker-thread snapshot; linear amplitude [inL,inR,outL,outR,GRL,GRR], NaN when unavailable. */
    fun getMasterEffectMeterSnapshot(slot: Int): FloatArray? =
        NativeEngineBridge.nativeGetMasterEffectMeterSnapshot(slot)
    fun setSpectrumCaptureEnabled(enabled: Boolean) = NativeEngineBridge.nativeSetSpectrumCaptureEnabled(enabled)
    fun readSpectrumCapture(output: FloatArray, maxFrames: Int): Int = NativeEngineBridge.nativeReadSpectrumCapture(output, maxFrames)
    fun getSpectrumCaptureDropped(): Int = NativeEngineBridge.nativeGetSpectrumCaptureDropped()
    fun setMasterEffectParameter(slot: Int, parameterId: Int, value: Float) =
        NativeEngineBridge.nativeSetMasterEffectParameter(slot, parameterId, value)
    fun getMasterEffectParameter(slot: Int, parameterId: Int): Float =
        NativeEngineBridge.nativeGetMasterEffectParameter(slot, parameterId)
    fun getMasterEffectStableId(slot: Int): String =
        NativeEngineBridge.nativeGetMasterEffectStableId(slot)
    fun getMasterEffectLoadError(): String =
        NativeEngineBridge.nativeGetMasterEffectLoadError()
    fun getMasterEffectParamCount(slot: Int): Int =
        NativeEngineBridge.nativeGetMasterEffectParamCount(slot)
    fun getMasterEffectParamInfo(slot: Int, index: Int): FloatArray? =
        NativeEngineBridge.nativeGetMasterEffectParamInfo(slot, index)
    fun getMasterEffectParamName(slot: Int, index: Int): String =
        NativeEngineBridge.nativeGetMasterEffectParamName(slot, index)

    // Instrument effects: direct JNI calls, worker-thread only. Effect IDs are stable strings, never UI indices.
    fun loadInstrumentEffectBundle(soPath: String): Int = NativeEngineBridge.nativeLoadInstrumentEffectBundle(soPath)
    fun setInstrumentRackEnabled(channel: Int, enabled: Boolean): Boolean {
        val ok = NativeEngineBridge.nativeSetInstrumentRackEnabled(channel, enabled)
        if (ok) com.piano.sequencer.EffectStateRestore.persistInstrumentRack(this, channel, enabled)
        return ok
    }
    fun setInstrumentRackEnabled(setId: String, localChannel: Int, enabled: Boolean): Boolean {
        val absolute = resolveInstrumentChannel(setId, localChannel) ?: return false
        val ok = NativeEngineBridge.nativeSetInstrumentRackEnabled(absolute, enabled)
        if (ok) com.piano.sequencer.EffectStateRestore.persistInstrumentRack(this, setId, localChannel, enabled)
        return ok
    }
    fun isInstrumentRackEnabled(channel: Int): Boolean = NativeEngineBridge.nativeIsInstrumentRackEnabled(channel)
    fun isInstrumentRackEnabled(setId: String, localChannel: Int): Boolean = resolveInstrumentChannel(setId, localChannel)?.let { NativeEngineBridge.nativeIsInstrumentRackEnabled(it) } ?: false
    fun setInstrumentEffectEnabled(channel: Int, effectId: String, enabled: Boolean): Boolean {
        val ok = NativeEngineBridge.nativeSetInstrumentEffectEnabled(channel, effectId, enabled)
        if (ok) com.piano.sequencer.EffectStateRestore.persistInstrumentEffect(this, channel, effectId, enabled)
        return ok
    }
    fun setInstrumentEffectEnabled(setId: String, localChannel: Int, effectId: String, enabled: Boolean): Boolean {
        val absolute = resolveInstrumentChannel(setId, localChannel) ?: return false
        val ok = NativeEngineBridge.nativeSetInstrumentEffectEnabled(absolute, effectId, enabled)
        if (ok) com.piano.sequencer.EffectStateRestore.persistInstrumentEffect(this, setId, localChannel, effectId, enabled)
        return ok
    }
    fun isInstrumentEffectEnabled(channel: Int, effectId: String): Boolean = NativeEngineBridge.nativeIsInstrumentEffectEnabled(channel, effectId)
    fun isInstrumentEffectEnabled(setId: String, localChannel: Int, effectId: String): Boolean = resolveInstrumentChannel(setId, localChannel)?.let { NativeEngineBridge.nativeIsInstrumentEffectEnabled(it, effectId) } ?: false
    fun isInstrumentEffectAvailable(channel: Int, effectId: String): Boolean = NativeEngineBridge.nativeIsInstrumentEffectAvailable(channel, effectId)
    fun setInstrumentEffectParameter(channel: Int, effectId: String, parameterId: Int, value: Float): Boolean {
        val ok = NativeEngineBridge.nativeSetInstrumentEffectParameter(channel, effectId, parameterId, value)
        if (ok) com.piano.sequencer.EffectStateRestore.persistInstrumentParameter(this, channel, effectId, parameterId, value)
        return ok
    }
    fun setInstrumentEffectParameter(setId: String, localChannel: Int, effectId: String, parameterId: Int, value: Float): Boolean {
        val absolute = resolveInstrumentChannel(setId, localChannel) ?: return false
        val ok = NativeEngineBridge.nativeSetInstrumentEffectParameter(absolute, effectId, parameterId, value)
        if (ok) com.piano.sequencer.EffectStateRestore.persistInstrumentParameter(this, setId, localChannel, effectId, parameterId, value)
        return ok
    }
    fun getInstrumentEffectParameter(channel: Int, effectId: String, parameterId: Int): Float = NativeEngineBridge.nativeGetInstrumentEffectParameter(channel, effectId, parameterId)
    fun getInstrumentEffectParameter(setId: String, localChannel: Int, effectId: String, parameterId: Int): Float = resolveInstrumentChannel(setId, localChannel)?.let { NativeEngineBridge.nativeGetInstrumentEffectParameter(it, effectId, parameterId) } ?: Float.NaN
    fun getInstrumentEffectParamCount(effectId: String): Int = NativeEngineBridge.nativeGetInstrumentEffectParamCount(effectId)
    fun getInstrumentEffectParamInfo(effectId: String, index: Int): FloatArray? = NativeEngineBridge.nativeGetInstrumentEffectParamInfo(effectId, index)
    fun getInstrumentEffectParamName(effectId: String, index: Int): String = NativeEngineBridge.nativeGetInstrumentEffectParamName(effectId, index)
    /**
     * Guitar rig live-swap status (effectId "guitar.rig"; other ids map to the
     * BadChannel code). Direct JNI passthrough like the sibling instrument
     * effect methods — invoke from worker threads. Packed int: bits 0-3 =
     * status code (0 Ok, 1 BusySwapInFlight, 2 BusyControl, 3 BuildFailed,
     * 4 AllocationFailed, 5 BadChannel), bits 4-31 = monotonic supersededCount
     * saturated to 0x0FFFFFFF (docs/guitar-fx-port.md §Live rig swap).
     */
    fun getGuitarRigStatus(channel: Int, effectId: String): Int =
        NativeEngineBridge.nativeGetGuitarRigStatus(channel, effectId)
    /** Shared FX control methods are direct JNI calls; invoke only from worker threads. */
    fun setSharedFxParameter(scope: String, parameterId: Int, value: Float): Boolean =
        NativeEngineBridge.nativeSetSharedFxParameter(scope, parameterId, value)
    fun getSharedFxParameter(scope: String, parameterId: Int): Float =
        NativeEngineBridge.nativeGetSharedFxParameter(scope, parameterId)
    fun getSharedFxParamInfo(scope: String, parameterId: Int): FloatArray? =
        NativeEngineBridge.nativeGetSharedFxParamInfo(scope, parameterId)
    fun isSharedFxAvailable(scope: String): Boolean = NativeEngineBridge.nativeIsSharedFxAvailable(scope)
    fun setDelaySend(channel: Int, level: Float): Boolean = NativeEngineBridge.nativeSetDelaySend(channel, level)
    fun getDelaySend(channel: Int): Float = NativeEngineBridge.nativeGetDelaySend(channel)
    fun resetSharedDelay(): Boolean = NativeEngineBridge.nativeResetSharedDelay()
    fun setInstrumentDelayParameter(channel: Int, parameterId: Int, value: Float): Boolean {
        val ok = NativeEngineBridge.nativeSetInstrumentDelayParameter(channel, parameterId, value)
        if (ok) com.piano.sequencer.EffectStateRestore.persistInstrumentDelay(this, channel, parameterId, value)
        else AppLogger.warn("PlaybackService", "Instrument delay setter rejected channel=$channel id=$parameterId")
        return ok
    }
    fun setInstrumentDelayParameter(setId: String, localChannel: Int, parameterId: Int, value: Float): Boolean {
        val absolute = resolveInstrumentChannel(setId, localChannel) ?: return false
        val ok = NativeEngineBridge.nativeSetInstrumentDelayParameter(absolute, parameterId, value)
        if (ok) com.piano.sequencer.EffectStateRestore.persistInstrumentDelay(this, setId, localChannel, parameterId, value)
        return ok
    }
    fun getInstrumentDelayParameter(channel: Int, parameterId: Int): Float = NativeEngineBridge.nativeGetInstrumentDelayParameter(channel, parameterId)
    fun getInstrumentDelayParameter(setId: String, localChannel: Int, parameterId: Int): Float = resolveInstrumentChannel(setId, localChannel)?.let { NativeEngineBridge.nativeGetInstrumentDelayParameter(it, parameterId) } ?: Float.NaN
    fun getInstrumentDelayParamInfo(parameterId: Int): FloatArray? = NativeEngineBridge.nativeGetInstrumentDelayParamInfo(parameterId)
    fun isInstrumentDelayAvailable(): Boolean = NativeEngineBridge.nativeIsInstrumentDelayAvailable()
    fun resetInstrumentDelay(channel: Int): Boolean = NativeEngineBridge.nativeResetInstrumentDelay(channel)
    /** Worker-only reset before a new file-set identity claims its absolute 16-channel range. */
    fun resetInstrumentSetRange(setId: String): Boolean {
        val set = com.piano.sequencer.midi.FileInstrumentSetStore.get(this).all().firstOrNull { it.id == setId } ?: return false
        if (set.channelBase !in 16..112 || set.channelBase % 16 != 0) return false
        return resetInstrumentChannelRange(set.channelBase, 16)
    }
    fun resetInstrumentChannelRange(first: Int, count: Int): Boolean =
        first in 16..112 && first % 16 == 0 && count == 16 && NativeEngineBridge.nativeResetInstrumentChannelRange(first, count)
    private fun resolveInstrumentChannel(setId: String, local: Int): Int? {
        val base = if (setId == com.piano.sequencer.midi.MAIN_INSTRUMENT_SET_ID) null else
            com.piano.sequencer.midi.FileInstrumentSetStore.get(this).all().firstOrNull { it.id == setId }?.channelBase ?: return null
        return com.piano.sequencer.midi.resolveInstrumentIdentityChannel(setId, local, base).takeIf { it in 0..127 }
    }
    fun getInstrumentEffectLatencyFrames(channel: Int, effectId: String): Int =
        NativeEngineBridge.nativeGetInstrumentEffectLatencyFrames(channel, effectId)
    fun getInstrumentEffectLatencyMillis(channel: Int, effectId: String): Float {
        val rate = NativeEngineBridge.nativeGetSampleRate()
        return if (rate > 0) getInstrumentEffectLatencyFrames(channel, effectId) * 1000f / rate else 0f
    }

    // Reverb / Chorus / Interpolation (Fix #10-12). Worker thread only.
    fun setReverb(on: Boolean) = NativeEngineBridge.nativeSetReverb(on)
    fun setChorus(on: Boolean) = NativeEngineBridge.nativeSetChorus(on)
    fun setInterps(method: Int) = NativeEngineBridge.nativeSetInterps(method)
    fun getReverb(): Int = NativeEngineBridge.nativeGetReverb()
    fun getChorus(): Int = NativeEngineBridge.nativeGetChorus()
    fun getInterps(): Int = NativeEngineBridge.nativeGetInterps()

    // Sample-rate coordination (Fix #3). getSampleRate returns the ACTUAL Oboe
    // stream rate (device rate) so it can be passed to initEngine/updateSampleRate.
    fun getSampleRate(): Int = NativeEngineBridge.nativeGetSampleRate()
    fun updateSampleRate(sampleRate: Int) = NativeEngineBridge.nativeUpdateSampleRate(sampleRate)

    // Oboe buffer size control (Fix #4). Worker thread only.
    fun setAutoTune(autoTune: Boolean) = NativeEngineBridge.nativeSetAutoTune(autoTune)
    fun isAutoTune(): Boolean = NativeEngineBridge.nativeIsAutoTune()
    fun setBufferSizeInFrames(frames: Int): Int = NativeEngineBridge.nativeSetBufferSizeInFrames(frames)

    // Diagnostics (Part A). Worker thread only — never the audio callback.
    fun getActiveVoices(): Int = NativeEngineBridge.nativeGetActiveVoices()
    fun getChannelActivityMask(): Int = NativeEngineBridge.nativeGetChannelActivityMask()
    fun getProcessedFrames(): Long = NativeEngineBridge.nativeGetProcessedFrames()
    fun getCallbackCount(): Long = NativeEngineBridge.nativeGetCallbackCount()
    fun getMidiQueueDrops(): Int = NativeEngineBridge.nativeGetMidiQueueDrops()
    fun getSynthCmdQueueDrops(): Int = NativeEngineBridge.nativeGetSynthCmdQueueDrops()
    fun getMidiQueueDepth(): Int = NativeEngineBridge.nativeGetMidiQueueDepth()
    fun getLiveMidiQueueDepth(): Int = NativeEngineBridge.nativeGetLiveMidiQueueDepth()
    fun getBufferSizeInFrames(): Int = NativeEngineBridge.nativeGetBufferSizeInFrames()
    fun getBufferCapacityInFrames(): Int = NativeEngineBridge.nativeGetBufferCapacityInFrames()
    fun getLatencyMillis(): Int = NativeEngineBridge.nativeGetLatencyMillis()
    fun getSharingMode(): Int = NativeEngineBridge.nativeGetSharingMode()
    fun getPerformanceMode(): Int = NativeEngineBridge.nativeGetPerformanceMode()

    fun unloadSoundFonts() = NativeEngineBridge.nativeUnloadSoundFonts()
    fun unloadSoundFont(sfId: Int): Boolean = NativeEngineBridge.nativeUnloadSoundFont(sfId)
    fun getSoundFontCount(): Int = NativeEngineBridge.nativeGetSoundFontCount()
    fun getSoundFontPath(): String = NativeEngineBridge.nativeGetSoundFontPath()
    fun getLoadedSoundFonts(): String = NativeEngineBridge.nativeGetLoadedSoundFonts()

    // Instrument assignment (16 MIDI channels)
    fun getInstruments(): String = NativeEngineBridge.nativeGetInstruments()
    fun setChannelProgram(channel: Int, bank: Int, program: Int): Boolean =
        NativeEngineBridge.nativeSetChannelProgram(channel, bank, program)
    fun getChannelProgram(channel: Int): Int = NativeEngineBridge.nativeGetChannelProgram(channel)
    fun setChannelVolume(channel: Int, value: Int): Boolean = NativeEngineBridge.nativeSetChannelVolume(channel, value.coerceIn(0, 127))
    fun setChannelRelease(channel: Int, value: Float): Boolean = NativeEngineBridge.nativeSetChannelRelease(channel, value)
    fun getChannelRelease(channel: Int): Float = NativeEngineBridge.nativeGetChannelRelease(channel)
    fun setChannelVibrato(channel: Int, enabled: Boolean, rateHz: Float, depthCents: Float, delayMs: Float): Boolean =
        NativeEngineBridge.nativeSetChannelVibrato(channel, enabled, rateHz, depthCents, delayMs)
    fun getChannelVibrato(channel: Int): FloatArray? = NativeEngineBridge.nativeGetChannelVibrato(channel)
    fun getChannelVolume(channel: Int): Int = NativeEngineBridge.nativeGetChannelVolume(channel)

    // Recording control
    fun startRecording() { NativeEngineBridge.nativeStartRecording(); recordingCache = true }
    fun stopRecording() { NativeEngineBridge.nativeStopRecording(); recordingCache = false }
    fun isRecording(): Boolean = recordingCache
    fun recordingSnapshot(): Boolean = recordingCache
    fun recordingAllowsTriggers(): Boolean = recordingCacheReady && !recordingCache
    fun refreshRecordingCache() {
        recordingCacheReady = false
        audioWorker.execute {
            recordingCache = NativeEngineBridge.nativeIsRecording()
            recordingCacheReady = true
        }
    }
    fun setRecordArmed(trackId: Int, armed: Boolean) =
        NativeEngineBridge.nativeSetRecordArmed(trackId, armed)
    fun setOverdub(overdub: Boolean) = NativeEngineBridge.nativeSetOverdub(overdub)

    // Transport getters (for export)
    fun getBPM(): Double = NativeEngineBridge.nativeGetBPM()
    fun getPpq(): Int = NativeEngineBridge.nativeGetPpq()

    // MIDI file slot playback
    // NOTE: call from a worker thread, never the main thread.
    // loadMidiFileSlot does blocking file I/O + parse (tens of ms).
    fun loadMidiFileSlot(slot: Int, filePath: String, tempo: Double, loop: Boolean, selectedTracks: IntArray, trackChannels: IntArray, startAfterLoad: Boolean): Int =
        NativeEngineBridge.nativeLoadMidiFileSlot(slot, filePath, tempo, loop, selectedTracks, trackChannels, startAfterLoad)

    /**
     * Load a slot's PCM, preferring the on-disk cache written at import
     * (native file read — no MediaCodec, no Java heap copy). Missing or stale
     * cache falls back to a live decode and re-caches best-effort.
     * Decode/upload are blocking; caller must use a worker thread.
     */
    fun loadMp3Slot(slot: Int, path: String): String? {
        val mp3 = java.io.File(path)
        val cached = Mp3PcmCache.candidateFor(filesDir, mp3)
        if (cached != null) {
            val err = NativeEngineBridge.nativeLoadPcmSlotFromDisk(slot, cached.absolutePath)
            if (err == null) {
                AppLogger.info("TRIG", "MP3 slot=$slot from PCM cache ${cached.name} (${cached.length() / (1024 * 1024)} MiB)")
                return null
            }
            AppLogger.warn("TRIG", "MP3 slot=$slot PCM cache rejected ($err); decoding live")
        }
        return try {
            val decoded = Mp3Decoder.decode(mp3)
            NativeEngineBridge.nativeLoadPcmSlot(slot, decoded.pcm, decoded.frames, decoded.sourceRate)
            if (Mp3PcmCache.write(filesDir, mp3, decoded) == null)
                AppLogger.warn("TRIG", "MP3 slot=$slot decoded live; PCM cache not written")
            null
        } catch (e: Exception) { e.message ?: "MP3 decode failed" }
    }
    fun startPcmSlot(slot: Int, loop: Boolean): Boolean = NativeEngineBridge.nativeStartPcmSlot(slot, loop)
    fun setPcmSlotLoop(slot: Int, loop: Boolean): Boolean = NativeEngineBridge.nativeSetPcmSlotLoop(slot, loop)
    fun stopPcmSlot(slot: Int): Boolean = NativeEngineBridge.nativeStopPcmSlot(slot)
    fun freePcmSlot(slot: Int): Boolean = NativeEngineBridge.nativeFreePcmSlot(slot)
    fun stopAllPcmSlots(): Boolean = NativeEngineBridge.nativeStopAllPcmSlots()
    fun isPcmSlotPlaying(slot: Int): Boolean = NativeEngineBridge.nativeIsPcmSlotPlaying(slot)
    /**
     * Set the PCM resident budget in MiB (worker thread). Affects new loads
     * only: already-resident buffers are kept until replaced or freed.
     */
    fun setPcmSlotResidentMb(mb: Int): Boolean =
        NativeEngineBridge.nativeSetPcmSlotResidentBudget(mb.toLong() * 1024L * 1024L)

    fun getMidiFileTracks(filePath: String): Array<String>? = NativeEngineBridge.nativeGetMidiFileTracks(filePath)

    fun getMidiFileTempo(filePath: String): Float = NativeEngineBridge.nativeGetMidiFileTempo(filePath)

    fun preloadMidiFile(filePath: String): Int =
        NativeEngineBridge.nativePreloadMidiFile(filePath)

    fun startMidiFileSlot(slot: Int): Int =
        NativeEngineBridge.nativeStartMidiFileSlot(slot)

    fun stopMidiFileSlot(slot: Int): Int =
        NativeEngineBridge.nativeStopMidiFileSlot(slot)

    fun isMidiFileSlotPlaying(slot: Int): Boolean =
        NativeEngineBridge.nativeIsMidiFileSlotPlaying(slot)

    fun setMidiFileSlotLoop(slot: Int, loop: Boolean) =
        NativeEngineBridge.nativeSetMidiFileSlotLoop(slot, loop)

    fun setMidiFileSlotTempo(slot: Int, bpm: Double) =
        NativeEngineBridge.nativeSetMidiFileSlotTempo(slot, bpm)

    fun getMidiFileSlotInfo(slot: Int): String =
        NativeEngineBridge.nativeGetMidiFileSlotInfo(slot)

    fun freeMidiFileSlot(slot: Int) =
        NativeEngineBridge.nativeFreeMidiFileSlot(slot)

    // Timing trace — cheap atomic reads, safe from any thread (unlike the heavy
    // slot operations above, which must run on a worker thread).
    fun getMidiFileSlotLoadFrame(slot: Int): Long =
        NativeEngineBridge.nativeGetMidiFileSlotLoadFrame(slot)

    fun getMidiFileSlotStartFrame(slot: Int): Long =
        NativeEngineBridge.nativeGetMidiFileSlotStartFrame(slot)

    fun getFramePosition(): Long =
        NativeEngineBridge.nativeGetFramePosition()

    // Recorded MIDI export
    // NOTE: call from a worker thread, never the main thread.
    // Recorded ticks follow the transport bpm/ppq; the export tempo param must match.
    fun getRecordedEventCount(): Int =
        NativeEngineBridge.nativeGetRecordedEventCount()

    fun writeRecordedMidiFile(filePath: String, ppq: Int, tempo: Int): Boolean =
        NativeEngineBridge.nativeWriteRecordedMidiFile(filePath, ppq, tempo)

    private fun requestAudioFocus() {
        if (audioFocusGranted) return
        val result: Int
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            audioFocusRequest = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                        .build()
                )
                .setOnAudioFocusChangeListener(this)
                .build()
            result = audioManager?.requestAudioFocus(audioFocusRequest!!) ?: AudioManager.AUDIOFOCUS_REQUEST_FAILED
        } else {
            @Suppress("DEPRECATION")
            result = audioManager?.requestAudioFocus(
                null, AudioManager.STREAM_MUSIC, AudioManager.AUDIOFOCUS_GAIN
            ) ?: AudioManager.AUDIOFOCUS_REQUEST_FAILED
        }
        audioFocusGranted = result == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
        AppLogger.info("PlaybackService", "Audio focus request result=$result granted=$audioFocusGranted")
    }

    private fun releaseAudioFocus() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            audioFocusRequest?.let {
                audioManager?.abandonAudioFocusRequest(it)
            }
        } else {
            @Suppress("DEPRECATION")
            audioManager?.abandonAudioFocus(this)
        }
        audioFocusRequest = null
        audioFocusGranted = false
        startWhenFocusGained = false
        // releaseAudioFocus() is called from onDestroy(), which may run on the
        // main thread. Keep the JNI call on the service worker like other engine
        // controls; queued work drains before audioWorker.shutdown() completes.
        if (duckedForFocus) {
            duckedForFocus = false
            audioWorker.execute { NativeEngineBridge.nativeSetAudioDuck(false) }
        }
    }

    private fun clearAudioDuck() {
        if (!duckedForFocus) return
        duckedForFocus = false
        NativeEngineBridge.nativeSetAudioDuck(false)
    }

    override fun onAudioFocusChange(focusChange: Int) {
        audioWorker.execute {
            val focusName = when (focusChange) {
                AudioManager.AUDIOFOCUS_GAIN -> "GAIN"
                AudioManager.AUDIOFOCUS_LOSS -> "LOSS(permanent; no auto-resume)"
                AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> "LOSS_TRANSIENT"
                AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> "LOSS_TRANSIENT_CAN_DUCK"
                else -> "UNKNOWN"
            }
            val beforeState = NativeEngineBridge.nativeGetAudioState()
            val beforePlaying = NativeEngineBridge.nativeIsAudioPlaying()
            AppLogger.info("PlaybackService", "Audio focus change=$focusChange name=$focusName before state=$beforeState playing=$beforePlaying intentionalStop=$intentionalStop resumeAfterFocus=$resumeAfterFocus startPending=$startWhenFocusGained granted=$audioFocusGranted")
            when (focusChange) {
                AudioManager.AUDIOFOCUS_LOSS_TRANSIENT,
                -> {
                    if (NativeEngineBridge.nativeIsAudioPlaying()) {
                        resumeAfterFocus = true
                        audioFocusGranted = false
                        traceAudioOperation("stop:focus-transient") { NativeEngineBridge.nativeStopAudio() }
                    }
                }
                AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> {
                    duckedForFocus = true
                    NativeEngineBridge.nativeSetAudioDuck(true)
                }
                AudioManager.AUDIOFOCUS_LOSS -> {
                    clearAudioDuck()
                    resumeAfterFocus = false
                    startWhenFocusGained = false
                    audioFocusGranted = false
                    traceAudioOperation("stop:focus-loss") { NativeEngineBridge.nativeStopAudio() }
                }
                AudioManager.AUDIOFOCUS_GAIN -> {
                    audioFocusGranted = true
                    if (duckedForFocus) {
                        duckedForFocus = false
                        NativeEngineBridge.nativeSetAudioDuck(false)
                    }
                    if (allowAudioStart(manualStreamCloseState) && (resumeAfterFocus || startWhenFocusGained)) {
                        resumeAfterFocus = false
                        startWhenFocusGained = false
                        intentionalStop = false
                        val result = traceAudioOperation("start:focus-gain") { NativeEngineBridge.nativeStartAudio() }
                        if (result != 0) {
                            AppLogger.warn("PlaybackService", "Audio start after focus gain failed: $result")
                        }
                    }
                }
            }
            AppLogger.info("PlaybackService", "Audio focus outcome change=$focusChange name=$focusName state=${NativeEngineBridge.nativeGetAudioState()} playing=${NativeEngineBridge.nativeIsAudioPlaying()} intentionalStop=$intentionalStop resumeAfterFocus=$resumeAfterFocus startPending=$startWhenFocusGained granted=$audioFocusGranted")
        }
    }

    private fun buildNotification(): Notification {
        val channelId = "piano-sequencer-channel"
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                channelId, "Piano Sequencer", NotificationManager.IMPORTANCE_LOW
            )
            val notificationManager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            notificationManager.createNotificationChannel(channel)
        }

        val intent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK
        }
        val pendingIntent = PendingIntent.getActivity(
            this, 0, intent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val stopIntent = PendingIntent.getService(
            this, 1,
            Intent(this, PlaybackService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE
        )

        return Notification.Builder(this, channelId)
            .setContentTitle("Piano Sequencer")
            .setContentText("Audio engine running")
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setContentIntent(pendingIntent)
            .setOngoing(true)
            .addAction(Notification.Action.Builder(android.R.drawable.ic_media_pause, "Stop", stopIntent).build())
            .build()
    }

    override fun onBind(intent: Intent?): IBinder = binder

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopSelf()
        }
        // Never sticky: a sticky-recreated service (process death, null intent)
        // cannot produce audio on its own — engine init only happens in
        // onServiceConnected — so it would hold audio focus and show "running"
        // while silent. The activity's startForegroundService (re)starts the
        // service whenever the app is present; surviving activity re-creation
        // depends on the started state, not stickiness.
        return START_NOT_STICKY
    }

    companion object {
        private const val NOTIFICATION_ID = 1
        private const val ACTION_STOP = "com.piano.sequencer.action.STOP"
    }
}

private object ProcessAudioDiagnosticState {
    val profileActivation = ProfileActivation()
    val manualStreamCloseState = ManualStreamCloseState()
}
