#include <jni.h>
#include <cstdio>
#include <cstring>
#include <cerrno>
#include <string>
#include <vector>
#include <limits>
#include <cmath>
#include <unistd.h>
#include <fcntl.h>
#include <sys/wait.h>
#include <signal.h>
#include "audio/OboeOutput.h"
#include "audio/AudioCpuPolicy.h"
#include "engine/NativeEngine.h"
#include "midi/MidiFileTrackRoute.h"
#include "model/TransportState.h"
#include "engine/MidiRecorder.h"
#include "synth/FluidSynthEngine.h"
#include "diagnostics/CrashHandler.h"

extern "C" {

// Install the native crash handler (writes a backtrace to <path>/native_crash.log).
// Called from Kotlin before any risky native library load so a crash there is
// captured even though the in-memory AppLogger is lost on process death.
JNIEXPORT void JNICALL
Java_com_piano_sequencer_NativeEngineBridge_nativeInitCrashHandler(JNIEnv* env, jclass, jstring path) {
    const char* p = path ? env->GetStringUTFChars(path, nullptr) : nullptr;
    std::string full;
    if (p) {
        full = p;
        if (!full.empty() && full.back() != '/') full += '/';
        full += "native_crash.log";
        env->ReleaseStringUTFChars(path, p);
    }
    crash::install(full.c_str());
}

// Redirect fd 2 (stderr) to <path>/lsp_load_stderr.log around a risky native
// load, so the dynamic linker's abort reason (written before abort()) is
// captured on device without logcat/adb. Pair with nativeEndStderrCapture().
JNIEXPORT void JNICALL
Java_com_piano_sequencer_NativeEngineBridge_nativeBeginStderrCapture(JNIEnv* env, jclass, jstring path) {
    const char* p = path ? env->GetStringUTFChars(path, nullptr) : nullptr;
    std::string full;
    if (p) {
        full = p;
        if (!full.empty() && full.back() != '/') full += '/';
        full += "lsp_load_stderr.log";
        env->ReleaseStringUTFChars(path, p);
    }
    crash::beginStderrCapture(full.c_str());
}

// Restore stderr saved by nativeBeginStderrCapture.
JNIEXPORT void JNICALL
Java_com_piano_sequencer_NativeEngineBridge_nativeEndStderrCapture(JNIEnv*, jclass) {
    crash::endStderrCapture();
}

// Start a background logcat reader that writes this process's logs to
// <path>/lsp_load_logcat.log, returning a handle (>0) or 0 on failure. On
// sdk>=30 Bionic's load-time abort writes the reason to logd (NOT fd 2), so
// the stderr capture is empty and logcat is the only way to get the abort
// message text without adb. We filter by pid and tag linker/DEBUG/libc so the
// file stays small. The handle is passed to nativeStopLogcatCapture() to kill
// the child. Caller runs this on a worker thread.
JNIEXPORT jlong JNICALL
Java_com_piano_sequencer_NativeEngineBridge_nativeStartLogcatCapture(JNIEnv* env, jclass, jstring path) {
    const char* p = path ? env->GetStringUTFChars(path, nullptr) : nullptr;
    std::string full;
    if (p) {
        full = p;
        if (!full.empty() && full.back() != '/') full += '/';
        full += "lsp_load_logcat.log";
        env->ReleaseStringUTFChars(path, p);
    }
    if (full.empty()) return 0;
    // Fork a child that execs logcat. The child inherits no libc++ state we
    // care about; logcat is a standalone binary. We use vfork-less fork().
    int outfd = ::open(full.c_str(), O_WRONLY | O_CREAT | O_TRUNC | O_CLOEXEC, 0600);
    if (outfd < 0) return 0;
    pid_t pid = fork();
    if (pid < 0) { ::close(outfd); return 0; }
    if (pid == 0) {
        // Child: redirect stdout/stderr to the capture file, then exec logcat.
        dup2(outfd, STDOUT_FILENO);
        dup2(outfd, STDERR_FILENO);
        close(outfd);
        // --pid=<us> filters to this process. *:S silences default tags;
        // then enable the tags the linker/Bionic use for fatal messages.
        char pidArg[32];
        snprintf(pidArg, sizeof(pidArg), "--pid=%d", static_cast<int>(getpid()));
        // /system/bin/logcat is the canonical location on Android.
        execl("/system/bin/logcat", "logcat", "-v", "brief", pidArg,
               "linker:V", "DEBUG:V", "libc:V", "art:V", "AndroidRuntime:V", "*:S",
               (char*)nullptr);
        // exec failed — write a marker and exit.
        const char* msg = "logcat: exec failed\n";
        ::write(STDOUT_FILENO, msg, strlen(msg));
        _exit(127);
    }
    // Parent
    ::close(outfd);
    return static_cast<jlong>(pid);
}

// Stop a logcat reader started by nativeStartLogcatCapture. Returns 0 on
// success, nonzero if kill/wait failed. Safe to call with handle 0 (no-op).
JNIEXPORT jint JNICALL
Java_com_piano_sequencer_NativeEngineBridge_nativeStopLogcatCapture(JNIEnv*, jclass, jlong handle) {
    pid_t pid = static_cast<pid_t>(handle);
    if (pid <= 0) return 0;
    if (kill(pid, SIGTERM) < 0) {
        // Already gone?
        if (errno != ESRCH) return -1;
    }
    int status = 0;
    // Reap, but don't block forever.
    for (int i = 0; i < 50; i++) {
        pid_t r = waitpid(pid, &status, WNOHANG);
        if (r == pid || (r < 0 && errno == ECHILD)) return 0;
        if (r < 0) return -1;
        usleep(20000);  // 20ms
    }
    // Force.
    kill(pid, SIGKILL);
    waitpid(pid, &status, 0);
    return 0;
}

// Create the singleton instances. Must be called once before any other JNI function.
JNIEXPORT void JNICALL
Java_com_piano_sequencer_NativeEngineBridge_nativeConfigureAudioCpu(JNIEnv*, jclass, jboolean fast, jint cores) {
    piano::audio::AudioCpuPolicy::instance().configure(fast == JNI_TRUE, cores);
}

JNIEXPORT jboolean JNICALL
Java_com_piano_sequencer_NativeEngineBridge_nativeInit(JNIEnv* env, jclass) {
    try {
        // Idempotent: the singletons are process-level and must survive activity
        // recreation (AGENTS.md). Re-creating them on every service bind leaked
        // the old Oboe stream + NativeEngine (and its MIDI thread) on every
        // back/forward navigation.
        if (OboeOutput::getInstance() == nullptr) {
            new OboeOutput();
        }
        if (NativeEngine::getInstance() == nullptr) {
            new NativeEngine();
        }
        return true;
    } catch (...) {
        return false;
    }
}

// Destroy the singleton instances. Call on app exit.
JNIEXPORT void JNICALL
Java_com_piano_sequencer_NativeEngineBridge_nativeShutdown(JNIEnv* env, jclass) {
    NativeEngine* engine = NativeEngine::getInstance();
    if (engine) {
        delete engine;
    }
    OboeOutput* output = OboeOutput::getInstance();
    if (output) {
        delete output;
    }
}

JNIEXPORT jint JNICALL
Java_com_piano_sequencer_NativeEngineBridge_nativeOpenAudio(JNIEnv* env, jclass) {
    OboeOutput* inst = OboeOutput::getInstance();
    if (inst == nullptr) return -1;
    return static_cast<jint>(inst->open());
}

JNIEXPORT jint JNICALL
Java_com_piano_sequencer_NativeEngineBridge_nativeReopenAudioForDiagnostics(JNIEnv*, jclass) {
    OboeOutput* output = OboeOutput::getInstance();
    NativeEngine* engine = NativeEngine::getInstance();
    if (!output || !engine) return -1;
    const int rate = engine->getEngineSampleRate();
    const int capacity = engine->getMaxSynthFrames();
    if (rate <= 0 || capacity <= 0) return -1;
    return static_cast<jint>(output->reopenForDiagnostics(rate, capacity));
}

JNIEXPORT jboolean JNICALL
Java_com_piano_sequencer_NativeEngineBridge_nativeConfigureDiagnosticAudioProfile(JNIEnv*, jclass, jint api, jint rate, jint callbackFrames) {
    OboeOutput* inst = OboeOutput::getInstance();
    if (!inst || api < 0 || api > 2 || rate < 0 || rate > 2 ||
        (callbackFrames != 0 && callbackFrames != 64 && callbackFrames != 128 && callbackFrames != 192 && callbackFrames != 256 && callbackFrames != 512)) return JNI_FALSE;
    return inst->configureDiagnosticProfile(static_cast<piano::audio::ApiChoice>(api),
                                            static_cast<piano::audio::RateChoice>(rate), callbackFrames) ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT void JNICALL
Java_com_piano_sequencer_NativeEngineBridge_nativeCloseAudioForDiagnostics(JNIEnv*, jclass) {
    OboeOutput* inst = OboeOutput::getInstance();
    if (inst) inst->closeForDiagnostics();
}

JNIEXPORT jstring JNICALL
Java_com_piano_sequencer_NativeEngineBridge_nativeGetVersion(JNIEnv* env, jclass) {
    return env->NewStringUTF("0.0.0");
}

JNIEXPORT jint JNICALL
Java_com_piano_sequencer_NativeEngineBridge_nativeStartAudio(JNIEnv* env, jclass) {
    OboeOutput* inst = OboeOutput::getInstance();
    if (inst == nullptr) {
        return -1;
    }
    return static_cast<jint>(inst->start());
}

JNIEXPORT jint JNICALL
Java_com_piano_sequencer_NativeEngineBridge_nativeStopAudio(JNIEnv* env, jclass) {
    OboeOutput* inst = OboeOutput::getInstance();
    if (inst == nullptr) {
        return -1;
    }
    return static_cast<jint>(inst->stop());
}

JNIEXPORT jboolean JNICALL
Java_com_piano_sequencer_NativeEngineBridge_nativeStartAudioRecording(JNIEnv*, jclass, jint fd) {
    NativeEngine* engine = NativeEngine::getInstance();
    return engine && engine->startAudioRecording(fd);
}

JNIEXPORT jboolean JNICALL
Java_com_piano_sequencer_NativeEngineBridge_nativeStopAudioRecording(JNIEnv*, jclass) {
    NativeEngine* engine = NativeEngine::getInstance();
    return engine && engine->stopAudioRecording();
}

JNIEXPORT jboolean JNICALL
Java_com_piano_sequencer_NativeEngineBridge_nativeIsAudioRecording(JNIEnv*, jclass) {
    NativeEngine* engine = NativeEngine::getInstance();
    return engine && engine->isAudioRecording();
}

JNIEXPORT jint JNICALL
Java_com_piano_sequencer_NativeEngineBridge_nativeGetAudioRecordingState(JNIEnv*, jclass) {
    NativeEngine* engine = NativeEngine::getInstance();
    return engine ? static_cast<jint>(engine->audioRecordingState()) : 0;
}

JNIEXPORT jboolean JNICALL
Java_com_piano_sequencer_NativeEngineBridge_nativeIsAudioPlaying(JNIEnv* env, jclass) {
    OboeOutput* inst = OboeOutput::getInstance();
    if (inst == nullptr) {
        return false;
    }
    oboe::StreamState state = inst->getState();
    // Only "Started" counts as playing — an open-but-not-started stream must
    // not be reported as playing (matches NativeEngine::isAudioPlaying).
    return state == oboe::StreamState::Started;
}

JNIEXPORT jint JNICALL
Java_com_piano_sequencer_NativeEngineBridge_nativeGetAudioState(JNIEnv* env, jclass) {
    OboeOutput* inst = OboeOutput::getInstance();
    return inst ? static_cast<jint>(inst->getState()) : -1;
}

JNIEXPORT jint JNICALL
Java_com_piano_sequencer_NativeEngineBridge_nativeGetActualAudioState(JNIEnv*, jclass) {
    OboeOutput* inst = OboeOutput::getInstance();
    return inst ? static_cast<jint>(inst->getActualState()) : -1;
}

JNIEXPORT jboolean JNICALL
Java_com_piano_sequencer_NativeEngineBridge_nativeIsEngineInitialized(JNIEnv* env, jclass) {
    NativeEngine* inst = NativeEngine::getInstance();
    if (inst == nullptr) {
        return false;
    }
    return inst->isEngineInitialized();
}

JNIEXPORT jint JNICALL
Java_com_piano_sequencer_NativeEngineBridge_nativeGetUnderrunCount(JNIEnv* env, jclass) {
    OboeOutput* inst = OboeOutput::getInstance();
    if (inst == nullptr) {
        return 0;
    }
    return static_cast<jint>(inst->getUnderrunCount());
}

JNIEXPORT jint JNICALL
Java_com_piano_sequencer_NativeEngineBridge_nativeGetAudioStreamError(JNIEnv*, jclass) {
    NativeEngine* inst = NativeEngine::getInstance();
    return inst ? static_cast<jint>(inst->getAudioStreamError()) : 0;
}

JNIEXPORT jboolean JNICALL
Java_com_piano_sequencer_NativeEngineBridge_nativeInitEngine(JNIEnv* env, jclass, jint sampleRate, jint bufferSize) {
    NativeEngine* inst = NativeEngine::getInstance();
    if (inst == nullptr) {
        return false;
    }
    return inst->init(static_cast<int>(sampleRate), static_cast<int>(bufferSize));
}

JNIEXPORT jint JNICALL
Java_com_piano_sequencer_NativeEngineBridge_nativeLoadSoundFont(JNIEnv* env, jclass, jstring filePath) {
    NativeEngine* inst = NativeEngine::getInstance();
    if (inst == nullptr) {
        return -1;
    }
    const char* path = env->GetStringUTFChars(filePath, nullptr);
    jint result = -1;
    if (path != nullptr) {
        result = inst->loadSoundFont(path);
        env->ReleaseStringUTFChars(filePath, path);
    }
    return result;
}

JNIEXPORT jboolean JNICALL
Java_com_piano_sequencer_NativeEngineBridge_nativeUnloadSoundFont(JNIEnv* /*env*/, jclass, jint sfId) {
    NativeEngine* inst = NativeEngine::getInstance();
    if (inst == nullptr) {
        return false;
    }
    return static_cast<jboolean>(inst->unloadSoundFont(static_cast<int>(sfId)));
}

JNIEXPORT void JNICALL
Java_com_piano_sequencer_NativeEngineBridge_nativeNoteOn(JNIEnv* env, jclass, jint channel, jint note, jint velocity) {
    NativeEngine* inst = NativeEngine::getInstance();
    if (inst) {
        inst->noteOn(static_cast<int>(channel), static_cast<int>(note), static_cast<int>(velocity));
    }
}

JNIEXPORT void JNICALL
Java_com_piano_sequencer_NativeEngineBridge_nativeNoteOff(JNIEnv* env, jclass, jint channel, jint note) {
    NativeEngine* inst = NativeEngine::getInstance();
    if (inst) {
        inst->noteOff(static_cast<int>(channel), static_cast<int>(note));
    }
}

JNIEXPORT void JNICALL
Java_com_piano_sequencer_NativeEngineBridge_nativePanic(JNIEnv* env, jclass) {
    NativeEngine* inst = NativeEngine::getInstance();
    if (inst) {
        inst->panic();
    }
}

JNIEXPORT void JNICALL
Java_com_piano_sequencer_NativeEngineBridge_nativeSetMasterGain(JNIEnv* env, jclass, jfloat gain) {
    NativeEngine* inst = NativeEngine::getInstance();
    if (inst) {
        inst->setMasterGain(static_cast<float>(gain));
    }
}

extern "C" JNIEXPORT void JNICALL
Java_com_piano_sequencer_NativeEngineBridge_nativeSetAudioDuck(JNIEnv*, jclass, jboolean ducked) {
    auto* inst = NativeEngine::getInstance();
    if (inst) inst->setAudioDuck(ducked == JNI_TRUE);
}

JNIEXPORT void JNICALL
Java_com_piano_sequencer_NativeEngineBridge_nativeSetPolyphony(JNIEnv* env, jclass, jint polyphony) {
    NativeEngine* inst = NativeEngine::getInstance();
    if (inst) inst->setPolyphony(static_cast<int>(polyphony));
}

JNIEXPORT jint JNICALL
Java_com_piano_sequencer_NativeEngineBridge_nativeGetPolyphony(JNIEnv* env, jclass) {
    NativeEngine* inst = NativeEngine::getInstance();
    if (inst) return static_cast<jint>(inst->getPolyphony());
    return 0;
}

JNIEXPORT jfloat JNICALL
Java_com_piano_sequencer_NativeEngineBridge_nativeGetMasterGain(JNIEnv* env, jclass) {
    NativeEngine* inst = NativeEngine::getInstance();
    if (inst) return static_cast<jfloat>(inst->getMasterGain());
    return 0.0f;
}

// ── Reverb / Chorus / Interpolation (Fix #10-12) ──
// All enqueue to the lock-free command queue; applied by the audio thread.

JNIEXPORT void JNICALL
Java_com_piano_sequencer_NativeEngineBridge_nativeSetReverb(JNIEnv* env, jclass, jboolean on) {
    NativeEngine* inst = NativeEngine::getInstance();
    if (inst) inst->setReverb(on);
}

JNIEXPORT void JNICALL
Java_com_piano_sequencer_NativeEngineBridge_nativeSetChorus(JNIEnv* env, jclass, jboolean on) {
    NativeEngine* inst = NativeEngine::getInstance();
    if (inst) inst->setChorus(on);
}

JNIEXPORT void JNICALL
Java_com_piano_sequencer_NativeEngineBridge_nativeSetInterps(JNIEnv* env, jclass, jint method) {
    NativeEngine* inst = NativeEngine::getInstance();
    if (inst) inst->setInterps(static_cast<int>(method));
}

JNIEXPORT jint JNICALL
Java_com_piano_sequencer_NativeEngineBridge_nativeGetReverb(JNIEnv* env, jclass) {
    NativeEngine* inst = NativeEngine::getInstance();
    if (inst) return static_cast<jint>(inst->getReverb());
    return 0;
}

JNIEXPORT jint JNICALL
Java_com_piano_sequencer_NativeEngineBridge_nativeGetChorus(JNIEnv* env, jclass) {
    NativeEngine* inst = NativeEngine::getInstance();
    if (inst) return static_cast<jint>(inst->getChorus());
    return 0;
}

JNIEXPORT jint JNICALL
Java_com_piano_sequencer_NativeEngineBridge_nativeGetInterps(JNIEnv* env, jclass) {
    NativeEngine* inst = NativeEngine::getInstance();
    if (inst) return static_cast<jint>(inst->getInterps());
    return 4;
}

// ── Sample-rate coordination (Fix #3) ──
// nativeGetSampleRate returns the ACTUAL Oboe stream rate (the device rate),
// so Kotlin can pass it to nativeInitEngine / nativeUpdateSampleRate instead
// of the hardcoded 48000.

JNIEXPORT jint JNICALL
Java_com_piano_sequencer_NativeEngineBridge_nativeGetSampleRate(JNIEnv* env, jclass) {
    OboeOutput* inst = OboeOutput::getInstance();
    if (inst) return static_cast<jint>(inst->getSampleRate());
    return 48000;
}

JNIEXPORT void JNICALL
Java_com_piano_sequencer_NativeEngineBridge_nativeUpdateSampleRate(JNIEnv* env, jclass, jint sampleRate) {
    NativeEngine* inst = NativeEngine::getInstance();
    if (inst) inst->updateSampleRate(static_cast<int>(sampleRate));
}

// ── Oboe buffer size control (Fix #4) ──

JNIEXPORT void JNICALL
Java_com_piano_sequencer_NativeEngineBridge_nativeSetAutoTune(JNIEnv* env, jclass, jboolean autoTune) {
    NativeEngine* inst = NativeEngine::getInstance();
    if (inst) inst->setAutoTune(autoTune);
}

JNIEXPORT jboolean JNICALL
Java_com_piano_sequencer_NativeEngineBridge_nativeIsAutoTune(JNIEnv* env, jclass) {
    NativeEngine* inst = NativeEngine::getInstance();
    if (inst) return inst->isAutoTune();
    return true;
}

JNIEXPORT jint JNICALL
Java_com_piano_sequencer_NativeEngineBridge_nativeSetBufferSizeInFrames(JNIEnv* env, jclass, jint frames) {
    NativeEngine* inst = NativeEngine::getInstance();
    if (inst) return static_cast<jint>(inst->setBufferSizeInFrames(static_cast<int>(frames)));
    return -1;
}

// ── Diagnostics (Part A) ──
// All worker-thread reads of atomics / benign ints. Never called from the
// audio callback.

JNIEXPORT jint JNICALL
Java_com_piano_sequencer_NativeEngineBridge_nativeGetActiveVoices(JNIEnv* env, jclass) {
    NativeEngine* inst = NativeEngine::getInstance();
    if (inst) return static_cast<jint>(inst->getActiveVoices());
    return 0;
}

JNIEXPORT jint JNICALL
Java_com_piano_sequencer_NativeEngineBridge_nativeGetActiveChannelMask(JNIEnv*, jclass) {
    auto* inst = NativeEngine::getInstance();
    return inst ? static_cast<jint>(inst->getActiveChannelMask()) : 0;
}

JNIEXPORT jint JNICALL
Java_com_piano_sequencer_NativeEngineBridge_nativeGetChannelActivityMask(JNIEnv*, jclass) {
    auto* inst = NativeEngine::getInstance();
    return inst ? static_cast<jint>(inst->getChannelActivityMask()) : 0;
}

JNIEXPORT jlong JNICALL
Java_com_piano_sequencer_NativeEngineBridge_nativeGetProcessedFrames(JNIEnv* env, jclass) {
    NativeEngine* inst = NativeEngine::getInstance();
    if (inst) return inst->getProcessedFrames();
    return 0;
}

JNIEXPORT jlong JNICALL
Java_com_piano_sequencer_NativeEngineBridge_nativeGetCallbackCount(JNIEnv* env, jclass) {
    NativeEngine* inst = NativeEngine::getInstance();
    if (inst) return inst->getCallbackCount();
    return 0;
}

JNIEXPORT jint JNICALL
Java_com_piano_sequencer_NativeEngineBridge_nativeGetMidiQueueDrops(JNIEnv* env, jclass) {
    NativeEngine* inst = NativeEngine::getInstance();
    if (inst) return static_cast<jint>(inst->getMidiQueueDrops());
    return 0;
}

JNIEXPORT jint JNICALL
Java_com_piano_sequencer_NativeEngineBridge_nativeGetSynthCmdQueueDrops(JNIEnv* env, jclass) {
    NativeEngine* inst = NativeEngine::getInstance();
    if (inst) return static_cast<jint>(inst->getSynthCmdQueueDrops());
    return 0;
}

JNIEXPORT jint JNICALL
Java_com_piano_sequencer_NativeEngineBridge_nativeGetMidiQueueDepth(JNIEnv* env, jclass) {
    NativeEngine* inst = NativeEngine::getInstance();
    if (inst) return static_cast<jint>(inst->getMidiQueueDepth());
    return 0;
}

JNIEXPORT jint JNICALL
Java_com_piano_sequencer_NativeEngineBridge_nativeGetLiveMidiQueueDepth(JNIEnv* env, jclass) {
    NativeEngine* inst = NativeEngine::getInstance();
    if (inst) return static_cast<jint>(inst->getLiveMidiQueueDepth());
    return 0;
}

// [perf]: number of clips currently in the clip scheduler (1 Hz line).
JNIEXPORT jint JNICALL
Java_com_piano_sequencer_NativeEngineBridge_nativeGetActiveClipCount(JNIEnv* env, jclass) {
    NativeEngine* inst = NativeEngine::getInstance();
    if (inst) return static_cast<jint>(inst->getActiveClipCount());
    return 0;
}

// [perf]: duration (ms) of the most recent SF2 load (one-time dump).
JNIEXPORT jlong JNICALL
Java_com_piano_sequencer_NativeEngineBridge_nativeGetSf2LoadMs(JNIEnv* env, jclass) {
    NativeEngine* inst = NativeEngine::getInstance();
    if (inst) return inst->getSf2LoadMs();
    return 0;
}

JNIEXPORT jint JNICALL
Java_com_piano_sequencer_NativeEngineBridge_nativeGetBufferSizeInFrames(JNIEnv* env, jclass) {
    NativeEngine* inst = NativeEngine::getInstance();
    if (inst) return static_cast<jint>(inst->getBufferSizeInFrames());
    return 0;
}

JNIEXPORT jint JNICALL
Java_com_piano_sequencer_NativeEngineBridge_nativeGetBufferCapacityInFrames(JNIEnv* env, jclass) {
    NativeEngine* inst = NativeEngine::getInstance();
    if (inst) return static_cast<jint>(inst->getBufferCapacityInFrames());
    return 0;
}

JNIEXPORT jint JNICALL
Java_com_piano_sequencer_NativeEngineBridge_nativeGetMaxSynthFrames(JNIEnv* env, jclass) {
    NativeEngine* inst = NativeEngine::getInstance();
    return inst && inst->isEngineInitialized() ? static_cast<jint>(inst->getMaxSynthFrames()) : 0;
}

JNIEXPORT jint JNICALL
Java_com_piano_sequencer_NativeEngineBridge_nativeGetEngineSampleRate(JNIEnv* env, jclass) {
    NativeEngine* inst = NativeEngine::getInstance();
    return inst && inst->isEngineInitialized() ? static_cast<jint>(inst->getEngineSampleRate()) : 0;
}

JNIEXPORT jint JNICALL
Java_com_piano_sequencer_NativeEngineBridge_nativeGetDeviceId(JNIEnv* env, jclass) {
    NativeEngine* inst = NativeEngine::getInstance();
    return inst ? static_cast<jint>(inst->getDeviceId()) : -1;
}

JNIEXPORT jint JNICALL
Java_com_piano_sequencer_NativeEngineBridge_nativeGetLatencyMillis(JNIEnv* env, jclass) {
    NativeEngine* inst = NativeEngine::getInstance();
    if (inst) return static_cast<jint>(inst->getLatencyMillis());
    return 0;
}

JNIEXPORT jint JNICALL
Java_com_piano_sequencer_NativeEngineBridge_nativeGetSharingMode(JNIEnv* env, jclass) {
    NativeEngine* inst = NativeEngine::getInstance();
    if (inst) return static_cast<jint>(inst->getSharingMode());
    return 1;
}

JNIEXPORT jint JNICALL
Java_com_piano_sequencer_NativeEngineBridge_nativeGetPerformanceMode(JNIEnv* env, jclass) {
    NativeEngine* inst = NativeEngine::getInstance();
    if (inst) return static_cast<jint>(inst->getPerformanceMode());
    return 0;
}

// [perf]: frames per Oboe burst (one-time dump; buffer = N×burst).
JNIEXPORT jint JNICALL
Java_com_piano_sequencer_NativeEngineBridge_nativeGetFramesPerBurst(JNIEnv* env, jclass) {
    NativeEngine* inst = NativeEngine::getInstance();
    if (inst) return static_cast<jint>(inst->getFramesPerBurst());
    return 0;
}

JNIEXPORT jstring JNICALL
Java_com_piano_sequencer_NativeEngineBridge_nativeGetStreamDiagnostics(JNIEnv* env, jclass) {
    OboeOutput* output = OboeOutput::getInstance();
    const std::string snapshot = (output ? output->getStreamDiagnostics() + " " + output->updateCpuAffinityDiagnostics() : "unavailable")
        + " " + piano::audio::AudioCpuPolicy::instance().diagnostics();
    return env->NewStringUTF(snapshot.c_str());
}

JNIEXPORT void JNICALL
Java_com_piano_sequencer_NativeEngineBridge_nativeUnloadSoundFonts(JNIEnv* env, jclass) {
    NativeEngine* inst = NativeEngine::getInstance();
    if (inst) inst->unloadSoundFonts();
}

JNIEXPORT jint JNICALL
Java_com_piano_sequencer_NativeEngineBridge_nativeGetSoundFontCount(JNIEnv* env, jclass) {
    NativeEngine* inst = NativeEngine::getInstance();
    if (inst) return static_cast<jint>(inst->getSoundFontCount());
    return 0;
}

JNIEXPORT jlong JNICALL
Java_com_piano_sequencer_NativeEngineBridge_nativeGetWorkerGateHeldMicros(JNIEnv*, jclass) {
    NativeEngine* inst = NativeEngine::getInstance();
    return inst ? static_cast<jlong>(inst->getWorkerGateHeldMicros()) : 0;
}

JNIEXPORT jlong JNICALL
Java_com_piano_sequencer_NativeEngineBridge_nativeGetGatedCallbackCount(JNIEnv*, jclass) {
    NativeEngine* inst = NativeEngine::getInstance();
    return inst ? static_cast<jlong>(inst->getGatedCallbackCount()) : 0;
}

JNIEXPORT jlongArray JNICALL
Java_com_piano_sequencer_NativeEngineBridge_nativeTakeCallbackTiming(JNIEnv* env, jclass) {
    uint32_t values[23]{};
    if (NativeEngine* inst = NativeEngine::getInstance()) inst->takeCallbackTiming(values);
    jlong packed[23];
    for (int i = 0; i < 23; ++i) packed[i] = values[i];
    jlongArray result = env->NewLongArray(23);
    if (result) env->SetLongArrayRegion(result, 0, 23, packed);
    return result;
}

JNIEXPORT jstring JNICALL
Java_com_piano_sequencer_NativeEngineBridge_nativeGetSoundFontPath(JNIEnv* env, jclass) {
    NativeEngine* inst = NativeEngine::getInstance();
    if (inst == nullptr) return env->NewStringUTF("");
    std::string path = inst->getSoundFontPath();
    jstring result = env->NewStringUTF(path.c_str());
    if (env->ExceptionCheck()) {
        env->ExceptionClear();
        return env->NewStringUTF("");
    }
    return result;
}

// JSON-escape a string for embedding in a JSON string literal (forward
// declaration — defined below; used by nativeGetLoadedSoundFonts).
static std::string jsonEscape(const std::string& s);

// Returns JSON array: [{"id":1,"path":"..."}, ...] of all loaded SoundFonts.
// Empty array "[]" if no SoundFont is loaded.
JNIEXPORT jstring JNICALL
Java_com_piano_sequencer_NativeEngineBridge_nativeGetLoadedSoundFonts(JNIEnv* env, jclass) {
    NativeEngine* inst = NativeEngine::getInstance();
    if (inst == nullptr) return env->NewStringUTF("[]");
    auto fonts = inst->getLoadedSoundFonts();
    std::string json = "[";
    for (size_t i = 0; i < fonts.size(); i++) {
        if (i > 0) json += ",";
        json += "{\"id\":";
        json += std::to_string(fonts[i].id);
        json += ",\"path\":\"";
        json += jsonEscape(fonts[i].path);
        json += "\"}";
    }
    json += "]";
    return env->NewStringUTF(json.c_str());
}

// JSON-escape a string for embedding in a JSON string literal
static std::string jsonEscape(const std::string& s) {
    std::string out;
    out.reserve(s.size() + 8);
    for (unsigned char c : s) {
        switch (c) {
            case '"':  out += "\\\""; break;
            case '\\': out += "\\\\"; break;
            case '\b': out += "\\b"; break;
            case '\f': out += "\\f"; break;
            case '\n': out += "\\n"; break;
            case '\r': out += "\\r"; break;
            case '\t': out += "\\t"; break;
            default:
                if (c < 0x20) {
                    char buf[8];
                    snprintf(buf, sizeof(buf), "\\u%04x", c);
                    out += buf;
                } else {
                    out += static_cast<char>(c);
                }
        }
    }
    return out;
}

// Returns JSON array: [{"name":"...","bank":0,"program":0}, ...]
// Empty array "[]" if no SoundFont is loaded.
JNIEXPORT jstring JNICALL
Java_com_piano_sequencer_NativeEngineBridge_nativeGetInstruments(JNIEnv* env, jclass) {
    NativeEngine* inst = NativeEngine::getInstance();
    if (inst == nullptr) return env->NewStringUTF("[]");
    std::vector<InstrumentInfo> instruments = inst->getInstruments();
    std::string json = "[";
    for (size_t i = 0; i < instruments.size(); i++) {
        if (i > 0) json += ",";
        json += "{\"name\":\"";
        json += jsonEscape(instruments[i].name);
        json += "\",\"bank\":";
        json += std::to_string(instruments[i].bank);
        json += ",\"program\":";
        json += std::to_string(instruments[i].program);
        json += "}";
    }
    json += "]";
    jstring result = env->NewStringUTF(json.c_str());
    if (env->ExceptionCheck()) {
        env->ExceptionClear();
        return env->NewStringUTF("[]");
    }
    return result;
}

// Returns true if the program was applied, false if not (no engine, invalid channel).
JNIEXPORT jboolean JNICALL
Java_com_piano_sequencer_NativeEngineBridge_nativeSetChannelProgram(
    JNIEnv* env, jclass, jint channel, jint bank, jint program) {
    NativeEngine* inst = NativeEngine::getInstance();
    if (inst == nullptr) return JNI_FALSE;
    return inst->setChannelProgram(static_cast<int>(channel),
                                   static_cast<int>(bank),
                                   static_cast<int>(program)) ? JNI_TRUE : JNI_FALSE;
}

// Returns (bank << 8) | program, or -1 if unavailable.
JNIEXPORT jint JNICALL
Java_com_piano_sequencer_NativeEngineBridge_nativeGetChannelProgram(
    JNIEnv* env, jclass, jint channel) {
    NativeEngine* inst = NativeEngine::getInstance();
    if (inst == nullptr) return -1;
    int bank = 0, program = 0;
    if (!inst->getChannelProgram(static_cast<int>(channel), bank, program)) {
        return -1;
    }
    return static_cast<jint>((bank << 8) | program);
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_piano_sequencer_NativeEngineBridge_nativeSetChannelVolume(JNIEnv*, jclass, jint channel, jint value) {
    auto* inst = NativeEngine::getInstance();
    return inst && inst->setChannelVolume(channel, value) ? JNI_TRUE : JNI_FALSE;
}

extern "C" JNIEXPORT jint JNICALL
Java_com_piano_sequencer_NativeEngineBridge_nativeGetChannelVolume(JNIEnv*, jclass, jint channel) {
    auto* inst = NativeEngine::getInstance();
    return inst ? inst->getChannelVolume(channel) : 100;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_piano_sequencer_NativeEngineBridge_nativeSetChannelRelease(JNIEnv*, jclass, jint channel, jfloat value) {
    auto* inst = NativeEngine::getInstance();
    return inst && inst->setChannelRelease(channel, value) ? JNI_TRUE : JNI_FALSE;
}
extern "C" JNIEXPORT jfloat JNICALL
Java_com_piano_sequencer_NativeEngineBridge_nativeGetChannelRelease(JNIEnv*, jclass, jint channel) {
    auto* inst = NativeEngine::getInstance();
    return inst ? inst->getChannelRelease(channel) : 0.0f;
}

// Per-channel vibrato: enabled + rate (Hz) + depth (cents) + delay (ms).
// Validated server-side (see FluidSynthEngine::setChannelVibrato):
// channel 0..127, rate finite 0.5..12, depth finite 0..100, delay finite 0..2000.
extern "C" JNIEXPORT jboolean JNICALL
Java_com_piano_sequencer_NativeEngineBridge_nativeSetChannelVibrato(
    JNIEnv*, jclass, jint channel, jboolean enabled, jfloat rateHz, jfloat depthCents, jfloat delayMs) {
    auto* inst = NativeEngine::getInstance();
    return inst && inst->setChannelVibrato(channel, enabled != JNI_FALSE, rateHz, depthCents, delayMs) ? JNI_TRUE : JNI_FALSE;
}

// Returns [rateHz, depthCents, delayMs, enabled?1:0] for the channel, or
// nullptr when the engine is absent or the channel is out of range.
extern "C" JNIEXPORT jfloatArray JNICALL
Java_com_piano_sequencer_NativeEngineBridge_nativeGetChannelVibrato(
    JNIEnv* env, jclass, jint channel) {
    auto* inst = NativeEngine::getInstance();
    if (!inst) return nullptr;
    bool enabled = false;
    float rateHz = 0.0f, depthCents = 0.0f, delayMs = 0.0f;
    if (!inst->getChannelVibrato(channel, enabled, rateHz, depthCents, delayMs)) return nullptr;
    jfloat values[4] = {rateHz, depthCents, delayMs, enabled ? 1.0f : 0.0f};
    jfloatArray out = env->NewFloatArray(4);
    if (out) env->SetFloatArrayRegion(out, 0, 4, values);
    return out;
}

JNIEXPORT void JNICALL
Java_com_piano_sequencer_NativeEngineBridge_nativeSendMidiMessage(
    JNIEnv* env, jclass, jint status, jint data1, jint data2) {
    NativeEngine* inst = NativeEngine::getInstance();
    if (inst == nullptr) return;
    inst->enqueueMidiMessage(
        static_cast<uint8_t>(status & 0xFF),
        static_cast<uint8_t>(data1 & 0xFF),
        static_cast<uint8_t>(data2 & 0xFF),
        0
    );
}

// Programmatic (non-keyboard) MIDI: same as nativeSendMidiMessage but with a
// caller-supplied timestamp. A non-zero timestamp marks the event as non-live,
// so FluidSynthEngine::processOneMidi neither sets nor clears the held-note
// bitmap. This is what chord strikes need: their note-off must still kill the
// synth voices (fluid_synth_noteoff) and then re-arm any keyboard note that is
// still held on the shared channel, instead of clearing the bitmap first and
// silencing the held note for good. See processOneMidi re-arm logic.
JNIEXPORT void JNICALL
Java_com_piano_sequencer_NativeEngineBridge_nativeSendMidiMessageTimed(
    JNIEnv* env, jclass, jint status, jint data1, jint data2, jlong timestamp) {
    NativeEngine* inst = NativeEngine::getInstance();
    if (inst == nullptr) return;
    inst->enqueueMidiMessage(
        static_cast<uint8_t>(status & 0xFF),
        static_cast<uint8_t>(data1 & 0xFF),
        static_cast<uint8_t>(data2 & 0xFF),
        static_cast<int64_t>(timestamp)
    );
}

// Transport control
JNIEXPORT void JNICALL
Java_com_piano_sequencer_NativeEngineBridge_nativeSetBPM(JNIEnv* env, jclass, jdouble bpm) {
    NativeEngine* inst = NativeEngine::getInstance();
    if (inst) {
        inst->setBPM(bpm);
    }
}

JNIEXPORT void JNICALL
Java_com_piano_sequencer_NativeEngineBridge_nativeSetTransportState(JNIEnv* env, jclass, jint state) {
    NativeEngine* inst = NativeEngine::getInstance();
    if (inst) {
        inst->setTransportState(static_cast<int>(state));
    }
}

JNIEXPORT jdouble JNICALL
Java_com_piano_sequencer_NativeEngineBridge_nativeGetCurrentTick(JNIEnv* env, jclass) {
    NativeEngine* inst = NativeEngine::getInstance();
    if (inst) return inst->getCurrentTick();
    return 0.0;
}

JNIEXPORT jlong JNICALL
Java_com_piano_sequencer_NativeEngineBridge_nativeGetFramePosition(JNIEnv* env, jclass) {
    NativeEngine* inst = NativeEngine::getInstance();
    if (inst) return inst->getFramePosition();
    return 0;
}

JNIEXPORT jdouble JNICALL
Java_com_piano_sequencer_NativeEngineBridge_nativeGetBPM(JNIEnv* env, jclass) {
    NativeEngine* inst = NativeEngine::getInstance();
    if (inst) return inst->getBPM();
    return 120.0;
}

JNIEXPORT jint JNICALL
Java_com_piano_sequencer_NativeEngineBridge_nativeGetPpq(JNIEnv* env, jclass) {
    NativeEngine* inst = NativeEngine::getInstance();
    if (inst) return static_cast<jint>(inst->getPpq());
    return 960;
}

// Project loading
JNIEXPORT void JNICALL
Java_com_piano_sequencer_NativeEngineBridge_nativeLoadProject(JNIEnv* env, jclass, jstring json) {
    NativeEngine* inst = NativeEngine::getInstance();
    if (inst == nullptr) return;
    const char* jStr = env->GetStringUTFChars(json, nullptr);
    if (jStr) {
        inst->loadProject(jStr);
        env->ReleaseStringUTFChars(json, jStr);
    }
}

// Scene management
JNIEXPORT void JNICALL
Java_com_piano_sequencer_NativeEngineBridge_nativeSwitchScene(JNIEnv* env, jclass, jint sceneId) {
    NativeEngine* inst = NativeEngine::getInstance();
    if (inst) {
        inst->switchScene(static_cast<int32_t>(sceneId));
    }
}

JNIEXPORT jint JNICALL
Java_com_piano_sequencer_NativeEngineBridge_nativeCurrentSceneId(JNIEnv* env, jclass) {
    NativeEngine* inst = NativeEngine::getInstance();
    if (inst) return static_cast<jint>(inst->currentSceneId());
    return 0;
}

JNIEXPORT jboolean JNICALL
Java_com_piano_sequencer_NativeEngineBridge_nativeHasSceneChanged(JNIEnv* env, jclass) {
    NativeEngine* inst = NativeEngine::getInstance();
    if (inst) return inst->hasSceneChanged();
    return false;
}

JNIEXPORT void JNICALL
Java_com_piano_sequencer_NativeEngineBridge_nativeAcknowledgeSceneChange(JNIEnv* env, jclass) {
    NativeEngine* inst = NativeEngine::getInstance();
    if (inst) {
        inst->acknowledgeSceneChange();
    }
}

// Mixer controls
JNIEXPORT void JNICALL
Java_com_piano_sequencer_NativeEngineBridge_nativeSetTrackVolume(
    JNIEnv* env, jclass, jint trackId, jfloat volume) {
    NativeEngine* inst = NativeEngine::getInstance();
    if (inst) {
        inst->setTrackVolume(static_cast<int>(trackId), static_cast<float>(volume));
    }
}

JNIEXPORT void JNICALL
Java_com_piano_sequencer_NativeEngineBridge_nativeSetTrackPan(
    JNIEnv* env, jclass, jint trackId, jfloat pan) {
    NativeEngine* inst = NativeEngine::getInstance();
    if (inst) {
        inst->setTrackPan(static_cast<int>(trackId), static_cast<float>(pan));
    }
}

JNIEXPORT void JNICALL
Java_com_piano_sequencer_NativeEngineBridge_nativeSetTrackMute(
    JNIEnv* env, jclass, jint trackId, jboolean mute) {
    NativeEngine* inst = NativeEngine::getInstance();
    if (inst) {
        inst->setTrackMute(static_cast<int>(trackId), mute != 0);
    }
}

JNIEXPORT void JNICALL
Java_com_piano_sequencer_NativeEngineBridge_nativeSetTrackSolo(
    JNIEnv* env, jclass, jint trackId, jboolean solo) {
    NativeEngine* inst = NativeEngine::getInstance();
    if (inst) {
        inst->setTrackSolo(static_cast<int>(trackId), solo != 0);
    }
}

JNIEXPORT jfloat JNICALL
Java_com_piano_sequencer_NativeEngineBridge_nativeGetTrackPeakMeter(
    JNIEnv* env, jclass, jint trackId) {
    NativeEngine* inst = NativeEngine::getInstance();
    if (inst) return static_cast<jfloat>(inst->getTrackPeakMeter(static_cast<int>(trackId)));
    return 0.0f;
}

// ── Audio mixer (master → group → instrument) ──
// All setters are atomic; callable from UI/worker threads (JNI itself must
// not run on the audio thread — it never does from Kotlin).
JNIEXPORT void JNICALL
Java_com_piano_sequencer_NativeEngineBridge_nativeSetMixerMasterLevel(
    JNIEnv*, jclass, jfloat level) {
    NativeEngine* inst = NativeEngine::getInstance();
    if (inst) inst->setMixerMasterLevel(static_cast<float>(level));
}

JNIEXPORT jfloat JNICALL
Java_com_piano_sequencer_NativeEngineBridge_nativeGetMixerMasterLevel(JNIEnv*, jclass) {
    NativeEngine* inst = NativeEngine::getInstance();
    if (inst) return static_cast<jfloat>(inst->getMixerMasterLevel());
    return 1.0f;
}

JNIEXPORT void JNICALL
Java_com_piano_sequencer_NativeEngineBridge_nativeSetMixerMasterMute(
    JNIEnv*, jclass, jboolean mute) {
    NativeEngine* inst = NativeEngine::getInstance();
    if (inst) inst->setMixerMasterMute(mute != 0);
}

JNIEXPORT jboolean JNICALL
Java_com_piano_sequencer_NativeEngineBridge_nativeIsMixerMasterMuted(JNIEnv*, jclass) {
    NativeEngine* inst = NativeEngine::getInstance();
    if (inst) return inst->isMixerMasterMuted() ? JNI_TRUE : JNI_FALSE;
    return JNI_FALSE;
}

JNIEXPORT void JNICALL
Java_com_piano_sequencer_NativeEngineBridge_nativeSetMixerInstrumentLevel(
    JNIEnv*, jclass, jint channel, jfloat level) {
    NativeEngine* inst = NativeEngine::getInstance();
    if (inst) inst->setMixerInstrumentLevel(static_cast<int>(channel),
                                            static_cast<float>(level));
}

JNIEXPORT jfloat JNICALL
Java_com_piano_sequencer_NativeEngineBridge_nativeGetMixerInstrumentLevel(
    JNIEnv*, jclass, jint channel) {
    NativeEngine* inst = NativeEngine::getInstance();
    if (inst) return static_cast<jfloat>(inst->getMixerInstrumentLevel(static_cast<int>(channel)));
    return 1.0f;
}

JNIEXPORT void JNICALL
Java_com_piano_sequencer_NativeEngineBridge_nativeSetMixerInstrumentMute(
    JNIEnv*, jclass, jint channel, jboolean mute) {
    NativeEngine* inst = NativeEngine::getInstance();
    if (inst) inst->setMixerInstrumentMute(static_cast<int>(channel), mute != 0);
}

JNIEXPORT jboolean JNICALL
Java_com_piano_sequencer_NativeEngineBridge_nativeIsMixerInstrumentMuted(
    JNIEnv*, jclass, jint channel) {
    NativeEngine* inst = NativeEngine::getInstance();
    if (inst) return inst->isMixerInstrumentMuted(static_cast<int>(channel)) ? JNI_TRUE : JNI_FALSE;
    return JNI_FALSE;
}

JNIEXPORT void JNICALL
Java_com_piano_sequencer_NativeEngineBridge_nativeSetMixerGroupLevel(
    JNIEnv*, jclass, jint group, jfloat level) {
    NativeEngine* inst = NativeEngine::getInstance();
    if (inst) inst->setMixerGroupLevel(static_cast<int>(group), static_cast<float>(level));
}

JNIEXPORT jfloat JNICALL
Java_com_piano_sequencer_NativeEngineBridge_nativeGetMixerGroupLevel(
    JNIEnv*, jclass, jint group) {
    NativeEngine* inst = NativeEngine::getInstance();
    if (inst) return static_cast<jfloat>(inst->getMixerGroupLevel(static_cast<int>(group)));
    return 1.0f;
}

JNIEXPORT void JNICALL
Java_com_piano_sequencer_NativeEngineBridge_nativeSetMixerGroupMute(
    JNIEnv*, jclass, jint group, jboolean mute) {
    NativeEngine* inst = NativeEngine::getInstance();
    if (inst) inst->setMixerGroupMute(static_cast<int>(group), mute != 0);
}

JNIEXPORT jboolean JNICALL
Java_com_piano_sequencer_NativeEngineBridge_nativeIsMixerGroupMuted(
    JNIEnv*, jclass, jint group) {
    NativeEngine* inst = NativeEngine::getInstance();
    if (inst) return inst->isMixerGroupMuted(static_cast<int>(group)) ? JNI_TRUE : JNI_FALSE;
    return JNI_FALSE;
}

JNIEXPORT jboolean JNICALL
Java_com_piano_sequencer_NativeEngineBridge_nativeIsMixerBypassed(JNIEnv*, jclass) {
    NativeEngine* inst = NativeEngine::getInstance();
    if (inst) return inst->isMixerBypassed() ? JNI_TRUE : JNI_FALSE;
    return JNI_TRUE;
}

JNIEXPORT jfloat JNICALL
Java_com_piano_sequencer_NativeEngineBridge_nativeGetMixerGroupPeak(
    JNIEnv*, jclass, jint group) {
    NativeEngine* inst = NativeEngine::getInstance();
    if (inst) return static_cast<jfloat>(inst->getMixerGroupPeak(static_cast<int>(group)));
    return 0.0f;
}

JNIEXPORT jfloat JNICALL
Java_com_piano_sequencer_NativeEngineBridge_nativeGetMixerInstrumentPeak(
    JNIEnv*, jclass, jint channel) {
    NativeEngine* inst = NativeEngine::getInstance();
    if (inst) return static_cast<jfloat>(inst->getMixerInstrumentPeak(static_cast<int>(channel)));
    return 0.0f;
}

// Master bus controls
JNIEXPORT void JNICALL
Java_com_piano_sequencer_NativeEngineBridge_nativeSetMasterVolume(
    JNIEnv* env, jclass, jfloat volume) {
    NativeEngine* inst = NativeEngine::getInstance();
    if (inst) {
        inst->setMasterVolume(static_cast<float>(volume));
    }
}

JNIEXPORT jfloat JNICALL
Java_com_piano_sequencer_NativeEngineBridge_nativeGetMasterPeakMeter(
    JNIEnv* env, jclass) {
    NativeEngine* inst = NativeEngine::getInstance();
    if (inst) return static_cast<jfloat>(inst->getMasterPeakMeter());
    return 0.0f;
}

JNIEXPORT jlongArray JNICALL
Java_com_piano_sequencer_NativeEngineBridge_nativeGetMasterAudioMetrics(JNIEnv* env, jclass) {
    NativeEngine* inst = NativeEngine::getInstance();
    if (!inst || !inst->isEngineInitialized()) return nullptr;
    const jlong values[] = {static_cast<jlong>(inst->getMasterPeakMeter() * 1000000.0f),
        static_cast<jlong>(inst->getMasterBlockRms() * 1000000.0f),
        static_cast<jlong>(inst->getMasterPreLimiterClipSamples()),
        static_cast<jlong>(inst->getMasterNonFiniteSamples())};
    jlongArray result = env->NewLongArray(4);
    if (result) env->SetLongArrayRegion(result, 0, 4, values);
    return result;
}

JNIEXPORT jboolean JNICALL
Java_com_piano_sequencer_NativeEngineBridge_nativeResetMasterDiagnostics(JNIEnv*, jclass) {
    NativeEngine* inst = NativeEngine::getInstance();
    if (!inst || !inst->isEngineInitialized()) return JNI_FALSE;
    inst->resetMasterDiagnostics();
    return JNI_TRUE;
}

// ── Master effect chain (LSP) ──
// Worker-thread only (touches the LADSPA bundle / dlopen).
JNIEXPORT jint JNICALL
Java_com_piano_sequencer_NativeEngineBridge_nativeLoadMasterEffectBundle(
    JNIEnv* env, jclass, jstring soPath) {
    NativeEngine* inst = NativeEngine::getInstance();
    if (inst == nullptr) {
        return 0;
    }
    jint result = 0;
    if (soPath != nullptr) {
        const char* path = env->GetStringUTFChars(soPath, nullptr);
        if (path != nullptr) {
            result = inst->loadMasterEffectBundle(path);
            env->ReleaseStringUTFChars(soPath, path);
        }
    }
    return result;
}

JNIEXPORT jboolean JNICALL
Java_com_piano_sequencer_NativeEngineBridge_nativeIsMasterEffectChainAvailable(
    JNIEnv* env, jclass) {
    NativeEngine* inst = NativeEngine::getInstance();
    if (inst) return static_cast<jboolean>(inst->isMasterEffectChainAvailable());
    return JNI_FALSE;
}

JNIEXPORT jstring JNICALL
Java_com_piano_sequencer_NativeEngineBridge_nativeGetMasterEffectLoadError(
    JNIEnv* env, jclass) {
    NativeEngine* inst = NativeEngine::getInstance();
    const char* err = (inst != nullptr) ? inst->getMasterEffectLoadError() : "";
    if (err == nullptr) err = "";
    return env->NewStringUTF(err);
}

JNIEXPORT jint JNICALL
Java_com_piano_sequencer_NativeEngineBridge_nativeGetMasterEffectCount(
    JNIEnv* env, jclass) {
    NativeEngine* inst = NativeEngine::getInstance();
    if (inst) return static_cast<jint>(inst->getMasterEffectCount());
    return 0;
}

JNIEXPORT void JNICALL
Java_com_piano_sequencer_NativeEngineBridge_nativeSetMasterEffectEnabled(
    JNIEnv* env, jclass, jint slot, jboolean enabled) {
    NativeEngine* inst = NativeEngine::getInstance();
    if (inst) {
        inst->setMasterEffectEnabled(static_cast<int>(slot),
                                     static_cast<bool>(enabled));
    }
}

JNIEXPORT jboolean JNICALL
Java_com_piano_sequencer_NativeEngineBridge_nativeIsMasterEffectEnabled(
    JNIEnv* env, jclass, jint slot) {
    NativeEngine* inst = NativeEngine::getInstance();
    if (inst) return static_cast<jboolean>(inst->isMasterEffectEnabled(static_cast<int>(slot)));
    return JNI_FALSE;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_piano_sequencer_NativeEngineBridge_nativeIsMasterEffectAvailable(
        JNIEnv*, jclass, jint slot) {
    NativeEngine* inst = NativeEngine::getInstance();
    if (inst) return static_cast<jboolean>(inst->isMasterEffectAvailable(static_cast<int>(slot)));
    return JNI_FALSE;
}

JNIEXPORT jfloatArray JNICALL
Java_com_piano_sequencer_NativeEngineBridge_nativeGetMasterEffectMeterSnapshot(
        JNIEnv* env, jclass, jint slot) {
    NativeEngine* inst = NativeEngine::getInstance();
    const float absent = std::numeric_limits<float>::quiet_NaN();
    const auto values = inst ? inst->getMasterEffectMeterSnapshot(static_cast<int>(slot))
                             : std::array<float, 6>{absent, absent, absent, absent, absent, absent};
    jfloatArray out = env->NewFloatArray(6);
    if (out) env->SetFloatArrayRegion(out, 0, 6, values.data());
    return out;
}

JNIEXPORT void JNICALL Java_com_piano_sequencer_NativeEngineBridge_nativeSetSpectrumCaptureEnabled(JNIEnv*, jclass, jboolean enabled) {
    if (auto* inst = NativeEngine::getInstance()) inst->setSpectrumCaptureEnabled(enabled == JNI_TRUE);
}
JNIEXPORT jint JNICALL Java_com_piano_sequencer_NativeEngineBridge_nativeReadSpectrumCapture(JNIEnv* env, jclass, jfloatArray output, jint maxFrames) {
    if (!output || maxFrames <= 0 ||
        static_cast<uint32_t>(maxFrames) > piano::SpectrumCaptureRing<>::kCapacity ||
        env->GetArrayLength(output) < maxFrames * 2) return 0;
    auto* inst = NativeEngine::getInstance(); if (!inst) return 0;
    std::vector<float> samples(static_cast<size_t>(maxFrames) * 2);
    const uint32_t n = inst->readSpectrumCapture(samples.data(), static_cast<uint32_t>(maxFrames));
    env->SetFloatArrayRegion(output, 0, static_cast<jsize>(n * 2), samples.data());
    return static_cast<jint>(n);
}
JNIEXPORT jint JNICALL Java_com_piano_sequencer_NativeEngineBridge_nativeGetSpectrumCaptureDropped(JNIEnv*, jclass) {
    if (auto* inst = NativeEngine::getInstance()) return static_cast<jint>(inst->getSpectrumCaptureDropped());
    return 0;
}

JNIEXPORT void JNICALL
Java_com_piano_sequencer_NativeEngineBridge_nativeSetMasterEffectParameter(
    JNIEnv* env, jclass, jint slot, jint parameterId, jfloat value) {
    NativeEngine* inst = NativeEngine::getInstance();
    if (inst) {
        inst->setMasterEffectParameter(static_cast<int>(slot),
                                       static_cast<int>(parameterId),
                                       static_cast<float>(value));
    }
}

JNIEXPORT jfloat JNICALL
Java_com_piano_sequencer_NativeEngineBridge_nativeGetMasterEffectParameter(
    JNIEnv* env, jclass, jint slot, jint parameterId) {
    NativeEngine* inst = NativeEngine::getInstance();
    if (inst) return static_cast<jfloat>(inst->getMasterEffectParameter(
        static_cast<int>(slot), static_cast<int>(parameterId)));
    return 0.0f;
}

JNIEXPORT jstring JNICALL
Java_com_piano_sequencer_NativeEngineBridge_nativeGetMasterEffectStableId(
    JNIEnv* env, jclass, jint slot) {
    NativeEngine* inst = NativeEngine::getInstance();
    const char* id = (inst) ? inst->getMasterEffectStableId(static_cast<int>(slot)) : "";
    return env->NewStringUTF(id ? id : "");
}

JNIEXPORT jint JNICALL
Java_com_piano_sequencer_NativeEngineBridge_nativeGetMasterEffectParamCount(
    JNIEnv* env, jclass, jint slot) {
    NativeEngine* inst = NativeEngine::getInstance();
    if (inst) return static_cast<jint>(inst->getMasterEffectParamCount(static_cast<int>(slot)));
    return 0;
}

JNIEXPORT jfloatArray JNICALL
Java_com_piano_sequencer_NativeEngineBridge_nativeGetMasterEffectParamInfo(
    JNIEnv* env, jclass, jint slot, jint index) {
    NativeEngine* inst = NativeEngine::getInstance();
    if (inst == nullptr) return nullptr;
    uint32_t paramId = 0;
    float minValue = 0, maxValue = 0, defaultValue = 0;
    bool logarithmic = false, integer = false, toggled = false;
    if (!inst->getMasterEffectParamInfo(static_cast<int>(slot), static_cast<int>(index),
                                       paramId, minValue, maxValue, defaultValue,
                                       logarithmic, integer, toggled)) {
        return nullptr;
    }
    // [paramId, min, max, def, log, integer, toggled]
    jfloat info[7] = {
        static_cast<jfloat>(paramId),
        minValue, maxValue, defaultValue,
        logarithmic ? 1.0f : 0.0f,
        integer ? 1.0f : 0.0f,
        toggled ? 1.0f : 0.0f,
    };
    jfloatArray arr = env->NewFloatArray(7);
    if (arr != nullptr) env->SetFloatArrayRegion(arr, 0, 7, info);
    return arr;
}

JNIEXPORT jstring JNICALL
Java_com_piano_sequencer_NativeEngineBridge_nativeGetMasterEffectParamName(
    JNIEnv* env, jclass, jint slot, jint index) {
    NativeEngine* inst = NativeEngine::getInstance();
    const char* name = (inst) ? inst->getMasterEffectParamName(static_cast<int>(slot),
                                                              static_cast<int>(index)) : "";
    return env->NewStringUTF(name ? name : "");
}

JNIEXPORT jint JNICALL Java_com_piano_sequencer_NativeEngineBridge_nativeLoadInstrumentEffectBundle(JNIEnv* env,jclass,jstring path){auto* e=NativeEngine::getInstance();if(!e||!path)return 0;const char* p=env->GetStringUTFChars(path,nullptr);if(!p)return 0;int n=e->loadInstrumentEffectBundle(p);env->ReleaseStringUTFChars(path,p);return n;}
JNIEXPORT jboolean JNICALL Java_com_piano_sequencer_NativeEngineBridge_nativeSetInstrumentRackEnabled(JNIEnv*,jclass,jint c,jboolean b){auto* e=NativeEngine::getInstance();return e&&e->setInstrumentRackEnabled(c,b==JNI_TRUE)?JNI_TRUE:JNI_FALSE;}
JNIEXPORT jboolean JNICALL Java_com_piano_sequencer_NativeEngineBridge_nativeIsInstrumentRackEnabled(JNIEnv*,jclass,jint c){auto* e=NativeEngine::getInstance();return e&&e->isInstrumentRackEnabled(c)?JNI_TRUE:JNI_FALSE;}
static const char* instrumentId(JNIEnv* env,jstring value,std::string& storage){if(!value)return nullptr;const char* p=env->GetStringUTFChars(value,nullptr);if(!p)return nullptr;storage=p;env->ReleaseStringUTFChars(value,p);return storage.c_str();}
// "guitar.rig" is dispatched to the per-channel GuitarRigManager before the
// LSP instrument-slot table; everything else keeps the slot-id path.
#define PIANO_GUITAR_RIG(e,p) ((e)&&(p)&&std::strcmp((p),piano::guitar::kGuitarRigStableId)==0)
JNIEXPORT jboolean JNICALL Java_com_piano_sequencer_NativeEngineBridge_nativeSetInstrumentEffectEnabled(JNIEnv* env,jclass,jint c,jstring id,jboolean b){auto* e=NativeEngine::getInstance();std::string s;auto p=instrumentId(env,id,s);if(PIANO_GUITAR_RIG(e,p))return e->setGuitarRigEnabled(c,b==JNI_TRUE)?JNI_TRUE:JNI_FALSE;return e&&p&&e->setInstrumentEffectEnabled(c,p,b==JNI_TRUE)?JNI_TRUE:JNI_FALSE;}
JNIEXPORT jboolean JNICALL Java_com_piano_sequencer_NativeEngineBridge_nativeIsInstrumentEffectEnabled(JNIEnv* env,jclass,jint c,jstring id){auto* e=NativeEngine::getInstance();std::string s;auto p=instrumentId(env,id,s);if(PIANO_GUITAR_RIG(e,p))return e->isGuitarRigEnabled(c)?JNI_TRUE:JNI_FALSE;return e&&p&&e->isInstrumentEffectEnabled(c,p)?JNI_TRUE:JNI_FALSE;}
JNIEXPORT jboolean JNICALL Java_com_piano_sequencer_NativeEngineBridge_nativeIsInstrumentEffectAvailable(JNIEnv* env,jclass,jint c,jstring id){auto* e=NativeEngine::getInstance();std::string s;auto p=instrumentId(env,id,s);if(PIANO_GUITAR_RIG(e,p))return e->isGuitarRigAvailable(c)?JNI_TRUE:JNI_FALSE;return e&&p&&e->isInstrumentEffectAvailable(c,p)?JNI_TRUE:JNI_FALSE;}
JNIEXPORT jboolean JNICALL Java_com_piano_sequencer_NativeEngineBridge_nativeSetInstrumentEffectParameter(JNIEnv* env,jclass,jint c,jstring id,jint param,jfloat v){auto* e=NativeEngine::getInstance();std::string s;auto p=instrumentId(env,id,s);if(PIANO_GUITAR_RIG(e,p))return e->setGuitarRigParameter(c,param,v)?JNI_TRUE:JNI_FALSE;return e&&p&&e->setInstrumentEffectParameter(c,p,param,v)?JNI_TRUE:JNI_FALSE;}
JNIEXPORT jfloat JNICALL Java_com_piano_sequencer_NativeEngineBridge_nativeGetInstrumentEffectParameter(JNIEnv* env,jclass,jint c,jstring id,jint param){auto* e=NativeEngine::getInstance();std::string s;auto p=instrumentId(env,id,s);if(PIANO_GUITAR_RIG(e,p))return e->getGuitarRigParameter(c,param);return e&&p?e->getInstrumentEffectParameter(c,p,param):std::numeric_limits<float>::quiet_NaN();}
JNIEXPORT jint JNICALL Java_com_piano_sequencer_NativeEngineBridge_nativeGetInstrumentEffectParamCount(JNIEnv* env,jclass,jstring id){auto* e=NativeEngine::getInstance();std::string s;auto p=instrumentId(env,id,s);if(PIANO_GUITAR_RIG(e,p))return e->getGuitarRigParamCount();return e&&p?e->getInstrumentEffectParamCount(p):0;}
JNIEXPORT jfloatArray JNICALL Java_com_piano_sequencer_NativeEngineBridge_nativeGetInstrumentEffectParamInfo(JNIEnv* env,jclass,jstring id,jint index){auto* e=NativeEngine::getInstance();std::string s;auto p=instrumentId(env,id,s);if(!e||!p)return nullptr;uint32_t pid;float lo,hi,d;bool l,i,t;const bool ok=PIANO_GUITAR_RIG(e,p)?e->getGuitarRigParamInfo(index,pid,lo,hi,d,l,i,t):e->getInstrumentEffectParamInfo(p,index,pid,lo,hi,d,l,i,t);if(!ok)return nullptr;jfloat vals[7]={static_cast<float>(pid),lo,hi,d,l?1.f:0.f,i?1.f:0.f,t?1.f:0.f};auto out=env->NewFloatArray(7);if(out)env->SetFloatArrayRegion(out,0,7,vals);return out;}
JNIEXPORT jstring JNICALL Java_com_piano_sequencer_NativeEngineBridge_nativeGetInstrumentEffectParamName(JNIEnv* env,jclass,jstring id,jint index){auto* e=NativeEngine::getInstance();std::string s;auto p=instrumentId(env,id,s);const char* n=e?PIANO_GUITAR_RIG(e,p)?e->getGuitarRigParamName(index):(p?e->getInstrumentEffectParamName(p,index):""):"";return env->NewStringUTF(n?n:"");}

JNIEXPORT jboolean JNICALL Java_com_piano_sequencer_NativeEngineBridge_nativeSetSharedFxParameter(JNIEnv* env,jclass,jstring scope,jint id,jfloat value){
    auto* e=NativeEngine::getInstance(); if(!e||!std::isfinite(value))return JNI_FALSE;
    const char* text=scope?env->GetStringUTFChars(scope,nullptr):nullptr; if(!text)return JNI_FALSE;
    bool ok=false;
    if(std::strcmp(text,"native.delay")==0) ok=e->setSharedDelayParameter(id,value);
    else if(std::strcmp(text,"fluidsynth.reverb")==0) ok=e->setReverbParameter(id,value);
    env->ReleaseStringUTFChars(scope,text); return ok?JNI_TRUE:JNI_FALSE;
}
JNIEXPORT jfloat JNICALL Java_com_piano_sequencer_NativeEngineBridge_nativeGetSharedFxParameter(JNIEnv* env,jclass,jstring scope,jint id){
    auto* e=NativeEngine::getInstance(); if(!e)return std::numeric_limits<float>::quiet_NaN();
    const char* text=scope?env->GetStringUTFChars(scope,nullptr):nullptr; if(!text)return std::numeric_limits<float>::quiet_NaN();
    float value=std::numeric_limits<float>::quiet_NaN();
    if(std::strcmp(text,"native.delay")==0)value=e->getSharedDelayParameter(id);
    else if(std::strcmp(text,"fluidsynth.reverb")==0)value=e->getReverbParameter(id);
    env->ReleaseStringUTFChars(scope,text); return value;
}
JNIEXPORT jfloatArray JNICALL Java_com_piano_sequencer_NativeEngineBridge_nativeGetSharedFxParamInfo(JNIEnv* env,jclass,jstring scope,jint id){
    auto* e=NativeEngine::getInstance(); if(!e)return nullptr;
    const char* text=scope?env->GetStringUTFChars(scope,nullptr):nullptr; if(!text)return nullptr;
    float lo=0,hi=0,def=0;bool integer=false,toggled=false,ok=false;
    if(std::strcmp(text,"native.delay")==0)ok=e->getSharedDelayParameterInfo(id,lo,hi,def,integer,toggled);
    else if(std::strcmp(text,"fluidsynth.reverb")==0)ok=e->getReverbParameterInfo(id,lo,hi,def,toggled);
    env->ReleaseStringUTFChars(scope,text); if(!ok)return nullptr;
    jfloat values[7]={static_cast<float>(id),lo,hi,def,0.0f,integer?1.0f:0.0f,toggled?1.0f:0.0f};
    auto out=env->NewFloatArray(7);if(out)env->SetFloatArrayRegion(out,0,7,values);return out;
}
JNIEXPORT jboolean JNICALL Java_com_piano_sequencer_NativeEngineBridge_nativeIsSharedFxAvailable(JNIEnv* env,jclass,jstring scope){
    auto* e=NativeEngine::getInstance(); if(!e)return JNI_FALSE;
    const char* text=scope?env->GetStringUTFChars(scope,nullptr):nullptr;if(!text)return JNI_FALSE;
    bool ok=std::strcmp(text,"native.delay")==0?e->isSharedDelayPrepared():std::strcmp(text,"fluidsynth.reverb")==0&&e->isEngineInitialized();
    env->ReleaseStringUTFChars(scope,text);return ok?JNI_TRUE:JNI_FALSE;
}
JNIEXPORT jboolean JNICALL Java_com_piano_sequencer_NativeEngineBridge_nativeSetDelaySend(JNIEnv*,jclass,jint c,jfloat v){auto* e=NativeEngine::getInstance();return e&&e->setDelaySend(c,v)?JNI_TRUE:JNI_FALSE;}
JNIEXPORT jfloat JNICALL Java_com_piano_sequencer_NativeEngineBridge_nativeGetDelaySend(JNIEnv*,jclass,jint c){auto* e=NativeEngine::getInstance();return e?e->getDelaySend(c):std::numeric_limits<float>::quiet_NaN();}
JNIEXPORT jboolean JNICALL Java_com_piano_sequencer_NativeEngineBridge_nativeResetSharedDelay(JNIEnv*,jclass){auto* e=NativeEngine::getInstance();if(!e||!e->isSharedDelayPrepared())return JNI_FALSE;e->resetSharedDelay();return JNI_TRUE;}
JNIEXPORT jboolean JNICALL Java_com_piano_sequencer_NativeEngineBridge_nativeSetInstrumentDelayParameter(JNIEnv*,jclass,jint c,jint id,jfloat v){auto* e=NativeEngine::getInstance();return e&&std::isfinite(v)&&e->setInstrumentDelayParameter(c,id,v)?JNI_TRUE:JNI_FALSE;}
JNIEXPORT jfloat JNICALL Java_com_piano_sequencer_NativeEngineBridge_nativeGetInstrumentDelayParameter(JNIEnv*,jclass,jint c,jint id){auto* e=NativeEngine::getInstance();return e?e->getInstrumentDelayParameter(c,id):std::numeric_limits<float>::quiet_NaN();}
JNIEXPORT jfloatArray JNICALL Java_com_piano_sequencer_NativeEngineBridge_nativeGetInstrumentDelayParamInfo(JNIEnv* env,jclass,jint id){auto* e=NativeEngine::getInstance();if(!e)return nullptr;float lo,hi,d;bool integer=false,toggled=false;if(!e->getInstrumentDelayParameterInfo(id,lo,hi,d,integer,toggled))return nullptr;jfloat values[7]={static_cast<float>(id),lo,hi,d,0.f,integer?1.f:0.f,toggled?1.f:0.f};auto out=env->NewFloatArray(7);if(out)env->SetFloatArrayRegion(out,0,7,values);return out;}
JNIEXPORT jboolean JNICALL Java_com_piano_sequencer_NativeEngineBridge_nativeIsInstrumentDelayAvailable(JNIEnv*,jclass){auto* e=NativeEngine::getInstance();return e&&e->isInstrumentDelayPrepared()?JNI_TRUE:JNI_FALSE;}
JNIEXPORT jboolean JNICALL Java_com_piano_sequencer_NativeEngineBridge_nativeResetInstrumentDelay(JNIEnv*,jclass,jint c){auto* e=NativeEngine::getInstance();if(!e||c<0||c>127||!e->isInstrumentDelayPrepared())return JNI_FALSE;e->resetInstrumentDelay(c);return JNI_TRUE;}
JNIEXPORT jboolean JNICALL Java_com_piano_sequencer_NativeEngineBridge_nativeResetInstrumentChannelRange(JNIEnv*,jclass,jint first,jint count){auto* e=NativeEngine::getInstance();return e&&e->resetInstrumentChannelRange(first,count)?JNI_TRUE:JNI_FALSE;}
JNIEXPORT jint JNICALL Java_com_piano_sequencer_NativeEngineBridge_nativeGetInstrumentEffectLatencyFrames(JNIEnv* env,jclass,jint c,jstring id){auto* e=NativeEngine::getInstance();std::string s;auto p=instrumentId(env,id,s);if(PIANO_GUITAR_RIG(e,p))return e->getGuitarRigLatencyFrames(c);return e&&p?e->getInstrumentEffectLatencyFrames(c,p):0;}
// Live-swap status for the guitar rig (spec §10; docs/guitar-fx-port.md
// §Live rig swap — Status codes). Returns the PACKED int: bits 0-3 = RigStatus
// code (0 Ok, 1 BusySwapInFlight, 2 BusyControl, 3 BuildFailed,
// 4 AllocationFailed, 5 BadChannel), bits 4-31 = monotonic supersededCount
// saturated to 0x0FFFFFFF. Non-blocking; LSP slot ids have no swap protocol
// and map to BadChannel.
JNIEXPORT jint JNICALL Java_com_piano_sequencer_NativeEngineBridge_nativeGetGuitarRigStatus(JNIEnv* env,jclass,jint c,jstring id){auto* e=NativeEngine::getInstance();std::string s;auto p=instrumentId(env,id,s);if(PIANO_GUITAR_RIG(e,p))return e->getGuitarRigStatus(c);return piano::guitar::GuitarRigManager::packRigStatus(piano::guitar::GuitarRigManager::kStatusBadChannel,0);}

// Launch quantization
JNIEXPORT void JNICALL
Java_com_piano_sequencer_NativeEngineBridge_nativeSetQuantizationGrid(
    JNIEnv* env, jclass, jint grid) {
    NativeEngine* inst = NativeEngine::getInstance();
    if (inst) {
        inst->setQuantizationGrid(static_cast<int32_t>(grid));
    }
}

JNIEXPORT jint JNICALL
Java_com_piano_sequencer_NativeEngineBridge_nativeGetQuantizationGrid(
    JNIEnv* env, jclass) {
    NativeEngine* inst = NativeEngine::getInstance();
    if (inst) return static_cast<jint>(inst->getQuantizationGrid());
    return 0;
}

JNIEXPORT jboolean JNICALL
Java_com_piano_sequencer_NativeEngineBridge_nativeIsLaunchPending(
    JNIEnv* env, jclass) {
    NativeEngine* inst = NativeEngine::getInstance();
    if (inst) return inst->isLaunchPending();
    return false;
}

JNIEXPORT void JNICALL
Java_com_piano_sequencer_NativeEngineBridge_nativeAcknowledgeLaunch(
    JNIEnv* env, jclass) {
    NativeEngine* inst = NativeEngine::getInstance();
    if (inst) {
        inst->acknowledgeLaunch();
    }
}

JNIEXPORT jlong JNICALL
Java_com_piano_sequencer_NativeEngineBridge_nativeScheduleLaunch(
    JNIEnv* env, jclass, jint sceneId, jint grid, jlong currentFrame) {
    NativeEngine* inst = NativeEngine::getInstance();
    if (inst) return static_cast<jlong>(
        inst->scheduleLaunch(static_cast<int32_t>(sceneId),
                             static_cast<int32_t>(grid),
                             static_cast<int64_t>(currentFrame)));
    return 0;
}

// Scene navigation
JNIEXPORT void JNICALL
Java_com_piano_sequencer_NativeEngineBridge_nativeRegisterScene(
    JNIEnv* env, jclass, jint sceneId, jstring name) {
    NativeEngine* inst = NativeEngine::getInstance();
    if (inst == nullptr) return;
    const char* jStr = env->GetStringUTFChars(name, nullptr);
    if (jStr) {
        inst->registerScene(static_cast<int32_t>(sceneId), jStr);
        env->ReleaseStringUTFChars(name, jStr);
    } else {
        inst->registerScene(static_cast<int32_t>(sceneId), nullptr);
    }
}

JNIEXPORT jint JNICALL
Java_com_piano_sequencer_NativeEngineBridge_nativeNextScene(
    JNIEnv* env, jclass) {
    NativeEngine* inst = NativeEngine::getInstance();
    if (inst) return static_cast<jint>(inst->nextScene());
    return -1;
}

JNIEXPORT jint JNICALL
Java_com_piano_sequencer_NativeEngineBridge_nativePreviousScene(
    JNIEnv* env, jclass) {
    NativeEngine* inst = NativeEngine::getInstance();
    if (inst) return static_cast<jint>(inst->previousScene());
    return -1;
}

JNIEXPORT jint JNICALL
Java_com_piano_sequencer_NativeEngineBridge_nativeGetSceneCount(
    JNIEnv* env, jclass) {
    NativeEngine* inst = NativeEngine::getInstance();
    if (inst) return static_cast<jint>(inst->getSceneCount());
    return 0;
}

// Launch queue
JNIEXPORT jboolean JNICALL
Java_com_piano_sequencer_NativeEngineBridge_nativeQueueSceneLaunch(
    JNIEnv* env, jclass, jint sceneId, jlong targetFrame) {
    NativeEngine* inst = NativeEngine::getInstance();
    if (inst) return inst->queueSceneLaunch(
        static_cast<int32_t>(sceneId),
        static_cast<int64_t>(targetFrame));
    return false;
}

JNIEXPORT jint JNICALL
Java_com_piano_sequencer_NativeEngineBridge_nativeGetLaunchQueueDepth(
    JNIEnv* env, jclass) {
    NativeEngine* inst = NativeEngine::getInstance();
    if (inst) return static_cast<jint>(inst->getLaunchQueueDepth());
    return 0;
}

// Clip transport sync
JNIEXPORT void JNICALL
Java_com_piano_sequencer_NativeEngineBridge_nativeSetClipTransportSync(
    JNIEnv* env, jclass, jint clipId, jboolean enabled) {
    NativeEngine* inst = NativeEngine::getInstance();
    if (inst) {
        inst->setClipTransportSync(static_cast<int32_t>(clipId), enabled != 0);
    }
}

JNIEXPORT void JNICALL
Java_com_piano_sequencer_NativeEngineBridge_nativeSetClipStartTick(
    JNIEnv* env, jclass, jint clipId, jlong startTick) {
    NativeEngine* inst = NativeEngine::getInstance();
    if (inst) {
        inst->setClipStartTick(static_cast<int32_t>(clipId),
                               static_cast<int64_t>(startTick));
    }
}

JNIEXPORT void JNICALL
Java_com_piano_sequencer_NativeEngineBridge_nativeSetClipEndTick(
    JNIEnv* env, jclass, jint clipId, jlong endTick) {
    NativeEngine* inst = NativeEngine::getInstance();
    if (inst) {
        inst->setClipEndTick(static_cast<int32_t>(clipId),
                             static_cast<int64_t>(endTick));
    }
}

JNIEXPORT void JNICALL
Java_com_piano_sequencer_NativeEngineBridge_nativeSetClipLoop(
    JNIEnv* env, jclass, jint clipId, jboolean loop) {
    NativeEngine* inst = NativeEngine::getInstance();
    if (inst) {
        inst->setClipLoop(static_cast<int32_t>(clipId), loop != 0);
    }
}

// Count-in metronome
JNIEXPORT jlong JNICALL
Java_com_piano_sequencer_NativeEngineBridge_nativeStartCountIn(
    JNIEnv* env, jclass, jint beats) {
    NativeEngine* inst = NativeEngine::getInstance();
    if (inst) return static_cast<jlong>(inst->startCountIn(static_cast<int>(beats)));
    return 0;
}

JNIEXPORT jboolean JNICALL
Java_com_piano_sequencer_NativeEngineBridge_nativeIsCountingIn(
    JNIEnv* env, jclass) {
    NativeEngine* inst = NativeEngine::getInstance();
    if (inst) return inst->isCountingIn();
    return false;
}

JNIEXPORT jlong JNICALL
Java_com_piano_sequencer_NativeEngineBridge_nativeGetCountInEndFrame(
    JNIEnv* env, jclass) {
    NativeEngine* inst = NativeEngine::getInstance();
    if (inst) return static_cast<jlong>(inst->getCountInEndFrame());
    return 0;
}

// Recording control
JNIEXPORT void JNICALL
Java_com_piano_sequencer_NativeEngineBridge_nativeStartRecording(
    JNIEnv* env, jclass) {
    NativeEngine* inst = NativeEngine::getInstance();
    if (inst) inst->startRecording();
}

JNIEXPORT void JNICALL
Java_com_piano_sequencer_NativeEngineBridge_nativeStopRecording(
    JNIEnv* env, jclass) {
    NativeEngine* inst = NativeEngine::getInstance();
    if (inst) inst->stopRecording();
}

JNIEXPORT void JNICALL
Java_com_piano_sequencer_NativeEngineBridge_nativeSetRecordArmed(
    JNIEnv* env, jclass, jint trackId, jboolean armed) {
    NativeEngine* inst = NativeEngine::getInstance();
    if (inst) inst->setRecordArm(static_cast<int>(trackId), armed != 0);
}

JNIEXPORT jboolean JNICALL
Java_com_piano_sequencer_NativeEngineBridge_nativeIsRecording(
    JNIEnv* env, jclass) {
    NativeEngine* inst = NativeEngine::getInstance();
    if (inst) return inst->isRecording();
    return false;
}

JNIEXPORT void JNICALL
Java_com_piano_sequencer_NativeEngineBridge_nativeSetOverdub(
    JNIEnv* env, jclass, jboolean overdub) {
    NativeEngine* inst = NativeEngine::getInstance();
    if (inst) inst->setOverdub(overdub != 0);
}

// ── MIDI file slot playback ──

JNIEXPORT jstring JNICALL Java_com_piano_sequencer_NativeEngineBridge_nativeLoadPcmSlot(
    JNIEnv* env, jclass, jint slot, jobject buffer, jlong frames, jint rate) {
    NativeEngine* inst = NativeEngine::getInstance();
    if (!inst) return env->NewStringUTF("engine unavailable");
    if (!buffer || frames <= 0 || frames > INT64_MAX / 4 || rate <= 0 || rate > 768000)
        return env->NewStringUTF("invalid PCM dimensions or rate");
    const jlong capacity = env->GetDirectBufferCapacity(buffer);
    const jlong required = frames * 4;
    if (capacity < required || capacity < 0) return env->NewStringUTF("PCM buffer is not direct or is too small");
    auto* address = static_cast<const int16_t*>(env->GetDirectBufferAddress(buffer));
    if (!address) return env->NewStringUTF("PCM buffer address unavailable");
    std::string error;
    if (!inst->loadPcmSlot(slot, address, frames, rate, &error, static_cast<uint64_t>(capacity)))
        return env->NewStringUTF(error.c_str());
    return nullptr;
}
JNIEXPORT jstring JNICALL Java_com_piano_sequencer_NativeEngineBridge_nativeLoadPcmSlotFromDisk(
    JNIEnv* env, jclass, jint slot, jstring path) {
    NativeEngine* inst = NativeEngine::getInstance();
    if (!inst) return env->NewStringUTF("engine unavailable");
    if (!path) return env->NewStringUTF("missing PCM cache path");
    const char* utf = env->GetStringUTFChars(path, nullptr);
    if (!utf) return env->NewStringUTF("path conversion failed");
    std::string error;
    const bool ok = inst->loadPcmSlotFromDisk(slot, utf, &error);
    env->ReleaseStringUTFChars(path, utf);
    if (!ok) return env->NewStringUTF(error.c_str());
    return nullptr;
}
JNIEXPORT jboolean JNICALL Java_com_piano_sequencer_NativeEngineBridge_nativeSetPcmSlotResidentBudget(
    JNIEnv*, jclass, jlong bytes) {
    NativeEngine* inst = NativeEngine::getInstance();
    if (!inst) return false;
    // Clamp to a sane range: below this the player is useless, above it
    // the budget is dominated by a single asset (max 128 MiB) anyway.
    const uint64_t lo = 16ull * 1024 * 1024;
    const uint64_t hi = 1024ull * 1024 * 1024;
    uint64_t v = (bytes < 0) ? 0 : static_cast<uint64_t>(bytes);
    if (v < lo) v = lo;
    if (v > hi) v = hi;
    inst->setPcmSlotResidentBudget(v);
    return true;
}
JNIEXPORT jboolean JNICALL Java_com_piano_sequencer_NativeEngineBridge_nativeStartPcmSlot(JNIEnv*, jclass, jint slot, jboolean loop) { auto* e=NativeEngine::getInstance(); return e && e->startPcmSlot(slot, loop); }
JNIEXPORT jboolean JNICALL Java_com_piano_sequencer_NativeEngineBridge_nativeSetPcmSlotLoop(JNIEnv*, jclass, jint slot, jboolean loop) { auto* e=NativeEngine::getInstance(); return e && e->setPcmSlotLoop(slot, loop); }
JNIEXPORT jboolean JNICALL Java_com_piano_sequencer_NativeEngineBridge_nativeStopPcmSlot(JNIEnv*, jclass, jint slot) { auto* e=NativeEngine::getInstance(); return e && e->stopPcmSlot(slot); }
JNIEXPORT jboolean JNICALL Java_com_piano_sequencer_NativeEngineBridge_nativeFreePcmSlot(JNIEnv*, jclass, jint slot) { auto* e=NativeEngine::getInstance(); return e && e->freePcmSlot(slot); }
JNIEXPORT jboolean JNICALL Java_com_piano_sequencer_NativeEngineBridge_nativeStopAllPcmSlots(JNIEnv*, jclass) { auto* e=NativeEngine::getInstance(); return e && e->stopAllPcmSlots(); }
JNIEXPORT jboolean JNICALL Java_com_piano_sequencer_NativeEngineBridge_nativeIsPcmSlotPlaying(JNIEnv*, jclass, jint slot) { auto* e=NativeEngine::getInstance(); return e && e->isPcmSlotPlaying(slot); }
// Worker-thread functions: call from a worker thread, never the main thread.
// loadMidiFileSlot does blocking file I/O + parse (tens of ms).

JNIEXPORT jint JNICALL
Java_com_piano_sequencer_NativeEngineBridge_nativeLoadMidiFileSlot(
    JNIEnv* env, jclass, jint slot, jstring filePath, jdouble tempo, jboolean loop,
    jintArray selectedTracks, jintArray trackChannels, jboolean startAfterLoad) {
    NativeEngine* inst = NativeEngine::getInstance();
    if (inst == nullptr) return -1;

    const char* path = env->GetStringUTFChars(filePath, nullptr);
    if (!path) return -1;

    jsize selectedCount = selectedTracks ? env->GetArrayLength(selectedTracks) : 0;
    jsize channelCount = trackChannels ? env->GetArrayLength(trackChannels) : 0;
    std::vector<int32_t> selectedBuf(selectedCount);
    std::vector<int32_t> channelBuf(channelCount);
    if (selectedTracks && selectedCount > 0) env->GetIntArrayRegion(selectedTracks, 0, selectedCount, selectedBuf.data());
    if (trackChannels && channelCount > 0) env->GetIntArrayRegion(trackChannels, 0, channelCount, channelBuf.data());
    channelBuf.resize(static_cast<size_t>(selectedCount), -1);
    for (jsize i = 0; i < selectedCount; ++i) {
        int32_t v = (i < channelCount) ? channelBuf[static_cast<size_t>(i)] : -1;
        channelBuf[static_cast<size_t>(i)] = normalizeMidiFileTrackRoute(v);
    }
    jint result = inst->loadMidiFileSlot(static_cast<int>(slot), path, static_cast<float>(tempo), loop != 0,
                                         selectedCount ? selectedBuf.data() : nullptr, static_cast<int32_t>(selectedCount),
                                         selectedCount ? channelBuf.data() : nullptr, startAfterLoad != 0);

    env->ReleaseStringUTFChars(filePath, path);
    return result;
}

JNIEXPORT jobjectArray JNICALL
Java_com_piano_sequencer_NativeEngineBridge_nativeGetMidiFileTracks(
    JNIEnv* env, jclass, jstring filePath) {
    NativeEngine* inst = NativeEngine::getInstance();
    if (inst == nullptr) return nullptr;
    const char* path = env->GetStringUTFChars(filePath, nullptr);
    if (!path) return nullptr;
    auto tracks = inst->getMidiFileTracks(path);
    env->ReleaseStringUTFChars(filePath, path);
    if (tracks.empty()) return nullptr;
    jclass stringClass = env->FindClass("java/lang/String");
    if (!stringClass) return nullptr;
    jobjectArray arr = env->NewObjectArray(static_cast<jsize>(tracks.size()), stringClass, nullptr);
    if (!arr) { env->DeleteLocalRef(stringClass); return nullptr; }
    for (jsize i = 0; i < static_cast<jsize>(tracks.size()); ++i) {
        jstring js = env->NewStringUTF(tracks[i].c_str());
        if (!js) { env->DeleteLocalRef(stringClass); env->DeleteLocalRef(arr); return nullptr; }
        env->SetObjectArrayElement(arr, i, js);
        env->DeleteLocalRef(js);
    }
    env->DeleteLocalRef(stringClass);
    return arr;
}

JNIEXPORT jfloat JNICALL
Java_com_piano_sequencer_NativeEngineBridge_nativeGetMidiFileTempo(
    JNIEnv* env, jclass, jstring filePath) {
    NativeEngine* inst = NativeEngine::getInstance();
    if (inst == nullptr) return -1.0f;
    if (!filePath) return -1.0f;
    const char* path = env->GetStringUTFChars(filePath, nullptr);
    if (!path) return -1.0f;
    float result = inst->getMidiFileTempo(path);
    env->ReleaseStringUTFChars(filePath, path);
    return result;
}

JNIEXPORT jint JNICALL
Java_com_piano_sequencer_NativeEngineBridge_nativePreloadMidiFile(
    JNIEnv* env, jclass, jstring filePath) {
    NativeEngine* inst = NativeEngine::getInstance();
    if (inst == nullptr) return -1;

    const char* path = env->GetStringUTFChars(filePath, nullptr);
    if (!path) return -1;

    jint result = inst->preloadMidiFile(path);

    env->ReleaseStringUTFChars(filePath, path);
    return result;
}

JNIEXPORT jint JNICALL
Java_com_piano_sequencer_NativeEngineBridge_nativeStartMidiFileSlot(
    JNIEnv* env, jclass, jint slot) {
    NativeEngine* inst = NativeEngine::getInstance();
    if (inst == nullptr) return -1;
    inst->startMidiFileSlot(static_cast<int>(slot));
    return 0;
}

JNIEXPORT jint JNICALL
Java_com_piano_sequencer_NativeEngineBridge_nativeStopMidiFileSlot(
    JNIEnv* env, jclass, jint slot) {
    NativeEngine* inst = NativeEngine::getInstance();
    if (inst == nullptr) return -1;
    inst->stopMidiFileSlot(static_cast<int>(slot));
    return 0;
}

JNIEXPORT jboolean JNICALL
Java_com_piano_sequencer_NativeEngineBridge_nativeIsMidiFileSlotPlaying(
    JNIEnv* env, jclass, jint slot) {
    NativeEngine* inst = NativeEngine::getInstance();
    if (inst == nullptr) return JNI_FALSE;
    return inst->isMidiFileSlotPlaying(static_cast<int>(slot)) ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT void JNICALL
Java_com_piano_sequencer_NativeEngineBridge_nativeSetMidiFileSlotLoop(
    JNIEnv* env, jclass, jint slot, jboolean loop) {
    NativeEngine* inst = NativeEngine::getInstance();
    if (inst) {
        inst->setMidiFileSlotLoop(static_cast<int>(slot), loop != 0);
    }
}

JNIEXPORT void JNICALL
Java_com_piano_sequencer_NativeEngineBridge_nativeSetMidiFileSlotTempo(
    JNIEnv* env, jclass, jint slot, jdouble bpm) {
    NativeEngine* inst = NativeEngine::getInstance();
    if (inst) {
        inst->setMidiFileSlotTempo(static_cast<int>(slot), static_cast<float>(bpm));
    }
}

JNIEXPORT jstring JNICALL
Java_com_piano_sequencer_NativeEngineBridge_nativeGetMidiFileSlotInfo(
    JNIEnv* env, jclass, jint slot) {
    NativeEngine* inst = NativeEngine::getInstance();
    if (inst == nullptr) return env->NewStringUTF("{}");

    MidiFilePlayer::SlotInfo info = inst->getMidiFileSlotInfo(static_cast<int>(slot));

    char buf[256];
    snprintf(buf, sizeof(buf),
        "{\"eventCount\":%d,\"lengthTicks\":%lld,\"ppq\":%d,\"initialTempo\":%.1f}",
        info.eventCount,
        (long long)info.lengthTicks,
        info.ppq,
        info.initialTempo);

    jstring result = env->NewStringUTF(buf);
    if (env->ExceptionCheck()) {
        env->ExceptionClear();
        return env->NewStringUTF("{}");
    }
    return result;
}

JNIEXPORT void JNICALL
Java_com_piano_sequencer_NativeEngineBridge_nativeFreeMidiFileSlot(
    JNIEnv* env, jclass, jint slot) {
    NativeEngine* inst = NativeEngine::getInstance();
    if (inst) {
        inst->freeMidiFileSlot(static_cast<int>(slot));
    }
}

// ── Timing trace: slot LOAD/START frame positions ──

JNIEXPORT jlong JNICALL
Java_com_piano_sequencer_NativeEngineBridge_nativeGetMidiFileSlotLoadFrame(
    JNIEnv* env, jclass, jint slot) {
    NativeEngine* inst = NativeEngine::getInstance();
    if (inst == nullptr) return -1;
    return static_cast<jlong>(inst->getMidiFileSlotLoadFrame(static_cast<int>(slot)));
}

JNIEXPORT jlong JNICALL
Java_com_piano_sequencer_NativeEngineBridge_nativeGetMidiFileSlotStartFrame(
    JNIEnv* env, jclass, jint slot) {
    NativeEngine* inst = NativeEngine::getInstance();
    if (inst == nullptr) return -1;
    return static_cast<jlong>(inst->getMidiFileSlotStartFrame(static_cast<int>(slot)));
}

// ── Recorded MIDI export ──

JNIEXPORT jint JNICALL
Java_com_piano_sequencer_NativeEngineBridge_nativeGetRecordedEventCount(
    JNIEnv* env, jclass) {
    NativeEngine* inst = NativeEngine::getInstance();
    if (inst == nullptr) return 0;
    return static_cast<jint>(inst->getRecordedEventCount());
}

JNIEXPORT jboolean JNICALL
Java_com_piano_sequencer_NativeEngineBridge_nativeWriteRecordedMidiFile(
    JNIEnv* env, jclass, jstring filePath, jint ppq, jint tempo) {
    NativeEngine* inst = NativeEngine::getInstance();
    if (inst == nullptr) return JNI_FALSE;

    const char* path = env->GetStringUTFChars(filePath, nullptr);
    if (!path) return JNI_FALSE;

    jboolean result = inst->writeRecordedMidiFile(
        path, static_cast<int>(ppq), static_cast<uint32_t>(tempo));

    env->ReleaseStringUTFChars(filePath, path);
    return result;
}

} // extern "C"
