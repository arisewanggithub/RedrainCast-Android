#include <jni.h>
extern "C" {
#include <libavutil/channel_layout.h>
#include <libavutil/error.h>
#include <libavutil/opt.h>
#include <libswresample/swresample.h>
}
#include <cstdint>
#include <limits>
#include <memory>
#include <mutex>
#include <new>
#include <unordered_map>
#include <vector>

namespace {
void fail(JNIEnv* env, const char* type, const char* message) {
    if (!env->ExceptionCheck()) {
        const auto exception = env->FindClass(type);
        if (exception) env->ThrowNew(exception, message);
    }
}
void ffmpegError(JNIEnv* env, int code) {
    char message[AV_ERROR_MAX_STRING_SIZE];
    av_strerror(code, message, sizeof(message));
    fail(env, "java/lang/IllegalStateException", message);
}
// At 1:1, SWR 7.1.3's estimate adds 16 frames of default filter lookahead,
// four guard frames and up to one frame of rounding to
// input plus source delay. Maximum positive compensation expands by 50/49.
// Keep this bound aligned with maxConvertedPcmFrames in ResampledAudio.kt.
constexpr int estimateHeadroom = 16 + 4 + 1;

struct Session {
    std::mutex mutex;
    SwrContext* context = nullptr;
    int rate;
    int channels;
    int maxInput;
    int maxSourceBatch;
    int maxOutput;
    Session(int r, int c) : rate(r), channels(c), maxInput(r * 120 / 1000),
                          maxSourceBatch(maxInput + 256),
                          maxOutput(((maxSourceBatch + estimateHeadroom) * 50 + 48) / 49) {}
    ~Session() { swr_free(&context); }
};
// The registry only owns IDs and lifetime references; never wait for a session while holding it.
std::mutex sessionsMutex;
std::unordered_map<jlong, std::shared_ptr<Session>> sessions;
jlong nextId = 1;
std::shared_ptr<Session> lookup(JNIEnv* env, jlong id) {
    {
        std::lock_guard<std::mutex> lock(sessionsMutex);
        const auto found = sessions.find(id);
        if (found != sessions.end()) return found->second;
    }
    fail(env, "java/lang/IllegalStateException", "PCM resampler is closed or invalid");
    return nullptr;
}
bool requireOpen(JNIEnv* env, const Session& session) {
    // A lookup can race retirement before the caller acquires the session mutex.
    if (session.context) return true;
    fail(env, "java/lang/IllegalStateException", "PCM resampler is closed");
    return false;
}
}

extern "C" JNIEXPORT jlong JNICALL
Java_org_screencopy_receiver_media_FfmpegPcmResampler_create(
        JNIEnv* env, jobject, jint rate, jint channels) {
    if (rate < 8000 || rate > 96000 || (channels != 1 && channels != 2)) {
        fail(env, "java/lang/IllegalArgumentException", "PCM requires 8000..96000 Hz and one or two channels");
        return 0;
    }
    try {
        auto session = std::make_shared<Session>(rate, channels);
        AVChannelLayout layout{};
        av_channel_layout_default(&layout, channels);
        int result = swr_alloc_set_opts2(&session->context, &layout, AV_SAMPLE_FMT_S16, rate,
                                       &layout, AV_SAMPLE_FMT_S16, rate, 0, nullptr);
        av_channel_layout_uninit(&layout);
        if (result >= 0) result = av_opt_set_int(session->context, "flags", SWR_FLAG_RESAMPLE, 0);
        if (result >= 0) result = swr_init(session->context);
        if (result < 0) {
            ffmpegError(env, result);
            return 0;
        }
        {
            std::lock_guard<std::mutex> lock(sessionsMutex);
            if (nextId != std::numeric_limits<jlong>::max()) {
                const jlong id = nextId++;
                sessions.emplace(id, session);
                return id;
            }
        }
        fail(env, "java/lang/IllegalStateException", "PCM session IDs exhausted");
        return 0;
    } catch (const std::bad_alloc&) {
        fail(env, "java/lang/OutOfMemoryError", "Allocating PCM resampler");
        return 0;
    }
}

static jshortArray convertPcm(
        JNIEnv* env, jlong handle, jshortArray samples, jint offset, jint frames) {
    auto session = lookup(env, handle);
    if (!session) return nullptr;
    std::lock_guard<std::mutex> lock(session->mutex);
    if (!requireOpen(env, *session)) return nullptr;
    if (!samples || offset < 0 || frames < 0 || frames > session->maxInput ||
        (static_cast<int64_t>(offset) + frames) * session->channels > env->GetArrayLength(samples)) {
        fail(env, "java/lang/IllegalArgumentException", "Invalid PCM frame range or input exceeds 120 ms");
        return nullptr;
    }
    if (frames == 0) {
        return env->NewShortArray(0);
    }
    const int64_t delay = swr_get_delay(session->context, session->rate);
    if (delay < 0 || delay > session->maxInput || delay > session->maxSourceBatch - frames) {
        fail(env, "java/lang/IllegalStateException", "PCM input and retained source exceed the bounded conversion");
        return nullptr;
    }
    const int capacity = swr_get_out_samples(session->context, frames);
    if (capacity < 0) {
        ffmpegError(env, capacity);
        return nullptr;
    }
    if (capacity > session->maxOutput) {
        fail(env, "java/lang/IllegalStateException", "PCM output estimate exceeds the bounded SWR allocation");
        return nullptr;
    }
    try {
        std::vector<jshort> input(static_cast<size_t>(frames * session->channels));
        std::vector<jshort> output(static_cast<size_t>(capacity * session->channels));
        if (frames > 0) {
            env->GetShortArrayRegion(samples, offset * session->channels,
                                    frames * session->channels, input.data());
        }
        if (env->ExceptionCheck()) return nullptr;
        // Allocate Java output before consuming input so Java OOM does not advance history.
        auto scratch = env->NewShortArray(capacity * session->channels);
        if (!scratch) return nullptr;
        const uint8_t* in[] = {reinterpret_cast<const uint8_t*>(input.data())};
        uint8_t* out[] = {reinterpret_cast<uint8_t*>(output.data())};
        const int converted = swr_convert(session->context, out, capacity, in, frames);
        if (converted < 0) {
            ffmpegError(env, converted);
            return nullptr;
        }
        if (converted > capacity) {
            fail(env, "java/lang/IllegalStateException", "PCM output exceeded its checked capacity");
            return nullptr;
        }
        auto result = converted == capacity ? scratch : env->NewShortArray(converted * session->channels);
        if (!result) {
            return nullptr;
        }
        if (converted > 0) {
            env->SetShortArrayRegion(result, 0, converted * session->channels, output.data());
        }
        return env->ExceptionCheck() ? nullptr : result;
    } catch (const std::bad_alloc&) {
        fail(env, "java/lang/OutOfMemoryError", "Allocating bounded PCM buffers");
        return nullptr;
    }
}

extern "C" JNIEXPORT jshortArray JNICALL
Java_org_screencopy_receiver_media_FfmpegPcmResampler_convertNative(
        JNIEnv* env, jobject, jlong handle, jshortArray samples, jint offset, jint frames) {
    return convertPcm(env, handle, samples, offset, frames);
}

extern "C" JNIEXPORT void JNICALL
Java_org_screencopy_receiver_media_FfmpegPcmResampler_compensateNative(
        JNIEnv* env, jobject, jlong handle, jint delta, jint distance) {
    auto session = lookup(env, handle);
    if (!session) return;
    std::lock_guard<std::mutex> lock(session->mutex);
    if (!requireOpen(env, *session)) return;
    const int64_t magnitude = delta < 0 ? -static_cast<int64_t>(delta) : delta;
    if ((distance <= 0 && !(delta == 0 && distance == 0)) || magnitude * 50 > distance) {
        fail(env, "java/lang/IllegalArgumentException", "PCM compensation requires positive distance and at most 2 percent delta, or (0, 0) to cancel");
        return;
    }
    const int result = swr_set_compensation(session->context, delta, distance);
    if (result < 0) ffmpegError(env, result);
}

extern "C" JNIEXPORT jint JNICALL
Java_org_screencopy_receiver_media_FfmpegPcmResampler_delayNative(
        JNIEnv* env, jobject, jlong handle) {
    auto session = lookup(env, handle);
    if (!session) return 0;
    std::lock_guard<std::mutex> lock(session->mutex);
    if (!requireOpen(env, *session)) return 0;
    const int64_t delay = swr_get_delay(session->context, session->rate);
    if (delay < 0 || delay > std::numeric_limits<jint>::max()) {
        fail(env, "java/lang/IllegalStateException", "PCM source-domain delay is out of range");
        return 0;
    }
    return static_cast<jint>(delay);
}

extern "C" JNIEXPORT void JNICALL
Java_org_screencopy_receiver_media_FfmpegPcmResampler_destroy(
        JNIEnv*, jobject, jlong handle) {
    std::shared_ptr<Session> session;
    {
        std::lock_guard<std::mutex> lock(sessionsMutex);
        const auto found = sessions.find(handle);
        if (found == sessions.end()) return;
        session = std::move(found->second);
        sessions.erase(found);
    }
    // Drain the active operation and invalidate already-looked-up waiters before returning.
    std::lock_guard<std::mutex> lock(session->mutex);
    swr_free(&session->context);
}
