#include "AudioMixerBus.h"

#include "engine/SharedFxReturn.h"

#include <cstddef>
#include <new>

AudioMixerBus::~AudioMixerBus() {
    delete[] mScratch;
    mScratch = nullptr;
}

bool AudioMixerBus::prepare(int maxFrames) {
    if (maxFrames < 1) return false;
    if (maxFrames <= mScratchFrames) return true;
    if (mScratchFrames > 0) return false;  // no runtime growth: keep legacy path
    mScratch = new (std::nothrow) float[static_cast<size_t>(maxFrames) * 2];
    if (!mScratch) return false;
    mScratchFrames = maxFrames;
    return true;
}

void AudioMixerBus::sumSegments(float* const* segBuffers, int channelCount,
                                float* track0, int segmentOffset, int frames,
                                const float* sharedReturn) {
    if (!track0 || frames <= 0 || frames > mScratchFrames) return;
    mMixer.process(segBuffers, channelCount, mScratch, frames);
    const float master = mMixer.isMasterMuted() ? 0.0f : mMixer.getMasterLevel();
    float* dst = track0 + static_cast<size_t>(segmentOffset) * 2;
    const size_t floatCount = static_cast<size_t>(frames) * 2;
    for (size_t i = 0; i < floatCount; ++i) {
        dst[i] += mScratch[i] * master;
    }
    if (sharedReturn) {
        // The shared return is a send-effect wet sum, not an instrument
        // stream: it is added with the exact legacy semantics, bypassing
        // the instrument/group ladder (the master fader rides it together
        // with its dry signal, like a master pre-fader sum).
        addSharedFxReturn(track0, sharedReturn, segmentOffset, frames);
    }
}
