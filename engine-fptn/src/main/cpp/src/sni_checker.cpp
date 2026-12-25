#include <chrono>
#include <jni.h>
#include <memory>
#include <string>

#include "censorship_strategy.h"
#include "jni_boundary.h"
#include "fptn-protocol-lib/https/api_client/api_client.h"
#include "wrappers/utils/utils.h"

class NativeSniChecker {
 public:
  NativeSniChecker(const std::string& host,
      int port,
      const std::string& md5_fingerprint,
      const std::string& censorship_strategy)
      : host_(host), port_(port), md5_fingerprint_(md5_fingerprint) {
    const auto strategy = fptn::wrapper::ParseCensorshipStrategy(censorship_strategy);
    client_ = std::make_unique<fptn::protocol::https::ApiClient>(
        host_, port_, strategy);
    SPDLOG_INFO("NativeSniChecker created for {}:{}", host, port);
  }

  bool checkSni(const std::string& sni) {
    SPDLOG_INFO("=== Starting SNI check for: {} ===", sni);

    try {
      SPDLOG_INFO("Step 1/2: Testing handshake for SNI: {}", sni);

      fptn::protocol::https::ApiClient client(host_, port_, sni,
          md5_fingerprint_, fptn::protocol::https::CensorshipStrategy::kSni);

      const auto handshake_start = std::chrono::steady_clock::now();
      const bool handshake_success = client.TestHandshake(10);
      const auto handshake_end = std::chrono::steady_clock::now();
      const auto handshake_ms =
          std::chrono::duration_cast<std::chrono::milliseconds>(
              handshake_end - handshake_start)
              .count();

      if (!handshake_success) {
        SPDLOG_WARN("Step 1/2 FAILED: Handshake failed for SNI: {} after {} ms",
            sni, handshake_ms);
        return false;
      }
      SPDLOG_INFO("Step 1/2 SUCCESS: Handshake completed for SNI: {} in {} ms",
          sni, handshake_ms);

      SPDLOG_INFO("Step 2/2: Downloading test file for SNI: {}", sni);

      auto download_start = std::chrono::steady_clock::now();

      fptn::protocol::https::ApiClient download_client(host_, port_, sni,
          md5_fingerprint_, fptn::protocol::https::CensorshipStrategy::kSni);

      const auto response = download_client.Get("/api/v1/test/file.bin", 15);

      const auto download_end = std::chrono::steady_clock::now();
      const auto download_ms =
          std::chrono::duration_cast<std::chrono::milliseconds>(
              download_end - download_start)
              .count();

      if (response.code == 200) {
        SPDLOG_INFO(
            "Step 2/2 SUCCESS: File downloaded for SNI: {} in {} ms, size: {} "
            "bytes",
            sni, download_ms, response.body.size());
        SPDLOG_INFO("=== SNI check COMPLETED SUCCESSFULLY for: {} ===", sni);
        return true;
      } else {
        SPDLOG_WARN(
            "Step 2/2 FAILED: Download failed for SNI: {} - HTTP code: {}",
            sni, response.code);
        SPDLOG_INFO("=== SNI check FAILED for: {} (download error) ===", sni);
        return false;
      }

    } catch (...) {
      SPDLOG_ERROR("SNI check failed in native verification");
      return false;
    }
  }

 private:
  const std::string host_;
  const int port_;
  const std::string md5_fingerprint_;

  std::unique_ptr<fptn::protocol::https::ApiClient> client_;
};

extern "C" {

JNIEXPORT jlong JNICALL
Java_ru_ozero_enginefptn_FptnNativeSniChecker_nativeCreate(JNIEnv* env,
    jobject thiz,
    jstring host_param,
    jint port_param,
    jstring md5_fingerprint_param,
    jstring censorship_strategy_param) {
  (void)thiz;
  return fptn::wrapper::jni::call<jlong>(env, 0, [&] {
    fptn::wrapper::init_logger();
    const auto host = fptn::wrapper::jni::read_string(env, host_param);
    const auto fingerprint = fptn::wrapper::jni::read_string(env, md5_fingerprint_param, true);
    const auto strategy = fptn::wrapper::jni::read_string(env, censorship_strategy_param);
    auto* checker = new NativeSniChecker(host, port_param, fingerprint, strategy);
    return reinterpret_cast<jlong>(checker);
  });
}

JNIEXPORT jboolean JNICALL
Java_ru_ozero_enginefptn_FptnNativeSniChecker_nativeCheckSni(
    JNIEnv* env, jobject thiz, jlong native_handle, jstring sni_param) {
  (void)thiz;
  return fptn::wrapper::jni::try_check<jboolean>(env, JNI_FALSE, [&] {
    auto* checker = reinterpret_cast<NativeSniChecker*>(native_handle);
    if (!checker) return JNI_FALSE;
    const auto sni = fptn::wrapper::jni::read_string(env, sni_param);
    return checker->checkSni(sni) ? JNI_TRUE : JNI_FALSE;
  });
}

JNIEXPORT void JNICALL
Java_ru_ozero_enginefptn_FptnNativeSniChecker_nativeDestroy(
    JNIEnv* env, jobject thiz, jlong native_handle) {
  auto* checker = reinterpret_cast<NativeSniChecker*>(native_handle);
  delete checker;
}

}  // extern "C"
