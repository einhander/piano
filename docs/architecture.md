# Architecture

## Passive USB/audio diagnostics

The bounded `UsbAudioDiagnostics` inventory is emitted to App Log at startup,
MIDI connect/disconnect transitions, system audio-device add/remove events, and
at +1 s/+3 s after MIDI transitions. Lines carry monotonic sequence and elapsed
time; correlate those with existing `[perf]`, lifecycle, and focus records in
App Log. Reproduce by opening App Log, connecting the USB MIDI keyboard,
reproducing the audio issue, then disconnecting and copying the log.

Inventory includes USB VID/PID, configuration/interface/alternate-setting and
endpoint metadata, MIDI selected-device/port/open transitions, and Android's
advertised output-device capabilities. USB enumeration is passive: no serial
number, permission request, device open/claim, or transfer. Advertised outputs
are not proof of Telegram's active route; focus/route are marked unknown here.
Diagnostics cannot inspect Telegram's actual route or kernel USB transfers.
Enumeration has fixed device/config/interface/endpoint/port limits and emits
truncation notices. No recurring polling occurs; only delayed follow-ups are
invalidated by newer transitions and close. Immediate transition records remain
FIFO, and explicit Exit waits for the final snapshot and callback unregister.
Unsupported backend xrun counts are shown as `unavailable`, not zero.

## Overview

Two-level architecture — Kotlin Android on top, C++ native engine below.

```
Kotlin / Android
    UI, Service, Project management, MIDI device detection, file system

C++ Native Engine
    Audio output, MIDI routing, sequencer, synthesis, mixer, transport
```

## Data Flow

```
UI (Kotlin)
    → Commands (Play, Stop, LaunchScene, etc.)
    → Binder API
    → PlaybackService
    → JNI
    → NativeEngine (C++)
    → Audio callback (Oboe)
```

```
Audio callback (C++)
    → Transport (frame-based time)
    → Sequencer (sample-accurate scheduling)
    → FluidSynth (MIDI synthesis)
    → AudioMixer (per-instrument level, per-group master, shared master)
    → Mixer (per-track volume, pan, mute, solo)
    → MasterBus (limiter)
    → Oboe output
```

```
MIDI input (USB)
    → Android MidiManager
    → JNI
    → MidiQueue (lock-free)
    → Audio callback
    → processOneMidi
    → FluidSynth
```

## State Levels

### ProjectState (Kotlin)
Editable model. Lives in UI thread. Contains tracks, scenes, clips, settings.

### RuntimeSnapshot (C++)
Immutable prepared state. Created on background thread, activated at callback boundary.

### RealtimeState (C++)
Audio-thread-only mutable state. Frame position, active clips, meters, notes.

## Threading Model

| Thread | Responsibility |
|---|---|
| Main/UI | UI, user commands |
| PlaybackService | Service lifecycle, owns NativeEngine |
| Audio callback | Real-time rendering, scheduling; drains MIDI queue → feeds synth |
| MIDI input | USB MIDI in → lock-free queue; now **records-only** |
| Control | Background snapshot creation |
| Decode worker | Audio file decoding |
| Asset loading | SF2 loading (into the inactive synth slot) |
| File I/O | Project save/load |

The MIDI input thread no longer feeds the synth. It polls the lock-free
`mLiveMidiQueue` (2 ms sleep, **no condition variable, no notify from the audio
thread**) and records live keyboard events only. The audio callback drains the
MIDI queue directly and feeds the synth (see FluidSynthEngine below).

## Inter-Thread Communication

### Commands → Audio Thread
Lock-free SPSC/MPSC queue (pre-allocated). EngineCommand structure.

A second lock-free MPSC queue, **SynthCmdQueue** (worker → audio), carries
synth control commands: polyphony, master gain, reverb, chorus, interpolation,
channel program, panic, and direct notes. The audio thread drains it in the
callback and applies each command to the synth slots.

### Data ← Audio Thread
Atomic variables for transport position, meters, error flags, and the
active-voice count.

### Queue Overflow
Return error, increment dropped counter, do NOT block audio. (Both the command
queue and SynthCmdQueue expose a dropped counter, surfaced in the `[perf]` log.)

## Key Components

### Transport
Frame-based time source. Converts between frame position and musical ticks.

### Sequencer
Sample-accurate scheduling. Processes scheduled MIDI events at exact sample boundaries.

### MidiRouter
Routes MIDI messages to tracks, handles channel mapping, transpose, velocity scaling.
**Unused/legacy** — defined but never wired into the engine; the live path is
`processOneMidi` in the audio callback (see FluidSynthEngine).

### MidiRecorder
Records live MIDI input with transport-relative timestamps.

### SceneManager
Manages scene launches, quantization, clip queuing.

### ClipScheduler
Schedules MIDI clips with loop support, sample-accurate start/stop.

### FluidSynthEngine
Wraps FluidSynth library. Renders PCM float buffer. No internal sequencer.
**Lock-free** (the FluidSynth C API is not thread-safe, so all `fluid_synth_*`
calls run on the audio thread):

- **Double-buffered synths** (`mSynth[2]`): `mActiveIndex` selects the slot the
  audio thread renders from; the worker prepares the other.
- **SF2 load/unload** happens on the worker thread (file I/O) into the
  **inactive** slot, then swaps at the callback boundary (no wait, no lock).
- **`mPreparing[2]`** atomic flag: the audio thread's command drain *skips* the
  slot being prepared; the worker applies the desired state (read from atomics)
  to the prepared slot *before* the flip, so the new active slot is correct.
- After the flip the worker **frees the old slot's SF2** (bounded wait for the
  sequence lock to go even) → only **1× SF2 resident** (not 2×).
- A **sequence lock** (`mSynthSeq`) guards the worker-thread
  `getInstruments`/`getSoundFontCount` reads of the active synth.
- Live MIDI is drained from the lock-free queue in the callback and fed via
  `processOneMidi` (held-note tracking + re-arm); control commands arrive via
  SynthCmdQueue.

**Runtime channel/bus contract:** the native synth exposes 128 independent
absolute MIDI channels (0..127), with one dry stereo audio group per channel.
Channels are never modulo-folded. Values outside this range are rejected by
channel-program and MIDI-processing entry points. FluidSynth's reverb/chorus
stereo return remains a separate shared bus, summed exactly once by stereo
rendering or returned separately by `renderChannels`. Main uses channels
0..15; MIDI-file channels remain absolute 16..127. The current NativeEngine
audio caller still supplies 16 buses and must be expanded before using this
128-bus render contract.

### Mixer
Per-track volume, pan, mute, solo. Equal-power panning.

### AudioMixer (instrument mixer)
Three-level instrument mixer between the synth channels and the legacy Mixer:
shared master level [0,1], eight group masters (MIDI channels 16g..16g+15,
Main = group 0) and 128 per-channel instrument levels, both [0,1.5], each
with mute. Atomic parameters (UI-safe setters), applied by the audio thread
at the block boundary; peak meters (per instrument/group, peak-hold with a
fixed ≈ -12 dB/s release, floor -80 dBFS) are polled by the Mixer screen at
500 ms. While every level is unity and nothing is muted the engine keeps the
original direct summation (bypass), so an untouched install is byte-identical
to the pre-mixer path. The shared-FX return is summed in unscaled (send-effect
semantics), the master fader rides it together with the dry signal. State
persists in `piano_prefs` (`mix_master_level`, `mix_master_mute`,
`mix_group_level_<0..7>`, `mix_group_mute_<0..7>`, `mix_inst_level_<0..127>`,
`mix_inst_mute_<0..127>`) — every key carries its role segment; the first
release shared bare `mix_group_<g>` between level and mute and a written
group mute crashed startup (ClassCastException). `MixerPreferences.sanitize()`
migrates the retired key and prunes wrong-typed/non-finite values at every
load, so a poisoned store self-heals instead of killing the app. Restored at
startup only when non-unity (bypass otherwise). Host unit
tests: `sh app/src/test/cpp/run_audio_mixer_tests.sh`.

### MasterBus
Master volume, soft clipper/limiter, peak meter.

### OboeOutput
Low-latency audio output. Exclusive mode with shared fallback.

Diagnostic profile (current backend API, selected sample-rate request) is persisted
in `piano_prefs` and latched once before the first stream open in each process.
Changing it does not mutate a running stream; it takes effect after next app
process start. API choices are Oboe default, AAudio, OpenSL ES. Rate choices are
48 kHz, 44.1 kHz, or system rate (`0`, no explicit rate request). Explicit 48/44.1
requests retain device-rate fallback; system rate is one no-explicit-rate attempt.
Logs distinguish requested from negotiated rate and actual API/format/callback
quantum. Diagnostic STOP stops but retains Oboe stream, NativeEngine, SF2, and
focus; CLOSE releases Oboe stream only. Both suppress automatic start/recovery for
remainder of process; restart app to resume. Audio recording must be stopped first.

- The **actual Oboe sample rate is authoritative** — queried after `open()` and
  passed to `initEngine` (was hardcoded 48000; a 44.1k device would otherwise
  desync the transport tick math from the synth render rate).
- On a stream **(re)open at a changed rate** (e.g. a BT device switch
  44.1k↔48k), the transport is updated and the **inactive synth slot is
  re-prepared at the new rate** (the SF2 is reloaded into it), then swapped at
  the callback boundary.
- **`oboe::LatencyTuner`** auto-tunes the buffer between **2×burst and 8×burst**
  based on underruns; `tune()` is called in the data callback. It is **lock-free
  in the LatencyTuner class**; the underlying AAudio calls it makes
  (`getXRunCount`, `setBufferSizeInFrames`) take an **uncontended `shared_lock`
  in steady state** (a concurrent `stop()`/`close()` can briefly block). The
  user can override with a **fixed buffer size** (128–2048 frames), which
  disables auto-tune.

### Experimental CPU diagnostics

Audio Diagnostics offers independent fast-core-group affinity and FluidSynth
synthesis core counts 1/2/4 (defaults off/1). Saved requests are latched at first
engine startup and require full process restart. Both synth slots and sample-rate
replacement slots use the latched count. Multicore rendering introduces internal
worker synchronization and is not guaranteed to improve latency. Affinity is
best-effort, worker-applied to the callback TID/generation and inherited by newly
created synth workers. Stream reports include requested/actual CPU settings,
topology/masks and failure status. See `realtime-rules.md` for the explicit
experimental exception and device verification requirements.

Device A/B procedure: replay the same passage/SoundFont/effects with off/1,
on/1, off/2, then on/2, fully restarting the process after each saved change.
Compare underrun deltas and callback timing over equal intervals, not cumulative
totals. Verify `synth_actual`, `fast_mask`, `callback_affinity` status/effective
mask and creator restoration errors in the App Log. Repeat after USB reconnect
and audio stream recovery. Host tests cover mask selection and process latching;
Android permission, topology, thermal and audible-latency behavior require device
testing. Do not assume affinity or additional workers improve performance.

### Performance settings
User-tunable synth/output settings (Settings screen), all applied by the audio
thread from atomics and **persisted in `piano_prefs`**:

- **Reverb** / **Chorus** — on/off, both default **ON** (keys `reverb`, `chorus`).
- **Interpolation** — 4th order / linear / none, default **4th order** (key
  `interps`; 4/1/0).
- **Buffer size** — 128–2048 frames, or **Auto** (LatencyTuner) (keys
  `buffer_size`, `auto_tune`).

### Diagnostics
`[perf]` lines in the in-app log (App Log in MainActivity), all read from
atomics on a worker thread — never the audio callback:

- **Base fields** (every line): rate, buffer/capacity (frames), latency (ms),
  sharing + performance mode, auto-tune, underruns, callback count, processed
  frames, midi/cmd queue drops, active voices, polyphony, gain, reverb, chorus,
  interps, **active clip count** (`clips`), **midi queue depth** (`midi_q`).
- **One-time dump** on `startAudio()` additionally appends: **burst** (frames
  per Oboe burst — the buffer is N×burst), **device** (model / sdk / soc /
  cores), and **SF2** (filename + load time in ms; omitted if no SF2 is loaded).
- **1 Hz line** while playing: the base fields, re-logged each second.
- **Event lines**: `[perf] UNDERRUN: total=N` when the underrun count rises;
  plus AppLogger lines for SF2 load/unload, stream open/start failures, and
  setting-change failures.

## File I/O

All file I/O on worker thread. Never in audio callback.
Project files stored in user-selected directory via SAF.
SoundFont loading on asset loading worker thread.
# Master output safety and meters (P1)

MasterBus applies persisted master volume, then its existing tanh-shaped soft
clipper, with a final finite-safe [-1, 1] ceiling. The former 1.10479
normalization boost is removed; the linear-region gain and maximum output are
about 0.87 dB lower, without changing master-volume defaults or preferences. Mixer and
master effects remain upstream intentional gain stages; no additional
normalization or hidden gain compensation is applied.

MasterBus reports held maximum sample peak and maximum full-block stereo RMS,
plus cumulative saturating counts of pre-limiter channel samples above unity
after master volume and non-finite channel samples replaced with silence.
Counters saturate at UINT32_MAX. Metrics persist until explicit reset or
process lifetime end; callback does not reset them. Host coverage is in
`app/src/test/cpp/master_bus_test.cpp` (compile with the command in its header).
The Audio diagnostics screen and exported runtime report expose numeric values
when native engine exists; values remain unavailable before engine initialization.
Reset action executes through PlaybackService audio worker and resets held meters
and counters; it is never called from the callback.
