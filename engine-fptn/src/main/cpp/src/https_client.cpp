#include <jni.h>

#include "censorship_strategy.h"
#include "jni_boundary.h"
#include "wrappers/utils/utils.h"
#include "wrappers/wrapper_https_client/wrapper_https_client.h"
#include "wrappers/wrapper_websocket_client/wrapper_websocket_client.h"
#include "fptn-protocol-lib/https/obfuscator/methods/tls/tls_obfuscator.h"

namespace {
jobject create_response(JNIEnv* env,
    const std::string& response_body,
    int code,
    const std::string& error_message) {
  using fptn::wrapper::jni::LocalRef;
  LocalRef<jclass> clazz(env);
  LocalRef<jstring> body(env);
  LocalRef<jstring> error(env);

  clazz.reset(env->FindClass("ru/ozero/enginefptn/FptnNativeResponse"));
  if (!clazz.get() || env->ExceptionCheck()) throw std::runtime_error("Response class unavailable");
  jmethodID constructor = env->GetMethodID(
      clazz.get(), "<init>", "(ILjava/lang/String;Ljava/lang/String;)V");
  if (!constructor || env->ExceptionCheck()) throw std::runtime_error("Response constructor unavailable");
  body.reset(env->NewStringUTF(response_body.c_str()));
  if (!body.get() || env->ExceptionCheck()) throw std::runtime_error("Response body unavailable");
  error.reset(env->NewStringUTF(error_message.c_str()));
  if (!error.get() || env->ExceptionCheck()) throw std::runtime_error("Response error unavailable");
  jobject response = env->NewObject(clazz.get(), constructor, code, body.get(), error.get());
  if (!response || env->ExceptionCheck()) {
    if (response) env->DeleteLocalRef(response);
    throw std::runtime_error("Response object unavailable");
  }
  return response;
}
}  // namespace

using fptn::wrapper::WrapperHttpsClient;
namespace jni = fptn::wrapper::jni;

extern "C" JNIEXPORT jlong JNICALL
Java_ru_ozero_enginefptn_FptnNativeHttpsClient_nativeCreate(
    JNIEnv* env,
    jobject thiz,
    jstring host_param,
    jint port_param,
    jstring sni_param,
    jstring md5_fingerprint_param,
    jstring censorship_strategy_name_param) {
  (void)thiz;
  return jni::call<jlong>(env, 0, [&] {
    fptn::wrapper::init_logger();
    auto host = jni::read_string(env, host_param);
    auto sni = jni::read_string(env, sni_param);
    auto md5_fingerprint = jni::read_string(env, md5_fingerprint_param);
    const auto strategy_name = jni::read_string(env, censorship_strategy_name_param);
    const auto strategy = fptn::wrapper::ParseCensorshipStrategy(strategy_name);
    auto* https_client = new WrapperHttpsClient(env, nullptr,
        std::move(host), port_param, std::move(sni), std::move(md5_fingerprint), strategy);
    return reinterpret_cast<jlong>(https_client);
  });
}

extern "C" JNIEXPORT void JNICALL
Java_ru_ozero_enginefptn_FptnNativeHttpsClient_nativeDestroy(
    JNIEnv* env, jobject thiz, jlong native_handle) {
  (void)env;
  (void)thiz;

  auto* https_client = reinterpret_cast<WrapperHttpsClient*>(native_handle);
  if (https_client) {
    delete https_client;
  }
}

extern "C" JNIEXPORT jobject JNICALL
Java_ru_ozero_enginefptn_FptnNativeHttpsClient_nativeGet(
    JNIEnv* env,
    jobject thiz,
    jlong native_handle,
    jstring http_handle_param,
    jint timeout_param) {
  (void)thiz;
  return jni::call<jobject>(env, nullptr, [&] {
    const auto http_handle = jni::read_string(env, http_handle_param);
    auto* https_client = reinterpret_cast<WrapperHttpsClient*>(native_handle);
    if (https_client) {
      const auto resp = https_client->Get(http_handle, timeout_param);
      return create_response(env, resp.body, resp.code, resp.errmsg);
    }
    return create_response(env, "{}", 400, "Object is empty");
  });
}

extern "C" JNIEXPORT jobject JNICALL
Java_ru_ozero_enginefptn_FptnNativeHttpsClient_nativePost(
    JNIEnv* env,
    jobject thiz,
    jlong native_handle,
    jstring http_handle_param,
    jstring http_request_param,
    jint timeout_param) {
  (void)thiz;
  return jni::call<jobject>(env, nullptr, [&] {
    const auto http_handle = jni::read_string(env, http_handle_param);
    const auto http_request = jni::read_string(env, http_request_param);
    auto* https_client = reinterpret_cast<WrapperHttpsClient*>(native_handle);
    if (https_client) {
      const auto resp = https_client->Post(http_handle, http_request, timeout_param);
      return create_response(env, resp.body, resp.code, resp.errmsg);
    }
    return create_response(env, "{}", 400, "Object is empty");
  });
}
