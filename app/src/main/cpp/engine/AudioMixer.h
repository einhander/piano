#pragma once

#include <atomic>
#include <cstdint>

// Three-level instrument mixer: master → group → instrument.
//
// This is the mixer layer on top of the existing signal path. It sits between
// the per-instrument synth channels and the legacy Mixer/MasterBus:
//
//   synth channels (128) → [this: instrument level → group level] → summed
//   stereo ×master level → legacy Mixer (track 0) → PcmSlotPlayer →
//   LSP master chain → MasterBus (soft-clip limiter stage) → Oboe
//
// Levels are plain linear multipliers (1.0 = unity); mute is a per-target
// flag. The mixer's master level is applied at the sum stage (the one and
// only pre-mix master fader); the downstream MasterBus volume stays as the
// existing limiter-stage control (Settings → Master gain keeps driving it,
// persisted as before). Group masters multiply the channels of one
// instrument group; instrument levels multiply a single MIDI channel.
// Main-screen channels are MIDI 0..15 → group 0.
//
// Real-time design (docs/realtime-rules.md):
//  - All parameters are std::atomic; setters clamp and are UI/worker-thread
//    safe; process() runs only on the audio thread.
//  - process() allocates nothing and writes only into the caller-provided
//    destination buffer (pre-allocated by NativeEngine, the buffer owner).
//  - Meters: the audio thread publishes held maximums into atomics, the UI
//    polls them (same pattern as Mixer/MasterBus peak meters).
//
// Bypass rule: while every level is unity and nothing is muted
// (isBypass() == true, the state right after start-up), the engine keeps the
// original direct summation and the audio path is byte-identical to the
// pre-mixer behaviour.
class AudioMixer {
public:
    static constexpr int kChannelCount = 128;   // piano::kInstrumentChannelCount
    static constexpr int kGroupCount = 8;       // channels 16g..16g+15 → group g
    // Owner contract (24.12): every fader tops out at 110% and defaults to
    // unity (1.0).
    static constexpr float kMaxMasterLevel = 1.1f;
    static constexpr float kMaxGroupLevel = 1.1f;
    static constexpr float kMaxInstrumentLevel = 1.1f;

    // Shared master level, clamped to [0, 1.1]. Past 1.0 the downstream tanh
    // soft clip absorbs the extra level by squaring off peaks: boost trades
    // headroom for loudness, bounded at 110% by owner request.
    void setMasterLevel(float level);
    float getMasterLevel() const;
    void setMasterMute(bool mute);
    bool isMasterMuted() const;

    // Instrument level (per MIDI channel), clamped to [0, 1.1].
    void setInstrumentLevel(int channel, float level);
    float getInstrumentLevel(int channel) const;
    void setInstrumentMute(int channel, bool mute);
    bool isInstrumentMuted(int channel) const;

    // Group master (0..7), clamped to [0, 1.1]. Muting a group silences all
    // 16 of its channels; the meter of a muted target reads zero.
    void setGroupLevel(int group, float level);
    float getGroupLevel(int group) const;
    void setGroupMute(int group, bool mute);
    bool isGroupMuted(int group) const;

    // True while no level deviates from unity and nothing is muted. The
    // audio thread consults this per block to keep the legacy summation
    // path when the mixer is unused.
    bool isBypass() const;

    // Whether the shared send-FX return (the one synth-wide reverb/chorus
    // wet sum) must be suppressed this block. Owner rule (24.12): mute is
    // TRUE silence. The wet sum is rendered by the synth before our ladder
    // can mute it, so a bus fed only by muted channels would leak a quiet
    // tail past the mute. process() decides per block from the ACTUAL
    // signal (which channels are sounding), and the decision latches while
    // nothing sounds, so the reverb tail of an audible source keeps
    // ringing while the tail of a muted one goes dead. A master mute always
    // suppresses. Audio thread: process() writes, AudioMixerBus::sumSegments
    //() reads in the same block.
    bool sendReturnSuppressed() const { return mSendReturnSuppressed; }

    // Channel → group mapping (the single source of truth; the UI reuses it
    // for row labels). Out-of-range channels clamp to the first/last group.
    static int groupForChannel(int channel);
    static const char* groupLabel(int group);

    // Sum the per-channel buffers through the instrument→group ladder into
    // dst (caller-owned, >= frames * 2 interleaved stereo floats, written
    // from zero — this is the mix stage, not an add stage) and update the
    // group/channel meters. The master level is NOT applied here: the sum
    // caller (AudioMixerBus) multiplies after process(). channelBuffers[ch]
    // points at `frames` interleaved stereo frames; null entries are
    // skipped. Audio thread only.
    void process(float* const* channelBuffers, int channelCount,
                 float* dst, int frames);

    // Peak-hold maximums with a slow release, ~0..1: a new peak is taken
    // instantly, silence decays to the floor. The UI may poll them; the
    // Mixer screen stopped doing so on 24.12 (the dB readout flickered —
    // the audio callback resets the meters every block). Call
    // resetMeters() to clear them (playback (re)start).
    float getGroupPeak(int group) const;
    float getInstrumentPeak(int channel) const;
    void resetMeters();

    // Apply the peak-hold release, once per audio block (audio thread only).
    // A plain held maximum would freeze at the first transient until the next
    // resetMeters(), and the UI cannot reach the audio loop to clear it.
    void decayMeters();

private:
    struct ChannelState {
        std::atomic<float> level{1.0f};
        std::atomic<bool> mute{false};
        std::atomic<float> peak{0.0f};   // post-ladder sample peak
    };
    struct GroupState {
        std::atomic<float> level{1.0f};
        std::atomic<bool> mute{false};
        std::atomic<float> peak{0.0f};   // post-ladder, pre-group-master
    };

    static float effectiveGain(float level, bool mute, float maxLevel) {
        if (mute) return 0.0f;
        if (level < 0.0f) return 0.0f;
        if (level > maxLevel) return maxLevel;
        return level;
    }

    std::atomic<float> mMasterLevel{1.0f};
    std::atomic<bool> mMasterMute{false};
    ChannelState mChannels[kChannelCount];
    GroupState mGroups[kGroupCount];

    // Send-FX return gate (see sendReturnSuppressed()): audio-thread state,
    // written by process(), read by AudioMixerBus::sumSegments() in the same
    // block. Plain bools like mMeterLastNs below; resetMeters() (playback
    // (re)start, UI thread) deliberately does NOT clear the latch — notes
    // flushed at stop can still ring as a reverb tail, and a false latch on
    // a silent engine is silent anyway.
    bool mSendTailFromMuted{false};      // last sounding block was muted-only
    bool mSendReturnSuppressed{false};   // decision for the current block

    // decayMeters() runs on the audio thread (which knows the sample rate),
    // so the per-call release factor is derived there from the elapsed
    // wall-clock time between decay runs. Audio-thread only.
    uint64_t mMeterLastNs{0};
    static constexpr double kMeterReleasePerSec = 4.0;  // ≈ -12 dB/s
    static constexpr float kMeterFloor = 0.0001f;       // ≈ -80 dBFS
};
