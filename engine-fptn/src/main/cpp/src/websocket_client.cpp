#include <jni.h>
#include <cstdint>
#include <memory>
#include <limits>
#include <stdexcept>
#include <mutex>
#include <unordered_map>

#include "censorship_strategy.h"
#include "jni_boundary.h"
#include "fptn-protocol-lib/https/obfuscator/methods/tls/tls_obfuscator.h"

#include "wrappers/utils/utils.h"
#include "wrappers/wrapper_websocket_client/wrapper_websocket_client.h"

using fptn::wrapper::WrapperWebsocketClient;

namespace {
struct PendingJavaException {};

std::string CopyString(JNIEnv* env, jstring value) {
  // Preserve the existing optional-null semantics. Every non-null JNI
  // string failure throws before any further JNI operation.
  return fptn::wrapper::jni::read_string(env, value, true);
}

class WeakReference {
 public:
  WeakReference(JNIEnv* env, jobject receiver)
      : env_(env), ref_(env->NewWeakGlobalRef(receiver)) {}
  ~WeakReference() {
    if (ref_) env_->DeleteWeakGlobalRef(ref_);
  }
  jweak get() const noexcept { return ref_; }
  void release() noexcept { ref_ = nullptr; }
  WeakReference(const WeakReference&) = delete;
  WeakReference& operator=(const WeakReference&) = delete;

 private:
  JNIEnv* env_;
  jweak ref_;
};
}  // namespace

class SafeProxy {
 private:
  static std::mutex mutex_;
  static std::unordered_map<jlong, WrapperWebsocketClient*> clients_;
  static jlong next_handle_;

 public:
  SafeProxy() {
    mutex_.lock();
  }

  ~SafeProxy() {
    mutex_.unlock();
  }

  jlong Add(WrapperWebsocketClient* client) {
    // JNI exposes opaque, never-reused IDs rather than native memory addresses.
    // A stale call from a released TUN cannot target a later session.
    if (next_handle_ == std::numeric_limits<jlong>::max()) {
      throw std::overflow_error("FPTN handles exhausted");
    }
    const auto handle = next_handle_++;
    clients_.emplace(handle, client);
    return handle;
  }

  void Delete(jlong handle) { clients_.erase(handle); }

  WrapperWebsocketClient* Get(jlong handle) {
    auto it = clients_.find(handle);
    return it != clients_.end() ? it->second : nullptr;
  }

  SafeProxy(const SafeProxy&) = delete;
  SafeProxy& operator=(const SafeProxy&) = delete;
  SafeProxy(SafeProxy&&) = delete;
  SafeProxy& operator=(SafeProxy&&) = delete;
};

std::mutex SafeProxy::mutex_;
std::unordered_map<jlong, WrapperWebsocketClient*> SafeProxy::clients_;
jlong SafeProxy::next_handle_ = 1;

extern "C" JNIEXPORT jlong JNICALL
Java_ru_ozero_enginefptn_FptnNativeWebSocket_nativeCreateV2(
    JNIEnv* env,
    jobject thiz,
    jstring server_ip_param,
    jint server_port_param,
    jstring tun_ipv4_param,
    jstring tun_ipv6_param,
    jstring sni_param,
    jstring access_token_param,
    jstring expected_md5_fingerprint_param,
    jstring client_version_param,
    jstring censorship_strategy_name_param,
    jstring connection_strategy_name_param) {
  if (!env) return 0;
  try {
    if (env->ExceptionCheck()) return 0;
    if (!thiz) throw std::invalid_argument("Missing receiver");
    fptn::wrapper::init_logger();

    auto server_ip = CopyString(env, server_ip_param);
    int server_port = server_port_param;
    auto tun_ipv4 = CopyString(env, tun_ipv4_param);
    auto tun_ipv6 = CopyString(env, tun_ipv6_param);
    auto sni = CopyString(env, sni_param);
    auto access_token = CopyString(env, access_token_param);
    auto expected_md5_fingerprint =
        CopyString(env, expected_md5_fingerprint_param);
    auto client_version = CopyString(env, client_version_param);

    const auto censorship_strategy_name = CopyString(
        env, censorship_strategy_name_param);
    const auto censorship_strategy =
        fptn::wrapper::ParseCensorshipStrategy(censorship_strategy_name);
    const auto connection_strategy_name = CopyString(
        env, connection_strategy_name_param);
    namespace strategies = fptn::protocol::connection::strategies;
    auto connection_strategy = strategies::ConnectionStrategy::kSingleRollingTunnel;
    if (connection_strategy_name == "dual-rolling-tunnel") {
      connection_strategy = strategies::ConnectionStrategy::kDualRollingTunnel;
    } else if (connection_strategy_name == "triple-rolling-tunnel") {
      connection_strategy = strategies::ConnectionStrategy::kTripleRollingTunnel;
    } else if (connection_strategy_name == "browser-mimicry") {
      connection_strategy = strategies::ConnectionStrategy::kBrowserMimicry;
    }

    WeakReference weak(env, thiz);
    if (!weak.get() || env->ExceptionCheck()) throw PendingJavaException{};
    auto websocket_client = std::make_unique<WrapperWebsocketClient>(weak.get(),
        std::move(server_ip), server_port, std::move(tun_ipv4), std::move(tun_ipv6), std::move(sni),
        std::move(access_token), std::move(expected_md5_fingerprint), std::move(client_version),
        censorship_strategy, connection_strategy);

    SafeProxy proxy;
    const auto handle = proxy.Add(websocket_client.get());

    websocket_client.release();
    weak.release();
    return handle;
  } catch (...) {
    fptn::wrapper::jni::report_failure(env);
    return 0;
  }
}

extern "C" JNIEXPORT void JNICALL
Java_ru_ozero_enginefptn_FptnNativeWebSocket_nativeDestroy(
    JNIEnv* env, jobject thiz, jlong native_handle) {
  (void)thiz;
  if (!env) return;
  try {
    SafeProxy proxy;
    auto* websocket_client = proxy.Get(native_handle);
    if (websocket_client) {
      if (websocket_client->IsWorkerThread() || !websocket_client->Stop()) {
        fptn::wrapper::jni::report_failure(env);
        return;
      }
      jweak weak_ref = static_cast<jweak>(websocket_client->GetWrapper());
      proxy.Delete(native_handle);
      delete websocket_client;
      env->DeleteWeakGlobalRef(weak_ref);
    }
  } catch (...) {
    fptn::wrapper::jni::report_failure(env);
  }
}

extern "C" JNIEXPORT jboolean JNICALL
Java_ru_ozero_enginefptn_FptnNativeWebSocket_nativeRun(
    JNIEnv* env, jobject thiz, jlong native_handle) {
  if (!env || env->ExceptionCheck()) return JNI_FALSE;
  try {
    (void)thiz;

    bool status = false;

    SafeProxy proxy;
    auto* websocket_client = proxy.Get(native_handle);
    if (websocket_client) {
      status = websocket_client->Start();
    }
    return static_cast<jboolean>(status);
  } catch (...) {
    fptn::wrapper::jni::report_failure(env);
    return JNI_FALSE;
  }
}

extern "C" JNIEXPORT jboolean JNICALL
Java_ru_ozero_enginefptn_FptnNativeWebSocket_nativeStop(
    JNIEnv* env, jobject thiz, jlong native_handle) {
  if (!env || env->ExceptionCheck()) return JNI_FALSE;
  try {
    (void)thiz;

    bool status = false;

    SafeProxy proxy;

    auto* websocket_client = proxy.Get(native_handle);
    if (websocket_client) {
      SPDLOG_INFO("Stop websocket");
      status = websocket_client->Stop();
    }
    return static_cast<jboolean>(status);
  } catch (...) {
    return JNI_FALSE;
  }
}

extern "C" JNIEXPORT jboolean JNICALL
Java_ru_ozero_enginefptn_FptnNativeWebSocket_nativeSend(
    JNIEnv* env, jobject thiz, jlong native_handle, jbyteArray data, jlong length) {
  (void)thiz;
  if (!env || !data || env->ExceptionCheck() || length <= 0) return JNI_FALSE;
  try {
    const auto size = env->GetArrayLength(data);
    if (env->ExceptionCheck() || length > size) return JNI_FALSE;

    SafeProxy proxy;
    auto* websocket_client = proxy.Get(native_handle);
    if (!websocket_client) return JNI_FALSE;

    auto release = [env, data](jbyte* bytes) {
      env->ReleaseByteArrayElements(data, bytes, JNI_ABORT);
    };
    std::unique_ptr<jbyte, decltype(release)> buffer(
        env->GetByteArrayElements(data, nullptr), release);
    if (!buffer || env->ExceptionCheck()) return JNI_FALSE;

    const auto* packet_buffer = reinterpret_cast<const std::uint8_t*>(buffer.get());
    fptn::common::network::IPPacketData packet(packet_buffer, packet_buffer + length);
    buffer.reset();
    return static_cast<jboolean>(websocket_client->Send(std::move(packet)));
  } catch (...) {
    return JNI_FALSE;
  }
}

extern "C" JNIEXPORT jboolean JNICALL
Java_ru_ozero_enginefptn_FptnNativeWebSocket_nativeIsStarted(
    JNIEnv* env, jobject thiz, jlong native_handle) {
  if (!env || env->ExceptionCheck()) return JNI_FALSE;
  try {
    (void)thiz;

    bool status = false;
    SafeProxy proxy;
    auto* websocket_client = proxy.Get(native_handle);
    if (websocket_client) {
      status = websocket_client->IsStarted();
    }

    return static_cast<jboolean>(status);
  } catch (...) {
    return JNI_FALSE;
  }
}
