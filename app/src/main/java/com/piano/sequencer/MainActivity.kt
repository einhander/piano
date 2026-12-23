package com.piano.sequencer

import android.content.ClipData
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.ContextWrapper
import android.content.Intent
import android.content.ServiceConnection
import android.content.UriPermission
import android.graphics.Color
import android.graphics.Typeface
import android.net.Uri
import android.os.Bundle
import android.os.IBinder
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import android.provider.DocumentsContract
import android.text.util.Linkify
import android.view.Gravity
import android.view.MotionEvent
import android.view.ViewGroup
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import android.media.midi.MidiDeviceInfo
import android.media.midi.MidiManager
import android.os.Handler
import android.os.Looper
import java.io.File
import java.util.Locale
import java.util.UUID
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import com.piano.sequencer.midi.ChordRecorder
import com.piano.sequencer.midi.MidiDeviceManager
import com.piano.sequencer.midi.MidiLoadingPolicy
import com.piano.sequencer.midi.MidiFileMappingStore
import com.piano.sequencer.midi.MidiInputReceiver
import com.piano.sequencer.midi.MidiFileTriggerController
import com.piano.sequencer.midi.PitchBendChannelResolver
import com.piano.sequencer.midi.MultiChannelResolver
import com.piano.sequencer.midi.MidiIngressRouter
import com.piano.sequencer.midi.MidiInputTrace
import com.piano.sequencer.midi.ActionMidiMapper
import com.piano.sequencer.midi.MidiAction
import com.piano.sequencer.midi.MidiTriggerType
import com.piano.sequencer.midi.SequencerCell
import com.piano.sequencer.midi.noteToName
import com.piano.sequencer.project.PseqArchive
import com.piano.sequencer.project.PseqCell
import com.piano.sequencer.project.PseqDocument
import com.piano.sequencer.project.PseqFormatException
import com.piano.sequencer.project.ProjectRepository
import com.piano.sequencer.service.PlaybackService
import com.piano.sequencer.ui.MultiChannelDialog
import java.io.ByteArrayInputStream
import java.io.IOException
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.LinkedHashMap
import java.util.concurrent.Executors
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicReference

class MainActivity : AppCompatActivity(), RuntimeDiagnosticsDelegate {
    private val midiWorker = Executors.newSingleThreadExecutor { r ->
        Thread(r, "MainMidiWorker").apply { isDaemon = true }
    }
    private val projectIoWorker = Executors.newSingleThreadExecutor { r ->
        Thread(r, "ProjectIoWorker").apply { isDaemon = true }
    }
    private val projectIoFailure = AtomicReference<Throwable?>(null)
    // Protected by exitLock. At most one worker task, with one latest value per channel.
    private val pendingChannelVolumes = IntArray(16) { -1 }
    private var channelVolumeDrainQueued = false

    private lateinit var layout: LinearLayout
    private lateinit var statusText: TextView
    private lateinit var c4Button: Button
    private lateinit var d4Button: Button
    private lateinit var e4Button: Button
    private lateinit var diagnosticNotes: DiagnosticNoteInput
    private lateinit var panicButton: Button
    private lateinit var projectsButton: Button
    private lateinit var aboutButton: Button
    private lateinit var settingsButton: Button
    private lateinit var instrumentsButton: Button
    private lateinit var effectsButton: Button
    private lateinit var midiStatusText: TextView
    private lateinit var midiDeviceButton: Button
    private lateinit var multiChannelButton: Button
    private lateinit var recordButton: Button
    private var pendingRecordingAfterFolderPick = false
    private var recordingFolderPickerOpen = false
    private var audioRecordingActive = false
    private var audioRecordingStarting = false
    private var audioRecordingStopping = false

    private var selectedDeviceName: String? = null

    // True when the user explicitly chose "Disconnect" — suppresses the
    // auto-reconnect in onResume so the disconnected state is sticky.
    private var userDisconnected = false

    // App log views — built when the About dialog opens, nulled on dismiss.
    // Null while the dialog is closed; refreshLog()/updateLogFolderLabel()
    // are no-ops in that case.
    private var tvLog: TextView? = null
    private var tvLogFolder: TextView? = null

    private lateinit var projectRepo: ProjectRepository

    private lateinit var midiManager: MidiDeviceManager
    private lateinit var midiLoadingPolicy: MidiLoadingPolicy
    private lateinit var midiInputReceiver: MidiInputReceiver
    private lateinit var midiIngress: MidiIngressRouter
    private val actionMidiMapper get() = (application as PianoApp).actionMidiMapper

    private fun dispatchActionMidi(action: MidiAction) {
        runOnUiThread {
            when (action) {
                MidiAction.RECORD -> toggleAudioRecording()
                MidiAction.PANIC -> dispatchMidi { it.panic() }
                MidiAction.MULTI -> {
                    setMultiChannelEnabled(!multiChannelEnabled)
                    (application as PianoApp).notifyActionMidiLearn(
                        ActionMidiMapper.Result(consumed = true, action = MidiAction.MULTI)
                    )
                }
            }
        }
    }

    /** Toggle broadcast mode without changing the user's selected channel mask. */
    private fun setMultiChannelEnabled(enabled: Boolean) {
        multiChannelEnabled = enabled
        getSharedPreferences("piano_prefs", MODE_PRIVATE).edit()
            .putBoolean("multi_channel_enabled", enabled)
            .putInt("multi_channel_mask", multiChannelMask)
            .apply()
        if (::multiChannelButton.isInitialized) multiChannelButton.text = multiChannelLabel()
    }

    private fun toggleAudioRecording() {
        if (audioRecordingActive) onStopRecordingRequested()
        else onStartRecordingRequested()
    }

    // Channel of the last note played — pitch bend / mod / breath follow this
    // channel. -1 until the first note. MIDI input callbacks run on binder
    // threads (MidiReceiver.onSend); @Volatile for cross-thread visibility of
    // lastNoteChannel (an Int write is atomic, so worst case is one transient
    // stale channel).
    @Volatile
    private var lastNoteChannel: Int = -1

    // Fallback channels for pitch bend / mod / breath before the first note
    // is played — user-configurable in Settings (bit i set = channel i
    // active, default 1 = channel 1). Written on the main thread (onResume),
    // read on binder threads (MIDI callback).
    @Volatile
    private var pitchBendChannelsMask: Int = 1

    @Volatile
    private var multiChannelEnabled: Boolean = false
    @Volatile
    private var multiChannelMask: Int = 0

    // Live re-enumeration: notified when any MIDI device is added/removed
    // (e.g. a virtual MIDI device connected after the app started).
    private val midiDeviceCallback = object : MidiManager.DeviceCallback() {
        override fun onDeviceAdded(deviceInfo: MidiDeviceInfo) {
            if (exitPending) return
            if (StartupDiagnosticPolicy.blocksMidiAutomation((application as PianoApp).runtimeDiagnosticsCoordinator.startupDiagnosticState)) return
            if (!midiLoadingPolicy.allowAutomaticLoading()) return
            refreshMidiStatus()
            if (!midiManager.isConnected() && !userDisconnected) {
                val prefs = getSharedPreferences("piano_prefs", MODE_PRIVATE)
                val persistedKey = prefs.getString("midi_device_key", null)
                val keyMatches = persistedKey != null &&
                    midiManager.stableKey(deviceInfo) == persistedKey
                if (persistedKey == null || keyMatches) {
                    enumerateAndConnectMidi(deviceInfo)
                }
            }
        }
        override fun onDeviceRemoved(deviceInfo: MidiDeviceInfo) {
            if (exitPending) return
            if (StartupDiagnosticPolicy.blocksMidiAutomation((application as PianoApp).runtimeDiagnosticsCoordinator.startupDiagnosticState)) return
            refreshMidiStatus()
            val active = midiManager.getCurrentDevice()
            if (active != null && midiManager.stableKey(active) == midiManager.stableKey(deviceInfo)) {
                midiManager.disconnect()
                if (midiLoadingPolicy.allowAutomaticLoading() && !userDisconnected) enumerateAndConnectMidi()
            }
        }
    }

    @Volatile
    private var playbackService: PlaybackService? = null
    private var serviceBound = false
    @Volatile private var exitPending = false
    private val exitLock = Any()
    private val underrunHandler = Handler(Looper.getMainLooper())
    private val underrunWorker = Executors.newSingleThreadExecutor { r ->
        Thread(r, "UnderrunPoll").apply { isDaemon = true }
    }
    @Volatile private var underrunPollActive = false
    @Volatile private var underrunPollInFlight = false
    private var audioStatusRunning: Boolean? = null
    private var underrunCount: Int? = null
    private val underrunPoll = object : Runnable {
        override fun run() {
            if (!underrunPollActive || exitPending || isFinishing || isDestroyed) return
            val target = playbackService
            if (serviceBound && target != null && !underrunPollInFlight) {
                underrunPollInFlight = true
                underrunWorker.execute {
                    val count = runCatching { target.getUnderrunCount() }.getOrNull()
                    runOnUiThread {
                        underrunPollInFlight = false
                        if (underrunPollActive && !exitPending && !isFinishing && !isDestroyed &&
                            serviceBound && playbackService === target && count != null) {
                            underrunCount = count
                            updateAudioStatus()
                        }
                    }
                }
            }
            if (underrunPollActive && !exitPending) underrunHandler.postDelayed(this, 1_000)
        }
    }

    private fun updateAudioStatus() {
        val running = audioStatusRunning ?: return
        val count = underrunCount ?: return
        val existing = statusText.text.toString()
        if (existing.startsWith("Piano Sequencer — running (underruns:") ||
            existing == "Piano Sequencer — audio start failed") {
            if (running) statusText.text = "Piano Sequencer — running (underruns: ${if (count < 0) "unavailable" else count})"
        }
    }

    private fun startUnderrunPolling() {
        if (exitPending || isFinishing || isDestroyed) return
        underrunPollActive = true
        underrunHandler.removeCallbacks(underrunPoll)
        underrunHandler.post(underrunPoll)
    }

    private fun stopUnderrunPolling() {
        underrunPollActive = false
        underrunHandler.removeCallbacks(underrunPoll)
    }
    @Volatile private var engineBootThread: Thread? = null
    @Volatile private var midiSynthReady = false
    @Volatile private var midiOpenPending = false

    // SAF folder picker for the crash log destination (crash.log)
    private val logFolderLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocumentTree()
    ) { uri ->
        uri?.let {
            contentResolver.takePersistableUriPermission(
                it,
                Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
            )
            LogFolder.set(this@MainActivity, it)
            updateLogFolderLabel()
            Toast.makeText(this@MainActivity, "Log folder selected", Toast.LENGTH_SHORT).show()
        }
    }

    // SAF "save as" picker: writes the current App Log to the chosen file.
    private val saveLogLauncher = registerForActivityResult(
        ActivityResultContracts.CreateDocument("text/plain")
    ) { uri ->
        if (uri == null) return@registerForActivityResult
        val entries = AppLogger.getAll()
        if (entries.isEmpty()) {
            Toast.makeText(this, "Log is empty", Toast.LENGTH_SHORT).show()
            return@registerForActivityResult
        }
        val text = entries.joinToString("\n")
        try {
            contentResolver.openOutputStream(uri)?.use { it.write(text.toByteArray()) }
            Toast.makeText(this, "Log saved", Toast.LENGTH_SHORT).show()
        } catch (e: Exception) {
            Toast.makeText(this, "Save failed: ${e.message}", Toast.LENGTH_LONG).show()
        }
    }

    // SAF file picker for MIDI import
    private val midiImportLauncher = registerForActivityResult(
        ActivityResultContracts.GetContent()
    ) { uri ->
        if (exitPending) return@registerForActivityResult
        uri?.let {
            projectRepo.importResource(it, "imported.mid") { result ->
                runOnUiThread {
                    result.onSuccess { path ->
                        Toast.makeText(this@MainActivity, "MIDI imported: $path", Toast.LENGTH_SHORT).show()
                    }.onFailure {
                        Toast.makeText(this@MainActivity, "Import failed: ${it.message}", Toast.LENGTH_SHORT).show()
                    }
                }
            }
        }
    }

    // Keep project extension as .pseq. Using application/zip makes DocumentsUI
    // append .zip to the suggested filename even though ZIP is only the
    // internal container format.
    private val saveProjectLauncher = registerForActivityResult(
        ActivityResultContracts.CreateDocument("application/x-piano-sequencer")
    ) { uri ->
        if (uri != null) saveProjectToUri(uri)
    }

    private val recordingFolderLauncher = registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        recordingFolderPickerOpen = false
        val continueRecording = pendingRecordingAfterFolderPick
        pendingRecordingAfterFolderPick = false
        if (uri == null) {
            if (continueRecording) audioRecordingStarting = false
            updateRecordingFolderLabel()
            return@registerForActivityResult
        }
        try {
            RecordingFolder.save(this, uri)
            updateRecordingFolderLabel()
            if (continueRecording) createRecordingInSavedFolder()
        } catch (t: Throwable) {
            if (continueRecording) audioRecordingStarting = false
            updateRecordingFolderLabel()
            uiToast("Could not save recording folder: ${t.message}")
        }
    }

    // SAF document opener for .pseq project load. MIME is unreliable for
    // .pseq (same reason as the SF2 picker) — content is validated on load.
    private val loadProjectLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) loadProjectFromUri(uri)
    }

    private val serviceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            val binder = service as? PlaybackService.PlaybackBinder
            if (binder == null) {
                Toast.makeText(this@MainActivity, "Unexpected binder type", Toast.LENGTH_SHORT).show()
                return
            }
            playbackService = binder.getService()
            serviceBound = true
            (application as PianoApp).instrumentEffectCcController.attach(this@MainActivity, playbackService!!)
            if (exitPending) return

            // Bind trigger controller (singleton) — cheap ref storage, safe on main thread
            MidiFileTriggerController.get(this@MainActivity).bind(this@MainActivity, playbackService!!)
            refreshLog()

            // Move engine boot OFF the main thread
            engineBootThread = Thread({
                val svc = playbackService ?: return@Thread
                // Install the native crash handler FIRST so a native crash
                // (e.g. while loading the LSP bundle) leaves a backtrace in
                // filesDir/native_crash.log that we surface on the next launch.
                try {
                    NativeEngineBridge.nativeInitCrashHandler(filesDir.absolutePath)
                } catch (e: Throwable) {
                    AppLogger.warn("MainActivity", "crash handler install failed: ${e.message}")
                }
                // Surface any native crash captured on a previous launch.
                val prevCrash = readNativeCrashLog()
                if (prevCrash != null) {
                    AppLogger.error("MainActivity", "Previous launch native crash:\n$prevCrash")
                }
                // Surface the linker stderr captured on a previous launch (the
                // reason for a load-time SIGABRT — the Bionic/linker fatal
                // message, which the backtrace alone does not show).
                val prevStderr = readLspLoadStderr()
                if (prevStderr != null) {
                    AppLogger.error("MainActivity", "Previous launch linker stderr (LSP load):\n$prevStderr")
                }
                // On sdk>=30 the abort reason goes to logd, not fd 2, so the
                // stderr capture is often empty — the logcat capture (filtered
                // to this pid, tags linker/DEBUG/libc/AndroidRuntime) is the
                // authoritative source of the abort message text.
                val prevLogcat = readLspLoadLogcat()
                if (prevLogcat != null) {
                    AppLogger.error("MainActivity", "Previous launch logcat (LSP load):\n$prevLogcat")
                }
                // The prepare-phase marker tells us WHICH LSP call (instantiate
                // / connect_port / activate) was in progress when the abort
                // fired — the backtrace alone can't distinguish them.
                val prevMarker = readLspPrepareMarker()
                if (prevMarker != null) {
                    AppLogger.error("MainActivity", "Previous launch LSP prepare marker:\n$prevMarker")
                }
                val cpuConfig = AudioCpuConfig.read(getSharedPreferences("piano_prefs", MODE_PRIVATE))
                NativeEngineBridge.nativeConfigureAudioCpu(cpuConfig.fastCores, cpuConfig.synthCores)
                if (!NativeEngineBridge.nativeInit()) {
                    setDiagnosticFailure("native-init-failed")
                    AppLogger.error("MainActivity", "nativeInit() failed")
                    runOnUiThread { if (!isFinishing && !isDestroyed) Toast.makeText(this@MainActivity, "Native init failed", Toast.LENGTH_LONG).show() }
                    return@Thread
                }
                AppLogger.info("MainActivity", "Native engine initialized")

                val openResult = svc.openAudio()
                if (openResult != 0) {
                    setDiagnosticFailure("audio-open-failed")
                    AppLogger.error("MainActivity", "Audio open failed: $openResult")
                    runOnUiThread { if (!isFinishing && !isDestroyed) Toast.makeText(this@MainActivity, "Audio open failed: $openResult", Toast.LENGTH_SHORT).show() }
                    return@Thread
                }
                AppLogger.info("MainActivity", "Audio opened successfully")
                (application as PianoApp).updateStartupDiagnosticState("audio-stream-created", true)

                // Fix #3: use the ACTUAL Oboe stream rate (device rate, e.g.
                // 44100 or 48000) for the engine, not the hardcoded 48000. The
                // FluidSynth sample rate is fixed at init (it cannot be changed
                // after creation in this FluidSynth version), so this must be
                // the real rate — otherwise the transport tick math and the
                // synth render rate disagree.
                val actualRate = svc.getSampleRate()
                if (!svc.initEngine(actualRate, 512)) {
                    setDiagnosticFailure("engine-init-failed")
                    AppLogger.error("MainActivity", "Engine init failed")
                    runOnUiThread { if (!isFinishing && !isDestroyed) Toast.makeText(this@MainActivity, "Engine init failed", Toast.LENGTH_SHORT).show() }
                    return@Thread
                }
                AppLogger.info("MainActivity", "Engine initialized (${actualRate}Hz, 512 buffer)")

                // Prepare plugins before the first audio callback. Bundle failure is
                // non-fatal: the engine continues with its passthrough chain.
                loadMasterEffectBundle(svc)
                loadInstrumentEffectBundle(svc)
                // attach() can precede native initialization; refresh after the
                // registry and persisted rack state are ready.
                (application as PianoApp).instrumentEffectCcController.refreshCache()

                // Restore persisted state (SF2, polyphony, master gain, channel programs)
                restorePersistedState(svc)

                // Start audio
                synchronized(exitLock) {
                    if (exitPending) return@Thread
                    svc.startAudio()
                }
                val playing = svc.isAudioPlaying() == true
                if (!playing) setDiagnosticFailure("audio-start-failed")
                publishMidiReadiness(playing)
                // Query only after nativeInit/open/init; binding and Activity
                // recreation must reflect backend state, never a stale UI flag.
                val audioRecordingState = svc.audioRecordingState()

                // Warm the MIDI file event cache for all assigned cells
                MidiFileTriggerController.get(this@MainActivity).preloadAll()

                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    audioStatusRunning = playing
                    statusText.text = if (playing) "Piano Sequencer — running (underruns: ${underrunCount ?: "…"})"
                                      else "Piano Sequencer — audio start failed"
                    setAudioRecordingState(audioRecordingState)
                }
            }, "EngineBoot").apply { isDaemon = true }.also { it.start() }
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            serviceBound = false
            playbackService = null
        }
    }

    private fun withService(action: (PlaybackService) -> Unit) {
        if (!allowAudioDiagnosticAction()) return
        if (serviceBound && playbackService != null) {
            action(playbackService!!)
        } else {
            runOnUiThread {
                if (!isFinishing && !isDestroyed) {
                    Toast.makeText(this, "Service not connected", Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    private fun allowAudioDiagnosticAction(): Boolean {
        if (StartupDiagnosticPolicy.allowsAudioAction((application as PianoApp).runtimeDiagnosticsCoordinator.startupDiagnosticState)) return true
        runOnUiThread { if (!isFinishing && !isDestroyed) Toast.makeText(this, "MIDI-only test: audio actions disabled; use Audio diagnostics or Exit", Toast.LENGTH_SHORT).show() }
        return false
    }

    /** Sends one keyboard message to every target channel of multi-channel broadcast. */
    private fun sendToTargets(statusBase: Int, d1: Int, d2: Int, base: IntArray) {
        synchronized(exitLock) {
            if (exitPending) return
            val targets = MultiChannelResolver.resolve(base, multiChannelMask, multiChannelEnabled)
            val service = playbackService
            if (service == null) {
                AppLogger.warn("MIDI", "MIDI send unavailable: service not connected status=0x${statusBase.toString(16)} d1=$d1 d2=$d2")
                uiToast("Service not connected")
                return
            }
            midiWorker.execute { for (t in targets) service.sendMidiMessage(statusBase or t, d1, d2) }
        }
    }

    private fun queueChannelVolume(channel: Int, value: Int) {
        synchronized(exitLock) {
            if (exitPending) return
            val clamped = ChannelVolumePreferences.save(
                getSharedPreferences("piano_prefs", MODE_PRIVATE), channel, value
            )
            val service = playbackService ?: return
            pendingChannelVolumes[channel] = clamped
            if (channelVolumeDrainQueued) return
            channelVolumeDrainQueued = true
            midiWorker.execute {
                try {
                    while (true) {
                        val batch = synchronized(exitLock) {
                            if (pendingChannelVolumes.all { it < 0 }) {
                                channelVolumeDrainQueued = false
                                return@execute
                            }
                            pendingChannelVolumes.copyOf().also { pendingChannelVolumes.fill(-1) }
                        }
                        for (ch in batch.indices) {
                            if (batch[ch] >= 0 && !service.setChannelVolume(ch, batch[ch])) {
                                AppLogger.error("MIDI", "Channel volume apply queue full/invalid: channel=$ch value=${batch[ch]}; preference retained")
                                uiToast("Channel ${ch + 1} volume could not be applied; retry by adjusting it again")
                            }
                        }
                    }
                } catch (error: Exception) {
                    synchronized(exitLock) {
                        channelVolumeDrainQueued = false
                        pendingChannelVolumes.fill(-1)
                    }
                    AppLogger.warn("MIDI", "Channel volume update failed: ${error.message}")
                }
            }
        }
    }

    private fun dispatchMidi(action: (PlaybackService) -> Unit) {
        synchronized(exitLock) {
            if (exitPending) return
            val service = playbackService
            if (service == null) {
                uiToast("Service not connected")
                return
            }
            midiWorker.execute { action(service) }
        }
    }

    /** Toast on the main thread; no-op if the activity is finishing/destroyed. */
    private fun uiToast(msg: String, length: Int = Toast.LENGTH_SHORT) {
        runOnUiThread {
            if (isFinishing || isDestroyed) return@runOnUiThread
            Toast.makeText(this, msg, length).show()
        }
    }

    private fun refreshMidiStatus() {
        if (isFinishing || isDestroyed) return
        if (!midiLoadingPolicy.allowAutomaticLoading()) return
        val devices = midiManager.listDevices()
        when {
            devices.isEmpty() -> {
                midiStatusText.text = "MIDI: no devices"
                midiDeviceButton.text = "MIDI: no devices"
            }
            !midiManager.isConnected() -> {
                midiStatusText.text = "MIDI: disconnected"
                midiDeviceButton.text = "MIDI: disconnected"
            }
            else -> {
                midiManager.getCurrentDevice()?.let {
                    val name = midiManager.deviceName(it)
                    midiStatusText.text = "MIDI: $name"
                    midiDeviceButton.text = name
                }
            }
        }
    }

    /**
     * Toolbar label for the multi-channel mode: "Multi" when off, a compact
     * 1-based channel list when on ("Multi: 1,5"), "Multi: all" for all 16,
     * "Multi: none" when on with an empty selection (a no-op broadcast).
     */
    private fun multiChannelLabel(): String {
        if (!multiChannelEnabled) return "Multi"
        val mask = multiChannelMask and 0xFFFF
        if (mask == 0xFFFF) return "Multi: all"
        if (mask == 0) return "Multi: none"
        val names = StringBuilder()
        for (c in 0..15) if ((mask shr c) and 1 == 1) {
            if (names.isNotEmpty()) names.append(',')
            names.append(c + 1)
        }
        return "Multi: $names"
    }

    /**
     * Recording integration seam, called on the main thread. Launch SAF CreateDocument
     * here, then start recording on a worker only after a non-null URI is returned.
     * Call setAudioRecordingActive(true) only after the backend confirms success;
     * cancellation or failure must leave the button idle.
     */
    private fun onStartRecordingRequested() {
        if (audioRecordingStarting || audioRecordingStopping || audioRecordingActive) return
        audioRecordingStarting = true
        recordButton.isEnabled = false
        updateRecordingFolderLabel()
        if (recordingFolderUri() == null) {
            pendingRecordingAfterFolderPick = true
            launchRecordingFolderPicker()
        } else createRecordingInSavedFolder()
    }

    private fun recordingFolderUri(): Uri? = RecordingFolder.get(this)

    private fun launchRecordingFolderPicker() {
        if (recordingFolderPickerOpen) return
        recordingFolderPickerOpen = true
        updateRecordingFolderLabel()
        try { recordingFolderLauncher.launch(recordingFolderUri()) }
        catch (t: Throwable) {
            recordingFolderPickerOpen = false
            pendingRecordingAfterFolderPick = false
            audioRecordingStarting = false
            updateRecordingFolderLabel()
            uiToast("Could not open recording folder picker: ${t.message}")
        }
    }

    private fun createRecordingInSavedFolder() {
        val tree = recordingFolderUri()
        if (tree == null) { audioRecordingStarting = false; updateRecordingFolderLabel(); return }
        projectIoWorker.execute {
            var uri: Uri? = null
            var error: Throwable? = null
            try {
                val parent = DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree))
                val stamp = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss", Locale.US).format(LocalDateTime.now())
                uri = DocumentsContract.createDocument(contentResolver, parent, "audio/mpeg", "Piano-$stamp-${UUID.randomUUID()}.mp3")
                if (uri == null) throw IOException("Could not create MP3 in selected folder")
            } catch (t: Throwable) { error = t }
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                if (uri != null) startAudioRecordingForUri(uri!!)
                else { audioRecordingStarting = false; updateRecordingFolderLabel(); uiToast("Could not create recording: ${error?.message ?: "folder unavailable"}") }
            }
        }
    }

    private fun updateRecordingFolderLabel() {
        RecordingFolder.busy = recordingFolderPickerOpen || audioRecordingStarting ||
            audioRecordingStopping || audioRecordingActive
        if (::recordButton.isInitialized && !audioRecordingStarting && !audioRecordingStopping) {
            recordButton.isEnabled = true
        }
    }

    /** Stop/finalize on a worker; return to idle only after backend confirmation. */
    private fun onStopRecordingRequested() {
        if (audioRecordingStopping || audioRecordingStarting) return
        audioRecordingStopping = true
        recordButton.isEnabled = false
        updateRecordingFolderLabel()
        projectIoWorker.execute {
            var stopped = false
            var error: Throwable? = null
            try {
                val service = playbackService
                    ?: throw IllegalStateException("Playback service is disconnected")
                stopped = service.stopAudioRecording()
                if (!stopped) error = IllegalStateException("Native recorder did not finalize successfully")
            } catch (t: Throwable) {
                error = t
            }
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                audioRecordingStopping = false
                recordButton.isEnabled = true
                if (stopped) {
                    setAudioRecordingActive(false)
                } else {
                    val state = runCatching { playbackService?.audioRecordingState() ?: 3 }.getOrDefault(3)
                    setAudioRecordingState(state)
                    uiToast(if (state == 3) "Recording incomplete; output may be unusable. ${error?.message ?: "Stop failed"}"
                        else "Recording stop pending: ${error?.message ?: "unknown error"}")
                }
                updateRecordingFolderLabel()
            }
        }
    }

    private fun startAudioRecordingForUri(uri: Uri) {
        projectIoWorker.execute {
            var parcelFd: ParcelFileDescriptor? = null
            var detachedFd = -1
            var transferred = false
            var error: Throwable? = null
            try {
                val service = playbackService
                    ?: throw IllegalStateException("Playback service is disconnected")
                parcelFd = contentResolver.openFileDescriptor(uri, "w")
                    ?: throw IOException("Provider did not open destination")
                detachedFd = parcelFd.detachFd()
                parcelFd.close()
                parcelFd = null
                transferred = service.startAudioRecording(detachedFd)
                if (!transferred) throw IllegalStateException("Native recorder rejected destination")
                detachedFd = -1 // native closes fd after successful finalization
            } catch (t: Throwable) {
                error = t
            } finally {
                try { parcelFd?.close() } catch (_: Throwable) { }
                if (!transferred && detachedFd >= 0) {
                    try { ParcelFileDescriptor.adoptFd(detachedFd).close() } catch (_: Throwable) { }
                }
            }

            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                audioRecordingStarting = false
                recordButton.isEnabled = true
                if (transferred) {
                    setAudioRecordingActive(true)
                } else {
                    setAudioRecordingActive(false)
                    uiToast("Could not start recording: ${error?.message ?: "unknown error"}")
                }
                updateRecordingFolderLabel()
            }
        }
    }

    /** Render confirmed backend state on the main thread, including after rebinding. */
    private fun setAudioRecordingActive(active: Boolean) {
        audioRecordingActive = active
        recordButton.text = if (active) "Stop recording" else "Record"
        recordButton.contentDescription = if (active) {
            "Recording audio. Stop recording"
        } else {
            "Record audio to a file"
        }
        recordButton.isSelected = active
        updateRecordingFolderLabel()
    }

    private fun setAudioRecordingState(state: Int) {
        when (state) {
            1 -> setAudioRecordingActive(true)
            2 -> {
                // stop() timed out while waiting for callback quiescence; allow
                // another worker-thread stop attempt instead of stranding session.
                audioRecordingActive = true
                recordButton.text = "Retry finalization"
                recordButton.contentDescription = "Recording finalization pending. Retry stop"
                recordButton.isSelected = false
                recordButton.isEnabled = true
                updateRecordingFolderLabel()
            }
            else -> {
                setAudioRecordingActive(false)
                recordButton.isEnabled = true
                if (state == 3) uiToast("Recording incomplete; output may be unusable")
                updateRecordingFolderLabel()
            }
        }
    }

    private fun connectToDevice(deviceInfo: MidiDeviceInfo, persist: Boolean = true) {
        synchronized(exitLock) {
            if (exitPending) return
            midiManager.connect(deviceInfo)
            selectedDeviceName = midiManager.deviceName(deviceInfo)
            userDisconnected = false
            if (persist) {
                // Persist the selected device's stable key.
                getSharedPreferences("piano_prefs", MODE_PRIVATE).edit().putString(
                    "midi_device_key",
                    midiManager.stableKey(deviceInfo)
                ).apply()
            }
        }
    }

    private fun publishMidiReadiness(ready: Boolean) {
        runOnUiThread {
            if (isFinishing || isDestroyed || exitPending) return@runOnUiThread
            midiSynthReady = ready
            midiLoadingPolicy.setSynthReady(ready)
            val state = (application as PianoApp).activeStartupDiagnosticPlan
            if (state != null) {
                (application as PianoApp).updateStartupDiagnosticState(if (ready) "audio-ready" else "audio-not-playing", false)
                if (StartupDiagnosticPolicy.onAudioCompleted(state.plan)) runDiagnosticMidi(state.plan)
                else if (state.plan.order == StartupOrder.AUDIO_ONLY) (application as PianoApp).updateStartupDiagnosticState("complete", true)
            } else if (ready) enumerateAndConnectMidi()
        }
    }

    private fun setDiagnosticFailure(phase: String) { (application as PianoApp).updateStartupDiagnosticState(phase, false) }

    private fun runDiagnosticMidi(state: StartupDiagnosticPlan, after: (() -> Unit)? = null) {
        val app = application as PianoApp
        val planToken = app.activeStartupDiagnosticPlan
        fun active() = !exitPending && !isFinishing && !isDestroyed && planToken != null && app.activeStartupDiagnosticPlan?.plan === planToken.plan
        if (!active()) return
        val devices = midiManager.listDevices()
        val target = StartupDiagnosticPolicy.selectMidiTarget(state.deviceKey, devices) { midiManager.stableKey(it) }
        if (target == null) { if (active()) { app.updateStartupDiagnosticState("midi-missing", false); after?.invoke() }; return }
        midiManager.connect(target) { result -> runOnUiThread {
            if (!active()) return@runOnUiThread
            app.updateStartupDiagnosticState(if (result.connected) "midi-connected" else "midi-failed", false)
            after?.invoke()
        } }
    }

    private fun enumerateAndConnectMidi(preferred: MidiDeviceInfo? = null) {
        if (StartupDiagnosticPolicy.blocksMidiAutomation((application as PianoApp).runtimeDiagnosticsCoordinator.startupDiagnosticState)) return
        if (exitPending || !midiLoadingPolicy.allowAutomaticLoading() || userDisconnected || midiManager.isConnected() || midiOpenPending) return
        val devices = midiManager.listDevices()
        if (devices.isEmpty()) {
            midiStatusText.text = "MIDI: no devices"
            midiDeviceButton.text = "MIDI: no devices"
            return
        }
        val prefs = getSharedPreferences("piano_prefs", MODE_PRIVATE)
        val key = prefs.getString("midi_device_key", null)
        val target = preferred?.takeIf { candidate -> devices.any { midiManager.stableKey(it) == midiManager.stableKey(candidate) } }
            ?: key?.let { saved -> devices.firstOrNull { midiManager.stableKey(it) == saved } }
            ?: selectedDeviceName?.let { name -> devices.firstOrNull { midiManager.deviceName(it) == name } }
            ?: devices[0]
        val persist = key != null && midiManager.stableKey(target) == key
        midiOpenPending = true
        if (!userDisconnected && !midiManager.isConnected()) connectToDevice(target, persist)
        else midiOpenPending = false
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val app = application as PianoApp
        val diagnosticState = app.activeStartupDiagnosticPlan ?: StartupDiagnosticPlanStore.load(getSharedPreferences("piano_prefs", MODE_PRIVATE))?.let { StartupDiagnosticState(it) }
        app.runtimeDiagnosticsCoordinator.updateStartupPlanState(diagnosticState)
        diagnosticNotes = DiagnosticNoteInput(
            noteOn = { note -> midiIngress.noteOn(0, note, 100) },
            noteOff = { note -> midiIngress.noteOff(0, note, 0) }
        )
        layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            val pad = (12 * resources.displayMetrics.density).toInt()
            setPadding(pad, pad, pad, pad)
            setBackgroundColor(getColor(R.color.ui_background))
        }
        statusText = TextView(this).apply {
            text = getString(R.string.ui_app_title)
            textSize = 14f
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        }
        c4Button = Button(this).apply {
            text = getString(R.string.ui_note_c4)
            setOnTouchListener { view, event ->
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN -> { diagnosticNotes.touchDown(60); true }
                    MotionEvent.ACTION_UP -> { diagnosticNotes.touchUp(60); view.performClick(); true }
                    MotionEvent.ACTION_CANCEL -> { diagnosticNotes.touchCancel(60); true }
                    else -> true
                }
            }
            setOnClickListener { diagnosticNotes.click(60) }
        }
        d4Button = Button(this).apply {
            text = getString(R.string.ui_note_d4)
            setOnTouchListener { view, event ->
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN -> { diagnosticNotes.touchDown(62); true }
                    MotionEvent.ACTION_UP -> { diagnosticNotes.touchUp(62); view.performClick(); true }
                    MotionEvent.ACTION_CANCEL -> { diagnosticNotes.touchCancel(62); true }
                    else -> true
                }
            }
            setOnClickListener { diagnosticNotes.click(62) }
        }
        e4Button = Button(this).apply {
            text = getString(R.string.ui_note_e4)
            setOnTouchListener { view, event ->
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN -> { diagnosticNotes.touchDown(64); true }
                    MotionEvent.ACTION_UP -> { diagnosticNotes.touchUp(64); view.performClick(); true }
                    MotionEvent.ACTION_CANCEL -> { diagnosticNotes.touchCancel(64); true }
                    else -> true
                }
            }
            setOnClickListener { diagnosticNotes.click(64) }
        }
        panicButton = Button(this).apply {
            text = getString(R.string.ui_panic)
            setOnClickListener {
                dispatchMidi { it.panic() }
                Toast.makeText(this@MainActivity, "Panic!", Toast.LENGTH_SHORT).show()
            }
        }
        projectsButton = Button(this).apply {
            text = getString(R.string.ui_projects)
            setOnClickListener { showProjectsDialog() }
        }
        aboutButton = Button(this).apply {
            text = getString(R.string.ui_about)
            setOnClickListener { showAboutDialog() }
        }
        settingsButton = Button(this).apply {
            text = getString(R.string.ui_settings)
            setOnClickListener {
                startActivity(Intent(this@MainActivity, SettingsActivity::class.java))
            }
        }
        instrumentsButton = Button(this).apply {
            text = getString(R.string.instruments_title)
            setOnClickListener {
                if (allowAudioDiagnosticAction()) startActivity(Intent(this@MainActivity, InstrumentActivity::class.java))
            }
        }
        effectsButton = Button(this).apply {
            text = getString(R.string.master_effects_title)
            setOnClickListener {
                if (allowAudioDiagnosticAction()) startActivity(Intent(this@MainActivity, EffectsActivity::class.java))
            }
        }
        val mixerButton = Button(this).apply {
            text = getString(R.string.mixer_title)
            setOnClickListener {
                if (allowAudioDiagnosticAction()) startActivity(Intent(this@MainActivity, MixerActivity::class.java))
            }
        }
        // Keep the original touch listeners and fields; only their parents change.
        val padRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
            )
            addView(c4Button, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            addView(d4Button, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            addView(e4Button, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        }
        val sequencerButton = Button(this).apply {
            text = getString(R.string.sequencer_title)
            setOnClickListener {
                if (allowAudioDiagnosticAction()) startActivity(Intent(this@MainActivity, SequencerActivity::class.java))
            }
        }
        val exitButton = Button(this).apply {
            text = getString(R.string.ui_exit)
            setOnClickListener {
                beginExplicitExit()
            }
        }

        midiStatusText = TextView(this).apply {
            text = "MIDI: checking..."
            textSize = 14f
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
            // Keep the original updated field without repeating the selector's name.
            visibility = View.GONE
        }

        midiDeviceButton = Button(this).apply {
            text = "MIDI: no devices"
            setOnClickListener {
                if (!midiLoadingPolicy.chooserCanLoadExplicitly()) {
                    Toast.makeText(this@MainActivity, "MIDI will load when the synthesizer is ready", Toast.LENGTH_SHORT).show()
                    return@setOnClickListener
                }
                val devices = midiManager.listDevices()
                if (devices.isEmpty()) {
                    Toast.makeText(this@MainActivity, "No MIDI input devices", Toast.LENGTH_SHORT).show()
                    midiDeviceButton.text = "MIDI: no devices"
                    return@setOnClickListener
                }
                val names = devices.map { midiManager.deviceName(it) } + "Disconnect"
                androidx.appcompat.app.AlertDialog.Builder(this@MainActivity)
                    .setTitle("MIDI device")
                    .setItems(names.toTypedArray()) { _, which ->
                        if (which < devices.size) {
                            if (!midiLoadingPolicy.chooserCanLoadExplicitly()) return@setItems
                            if (!StartupDiagnosticPolicy.blocksMidiAutomation((application as PianoApp).runtimeDiagnosticsCoordinator.startupDiagnosticState)) connectToDevice(devices[which])
                        } else {
                            midiManager.disconnect()
                            selectedDeviceName = null
                            userDisconnected = true
                            getSharedPreferences("piano_prefs", MODE_PRIVATE).edit()
                                .remove("midi_device_key").apply()
                        }
                    }
                    .show()
            }
        }

        // Multi-channel play mode: the keyboard plays on the selected
        // channels simultaneously (additive — the keyboard's own channel is
        // always included). Live mode: the dialog applies changes immediately
        // (no OK/apply) and persists them to piano_prefs.
        multiChannelButton = Button(this).apply {
            text = "Multi"
            setOnClickListener {
                MultiChannelDialog.show(
                    this@MainActivity,
                    multiChannelEnabled,
                    multiChannelMask,
                    ChannelVolumePreferences.snapshot(getSharedPreferences("piano_prefs", MODE_PRIVATE)),
                    onVolumeChange = ::queueChannelVolume
                ) { enabled, mask ->
                    multiChannelMask = mask
                    getSharedPreferences("piano_prefs", MODE_PRIVATE).edit()
                        .putInt("multi_channel_mask", mask)
                        .apply()
                    setMultiChannelEnabled(enabled)
                }
            }
        }

        recordButton = Button(this).apply {
            isAllCaps = false
            minHeight = (48 * resources.displayMetrics.density).toInt()
            setOnClickListener {
                if (exitPending) return@setOnClickListener
                if (audioRecordingActive) onStopRecordingRequested()
                else onStartRecordingRequested()
            }
        }
        fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()
        fun heading(label: Int) = TextView(this).apply {
            text = getString(label)
            textSize = 14f
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            setPadding(0, dp(8), 0, dp(4))
        }
        fun row(vararg views: View) = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
            views.forEach { view ->
                addView(view, LinearLayout.LayoutParams(0, -2, 1f).apply {
                    marginEnd = dp(4)
                    topMargin = dp(4)
                    bottomMargin = dp(4)
                })
            }
        }
        listOf(c4Button, d4Button, e4Button, panicButton, projectsButton,
            aboutButton, settingsButton, instrumentsButton, effectsButton,
            sequencerButton, exitButton, midiDeviceButton, multiChannelButton,
            recordButton).forEach {
            it.isAllCaps = false
            it.textSize = 14f
            it.minHeight = dp(48)
            it.minimumHeight = dp(48)
            it.minimumWidth = dp(48)
            it.minWidth = dp(48)
            it.setPadding(dp(8), dp(8), dp(8), dp(8))
        }
        listOf(instrumentsButton, mixerButton, effectsButton, sequencerButton, multiChannelButton).forEach {
            com.piano.sequencer.ui.UiControlStyle.apply(it, tonal = true)
        }
        listOf(projectsButton, settingsButton, aboutButton, midiDeviceButton,
            c4Button, d4Button, e4Button).forEach {
            com.piano.sequencer.ui.UiControlStyle.apply(it)
        }
        com.piano.sequencer.ui.UiControlStyle.apply(exitButton, destructive = true)
        padRow.dividerDrawable = android.graphics.drawable.ShapeDrawable().apply { intrinsicWidth = dp(4); alpha = 0 }
        padRow.showDividers = LinearLayout.SHOW_DIVIDER_MIDDLE
        val statusCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = getDrawable(R.drawable.card_frame)
            setPadding(dp(12), dp(8), dp(12), dp(8))
            addView(statusText)
            addView(midiStatusText)
            addView(LinearLayout(this@MainActivity).apply {
                gravity = android.view.Gravity.CENTER_VERTICAL
                addView(TextView(this@MainActivity).apply {
                    text = getString(R.string.ui_midi)
                    textSize = 13f
                    setPadding(0, 0, dp(8), 0)
                })
                addView(midiDeviceButton, LinearLayout.LayoutParams(0, -2, 1f))
            }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(4) })
        }
        layout.addView(statusCard)
        layout.addView(row(instrumentsButton, mixerButton))
        layout.addView(row(effectsButton, sequencerButton, multiChannelButton))
        layout.addView(heading(R.string.ui_test_notes))
        layout.addView(padRow)
        layout.addView(View(this).apply { setBackgroundColor(getColor(R.color.ui_outline)) },
            LinearLayout.LayoutParams(-1, dp(1)).apply { topMargin = dp(8); bottomMargin = dp(4) })
        layout.addView(row(projectsButton, settingsButton))
        layout.addView(row(aboutButton, exitButton))
        panicButton.background = getDrawable(R.drawable.ui_action_frame)
        panicButton.backgroundTintList = android.content.res.ColorStateList.valueOf(getColor(R.color.ui_danger))
        panicButton.setTextColor(getColor(R.color.ui_surface))
        recordButton.background = getDrawable(R.drawable.ui_action_frame)
        recordButton.backgroundTintList = getColorStateList(R.color.ui_record_background)
        recordButton.setTextColor(getColor(R.color.ui_surface))
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(getColor(R.color.ui_background))
            addView(TextView(this@MainActivity).apply {
                text = getString(R.string.ui_app_title) + " · " + getString(R.string.ui_live)
                textSize = 18f
                setTypeface(typeface, android.graphics.Typeface.BOLD)
                setTextColor(getColor(R.color.ui_surface))
                setBackgroundColor(getColor(R.color.ui_primary))
                setPadding(dp(12), dp(8), dp(12), dp(8))
                minimumHeight = dp(48)
            })
            addView(ScrollView(this@MainActivity).apply {
                isFillViewport = false
                addView(layout)
            }, LinearLayout.LayoutParams(-1, 0, 1f))
            // Safety and recording stay reachable even when the dashboard scrolls.
            addView(row(recordButton, panicButton).apply {
                setPadding(dp(12), dp(4), dp(12), dp(8))
            })
        }
        setContentView(root)
        updateRecordingFolderLabel()
        setAudioRecordingActive(false)

        // Setup MIDI receiver callback
        midiInputReceiver = MidiInputReceiver()
        midiIngress = MidiIngressRouter(
            { ch, note, vel, source -> MidiFileTriggerController.get(this).onNoteOn(ch, note, vel, source) },
            { ch, note, vel, source -> MidiFileTriggerController.get(this).onNoteOff(ch, note, vel, source) },
            { status, d1, d2, channel -> sendToTargets(status, d1, d2, intArrayOf(channel)) },
            { channel, note, velocity ->
                lastNoteChannel = channel
                if (ChordRecorder.isActive()) ChordRecorder.onNoteOn(channel, note, velocity)
            },
            { source -> midiInputReceiver.routeForPort(source) }
        )
        midiInputReceiver.setCallback(object : MidiInputReceiver.Callback {
            override fun onNoteOn(channel: Int, note: Int, velocity: Int, source: String) {
                withMidiIngress {
                    val result = actionMidiMapper.event(MidiTriggerType.NOTE_ON, channel, note, velocity, source)
                    if (result.captured != null || result.conflict != null) runOnUiThread { (application as PianoApp).notifyActionMidiLearn(result) }
                    result.action?.let(::dispatchActionMidi)
                    if (!result.consumed) midiIngress.noteOn(channel, note, velocity, source)
                }
            }
            override fun onNoteOff(channel: Int, note: Int, velocity: Int, source: String) {
                withMidiIngress {
                    if (!actionMidiMapper.consumesNoteOff(channel, note, source)) midiIngress.noteOff(channel, note, velocity, source)
                }
            }
            override fun onControlChange(channel: Int, controller: Int, value: Int, source: String) {
                withMidiIngress {
                val actionResult = actionMidiMapper.event(MidiTriggerType.CC, channel, controller, value, source)
                if (actionResult.captured != null || actionResult.conflict != null) runOnUiThread { (application as PianoApp).notifyActionMidiLearn(actionResult) }
                actionResult.action?.let(::dispatchActionMidi)
                if (actionResult.consumed) return@withMidiIngress
                val effectController = (application as PianoApp).instrumentEffectCcController
                midiIngress.controlChange(
                    channel, controller, value, source,
                    effectLearning = { effectController.isLearning() },
                    effectLearn = { effectController.onControlChange(source, channel, controller, value) },
                    trigger = { MidiFileTriggerController.get(this@MainActivity).onControlChange(channel, controller, value, source) },
                    effectMapping = { effectController.onControlChange(source, channel, controller, value) },
                    forward = {
                        MidiInputTrace.routine("cc-outcome-$channel-$controller", value.toString()) {
                            "CC ch=${channel + 1} controller=$controller value=$value outcome=not-consumed/forwarded"
                        }
                        if (controller in 0..1) {
                            val base = PitchBendChannelResolver.resolve(lastNoteChannel, pitchBendChannelsMask)
                            sendToTargets(0xB0, controller, value, base)
                        } else sendToTargets(0xB0, controller, value, intArrayOf(channel))
                    }
                )
                }
            }
            override fun onProgramChange(channel: Int, program: Int, source: String) {
                withMidiIngress {
                val actionResult = actionMidiMapper.event(MidiTriggerType.PROGRAM, channel, program, 0, source)
                if (actionResult.captured != null || actionResult.conflict != null) runOnUiThread { (application as PianoApp).notifyActionMidiLearn(actionResult) }
                actionResult.action?.let(::dispatchActionMidi)
                if (actionResult.consumed) return@withMidiIngress
                val consumed = MidiFileTriggerController.get(this@MainActivity).onProgramChange(channel, program, source)
                AppLogger.info("MIDI", "PROGRAM ch=${channel + 1} program=$program outcome=${if (consumed) "consumed" else "not-consumed/forwarded"}")
                if (consumed) return
                sendToTargets(0xC0, program, 0, intArrayOf(channel))
                }
            }
            override fun onPitchBend(channel: Int, value: Int, source: String) {
                withMidiIngress {
                // Delegate to trigger controller — consumed while learning (first
                // pitch bend of the session is captured) or when a cell is mapped
                // to pitch bend (press toggles the cell's file; repeats consumed).
                val effectController=(application as PianoApp).instrumentEffectCcController
                if (effectController.isLearning() && effectController.onPitchBend(source,channel,value)) return
                val consumed = MidiFileTriggerController.get(this@MainActivity).onPitchBend(channel, value, source)
                if (consumed) {
                    AppLogger.info("MIDI", "PITCH BEND ch=${channel + 1} value=$value outcome=consumed")
                    return
                }
                if (effectController.onPitchBend(source, channel, value)) return
                MidiInputTrace.routine("bend-outcome-$channel", value.toString()) {
                    "PITCH BEND ch=${channel + 1} value=$value outcome=not-consumed/forwarded"
                }
                // Pitch bend follows the keyboard's current channel
                val base = PitchBendChannelResolver.resolve(lastNoteChannel, pitchBendChannelsMask)
                sendToTargets(0xE0, value and 0x7F, (value shr 7) and 0x7F, base)
                }
            }
            override fun onChannelPressure(channel: Int, value: Int) {
                withMidiIngress { sendToTargets(0xD0, value, 0, intArrayOf(channel)) }
            }
            override fun onSysEx(bytes: ByteArray, source: String) {
                withMidiIngress { MidiFileTriggerController.get(this@MainActivity).onSysEx(bytes, source) }
            }
        })

        // Setup MIDI device manager
        midiManager = MidiDeviceManager(this, midiInputReceiver, diagnosticState?.plan?.ports ?: com.piano.sequencer.midi.DiagnosticPortMode.ALL)
        (application as PianoApp).runtimeDiagnosticsCoordinator.register(this)
        midiLoadingPolicy = MidiLoadingPolicy(
            getSharedPreferences("piano_prefs", MODE_PRIVATE).getBoolean("midi_lazy_loading", false)
        )
        midiManager.setListener(object : MidiDeviceManager.Listener {
            override fun onDeviceConnected(device: MidiDeviceInfo) {
                midiOpenPending = false
                runOnUiThread {
                    val name = midiManager.deviceName(device)
                    midiStatusText.text = "MIDI: $name"
                    midiDeviceButton.text = name
                }
            }
            override fun onDeviceDisconnected() {
                midiOpenPending = false
                runOnUiThread {
                    midiStatusText.text = "MIDI: disconnected"
                    midiDeviceButton.text = "MIDI: disconnected"
                }
            }
        })

        // Automatic discovery begins only after successful synth readiness.

        // Start (not just bind) so the service survives activity re-creation —
        // no audio gap on rotation/back-forward (always-on).
        app.consumeStartupDiagnosticPlan { claim ->
            if (isFinishing || isDestroyed || exitPending || !claim.executeActions && claim.state != null) {
                if (claim.state != null) app.updateStartupDiagnosticState("diagnostic-recreated", claim.state.streamCreated)
                return@consumeStartupDiagnosticPlan
            }
            val state = claim.state
            if (StartupDiagnosticPolicy.startMidiInitially(state?.plan)) {
                if (state?.plan?.order == StartupOrder.MIDI_ONLY) {
                    app.updateStartupDiagnosticState("midi-only-stream-not-created", false)
                    statusText.text = "Diagnostic MIDI-only — audio stream not created"
                }
                runDiagnosticMidi(state!!.plan) {
                    if (StartupDiagnosticPolicy.onMidiCompleted(state.plan) && !exitPending && !isFinishing && !isDestroyed && app.activeStartupDiagnosticPlan?.plan === state.plan) startPlaybackService()
                }
            } else if (StartupDiagnosticPolicy.startAudioInitially(state?.plan)) startPlaybackService()
            else app.updateStartupDiagnosticState("complete", false)
        }

        // Live re-enumeration: listen for MIDI device add/remove events
        midiManager.registerDeviceCallback(midiDeviceCallback, Handler(Looper.getMainLooper()))

        // Initialize project repository
        projectRepo = ProjectRepository(this)
    }

    private fun startPlaybackService() {
        startForegroundService(Intent(this, PlaybackService::class.java))
        bindService(Intent(this, PlaybackService::class.java), serviceConnection, BIND_AUTO_CREATE)
    }

    private fun beginExplicitExit() {
        synchronized(exitLock) {
            if (exitPending) return
            if (::diagnosticNotes.isInitialized) diagnosticNotes.releaseHeld()
            exitPending = true
        }
        stopUnderrunPolling()
        disableActions(layout)
        val mainDrain = CountDownLatch(1)
        val repoDrain = CountDownLatch(1)
        val projectIoDrain = CountDownLatch(1)
        val triggerDrain = CountDownLatch(1)
        val failure = AtomicReference<Throwable?>(null)
        val prefs = getSharedPreferences("piano_prefs", MODE_PRIVATE)

        val triggerController = MidiFileTriggerController.get(this)
        // Non-destructive sentinels only: if any durability step fails, all
        // input, service, and executors remain available for retry.
        Thread({
            engineBootThread?.takeIf { it !== Thread.currentThread() }?.join()
            // EngineBoot can call preloadAll(); only place barriers after its
            // final submission so they represent a complete accepted-work set.
            ExecutorDrain.enqueue(projectIoWorker) {
                projectIoFailure.get()?.let { failure.compareAndSet(null, it) }
                projectIoDrain.countDown()
            }
            synchronized(exitLock) {
                ExecutorDrain.enqueue(midiWorker) { mainDrain.countDown() }
            }
            projectIoDrain.await()
            triggerController.awaitIdle { triggerDrain.countDown() }
            triggerDrain.await()
            mainDrain.await()
            projectRepo.awaitIdle { result ->
                result.exceptionOrNull()?.let { failure.compareAndSet(null, it) }
                repoDrain.countDown()
            }
            repoDrain.await()
            try {
                if (!prefs.edit().commit()) throw IllegalStateException("SharedPreferences commit failed")
            } catch (t: Throwable) { failure.compareAndSet(null, t) }
            if (failure.get() != null) {
                AppLogger.error("MainActivity", "Explicit exit aborted; durable drain failed: ${failure.get()}")
                runOnUiThread {
                    triggerController.resumeAfterAbortedExit()
                    synchronized(exitLock) { exitPending = false }
                    enableActions(layout)
                    Toast.makeText(this, "Exit cancelled: save/flush failed", Toast.LENGTH_LONG).show()
                }
                return@Thread
            }
            ExplicitExitCoordinator(
                drainDurableWork = { it(Result.success(Unit)) },
                stopService = { stopped ->
                    runOnUiThread {
                        midiInputReceiver.deactivate()
                        midiManager.unregisterDeviceCallback(midiDeviceCallback)
                        midiManager.close {
                            runOnUiThread {
                        midiWorker.shutdown()
                        projectIoWorker.shutdown()
                        projectRepo.shutdown()
                        if (serviceBound) {
                            unbindService(serviceConnection)
                            serviceBound = false
                        }
                        (application as PianoApp).stopServiceThen {
                            stopped(Result.success(Unit))
                        }
                        finishAffinity()
                    }
                }
                    }
                },
                terminate = { android.os.Process.killProcess(android.os.Process.myPid()) },
                onFailure = { error ->
                    AppLogger.error("MainActivity", "Explicit exit service stop failed: $error")
                    runOnUiThread { Toast.makeText(this, "Exit failed: ${error.message}", Toast.LENGTH_LONG).show() }
                }
            ).begin()
        }, "ExplicitExitDrain").start()
    }

    private fun disableActions(group: ViewGroup) {
        for (index in 0 until group.childCount) {
            val child = group.getChildAt(index)
            child.isEnabled = false
            if (child is ViewGroup) disableActions(child)
        }
    }

    private inline fun withMidiIngress(block: () -> Unit) {
        synchronized(exitLock) {
            if (!exitPending) block()
        }
    }

    private fun enableActions(group: ViewGroup) {
        for (index in 0 until group.childCount) {
            val child = group.getChildAt(index)
            child.isEnabled = true
            if (child is ViewGroup) enableActions(child)
        }
    }

    private fun refreshLog() {
        val tv = tvLog ?: return
        val entries = AppLogger.getAll()
        tv.text = if (entries.isEmpty()) "No log entries" else entries.joinToString("\n")
    }

    /**
     * Read filesDir/native_crash.log (written by the native crash handler on a
     * previous launch). Returns the contents and DELETES the file so a
     * subsequent manual reload is allowed; returns null if absent.
     */
    private fun readNativeCrashLog(): String? {
        return try {
            val f = java.io.File(filesDir, "native_crash.log")
            if (!f.exists()) return null
            val text = f.readText()
            f.delete()
            text
        } catch (e: Throwable) {
            null
        }
    }

    /**
     * Read filesDir/lsp_load_stderr.log (the linker/Bionic stderr captured
     * around the LSP bundle load on a previous launch). Returns the contents
     * and DELETES the file; returns null if absent or empty.
     */
    private fun readLspLoadStderr(): String? {
        return try {
            val f = java.io.File(filesDir, "lsp_load_stderr.log")
            if (!f.exists()) return null
            val text = f.readText()
            f.delete()
            if (text.isBlank()) null else text
        } catch (e: Throwable) {
            null
        }
    }

    /**
     * Read filesDir/lsp_load_logcat.log (the logcat captured around the LSP
     * bundle load on a previous launch). Returns the contents and DELETES the
     * file; returns null if absent or empty.
     */
    private fun readLspLoadLogcat(): String? {
        return try {
            val f = java.io.File(filesDir, "lsp_load_logcat.log")
            if (!f.exists()) return null
            val text = f.readText()
            f.delete()
            if (text.isBlank()) null else text
        } catch (e: Throwable) {
            null
        }
    }

    /**
     * Read filesDir/lsp_prepare_marker.log — the phase marker written by
     * LadspaEffect::prepare() before each LSP call, by the LSP instantiate()
     * function (I_* markers), AND by Wrapper::init() with finer-grained
     * sub-step markers (WI_ENTER, WI_MANIFEST_B/OK/NULL, WI_MLOAD_B/RC,
     * WI_PORTS_B/OK, WI_REORDER_*, WI_PINIT_B/OK, WI_OK). The last marker
     * written before a crash identifies the failing sub-step. When
     * LSP_ANDROID_INSTANTIATE_DIAGNOSTIC is defined, the bypass marker
     * I_CL_WRAP_BYPASS includes the wrapper->init() return code (rc=<n>).
     * Cleared on next successful prepare.
     */
    private fun readLspPrepareMarker(): String? {
        return try {
            val f = java.io.File(filesDir, "lsp_prepare_marker.log")
            if (!f.exists()) return null
            val text = f.readText()
            f.delete()
            if (text.isBlank()) null else text
        } catch (e: Throwable) {
            null
        }
    }

    private fun copyLogToClipboard() {
        val entries = AppLogger.getAll()
        if (entries.isEmpty()) {
            Toast.makeText(this, "Log is empty", Toast.LENGTH_SHORT).show()
            return
        }
        val clipboard = getSystemService(CLIPBOARD_SERVICE) as ClipboardManager
        clipboard.setPrimaryClip(ClipData.newPlainText("App Log", entries.joinToString("\n")))
        Toast.makeText(this, "Log copied", Toast.LENGTH_SHORT).show()
    }

    // "Log folder: <name>" for the crash.log destination (SAF tree)
    private fun updateLogFolderLabel() {
        val tv = tvLogFolder ?: return
        val uri = LogFolder.get(this)
        tv.text = if (uri == null) "Log folder: not set"
        else "Log folder: ${logFolderDisplayName(uri)}"
    }

    private fun logFolderDisplayName(uri: Uri): String =
        try {
            contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
                if (it.moveToFirst()) it.getString(0) else "unknown"
            } ?: "unknown"
        } catch (_: Exception) {
            "unknown"
        }

    // Restore persisted state after engine (re)initialization.
    // Runs inline on the EngineBoot worker thread (not main thread).
    // Covers process death: the engine is a fresh instance and everything
    // (SF2, polyphony, master gain, channel programs) is reset to defaults.
    // If the engine survived (activity recreation) its state is intact — the
    // sfcount guard skips the restore.
    /**
     * Load the prebuilt LSP LADSPA bundle into the master effect chain. Called
     * on the worker thread after the engine is initialized. The bundle is
     * packaged as a jniLib and extracted to nativeLibraryDir at install time.
     * Effects are loaded DISABLED (bypassed); the UI enables them on opt-in.
     */
    private fun loadMasterEffectBundle(svc: PlaybackService) {
        // Activity recreation must reuse the process-level chain instead of
        // reloading/rebuilding plugins that are already prepared.
        if (runCatching { svc.isMasterEffectChainAvailable() }.getOrDefault(false)) {
            AppLogger.info("MainActivity", "LSP master effect chain already prepared")
            return
        }
        // Register the packaged LADSPA bundle with Android's linker before the
        // native registry attempts dlopen. LSP is optional, so preload failures
        // are logged and playback continues with the passthrough chain.
        try {
            NativeEngineBridge.preloadLspBundle(this)
        } catch (e: Throwable) {
            AppLogger.warn("MainActivity", "LSP preload failed: ${e.javaClass.simpleName}: ${e.message}")
        }
        // The bundle is packaged as a jniLib (lib/arm64-v8a/liblsp-plugins-ladspa.so).
        // It is pre-loaded via System.loadLibrary above so the linker registers its
        // soname; the native dlopen then resolves it by soname fallback even if the
        // file is not materialized in nativeLibraryDir (extractNativeLibs=false).
        val libDir = applicationInfo.nativeLibraryDir
        val soPath = "$libDir/liblsp-plugins-ladspa.so"
        AppLogger.info("MainActivity", "Loading LSP bundle: $soPath")
        if (!java.io.File(soPath).exists()) {
            AppLogger.info("MainActivity", "LSP bundle not on disk at $soPath (extractNativeLibs=false) — relying on soname fallback")
        }
        val available = try {
            svc.loadMasterEffectBundle(soPath)
        } catch (e: UnsatisfiedLinkError) {
            AppLogger.error("MainActivity", "LSP bundle load threw UnsatisfiedLinkError: ${e.message}")
            0
        } catch (e: Exception) {
            AppLogger.error("MainActivity", "LSP bundle load threw ${e.javaClass.simpleName}: ${e.message}")
            0
        }
        if (available > 0) {
            AppLogger.info("MainActivity", "LSP master effects available: $available/${svc.getMasterEffectCount()}")
            EffectStateRestore.restore(this, svc, available)
        } else {
            val reason = runCatching { svc.getMasterEffectLoadError() }.getOrDefault("")
            AppLogger.error(
                "MainActivity",
                "LSP master effects unavailable (chain bypassed). Reason: ${reason.ifEmpty { "none reported" }}"
            )
        }
    }

    /** Register bundle for channel racks without rebuilding the prepared master chain. EngineBoot worker only. */
    private fun loadInstrumentEffectBundle(svc: PlaybackService) {
        val path = "${applicationInfo.nativeLibraryDir}/liblsp-plugins-ladspa.so"
        val count = runCatching { svc.loadInstrumentEffectBundle(path) }.getOrElse {
            AppLogger.warn("MainActivity", "Instrument LSP registry load failed: ${it.message}")
            0
        }
        EffectStateRestore.restoreInstrumentStartup(
            bundleAvailable = count > 0,
            // Pass the real availability: LSP inserts restore only with the
            // bundle; the built-in guitar.rig restores regardless (§13.1).
            restoreRacks = { EffectStateRestore.restoreInstruments(this, svc, count > 0) },
            restoreDelays = { EffectStateRestore.restoreInstrumentDelays(this, svc) }
        )
        InstrumentReleasePreferences.restoreStartup(this, svc)
        InstrumentVibratoPreferences.restoreStartup(this, svc)
        if (count <= 0) {
            AppLogger.warn("MainActivity", "Instrument LSP effects unavailable; LSP rack state retained (built-in Guitar FX restored)")
        }
    }

    private fun restorePersistedState(svc: PlaybackService) {
        // A fresh engine always starts with no SoundFonts, so sfcount > 0
        // means the engine survived (activity recreation) — state intact.
        if (svc.getSoundFontCount() > 0) return
        val prefs = getSharedPreferences("piano_prefs", MODE_PRIVATE)

        // Restore configured CC7 even without an SF2; values live in synth desired state.
        for (ch in 0 until 16) {
            svc.setChannelVolume(ch, ChannelVolumePreferences.read(prefs, ch))
        }

        // 1. Reload the persisted SoundFonts (file on disk, paths in prefs).
        //    Multi-SF2: "sf2_paths" is a JSON array of paths. Back-compat: the
        //    legacy single "sf2_path" key is honoured if "sf2_paths" is absent.
        val sf2Paths = mutableListOf<String>()
        val multiJson = prefs.getString("sf2_paths", null)
        if (multiJson != null) {
            try {
                val arr = org.json.JSONArray(multiJson)
                for (i in 0 until arr.length()) {
                    arr.optString(i)?.let { if (it.isNotBlank()) sf2Paths.add(it) }
                }
            } catch (e: Exception) {
                AppLogger.error("MainActivity", "sf2_paths parse: ${e.message}")
            }
        }
        if (sf2Paths.isEmpty()) {
            prefs.getString("sf2_path", null)?.let { sf2Paths.add(it) }
        }

        var sf2Loaded = false
        for (path in sf2Paths) {
            if (File(path).exists()) {
                val id = svc.loadSoundFont(path)
                if (id >= 0) {
                    sf2Loaded = true
                    AppLogger.info("MainActivity", "Reloaded SF2: ${File(path).name} (synth ID: $id)")
                } else {
                    AppLogger.warn("MainActivity", "Failed to reload SF2: $path (error: $id)")
                }
            } else {
                AppLogger.warn("MainActivity", "SF2 not found on disk: $path")
            }
        }

        // 2. Restore polyphony + master gain.
        svc.setPolyphony(prefs.getInt("polyphony", 64).coerceIn(1, 2048))
        svc.setMasterGain(prefs.getFloat("master_gain", 1.0f))

        // 2c. Audio mixer: a stored non-unity state activates the ladder;
        //     unity (or nothing stored) keeps the legacy bypass path. The
        //     loader sanitises a corrupted store — startup must never die on
        //     preference data (ClassCastException crash, 23.12).
        MixerPreferences.loadIntoEngine(this, svc)

        // 2a. Restore the MP3 PCM resident budget (MiB, 64–512, default 256).
        //     Applied before preloadAll (EngineBoot runs it right after this
        //     call) so startup prewarming honours the saved cap.
        svc.setPcmSlotResidentMb(prefs.getInt("pcm_budget_mb", 256).coerceIn(64, 512))

        // 2b. Restore reverb / chorus / interps / buffer size (Fix #10-12, #4).
        svc.setReverb(prefs.getInt("reverb", 1) != 0)
        EffectStateRestore.restoreShared(this, svc)
        svc.setChorus(prefs.getInt("chorus", 1) != 0)
        svc.setInterps(prefs.getInt("interps", 4))
        // m3: restore the auto-tune state (default ON = 1). Backward compat:
        // if no explicit auto_tune pref but a manual buffer_size was persisted
        // (old code), treat it as auto-tune OFF.
        val autoTune = if (prefs.contains("auto_tune")) {
            prefs.getInt("auto_tune", 1)
        } else {
            if (prefs.getInt("buffer_size", 0) > 0) 0 else 1
        }
        if (autoTune != 0) {
            svc.setAutoTune(true)
        } else {
            svc.setAutoTune(false)
            val bufferSize = prefs.getInt("buffer_size", 0)
            if (bufferSize > 0) {
                svc.setBufferSizeInFrames(bufferSize)
            }
        }

        // 3. Restore the 16 channel programs (only meaningful with an SF2).
        if (sf2Loaded) {
            var restored = 0
            for (ch in 0 until 16) {
                val packed = prefs.getInt("chan_prog_$ch", -1)
                if (packed >= 0 &&
                    svc.setChannelProgram(ch, packed shr 8, packed and 0xFF)) {
                    restored++
                }
            }
            if (restored > 0) {
                AppLogger.info("MainActivity", "Restored $restored channel program(s)")
            }
        }
    }

    // ── .pseq project save / load ──

    // Read the persisted SF2 file NAMES (basenames) for project saving.
    // Multi-SF2: from "sf2_paths" JSON array; back-compat: legacy "sf2_path".
    private fun readPersistedSf2Names(prefs: android.content.SharedPreferences): List<String> {
        val names = mutableListOf<String>()
        val multiJson = prefs.getString("sf2_paths", null)
        if (multiJson != null) {
            try {
                val arr = org.json.JSONArray(multiJson)
                for (i in 0 until arr.length()) {
                    val p = arr.optString(i)
                    if (p.isNotBlank()) names.add(File(p).name)
                }
            } catch (_: Exception) { }
        }
        if (names.isEmpty()) {
            prefs.getString("sf2_path", null)?.let { names.add(File(it).name) }
        }
        return names
    }

    /**
     * Save the current session (settings + cells + MIDI files) as a .pseq
     * archive to the SAF uri. File I/O + engine reads run on a worker thread
     * (JNI calls must never run on main); toasts on main.
     */
    private fun saveProjectToUri(uri: Uri) {
        if (exitPending) return
        projectIoWorker.execute {
            try {
                val prefs = getSharedPreferences("piano_prefs", MODE_PRIVATE)

                // Settings from prefs (soundFont = SF2 file names, '\n'-joined,
                // not bundled). Multi-SF2: read the persisted JSON list.
                val soundFonts = readPersistedSf2Names(prefs)
                val soundFont = soundFonts.takeIf { it.isNotEmpty() }?.joinToString("\n")
                val polyphony = prefs.getInt("polyphony", 64)
                val masterGain = prefs.getFloat("master_gain", 1.0f)
                val channels = (0 until 16).map { prefs.getInt("chan_prog_$it", 0) }

                // Transport from the engine (JNI — worker thread)
                val svc = playbackService
                val bpm = svc?.getBPM() ?: 120.0
                val ppq = svc?.getPpq() ?: 480

                // Cells: absolute path → archive-relative "midi/<basename>",
                // deduping colliding basenames so every cell.filePath matches
                // a real archive entry (the cell keeps pointing at its entry).
                val midiFiles = LinkedHashMap<String, File>()
                val cells = MidiFileMappingStore.get(this).all().map { cell ->
                    if (cell.filePath.isEmpty()) return@map cell
                    val entry = PseqArchive.uniqueDestName("midi/${File(cell.filePath).name}") { it in midiFiles }
                    midiFiles[entry] = File(cell.filePath)
                    cell.copy(filePath = entry)
                }

                val now = LocalDateTime.now()
                val doc = PseqDocument(
                    formatVersion = PseqArchive.FORMAT_VERSION,
                    name = "Session " + now.format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm")),
                    createdAt = now.toString(), // ISO-8601
                    bpm = bpm,
                    ppq = ppq,
                    numerator = 4,
                    denominator = 4,
                    masterGain = masterGain,
                    polyphony = polyphony,
                    soundFont = soundFont,
                    channels = channels,
                    cells = cells.map {
                          PseqCell(id = it.id, note = it.note, filePath = it.filePath, loop = it.loop, tempo = it.tempo, channel = it.channel, triggerSource = it.triggerSource, triggerChannel = it.triggerChannel, triggerType = it.triggerType, ccNumber = it.ccNumber, programNumber = it.programNumber, sysexBytes = it.sysexBytes)
                     }
                )

                val out = contentResolver.openOutputStream(uri)
                    ?: throw IOException("Cannot open output stream")
                PseqArchive.write(out, doc, midiFiles) // write() closes the stream

                projectIoFailure.set(null)
                AppLogger.info("MainActivity", "Project saved: ${doc.name} (${midiFiles.size} midi file(s))")
                uiToast("Project saved")
            } catch (e: Exception) {
                projectIoFailure.set(e)
                AppLogger.error("MainActivity", "Project save failed: $e")
                uiToast("Save failed: ${e.message}")
            }
        }
    }

    /**
     * Load a .pseq archive from the SAF uri: settings + cells + MIDI files.
     * Order matters (a failure before the first state change leaves nothing
     * modified): parse/validate the document, then extract MIDI files (temp
     * file + rename), then cells, SF2, prefs, engine. Worker thread; toasts
     * on main.
     */
    private fun loadProjectFromUri(uri: Uri) {
        if (exitPending) return
        projectIoWorker.execute {
            try {
                // 1. Buffer the archive once — SAF streams are one-shot, so
                //    every PseqArchive call gets a fresh ByteArrayInputStream.
                val bytes = contentResolver.openInputStream(uri)?.use { it.readBytes() }
                    ?: throw IOException("Cannot open input stream")
                val source = { ByteArrayInputStream(bytes) }

                // 2. Parse + validate (PseqFormatException message is user-readable)
                val doc = PseqArchive.readDocument(source())

                // 3. Extract MIDI files: temp file + rename, so a failure never
                //    leaves a partial file at a final name. An entry missing
                //    from the archive degrades the cell to no-file (the archive
                //    is the source of truth) — it does not abort the load.
                val extDir = getExternalFilesDir(null)
                    ?: throw IOException("External storage unavailable")
                val midiDir = File(extDir, "midi_files")
                if (!midiDir.exists()) midiDir.mkdirs()
                val entries = PseqArchive.listEntries(source())
                val entryToDest = LinkedHashMap<String, String>()
                for (cell in doc.cells) {
                    val entry = cell.filePath
                    if (entry.isEmpty() || entryToDest.containsKey(entry) || entry !in entries) continue
                    val destName = PseqArchive.uniqueDestName(File(entry).name) { File(midiDir, it).exists() }
                    val temp = File.createTempFile("pseq_", ".tmp", midiDir)
                    try {
                        PseqArchive.extractEntry(source(), entry, temp)
                        if (!temp.renameTo(File(midiDir, destName))) {
                            throw IOException("Rename failed: ${temp.name} -> $destName")
                        }
                    } catch (e: Exception) {
                        temp.delete()
                        throw e
                    }
                    entryToDest[entry] = destName
                }

                // 4. Cells: clear + set. The store is synchronized; onCellSaved
                //    only enqueues a cache preload (no JNI/UI on this thread).
                // Stop all active file slots + test-play first: a successful
                // load must not keep the old project's loops playing, and the
                // stale toggle state would make the first press on a re-mapped
                // note a silent TOGGLE_OFF. Worker-safe (enqueues only).
                MidiFileTriggerController.get(this).stopAllForRecording()
                val store = MidiFileMappingStore.get(this)
                store.clear()
                for (cell in doc.cells) {
                    val destName = cell.filePath.takeIf { it.isNotEmpty() }?.let { entryToDest[it] }
                    store.set(
                        SequencerCell(
                            id = cell.id,
                            note = cell.note,
                            filePath = destName?.let { File(midiDir, it).absolutePath } ?: "",
                            loop = cell.loop,
                            tempo = cell.tempo,
                            channel = cell.channel,
                            triggerSource = cell.triggerSource,
                            triggerChannel = cell.triggerChannel,
                            triggerType = cell.triggerType,
                            ccNumber = cell.ccNumber,
                            programNumber = cell.programNumber,
                            sysexBytes = cell.sysexBytes
                        )
                    )
                }
                // The archive is now the mapping's source of truth — suppress
                // the legacy backfill (MidiFilesPanel.refresh) so orphan
                // old-project .mid files are not re-added as cells.
                store.markBackfillDone()

                // 5. SF2: names only in the archive ('\n'-joined for multi-SF2) —
                //    load each if the file is on this device, otherwise skip it.
                //    The pref is written only on success (or when the engine is
                //    not up yet — boot restore will load it), so a failed load
                //    never clobbers a working sf2_paths. Before loading the
                //    project's fonts, clear any currently-loaded ones so the
                //    project state is authoritative.
                var sf2Missing = false
                var sf2Unavailable = false
                val sf2Names = doc.soundFont?.split('\n')?.map { it.trim() }
                    ?.filter { it.isNotEmpty() } ?: emptyList()
                val loadedPaths = mutableListOf<String>()
                if (sf2Names.isNotEmpty()) {
                    val svc = playbackService
                    val wasPlaying = svc?.isAudioPlaying() == true
                    if (wasPlaying) svc?.stopAudioForMaintenance()
                    try {
                        if (svc != null) {
                            // Replace: unload all, then load the project's fonts.
                            svc.unloadSoundFonts()
                        }
                        for (sf2Name in sf2Names) {
                            // User-provided archive data: reject path separators.
                            if (sf2Name.contains('/')) {
                                sf2Missing = true
                                continue
                            }
                            val sf2File = File(extDir, sf2Name)
                            if (sf2File.exists()) {
                                val id = svc?.loadSoundFont(sf2File.absolutePath) ?: -1
                                if (id >= 0 || svc == null) {
                                    loadedPaths.add(sf2File.absolutePath)
                                } else {
                                    sf2Unavailable = true
                                    AppLogger.warn("MainActivity", "Failed to load SF2 on project load: ${sf2File.absolutePath} (error: $id)")
                                }
                            } else {
                                sf2Missing = true
                            }
                        }
                    } finally {
                        if (wasPlaying) svc?.restartAfterMaintenance()
                    }
                }

                // 6. Prefs (single Editor, single apply)
                val prefs = getSharedPreferences("piano_prefs", MODE_PRIVATE)
                val editor = prefs.edit()
                    .putInt("polyphony", doc.polyphony)
                    .putFloat("master_gain", doc.masterGain)
                for (ch in 0 until 16) {
                    editor.putInt("chan_prog_$ch", doc.channels[ch])
                }
                // Multi-SF2: persist the loaded paths as a JSON array, and clear
                // the legacy single-path key. If the project had no SF2, keep
                // whatever is currently persisted (don't clobber a working set).
                if (sf2Names.isNotEmpty()) {
                    val arr = org.json.JSONArray()
                    for (p in loadedPaths) arr.put(p)
                    editor.remove("sf2_path").putString("sf2_paths", arr.toString())
                }
                editor.apply()

                // 7. Engine (JNI — worker thread; same passthroughs as
                //    restorePersistedState; setBPM via the bridge, which has
                //    no PlaybackService passthrough).
                val svc = playbackService
                if (svc != null) {
                    svc.setPolyphony(doc.polyphony)
                    svc.setMasterGain(doc.masterGain)
                    for (ch in 0 until 16) {
                        val packed = doc.channels[ch]
                        svc.setChannelProgram(ch, packed shr 8, packed and 0xFF)
                    }
                    NativeEngineBridge.nativeSetBPM(doc.bpm)
                }

                // 8. UI: the cell grid (SequencerActivity → MidiFilesPanel)
                //    re-reads the singleton store in onResume → refreshPanel,
                //    so no explicit refresh is needed here.
                val msg = if (sf2Missing || sf2Unavailable) {
                    "Project loaded: ${doc.name} — some SF2 file(s) not available, keeping current"
                } else {
                    "Project loaded: ${doc.name}"
                }
                uiToast(msg, Toast.LENGTH_LONG)
            } catch (e: PseqFormatException) {
                AppLogger.error("MainActivity", "Project load failed: $e")
                uiToast("Load failed: ${e.message}", Toast.LENGTH_LONG)
            } catch (e: Exception) {
                AppLogger.error("MainActivity", "Project load failed: $e")
                uiToast("Load failed: ${e.message}")
            }
        }
    }

    /**
     * "Projects" entry point: the two project actions as a house-style
     * item list dialog (same pattern as the MIDI device picker).
     */
    private fun showProjectsDialog() {
        val actions = arrayOf("Save Project", "Load Project")
        androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle("Projects")
            .setItems(actions) { _, which ->
                when (which) {
                    0 -> saveProjectLauncher.launch("project.pseq")
                    1 -> loadProjectLauncher.launch(arrayOf("*/*"))
                }
            }
            .show()
    }

    /**
     * "About" entry point: app info (name + version + author + repo link)
     * and the app log
     * (viewer, copy, clear, log-folder picker). The log views are rebuilt
     * on each open; tvLog/tvLogFolder are nulled on dismiss.
     */
    private fun showAboutDialog() {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = getDrawable(R.drawable.card_frame)
            setPadding(16, 16, 16, 16)
        }

        card.addView(TextView(this).apply {
            text = "Piano Sequencer"
            textSize = 18f
        })

        val versionName = try {
            packageManager.getPackageInfo(packageName, 0).versionName
        } catch (_: Exception) {
            null
        }
        if (versionName != null) {
            card.addView(TextView(this).apply {
                text = "Version $versionName"
                textSize = 14f
            })
        }

        card.addView(TextView(this).apply {
            text = "Andrey Spitsyn"
            textSize = 14f
            setPadding(0, 8, 0, 0)
        })

        card.addView(TextView(this).apply {
            text = "https://github.com/einhander/piano"
            textSize = 14f
            setPadding(0, 8, 0, 0)
            Linkify.addLinks(this, Linkify.WEB_URLS)
        })

        card.addView(Button(this).apply {
            text = "Licenses"
            setOnClickListener { LicenseDialogs(this@MainActivity).show() }
        })

        card.addView(TextView(this).apply {
            text = "App Log"
            textSize = 16f
            setPadding(0, 16, 0, 8)
        })

        val logButtonsRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        logButtonsRow.addView(Button(this).apply {
            text = "Copy"
            setOnClickListener { copyLogToClipboard() }
        })
        logButtonsRow.addView(Button(this).apply {
            text = "Clear"
            setOnClickListener {
                AppLogger.clear()
                refreshLog()
            }
        })
        card.addView(logButtonsRow)

        val logFolderRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        tvLogFolder = TextView(this).apply {
            textSize = 12f
            setPadding(0, 0, 8, 0)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            // Clicking the folder label opens the SAF picker to choose where
            // crash.log is written (was the "Choose" button's job).
            setOnClickListener { logFolderLauncher.launch(null) }
        }
        logFolderRow.addView(tvLogFolder)
        logFolderRow.addView(Button(this).apply {
            text = "Save"
            setOnClickListener { saveLogLauncher.launch("piano_log.txt") }
        })
        card.addView(logFolderRow)
        updateLogFolderLabel()

        val logScrollView = ScrollView(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(220)
            )
        }
        tvLog = TextView(this).apply {
            text = "No log entries"
            typeface = Typeface.MONOSPACE
            textSize = 10f
            setBackgroundColor(Color.WHITE)
            setTextColor(Color.BLACK)
            setPadding(8, 8, 8, 8)
        }
        logScrollView.addView(tvLog)
        card.addView(logScrollView)

        // Outer ScrollView keeps the dialog from overflowing on small screens.
        val wrapper = ScrollView(this)
        wrapper.addView(card)

        refreshLog()

        val dialog = androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle("About")
            .setView(wrapper)
            .setPositiveButton("Close", null)
            .show()
        dialog.setOnDismissListener {
            tvLog = null
            tvLogFolder = null
        }
    }

    private fun dp(value: Int): Int =
        (value * resources.displayMetrics.density).toInt()

    override fun onResume() {
        super.onResume()
        if (exitPending) return
        startUnderrunPolling()
        midiLoadingPolicy.updateLazyLoading(
            getSharedPreferences("piano_prefs", MODE_PRIVATE).getBoolean("midi_lazy_loading", false)
        )
        // Re-read the pitch bend / mod / breath fallback mask — covers first
        // launch and returning from SettingsActivity.
        pitchBendChannelsMask = getSharedPreferences("piano_prefs", MODE_PRIVATE)
            .getInt("pitch_bend_channels", 1)
        multiChannelEnabled = getSharedPreferences("piano_prefs", MODE_PRIVATE)
            .getBoolean("multi_channel_enabled", false)
        multiChannelMask = getSharedPreferences("piano_prefs", MODE_PRIVATE)
            .getInt("multi_channel_mask", 0)
        // The button was created in onCreate (before the first restore) —
        // re-sync its label with the restored state.
        multiChannelButton.text = multiChannelLabel()
        val lazy = getSharedPreferences("piano_prefs", MODE_PRIVATE).getBoolean("midi_lazy_loading", false)
        midiLoadingPolicy.updateLazyLoading(lazy)
        if (lazy) {
            midiSynthReady = false
            midiLoadingPolicy.setSynthReady(false)
        }
        val bootThread = engineBootThread
        if (StartupDiagnosticPolicy.blocksMidiAutomation((application as PianoApp).runtimeDiagnosticsCoordinator.startupDiagnosticState)) return
        if (bootThread == null || !bootThread.isAlive) playbackService?.let { svc -> midiWorker.execute {
            val ready = svc.isAudioPlaying() == true && svc.getSoundFontCount() > 0
            runOnUiThread {
                if (exitPending || engineBootThread?.isAlive == true) return@runOnUiThread
                midiSynthReady = ready
                midiLoadingPolicy.setSynthReady(ready)
                if (!StartupDiagnosticPolicy.blocksMidiAutomation((application as PianoApp).runtimeDiagnosticsCoordinator.startupDiagnosticState) && (ready || !lazy)) enumerateAndConnectMidi()
            }
        } }
    }

    override fun onPause() {
        stopUnderrunPolling()
        if (::diagnosticNotes.isInitialized) diagnosticNotes.releaseHeld()
        super.onPause()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
    }

    override fun onRestoreInstanceState(savedInstanceState: Bundle) {
        super.onRestoreInstanceState(savedInstanceState)
    }

    override fun onDestroy() {
        stopUnderrunPolling()
        underrunWorker.shutdownNow()
        playbackService?.let { (application as PianoApp).instrumentEffectCcController.detach(this@MainActivity, it) }
        (application as PianoApp).runtimeDiagnosticsCoordinator.unregister(this)
        midiWorker.shutdown()
        projectIoWorker.shutdown()
        super.onDestroy()
        if (serviceBound) {
            unbindService(serviceConnection)
            serviceBound = false
        }
        midiManager.unregisterDeviceCallback(midiDeviceCallback)
        midiManager.close()
        projectRepo.shutdown()
        // Do NOT call nativeShutdown() here: the native engine is a
        // process-level singleton. Destroying it on activity destroy lost the
        // loaded SoundFont every time the user left and returned (back button
        // -> new empty engine on re-create). Native resources are reclaimed
        // on process death; the engine must survive activity recreation.
    }

    override fun diagnosticSnapshot(callback: (RuntimeDiagnosticsSnapshot) -> Unit) {
        val midi = midiManager.diagnosticSnapshot()
        val service = playbackService
        if (service == null) {
            Handler(Looper.getMainLooper()).post { callback(RuntimeDiagnosticsSnapshot(midi, null, false, (application as PianoApp).activeStartupDiagnosticPlan)) }
        } else {
            service.getAudioDiagnosticStreamSnapshotAsync { audio, focus ->
                callback(RuntimeDiagnosticsSnapshot(midi, audio, focus, (application as PianoApp).activeStartupDiagnosticPlan))
            }
        }
    }

    override fun setPortMode(mode: com.piano.sequencer.midi.DiagnosticPortMode, callback: (RuntimeDiagnosticsSnapshot) -> Unit) {
        midiManager.setDiagnosticPortMode(mode) {
            diagnosticSnapshot(callback)
        }
    }

    override fun stopAudio(callback: (com.piano.sequencer.audio.AudioStreamCloseResult?) -> Unit) {
        val svc = playbackService
        if (svc == null) callback(null) else midiWorker.execute { val result = svc.stopAudioStreamForDiagnostics(); runOnUiThread { callback(result) } }
    }

    override fun closeAudio(callback: (com.piano.sequencer.audio.AudioStreamCloseResult?) -> Unit) {
        val svc = playbackService
        if (svc == null) callback(null) else midiWorker.execute { val result = svc.closeAudioStreamForDiagnostics(); runOnUiThread { callback(result) } }
    }

    override fun resumeAudio(callback: (Boolean, String) -> Unit) {
        val svc = playbackService
        if (svc == null) callback(false, "PlaybackService unavailable") else svc.resumeAudioAfterDiagnostics(callback)
    }
}
