// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

#include <jni.h>

#include <chrono>
#include <condition_variable>
#include <cstdint>
#include <cstring>
#include <map>
#include <memory>
#include <mutex>
#include <string>
#include <string_view>
#include <vector>

#include "ramflux_sdk.h"

// Attended credential callback for `account.app_lock.configure` (`unlock`), `device.pair.join` (`setup`),
// `account.delete` (`unlock` / `phrase`), and `account.delete_with_recovery` (`phrase`).
// The core calls it on a native thread; it asks the host for the credential through AttendedCredentialBridge and waits
// (at most 60 s) for credentialReply. The bytes are copied into the core's output buffer and every native copy is erased.
// Nothing here creates a jstring or a std::string.
namespace {
constexpr size_t kPassphraseCapacity = 1024;
constexpr auto kAnswerWait = std::chrono::seconds(60);
constexpr std::string_view kActionKey = "\"action\"";
constexpr std::string_view kUnlockAction = "\"action\":\"unlock\"";
constexpr std::string_view kSetupAction = "\"action\":\"setup\"";
constexpr std::string_view kPhraseAction = "\"action\":\"phrase\"";

enum class RequestAction { None, Unlock, Setup, Phrase };

// Erase temporary native copies before their storage is released.
void wipe(void* bytes, size_t len) {
    volatile auto* p = static_cast<volatile unsigned char*>(bytes);
    while (len-- > 0) *p++ = 0;
}

struct Slot {
    std::mutex guard;
    std::condition_variable answered_cv;
    bool waiting = false;
    bool answered = false;
    // Set by the clear path before it drains the core. A callback that has not started waiting is refused at once.
    bool closed = false;
    std::vector<uint8_t> answer;
    // The one account whose prompts this slot answers; set once, before the callback is registered.
    std::string account;
};

std::mutex registry_guard;
std::map<uint64_t, std::shared_ptr<Slot>> slots;
JavaVM* vm = nullptr;
jclass bridge_class = nullptr;
jmethodID on_request = nullptr;

std::shared_ptr<Slot> find_slot(uint64_t handle) {
    std::lock_guard<std::mutex> lock(registry_guard);
    const auto found = slots.find(handle);
    return found == slots.end() ? nullptr : found->second;
}

// Only the unlock, setup, and phrase actions are answered. The metadata is core JSON with one action field; anything else is refused.
RequestAction parse_request_action(const uint8_t* metadata, size_t length) {
    if (metadata == nullptr || length == 0 || length > 4096) return RequestAction::None;
    const std::string_view text(reinterpret_cast<const char*>(metadata), length);
    const auto first = text.find(kActionKey);
    if (first == std::string_view::npos || first != text.rfind(kActionKey)) return RequestAction::None;
    if (text.find(kUnlockAction) != std::string_view::npos) return RequestAction::Unlock;
    if (text.find(kSetupAction) != std::string_view::npos) return RequestAction::Setup;
    if (text.find(kPhraseAction) != std::string_view::npos) return RequestAction::Phrase;
    return RequestAction::None;
}

jint action_code(RequestAction action) {
    switch (action) {
        case RequestAction::Unlock: return 1;
        case RequestAction::Setup: return 2;
        case RequestAction::Phrase: return 3;
        case RequestAction::None: return 0;
    }
    return 0;
}

// Only a prompt for the configured account is answered. The metadata names the account once, as its JSON field.
bool names_account(const uint8_t* metadata, size_t length, const std::string& account) {
    if (metadata == nullptr || account.empty()) return false;
    const std::string_view text(reinterpret_cast<const char*>(metadata), length);
    const std::string needle = "\"local_account_id\":\"" + account + "\"";
    const auto first = text.find(needle);
    return first != std::string_view::npos && first == text.rfind(needle);
}

// Calls the host's bridge on this thread (attaching it when needed). Returns false when the host cannot be reached.
bool notify_host(uint64_t handle, jint action) {
    JavaVM* machine = nullptr;
    jclass target = nullptr;
    jmethodID method = nullptr;
    {
        std::lock_guard<std::mutex> lock(registry_guard);
        machine = vm;
        target = bridge_class;
        method = on_request;
    }
    if (machine == nullptr || target == nullptr || method == nullptr) return false;
    JNIEnv* env = nullptr;
    bool attached = false;
    const jint state = machine->GetEnv(reinterpret_cast<void**>(&env), JNI_VERSION_1_6);
    if (state == JNI_EDETACHED) {
        if (machine->AttachCurrentThread(&env, nullptr) != JNI_OK) return false;
        attached = true;
    } else if (state != JNI_OK) {
        return false;
    }
    env->CallStaticVoidMethod(target, method, static_cast<jlong>(handle), action);
    const bool delivered = !env->ExceptionCheck();
    if (!delivered) env->ExceptionClear();
    if (attached) machine->DetachCurrentThread();
    return delivered;
}

int32_t account_code_callback(const uint8_t* metadata, size_t metadata_len, uint8_t* out_pass, size_t cap_pass,
    size_t* pass_len, uint8_t* out_confirm, size_t cap_confirm, size_t* confirm_len, void* user_data) {
    if (confirm_len != nullptr) *confirm_len = 0;
    if (pass_len == nullptr) return 1;
    *pass_len = 0;
    const RequestAction action = parse_request_action(metadata, metadata_len);
    if (out_pass == nullptr || cap_pass < kPassphraseCapacity || action == RequestAction::None) return 1;
    if (action == RequestAction::Setup && (out_confirm == nullptr || cap_confirm < kPassphraseCapacity || confirm_len == nullptr)) {
        return 1;
    }
    const auto handle = static_cast<uint64_t>(reinterpret_cast<uintptr_t>(user_data));
    const auto slot = find_slot(handle);
    if (!slot || !names_account(metadata, metadata_len, slot->account)) return 1;
    try {
        {
            std::lock_guard<std::mutex> lock(slot->guard);
            if (slot->closed) return 1;
            slot->waiting = true;
            slot->answered = false;
            slot->answer.clear();
        }
        if (!notify_host(handle, action_code(action))) {
            std::lock_guard<std::mutex> lock(slot->guard);
            slot->waiting = false;
            return 1;
        }
        std::vector<uint8_t> answer;
        bool answered = false;
        {
            std::unique_lock<std::mutex> lock(slot->guard);
            answered = slot->answered_cv.wait_for(lock, kAnswerWait, [&] { return slot->answered || slot->closed; });
            slot->waiting = false;
            slot->answered = false;
            answer.swap(slot->answer);
        }
        int32_t status = 1;
        if (answered && !answer.empty() && answer.size() <= cap_pass) {
            std::memcpy(out_pass, answer.data(), answer.size());
            *pass_len = answer.size();
            if (action == RequestAction::Setup) {
                if (answer.size() <= cap_confirm) {
                    std::memcpy(out_confirm, answer.data(), answer.size());
                    *confirm_len = answer.size();
                    status = 0;
                } else {
                    wipe(out_pass, answer.size());
                    *pass_len = 0;
                }
            } else {
                status = 0;
            }
        }
        wipe(answer.data(), answer.size());
        return status;
    } catch (...) {
        return 1;
    }
}
}  // namespace

// Registers (enabled) or clears the callback for one core handle. Clearing drains an active callback in the core.
extern "C" JNIEXPORT jint JNICALL
Java_org_ramflux_sdk_JniCore_setCredentialProvider(JNIEnv* env, jobject, jlong core, jboolean enabled, jstring account) {
    const auto handle = static_cast<uint64_t>(core);
    if (!enabled) {
        // Close the slot and wake a waiting callback first, so the drain below never waits for the 60 s bound.
        if (const auto slot = find_slot(handle)) {
            std::lock_guard<std::mutex> lock(slot->guard);
            slot->closed = true;
            slot->answered_cv.notify_all();
        }
        const int32_t code = ramflux_v2_set_credential_provider(handle, nullptr, nullptr);
        std::lock_guard<std::mutex> lock(registry_guard);
        slots.erase(handle);
        return code;
    }
    if (account == nullptr) return 6;
    const char* chars = env->GetStringUTFChars(account, nullptr);
    if (chars == nullptr) return 6;
    const std::string account_text(chars);
    env->ReleaseStringUTFChars(account, chars);
    {
        std::lock_guard<std::mutex> lock(registry_guard);
        if (bridge_class == nullptr) {
            jclass local = env->FindClass("org/ramflux/sdk/AttendedCredentialBridge");
            if (local == nullptr) {
                env->ExceptionClear();
                return 6;
            }
            bridge_class = static_cast<jclass>(env->NewGlobalRef(local));
            env->DeleteLocalRef(local);
            on_request = env->GetStaticMethodID(bridge_class, "onRequest", "(JI)V");
            if (on_request == nullptr) {
                env->ExceptionClear();
                return 6;
            }
        }
        if (env->GetJavaVM(&vm) != JNI_OK) return 6;
        auto slot = std::make_shared<Slot>();
        slot->account = account_text;
        slots[handle] = slot;
    }
    const int32_t code = ramflux_v2_set_credential_provider(handle, account_code_callback,
        reinterpret_cast<void*>(static_cast<uintptr_t>(handle)));
    if (code != 0) {
        std::lock_guard<std::mutex> lock(registry_guard);
        slots.erase(handle);
    }
    return code;
}

// Hands the host's answer (the UTF-8 code, or null to refuse) to the waiting callback. Ignored when none is waiting.
extern "C" JNIEXPORT void JNICALL
Java_org_ramflux_sdk_JniCore_credentialReply(JNIEnv* env, jobject, jlong core, jbyteArray passphrase) {
    const auto slot = find_slot(static_cast<uint64_t>(core));
    if (!slot) return;
    std::vector<uint8_t> copy;
    if (passphrase != nullptr) {
        const jsize length = env->GetArrayLength(passphrase);
        if (length > 0 && static_cast<size_t>(length) <= kPassphraseCapacity) {
            copy.resize(static_cast<size_t>(length));
            env->GetByteArrayRegion(passphrase, 0, length, reinterpret_cast<jbyte*>(copy.data()));
            if (env->ExceptionCheck()) {
                env->ExceptionClear();
                wipe(copy.data(), copy.size());
                copy.clear();
            }
        }
    }
    {
        std::lock_guard<std::mutex> lock(slot->guard);
        if (slot->waiting && !slot->answered) {
            slot->answer.swap(copy);
            slot->answered = true;
            slot->answered_cv.notify_all();
        }
    }
    wipe(copy.data(), copy.size());
}
