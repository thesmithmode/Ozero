#pragma once

#include <jni.h>

#include <stdexcept>
#include <string>

namespace fptn::wrapper::jni {

class UtfChars {
 public:
  UtfChars(JNIEnv* env, jstring value) : env_(env), value_(value) {
    if (value_) {
      chars_ = env_->GetStringUTFChars(value_, nullptr);
    }
  }
  UtfChars(const UtfChars&) = delete;
  UtfChars& operator=(const UtfChars&) = delete;
  ~UtfChars() {
    if (chars_) env_->ReleaseStringUTFChars(value_, chars_);
  }
  const char* get() const { return chars_; }

 private:
  JNIEnv* env_;
  jstring value_;
  const char* chars_ = nullptr;
};

inline std::string read_string(JNIEnv* env, jstring value, bool optional = false) {
  if (env->ExceptionCheck()) throw std::runtime_error("JNI exception pending");
  if (!value && optional) return {};
  UtfChars chars(env, value);
  if (!chars.get() || env->ExceptionCheck()) throw std::runtime_error("JNI string unavailable");
  return std::string(chars.get());
}

template <typename T>
class LocalRef {
 public:
  explicit LocalRef(JNIEnv* env) : env_(env) {}
  LocalRef(const LocalRef&) = delete;
  LocalRef& operator=(const LocalRef&) = delete;
  ~LocalRef() {
    if (value_) env_->DeleteLocalRef(value_);
  }
  void reset(T value) { value_ = value; }
  T get() const { return value_; }

 private:
  JNIEnv* env_;
  T value_ = nullptr;
};

// A real JNI allocation failure already has a pending JVM exception. Never
// clear or replace it; only use a generic Java exception for native failures.
inline void report_failure(JNIEnv* env) noexcept {
  try {
    if (env->ExceptionCheck()) return;
    LocalRef<jclass> type(env);
    type.reset(env->FindClass("java/lang/IllegalStateException"));
    if (!type.get() || env->ExceptionCheck()) return;
    env->ThrowNew(type.get(), "FPTN native operation failed");
  } catch (...) {
    // The JNI implementation does not throw C++ exceptions. Guard the boundary
    // even if an injected host implementation fails while reporting an error.
  }
}

template <typename Result, typename Action>
Result call(JNIEnv* env, Result fallback, Action&& action) noexcept {
  try {
    if (env->ExceptionCheck()) return fallback;
    return action();
  } catch (...) {
    report_failure(env);
    return fallback;
  }
}

template <typename Result, typename Action>
Result try_check(JNIEnv* env, Result fallback, Action&& action) noexcept {
  try {
    if (env->ExceptionCheck()) return fallback;
    return action();
  } catch (...) {
    // SNI verification is a Boolean result; ordinary native failure is false.
    // If JNI raised a Java exception, leave it untouched for the JVM.
    return fallback;
  }
}
}  // namespace fptn::wrapper::jni
