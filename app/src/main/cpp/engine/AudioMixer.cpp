#include "AudioMixer.h"

#include <chrono>
#include <cmath>
#include <cstddef>

void AudioMixer::setMasterLevel(float level) {
    if (!std::isfinite(level)) return;
    if (level < 0.0f) level = 0.0f;
    if (level > kMaxMasterLevel) level = kMaxMasterLevel;
    mMasterLevel.store(level, std::memory_order_relaxed);
}

float AudioMixer::getMasterLevel() const {
    return mMasterLevel.load(std::memory_order_relaxed);
}

void AudioMixer::setMasterMute(bool mute) {
    mMasterMute.store(mute, std::memory_order_relaxed);
}

bool AudioMixer::isMasterMuted() const {
    return mMasterMute.load(std::memory_order_relaxed);
}

int AudioMixer::groupForChannel(int channel) {
    if (channel < 0) return 0;
    int group = channel / (kChannelCount / kGroupCount);
    if (group >= kGroupCount) group = kGroupCount - 1;
    return group;
}

const char* AudioMixer::groupLabel(int group) {
    static const char* const kLabels[kGroupCount] = {
        "Group 1 (ch 1-16)", "Group 2 (ch 17-32)", "Group 3 (ch 33-48)",
        "Group 4 (ch 49-64)", "Group 5 (ch 65-80)", "Group 6 (ch 81-96)",
        "Group 7 (ch 97-112)", "Group 8 (ch 113-128)"};
    if (group < 0 || group >= kGroupCount) return "";
    return kLabels[group];
}

void AudioMixer::setInstrumentLevel(int channel, float level) {
    if (channel < 0 || channel >= kChannelCount || !std::isfinite(level)) return;
    if (level < 0.0f) level = 0.0f;
    if (level > kMaxInstrumentLevel) level = kMaxInstrumentLevel;
    mChannels[channel].level.store(level, std::memory_order_relaxed);
}

float AudioMixer::getInstrumentLevel(int channel) const {
    if (channel < 0 || channel >= kChannelCount) return 1.0f;
    return mChannels[channel].level.load(std::memory_order_relaxed);
}

void AudioMixer::setInstrumentMute(int channel, bool mute) {
    if (channel < 0 || channel >= kChannelCount) return;
    mChannels[channel].mute.store(mute, std::memory_order_relaxed);
}

bool AudioMixer::isInstrumentMuted(int channel) const {
    if (channel < 0 || channel >= kChannelCount) return false;
    return mChannels[channel].mute.load(std::memory_order_relaxed);
}

void AudioMixer::setGroupLevel(int group, float level) {
    if (group < 0 || group >= kGroupCount || !std::isfinite(level)) return;
    if (level < 0.0f) level = 0.0f;
    if (level > kMaxGroupLevel) level = kMaxGroupLevel;
    mGroups[group].level.store(level, std::memory_order_relaxed);
}

float AudioMixer::getGroupLevel(int group) const {
    if (group < 0 || group >= kGroupCount) return 1.0f;
    return mGroups[group].level.load(std::memory_order_relaxed);
}

void AudioMixer::setGroupMute(int group, bool mute) {
    if (group < 0 || group >= kGroupCount) return;
    mGroups[group].mute.store(mute, std::memory_order_relaxed);
}

bool AudioMixer::isGroupMuted(int group) const {
    if (group < 0 || group >= kGroupCount) return false;
    return mGroups[group].mute.load(std::memory_order_relaxed);
}

bool AudioMixer::isBypass() const {
    if (mMasterMute.load(std::memory_order_relaxed)) return false;
    if (mMasterLevel.load(std::memory_order_relaxed) != 1.0f) return false;
    for (int ch = 0; ch < kChannelCount; ++ch) {
        if (mChannels[ch].mute.load(std::memory_order_relaxed)) return false;
        if (mChannels[ch].level.load(std::memory_order_relaxed) != 1.0f) return false;
    }
    for (int g = 0; g < kGroupCount; ++g) {
        if (mGroups[g].mute.load(std::memory_order_relaxed)) return false;
        if (mGroups[g].level.load(std::memory_order_relaxed) != 1.0f) return false;
    }
    return true;
}

void AudioMixer::process(float* const* channelBuffers, int channelCount,
                         float* dst, int frames) {
    // Meters release once per audio block, before anything is taken. The UI
    // never calls into the audio loop to clear them; without this decay the
    // first transient of a performance would freeze every strip until the
    // next resetMeters().
    decayMeters();
    if (!dst || frames <= 0) return;
    const size_t floatCount = static_cast<size_t>(frames) * 2;
    for (size_t i = 0; i < floatCount; ++i) dst[i] = 0.0f;
    if (!channelBuffers) return;
    if (channelCount > kChannelCount) channelCount = kChannelCount;

    // Group gains are loaded once per block (atomics cannot change for the
    // audio thread mid-block anyway).
    float groupGain[kGroupCount];
    bool groupMuted[kGroupCount];
    float groupPeak[kGroupCount];
    for (int g = 0; g < kGroupCount; ++g) {
        groupMuted[g] = mGroups[g].mute.load(std::memory_order_relaxed);
        groupGain[g] = effectiveGain(mGroups[g].level.load(std::memory_order_relaxed),
                                     groupMuted[g], kMaxGroupLevel);
        groupPeak[g] = 0.0f;
    }

    // Send-FX return gate: what actually carried signal this block decides,
    // so a file mapped onto unused channels never trips it and a muted
    // playing file never leaks its reverb tail (owner rule 24.12, mute is
    // TRUE silence). The decision latches across silent blocks so the
    // reverb TAIL of a just-muted source stays dead.
    bool anySounding = false;
    bool anyMutedCarrying = false;

    for (int ch = 0; ch < channelCount; ++ch) {
        float* const buf = channelBuffers[ch];
        if (!buf) continue;
        const int group = groupForChannel(ch);
        const float instGain = effectiveGain(mChannels[ch].level.load(std::memory_order_relaxed),
                                             mChannels[ch].mute.load(std::memory_order_relaxed),
                                             kMaxInstrumentLevel);
        const float gain = instGain * groupGain[group];
        if (gain == 0.0f) {
            // Muted/skipped sources report a dead meter (same rule as Mixer).
            mChannels[ch].peak.store(0.0f, std::memory_order_relaxed);
            for (size_t i = 0; i < floatCount; ++i) {
                if (buf[i] != 0.0f) { anyMutedCarrying = true; break; }
            }
            continue;
        }

        float peak = 0.0f;          // post-ladder (what reaches the group bus)
        float peakPreGroup = 0.0f;  // after the instrument level, before group master
        for (size_t i = 0; i < floatCount; ++i) {
            const float in = buf[i];
            const float s = in * gain;
            dst[i] += s;
            const float a = std::fabs(s);
            if (a > peak) peak = a;
            const float aPre = std::fabs(in) * instGain;
            if (aPre > peakPreGroup) peakPreGroup = aPre;
        }
        // Peak-hold: decayMeters() decayed the atomics before this block, so
        // taking the max here simply overwrites the decayed value.
        if (peak > mChannels[ch].peak.load(std::memory_order_relaxed)) {
            mChannels[ch].peak.store(peak, std::memory_order_relaxed);
        }
        if (peak > 0.0f) anySounding = true;
        if (!groupMuted[group] && peakPreGroup > groupPeak[group]) {
            // Group meters read the channel peaks after the instrument level
            // and before the group master, like DAW group meters on their
            // inputs: a group-fader ride must not lie about the source level.
            groupPeak[group] = peakPreGroup;
        }
    }

    for (int g = 0; g < kGroupCount; ++g) {
        if (groupPeak[g] > mGroups[g].peak.load(std::memory_order_relaxed)) {
            mGroups[g].peak.store(groupPeak[g], std::memory_order_relaxed);
        }
    }

    if (anySounding) mSendTailFromMuted = false;
    else if (anyMutedCarrying) mSendTailFromMuted = true;
    mSendReturnSuppressed = mSendTailFromMuted;
}

float AudioMixer::getGroupPeak(int group) const {
    if (group < 0 || group >= kGroupCount) return 0.0f;
    return mGroups[group].peak.load(std::memory_order_relaxed);
}

float AudioMixer::getInstrumentPeak(int channel) const {
    if (channel < 0 || channel >= kChannelCount) return 0.0f;
    return mChannels[channel].peak.load(std::memory_order_relaxed);
}

void AudioMixer::resetMeters() {
    mMeterLastNs = 0;
    for (int i = 0; i < kChannelCount; ++i) {
        mChannels[i].peak.store(0.0f, std::memory_order_relaxed);
    }
    for (int g = 0; g < kGroupCount; ++g) {
        mGroups[g].peak.store(0.0f, std::memory_order_relaxed);
    }
}

void AudioMixer::decayMeters() {
    const uint64_t nowNs = static_cast<uint64_t>(
        std::chrono::duration_cast<std::chrono::nanoseconds>(
            std::chrono::steady_clock::now().time_since_epoch())
            .count());
    // First block after reset/start: nothing has decayed yet.
    if (mMeterLastNs == 0) { mMeterLastNs = nowNs; return; }
    double dtSec = static_cast<double>(nowNs - mMeterLastNs) * 1e-9;
    if (dtSec <= 0.0) return;
    if (dtSec > 0.05) dtSec = 0.05;  // cap after stalls (device teardown): never a jump
    mMeterLastNs = nowNs;

    // Exponential release: factor = exp(-k * dt). Below the floor the meter
    // snaps to zero so a silent strip reads "silent", not "-inf dB forever".
    const float factor = static_cast<float>(
        std::exp(-kMeterReleasePerSec * dtSec));
    for (int i = 0; i < kChannelCount; ++i) {
        float v = mChannels[i].peak.load(std::memory_order_relaxed) * factor;
        if (v < kMeterFloor) v = 0.0f;
        mChannels[i].peak.store(v, std::memory_order_relaxed);
    }
    for (int g = 0; g < kGroupCount; ++g) {
        float v = mGroups[g].peak.load(std::memory_order_relaxed) * factor;
        if (v < kMeterFloor) v = 0.0f;
        mGroups[g].peak.store(v, std::memory_order_relaxed);
    }
}
