package com.piano.sequencer

object NativeEngineBridge {
    init {
        System.loadLibrary("native-lib")
    }

    /**
     * Pre-load the LSP LADSPA bundle via System.loadLibrary so the Android
     * linker resolves its NEEDED deps and registers the soname in the app
     * namespace; the native LadspaRegistry::open() then resolves it via its
     * soname fallback. The bundle is built from the pinned LSP submodule by CI
     * and packaged as a normal jniLib (same flow as libnative-lib, which loads
     * the same way). Must run on a worker thread (it can throw on failure).
     *
     * stderr (fd 2) is redirected to <filesDir>/lsp_load_stderr.log around the
     * load: if the linker aborts (soname/dependency/version conflict), Bionic
     * writes the reason to fd 2 *before* abort(), and we have no logcat/adb.
     * The capture is read on the next launch (see MainActivity) and surfaced in
     * the App Log alongside the native backtrace.
     *
     * Returns null on success (path not needed — native dlopen uses soname),
     * or null on failure after logging the reason. Always logs to AppLogger.
     */
    fun preloadLspBundle(context: android.content.Context): String? {
        val filesDir = context.filesDir
        val capturePath = java.io.File(filesDir, "lsp_load_stderr.log").absolutePath
        val logcatPath = filesDir.absolutePath
        var logcatHandle = 0L
        try {
            NativeEngineBridge.nativeBeginStderrCapture(capturePath)
        } catch (e: Throwable) {
            AppLogger.warn("NativeEngineBridge", "stderr capture begin failed: ${e.message}")
        }
        try {
            // logcat is the primary capture: on sdk>=30 the linker/Bionic abort
            // reason goes to logd, not fd 2 (the stderr capture is a fallback).
            logcatHandle = NativeEngineBridge.nativeStartLogcatCapture(logcatPath)
        } catch (e: Throwable) {
            AppLogger.warn("NativeEngineBridge", "logcat capture start failed: ${e.message}")
        }
        try {
            System.loadLibrary("lsp-plugins-ladspa")
            AppLogger.info("NativeEngineBridge", "loadLibrary(\"lsp-plugins-ladspa\") OK")
        } catch (e: Throwable) {
            AppLogger.error(
                "NativeEngineBridge",
                "loadLibrary(\"lsp-plugins-ladspa\") failed: ${e.javaClass.simpleName}: ${e.message}"
            )
            // Dump whatever the linker wrote to stderr (it aborts before the
            // exception is raised in Java, so the capture usually has the reason).
            dumpStderrCapture(context, capturePath)
        } finally {
            // Stop logcat first so its buffer is flushed before we read it.
            try {
                if (logcatHandle != 0L) NativeEngineBridge.nativeStopLogcatCapture(logcatHandle)
            } catch (e: Throwable) {
                AppLogger.warn("NativeEngineBridge", "logcat capture stop failed: ${e.message}")
            }
            // The abort kills the process before we reach here on a SIGABRT, so
            // the logcat file is read on the next launch (MainActivity).
            dumpLogcatCapture(context)
            try {
                NativeEngineBridge.nativeEndStderrCapture()
            } catch (e: Throwable) {
                AppLogger.warn("NativeEngineBridge", "stderr capture end failed: ${e.message}")
            }
        }
        return null
    }

    /** Surface the linker's stderr capture (if non-empty) in the in-app log. */
    private fun dumpStderrCapture(context: android.content.Context, path: String) {
        try {
            val f = java.io.File(path)
            if (!f.exists()) return
            val text = f.readText()
            if (text.isNotBlank()) {
                AppLogger.error("NativeEngineBridge", "linker stderr:\n$text")
            }
        } catch (_: Throwable) {
            // Best-effort
        }
    }

    /** Surface the logcat capture (if non-empty) in the in-app log. */
    private fun dumpLogcatCapture(context: android.content.Context) {
        try {
            val f = java.io.File(context.filesDir, "lsp_load_logcat.log")
            if (!f.exists()) return
            val text = f.readText()
            if (text.isNotBlank()) {
                AppLogger.error("NativeEngineBridge", "logcat (during load):\n$text")
            }
        } catch (_: Throwable) {
            // Best-effort
        }
    }

    external fun nativeInit(): Boolean

    // Worker-only, process-latched before first engine init; restart to change.
    external fun nativeConfigureAudioCpu(fastCores: Boolean, synthCores: Int)
    external fun nativeShutdown()
    external fun nativeGetVersion(): String
    external fun nativeInitCrashHandler(path: String)
    // Scoped stderr (fd 2) capture around a risky native load: the Android
    // linker / Bionic write the abort reason to fd 2 before abort(). Pair
    // begin/end around System.loadLibrary so the reason lands in
    // <filesDir>/lsp_load_stderr.log (read on next launch). Worker thread.
    external fun nativeBeginStderrCapture(path: String)
    external fun nativeEndStderrCapture()
    // Start/stop a background logcat reader writing this process's logs to
    // <path>/lsp_load_logcat.log. On sdk>=30 Bionic's load-time abort writes
    // the reason to logd (NOT fd 2), so the stderr capture is empty and
    // logcat is the only source of the abort message text without adb.
    // nativeStartLogcatCapture returns a pid handle (>0) or 0 on failure;
    // pass it to nativeStopLogcatCapture(). Worker thread.
    external fun nativeStartLogcatCapture(path: String): Long
    external fun nativeStopLogcatCapture(handle: Long): Int
    external fun nativeStartAudio(): Int
    external fun nativeStopAudio(): Int
    external fun nativeIsAudioPlaying(): Boolean
    external fun nativeGetAudioState(): Int
    /** Worker-only backend state query; refreshes native cached state. */
    external fun nativeGetActualAudioState(): Int
    external fun nativeIsEngineInitialized(): Boolean
    external fun nativeGetUnderrunCount(): Int
    external fun nativeGetAudioStreamError(): Int
    external fun nativeOpenAudio(): Int
    external fun nativeReopenAudioForDiagnostics(): Int
    /** Configure once, before the process's first audio stream open. */
    external fun nativeConfigureDiagnosticAudioProfile(api: Int, rate: Int, callbackFrames: Int): Boolean
    /** Closes output stream only; preserves native engine and SoundFont state. */
    external fun nativeCloseAudioForDiagnostics()
    // Pass detached writable fd from SAF. Native owns/closes it only on true.
    // Start/stop may block and must be invoked from a worker thread.
    external fun nativeStartAudioRecording(fd: Int): Boolean
    external fun nativeStopAudioRecording(): Boolean
    external fun nativeIsAudioRecording(): Boolean
    external fun nativeGetAudioRecordingState(): Int

    // NativeEngine
    external fun nativeInitEngine(sampleRate: Int, bufferSize: Int): Boolean
    external fun nativeLoadSoundFont(filePath: String): Int
    external fun nativeLoadPcmSlot(slot: Int, pcm: java.nio.ByteBuffer, frames: Long, rate: Int): String?
    external fun nativeLoadPcmSlotFromDisk(slot: Int, path: String): String?
    external fun nativeSetPcmSlotResidentBudget(bytes: Long): Boolean
    external fun nativeStartPcmSlot(slot: Int, loop: Boolean): Boolean
    external fun nativeSetPcmSlotLoop(slot: Int, loop: Boolean): Boolean
    external fun nativeStopPcmSlot(slot: Int): Boolean
    external fun nativeFreePcmSlot(slot: Int): Boolean
    external fun nativeStopAllPcmSlots(): Boolean
    external fun nativeIsPcmSlotPlaying(slot: Int): Boolean
    external fun nativeNoteOn(channel: Int, note: Int, velocity: Int)
    external fun nativeNoteOff(channel: Int, note: Int)
    external fun nativePanic()
    external fun nativeSetMasterGain(gain: Float)
    external fun nativeSetAudioDuck(ducked: Boolean)
    external fun nativeSetPolyphony(polyphony: Int)
    external fun nativeGetPolyphony(): Int
    external fun nativeGetMasterGain(): Float

    // Reverb / Chorus / Interpolation (Fix #10-12). Worker thread only.
    external fun nativeSetReverb(on: Boolean)
    external fun nativeSetChorus(on: Boolean)
    external fun nativeSetInterps(method: Int)
    external fun nativeGetReverb(): Int
    external fun nativeGetChorus(): Int
    external fun nativeGetInterps(): Int

    // Sample-rate coordination (Fix #3). nativeGetSampleRate returns the ACTUAL
    // Oboe stream rate (device rate) so it can be passed to nativeInitEngine /
    // nativeUpdateSampleRate instead of the hardcoded 48000.
    external fun nativeGetSampleRate(): Int
    external fun nativeUpdateSampleRate(sampleRate: Int)

    // Oboe buffer size control (Fix #4). Worker thread only.
    external fun nativeSetAutoTune(autoTune: Boolean)
    external fun nativeIsAutoTune(): Boolean
    external fun nativeSetBufferSizeInFrames(frames: Int): Int

    // Diagnostics (Part A). Worker thread only — never the audio callback.
    external fun nativeGetActiveVoices(): Int
    external fun nativeGetActiveChannelMask(): Int
    external fun nativeGetChannelActivityMask(): Int
    external fun nativeGetProcessedFrames(): Long
    external fun nativeGetCallbackCount(): Long
    external fun nativeGetMidiQueueDrops(): Int
    external fun nativeGetSynthCmdQueueDrops(): Int
    external fun nativeGetMidiQueueDepth(): Int
    external fun nativeGetWorkerGateHeldMicros(): Long
    external fun nativeGetGatedCallbackCount(): Long
    /** Window fields: callback count, frames, max callback wall us, max entry gap us, over-budget callbacks, enabled marker. */
    external fun nativeTakeCallbackTiming(): LongArray
    external fun nativeGetLiveMidiQueueDepth(): Int
    // [perf]: number of clips currently in the clip scheduler (1 Hz line).
    external fun nativeGetActiveClipCount(): Int
    // [perf]: duration (ms) of the most recent SF2 load (one-time dump).
    external fun nativeGetSf2LoadMs(): Long
    external fun nativeGetBufferSizeInFrames(): Int
    external fun nativeGetBufferCapacityInFrames(): Int
    external fun nativeGetMaxSynthFrames(): Int
    external fun nativeGetEngineSampleRate(): Int
    external fun nativeGetDeviceId(): Int
    external fun nativeGetLatencyMillis(): Int
    external fun nativeGetSharingMode(): Int
    external fun nativeGetPerformanceMode(): Int
    // [perf]: frames per Oboe burst (one-time dump; buffer = N×burst).
    external fun nativeGetFramesPerBurst(): Int
    // Negotiated Oboe stream properties; query from worker thread only.
    external fun nativeGetStreamDiagnostics(): String

    external fun nativeUnloadSoundFonts()
    external fun nativeUnloadSoundFont(sfId: Int): Boolean
    external fun nativeGetSoundFontCount(): Int
    external fun nativeGetSoundFontPath(): String
    external fun nativeGetLoadedSoundFonts(): String  // JSON: [{"id":int,"path":"..."}]

    // Instruments
    external fun nativeGetInstruments(): String
    external fun nativeSetChannelProgram(channel: Int, bank: Int, program: Int): Boolean
    external fun nativeGetChannelProgram(channel: Int): Int
    external fun nativeSetChannelVolume(channel: Int, value: Int): Boolean
    external fun nativeGetChannelVolume(channel: Int): Int
    external fun nativeSetChannelRelease(channel: Int, timecents: Float): Boolean
    external fun nativeGetChannelRelease(channel: Int): Float
    external fun nativeSetChannelVibrato(channel: Int, enabled: Boolean, rateHz: Float, depthCents: Float, delayMs: Float): Boolean
    external fun nativeGetChannelVibrato(channel: Int): FloatArray?   // [rateHz, depthCents, delayMs, enabled?1:0]; null if no engine / bad channel
    external fun nativeSendMidiMessage(status: Int, data1: Int, data2: Int)

    /**
     * Programmatic (non-keyboard) MIDI message with a caller-supplied timestamp.
     * A non-zero [timestamp] marks the event as non-live: the synth plays it but
     * does NOT treat it as a held keyboard note, so a later note-off for the same
     * (channel, note) re-arms any keyboard note still held instead of silencing
     * it. Used by chord strikes so releasing a chord button no longer kills a
     * keyboard note that shares a note number with the chord.
     */
    external fun nativeSendMidiMessageTimed(status: Int, data1: Int, data2: Int, timestamp: Long)

    // Transport control
    external fun nativeSetBPM(bpm: Double)
    external fun nativeSetTransportState(state: Int)
    external fun nativeGetCurrentTick(): Double
    external fun nativeGetFramePosition(): Long
    external fun nativeGetBPM(): Double
    external fun nativeGetPpq(): Int

    // Project loading
    external fun nativeLoadProject(json: String)

    // Scene management
    external fun nativeSwitchScene(sceneId: Int)
    external fun nativeCurrentSceneId(): Int
    external fun nativeHasSceneChanged(): Boolean
    external fun nativeAcknowledgeSceneChange()

    // Launch quantization
    external fun nativeSetQuantizationGrid(grid: Int)
    external fun nativeGetQuantizationGrid(): Int
    external fun nativeIsLaunchPending(): Boolean
    external fun nativeAcknowledgeLaunch()
    external fun nativeScheduleLaunch(sceneId: Int, grid: Int, currentFrame: Long): Long

    // Scene navigation
    external fun nativeRegisterScene(sceneId: Int, name: String)
    external fun nativeNextScene(): Int
    external fun nativePreviousScene(): Int
    external fun nativeGetSceneCount(): Int

    // Launch queue
    external fun nativeQueueSceneLaunch(sceneId: Int, targetFrame: Long): Boolean
    external fun nativeGetLaunchQueueDepth(): Int

    // Clip transport sync
    external fun nativeSetClipTransportSync(clipId: Int, enabled: Boolean)
    external fun nativeSetClipStartTick(clipId: Int, startTick: Long)
    external fun nativeSetClipEndTick(clipId: Int, endTick: Long)
    external fun nativeSetClipLoop(clipId: Int, loop: Boolean)

    // Mixer controls
    external fun nativeSetTrackVolume(trackId: Int, volume: Float)
    external fun nativeSetTrackPan(trackId: Int, pan: Float)
    external fun nativeSetTrackMute(trackId: Int, mute: Boolean)
    external fun nativeSetTrackSolo(trackId: Int, solo: Boolean)
    external fun nativeGetTrackPeakMeter(trackId: Int): Float

    // ── Audio mixer (master → group → instrument) ──
    // Atomic parameters; safe from UI/worker threads. Levels are linear
    // multipliers: master [0,1], group/instrument [0,1.5].
    external fun nativeSetMixerMasterLevel(level: Float)
    external fun nativeGetMixerMasterLevel(): Float
    external fun nativeSetMixerMasterMute(mute: Boolean)
    external fun nativeIsMixerMasterMuted(): Boolean
    external fun nativeSetMixerInstrumentLevel(channel: Int, level: Float)
    external fun nativeGetMixerInstrumentLevel(channel: Int): Float
    external fun nativeSetMixerInstrumentMute(channel: Int, mute: Boolean)
    external fun nativeIsMixerInstrumentMuted(channel: Int): Boolean
    external fun nativeSetMixerGroupLevel(group: Int, level: Float)
    external fun nativeGetMixerGroupLevel(group: Int): Float
    external fun nativeSetMixerGroupMute(group: Int, mute: Boolean)
    external fun nativeIsMixerGroupMuted(group: Int): Boolean
    /** True while every level is unity and nothing is muted (legacy path). */
    external fun nativeIsMixerBypassed(): Boolean
    external fun nativeGetMixerGroupPeak(group: Int): Float
    external fun nativeGetMixerInstrumentPeak(channel: Int): Float

    // Master bus controls
    external fun nativeSetMasterVolume(volume: Float)
    external fun nativeGetMasterPeakMeter(): Float
    /** [samplePeak*1e6, blockRms*1e6, unsigned clip count, unsigned non-finite count]. */
    external fun nativeGetMasterAudioMetrics(): LongArray?
    external fun nativeResetMasterDiagnostics(): Boolean

    // ── Master effect chain (LSP) — worker thread only ──
    // Loads the LSP LADSPA bundle and prepares the fixed 3-effect chain
    // (EQ → Compressor → Limiter). Returns the number of effects available
    // (0..3). If the bundle cannot be opened, returns 0 and the chain stays
    // bypassed (the engine keeps running). Call from a worker thread.
    external fun nativeLoadMasterEffectBundle(soPath: String): Int
    external fun nativeIsMasterEffectChainAvailable(): Boolean
    external fun nativeGetMasterEffectCount(): Int
    external fun nativeSetMasterEffectEnabled(slot: Int, enabled: Boolean)
    external fun nativeIsMasterEffectEnabled(slot: Int): Boolean
    external fun nativeIsMasterEffectAvailable(slot: Int): Boolean
    // Linear amplitude [inputL,inputR,outputL,outputR,gainReductionL,gainReductionR]; NaN means absent.
    external fun nativeGetMasterEffectMeterSnapshot(slot: Int): FloatArray?
    external fun nativeSetSpectrumCaptureEnabled(enabled: Boolean)
    external fun nativeReadSpectrumCapture(output: FloatArray, maxFrames: Int): Int
    external fun nativeGetSpectrumCaptureDropped(): Int
    external fun nativeSetMasterEffectParameter(slot: Int, parameterId: Int, value: Float)
    external fun nativeGetMasterEffectParameter(slot: Int, parameterId: Int): Float
    external fun nativeGetMasterEffectStableId(slot: Int): String
    // Human-readable reason for the last loadMasterEffectBundle failure
    // (empty on success). Safe from any thread.
    external fun nativeGetMasterEffectLoadError(): String
    // Static parameter metadata for the UI (safe from any thread).
    // nativeGetMasterEffectParamInfo returns null for an out-of-range index,
    // else a FloatArray of 7: [paramId, min, max, def, log, integer, toggled]
    // (the last three are 0.0/1.0 flags).
    external fun nativeGetMasterEffectParamCount(slot: Int): Int
    external fun nativeGetMasterEffectParamInfo(slot: Int, index: Int): FloatArray?
    external fun nativeGetMasterEffectParamName(slot: Int, index: Int): String

    // Instrument effect rack APIs. Call only from worker threads.
    external fun nativeLoadInstrumentEffectBundle(soPath: String): Int
    external fun nativeSetInstrumentRackEnabled(channel: Int, enabled: Boolean): Boolean
    external fun nativeIsInstrumentRackEnabled(channel: Int): Boolean
    external fun nativeSetInstrumentEffectEnabled(channel: Int, effectId: String, enabled: Boolean): Boolean
    external fun nativeIsInstrumentEffectEnabled(channel: Int, effectId: String): Boolean
    external fun nativeIsInstrumentEffectAvailable(channel: Int, effectId: String): Boolean
    external fun nativeSetInstrumentEffectParameter(channel: Int, effectId: String, parameterId: Int, value: Float): Boolean
    external fun nativeGetInstrumentEffectParameter(channel: Int, effectId: String, parameterId: Int): Float
    external fun nativeGetInstrumentEffectParamCount(effectId: String): Int
    external fun nativeGetInstrumentEffectParamInfo(effectId: String, index: Int): FloatArray?
    external fun nativeGetInstrumentEffectParamName(effectId: String, index: Int): String
    /**
     * Guitar rig live-swap status (effectId must be "guitar.rig"; other ids
     * map to code BadChannel). Non-blocking, callable from any thread.
     * Packed int: bits 0-3 = status code (0 Ok, 1 BusySwapInFlight,
     * 2 BusyControl, 3 BuildFailed, 4 AllocationFailed, 5 BadChannel),
     * bits 4-31 = monotonic supersededCount saturated to 0x0FFFFFFF.
     */
    external fun nativeGetGuitarRigStatus(channel: Int, effectId: String): Int
    // Shared FX control facade. All setters and native metadata queries run on worker threads.
    external fun nativeSetSharedFxParameter(scope: String, parameterId: Int, value: Float): Boolean
    external fun nativeGetSharedFxParameter(scope: String, parameterId: Int): Float
    external fun nativeGetSharedFxParamInfo(scope: String, parameterId: Int): FloatArray?
    external fun nativeIsSharedFxAvailable(scope: String): Boolean
    external fun nativeSetDelaySend(channel: Int, level: Float): Boolean
    external fun nativeGetDelaySend(channel: Int): Float
    external fun nativeResetSharedDelay(): Boolean
    external fun nativeSetInstrumentDelayParameter(channel: Int, parameterId: Int, value: Float): Boolean
    external fun nativeGetInstrumentDelayParameter(channel: Int, parameterId: Int): Float
    external fun nativeGetInstrumentDelayParamInfo(parameterId: Int): FloatArray?
    external fun nativeIsInstrumentDelayAvailable(): Boolean
    external fun nativeResetInstrumentDelay(channel: Int): Boolean
    external fun nativeResetInstrumentChannelRange(first: Int, count: Int): Boolean
    external fun nativeGetInstrumentEffectLatencyFrames(channel: Int, effectId: String): Int

    // Count-in metronome
    external fun nativeStartCountIn(beats: Int): Long
    external fun nativeIsCountingIn(): Boolean
    external fun nativeGetCountInEndFrame(): Long

    // Recording control
    external fun nativeStartRecording()
    external fun nativeStopRecording()
    external fun nativeSetRecordArmed(trackId: Int, armed: Boolean)
    external fun nativeIsRecording(): Boolean
    external fun nativeSetOverdub(overdub: Boolean)

    // MIDI file slot playback
    // NOTE: call from a worker thread, never the main thread.
    // nativeLoadMidiFileSlot does blocking file I/O + parse (tens of ms).
    external fun nativeLoadMidiFileSlot(slot: Int, filePath: String, tempo: Double, loop: Boolean, selectedTracks: IntArray, trackChannels: IntArray, startAfterLoad: Boolean): Int
    external fun nativeGetMidiFileTracks(filePath: String): Array<String>?
    external fun nativeGetMidiFileTempo(filePath: String): Float
    external fun nativePreloadMidiFile(filePath: String): Int
    external fun nativeStartMidiFileSlot(slot: Int): Int
    external fun nativeStopMidiFileSlot(slot: Int): Int
    external fun nativeIsMidiFileSlotPlaying(slot: Int): Boolean
    external fun nativeSetMidiFileSlotLoop(slot: Int, loop: Boolean)
    external fun nativeSetMidiFileSlotTempo(slot: Int, bpm: Double)
    external fun nativeGetMidiFileSlotInfo(slot: Int): String
    external fun nativeFreeMidiFileSlot(slot: Int)

    // Timing trace
    external fun nativeGetMidiFileSlotLoadFrame(slot: Int): Long
    external fun nativeGetMidiFileSlotStartFrame(slot: Int): Long

    // Recorded MIDI export
    // NOTE: call from a worker thread, never the main thread.
    // Recorded ticks follow the transport bpm/ppq; the export tempo param must match.
    external fun nativeGetRecordedEventCount(): Int
    external fun nativeWriteRecordedMidiFile(filePath: String, ppq: Int, tempo: Int): Boolean
}
