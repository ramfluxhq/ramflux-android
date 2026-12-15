// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

#include <jni.h>
#include <cstdint>
#include <cstring>
#include <vector>
#include <new>
#include <chrono>
#include <thread>
#include "ramflux_sdk.h"
#include "custody_jni.h"

namespace {
constexpr size_t kMaxFrame = 1024 * 1024;
constexpr size_t kMaxVideoAu = 48000;
constexpr size_t kMaxAccountId = 4096;
constexpr size_t kMaxCallId = 256;
constexpr size_t kMaxNetworkLabel = 256;

// Erase temporary native copies before their storage is released.
void wipe(void* bytes, size_t len) {
    volatile auto* p = static_cast<volatile unsigned char*>(bytes);
    while (len-- > 0) *p++ = 0;
}

struct Input {
    std::vector<uint8_t> bytes;
    bool valid = false;
    Input(JNIEnv* env, jbyteArray input, size_t maxLen = kMaxFrame) {
        if (input == nullptr) return;
        const jsize length = env->GetArrayLength(input);
        if (length <= 0 || static_cast<size_t>(length) > maxLen) return;
        try { bytes.resize(static_cast<size_t>(length)); }
        catch (const std::bad_alloc&) {
            jclass error = env->FindClass("java/lang/OutOfMemoryError");
            if (error != nullptr) env->ThrowNew(error, "Unable to allocate bounded JNI input");
            return;
        }
        env->GetByteArrayRegion(input, 0, length, reinterpret_cast<jbyte*>(bytes.data()));
        valid = !env->ExceptionCheck();
    }
    ~Input() { wipe(bytes.data(), bytes.size()); }
};

// The Java object was never delivered. Keep the token until shutdown is confirmed.
void close_orphan_client(uint64_t handle) {
    for (;;) {
        const int32_t code = ramflux_v2_client_close(handle);
        if (code == 0) return;
        if (code != 10 && code != 24 && ramflux_v2_client_release(handle) == 0) return;
        std::this_thread::sleep_for(std::chrono::milliseconds(100));
    }
}

jobject reply(JNIEnv* env, int32_t code, RamfluxBuffer* buffer = nullptr, uint64_t handle = 0) {
    const bool valid = buffer == nullptr ||
        (buffer->len <= kMaxFrame && (buffer->len == 0 || buffer->ptr != nullptr));
    jbyteArray body = env->NewByteArray(valid && buffer != nullptr ? static_cast<jsize>(buffer->len) : 0);
    if (body != nullptr && valid && buffer != nullptr && buffer->len > 0) {
        env->SetByteArrayRegion(body, 0, static_cast<jsize>(buffer->len), reinterpret_cast<jbyte*>(buffer->ptr));
    }
    if (buffer != nullptr) {
        if (buffer->ptr != nullptr && buffer->len <= kMaxFrame) wipe(buffer->ptr, buffer->len);
        ramflux_v2_buffer_free(buffer);
    }
    if (env->ExceptionCheck() || body == nullptr) return nullptr;
    jclass cls = env->FindClass("org/ramflux/sdk/NativeReply");
    if (cls == nullptr) return nullptr;
    jmethodID ctor = env->GetMethodID(cls, "<init>", "(I[BJ)V");
    if (ctor == nullptr) return nullptr;
    return env->NewObject(cls, ctor, valid ? code : 16, body, static_cast<jlong>(handle));
}
}

extern "C" JNIEXPORT jobject JNICALL
Java_org_ramflux_sdk_JniCore_negotiate(JNIEnv* env, jobject) {
    RamfluxBuffer* out = nullptr;
    const int32_t code = ramflux_v2_negotiate(2, 0, &out);
    return reply(env, code, out);
}

extern "C" JNIEXPORT jobject JNICALL
Java_org_ramflux_sdk_JniCore_open(JNIEnv* env, jobject, jbyteArray config) {
    Input input(env, config);
    if (!input.valid) return env->ExceptionCheck() ? nullptr : reply(env, 1);
    uint64_t handle = 0;
    const int32_t code = ramflux_android_open_with_custody(input.bytes.data(), input.bytes.size(), &handle);
    jobject result = reply(env, code, nullptr, handle);
    // A failed Java allocation must not strand a live core handle.
    if (result == nullptr && handle != 0) close_orphan_client(handle);
    return result;
}

extern "C" JNIEXPORT jobject JNICALL
Java_org_ramflux_sdk_JniCore_close(JNIEnv* env, jobject, jlong core) {
    return reply(env, ramflux_v2_client_close(static_cast<uint64_t>(core)));
}

// Pin the caller-owned output slot before admission. No Java allocation follows execute.
extern "C" JNIEXPORT jint JNICALL
Java_org_ramflux_sdk_JniCore_submitInto(JNIEnv* env, jobject, jlong core, jbyteArray request, jlongArray ownership) {
    if (ownership == nullptr || env->GetArrayLength(ownership) != 1) return 1;
    Input input(env, request);
    if (!input.valid) return 1;
    jlong* slot = env->GetLongArrayElements(ownership, nullptr);
    if (slot == nullptr) return 16; // Pending OOM; no operation was admitted.
    uint64_t operation = 0;
    const int32_t code = ramflux_v2_execute(static_cast<uint64_t>(core), input.bytes.data(), input.bytes.size(), &operation);
    slot[0] = static_cast<jlong>(operation);
    env->ReleaseLongArrayElements(ownership, slot, 0);
    return code;
}

extern "C" JNIEXPORT jobject JNICALL
Java_org_ramflux_sdk_JniCore_operationPoll(JNIEnv* env, jobject, jlong core, jlong operation) {
    RamfluxBuffer* out = nullptr;
    const int32_t code = ramflux_v2_operation_poll(static_cast<uint64_t>(core), static_cast<uint64_t>(operation), &out);
    return reply(env, code, out);
}

extern "C" JNIEXPORT jint JNICALL
Java_org_ramflux_sdk_JniCore_operationCancel(JNIEnv*, jobject, jlong core, jlong operation) {
    return ramflux_v2_operation_cancel(static_cast<uint64_t>(core), static_cast<uint64_t>(operation));
}

extern "C" JNIEXPORT jint JNICALL
Java_org_ramflux_sdk_JniCore_operationRelease(JNIEnv*, jobject, jlong core, jlong operation) {
    return ramflux_v2_operation_release(static_cast<uint64_t>(core), static_cast<uint64_t>(operation));
}

extern "C" JNIEXPORT jobject JNICALL
Java_org_ramflux_sdk_JniCore_eventPoll(JNIEnv* env, jobject, jlong core) {
    RamfluxBuffer* out = nullptr;
    const int32_t code = ramflux_v2_event_poll(static_cast<uint64_t>(core), &out);
    return reply(env, code, out);
}

extern "C" JNIEXPORT jint JNICALL
Java_org_ramflux_sdk_JniCore_eventReset(JNIEnv*, jobject, jlong core, jlong generation) {
    return ramflux_v2_event_reset(static_cast<uint64_t>(core), static_cast<uint64_t>(generation));
}

extern "C" JNIEXPORT jint JNICALL
Java_org_ramflux_sdk_JniCore_releaseClosed(JNIEnv*, jobject, jlong core) {
    return ramflux_v2_client_release(static_cast<uint64_t>(core));
}

// Background: stop networking and close files while the unlocked accounts stay in memory (C-ABI-SUSPEND-01).
extern "C" JNIEXPORT jint JNICALL
Java_org_ramflux_sdk_JniCore_suspendClient(JNIEnv*, jobject, jlong core) {
    return ramflux_v2_client_suspend(static_cast<uint64_t>(core));
}

// Foreground: reopen files and reconnect; never asks for the account code.
extern "C" JNIEXPORT jint JNICALL
Java_org_ramflux_sdk_JniCore_resumeClient(JNIEnv*, jobject, jlong core) {
    return ramflux_v2_client_resume(static_cast<uint64_t>(core));
}

// Non-blocking OS default-network transition notification; safe from ConnectivityManager callback threads.
extern "C" JNIEXPORT jint JNICALL
Java_org_ramflux_sdk_JniCore_networkChanged(
    JNIEnv* env, jobject, jlong core, jint kind, jbyteArray label) {
    if (kind < 0 || kind > 2) return 1;
    if (label == nullptr) {
        return ramflux_v2_network_changed(static_cast<uint64_t>(core), static_cast<uint32_t>(kind), nullptr, 0);
    }
    const jsize length = env->GetArrayLength(label);
    if (length < 0 || static_cast<size_t>(length) > kMaxNetworkLabel) return 1;
    if (length == 0) {
        return ramflux_v2_network_changed(static_cast<uint64_t>(core), static_cast<uint32_t>(kind), nullptr, 0);
    }
    uint8_t buf[kMaxNetworkLabel];
    env->GetByteArrayRegion(label, 0, length, reinterpret_cast<jbyte*>(buf));
    if (env->ExceptionCheck()) {
        wipe(buf, static_cast<size_t>(length));
        return 1;
    }
    const int32_t code = ramflux_v2_network_changed(
        static_cast<uint64_t>(core),
        static_cast<uint32_t>(kind),
        buf,
        static_cast<size_t>(length));
    wipe(buf, static_cast<size_t>(length));
    return code;
}

// Signs a username draft with the account's recovery phrase. The phrase is borrowed for this call only: the native copy
// is erased by Input, and the Java array is erased by the caller. Output is the signed JSON (code 0) or the error JSON.
extern "C" JNIEXPORT jobject JNICALL
Java_org_ramflux_sdk_JniCore_usernameAuthorize(JNIEnv* env, jobject, jlong core, jbyteArray publicRequest, jbyteArray phrase) {
    Input request(env, publicRequest);
    Input words(env, phrase);
    if (!request.valid || !words.valid) return env->ExceptionCheck() ? nullptr : reply(env, 1);
    RamfluxBuffer* signed_out = nullptr;
    RamfluxBuffer* error_out = nullptr;
    const int32_t code = ramflux_v2_username_authorize(
        static_cast<uint64_t>(core), request.bytes.data(), request.bytes.size(),
        words.bytes.data(), words.bytes.size(), &signed_out, &error_out);
    if (code == 0 && signed_out != nullptr) {
        ramflux_v2_buffer_free(error_out);
        return reply(env, 0, signed_out);
    }
    ramflux_v2_buffer_free(signed_out);
    // A success without signed output is a contract breach; report it as an invalid reply.
    return reply(env, code == 0 ? 16 : code, error_out);
}

// Real-time 20 ms (960-sample, 48 kHz mono s16 native-endian) SPSC PCM bridge.
// Uses a fixed stack buffer: zero heap allocations, zero JNI class lookups, zero locks.
extern "C" JNIEXPORT jint JNICALL
Java_org_ramflux_sdk_JniCore_mediaCapture(
    JNIEnv* env, jobject, jlong core, jlong mediaToken, jlong ioGeneration, jshortArray pcm, jint samples) {
    if (pcm == nullptr || samples != 960 || env->GetArrayLength(pcm) < samples) return 1;
    int16_t buf[960];
    env->GetShortArrayRegion(pcm, 0, samples, reinterpret_cast<jshort*>(buf));
    if (env->ExceptionCheck()) return 1;
    return ramflux_v2_media_capture(
        static_cast<uint64_t>(core),
        static_cast<uint64_t>(mediaToken),
        static_cast<uint64_t>(ioGeneration),
        buf,
        static_cast<size_t>(samples));
}

extern "C" JNIEXPORT jint JNICALL
Java_org_ramflux_sdk_JniCore_mediaRender(
    JNIEnv* env, jobject, jlong core, jlong mediaToken, jlong ioGeneration, jshortArray pcm, jint samples) {
    if (pcm == nullptr || samples != 960 || env->GetArrayLength(pcm) < samples) return 1;
    int16_t buf[960];
    const int32_t code = ramflux_v2_media_render(
        static_cast<uint64_t>(core),
        static_cast<uint64_t>(mediaToken),
        static_cast<uint64_t>(ioGeneration),
        buf,
        static_cast<size_t>(samples));
    env->SetShortArrayRegion(pcm, 0, samples, reinterpret_cast<const jshort*>(buf));
    if (env->ExceptionCheck()) return 1;
    return code;
}

extern "C" JNIEXPORT jint JNICALL
Java_org_ramflux_sdk_JniCore_videoSubmit(
    JNIEnv* env, jobject, jlong core, jbyteArray account, jbyteArray callId,
    jlong frameId, jlong ptsUs, jint trackRevision, jint configRevision,
    jint rotation, jint flags, jbyteArray au, jint auLen) {
    if (rotation < 0 || rotation > 3 || (flags & ~3) != 0) return 1;
    if (au == nullptr || auLen <= 0 || static_cast<size_t>(auLen) > kMaxVideoAu) return 1;
    if (env->GetArrayLength(au) < auLen) return 1;
    Input acc(env, account, kMaxAccountId);
    Input cid(env, callId, kMaxCallId);
    if (!acc.valid || !cid.valid) return 1;
    std::vector<uint8_t> buf;
    try { buf.resize(static_cast<size_t>(auLen)); }
    catch (const std::bad_alloc&) { return 16; }
    env->GetByteArrayRegion(au, 0, auLen, reinterpret_cast<jbyte*>(buf.data()));
    if (env->ExceptionCheck()) {
        wipe(buf.data(), buf.size());
        return 1;
    }
    RamfluxV2VideoFrame frame{};
    frame.struct_size = static_cast<uint32_t>(sizeof(RamfluxV2VideoFrame));
    frame.version = 1;
    frame.frame_id = static_cast<uint64_t>(frameId);
    frame.pts_us = static_cast<uint64_t>(ptsUs);
    frame.track_revision = static_cast<uint32_t>(trackRevision);
    frame.config_revision = static_cast<uint32_t>(configRevision);
    frame.rotation = static_cast<uint16_t>(rotation);
    frame.flags = static_cast<uint16_t>(flags);
    frame.reserved = 0;
    const int32_t code = ramflux_v2_video_submit(
        static_cast<uint64_t>(core),
        acc.bytes.data(), acc.bytes.size(),
        cid.bytes.data(), cid.bytes.size(),
        &frame,
        buf.data(), buf.size());
    wipe(buf.data(), buf.size());
    return code;
}

extern "C" JNIEXPORT jint JNICALL
Java_org_ramflux_sdk_JniCore_videoTake(
    JNIEnv* env, jobject, jlong core, jbyteArray account, jbyteArray callId,
    jlongArray metaOut, jbyteArray auOut) {
    if (metaOut == nullptr || env->GetArrayLength(metaOut) < 7) return 1;
    if (auOut == nullptr) return 1;
    const jsize cap = env->GetArrayLength(auOut);
    if (cap <= 0 || static_cast<size_t>(cap) > kMaxVideoAu) return 1;
    Input acc(env, account, kMaxAccountId);
    Input cid(env, callId, kMaxCallId);
    if (!acc.valid || !cid.valid) return 1;
    std::vector<uint8_t> buf;
    try { buf.resize(static_cast<size_t>(cap)); }
    catch (const std::bad_alloc&) { return 16; }
    RamfluxV2VideoFrame frame{};
    frame.struct_size = static_cast<uint32_t>(sizeof(RamfluxV2VideoFrame));
    frame.version = 1;
    frame.reserved = 0;
    size_t written = 0;
    const int32_t code = ramflux_v2_video_take(
        static_cast<uint64_t>(core),
        acc.bytes.data(), acc.bytes.size(),
        cid.bytes.data(), cid.bytes.size(),
        &frame,
        buf.data(), buf.size(), &written);
    if (code == 0) {
        if (written > static_cast<size_t>(cap)) {
            wipe(buf.data(), buf.size());
            return 16;
        }
        if (written > 0) {
            env->SetByteArrayRegion(auOut, 0, static_cast<jsize>(written), reinterpret_cast<const jbyte*>(buf.data()));
        }
        const jlong meta[7] = {
            static_cast<jlong>(frame.frame_id),
            static_cast<jlong>(frame.pts_us),
            static_cast<jlong>(frame.track_revision),
            static_cast<jlong>(frame.config_revision),
            static_cast<jlong>(frame.rotation),
            static_cast<jlong>(frame.flags),
            static_cast<jlong>(written),
        };
        env->SetLongArrayRegion(metaOut, 0, 7, meta);
        wipe(buf.data(), buf.size());
        if (env->ExceptionCheck()) return 1;
        return 0;
    }
    wipe(buf.data(), buf.size());
    return code;
}

extern "C" JNIEXPORT jint JNICALL
Java_org_ramflux_sdk_JniCore_videoStatus(
    JNIEnv* env, jobject, jlong core, jbyteArray account, jbyteArray callId, jintArray statusOut) {
    if (statusOut == nullptr || env->GetArrayLength(statusOut) < 3) return 1;
    Input acc(env, account, kMaxAccountId);
    Input cid(env, callId, kMaxCallId);
    if (!acc.valid || !cid.valid) return 1;
    RamfluxV2VideoStatus st{};
    st.struct_size = static_cast<uint32_t>(sizeof(RamfluxV2VideoStatus));
    const int32_t code = ramflux_v2_video_status(
        static_cast<uint64_t>(core),
        acc.bytes.data(), acc.bytes.size(),
        cid.bytes.data(), cid.bytes.size(),
        &st);
    if (code == 0) {
        const jint out[3] = {
            static_cast<jint>(st.video_target_bps),
            static_cast<jint>(st.keyframe_request_revision),
            static_cast<jint>(st.keyframe_ack_revision),
        };
        env->SetIntArrayRegion(statusOut, 0, 3, out);
        if (env->ExceptionCheck()) return 1;
    }
    return code;
}
