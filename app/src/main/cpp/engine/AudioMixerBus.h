#pragma once

#include "AudioMixer.h"

// Real-time-safe sum stage that puts AudioMixer in front of Mixer.
//
// Owns the ladder scratch buffer (allocated once in prepare() at engine
// init, audio callback stopped — never grown at runtime) and exposes the
// mixer. sumSegments() is the single entry the audio callback uses: it runs
// the instrument→group ladder over the caller's segment channel-buffer view,
// applies the mixer's master level, and adds the segment-local shared-FX
// return, so both the legacy direct-summation path and the mixer path keep
// the shared-reverb return exact.
//
// When prepare() fails (budget) or was never called, sumSegments() is a
// no-op and the caller keeps the legacy summation (mMixerBusUsable stays
// false in NativeEngine — behaviour identical to the pre-mixer engine).
class AudioMixerBus {
public:
    AudioMixerBus() = default;
    AudioMixerBus(const AudioMixerBus&) = delete;
    AudioMixerBus& operator=(const AudioMixerBus&) = delete;
    ~AudioMixerBus();

    // Allocate the ladder scratch. Returns false when it cannot be allocated
    // or a smaller capacity was already prepared (no runtime growth: the
    // caller must then keep the legacy path). Audio callback must not run.
    bool prepare(int maxFrames);

    bool isPrepared() const { return mScratchFrames > 0; }

    // The mixer being applied (owned by the bus).
    AudioMixer& mixer() { return mMixer; }
    const AudioMixer& mixer() const { return mMixer; }

    // Sum segBuffers (each pointing at `frames` interleaved stereo frames of
    // one instrument channel, already offset to the segment start) through
    // the ladder, apply the master level, and add the result into
    // track0[segmentOffset .. +frames). The shared-FX return (returnBase at
    // segment start) is added with the exact legacy semantics — NOT scaled
    // by the ladder. Audio thread only.
    void sumSegments(float* const* segBuffers, int channelCount,
                     float* track0, int segmentOffset, int frames,
                     const float* sharedReturn);

private:
    AudioMixer mMixer;
    float* mScratch = nullptr;
    int mScratchFrames = 0;
};
