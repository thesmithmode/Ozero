#pragma once

#include <cassert>
#include <cstdint>
#include <functional>
#include <new>
#include <semaphore>
#include <stdexcept>
#include <string>
#include <vector>

#define JNIEXPORT
#define JNICALL
using jint = int32_t;
using jlong = int64_t;
using jboolean = uint8_t;
using jbyte = int8_t;
using jsize = jint;
constexpr jint JNI_VERSION_1_6 = 0x10006, JNI_OK = 0, JNI_EDETACHED = -2, JNI_ABORT = 2;
constexpr jboolean JNI_TRUE = 1, JNI_FALSE = 0;

using Bytes = std::vector<jbyte>;
using Batch = std::vector<Bytes>;
struct Object {
  std::string text;
  Bytes bytes;
  Batch batch;
  int code = 0;
  std::string error;
};
using jobject = Object*;
using jclass = jobject;
using jstring = jobject;
using jbyteArray = jobject;
using jobjectArray = jobject;
using jweak = jobject;
using jmethodID = const char*;

struct JNIEnv {
  Object receiver;
  std::string fail;
  bool pending = false;
  int locals = 0, globals = 0, weak = 0, borrowed = 0, releases = 0;
  int opens = 0, socket_fd = -1, clears = 0, messages = 0;
  Batch received;
  int byte_requests = 0;
  jstring fail_utf_allocation = nullptr;
  std::binary_semaphore failed{0};
  std::function<void()> on_failure;

  jobject local(Object value = {}) {
    ++locals;
    return new Object(std::move(value));
  }
  void DeleteLocalRef(jobject obj) {
    if (obj) {
      --locals;
      delete obj;
    }
  }
  jobject NewGlobalRef(jobject obj) {
    if (fail == "global") return nullptr;
    ++globals;
    return new Object(*obj);
  }
  void DeleteGlobalRef(jobject obj) {
    --globals;
    delete obj;
  }
  jweak NewWeakGlobalRef(jobject obj) {
    ++weak;
    return obj;
  }
  void DeleteWeakGlobalRef(jweak obj) {
    assert(obj == &receiver);
    --weak;
  }
  const char* GetStringUTFChars(jstring value, void*) {
    if (!value) return nullptr;
    if (value == fail_utf_allocation) throw std::bad_alloc();
    ++borrowed;
    return value->text.c_str();
  }
  void ReleaseStringUTFChars(jstring value, const char* data) {
    if (data) {
      assert(data == value->text.c_str());
      --borrowed;
    }
  }
  void checkResponseFailure(const std::string& stage) {
    if (fail == "throw:" + stage) throw std::runtime_error(stage);
  }
  jclass FindClass(std::string name) {
    checkResponseFailure("class");
    assert(name == "[B" || name == "ru/ozero/enginefptn/FptnNativeResponse");
    return fail == name ? nullptr : local({name});
  }
  jclass GetObjectClass(jobject obj) {
    assert(obj == &receiver);
    return fail == "class" ? nullptr : local({"socket"});
  }
  jmethodID GetMethodID(jclass cls, const char* id, std::string signature) {
    std::string name(id);
    if (name == "<init>") {
      checkResponseFailure("constructor");
      assert(cls->text == "ru/ozero/enginefptn/FptnNativeResponse");
      assert(signature == "(ILjava/lang/String;Ljava/lang/String;)V");
    } else {
      assert(cls->text == "socket");
      assert(signature == (name == "onMessageImpl" ? "([[B)V" :
                           name == "onSocketOpenedImpl" ? "(I)V" : "()V"));
    }
    return fail == name ? nullptr : id;
  }
  jstring NewStringUTF(std::string value) {
    checkResponseFailure(value);
    return fail == "string:" + value ? nullptr : local({value});
  }
  jobject NewObject(jclass, std::string method, int code, jstring body, jstring error) {
    assert(method == "<init>");
    checkResponseFailure("object");
    if (!body || !error || fail == "object") return nullptr;
    return local({body->text, {}, {}, code, error->text});
  }
  jbyte* GetByteArrayElements(jbyteArray data, void*) {
    return fail == "buffer" ? nullptr : data->bytes.data();
  }
  void ReleaseByteArrayElements(jbyteArray data, jbyte* buffer, int mode) {
    assert(buffer == data->bytes.data() && mode == JNI_ABORT);
    ++releases;
  }
  jobjectArray NewObjectArray(jsize count, jclass type, jobject initial) {
    assert(type->text == "[B" && !initial);
    if (fail == "array_without_exception") return nullptr;
    if (fail == "array") {
      pending = true;
      return nullptr;
    }
    auto array = local();
    array->batch.resize(count);
    return array;
  }
  jbyteArray NewByteArray(jsize size) {
    if (fail == "bytes" || (fail == "second_bytes" && ++byte_requests == 2)) {
      pending = true;
      return nullptr;
    }
    auto data = local();
    data->bytes.resize(size);
    return data;
  }
  void SetByteArrayRegion(jbyteArray data, jsize offset, jsize size, const jbyte* bytes) {
    assert(offset == 0 && size == data->bytes.size());
    data->bytes.assign(bytes, bytes + size);
  }
  void SetObjectArrayElement(jobjectArray array, jsize index, jbyteArray data) {
    if (fail == "last_element" && index + 1 == array->batch.size()) {
      pending = true;
      return;
    }
    array->batch.at(index) = data->bytes;
  }
  void CallVoidMethod(jobject target, std::string method) {
    assert(target == &receiver);
    if (method == "onOpenImpl") ++opens;
    else {
      assert(method == "onFailureImpl");
      if (on_failure) on_failure();
      failed.release();
    }
    pending = fail == "callback";
  }
  void CallVoidMethod(jobject target, std::string method, jint fd) {
    assert(target == &receiver && method == "onSocketOpenedImpl");
    socket_fd = fd;
    pending = fail == "callback";
  }
  void CallVoidMethod(jobject target, std::string method, jobjectArray array) {
    assert(target == &receiver && method == "onMessageImpl");
    received = array->batch;
    ++messages;
    pending = fail == "callback";
  }
  bool ExceptionCheck() { return pending; }
  void ExceptionClear() {
    pending = false;
    ++clears;
  }
};

struct JavaVMAttachArgs {
  jint version;
  char* name;
  jobject group;
};
struct JavaVM {
  JNIEnv* env;
  int status = JNI_OK, attach = JNI_OK;
  int GetEnv(void** out, int version) {
    assert(version == JNI_VERSION_1_6);
    if (status == JNI_OK) *out = env;
    return status;
  }
  int AttachCurrentThreadAsDaemon(JNIEnv** out, JavaVMAttachArgs* args) {
    assert(!args->name && !args->group && args->version == JNI_VERSION_1_6);
    if (attach == JNI_OK) *out = env;
    return attach;
  }
};
