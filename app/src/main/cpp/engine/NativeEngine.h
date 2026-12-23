#pragma once

#include <atomic>
#include <array>
#include <cstdint>
#include <string>
#include <thread>
#include <vector>
#include <mutex>
#include <chrono>

#include <oboe/Oboe.h>
#include "realtime/MidiQueue.h"
#include "model/TransportState.h"
#include "realtime/TransportCmdQueue.h"
#include "realtime/SampleRateGraphState.h"
#include "engine/ClipSlotState.h"
#include "engine/Sequencer.h"
#include "engine/SceneManager.h"
#include "engine/ClipScheduler.h"
#include "engine/Mixer.h"
#include "engine/MasterBus.h"
#include "engine/AudioMixerBus.h"
#include "engine/LaunchQuantizer.h"
#include "engine/MidiRecorder.h"
#include "engine/MidiFilePlayer.h"
#include "synth/FluidSynthEngine.h"
#include "synth/InstrumentChannelContract.h"
#include "effects/EffectChain.h"
#include "effects/InstrumentEffectManager.h"
#include "effects/guitar/GuitarRigManager.h"
#include "effects/SharedStereoDelay.h"
#include "effects/InstrumentDelayBank.h"
#include "audio/Mp3AudioRecorder.h"
#include "audio/PcmSlotPlayer.h"

class OboeOutput;

class NativeEngine {
public:
    enum SharedDelayParameterId : int {
        SharedDelayEnabled = 0, SharedDelayTimeMs = 1, SharedDelayFeedback = 2,
        SharedDelayWet = 3, SharedDelaySync = 4, SharedDelayDivision = 5
    };
    NativeEngine();
    ~NativeEngine();
    NativeEngine(const NativeEngine&) = delete;
    NativeEngine& operator=(const NativeEngine&) = delete;

    // Lifecycle
    bool init(int sampleRate, int bufferSize);
    void shutdown();

    // Audio output control
    oboe::Result startAudio();
    oboe::Result stopAudio();
    bool isAudioPlaying() const;
    bool isEngineInitialized() const;

    // SoundFont
    int loadSoundFont(const char* filePath);
    bool unloadSoundFont(int sfId);
    void unloadSoundFonts();

    // MIDI events — from JNI or MIDI router
    void noteOn(int channel, int note, int velocity);
    void noteOff(int channel, int note);
    void controlChange(int channel, int controller, int value);
    void programChange(int channel, int program);
    void pitchBend(int channel, int value);
    void channelPressure(int channel, int value);

    // Panic
    void panic();

    // Master controls (all enqueue to the lock-free command queue — applied by
    // the audio thread, so they never block the audio callback).
    void setMasterGain(float gain);
    void setAudioDuck(bool ducked);
    void setPolyphony(int polyphony);
    void setReverb(bool on);
    bool setReverbParameter(int parameterId, float value);
    float getReverbParameter(int parameterId) const;
    float getAppliedReverbParameter(int parameterId) const;
    int getReverbParameterCount() const noexcept { return 5; }
    bool getReverbParameterInfo(int parameterId, float& minimum, float& maximum,
                                float& defaultValue, bool& toggled) const;
    static constexpr const char* kReverbEffectId = "fluidsynth.reverb";
    void setChorus(bool on);
    void setInterps(int method);  // 0=none, 1=linear, 4=4th order
    int getPolyphony() const;
    float getMasterGain() const;
    int getReverb() const;
    int getChorus() const;
    int getInterps() const;
    int getActiveVoices() const;
    uint16_t getActiveChannelMask() const;
    uint16_t getChannelActivityMask();
    int getSoundFontCount() const;
    std::string getSoundFontPath() const;
    std::vector<FluidSynthEngine::LoadedSf2> getLoadedSoundFonts() const;

    // Instruments (settings thread, NOT audio callback)
    std::vector<InstrumentInfo> getInstruments() const;
    bool setChannelProgram(int channel, int bank, int program);
    bool getChannelProgram(int channel, int& bank, int& program) const;
    bool setChannelVolume(int channel, int value);
    int getChannelVolume(int channel) const;
    bool setChannelRelease(int channel, float timecents);
    float getChannelRelease(int channel) const;
    // Per-channel vibrato (FluidSynth generator offsets; see FluidSynthEngine).
    bool setChannelVibrato(int channel, bool enabled, float rateHz, float depthCents, float delayMs);
    bool getChannelVibrato(int channel, bool& enabled, float& rateHz, float& depthCents, float& delayMs) const;

    // Transport control
    void setBPM(double bpm);
    void setTransportState(int state);  // 0=Stopped, 1=Playing, 2=Paused
    double getCurrentTick() const;
    int64_t getFramePosition() const;
    double getBPM() const;
    int32_t getPpq() const;

    // Scene management
    void switchScene(int32_t sceneId);
    int32_t currentSceneId() const;
    bool hasSceneChanged() const;
    void acknowledgeSceneChange();

    // Launch quantization
    void setQuantizationGrid(int32_t grid);
    int32_t getQuantizationGrid() const;
    bool isLaunchPending() const;
    void acknowledgeLaunch();
    int64_t scheduleLaunch(int32_t sceneId, int32_t grid, int64_t currentFrame);

    // Scene navigation
    void registerScene(int32_t sceneId, const char* name);
    int32_t nextScene() const;
    int32_t previousScene() const;
    int32_t getSceneCount() const;

    // Launch queue
    bool queueSceneLaunch(int32_t sceneId, int64_t targetFrame);
    int32_t getLaunchQueueDepth() const;

    // Clip transport sync
    void setClipTransportSync(int32_t clipId, bool enabled);
    void setClipStartTick(int32_t clipId, int64_t startTick);
    void setClipEndTick(int32_t clipId, int64_t endTick);
    void setClipLoop(int32_t clipId, bool loop);

    // Mixer controls (atomic, safe for UI thread)
    void setTrackVolume(int trackId, float volume);
    void setTrackPan(int trackId, float pan);
    void setTrackMute(int trackId, bool mute);
    void setTrackSolo(int trackId, bool solo);
    float getTrackPeakMeter(int trackId) const;

    // ── Audio mixer (master → group → instrument) ──
    // Levels are linear multipliers: master [0,1], group and instrument
    // [0,1.5]. All setters are atomic (UI/worker-safe); the audio callback
    // applies them at the block boundary. When every level is unity and
    // nothing is muted the engine keeps the legacy summation unchanged.
    void setMixerMasterLevel(float level);
    float getMixerMasterLevel() const;
    void setMixerMasterMute(bool mute);
    bool isMixerMasterMuted() const;
    void setMixerInstrumentLevel(int channel, float level);
    float getMixerInstrumentLevel(int channel) const;
    void setMixerInstrumentMute(int channel, bool mute);
    bool isMixerInstrumentMuted(int channel) const;
    void setMixerGroupLevel(int group, float level);
    float getMixerGroupLevel(int group) const;
    void setMixerGroupMute(int group, bool mute);
    bool isMixerGroupMuted(int group) const;
    bool isMixerBypassed() const;
    float getMixerGroupPeak(int group) const;
    float getMixerInstrumentPeak(int channel) const;

    // Master bus controls
    void setMasterVolume(float volume);
    float getMasterPeakMeter() const;
    float getMasterBlockRms() const { return mMasterBus.getBlockRms(); }
    uint32_t getMasterPreLimiterClipSamples() const { return mMasterBus.getPreLimiterClipSamples(); }
    uint32_t getMasterNonFiniteSamples() const { return mMasterBus.getNonFiniteSamples(); }
    void resetMasterDiagnostics() { mMasterBus.resetMeter(); }

    // ── Master effect chain (LSP) ──
    // All calls are service-owned and must run on a worker thread per
    // AGENTS.md (they touch the LADSPA bundle / dlopen). The atomic parameter
    // setters are cheap, but the architecture stays service-owned.
    //
    // Loads the LSP LADSPA bundle and prepares the fixed 3-effect chain
    // (EQ → Compressor → Limiter) at the current sample rate / max frames.
    // Returns the number of effects that became available (0..3). If the
    // bundle cannot be opened, returns 0 and the chain stays bypassed (the
    // engine keeps running). Worker thread.
    int loadMasterEffectBundle(const char* soPath);
    // Human-readable reason for the last loadMasterEffectBundle failure
    // (empty on success). Worker-thread only.
    const char* getMasterEffectLoadError() const;
    bool isMasterEffectChainAvailable() const;
    int getMasterEffectCount() const;
    void setMasterEffectEnabled(int slot, bool enabled);
    bool isMasterEffectEnabled(int slot) const;
    bool isMasterEffectAvailable(int slot) const;
    std::array<float, 6> getMasterEffectMeterSnapshot(int slot) const noexcept;
    void setSpectrumCaptureEnabled(bool enabled) noexcept;
    uint32_t readSpectrumCapture(float* stereo, uint32_t frames) noexcept;
    uint32_t getSpectrumCaptureDropped() const noexcept;
    void setMasterEffectParameter(int slot, int parameterId, float value);
    float getMasterEffectParameter(int slot, int parameterId) const;
    // The stable id of the effect at a slot (e.g. "lsp.compressor"), or "".
    const char* getMasterEffectStableId(int slot) const;
    // Static effect-parameter metadata for the UI. The descriptor tables are
    // independent of whether the bundle is loaded; safe to query from any
    // thread.
    int getMasterEffectParamCount(int slot) const;
    bool getMasterEffectParamInfo(int slot, int index,
                                 /*out*/ uint32_t& paramId,
                                 /*out*/ float& minValue,
                                 /*out*/ float& maxValue,
                                 /*out*/ float& defaultValue,
                                 /*out*/ bool& logarithmic,
                                 /*out*/ bool& integer,
                                 /*out*/ bool& toggled) const;
    const char* getMasterEffectParamName(int slot, int index) const;
    int loadInstrumentEffectBundle(const char* soPath);
    bool setInstrumentRackEnabled(int channel, bool enabled);
    bool isInstrumentRackEnabled(int channel) const;
    // Guitar rig ("guitar.rig") control surface, dispatched from the generic
    // instrument-effect JNI functions (single rig per channel, 12 params).
    bool setGuitarRigEnabled(int channel, bool enabled);
    bool isGuitarRigEnabled(int channel) const;
    bool isGuitarRigAvailable(int channel) const;
    bool setGuitarRigParameter(int channel, int parameterId, float value);
    float getGuitarRigParameter(int channel, int parameterId) const;
    int getGuitarRigParamCount() const;
    bool getGuitarRigParamInfo(int index, uint32_t& id, float& minValue, float& maxValue,
                               float& defaultValue, bool& logarithmic, bool& integer,
                               bool& toggled) const;
    const char* getGuitarRigParamName(int index) const;
    int getGuitarRigLatencyFrames(int channel) const;
    // Packed live-swap status (piano::guitar::GuitarRigManager::rigStatus):
    // bits 0-3 RigStatus code, bits 4-31 supersededCount (saturated). Valid
    // for any channel value — invalid ids map to kStatusBadChannel inside.
    int getGuitarRigStatus(int channel);
    bool setInstrumentEffectEnabled(int channel, const char* effectId, bool enabled);
    bool isInstrumentEffectEnabled(int channel, const char* effectId) const;
    bool isInstrumentEffectAvailable(int channel, const char* effectId) const;
    bool setInstrumentEffectParameter(int channel, const char* effectId, int parameterId, float value);
    float getInstrumentEffectParameter(int channel, const char* effectId, int parameterId) const;
    int getInstrumentEffectParamCount(const char* effectId) const;
    bool getInstrumentEffectParamInfo(const char* effectId, int index, uint32_t& id, float& minValue, float& maxValue, float& defaultValue, bool& logarithmic, bool& integer, bool& toggled) const;
    const char* getInstrumentEffectParamName(const char* effectId, int index) const;

    // Shared original stereo send delay. Setters are worker-thread safe; audio
    // callback consumes atomic targets. Parameter IDs: enabled=0,timeMs=1,
    // feedback=2,wet=3,sync=4,division=5. Metadata ranges are documented in
    // SharedStereoDelay; no per-channel delay instances are created.
    bool setSharedDelayParameter(int parameterId, float value);
    float getSharedDelayParameter(int parameterId) const;
    int getSharedDelayParameterCount() const noexcept { return 6; }
    bool getSharedDelayParameterInfo(int parameterId, float& minimum, float& maximum,
                                     float& defaultValue, bool& integer, bool& toggled) const;
    bool setDelaySend(int channel, float level);
    float getDelaySend(int channel) const;
    void resetSharedDelay() noexcept { mSharedDelay.requestReset(); }
    bool isSharedDelayPrepared() const noexcept { return mSharedDelayPrepared.load(std::memory_order_acquire); }
    // Independent per-channel native delay insert. IDs match legacy delay API.
    bool setInstrumentDelayParameter(int channel, int parameterId, float value) { return mInstrumentDelays.setParameter(channel, parameterId, value); }
    float getInstrumentDelayParameter(int channel, int parameterId) const { return mInstrumentDelays.getParameter(channel, parameterId); }
    bool getInstrumentDelayParameterInfo(int parameterId, float& minimum, float& maximum, float& defaultValue, bool& integer, bool& toggled) const { return mInstrumentDelays.getParameterInfo(parameterId, minimum, maximum, defaultValue, integer, toggled); }
    bool isInstrumentDelayPrepared() const noexcept { return mInstrumentDelays.prepared(); }
    void resetInstrumentDelay(int channel) noexcept { mInstrumentDelays.reset(channel); }
    bool resetInstrumentChannelRange(int first, int count);
    int getInstrumentEffectLatencyFrames(int channel, const char* effectId) const;

    // Project loading (called from worker thread, NOT audio callback)
    void loadProject(const char* json);

    // Clip scheduling
    void addClip(int32_t clipId, int32_t trackId, int64_t startTick, int64_t lengthTicks,
                 const uint8_t* events, int32_t eventCount);
    void removeClip(int32_t clipId);

    // Count-in metronome: play clicks before recording starts
    // beats: number of count-in beats (default 4)
    // Returns the frame when recording should start
    int64_t startCountIn(int beats = 4);
    bool isCountingIn() const;
    int64_t getCountInEndFrame() const;

    // Recording control
    void startRecording();
    void stopRecording();
    void setRecordArm(int trackId, bool armed);
    void setOverdub(bool overdub);
    bool isRecording() const;
    // Returns a thread-safe copy (N7: by-value — getEvents() returns a prvalue).
    std::vector<RecordedMidiEvent> getRecordedEvents();

    // MIDI file slot playback (worker thread for load, audio thread for process)
    // NOTE: call from a worker thread, never the main thread.
    // loadMidiFileSlot does blocking file I/O + parse (tens of ms).
    int loadMidiFileSlot(int slot, const char* filePath, float bpm, bool loop,
                         const int32_t* selectedTracks, int32_t selectedCount,
                         const int32_t* trackChannels, bool startAfterLoad = false);
    std::vector<std::string> getMidiFileTracks(const char* filePath);
    float getMidiFileTempo(const char* filePath); // worker-thread: file's initial bpm, -1 on failure
    int preloadMidiFile(const char* filePath); // worker-thread: parse into cache, returns 0/-1
    void startMidiFileSlot(int slot);
    void stopMidiFileSlot(int slot);
    bool isMidiFileSlotPlaying(int slot) const;
    void setMidiFileSlotLoop(int slot, bool loop);
    void setMidiFileSlotTempo(int slot, float bpm);
    MidiFilePlayer::SlotInfo getMidiFileSlotInfo(int slot) const;
    void freeMidiFileSlot(int slot);

    // PCM slots are loaded and controlled from a worker thread.
    bool loadPcmSlot(int slot, const int16_t* pcm, int64_t frames, int32_t rate,
                     std::string* error, uint64_t uploadCapacity);
    // Worker thread (blocking file I/O): adopt a normalized PCM cache file
    // (PcmCacheHeader) without re-decode and without a Java heap copy.
    bool loadPcmSlotFromDisk(int slot, const char* path, std::string* error);
    // Worker thread: set the PCM resident budget in bytes (clamped by the
    // caller to a sane range). Affects new admissions only.
    void setPcmSlotResidentBudget(uint64_t bytes);
    bool startPcmSlot(int slot, bool loop);
    bool setPcmSlotLoop(int slot, bool loop);
    bool stopPcmSlot(int slot);
    bool freePcmSlot(int slot);
    bool stopAllPcmSlots();
    bool isPcmSlotPlaying(int slot) const;

    // Timing trace: frame position when LOAD/START were consumed
    int64_t getMidiFileSlotLoadFrame(int slot) const;
    int64_t getMidiFileSlotStartFrame(int slot) const;

    // Recorded MIDI export (worker thread)
    // NOTE: call from a worker thread, never the main thread.
    // Recorded ticks follow the transport bpm/ppq; the export tempo param must match.
    bool writeRecordedMidiFile(const char* filePath, int ppq, uint32_t tempo);
    int getRecordedEventCount() const;

    // Getters
    int getSampleRate() const;
    int getEngineSampleRate() const noexcept { return mSampleRate; }
    int getMaxSynthFrames() const noexcept { return mMaxSynthFrames; }
    int getUnderrunCount() const;
    int getAudioStreamError() const;

    // ── Diagnostics (worker-thread reads of atomics/benign ints) ──
    int64_t getProcessedFrames() const;
    int64_t getCallbackCount() const;
    int getMidiQueueDrops() const;
    int getSynthCmdQueueDrops() const;
    int getMidiQueueDepth() const;
    int64_t getWorkerGateHeldMicros() const;
    int64_t getGatedCallbackCount() const;
    int getLiveMidiQueueDepth() const;
    // [perf]: number of clips currently in the clip scheduler (1 Hz line).
    int getActiveClipCount() const;
    // [perf]: duration (ms) of the most recent SF2 load (one-time dump).
    int64_t getSf2LoadMs() const;
    void takeCallbackTiming(uint32_t* out) noexcept;

    // Oboe stream diagnostics (worker-thread reads).
    int getBufferSizeInFrames();
    int getBufferCapacityInFrames() const;
    int getDeviceId() const;
    int getLatencyMillis() const;
    int getSharingMode() const;      // 0=Exclusive, 1=Shared
    int getPerformanceMode() const;  // 0=LowLatency, ...
    // [perf]: frames per Oboe burst (one-time dump; buffer = N×burst).
    int getFramesPerBurst() const;

    // ── Oboe buffer size control (worker thread — NOT the audio callback) ──
    void setAutoTune(bool autoTune);
    bool isAutoTune() const;
    int setBufferSizeInFrames(int frames);

    // Update the transport sample rate (worker thread). Called after the Oboe
    // stream is opened, with the ACTUAL device rate (Fix #3). The FluidSynth
    // sample rate is fixed at init (it cannot be changed after creation in
    // this FluidSynth version), so this must be called before the first
    // render; the engine is a process-level singleton initialized once with
    // the actual rate.
    bool updateSampleRate(int sampleRate);

    // M5: handle a mid-session sample-rate change (worker thread). Called
    // after the Oboe stream is (re)opened at a different rate than the engine
    // was initialized with (e.g. BT device switch 44.1k→48k). Updates the
    // transport AND re-prepares the inactive synth slot at the new rate
    // (create synth at new rate, reload current SF2, apply desired state,
    // flip). No-op if the engine is not initialized or the rate is unchanged.
    void handleSampleRateChange(int newRate);
    bool isAudioGraphReady() const noexcept { return mRateGraph.ready(); }
    int getSampleRateTransitionStatus() const noexcept { return mRateGraph.status(); }

    // Callback hook — called from OboeOutput audio callback
    // MUST be real-time safe: no allocations, no locks, no syscalls
    void onAudioFrame(float* output, int numFrames);
    bool startAudioRecording(int fd);
    bool stopAudioRecording();
    bool isAudioRecording() const noexcept { return mAudioRecorder.isRecording(); }
    int audioRecordingState() const noexcept { return static_cast<int>(mAudioRecorder.state()); }

    // MIDI queue — called from audio callback (real-time safe)
    void enqueueMidiMessage(uint8_t status, uint8_t data1, uint8_t data2, int64_t timestamp);

    // Static wrapper for OboeOutput callback registration
    static void onAudioFrameStatic(float* output, int32_t numFrames);

    // M5: static wrapper for the OboeOutput "on open" callback (worker
    // thread). Handles a mid-session sample-rate change.
    static void onOpenStatic(int32_t newRate);

    static NativeEngine* getInstance();

private:
    static bool finishSampleRateTransition(void* context, int sampleRate);
    static bool prepareRateInserts(void* context, int sampleRate);
    static bool prepareRateDelay(void* context, int sampleRate);
    static void activateRateTransport(void* context, int sampleRate);
    // MIDI thread — decouples FluidSynth calls from audio callback
    void midiThreadFunc();
    void startMidiThread();
    void stopMidiThread();

    // Count-in metronome helpers
    void playCountInClick(int64_t frame);
    bool shouldPlayCountInClick(int64_t frame) const;

    static std::atomic<NativeEngine*> sInstance;
    FluidSynthEngine* mSynth = nullptr;
    MidiQueue mMidiQueue{4096};
    // Live keyboard events (timestamp == 0) pushed by the audio thread for the
    // MIDI thread's RECORDING only (the audio thread feeds the synth directly).
    MidiQueue mLiveMidiQueue{4096};
    std::thread mMidiThread;
    std::atomic<bool> mMidiThreadRunning{false};
    std::atomic<int32_t> mDroppedCount{0};
    // NOTE: no mutex/condition_variable for the MIDI thread — it polls the
    // lock-free mLiveMidiQueue (recording only). The audio callback never
    // touches a mutex/condvar (Fix #2: the old notify_one in processMidiQueue
    // is removed; the synth feeding moved into the audio callback).
    int mSampleRate = 48000; // audio-thread owned after initialization
    int mBufferSize = 512;
    std::atomic<bool> mInitialized{false};
    std::atomic<uint32_t> mAppliedBpmMicros{120000000};
    std::atomic<int64_t> mAppliedTickMicros{0};
    std::atomic<uint32_t> mAppliedTpfFixed{0};
    std::atomic<int32_t> mPublishedSampleRate{48000};
    std::atomic<int32_t> mRequestedSampleRate{48000};
    SampleRateGraphState mRateGraph;
    // Status reported once per distinct failure on worker thread.
    std::atomic<int32_t> mLastLoggedSampleRateStatus{0};
    std::atomic<uint32_t> mTransportSnapshotSeq{0};
    std::atomic<int64_t> mSnapshotFrame{0};

    // Transport + Sequencer (Phase 5)
    TransportState mTransport;
    TransportCmdQueue mTransportCmdQueue;
    Sequencer mSequencer;
    static constexpr int32_t kSequencerStagingCapacity = 512;
    TimedMidiEvent mSequencerStaging[kSequencerStagingCapacity];
    SceneManager mSceneManager;
    ClipScheduler mClipScheduler;
    LaunchQuantizer mLaunchQuantizer;

    // Mixer + MasterBus (audio mixing pipeline)
    Mixer mMixer;
    MasterBus mMasterBus;
    // Three-level instrument mixer (master → group → instrument) applied at
    // the synth-channel summation. mMixerBusUsable: prepare() budget hit at
    // init; when false the callback keeps the legacy direct summation.
    AudioMixerBus mMixerBus;
    bool mMixerBusUsable = false;

    // Sum synth channel buffers (window [offset, offset+frames)) into the
    // track-0 buffer at the callback boundary: legacy direct summation while
    // the mixer is bypassed, the instrument→group→master ladder otherwise
    // (identical values at unity levels; shared-FX return stays unscaled by
    // the ladder in both paths).
    void sumSynthSegments(float* track0, const float* sharedReturn,
                          int offset, int frames);
    // Fixed ring storage is part of the process-lifetime NativeEngine. Never
    // resize/reallocate it while Oboe callbacks can enter.
    Mp3AudioRecorder mAudioRecorder;
    // Fixed LSP master effect chain (EQ → Compressor → Limiter). When the
    // bundle is not loaded or all effects are bypassed, process() is a no-op
    // passthrough — the engine behaves exactly as before LSP integration.
    piano::EffectChain mMasterEffects;
    piano::InstrumentEffectManager mInstrumentEffects;
    // Per-channel 0xFX guitar rig inserts. Declared next to the instrument
    // rack; destroyed with the engine after the audio callback is stopped
    // (no fx_engine_destroy is ever reachable from the callback).
    piano::guitar::GuitarRigManager mGuitarEffects;
    SharedStereoDelay mSharedDelay;
    InstrumentDelayBank mInstrumentDelays;
    std::atomic<bool> mSharedDelayPrepared{false};
    std::atomic<float> mDelaySendTargets[16];
    float mDelaySendLevels[16]{}; // audio-thread owned slew state
    std::vector<float> mDelayBuffers; // [sendL, sendR, wetL, wetR], maxFrames each

    // Clip storage (owned by NativeEngine, safe for audio thread access)
    static constexpr int32_t kMaxClips = 64;
    ClipData mClips[kMaxClips];
    ClipSlotStateCell mClipStates[kMaxClips];
    std::atomic<int32_t> mClipCount{0};

    // Pre-allocated synth render buffer (avoids stack allocation in audio callback)
    static constexpr int32_t kMaxSynthFrames = 2048;
    float mSynthBuffer[kMaxSynthFrames * 2];  // stereo float

    // M2: max frames the mixer/master buffers + the safeFrames clamp support.
    // Set in init() to max(kMaxSynthFrames, Oboe buffer capacity) so a large
    // Oboe buffer (the LatencyTuner grows toward the AAudio capacity, ≈4×burst;
    // a 20ms burst → 3840) is fully rendered instead of clamped to 2048 (which
    // caused the choppiness: 2048 frames of audio + a silence tail per callback).
    // The tail-zero in onAudioFrame is kept only as a safety net for the edge
    // case of a mid-session reopen at a LARGER capacity (silence tail is then
    // acceptable; the buffers are not grown at runtime).
    int mMaxSynthFrames = kMaxSynthFrames;
    std::vector<float> mSynthChannelBuffers;
    std::vector<float> mSynthReturnBuffer;
    float* mSynthChannelPtrs[piano::kInstrumentChannelCount]{};
    float* mSynthSegmentPtrs[piano::kInstrumentChannelCount]{};

    // Count-in metronome state
    std::atomic<bool> mCountingIn{false};
    std::atomic<int64_t> mCountInEndFrame{0};
    int mCountInBeats{4};
    int64_t mCountInStartFrame{0};
    int mCountInClickIndex{0};

    // Recording state
    MidiRecorder mRecorder;
    std::atomic<bool> mRecordArmed[16];  // per-track record arm (channels 0-15)
    std::atomic<int64_t> mRecordTick{0}; // Recording tick accumulator (advanced in onAudioFrame)
    double mRecordTickAccumulator = 0.0; // Double accumulator (audio thread) → atomic int64_t for MIDI thread

    // MIDI file playback (16 pre-allocated slots)
    MidiFilePlayer mMidiFilePlayer;
    PcmSlotPlayer mPcmSlotPlayer;
};
