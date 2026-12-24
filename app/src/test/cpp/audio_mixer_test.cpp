// Host test command: c++ -std=c++17 -Wall -Wextra -Werror -fsanitize=address,undefined -fno-omit-frame-pointer -Iapp/src/main/cpp app/src/test/cpp/audio_mixer_test.cpp app/src/main/cpp/engine/AudioMixer.cpp -o build/verification/audio_mixer_test && build/verification/audio_mixer_test
#include "engine/AudioMixer.h"

#include <cassert>
#include <chrono>
#include <cmath>
#include <cstring>
#include <thread>
#include <vector>

namespace {

constexpr int kFrames = 64;
constexpr int kChannels = AudioMixer::kChannelCount;

struct Fixture {
    std::vector<float> bufferStorage;
    std::vector<float*> ptrs;
    std::vector<float> dst;

    Fixture() : bufferStorage(static_cast<size_t>(kChannels) * kFrames * 2, 0.0f),
                ptrs(kChannels, nullptr),
                dst(static_cast<size_t>(kFrames) * 2 + 2, 0.25f) {
        // Guard slots around the destination: a write before index 0 or past
        // frames*2 corrupts these and the assert catches it.
        dst.front() = 123.0f;
        dst.back() = 456.0f;
        for (int ch = 0; ch < kChannels; ++ch) {
            ptrs[ch] = bufferStorage.data() + static_cast<size_t>(ch) * kFrames * 2;
        }
    }

    void fillChannelDc(int ch, float l, float r) {
        for (int i = 0; i < kFrames; ++i) {
            ptrs[ch][i * 2] = l;
            ptrs[ch][i * 2 + 1] = r;
        }
    }

    void clearBuffers() {
        std::memset(bufferStorage.data(), 0, bufferStorage.size() * sizeof(float));
    }
};

bool close(float a, float b, float tol = 1e-6f) {
    return std::fabs(a - b) <= tol;
}

} // namespace

int main() {
    // ── A fresh mixer is bypassed and transparent ──
    {
        AudioMixer mixer;
        assert(mixer.isBypass());
        Fixture fx;
        fx.fillChannelDc(0, 0.1f, -0.2f);
        fx.fillChannelDc(9, 0.05f, 0.3f);
        fx.fillChannelDc(33, -0.4f, 0.4f);  // group 2
        float directL = 0.0f, directR = 0.0f;
        for (int ch : {0, 9, 33}) {
            directL += fx.ptrs[ch][0];
            directR += fx.ptrs[ch][1];
        }
        mixer.process(fx.ptrs.data(), kChannels, fx.dst.data() + 1, kFrames);
        assert(fx.dst.front() == 123.0f && fx.dst.back() == 456.0f);
        assert(close(fx.dst[1], directL));
        assert(close(fx.dst[2], directR));
        assert(close(mixer.getInstrumentLevel(5), 1.0f));
        assert(close(mixer.getGroupLevel(5), 1.0f));
        assert(!mixer.isInstrumentMuted(5) && !mixer.isGroupMuted(5));
    }

    // ── isBypass flips on any deviation and back on restoring unity ──
    {
        AudioMixer mixer;
        mixer.setInstrumentLevel(3, 0.5f);
        assert(!mixer.isBypass());
        mixer.setInstrumentLevel(3, 1.0f);
        assert(mixer.isBypass());
        mixer.setGroupLevel(2, 1.2f);
        assert(!mixer.isBypass());
        mixer.setGroupLevel(2, 1.0f);
        assert(mixer.isBypass());
        mixer.setInstrumentMute(7, true);
        assert(!mixer.isBypass());
        mixer.setInstrumentMute(7, false);
        assert(mixer.isBypass());
        mixer.setGroupMute(0, true);
        assert(!mixer.isBypass());
    }

    // ── Instrument level scales one channel only ──
    {
        AudioMixer mixer;
        Fixture fx;
        fx.fillChannelDc(3, 0.5f, -0.5f);
        fx.fillChannelDc(4, 0.25f, 0.25f);
        mixer.setInstrumentLevel(3, 0.5f);
        mixer.process(fx.ptrs.data(), kChannels, fx.dst.data() + 1, kFrames);
        assert(close(fx.dst[1], 0.5f * 0.5f + 0.25f));
        assert(close(fx.dst[2], -0.5f * 0.5f + 0.25f));
        assert(close(mixer.getInstrumentLevel(3), 0.5f));
    }

    // ── Group master multiplies with the instrument level ──
    {
        AudioMixer mixer;
        Fixture fx;
        fx.fillChannelDc(16, 0.8f, 0.0f);  // group 1
        fx.fillChannelDc(17, 0.2f, 0.0f); // group 1
        fx.fillChannelDc(0, 0.1f, 0.0f);  // group 0 — untouched
        mixer.setGroupLevel(1, 0.25f);
        mixer.setInstrumentLevel(16, 0.5f);
        mixer.process(fx.ptrs.data(), kChannels, fx.dst.data() + 1, kFrames);
        assert(close(fx.dst[1], 0.8f * 0.5f * 0.25f + 0.2f * 0.25f + 0.1f));
    }

    // ── Instrument mute silences one channel; its meter reads zero ──
    {
        AudioMixer mixer;
        Fixture fx;
        fx.fillChannelDc(2, 0.5f, 0.5f);
        fx.fillChannelDc(3, 0.25f, 0.25f);
        mixer.setInstrumentMute(2, true);
        assert(mixer.isInstrumentMuted(2));
        mixer.process(fx.ptrs.data(), kChannels, fx.dst.data() + 1, kFrames);
        assert(close(fx.dst[1], 0.25f));
        assert(mixer.getInstrumentPeak(2) == 0.0f);
        assert(mixer.getInstrumentPeak(3) > 0.0f);
        mixer.setInstrumentMute(2, false);
        assert(!mixer.isInstrumentMuted(2));
    }

    // ── Group mute silences all 16 channels of the group, spares neighbours ──
    {
        AudioMixer mixer;
        Fixture fx;
        fx.fillChannelDc(20, 0.5f, 0.5f);   // group 1
        fx.fillChannelDc(31, 0.5f, 0.5f);   // group 1 (last channel)
        fx.fillChannelDc(32, 0.5f, 0.5f);   // group 2
        fx.fillChannelDc(47, 0.5f, 0.5f);   // group 2 (last channel)
        mixer.setGroupMute(1, true);
        mixer.process(fx.ptrs.data(), kChannels, fx.dst.data() + 1, kFrames);
        // Group 1 gone entirely (its four channels would sum to 2.0),
        // group 2's two channels (0.5 each) pass: total 1.0.
        assert(close(fx.dst[1], 1.0f));
        assert(close(fx.dst[2], 1.0f));
        assert(mixer.getGroupPeak(1) == 0.0f);
        assert(mixer.getGroupPeak(2) > 0.0f);
        mixer.setGroupMute(1, false);
        mixer.resetMeters();
        mixer.process(fx.ptrs.data(), kChannels, fx.dst.data() + 1, kFrames);
        assert(close(fx.dst[1], 2.0f));
        assert(mixer.getGroupPeak(1) > 0.0f);
    }

    // ── Clamping: level bounds, mute priority, NaN rejected ──
    {
        AudioMixer mixer;
        mixer.setInstrumentLevel(7, -3.0f);
        assert(mixer.getInstrumentLevel(7) == 0.0f);
        mixer.setInstrumentLevel(7, 99.0f);
        assert(close(mixer.getInstrumentLevel(7), AudioMixer::kMaxInstrumentLevel));
        mixer.setInstrumentLevel(7, std::nanf(""));
        assert(close(mixer.getInstrumentLevel(7), AudioMixer::kMaxInstrumentLevel));
        // Owner contract (24.12): the master shares the 110% ceiling too.
        static_assert(AudioMixer::kMaxMasterLevel == 1.1f, "master ceiling is 110%");
        mixer.setMasterLevel(-2.0f);
        assert(mixer.getMasterLevel() == 0.0f);
        mixer.setMasterLevel(99.0f);
        assert(close(mixer.getMasterLevel(), AudioMixer::kMaxMasterLevel));
        mixer.setGroupLevel(2, -1.0f);
        assert(mixer.getGroupLevel(2) == 0.0f);
        mixer.setGroupLevel(2, 50.0f);
        assert(close(mixer.getGroupLevel(2), AudioMixer::kMaxGroupLevel));
        // Out-of-range indices are ignored, never out-of-bounds writes.
        mixer.setInstrumentLevel(-1, 0.5f);
        mixer.setInstrumentLevel(kChannels, 0.5f);
        mixer.setGroupLevel(-5, 0.5f);
        mixer.setGroupLevel(AudioMixer::kGroupCount, 0.5f);
        assert(close(mixer.getInstrumentLevel(0), 1.0f));
        assert(close(mixer.getGroupLevel(0), 1.0f));
    }

    // ── Group mapping and labels ──
    {
        assert(AudioMixer::groupForChannel(0) == 0);
        assert(AudioMixer::groupForChannel(15) == 0);
        assert(AudioMixer::groupForChannel(16) == 1);
        assert(AudioMixer::groupForChannel(127) == 7);
        assert(AudioMixer::groupForChannel(-4) == 0);
        assert(AudioMixer::groupForChannel(999) == 7);
        assert(std::strlen(AudioMixer::groupLabel(0)) > 0);
        assert(std::strlen(AudioMixer::groupLabel(7)) > 0);
        assert(std::strlen(AudioMixer::groupLabel(8)) == 0);
    }

    // ── Meters: peak-hold with decay, reset, per-channel isolation ──
    {
        AudioMixer mixer;
        Fixture fx;
        // Channel 0: peak 0.9 left; channel 16: peak 0.4 (group 1).
        fx.ptrs[0][0] = 0.9f;
        fx.ptrs[0][2] = -0.3f;   // abs below the peak
        fx.ptrs[16][4] = -0.4f;
        mixer.process(fx.ptrs.data(), kChannels, fx.dst.data() + 1, kFrames);
        assert(close(mixer.getInstrumentPeak(0), 0.9f));
        assert(close(mixer.getInstrumentPeak(16), 0.4f));
        assert(close(mixer.getGroupPeak(0), 0.9f));
        assert(close(mixer.getGroupPeak(1), 0.4f));
        // A quieter follow-up block never raises the peak and only lets the
        // release begin: the meter stays near the held maximum.
        fx.clearBuffers();
        fx.ptrs[0][0] = 0.1f;
        mixer.process(fx.ptrs.data(), kChannels, fx.dst.data() + 1, kFrames);
        const float held = mixer.getInstrumentPeak(0);
        assert(held <= 0.9f && held > 0.8f);
        // Silence decays the meter (peak-hold + release, not a frozen max):
        // ~150 ms of wall clock against a ≈ -12 dB/s release.
        std::this_thread::sleep_for(std::chrono::milliseconds(150));
        mixer.process(fx.ptrs.data(), kChannels, fx.dst.data() + 1, kFrames);
        const float decayed = mixer.getInstrumentPeak(0);
        assert(decayed < held * 0.9f && decayed > 0.2f);
        // A fresh peak snaps up instantly despite the running release.
        fx.clearBuffers();
        fx.ptrs[0][0] = 0.9f;
        mixer.process(fx.ptrs.data(), kChannels, fx.dst.data() + 1, kFrames);
        assert(mixer.getInstrumentPeak(0) > decayed);
        mixer.resetMeters();
        assert(mixer.getInstrumentPeak(0) == 0.0f);
        assert(mixer.getGroupPeak(0) == 0.0f);
        // Below the audible floor the meter snaps to zero, not an endless
        // asymptote.
        fx.clearBuffers();
        fx.ptrs[0][0] = 0.0002f;   // just above the 0.0001 floor
        mixer.process(fx.ptrs.data(), kChannels, fx.dst.data() + 1, kFrames);
        assert(mixer.getInstrumentPeak(0) > 0.0f);
        fx.clearBuffers();
        for (int i = 0; i < 8; ++i) {  // per-call release is capped at 50 ms
            std::this_thread::sleep_for(std::chrono::milliseconds(60));
            mixer.process(fx.ptrs.data(), kChannels, fx.dst.data() + 1, kFrames);
        }
        assert(mixer.getInstrumentPeak(0) == 0.0f);
        // A muted instrument reports a zero peak even with signal.
        fx.ptrs[0][0] = 0.7f;
        mixer.setInstrumentMute(0, true);
        mixer.process(fx.ptrs.data(), kChannels, fx.dst.data() + 1, kFrames);
        assert(mixer.getInstrumentPeak(0) == 0.0f);
    }

    // ── Group meter reads the ladder (pre-group-master) input peak ──
    {
        AudioMixer mixer;
        Fixture fx;
        fx.ptrs[16][0] = 0.8f;
        mixer.setGroupLevel(1, 0.5f);
        mixer.process(fx.ptrs.data(), kChannels, fx.dst.data() + 1, kFrames);
        // Output half as loud, meter still reads the input peak (0.8).
        assert(close(fx.dst[1], 0.4f));
        assert(close(mixer.getGroupPeak(1), 0.8f));
    }

    // ── A muted group's meter stays zero even after previous signal ──
    {
        AudioMixer mixer;
        Fixture fx;
        fx.fillChannelDc(16, 0.5f, 0.5f);
        mixer.process(fx.ptrs.data(), kChannels, fx.dst.data() + 1, kFrames);
        assert(mixer.getGroupPeak(1) > 0.0f);
        mixer.resetMeters();
        mixer.setGroupMute(1, true);
        mixer.process(fx.ptrs.data(), kChannels, fx.dst.data() + 1, kFrames);
        assert(mixer.getGroupPeak(1) == 0.0f);
    }

    // ── process() tolerates null buffers, zero count and zero frames ──
    {
        AudioMixer mixer;
        Fixture fx;
        mixer.process(nullptr, kChannels, fx.dst.data() + 1, kFrames);
        assert(fx.dst[1] == 0.0f);
        mixer.process(fx.ptrs.data(), 0, fx.dst.data() + 1, kFrames);
        mixer.process(fx.ptrs.data(), kChannels, fx.dst.data() + 1, 0);
        // Null channel pointers inside the array are skipped, not crashes.
        std::vector<float*> holes(kChannels, nullptr);
        holes[5] = fx.ptrs[5];
        fx.fillChannelDc(5, 0.2f, 0.2f);
        mixer.process(holes.data(), kChannels, fx.dst.data() + 1, kFrames);
        assert(close(fx.dst[1], 0.2f));
    }

    return 0;
}
