package com.piano.sequencer.midi

import com.piano.sequencer.InstrumentReleasePreferences
import com.piano.sequencer.InstrumentVibratoPreferences

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.widget.Toast
import com.piano.sequencer.AppLogger
import com.piano.sequencer.TrackedTaskExecutor
import com.piano.sequencer.service.PlaybackService
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.Executors
import org.json.JSONObject

/**
 * Process-level singleton that owns the pad→MIDI-file trigger state.
 *
 * D5: must survive activity recreation and work regardless of which
 * activity is in front (performance buttons live on the main screen).
 *
 * Holds: triggerSlotMap (encoded trigger key → slot), loadedFilePerSlot (filePath+channel),
 * nextSlotIndex, NoteToggleStateMachine (reused for CC/pitch-bend presses via press()),
 * test-play state (slot 15, generation counter, playback status polling).
 * Never holds a strong Activity reference — uses applicationContext for Toasts.
 */
class MidiFileTriggerController private constructor(appContext: Context) {

    companion object {
        @Volatile
        private var instance: MidiFileTriggerController? = null

        /**
         * Sentinel timestamp for chord note-on/off events. Any non-zero value
         * marks them as non-live in the synth so the held-note bitmap is not
         * touched and a held keyboard note on the same (channel, note) is
         * re-armed on chord release. The exact value is irrelevant; 1 is used.
         */
        private const val CHORD_TIMESTAMP = 1L

        fun get(context: Context): MidiFileTriggerController {
            instance ?: run {
                synchronized(MidiFileTriggerController::class) {
                    instance ?: run {
                        instance = MidiFileTriggerController(
                            context.applicationContext
                        )
                    }
                }
            }
            return instance!!
        }
    }

    private val appContext: Context = appContext.applicationContext
    private val mainHandler = Handler(Looper.getMainLooper())

    /** 4-thread pool for per-slot concurrency. Per-slot workerBusy CAS in C++ guards
     *  same-slot load races; cross-slot ops are independent; STOP/START/FREE idempotent;
     *  START no-ops when !loaded. testPlay uses slot 15 vs %15 slots 0-14 — no overlap. */
    private val slotExecutor = Executors.newFixedThreadPool(4) { r ->
        Thread(r, "MidiFileSlotWorker").apply { isDaemon = true }
    }
    private val trackedSlotExecutor = TrackedTaskExecutor(slotExecutor)

    /** Gate new trigger producers and await every accepted task, including nested tasks. */
    fun awaitIdle(onIdle: () -> Unit) = trackedSlotExecutor.awaitIdle(onIdle)
    fun resumeAfterAbortedExit() = trackedSlotExecutor.resume()

    /** Replace a cell's media atomically with respect to slot commands. */
    fun replaceCellAsset(cellId: Int?, prepared: PreparedSequencerAsset, onComplete: (SequencerCell?, String?) -> Unit) {
        trackedSlotExecutor.execute {
            var result: SequencerCell? = null
            var error: String? = null
            try {
                synchronized(MidiRecordSession.gate) {
                    if (!replacementAllowed(MidiRecordSession.inFlight, MidiRecordSession.cellId, MidiRecordSession.pendingSave))
                        throw IllegalStateException("Cannot replace asset while recording or saving")
                }
                val s = store ?: throw IllegalStateException("Sequencer store unavailable")
                val old = cellId?.let { s.get(it) }
                if (cellId != null && old == null) throw IllegalStateException("Cell no longer exists")
                val current = old ?: SequencerCell(id = s.nextId())
                val key = current.triggerKey()
                val slot = triggerSlotMap[key]
                cancelTestPlayAutoStop()
                testPlayGeneration++
                synchronized(slotLocks[testPlaySlot]) {
                    val svc = service
                    if (svc != null) {
                        svc.stopMidiFileSlot(testPlaySlot)
                        svc.freeMidiFileSlot(testPlaySlot)
                        val ok = svc.stopPcmSlot(testPlaySlot) && svc.freePcmSlot(testPlaySlot)
                        if (!ok) throw IllegalStateException("Audio slot busy; retry asset replacement")
                    }
                    testPlayPlaying = false
                    testPlayCellId = null
                    loadedFilePerSlot.remove(testPlaySlot)
                }
                if (slot != null) synchronized(slotLocks[slot]) {
                    val svc = service
                    if (svc != null) {
                        svc.stopMidiFileSlot(slot)
                        svc.freeMidiFileSlot(slot)
                        val ok = svc.stopPcmSlot(slot) && svc.freePcmSlot(slot)
                        if (!ok) throw IllegalStateException("Audio slot busy; retry asset replacement")
                    }
                    loadedFilePerSlot.remove(slot)
                }
                noteStateMachine.stopPlaying(key)
                result = applyImportedAsset(current, prepared)
                if (prepared.assetType == ASSET_MIDI) {
                    // File-derived inputs depend only on the immutable prepared
                    // file, never on cell state, so they are read outside the gate.
                    val programs = MidiInitialPrograms.fromFile(prepared.file)
                    val tempoFromFile = service?.getMidiFileTempo(prepared.file.absolutePath) ?: -1f
                    val sets = FileInstrumentSetStore.get(appContext)
                    // Fix-lane lesson: every state decision is re-read under the
                    // same gate that guards the write, so a record claim or cell
                    // edit between the outer read and this point cannot slip in.
                    synchronized(MidiRecordSession.gate) {
                        if (!replacementAllowed(MidiRecordSession.inFlight, MidiRecordSession.cellId, MidiRecordSession.pendingSave))
                            throw IllegalStateException("Cannot replace asset while recording or saving")
                        val base = cellId?.let { id ->
                            s.get(id) ?: throw IllegalStateException("Cell no longer exists")
                        } ?: current
                        val imported = planMidiImportReset(applyImportedAsset(base, prepared), tempoFromFile)
                        val otherReferences = s.all().filter { it.id != base.id }.mapNotNull { it.instrumentSetId }.toSet()
                        sets.removeUnreferenced(otherReferences + listOfNotNull(base.instrumentSetId))
                        val withSet = sets.replaceForCell(imported, base.instrumentSetId, otherReferences, programs, "${prepared.file.name} instruments")
                            ?: throw IllegalStateException("file instrument-set capacity full")
                        result = withSet
                    }
                }
                val committed = result!!
                s.set(committed)
                // Re-arm the new MP3 asset now (its PCM cache was written at
                // import) so the first press after replace is instant.
                if (committed.isMp3) warmCell(committed)
            } catch (failure: Exception) {
                prepared.file.delete()
                error = failure.message ?: "Unable to replace asset"
            }
            mainHandler.post { onComplete(result, error) }
        }
    }

    /** Per-slot mutex: prevents the 4-thread pool from interleaving tasks on the same slot.
     *  The C++ workerBusy CAS only guards load() (I/O + buffer copy); the Kotlin
     *  read→decide→JNI→write-map sequence is not atomic per slot. Without this lock,
     *  two pool tasks on the same slot could interleave → [START, LOAD] = silence +
     *  loadedFilePerSlot diverges from C++ slot state. */
    private val slotLocks = Array(16) { Any() }

    // ── Mutable state ──

    /** trigger key (NOTE 0-127, CC 128-255, PB 256, PC 257-384) → slot. */
    private val triggerSlotMap = ConcurrentHashMap<Int, Int>()
    private val nextSlotIndex = AtomicInteger(0)

    /** slot → (filePath, channel). Used by m8 skip-load: reload when EITHER changes. */
    private val loadedFilePerSlot = ConcurrentHashMap<Int, Triple<String, Int, String>>()

    private val noteStateMachine = NoteToggleStateMachine()

    /**
     * Active chord strikes, keyed by trigger note: note → list of (channel,
     * note, velocity) currently sounding. Used by [stopChord] to send note-off
     * for exactly the notes this trigger started. Guarded by [chordLock].
     * Chord playback runs on the MIDI binder thread (onNoteOn/onNoteOff), so a
     * single mutex is fine — it is never held from the audio callback.
     */
    private val activeChords = mutableMapOf<Int, List<Triple<Int, Int, Int>>>()
    private val chordLock = Any()

    /** B4: last-seen value per CC number (press = value change; same value = repeat). */
    private val ccPressDetector = ContinuousPressDetector(128)

    /** B4: last-seen 14-bit pitch bend value (0..16383, center 8192). */
    private val pbPressDetector = ContinuousPressDetector(1)

    private var service: PlaybackService? = null
        private var store: MidiFileMappingStore? = null

    // Test-play state (slot 15, generation counter, UI-only status polling)
    @Volatile
    private var testPlayGeneration = 0
    @Volatile
    private var testPlayPlaying = false
    private val testPlaySlot = 15
    @Volatile
    private var testPlayRunnable: Runnable? = null
    /** Cell id of the active test-play (null when stopped). */
    @Volatile
    private var testPlayCellId: Int? = null

    /** Main-thread callback for test-play UI updates (set by SequencerActivity, cleared in onDestroy).
     *  Emits (cellId, playing): cellId is the pressed cell while playing, null when stopped. */
    var onTestPlayStateChanged: ((Int?, Boolean) -> Unit)? = null

    /** Read the current test-play state (cell id while playing, null when stopped). */
    fun testPlayState(): Pair<Int?, Boolean> {
        val playing = testPlayPlaying
        return (if (playing) testPlayCellId else null) to playing
    }

    // ── Binding ──

    /** Called from each activity's onServiceConnected. */
    fun bind(activity: android.app.Activity, service: PlaybackService) {
        this.service = service
        service.refreshRecordingCache()
        // Lazily resolve store from the singleton accessor
        this.store ?: run {
            this.store = MidiFileMappingStore.get(activity.applicationContext)
        }
        // Preload files when cells are saved; prime MP3 cells so the first
        // press never pays the decode cost.
        store?.onCellSaved = { warmCell(it) }
    }


    // ── MIDI callback delegation ──

    /**
     * Handle a note-on from the MIDI callback.
     * Returns false while recording (file triggering is paused; notes must reach engine).
     * Returns true if the event was consumed (mapped note) — caller must NOT forward to engine.
     */
    fun onNoteOn(channel: Int, note: Int, velocity: Int, source: String? = null): Boolean {
        // While recording, all notes must reach the engine (recorded + synthesized);
        // file triggering is paused for the duration of the recording.
        // (Chord recording is tracked separately by ChordRecorder and does not
        // gate on service.isRecording(), but the trigger still must not fire.)
        if (service?.recordingAllowsTriggers() == false || ChordRecorder.isActive()) return false
        // Learn state active → capture
        if (MidiFileLearnState.getState() == MidiFileLearnState.State.LEARNING) {
            logLearnNote(channel, note, velocity)
            MidiFileLearnState.captureNote(note, source, channel)
            return true
        }
        val s = store ?: return false
        val cell = s.findByNote(note, source, channel)
        if (cell == null) return false // unmapped → caller forwards

        if (cell.mode == MODE_CHORD) {
            // Chord gate: a fresh press plays the chord (re-trigger — stop then
            // play). Key repeat (note-on without note-off between) is IGNORED so
            // holding the key sustains instead of re-triggering.
            val result = noteStateMachine.noteOn(note, loop = false)
            when (result) {
                NoteToggleStateMachine.Result.TOGGLE_ON -> {
                    stopChord(note) // re-trigger: silence the previous strike first
                    playChord(cell, velocity)
                }
                NoteToggleStateMachine.Result.TOGGLE_OFF,
                NoteToggleStateMachine.Result.IGNORED -> {}
            }
            return true
        }

        val result = noteStateMachine.noteOn(note, cell.loop)
        when (result) {
            NoteToggleStateMachine.Result.TOGGLE_ON -> triggerSlot(cell, SystemClock.uptimeMillis())
            NoteToggleStateMachine.Result.TOGGLE_OFF -> stopSlotForNote(note)
            NoteToggleStateMachine.Result.IGNORED -> {} // key repeat
        }
        return true
    }

    /**
     * Handle a note-off from the MIDI callback.
     * Returns false while recording (file triggering is paused; notes must reach engine).
     * Returns true if consumed (mapped note).
     */
    fun onNoteOff(channel: Int, note: Int, velocity: Int, source: String? = null): Boolean {
        // While recording, all notes must reach the engine (recorded + synthesized);
        // file triggering is paused for the duration of the recording.
        if (service?.recordingAllowsTriggers() == false || ChordRecorder.isActive()) return false
        noteStateMachine.noteOff(note)
        val s = store ?: return false
        val cell = s.findByNote(note, source, channel) ?: return false // unmapped → caller forwards
        // Chord gate: release stops the chord's notes.
        if (cell.mode == MODE_CHORD) {
            stopChord(note)
        }
        return true
    }

    /**
     * Handle a control change from the MIDI callback (B4).
     * Returns false while recording (file triggering is paused; CCs must reach engine).
     * Returns true if the event was consumed — caller must NOT forward to engine:
     *  - learn state active → the first CC of any learn session is captured;
     *  - a cell is mapped to this CC → a press (value change after the controller
     *    was stable, ≥ threshold since the last event) toggles the cell's file;
     *    a same-value retransmit or a change while still moving is a key repeat —
     *    IGNORED but still consumed (a mapped CC is never forwarded to the live
     *    synth, even on repeat).
     */
    fun onControlChange(channel: Int, ccNumber: Int, value: Int, source: String? = null): Boolean {
        if (service?.recordingAllowsTriggers() == false) return false
        // Learn state active → capture (first event of any type wins)
        if (MidiFileLearnState.getState() == MidiFileLearnState.State.LEARNING) {
            logLearnCc(channel, ccNumber, value)
            MidiFileLearnState.captureCC(ccNumber, source, channel)
            return true
        }
        if (ccNumber !in 0..127) return false
        val s = store ?: return false
        val cell = s.findByCC(ccNumber, source, channel)
        if (cell == null) return false // unmapped → caller forwards

        // Press = value change after a stable value (≥ threshold since last event);
        // same-value retransmit or a change while still moving = key repeat (consumed, ignored).
        if (!ccPressDetector.isPress(ccNumber, value, SystemClock.uptimeMillis())) return true
        val key = 128 + ccNumber
        val result = noteStateMachine.press(key, cell.loop)
        when (result) {
            NoteToggleStateMachine.Result.TOGGLE_ON -> triggerSlot(cell, SystemClock.uptimeMillis())
            NoteToggleStateMachine.Result.TOGGLE_OFF -> stopSlotForTrigger(key)
            NoteToggleStateMachine.Result.IGNORED -> {} // unreachable via press(); keep exhaustive
        }
        return true
    }

    /**
     * Handle a pitch bend from the MIDI callback (B4). [value] is the 14-bit
     * value 0..16383 (center 8192), as parsed by MidiMessageParser.
     * Same contract as [onControlChange]: false while recording; true when
     * consumed (learn capture or a mapped pitch-bend cell — including repeats).
     */
    fun onPitchBend(channel: Int, value: Int, source: String? = null): Boolean {
        if (service?.recordingAllowsTriggers() == false) return false
        // Learn state active → capture (first event of any type wins)
        if (MidiFileLearnState.getState() == MidiFileLearnState.State.LEARNING) {
            logLearnPitchBend(channel, value)
            MidiFileLearnState.capturePitchBend(source, channel)
            return true
        }
        val s = store ?: return false
        val cell = s.findByPitchBend(source, channel)
        if (cell == null) return false // unmapped → caller forwards

        if (!pbPressDetector.isPress(0, value, SystemClock.uptimeMillis())) return true
        val key = 256
        val result = noteStateMachine.press(key, cell.loop)
        when (result) {
            NoteToggleStateMachine.Result.TOGGLE_ON -> triggerSlot(cell, SystemClock.uptimeMillis())
            NoteToggleStateMachine.Result.TOGGLE_OFF -> stopSlotForTrigger(key)
            NoteToggleStateMachine.Result.IGNORED -> {} // unreachable via press(); keep exhaustive
        }
        return true
    }

    fun onProgramChange(channel: Int, program: Int, source: String? = null): Boolean {
        if (service?.recordingAllowsTriggers() == false) return false
        if (MidiFileLearnState.getState() == MidiFileLearnState.State.LEARNING) {
            logLearnProgramChange(channel, program)
            MidiFileLearnState.captureProgramChange(program, source, channel)
            return true
        }
        if (program !in 0..127) return false
        val cell = store?.findByProgramChange(program, source, channel) ?: return false
        val key = PROGRAM_CHANGE_KEY_BASE + program
        when (noteStateMachine.press(key, cell.loop)) {
            NoteToggleStateMachine.Result.TOGGLE_ON -> triggerSlot(cell)
            NoteToggleStateMachine.Result.TOGGLE_OFF -> stopSlotForTrigger(key)
            NoteToggleStateMachine.Result.IGNORED -> {}
        }
        return true
    }

    /** Proprietary SysEx is an exact, channel-less press event. Never forward to synth. */
    fun onSysEx(bytes: ByteArray, source: String? = null): Boolean {
        if (service?.recordingAllowsTriggers() == false) return false
        if (bytes.size < 2 || bytes.first().toInt() and 255 != 0xf0 || bytes.last().toInt() and 255 != 0xf7) return false
        if (MidiFileLearnState.getState() == MidiFileLearnState.State.LEARNING) {
            AppLogger.info("MIDI", "MIDI IN SYSEX source=$source bytes=${bytes.joinToString("") { "%02X".format(it.toInt() and 255) }}")
            MidiFileLearnState.captureSysEx(bytes, source)
            return true
        }
        val cell = store?.findBySysEx(bytes, source) ?: return false
        val key = cell.triggerKey()
        if (cell.mode == MODE_CHORD) {
            // SysEx is a press-only event: there is no release to arm a toggle.
            // Treat every press as a chord retrigger, matching note-on chord mode.
            when (noteStateMachine.press(key, loop = false)) {
                NoteToggleStateMachine.Result.TOGGLE_ON -> {
                    stopChord(key)
                    playChord(cell, 127)
                }
                NoteToggleStateMachine.Result.TOGGLE_OFF,
                NoteToggleStateMachine.Result.IGNORED -> {}
            }
            return true
        }
        when (noteStateMachine.press(key, cell.loop)) {
            NoteToggleStateMachine.Result.TOGGLE_ON -> triggerSlot(cell)
            NoteToggleStateMachine.Result.TOGGLE_OFF -> stopSlotForTrigger(key)
            NoteToggleStateMachine.Result.IGNORED -> {}
        }
        return true
    }

    private fun logLearnNote(channel: Int, note: Int, velocity: Int) {
        AppLogger.info("MIDI", "MIDI IN NOTE ch=${channel + 1} note=$note velocity=$velocity")
    }

    private fun logLearnCc(channel: Int, cc: Int, value: Int) {
        AppLogger.info("MIDI", "MIDI IN CC ch=${channel + 1} cc=$cc value=$value")
    }

    private fun logLearnProgramChange(channel: Int, program: Int) {
        AppLogger.info("MIDI", "MIDI IN PC ch=${channel + 1} program=$program")
    }

    private fun logLearnPitchBend(channel: Int, value: Int) {
        AppLogger.info("MIDI", "MIDI IN PB ch=${channel + 1} value=$value")
    }

    // ── Trigger logic ──

    /**
     * Trigger a slot: load if not loaded (m8 skip), then start/stop.
     * Worker thread. Handles -4 (busy) with up to 5 retries @20ms.
     * startAfterLoad=true on the load path → merged LOAD|START (no separate start call).
     */
    fun triggerSlot(cell: SequencerCell, t0: Long = SystemClock.uptimeMillis()) {
        // MINOR-2: stale in-flight guard — re-check the store before allocating a slot.
        // The cell came from a store lookup at press time (MIDI thread or main thread);
        // by the time this runs the mapping may have been deleted or the file changed.
        trackedSlotExecutor.execute {
            val current = store?.get(cell.id) ?: return@execute
            if (current.triggerType != cell.triggerType || current.triggerData() != cell.triggerData() ||
                current.triggerSource != cell.triggerSource || current.triggerChannel != cell.triggerChannel ||
                current.filePath != cell.filePath || current.assetType != cell.assetType || current.mode != cell.mode) return@execute
            val svc = service ?: return@execute
            val cell = if (current.isMp3) current else ensureFileSet(current) ?: return@execute
            val key = cell.triggerKey()
            val slot = allocateSlot(key)
            synchronized(slotLocks[slot]) {
                val t1 = SystemClock.uptimeMillis()
                val isPlaying = if (cell.isMp3) svc.isPcmSlotPlaying(slot) else svc.isMidiFileSlotPlaying(slot)

                AppLogger.info("TRIG", "press key=$key slot=$slot qwait=${t1 - t0}ms")

                if (isPlaying) {
                    if (cell.isMp3) svc.stopPcmSlot(slot) else svc.stopMidiFileSlot(slot)
                    if (cell.loop) {
                        // Loop mode: second press interrupts playback (toggle-off).
                        noteStateMachine.stopPlaying(key)
                        return@synchronized
                    }
                    // Non-loop mode: retrigger restarts from the beginning. Flush
                    // notes now; the C++ START handler resets tick/index when
                    // !playing, and the FIFO command queue guarantees this STOP is
                    // processed before the START below.
                }
                // A slot has one active backend. Tear down opposite backend before loading.
                if (cell.isMp3) {
                    svc.stopMidiFileSlot(slot)
                    val loaded = loadedFilePerSlot[slot]
                    if (loaded == null || loaded.first != cell.filePath || loaded.second != cell.channel || loaded.third != "MP3") {
                        svc.freePcmSlot(slot)
                        svc.freeMidiFileSlot(slot)
                        val error = svc.loadMp3Slot(slot, cell.filePath)
                        if (error != null) { showToast(error); AppLogger.warn("TRIG", "MP3 load failed slot=$slot: $error"); return@synchronized }
                        loadedFilePerSlot[slot] = Triple(cell.filePath, cell.channel, "MP3")
                    }
                    if (!svc.startPcmSlot(slot, cell.loop)) {
                        showToast("MP3 playback could not start")
                        loadedFilePerSlot.remove(slot)
                        return@synchronized
                    }
                    return@synchronized
                } else {
                    svc.stopPcmSlot(slot)
                }
                val loaded = loadedFilePerSlot[slot]
                val routeFingerprint = "${cell.trackChannels}|${cell.trackInstrumentSets}|${cell.instrumentSetId}|${cell.selectedTracks}"
                val alreadyLoaded = loaded != null && loaded.first == cell.filePath && loaded.second == cell.channel && loaded.third == routeFingerprint
                if (alreadyLoaded) {
                    if (!applyFileSetPrograms(svc, cell)) return@synchronized
                    val t4 = SystemClock.uptimeMillis()
                    svc.startMidiFileSlot(slot)
                    AppLogger.info("TRIG", "start slot=$slot total=${t4 - t0}ms")
                } else {
                    val t2 = SystemClock.uptimeMillis()
                    if (!applyFileSetPrograms(svc, cell)) return@synchronized
                    val selection = resolveSelection(svc, cell.filePath, cell.selectedTracks, cell.trackChannels, cell.channel, cell)
                    logFileSetSnapshot(svc, "performance-before", cell.id, cell.filePath, cell, selection)
                    var loadResult = svc.loadMidiFileSlot(slot, cell.filePath, cell.tempo, cell.loop, selection.first, selection.second, true)
                    var retries = 0
                    while (loadResult == -4 && retries < 5) {
                        Thread.sleep(20)
                        loadResult = svc.loadMidiFileSlot(slot, cell.filePath, cell.tempo, cell.loop, selection.first, selection.second, true)
                        retries++
                    }
                    val t3 = SystemClock.uptimeMillis()
                    if (loadResult != 0) {
                        val msg = when (loadResult) {
                            -1 -> "Invalid file or engine"
                            -3 -> "Command queue full"
                            -4 -> "Slot busy (after retries)"
                            else -> "Error $loadResult"
                        }
                        AppLogger.info("TRIG", "load slot=$slot result=$loadResult ${t3 - t2}ms (t0+${t3 - t0}ms)")
                        showToast(msg)
                        return@synchronized
                    }
                    loadedFilePerSlot[slot] = Triple(cell.filePath, cell.channel, routeFingerprint)
                    logFileSetSnapshot(svc, "performance-start", cell.id, cell.filePath, cell, selection)
                    AppLogger.info("TRIG", "loadAndStart slot=$slot load=${t3 - t2}ms total=${t3 - t0}ms")
                }
                // Tail: read the frame markers ~100ms later (start path only — on the stop
                // path the markers would be stale from a previous trigger).
                // Only the postDelayed CALL is inside the lock; the lambda runs later on
                // the main thread (it is a separate closure — it does not hold the lock).
                mainHandler.postDelayed({
                    val s = service ?: return@postDelayed
                    val lf = s.getMidiFileSlotLoadFrame(slot)
                    val sf = s.getMidiFileSlotStartFrame(slot)
                    val nf = s.getFramePosition()
                    AppLogger.info("TRIG", "tail slot=$slot loadFrame=$lf startFrame=$sf nowFrame=$nf")
                }, 100)
            }
        }
    }

    /** Free a slot for an encoded trigger key (alias of [freeSlotForTrigger]; NOTE callers pass the raw note). */
    fun freeSlotForKey(key: Int) = freeSlotForTrigger(key)

    /**
     * Free a slot for an encoded trigger key (NOTE 0-127, CC 128-255, PITCH_BEND 256)
     * when a mapping is removed or a file is deleted. Also resets the press detector
     * so a re-learned trigger starts with a fresh "no stable value yet" state.
     */
    fun freeSlotForTrigger(key: Int) {
        // Stop a sounding chord (no slot) before tearing down the mapping.
        stopChord(key)
        val slot = triggerSlotMap.remove(key)
        if (slot != null) {
            noteStateMachine.stopPlaying(key)
            resetPressDetector(key)
            trackedSlotExecutor.execute {
                synchronized(slotLocks[slot]) {
                    val svc = service
                    if (svc != null) { svc.stopMidiFileSlot(slot); svc.stopPcmSlot(slot); svc.freeMidiFileSlot(slot); svc.freePcmSlot(slot) }
                    loadedFilePerSlot.remove(slot)
                }
            }
        } else {
            noteStateMachine.stopPlaying(key)
            resetPressDetector(key)
        }
    }

    /** Stop a slot without freeing it (keeps mapping + loaded file). */
    fun stopSlotForNote(note: Int) = stopSlotForTrigger(note)

    /** Stop a slot for an encoded trigger key without freeing it. */
    fun stopSlotForTrigger(key: Int) {
        val slot = triggerSlotMap[key] ?: return
        trackedSlotExecutor.execute {
            synchronized(slotLocks[slot]) {
                val svc = service
                if (svc != null) { svc.stopMidiFileSlot(slot); svc.stopPcmSlot(slot) }
                noteStateMachine.stopPlaying(key)
            }
        }
    }

    /** Reset the press detector entry for a trigger key (CC 128+cc / pitch bend 256). */
    private fun resetPressDetector(key: Int) {
        when {
            key in 128..255 -> ccPressDetector.reset(key - 128)
            key == 256 -> pbPressDetector.reset(0)
        }
    }

    // ── Chord mode ──

    /**
     * Play a chord cell's notes. The trigger velocity scales each note's
     * recorded base velocity: scale = triggerVelocity / 127 (so a full-velocity
     * trigger reproduces the recorded dynamics exactly, a softer trigger plays
     * proportionally quieter — and, via the synth's velocity-sensitive
     * envelopes, softer-attacking). All notes fire at once (block chord; the
     * recorded strum timing is intentionally ignored).
     *
     * Runs on the MIDI binder thread — sends note-ons through the same
     * service path as live notes (→ SynthCmdQueue → audio callback), never on
     * the audio callback directly.
     */
    private fun playChord(cell: SequencerCell, triggerVelocity: Int) {
        val svc = service ?: return
        if (cell.chordNotes.isEmpty()) return
        val scale = (triggerVelocity.coerceIn(0, 127)) / 127.0
        val struck = ArrayList<Triple<Int, Int, Int>>(cell.chordNotes.size)
        for (cn in cell.chordNotes) {
            val vel = (cn.velocity * scale).toInt().coerceIn(1, 127)
            val ch = if (cell.channel in 0..15) cell.channel else (cn.channel and 0x0F)
            // Non-live (timestamp != 0): the chord strike is a programmatic
            // transient, not a sustained keyboard press, so it must NOT mark
            // the note as held. This lets the engine re-arm a keyboard note
            // that is still held on the same (channel, note) when the chord is
            // released — releasing the chord button no longer steals a held
            // keyboard note that shares a pitch with the chord.
            svc.sendMidiMessageTimed(0x90 or ch, cn.note, vel, CHORD_TIMESTAMP)
            struck.add(Triple(ch, cn.note, vel))
        }
        synchronized(chordLock) {
            activeChords[cell.triggerKey()] = struck
        }
    }

    /**
     * Stop the chord started by a trigger note (send note-off for exactly the
     * notes [playChord] sounded for it). No-op if no chord is active for the key.
     */
    private fun stopChord(triggerNote: Int) {
        val svc = service
        val struck = synchronized(chordLock) { activeChords.remove(triggerNote) }
        if (struck == null || svc == null) return
        for ((ch, note, _) in struck) {
            // Non-live note-off: kills the chord's voices, then the engine
            // re-arms any keyboard note still held on (ch, note) instead of
            // silencing it. Matches the note-on timestamp used in playChord.
            svc.sendMidiMessageTimed(0x80 or ch, note, 0, CHORD_TIMESTAMP)
        }
    }

    /** Stop all active chords (used when entering recording / stopping all). */
    fun stopAllChords() {
        val svc = service
        val all = synchronized(chordLock) {
            val copy = activeChords.toMap()
            activeChords.clear()
            copy
        }
        if (svc == null) return
        for ((_, struck) in all) {
            for ((ch, note, _) in struck) {
                svc.sendMidiMessageTimed(0x80 or ch, note, 0, CHORD_TIMESTAMP)
            }
        }
    }

    /**
     * Test-play: slot 15, generation counter, status polling.
     * [selectedTracks]/[trackChannels] are the cell's per-track selection —
     * test play must preview exactly what the trigger plays, so the same
     * [resolveSelection] path as the trigger load is used. null/empty = all
     * tracks + the [channel] legacy fallback (single-track/legacy cells,
     * unchanged behavior).
     */
    fun testPlay(
        cellId: Int,
        filePath: String,
        loop: Boolean,
        tempo: Double,
        channel: Int,
        selectedTracks: List<Int>?,
        trackChannels: Map<Int, Int>
    ) {
        trackedSlotExecutor.execute {
            synchronized(slotLocks[testPlaySlot]) {
                val svc = service ?: return@synchronized
                val gen = testPlayGeneration + 1
                testPlayGeneration = gen
                if (testPlayPlaying) {
                    svc.stopMidiFileSlot(testPlaySlot)
                    svc.stopPcmSlot(testPlaySlot)
                    // Release the preview PCM: the resident budget belongs to
                    // performance slots; a re-preview reloads from the cache.
                    svc.freePcmSlot(testPlaySlot)
                    loadedFilePerSlot.remove(testPlaySlot)
                    testPlayPlaying = false
                    testPlayCellId = null
                    mainHandler.post { onTestPlayStateChanged?.invoke(null, false) }
                    cancelTestPlayAutoStop()
                    return@synchronized
                }
                val storedCell = store?.get(cellId)
                if (storedCell == null || storedCell.filePath != filePath ||
                    (storedCell.assetType != ASSET_MIDI && storedCell.assetType != ASSET_MP3)) return@synchronized
                val cell = storedCell?.let { if (it.isMp3) it else ensureFileSet(it) } ?: if (storedCell == null) null else return@synchronized
                if (cell?.isMp3 == true) {
                    svc.stopMidiFileSlot(testPlaySlot)
                    svc.stopPcmSlot(testPlaySlot)
                    svc.freePcmSlot(testPlaySlot)
                    svc.freeMidiFileSlot(testPlaySlot)
                    // Borrow the cell slot's idle copy of THIS file, if any,
                    // so a same-size preview fits the resident budget. A grid
                    // press reloads the evicted copy from the PCM cache.
                    val cellSlot = cell.triggerKey().let { triggerSlotMap[it] }
                    if (cellSlot != null && cellSlot != testPlaySlot && !svc.isPcmSlotPlaying(cellSlot)) {
                        synchronized(slotLocks[cellSlot]) {
                            val ld = loadedFilePerSlot[cellSlot]
                            if (ld != null && ld.first == filePath && ld.third == "MP3") {
                                svc.stopPcmSlot(cellSlot)
                                svc.freePcmSlot(cellSlot)
                                loadedFilePerSlot.remove(cellSlot)
                            }
                        }
                    }
                    val error = svc.loadMp3Slot(testPlaySlot, filePath)
                    if (error != null) {
                        showToast(error)
                        AppLogger.warn("TRIG", "MP3 test-play load failed: $error")
                        return@synchronized
                    }
                    if (!svc.startPcmSlot(testPlaySlot, loop)) {
                        showToast("MP3 playback could not start")
                        svc.freePcmSlot(testPlaySlot)
                        return@synchronized
                    }
                    testPlayPlaying = true
                    testPlayCellId = cellId
                    mainHandler.post { onTestPlayStateChanged?.invoke(cellId, true) }
                    schedulePcmTestPlayPoll(svc, gen)
                    return@synchronized
                }
                svc.stopPcmSlot(testPlaySlot)
                svc.freePcmSlot(testPlaySlot)
                loadedFilePerSlot.remove(testPlaySlot)
                if (cell != null && !applyFileSetPrograms(svc, cell)) return@synchronized
                val selection = resolveSelection(svc, filePath, selectedTracks, trackChannels, channel, cell)
                logFileSetSnapshot(svc, "test-before", cellId, filePath, cell, selection)
                var loadResult = svc.loadMidiFileSlot(testPlaySlot, filePath, tempo, loop, selection.first, selection.second, false)
                var retries = 0
                while (loadResult == -4 && retries < 3) {
                    Thread.sleep(50)
                    loadResult = svc.loadMidiFileSlot(testPlaySlot, filePath, tempo, loop, selection.first, selection.second, false)
                    retries++
                }
                if (loadResult != 0) {
                    val msg = when (loadResult) {
                        -1 -> "Invalid file or engine"
                        -2 -> "File too long (>8192 events)"
                        -3 -> "Command queue full"
                        -4 -> "Slot busy (after retries)"
                        else -> "Error $loadResult"
                    }
                    showToast(msg)
                    return@synchronized
                }
                svc.startMidiFileSlot(testPlaySlot)
                logFileSetSnapshot(svc, "test-start", cellId, filePath, cell, selection)
                testPlayPlaying = true
                testPlayCellId = cellId
                mainHandler.post { onTestPlayStateChanged?.invoke(cellId, true) }
                cancelTestPlayAutoStop()
                val durationMs = try {
                    val info = JSONObject(svc.getMidiFileSlotInfo(testPlaySlot))
                    val lengthTicks = info.optLong("lengthTicks", 0L)
                    val ppq = info.optInt("ppq", 0)
                    if (lengthTicks > 0L && ppq > 0 && tempo > 0.0) {
                        (lengthTicks.toDouble() * 60000.0 / (tempo * ppq)).toLong() + 200
                    } else {
                        3000L
                    }
                } catch (_: Exception) {
                    3000L
                }
                testPlayRunnable = Runnable {
                    if (testPlayGeneration == gen) {
                        trackedSlotExecutor.execute {
                            synchronized(slotLocks[testPlaySlot]) {
                                // Re-check under lock: a new test-play may have started
                                // after the outer check (which only avoids queueing no-ops).
                                if (testPlayGeneration == gen) {
                                    svc.stopMidiFileSlot(testPlaySlot)
                                    svc.stopPcmSlot(testPlaySlot)
                                    // Release any preview PCM (uniform with the
                                    // MP3 natural-completion path below).
                                    svc.freePcmSlot(testPlaySlot)
                                    loadedFilePerSlot.remove(testPlaySlot)
                                    testPlayPlaying = false
                                    testPlayCellId = null
                                    mainHandler.post { onTestPlayStateChanged?.invoke(null, false) }
                                }
                            }
                        }
                    }
                }
                mainHandler.postDelayed(testPlayRunnable!!, durationMs)
            }
        }
    }

    /** UI-only poll; never stops audio. PCM playback ends itself at decoded EOF or loops. */
    private fun schedulePcmTestPlayPoll(svc: PlaybackService, gen: Int) {
        testPlayRunnable = Runnable {
            trackedSlotExecutor.execute {
                synchronized(slotLocks[testPlaySlot]) {
                    if (testPlayGeneration != gen || !testPlayPlaying) return@synchronized
                    // Command may still be queued: only mark natural completion once audio
                    // callback has advanced past the submitted start frame.
                    if (svc.isPcmSlotPlaying(testPlaySlot) || svc.getProcessedFrames() == 0L) {
                        mainHandler.postDelayed({ schedulePcmTestPlayPoll(svc, gen) }, 200L)
                    } else {
                        // Natural EOF: release the preview PCM so the resident
                        // budget returns to performance slots.
                        svc.stopPcmSlot(testPlaySlot)
                        svc.freePcmSlot(testPlaySlot)
                        loadedFilePerSlot.remove(testPlaySlot)
                        testPlayPlaying = false
                        testPlayCellId = null
                        testPlayRunnable = null
                        mainHandler.post { onTestPlayStateChanged?.invoke(null, false) }
                    }
                }
            }
        }
        mainHandler.postDelayed(testPlayRunnable!!, 200L)
    }

    private fun cancelTestPlayAutoStop() {
        mainHandler.removeCallbacks(testPlayRunnable ?: return)
        testPlayRunnable = null
    }

    /**
     * Stop all active file slots and test-play before a recording starts.
     * Worker thread (slotExecutor). Their pass-start events carry timestamp == 0
     * and would otherwise leak into the recording; also resets the toggle state
     * machines so the first press after the recording is TOGGLE_ON.
     */
    fun stopAllForRecording() {
        trackedSlotExecutor.execute {
            val svc = service ?: return@execute
            for (key in triggerSlotMap.keys) {
                val slot = triggerSlotMap[key] ?: continue
                synchronized(slotLocks[slot]) {
                    if (svc.isMidiFileSlotPlaying(slot)) svc.stopMidiFileSlot(slot)
                    svc.stopPcmSlot(slot)
                    noteStateMachine.stopPlaying(key)
                }
            }
            // Chord cells have no slot; stop any sounding chord strikes too.
            stopAllChords()
            synchronized(slotLocks[testPlaySlot]) {
                if (testPlayPlaying) {
                    svc.stopMidiFileSlot(testPlaySlot)
                    svc.stopPcmSlot(testPlaySlot)
                    svc.freePcmSlot(testPlaySlot)
                    loadedFilePerSlot.remove(testPlaySlot)
                    testPlayPlaying = false
                    testPlayCellId = null
                    mainHandler.post { onTestPlayStateChanged?.invoke(null, false) }
                }
            }
            cancelTestPlayAutoStop()
        }
    }

    /**
     * Handle setting changes (loop/tempo/channel) for a mapped trigger.
     * loop/tempo: live update slot. channel: reload the slot (worker thread).
     * [key] is the encoded trigger key (SequencerActivity passes the raw note;
     * only NOTE cells reach this path — CC/PITCH_BEND cells are note-gated out
     * in the panel/activity, so their setting changes persist but do not
     * live-update a running slot).
     */
    fun onSettingChanged(key: Int, loop: Boolean, tempo: Double, channel: Int) {
        trackedSlotExecutor.execute {
            val svc = service ?: return@execute
            val slot = triggerSlotMap[key] ?: return@execute
            val cell = store?.all()?.firstOrNull { it.triggerKey() == key } ?: return@execute
            synchronized(slotLocks[slot]) {
                // Live loop/tempo
                if (cell.isMp3) {
                    if (!svc.setPcmSlotLoop(slot, loop)) AppLogger.warn("MidiFileTriggerController", "Unable to update MP3 loop setting for slot $slot")
                    if (testPlayPlaying && testPlayCellId == cell.id) {
                        synchronized(slotLocks[testPlaySlot]) {
                            if (!svc.setPcmSlotLoop(testPlaySlot, loop)) AppLogger.warn("MidiFileTriggerController", "Unable to update MP3 test-play loop setting")
                        }
                    }
                } else {
                    svc.setMidiFileSlotLoop(slot, loop)
                    svc.setMidiFileSlotTempo(slot, tempo)
                }

                // Any setting change resets the toggle state. The panel persists the new
                // cell (store.set) before this callback runs, so comparing against
                // the store would read the new value. Unconditional reset is safe:
                // clean state → no-op; stale isPlaying (e.g. after a natural
                // non-looped end) → first press after the change is TOGGLE_ON;
                // a playing loop slot + press → triggerSlot's loop branch stops
                // it (correct toggle-off).
                noteStateMachine.stopPlaying(key)

                // Channel change → reload slot. MP3 has no MIDI channel/route to remap;
                // its loop was already propagated above, so skip the MIDI reload path.
                if (!cell.isMp3 &&
                    (channel != loadedFilePerSlot[slot]?.second || routeFingerprint(cell) != loadedFilePerSlot[slot]?.third)) {
                    val wasPlaying = svc.isMidiFileSlotPlaying(slot)
                    if (wasPlaying) svc.stopMidiFileSlot(slot)
                    reloadSlotLocked(svc, slot, cell, channel, wasPlaying)
                }
            }
        }
    }

    /**
     * Update selected tracks + per-track channels.
     * Caller thread: UI thread; reload dispatches to worker pool. Never call from audio thread.
     * Persist-first: selection is saved before slot reload, so crash mid-reload keeps user choice.
     * No-op when no store, no cell, CHORD mode, no file, no slot, slot not loaded, or path mismatch.
     * In those cases new selection applies on next trigger.
     */
    fun updateTrackSelection(cellIndex: Int, selectedTracks: List<Int>?, trackChannels: Map<Int, Int>) {
        val s = store ?: return
        val current = s.get(cellIndex) ?: return
        if (current.selectedTracks == selectedTracks && current.trackChannels == trackChannels) return
        val updated = current.copy(selectedTracks = selectedTracks, trackChannels = trackChannels)
        if (updated.mode == MODE_CHORD || updated.filePath.isEmpty()) return
        s.set(updated)

        trackedSlotExecutor.execute {
            val svc = service ?: return@execute
            val slot = triggerSlotMap[updated.triggerKey()] ?: return@execute
            synchronized(slotLocks[slot]) {
                val loaded = loadedFilePerSlot[slot] ?: return@synchronized
                if (loaded.first != updated.filePath) return@synchronized
                val wasPlaying = svc.isMidiFileSlotPlaying(slot)
                reloadSlotLocked(svc, slot, updated, updated.channel, wasPlaying)
            }
        }
    }

    private fun decodeTriggerKey(key: Int): Pair<String, Int>? = when {
        key in NOTE_KEY_BASE..127 -> TRIGGER_NOTE to key
        key in CC_KEY_BASE..255 -> TRIGGER_CC to (key - CC_KEY_BASE)
        key == PITCH_BEND_KEY -> TRIGGER_PITCH_BEND to 0
        key in PROGRAM_CHANGE_KEY_BASE..384 -> TRIGGER_PROGRAM_CHANGE to key - PROGRAM_CHANGE_KEY_BASE
        else -> null
    }

    private fun reloadSlotLocked(
        svc: PlaybackService,
        slot: Int,
        cell: SequencerCell,
        channel: Int,
        wasPlaying: Boolean
    ): Boolean {
        val path = loadedFilePerSlot[slot]?.first ?: return false
        if (path != cell.filePath) return false
        if (wasPlaying) svc.stopMidiFileSlot(slot)
                val selection = resolveSelection(svc, path, cell.selectedTracks, cell.trackChannels, channel, cell)
        var loadResult = svc.loadMidiFileSlot(slot, path, cell.tempo, cell.loop, selection.first, selection.second, wasPlaying)
        // m8: failure leaves slot on stale selection until later file/channel reload forces retry.
        var retries = 0
        while (loadResult == -4 && retries < 5) {
            Thread.sleep(20)
            loadResult = svc.loadMidiFileSlot(slot, path, cell.tempo, cell.loop, selection.first, selection.second, wasPlaying)
            retries++
        }
        return if (loadResult == 0) {
            loadedFilePerSlot[slot] = Triple(path, channel, routeFingerprint(cell))
            true
        } else {
            mainHandler.post {
                AppLogger.warn("TriggerController", "Channel reload failed for slot $slot: $loadResult")
            }
            false
        }
    }

    // ── Helpers ──

    /** D6: 16 slots; round-robin for 17th+ mapping. Reserve slot 15 for test-play. */
    private fun allocateSlot(key: Int): Int {
        return allocateSlotForKey(key)
    }

    /**
     * Allocate a slot for a learned trigger (public for SequencerActivity).
     * [key] is the encoded trigger key — the panel passes the raw note for NOTE
     * cells and 128+cc / 256 for CC / PITCH_BEND cells (see SequencerCell.triggerKey).
     */
    fun allocateSlotForKey(key: Int): Int {
        triggerSlotMap[key]?.let { return it }
        val slot = nextSlotIndex.getAndIncrement() % 15
        val previousKey = triggerSlotMap.entries.firstOrNull { it.value == slot }?.key
        if (previousKey != null && triggerSlotMap.remove(previousKey, slot)) {
            noteStateMachine.stopPlaying(previousKey)
            trackedSlotExecutor.execute {
                synchronized(slotLocks[slot]) {
                    service?.let { svc ->
                        svc.stopMidiFileSlot(slot); svc.stopPcmSlot(slot)
                        svc.freeMidiFileSlot(slot); svc.freePcmSlot(slot)
                    }
                    loadedFilePerSlot.remove(slot)
                }
            }
        }
        triggerSlotMap[key] = slot
        return slot
    }

    /** Get the slot assigned to an encoded trigger key, or null. */
    fun getSlotForKey(key: Int): Int? = triggerSlotMap[key]

    /** Clear loaded-file tracking for a slot. */
    fun clearLoadedFile(slot: Int) {
        loadedFilePerSlot.remove(slot)
    }

    /**
     * Worker-thread deletion gate. Caller must wait for callback(true) before removing
     * set metadata; failed native reset leaves persisted identity intact (fail closed).
     */
    fun prepareFileInstrumentSetRemoval(setId: String, callback: (Boolean) -> Unit) {
        trackedSlotExecutor.execute {
            val svc = service
            val set = FileInstrumentSetStore.get(appContext).all().firstOrNull { it.id == setId }
            val ok = if (svc == null || set == null || set.channelBase !in 16..112) false else {
                prepareFileSetRangeRemoval(
                    stopOwners = {
                        val cells = store?.all().orEmpty().filter { it.instrumentSetId == setId }
                        for (cell in cells) {
                            val slot = triggerSlotMap[cell.triggerKey()] ?: continue
                            synchronized(slotLocks[slot]) {
                                svc.stopMidiFileSlot(slot)
                                svc.stopPcmSlot(slot)
                                svc.freeMidiFileSlot(slot)
                                svc.freePcmSlot(slot)
                                loadedFilePerSlot.remove(slot)
                            }
                        }
                    },
                    resetRange = {
                        val reset = svc.resetInstrumentChannelRange(set.channelBase, 16)
                        val prefs = appContext.getSharedPreferences("piano_prefs", android.content.Context.MODE_PRIVATE)
                        val preferencesCleared = reset &&
                            InstrumentReleasePreferences.resetSet(prefs, setId) &&
                            InstrumentVibratoPreferences.resetSet(prefs, setId)
                        reset && preferencesCleared
                    }
                )
            }
            if (!ok) AppLogger.warn("TRIG", "FILE set removal blocked; range reset failed or set unsupported id=$setId")
            mainHandler.post { callback(ok) }
        }
    }

    /**
     * Fetch a MIDI file's track names (index = track position) on a worker
     * thread and post the result back on the main thread. Pure file parse via
     * the player's (path, size, mtime) cache — no engine init involved.
     * [onResult] receives null when the service is not connected or the file
     * has no readable track list. Never call from the audio thread.
     */
    fun fetchTrackNames(filePath: String, onResult: (Array<String>?) -> Unit) {
        trackedSlotExecutor.execute {
            val names = service?.getMidiFileTracks(filePath)
            mainHandler.post { onResult(names) }
        }
    }

    /** Worker-thread: warm the parsed-event cache for a file (no slot involved). */
    fun preloadFile(filePath: String) {
        trackedSlotExecutor.execute {
            val svc = service ?: return@execute
            svc.preloadMidiFile(filePath)
        }
    }

    /** Warm the cache for all assigned cells (startup). */
    fun preloadAll() {
        val s = store ?: return
        for (cell in s.all()) warmCell(cell)
    }

    /**
     * Warm one assigned cell: parse the MIDI event cache, or prime the MP3
     * PCM buffer into the cell's trigger slot. SYSEX-triggered file cells
     * are skipped: they are never note-triggered, so priming them would only
     * evict a live mapping's round-robin slot.
     */
    private fun warmCell(cell: SequencerCell) {
        when {
            cell.filePath.isEmpty() -> {}
            cell.isMp3 -> if (cell.hasTrigger() && cell.triggerType != TRIGGER_SYSEX) primeMp3Slot(cell)
            else -> preloadFile(cell.filePath)
        }
    }

    /**
     * Prewarm an MP3 cell's PCM buffer into its trigger slot WITHOUT
     * starting playback, so the first press does not pay the decode cost
     * (a native cache-file read instead of MediaCodec). Worker (tracked
     * slot executor) only. Idempotent: a slot already holding the same file
     * is a no-op. Self-heals: a failed prime (budget, queue) just leaves the
     * slot for the normal on-demand load path.
     */
    private fun primeMp3Slot(cell: SequencerCell) {
        trackedSlotExecutor.execute {
            val s = store ?: return@execute
            // Re-read the store: the [cell] snapshot may be stale (an asset
            // replace or delete committed after this task was queued).
            val current = s.get(cell.id) ?: return@execute
            if (!current.isMp3 || current.filePath.isEmpty() || !current.hasTrigger()) return@execute
            val key = current.triggerKey()
            val slot = allocateSlotForKey(key)
            synchronized(slotLocks[slot]) {
                val svc = service ?: return@synchronized
                // Round-robin may have handed this slot to a key whose old
                // free task is still in flight: only prime while the current
                // cell still owns the slot (mirrors triggerSlot staleness rule).
                if (triggerSlotMap[key] != slot) return@synchronized
                val loaded = loadedFilePerSlot[slot]
                if (loaded != null && loaded.first == current.filePath &&
                    loaded.second == current.channel && loaded.third == "MP3") return@synchronized
                svc.stopMidiFileSlot(slot)
                svc.stopPcmSlot(slot)
                svc.freePcmSlot(slot)
                svc.freeMidiFileSlot(slot)
                val error = svc.loadMp3Slot(slot, current.filePath)
                if (error != null) {
                    AppLogger.warn("TRIG", "MP3 prewarm failed slot=$slot id=${current.id}: $error")
                    return@synchronized
                }
                loadedFilePerSlot[slot] = Triple(current.filePath, current.channel, "MP3")
                AppLogger.info("TRIG", "MP3 prewarmed slot=$slot id=${current.id} file=${current.filePath.substringAfterLast('/')}")
            }
        }
    }

    private fun showToast(msg: String) {
        mainHandler.post {
            Toast.makeText(appContext, msg, Toast.LENGTH_SHORT).show()
        }
    }

    private fun resolveSelection(
        svc: PlaybackService,
        filePath: String,
        selectedTracks: List<Int>?,
        trackChannels: Map<Int, Int>,
        channel: Int,
        cell: SequencerCell? = null
    ): Pair<IntArray, IntArray> {
        val selected = when (selectedTracks) {
            null -> svc.getMidiFileTracks(filePath)?.indices?.toList()?.toIntArray() ?: intArrayOf(0)
            else -> selectedTracks.toIntArray()
        }
        val channels = IntArray(selected.size) { idx ->
            val track = selected[idx]
            val selectedSet = cell?.trackInstrumentSets?.get(track)
            val isFile = selectedSet == TRACK_INSTRUMENT_FILE ||
                (selectedSet != TRACK_INSTRUMENT_MAIN && cell?.instrumentSetId != null)
            val base = if (isFile) FileInstrumentSetStore.get(appContext).all()
                .firstOrNull { it.id == cell?.instrumentSetId }?.channelBase else null
            val configured = trackChannels[track] ?: if (channel >= 0) channel else null
            resolveTrackRoute(configured, isFile, base)
        }
        return selected to channels
    }

    private fun routeFingerprint(cell: SequencerCell): String =
        "${cell.trackChannels}|${cell.trackInstrumentSets}|${cell.instrumentSetId}|${cell.selectedTracks}"

    /** Queue all 16 presets before file load/start; no FluidSynth API is called here directly. */
    private fun applyFileSetPrograms(svc: PlaybackService, cell: SequencerCell): Boolean {
        val id = cell.instrumentSetId ?: return false
        val set = FileInstrumentSetStore.get(appContext).all().firstOrNull { it.id == id }
        if (set == null) {
            AppLogger.info("TRIG", "missing file instrument set id=$id; playback rejected")
            return false
        }
        // Ordinary activation/program changes must preserve restored FX and tails.
        // Range reset belongs to the removal gate, before its base can be reused.
        return applyFileProgramAssignments(set.programs) { channel, packed ->
            if (!svc.setChannelProgram(set.channelBase + channel, packed shr 8, packed and 0xFF)) {
                AppLogger.info("TRIG", "program enqueue rejected set=$id channel=$channel")
                false
            } else {
                true
            }
        }
    }

    /** Desired MAIN program cache snapshot read on slot worker; not proof of synth output/state. */
    private fun logFileSetSnapshot(
        svc: PlaybackService,
        phase: String,
        cellId: Int,
        filePath: String,
        cell: SequencerCell?,
        selection: Pair<IntArray, IntArray>
    ) {
        val sets = FileInstrumentSetStore.get(appContext)
        val set = cell?.instrumentSetId?.let { id -> sets.all().firstOrNull { it.id == id } }
        val main = (0..15).joinToString(",") { ch ->
            val packed = svc.getChannelProgram(ch)
            "$ch:${packed shr 8}/${packed and 0xff}"
        }
        val choices = selection.first.indices.joinToString(",") { i ->
            val track = selection.first[i]
            "$track:${cell?.trackInstrumentSets?.get(track) ?: "default"}->${selection.second[i]}"
        }
        AppLogger.info("FILESET", "$phase cell=$cellId file=${File(filePath).name} set=${cell?.instrumentSetId} base=${set?.channelBase} selected=${selection.first.contentToString()} routes=${selection.second.contentToString()} choices={$choices} MAIN-desired-cache={$main}; snapshot is desired cache, not actual synth state/output")
    }

    /** Repair legacy FILE ownership on worker before route selection or synth commands. */
    private fun ensureFileSet(cell: SequencerCell): SequencerCell? {
        if (cell.mode != MODE_FILE || cell.filePath.isEmpty() || cell.isMp3) return cell
        val sets = FileInstrumentSetStore.get(appContext)
        if (cell.instrumentSetId?.let { id -> sets.all().any { it.id == id } } == true) return cell
        val file = java.io.File(cell.filePath)
        if (!file.isFile) {
            AppLogger.info("TRIG", "FILE set repair failed: missing MIDI file ${cell.filePath}")
            showToast("Cannot play MIDI file: file or FILE instruments unavailable")
            return null
        }
        val repaired = sets.createForCell(cell, MidiInitialPrograms.fromFile(file))
            ?.copy(trackInstrumentSets = cell.trackInstrumentSets)
        if (repaired == null) {
            AppLogger.info("TRIG", "FILE set repair failed: capacity full cell=${cell.id}")
            showToast("Cannot play MIDI file: FILE instrument-set capacity full")
            return null
        }
        store?.set(repaired)
        return repaired
    }
}

/** Pure route policy: FILE is default only when cell owns valid file set; explicit invalid FILE fails closed. */
internal fun resolveCellTrackChannel(
    localChannel: Int,
    cell: SequencerCell?,
    track: Int,
    sets: List<FileInstrumentSetStore.InstrumentSet>
): Int {
    if (cell == null) return resolveSynthChannel(localChannel, InstrumentSetSource.MAIN, 0)
    val choice = cell.trackInstrumentSets[track]
    val source = when (choice) {
        TRACK_INSTRUMENT_MAIN -> InstrumentSetSource.MAIN
        TRACK_INSTRUMENT_FILE -> InstrumentSetSource.FILE
        else -> InstrumentSetSource.FILE
    }
    if (source == InstrumentSetSource.MAIN) return resolveSynthChannel(localChannel, source, 0)
    val base = sets.firstOrNull { it.id == cell.instrumentSetId }?.channelBase ?: return -1
    return resolveSynthChannel(localChannel, source, base)
}

/** Null local preserves source channel; FILE uses encoded additive base for preserved events. */
internal fun resolveTrackRoute(localChannel: Int?, fileSource: Boolean, channelBase: Int?): Int {
    if (localChannel == null) {
        if (!fileSource) return -1
        val base = channelBase ?: return -2
        return if (base in 16..240 && base % 16 == 0) 256 + base else -2
    }
    if (localChannel !in 0..15) return -2
    if (!fileSource) return localChannel
    val base = channelBase ?: return -2
    if (base !in 16..240 || base % 16 != 0) return -2
    return base + localChannel
}

/**
 * Pure MIDI-import decision: a freshly imported MIDI file owns nothing of the
 * old cell's file-specific routing. Carried track selections/remaps and a
 * MAIN instrument-set choice would route the new file's events into MAIN
 * channels 0–15 and let its program changes clobber the main instruments, so
 * they reset unconditionally; the channel remap resets with them. Trigger,
 * loop, mode, asset and instrument-set identity fields are untouched, and the
 * cell keeps its tempo unless the file supplies a readable one (> 0).
 */
internal fun planMidiImportReset(cell: SequencerCell, tempoFromFile: Float): SequencerCell =
    cell.copy(
        selectedTracks = null,
        trackChannels = emptyMap(),
        trackInstrumentSets = emptyMap(),
        channel = -1,
        tempo = if (tempoFromFile > 0f) tempoFromFile.toDouble() else cell.tempo,
    )
