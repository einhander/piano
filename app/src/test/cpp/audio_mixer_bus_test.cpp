// Host test command: c++ -std=c++17 -Wall -Wextra -Werror -fsanitize=address,undefined -fno-omit-frame-pointer -Iapp/src/main/cpp app/src/test/cpp/audio_mixer_bus_test.cpp app/src/main/cpp/engine/AudioMixerBus.cpp app/src/main/cpp/engine/AudioMixer.cpp -o build/verification/audio_mixer_bus_test && build/verification/audio_mixer_bus_test
#include "engine/AudioMixerBus.h"

#include <cassert>
#include <cmath>
#include <cstring>
#include <vector>

namespace {

constexpr int kFrames = 64;
constexpr int kChannels = 128;

struct Fixture {
    std::vector<float> storage;
    std::vector<float*> ptrs;
    std::vector<float> track0;
    std::vector<float> shared;

    Fixture() : storage(static_cast<size_t>(kChannels) * kFrames * 2, 0.0f),
                ptrs(kChannels, nullptr),
                track0(static_cast<size_t>(kFrames) * 2 + 2, 0.0f),
                shared(static_cast<size_t>(kFrames) * 2, 0.0f) {
        for (int ch = 0; ch < kChannels; ++ch) {
            ptrs[ch] = storage.data() + static_cast<size_t>(ch) * kFrames * 2;
        }
    }

    // Channel signal at absolute frame index f: L = amp * sin-ish ramp,
    // simple DC per channel for exactness.
    void fillChannel(int ch, float amp) {
        for (int i = 0; i < kFrames; ++i) {
            ptrs[ch][i * 2] = amp;
            ptrs[ch][i * 2 + 1] = -amp;
        }
    }

    void fillShared(float amp) {
        for (int i = 0; i < kFrames; ++i) {
            shared[i * 2] = amp;
            shared[i * 2 + 1] = amp;
        }
    }
};

bool close(float a, float b, float tol = 1e-5f) {
    return std::fabs(a - b) <= tol;
}

// Segment views: ptrs already point at frame 0 of each channel buffer; for a
// segment at offset the bus receives pointers advanced by offset (as the
// engine does with mSynthSegmentPtrs).
std::vector<float*> segmentView(const Fixture& fx, int offset) {
    std::vector<float*> view(kChannels, nullptr);
    for (int ch = 0; ch < kChannels; ++ch) view[ch] = fx.ptrs[ch] + offset * 2;
    return view;
}

} // namespace

int main() {
    // ── prepare: idempotent, rejects growth, rejects junk ──
    {
        AudioMixerBus bus;
        assert(!bus.isPrepared());
        assert(bus.prepare(kFrames));
        assert(bus.isPrepared());
        assert(bus.prepare(kFrames));            // same size: fine
        assert(!bus.prepare(kFrames + 1));      // growth refused → legacy path
        AudioMixerBus small;
        assert(!small.prepare(0));
        assert(!small.prepare(-5));
        assert(!small.isPrepared());
    }

    // ── sumSegments: identity when bypassed, master applied, fx added ──
    {
        AudioMixerBus bus;
        assert(bus.prepare(kFrames));
        Fixture fx;
        fx.fillChannel(0, 0.2f);
        fx.fillChannel(16, 0.1f);   // group 1
        fx.fillShared(0.01f);
        auto view = segmentView(fx, 0);
        bus.sumSegments(view.data(), kChannels, fx.track0.data() + 1, 0, kFrames,
                        fx.shared.data());
        // track0 guard slots untouched (we passed +1; the write stays in-bounds)
        // ch0 L=0.2 + shared 0.01; ch16 L=0.1 + shared 0.01 once (shared once)
        assert(close(fx.track0[1], 0.2f + 0.1f + 0.01f));
        assert(close(fx.track0[2], -0.2f - 0.1f + 0.01f));
    }

    // ── ladder applied before the legacy track accumulation semantics ──
    {
        AudioMixerBus bus;
        assert(bus.prepare(kFrames));
        Fixture fx;
        fx.fillChannel(0, 1.0f);
        fx.fillChannel(16, 1.0f);
        fx.fillChannel(17, 0.5f);
        bus.mixer().setInstrumentLevel(0, 0.5f);   // half of ch 0
        bus.mixer().setGroupLevel(1, 0.25f);       // quarter of group 1
        bus.mixer().setMasterLevel(0.8f);
        auto view = segmentView(fx, 0);
        bus.sumSegments(view.data(), kChannels, fx.track0.data() + 1, 0, kFrames, nullptr);
        // (1.0*0.5 + (1.0+0.5)*0.25) * 0.8 = (0.5 + 0.375) * 0.8 = 0.7
        assert(close(fx.track0[1], 0.7f));
        assert(close(fx.track0[2], -0.7f));
    }

    // ── master mute is a full silence: nothing, not even the shared FX
    // return, may survive it (owner: muted tracks stayed "quiet but
    // audible", 24.12; the return is a send-effect of the muted source).
    {
        AudioMixerBus bus;
        assert(bus.prepare(kFrames));
        Fixture fx;
        fx.fillChannel(0, 1.0f);
        fx.fillShared(0.05f);
        bus.mixer().setMasterMute(true);
        auto view = segmentView(fx, 0);
        bus.sumSegments(view.data(), kChannels, fx.track0.data() + 1, 0, kFrames,
                        fx.shared.data());
        assert(close(fx.track0[1], 0.0f));
        assert(close(fx.track0[2], 0.0f));
    }

    // ── instrument mute silences that channel; the shared reverb/chorus
    // return is ONE stereo unit for the whole instrument set, so it stays
    // while at least one channel is still carrying signal through the
    // ladder (ch0 here). The return is added to the track once per block.
    {
        AudioMixerBus bus;
        assert(bus.prepare(kFrames));
        Fixture fx;
        fx.fillChannel(3, 1.0f);       // muted below
        fx.fillChannel(0, 0.5f);       // untouched, same group 0
        fx.fillShared(0.1f);
        bus.mixer().setInstrumentMute(3, true);
        auto view = segmentView(fx, 0);
        bus.sumSegments(view.data(), kChannels, fx.track0.data() + 1, 0, kFrames,
                        fx.shared.data());
        assert(close(fx.track0[1], 0.5f + 0.1f));    // live ch0 L + the send return
        assert(close(fx.track0[2], -0.5f + 0.1f));   // ch0 R is negative; return adds +0.1
    }

    // ── the lone active channel muted: the output is exactly zero, no
    // reverb tail leaking through the shared return (the owner's exact
    // scenario: one file in the sequencer, its channels muted).
    {
        AudioMixerBus bus;
        assert(bus.prepare(kFrames));
        Fixture fx;
        fx.fillChannel(3, 1.0f);
        fx.fillShared(0.1f);
        bus.mixer().setInstrumentMute(3, true);
        auto view = segmentView(fx, 0);
        bus.sumSegments(view.data(), kChannels, fx.track0.data() + 1, 0, kFrames,
                        fx.shared.data());
        assert(close(fx.track0[1], 0.0f));
        assert(close(fx.track0[2], 0.0f));
    }

    // ── group mute also zeroes the shared return of its group
    {
        AudioMixerBus bus;
        assert(bus.prepare(kFrames));
        Fixture fx;
        fx.fillChannel(0, 1.0f);
        fx.fillShared(0.1f);
        bus.mixer().setGroupMute(0, true);
        auto view = segmentView(fx, 0);
        bus.sumSegments(view.data(), kChannels, fx.track0.data() + 1, 0, kFrames,
                        fx.shared.data());
        assert(close(fx.track0[1], 0.0f));
        assert(close(fx.track0[2], 0.0f));
    }

    // ── the gate latches across the reverb tail: after a mute-only block,
    // a following silent block keeps the return dead (that is the tail of
    // the just-muted source); a block with sound opens it again.
    {
        AudioMixerBus bus;
        assert(bus.prepare(kFrames));
        Fixture fx;
        fx.fillChannel(3, 1.0f);       // the only source, carrying signal
        fx.fillShared(0.1f);
        bus.mixer().setInstrumentMute(3, true);
        auto view = segmentView(fx, 0);
        bus.sumSegments(view.data(), kChannels, fx.track0.data() + 1, 0, kFrames,
                        fx.shared.data());
        assert(bus.mixer().sendReturnSuppressed());   // muted source: dead
        // Reverb tail block: synth output zero, still muted.
        fx.fillChannel(3, 0.0f);
        fx.track0.assign(static_cast<size_t>(kFrames) * 2 + 2, 0.0f);
        bus.sumSegments(view.data(), kChannels, fx.track0.data() + 1, 0, kFrames,
                        fx.shared.data());
        assert(bus.mixer().sendReturnSuppressed());   // latch holds through the tail
        assert(close(fx.track0[1], 0.0f));
        // Unmute and play again: the gate reopens with real sound.
        bus.mixer().setInstrumentMute(3, false);
        fx.fillChannel(3, 0.25f);
        fx.track0.assign(static_cast<size_t>(kFrames) * 2 + 2, 0.0f);
        bus.sumSegments(view.data(), kChannels, fx.track0.data() + 1, 0, kFrames,
                        fx.shared.data());
        assert(!bus.mixer().sendReturnSuppressed());
        assert(close(fx.track0[1], 0.25f + 0.1f));    // dry + shared return
    }

    // ── segment offset addressing matches the legacy loop ──
    {
        AudioMixerBus bus;
        assert(bus.prepare(kFrames));
        Fixture fx;
        const int off = 16;
        const int frames = kFrames - off;
        // Fill ONLY the segment window [off, kFrames) on each channel.
        for (int ch : {0, 5}) {
            for (int i = off; i < kFrames; ++i) {
                fx.ptrs[ch][i * 2] = 0.1f;
                fx.ptrs[ch][i * 2 + 1] = 0.1f;
            }
        }
        for (int i = 0; i < frames; ++i) {
            // returnBase points at the SEGMENT start (engine contract: the
            // caller pre-offsets the shared buffer pointer).
            fx.shared[off * 2 + i * 2] = 0.02f;
            fx.shared[off * 2 + i * 2 + 1] = 0.02f;
        }
        auto view = segmentView(fx, off);
        bus.sumSegments(view.data(), kChannels, fx.track0.data() + 1, off, frames,
                        fx.shared.data() + off * 2);
        // Segment frames got the sum; frames before the offset stay zero.
        assert(close(fx.track0[1], 0.0f));
        assert(close(fx.track0[off * 2 + 1], 0.1f + 0.1f + 0.02f));
    }

    // ── unprepared bus is a no-op (caller keeps the legacy path) ──
    {
        AudioMixerBus bus;
        Fixture fx;
        fx.fillChannel(0, 1.0f);
        auto view = segmentView(fx, 0);
        const float before = fx.track0[1];
        bus.sumSegments(view.data(), kChannels, fx.track0.data() + 1, 0, kFrames, nullptr);
        assert(fx.track0[1] == before);
    }

    // ── frames beyond prepared capacity is a no-op (buffer safety) ──
    {
        AudioMixerBus bus;
        assert(bus.prepare(32));
        Fixture fx;
        bus.sumSegments(fx.ptrs.data(), kChannels, fx.track0.data() + 1, 0, kFrames, nullptr);
        assert(fx.track0[1] == 0.0f);
    }

    // ── zero/null args tolerated ──
    {
        AudioMixerBus bus;
        assert(bus.prepare(kFrames));
        Fixture fx;
        fx.fillChannel(0, 0.5f);
        auto view = segmentView(fx, 0);
        bus.sumSegments(view.data(), kChannels, nullptr, 0, kFrames, nullptr);
        bus.sumSegments(nullptr, kChannels, fx.track0.data() + 1, 0, kFrames, nullptr);
        assert(fx.track0[1] == 0.0f);
        bus.sumSegments(view.data(), kChannels, fx.track0.data() + 1, 0, 0, nullptr);
        bus.sumSegments(nullptr, kChannels, fx.track0.data() + 1, 0, 0, nullptr);
    }

    return 0;
}
