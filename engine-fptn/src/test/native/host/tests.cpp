#include "jnienv/jnienv.h"
#include "jni_boundary.h"
#include "censorship_strategy.h"
#include "wrappers/utils/utils.h"
#include "wrappers/wrapper_https_client/wrapper_https_client.h"
#include "wrappers/wrapper_websocket_client/wrapper_websocket_client.h"

extern "C" std::chrono::steady_clock::time_point __real__ZNSt6chrono3_V212steady_clock3nowEv();
extern "C" std::chrono::steady_clock::time_point __wrap__ZNSt6chrono3_V212steady_clock3nowEv() {
  return __real__ZNSt6chrono3_V212steady_clock3nowEv() +
      fptn::protocol::connection::strategies::offset;
}

// Each thread can fail one allocation without affecting cleanup or the next request.
extern "C" void* __real__Znwm(std::size_t);
extern "C" void* __wrap__Znwm(std::size_t size) {
  if (fixture::allocations_left >= 0 && fixture::allocations_left-- == 0) {
    fixture::allocation_failed = true;
    throw std::bad_alloc();
  }
  return __real__Znwm(size);
}

#define HTTP(method) Java_ru_ozero_enginefptn_FptnNativeHttpsClient_native##method
#define SNI(method) Java_ru_ozero_enginefptn_FptnNativeSniChecker_native##method
#define WS(method) Java_ru_ozero_enginefptn_FptnNativeWebSocket_native##method

extern "C" {
jint JNI_OnLoad(JavaVM*, void*);
void JNI_OnUnload(JavaVM*, void*);
jlong HTTP(Create)(JNIEnv*, jobject, jstring, jint, jstring, jstring, jstring);
jobject HTTP(Get)(JNIEnv*, jobject, jlong, jstring, jint);
jobject HTTP(Post)(JNIEnv*, jobject, jlong, jstring, jstring, jint);
void HTTP(Destroy)(JNIEnv*, jobject, jlong);
jlong SNI(Create)(JNIEnv*, jobject, jstring, jint, jstring, jstring);
jboolean SNI(CheckSni)(JNIEnv*, jobject, jlong, jstring);
void SNI(Destroy)(JNIEnv*, jobject, jlong);
jlong WS(CreateV2)(JNIEnv*, jobject, jstring, jint, jstring, jstring, jstring,
                   jstring, jstring, jstring, jstring, jstring);
jboolean WS(Run)(JNIEnv*, jobject, jlong);
jboolean WS(IsStarted)(JNIEnv*, jobject, jlong);
jboolean WS(Send)(JNIEnv*, jobject, jlong, jbyteArray, jlong);
jboolean WS(Stop)(JNIEnv*, jobject, jlong);
void WS(Destroy)(JNIEnv*, jobject, jlong);
}

namespace {
using namespace std::chrono_literals;
namespace api = fptn::protocol::https;
namespace transport = fptn::protocol::connection::strategies;
using Mode = api::CensorshipStrategy;
using Strategy = transport::ConnectionStrategy;
JNIEnv env;
JavaVM vm{&env};
Object host{"192.0.2.1"}, name{"example.invalid"}, fingerprint{"digest"}, mode{"OBFUSCATION"};

void testVm() {
  assert(getJniEnv() == &env);
  vm.status = JNI_EDETACHED;
  assert(getJniEnv() == &env);
  vm.attach = -1;
  assert(!getJniEnv());
  vm.status = -3;
  assert(!getJniEnv());
  vm.status = JNI_OK;
  assert(fptn::wrapper::jni::read_string(&env, nullptr, true).empty());
}

void testModes() {
  const std::pair<const char*, Mode> cases[] = {
    {"unknown", Mode::kSni},
    {"OBFUSCATION", Mode::kTlsObfuscator},
    {"SNI-REALITY", Mode::kSniRealityMode},
    {"SNI-REALITY-CHROME-149", Mode::kSniRealityModeChrome149},
    {"SNI-REALITY-CHROME-148", Mode::kSniRealityModeChrome148},
    {"SNI-REALITY-CHROME-147", Mode::kSniRealityModeChrome147},
    {"SNI-REALITY-CHROME-146", Mode::kSniRealityModeChrome146},
    {"SNI-REALITY-CHROME-145", Mode::kSniRealityModeChrome145},
    {"SNI-REALITY-FIREFOX-151", Mode::kSniRealityModeFirefox151},
    {"SNI-REALITY-FIREFOX-150", Mode::kSniRealityModeFirefox150},
    {"SNI-REALITY-FIREFOX-149", Mode::kSniRealityModeFirefox149},
    {"SNI-REALITY-YANDEX-26", Mode::kSniRealityModeYandex26_4},
    {"SNI-REALITY-YANDEX-26-4", Mode::kSniRealityModeYandex26_4},
    {"SNI-REALITY-YANDEX-26-3", Mode::kSniRealityModeYandex26_3},
    {"SNI-REALITY-YANDEX-25", Mode::kSniRealityModeYandex25},
    {"SNI-REALITY-YANDEX-24", Mode::kSniRealityModeYandex24},
    {"SNI-REALITY-SAFARI-26", Mode::kSniRealityModeSafari26_5},
    {"SNI-REALITY-SAFARI-26-5", Mode::kSniRealityModeSafari26_5},
    {"SNI-REALITY-SAFARI-26-4", Mode::kSniRealityModeSafari26_4},
  };
  for (auto [input, expected] : cases)
    assert(fptn::wrapper::ParseCensorshipStrategy(input) == expected);
}

void expectResponse(jobject result, int status, std::string body, std::string error) {
  assert(result && result->code == status && result->text == body && result->error == error);
  env.DeleteLocalRef(result);
  assert(env.locals == 0);
}

void expectJavaFailure() {
  assert(env.pending && env.exception_type == "java/lang/IllegalStateException");
  assert(env.exception_message == "FPTN native operation failed");
  assert(!env.borrowed && !env.locals && !env.weak);
  env.ExceptionClear();
}

void testLoggerRetry() {
  auto native_failure = [](auto create) {
    fixture::allocation_failed = false;
    fixture::allocations_left = 0;
    assert(!create());
    assert(fixture::allocation_failed && !fptn::logger::initializations);
    expectJavaFailure();
  };
  native_failure([] { return HTTP(Create)(&env, nullptr, &host, 443, &name, &fingerprint, &mode); });
  native_failure([] { return SNI(Create)(&env, nullptr, &host, 443, &fingerprint, &mode); });
  native_failure([] {
    return WS(CreateV2)(&env, &env.receiver, &host, 443, &host, &host, &name, &name,
                       &fingerprint, &name, &mode, nullptr);
  });
  assert(fptn::wrapper::init_logger() && fptn::logger::initializations == 1);
}

void testHttpTransportFailures() {
  auto create = [] { return HTTP(Create)(&env, nullptr, &host, 443, &name, &fingerprint, &mode); };
  api::fail_constructor = true;
  assert(!create());
  expectJavaFailure();
  api::fail_constructor = false;
  auto handle = create();
  assert(handle);
  Object path{"/example"}, body{"[]"};
  api::response = {201, "done", ""};
  for (bool post : {false, true}) {
    auto request = [&] {
      return post ? HTTP(Post)(&env, nullptr, handle, &path, &body, 5)
                  : HTTP(Get)(&env, nullptr, handle, &path, 5);
    };
    api::throw_download = true;
    assert(!request());
    expectJavaFailure();
    api::throw_download = false;
    expectResponse(request(), 201, "done", "");
  }
  HTTP(Destroy)(&env, nullptr, handle);
}

void testHttp() {
  Object path{"/example"}, body{"[]"};
  auto handle = HTTP(Create)(&env, nullptr, &host, 443, &name, &fingerprint, &mode);
  assert(handle && api::endpoint.host == host.text && api::endpoint.port == 443);
  assert(api::endpoint.sni == name.text && api::endpoint.fingerprint == fingerprint.text);
  assert(api::endpoint.strategy == Mode::kTlsObfuscator);
  api::response = {200, "ok", ""};
  expectResponse(HTTP(Get)(&env, nullptr, handle, &path, 8), 200, "ok", "");
  assert(api::path == path.text && api::timeout == 8);
  api::response = {503, "{}", "offline"};
  expectResponse(HTTP(Post)(&env, nullptr, handle, &path, &body, 7), 503, "{}", "offline");
  assert(api::payload == body.text && api::content_type == "application/json");
  assert(api::path == path.text && api::timeout == 7);
  for (auto fault : {"ru/ozero/enginefptn/FptnNativeResponse", "<init>", "string:{}",
                     "string:offline", "object"}) {
    env.fail = fault;
    assert(!HTTP(Get)(&env, nullptr, handle, &path, 1));
    expectJavaFailure();
  }
  env.fail.clear();
  // A JNI allocation can fail even for an empty response field. The next
  // request must still be able to construct an independent response.
  for (auto response : {api::Response{204, "", ""}, api::Response{200, "data", ""}}) {
    api::response = response;
    env.fail = "string:";
    assert(!HTTP(Get)(&env, nullptr, handle, &path, 8));
    expectJavaFailure();
    env.fail.clear();
    expectResponse(HTTP(Get)(&env, nullptr, handle, &path, 8), response.code, response.body, "");
  }
  HTTP(Destroy)(&env, nullptr, handle);
  HTTP(Destroy)(&env, nullptr, 0);
  expectResponse(HTTP(Get)(&env, nullptr, 0, &path, 1), 400, "{}", "Object is empty");
  expectResponse(HTTP(Post)(&env, nullptr, 0, &path, &body, 1), 400, "{}", "Object is empty");
}

void testInputConversionFailures() {
  Object ipv4{"192.0.2.2"}, ipv6{"2001:db8::2"}, token{"fixture"}, version{"1"}, strategy{"default"};
  auto socket = [&] {
    return WS(CreateV2)(&env, &env.receiver, &host, 443, &ipv4, &ipv6, &name, &token,
                        &fingerprint, &version, &mode, &strategy);
  };
  auto client = [&] { return HTTP(Create)(&env, nullptr, &host, 443, &name, &fingerprint, &mode); };
  for (auto input : {&host, &ipv4, &ipv6, &name, &token, &fingerprint, &version, &mode, &strategy}) {
    env.fail_utf_allocation = input;
    assert(!socket() && env.pending && !env.borrowed && !env.locals && !env.weak);
    env.ExceptionClear();
    env.fail_utf_allocation = nullptr;
  }
  const auto ws = socket();
  assert(ws && env.weak == 1);
  WS(Destroy)(&env, nullptr, ws);
  auto native_fails = [](jstring input, auto action) {
    env.fail_utf_allocation = input;
    assert(!action());
    expectJavaFailure();
    env.fail_utf_allocation = nullptr;
  };
  for (auto input : {&host, &name, &fingerprint, &mode}) native_fails(input, client);
  const auto handle = client();
  Object path{"/example"}, body{"[]"};
  auto post = [&] { return HTTP(Post)(&env, nullptr, handle, &path, &body, 5); };
  native_fails(&path, [&] { return HTTP(Get)(&env, nullptr, handle, &path, 5); });
  native_fails(&path, post);
  native_fails(&body, post);
  api::response = {201, "done", ""};
  expectResponse(post(), 201, "done", "");
  HTTP(Destroy)(&env, nullptr, handle);
}

void testResponseConstructionRecovery() {
  Object path{"/example"}, body{"[]"};
  const auto handle = HTTP(Create)(&env, nullptr, &host, 443, &name, &fingerprint, &mode);
  assert(handle);
  api::response = {503, "partial", "offline"};
  for (bool post : {false, true}) {
    auto request = [&] {
      return post ? HTTP(Post)(&env, nullptr, handle, &path, &body, 5)
                  : HTTP(Get)(&env, nullptr, handle, &path, 5);
    };
    for (auto stage : {"class", "constructor", "partial", "offline", "object"}) {
      env.fail = std::string("throw:") + stage;
      assert(!request());
      expectJavaFailure();
      env.fail.clear();
      expectResponse(request(), 503, "partial", "offline");

      const auto calls = env.throw_calls;
      env.fail = std::string("pending:") + stage;
      assert(!request());
      assert(env.pending && env.exception_type == "java/lang/OutOfMemoryError");
      assert(env.exception_message == "response allocation failed in JVM");
      assert(!env.locals && !env.borrowed && env.throw_calls == calls);
      env.ExceptionClear();
      env.fail.clear();
      expectResponse(request(), 503, "partial", "offline");
    }
  }
  HTTP(Destroy)(&env, nullptr, handle);
}

void testBorrowedStringCopyFailureRecovery() {
  Object long_host{std::string(128, 'h')};
  Object long_path{std::string(128, 'p')};
  Object long_body{std::string(128, 'b')};
  auto create_http = [&] { return HTTP(Create)(&env, nullptr, &long_host, 443, &name, &fingerprint, &mode); };
  auto create_sni = [&] { return SNI(Create)(&env, nullptr, &long_host, 443, &fingerprint, &mode); };
  auto fail_copy = [](auto action, int position) {
    fixture::allocation_failed = false;
    fixture::allocations_left = position;
    const auto result = action();
    fixture::allocations_left = -1;
    assert(fixture::allocation_failed && !result);
    assert(!env.borrowed);
  };

  fail_copy(create_http, 0);
  expectJavaFailure();
  fail_copy(create_sni, 0);
  expectJavaFailure();

  const auto http = create_http();
  const auto sni = create_sni();
  assert(http && sni);
  auto post = [&] { return HTTP(Post)(&env, nullptr, http, &long_path, &long_body, 5); };
  for (int position : {0, 1}) {
    fail_copy(post, position);
    expectJavaFailure();
  }
  fail_copy([&] { return SNI(CheckSni)(&env, nullptr, sni, &long_path); }, 0);
  assert(!env.pending);
  api::response = {200, "ok", ""};
  expectResponse(post(), 200, "ok", "");
  assert(SNI(CheckSni)(&env, nullptr, sni, &name));
  HTTP(Destroy)(&env, nullptr, http);
  SNI(Destroy)(&env, nullptr, sni);
}

void testPendingJniFailures() {
  auto create = [] { return HTTP(Create)(&env, nullptr, &host, 443, &name, &fingerprint, &mode); };
  auto create_sni = [] { return SNI(Create)(&env, nullptr, &host, 443, &fingerprint, &mode); };
  const auto calls = env.throw_calls;
  auto pending = [&](jstring input, auto action) {
    env.fail_utf_pending = input;
    assert(!action());
    assert(env.pending && env.exception_type == "java/lang/OutOfMemoryError");
    assert(env.exception_message == "fixture pending JNI failure");
    assert(!env.borrowed && !env.locals && env.throw_calls == calls);
    env.fail_utf_pending = nullptr;
    env.ExceptionClear();
  };
  for (auto input : {&host, &name, &fingerprint, &mode}) pending(input, create);
  for (auto input : {&host, &fingerprint, &mode}) pending(input, create_sni);
  const auto http = create();
  const auto sni = create_sni();
  Object path{"/example"}, body{"[]"};
  pending(&path, [&] { return HTTP(Get)(&env, nullptr, http, &path, 5); });
  pending(&body, [&] { return HTTP(Post)(&env, nullptr, http, &path, &body, 5); });
  pending(&name, [&] { return SNI(CheckSni)(&env, nullptr, sni, &name); });
  env.pending = true;
  env.exception_message = "existing exception";
  assert(!create() && !create_sni());
  assert(!HTTP(Get)(&env, nullptr, http, &path, 5));
  assert(!HTTP(Post)(&env, nullptr, http, &path, &body, 5));
  assert(!SNI(CheckSni)(&env, nullptr, sni, &name));
  assert(env.pending && env.exception_message == "existing exception" && env.throw_calls == calls);
  env.ExceptionClear();

  api::response = {200, "ok", ""};
  expectResponse(HTTP(Get)(&env, nullptr, http, &path, 5), 200, "ok", "");
  assert(SNI(CheckSni)(&env, nullptr, sni, &name));
  HTTP(Destroy)(&env, nullptr, http);
  SNI(Destroy)(&env, nullptr, sni);
}

void testSniCreateFailureRecovery() {
  auto create = [] { return SNI(Create)(&env, nullptr, &host, 443, &fingerprint, &mode); };
  api::fail_constructor = true;
  assert(!create());
  expectJavaFailure();
  api::fail_constructor = false;
  for (auto input : {&host, &fingerprint, &mode}) {
    env.fail_utf_allocation = input;
    assert(!create());
    expectJavaFailure();
    env.fail_utf_allocation = nullptr;
  }
  auto handle = create();
  assert(handle);
  const auto calls = env.throw_calls;
  env.fail_utf_allocation = &name;
  assert(!SNI(CheckSni)(&env, nullptr, handle, &name));
  assert(!env.borrowed && !env.pending && env.throw_calls == calls);
  env.fail_utf_allocation = nullptr;
  api::response = {200, "ok", ""};
  assert(SNI(CheckSni)(&env, nullptr, handle, &name));
  SNI(Destroy)(&env, nullptr, handle);
}

void testSni() {
  assert(!SNI(CheckSni)(&env, nullptr, 0, &name));
  auto handle = SNI(Create)(&env, nullptr, &host, 8443, &fingerprint, &mode);
  assert(handle && api::endpoint.strategy == Mode::kTlsObfuscator);
  auto check = [&] { return SNI(CheckSni)(&env, nullptr, handle, &name); };
  api::fail_constructor = true;
  assert(!check() && !env.borrowed);
  api::fail_constructor = false;
  api::fail_handshake = true;
  assert(!check() && !env.borrowed);
  api::fail_handshake = false;
  api::handshake = false;
  auto before = api::downloads;
  assert(!check() && api::downloads == before);
  api::handshake = true;
  api::fail_after_handshake = true;
  assert(!check() && !env.borrowed && api::downloads == before);
  api::fail_after_handshake = false;
  api::fail_constructor = false;
  api::response = {404, "", "missing"};
  assert(!check());
  api::response = {200, "data", ""};
  assert(check() && api::downloads == before + 2);
  assert(api::endpoint.sni == name.text && api::endpoint.port == 8443);
  assert(api::endpoint.fingerprint == fingerprint.text && api::endpoint.strategy == Mode::kSni);
  assert(api::path == "/api/v1/test/file.bin" && api::timeout == 15);
  api::throw_download = true;
  assert(!check());
  SNI(Destroy)(&env, nullptr, handle);
  SNI(Destroy)(&env, nullptr, 0);
  api::throw_download = false;
}

void testSniAllocationFailures() {
  Object server{"long-server-name.example.invalid"}, digest{std::string(32, 'f')};
  auto handle = SNI(Create)(&env, nullptr, &server, 443, &digest, &mode);
  auto check = [&] { return SNI(CheckSni)(&env, nullptr, handle, &name); };
  for (auto status : {200, 503}) {
    for (bool handshake : {false, true}) {
      api::handshake = handshake;
      api::response = {status, std::string(128, 'x'), ""};
      bool expected = handshake && status == 200;
      for (int position = 0; ; ++position) {
        assert(position < 64);
        fixture::allocation_failed = false;
        fixture::fail_sni_allocation = position;
        const bool success = check();
        fixture::allocations_left = -1;
        assert(!env.borrowed && success == (expected && !fixture::allocation_failed));
        if (!fixture::allocation_failed) break;
        assert(check() == expected && !env.borrowed);
        assert(api::endpoint.host == server.text && api::endpoint.fingerprint == digest.text);
      }
    }
  }
  SNI(Destroy)(&env, nullptr, handle);
  handle = SNI(Create)(&env, nullptr, &host, 443, nullptr, &mode);
  api::response = {200, "", ""};
  assert(check() && api::endpoint.fingerprint.empty());
  SNI(Destroy)(&env, nullptr, handle);
}

void testHttpAllocationFailures() {
  const std::string path(128, 'p'), body(1024, 'b');
  api::response = {202, std::string(512, 'x'), std::string(64, 'e')};
  fptn::wrapper::WrapperHttpsClient client(&env, nullptr, host.text, 443, name.text,
                                         fingerprint.text, Mode::kSni);
  for (bool post : {false, true}) {
    auto request = [&] { return post ? client.Post(path, body, 15) : client.Get(path, 15); };
    auto verify = [&](const api::Response& response) {
      assert(response.code == 202 && response.body == api::response.body);
      assert(response.errmsg == api::response.errmsg && api::path == path && api::timeout == 15);
      if (post) assert(api::payload == body && api::content_type == "application/json");
    };
    for (int position = 0; ; ++position) {
      assert(position < 32);
      fixture::allocation_failed = false;
      fixture::allocations_left = position;
      try {
        const auto response = request();
        fixture::allocations_left = -1;
        assert(!fixture::allocation_failed && position > 0);
        verify(response);
        break;
      } catch (const std::bad_alloc&) {
        fixture::allocations_left = -1;
        assert(fixture::allocation_failed);
        verify(request());
      }
    }
  }
}

jlong socketHandle(std::string strategy, jstring address = &host) {
  Object ipv4{"192.0.2.2"}, ipv6{"2001:db8::1"}, credential{"fixture"}, version{"1"};
  Object connection{strategy};
  auto handle = WS(CreateV2)(&env, &env.receiver, address, 443, &ipv4, &ipv6, &name,
                             &credential, &fingerprint, &version, &mode, &connection);
  assert(handle && env.weak == 1 && env.borrowed == 0);
  assert(!WS(IsStarted)(&env, nullptr, handle));
  assert(WS(Run)(&env, nullptr, handle));
  return handle;
}

void testSend(jlong handle) {
  Object data;
  data.bytes.resize(21);
  data.bytes.front() = 0x45;
  data.bytes[3] = 20;
  data.bytes[19] = -1;
  auto send = [&](int size) { return WS(Send)(&env, nullptr, handle, &data, size); };
  assert(!WS(Send)(nullptr, nullptr, handle, &data, 20));
  assert(!WS(Send)(&env, nullptr, handle, nullptr, 20));
  env.fail = "buffer";
  assert(!send(20) && env.releases == 0);
  env.fail.clear();
  const auto borrows = env.byte_borrows;
  assert(!send(0) && !send(-1) && !send(22));
  assert(env.byte_borrows == borrows);
  env.fail = "buffer_pending";
  assert(!send(20) && env.pending && env.releases == 0);
  env.ExceptionClear();
  env.fail.clear();
  assert(!send(1));
  for (int fault : {1, 2}) {
    transport::send_error = fault;
    assert(!send(20));
  }
  transport::send_error = 0;
  assert(send(20) && env.releases == 4);
  assert(transport::sent == api::net::IPPacketData(data.bytes.begin(), data.bytes.end() - 1));
  assert(WS(Stop)(&env, nullptr, handle));
  assert(!send(20) && env.releases == 5);
}

void testCallbacks() {
  const auto& callbacks = transport::config.common;
  auto receive = callbacks.recv_ip_packet_batch_callback;
  using Packet = api::net::IPPacket;
  auto first = std::make_shared<Packet>(api::net::IPPacketData{0, 255});
  auto second = std::make_shared<Packet>(api::net::IPPacketData{2, 3});
  api::net::BatchIPPacketPtr packets{nullptr, first, std::make_shared<Packet>(), second};
  receive({});
  vm.status = -1;
  receive(packets);
  callbacks.on_socket_opened_callback(99);
  vm.status = JNI_OK;
  for (auto fault : {"class", "onMessageImpl", "[B", "global"}) {
    env.fail = fault;
    receive(packets);
    assert(!env.messages && !env.locals && !env.globals);
  }
  env.fail = "class";
  callbacks.on_socket_opened_callback(99);
  assert(env.socket_fd == -1);
  env.fail.clear();
  receive({nullptr, std::make_shared<Packet>()});
  assert(env.globals == 1 && env.messages == 0);
  env.fail = "array_without_exception";
  const auto before = env.clears;
  receive(packets);
  assert(!env.messages && !env.pending && !env.locals && env.clears == before);
  for (auto fault : {"array", "bytes", "second_bytes", "last_element"}) {
    env.fail = fault;
    env.byte_requests = 0;
    auto clears = env.clears;
    receive(packets);
    assert(!env.messages && !env.pending && !env.locals && env.clears == clears + 1);
  }
  auto clears = env.clears;
  env.fail = "callback";
  receive(packets);
  callbacks.on_socket_opened_callback(42);
  callbacks.on_connected_callback();
  callbacks.on_connected_callback();
  assert(env.opens == 1 && env.socket_fd == 42 && env.clears == clears + 3 && !env.pending);
  assert(env.messages == 1 && env.received == Batch({{0, -1}, {2, 3}}));
  env.fail.clear();
  receive({second});
  assert(env.messages == 2 && env.received == Batch({{2, 3}}));
}

void testSockets() {
  const std::pair<const char*, Strategy> cases[] = {
    {"default", Strategy::kSingleRollingTunnel},
    {"dual-rolling-tunnel", Strategy::kDualRollingTunnel},
    {"triple-rolling-tunnel", Strategy::kTripleRollingTunnel},
    {"browser-mimicry", Strategy::kBrowserMimicry}
  };
  for (auto [input, expected] : cases) {
    auto handle = socketHandle(input);
    assert(transport::started.try_acquire_for(3s));
    assert(!WS(Run)(&env, nullptr, handle));
    assert(WS(IsStarted)(&env, nullptr, handle));
    assert(transport::selected == expected);
    auto& config = transport::config.common;
    assert(config.server_ip.text == host.text && config.server_port == 443);
    assert(config.sni == name.text && config.md5_fingerprint == fingerprint.text);
    assert(config.client_version == "1" && config.censorship_strategy == Mode::kTlsObfuscator);
    assert(config.tun_interface_address_ipv4.text == "192.0.2.2");
    assert(config.tun_interface_address_ipv6.text == "2001:db8::1");
    if (expected == Strategy::kSingleRollingTunnel) {
      testCallbacks();
      testSend(handle);
      config.on_connected_callback();
      config.recv_ip_packet_batch_callback({std::make_shared<api::net::IPPacket>()});
      assert(env.opens == 1 && env.messages == 2);
    }
    assert(WS(Stop)(&env, nullptr, handle));
    assert(!WS(IsStarted)(&env, nullptr, handle));
    WS(Destroy)(&env, nullptr, handle);
    WS(Destroy)(&env, nullptr, handle);
    assert(!WS(Run)(&env, nullptr, handle));
    assert(!WS(Stop)(&env, nullptr, handle));
    assert(!WS(IsStarted)(&env, nullptr, handle));
    assert(!WS(Send)(&env, nullptr, handle, nullptr, 0));
    assert(!env.globals && !env.weak && !env.locals);
  }
}

void testUnavailableCallbacks() {
  const auto opens = env.opens;
  const auto fd = env.socket_fd;
  for (std::string fault : {"vm", "class", "onOpenImpl"}) {
    auto handle = socketHandle("");
    assert(transport::started.try_acquire_for(3s));
    auto& config = transport::config.common;
    env.fail = fault;
    if (fault == "vm") vm.status = -1;
    config.on_connected_callback();
    vm.status = JNI_OK;
    env.fail = "onSocketOpenedImpl";
    config.on_socket_opened_callback(77);
    env.fail.clear();
    config.on_connected_callback();
    assert(env.opens == opens && env.socket_fd == fd);
    assert(!env.locals && !env.pending);
    WS(Destroy)(&env, nullptr, handle);
    assert(!env.weak);
  }
}

void testRestartAndPendingSend() {
  auto handle = socketHandle("");
  assert(transport::started.try_acquire_for(3s));
  Object packet;
  packet.bytes.resize(20);
  packet.bytes.front() = 0x45;
  packet.bytes[3] = 20;
  transport::sent.clear();
  transport::ready = false;
  assert(!WS(IsStarted)(&env, nullptr, handle));
  assert(!WS(Send)(&env, nullptr, handle, &packet, 20));
  assert(transport::sent.empty());
  assert(WS(Stop)(&env, nullptr, handle));
  transport::ready = true;
  assert(WS(Run)(&env, nullptr, handle));
  assert(transport::started.try_acquire_for(3s));
  assert(WS(IsStarted)(&env, nullptr, handle));
  assert(WS(Send)(&env, nullptr, handle, &packet, 20));
  assert(transport::sent.size() == 20);
  const auto opens = env.opens;
  transport::config.common.on_connected_callback();
  assert(env.opens == opens + 1 && !env.pending);
  WS(Destroy)(&env, nullptr, handle);
}

void testFactoryFailures() {
  transport::fail_factory = true;
  for (auto strategy : {"default", "dual-rolling-tunnel", "triple-rolling-tunnel",
                        "browser-mimicry"}) {
    const auto attempts = transport::attempts;
    auto handle = socketHandle(strategy);
    assert(env.failed.try_acquire_for(3s));
    assert(!WS(IsStarted)(&env, nullptr, handle));
    WS(Destroy)(&env, nullptr, handle);
    assert(transport::attempts == attempts && !env.weak && !env.locals);
  }
  transport::fail_factory = false;
}

void testConfigAllocationRecovery() {
  const auto originalName = name.text;
  const auto originalFingerprint = fingerprint.text;
  name.text = "long-name-for-config.example.invalid";
  fingerprint.text = "0123456789abcdef0123456789abcdef";
  for (int position = 0; position < 32; ++position) {
    fixture::fail_config_allocation = position;
    fixture::allocation_failed = false;
    transport::attempts = 0;
    auto handle = socketHandle("");
    assert(transport::started.try_acquire_for(3s));
    // The failed construction is retried and only a complete client starts.
    assert(transport::attempts == 1 && WS(IsStarted)(&env, nullptr, handle));
    assert(transport::config.common.sni == name.text);
    assert(transport::config.common.md5_fingerprint == fingerprint.text);
    WS(Destroy)(&env, nullptr, handle);
    assert(!env.weak && !env.borrowed && !env.failed.try_acquire());
    if (!fixture::allocation_failed) {
      assert(position >= 2);
      name.text = originalName;
      fingerprint.text = originalFingerprint;
      return;
    }
  }
  assert(false && "config never completed without an allocation fault");
}

void testWorkerStartupRecovery() {
  Object ipv4{"192.0.2.2"}, ipv6{"2001:db8::1"}, credential{"fixture"}, version{"1"};
  auto handle = WS(CreateV2)(&env, &env.receiver, &host, 443, &ipv4, &ipv6, &name,
                             &credential, &fingerprint, &version, &mode, nullptr);
  assert(handle && env.weak == 1 && !env.borrowed);
  fixture::allocations_left = 0;
  assert(!WS(Run)(&env, nullptr, handle) && env.pending);
  env.ExceptionClear();
  assert(!WS(IsStarted)(&env, nullptr, handle));
  // Start's thread allocation failure must leave the same owner retryable.
  int validations = 0;
  fixture::before_validation = [&] {
    if (++validations == 1) throw std::runtime_error("validation unavailable");
  };
  assert(WS(Run)(&env, nullptr, handle));
  assert(transport::started.try_acquire_for(3s));
  assert(validations == 2 && WS(IsStarted)(&env, nullptr, handle));
  fixture::before_validation = {};
  Object frame;
  frame.bytes.resize(20);
  frame.bytes[0] = 0x45;
  frame.bytes[3] = 20;
  transport::sent.clear();
  const auto releases = env.releases;
  fixture::before_parse = [] { throw std::runtime_error("parse failed"); };
  assert(!WS(Send)(&env, nullptr, handle, &frame, 20));
  assert(transport::sent.empty() && env.releases == releases + 1);
  fixture::before_parse = {};
  assert(WS(Send)(&env, nullptr, handle, &frame, 20));
  assert(transport::sent == api::net::IPPacketData(frame.bytes.begin(), frame.bytes.end()));
  assert(env.releases == releases + 2);
  WS(Destroy)(&env, nullptr, handle);
  assert(!env.weak && !env.failed.try_acquire());
}

void testExpandedConfigRecovery() {
  const std::string ipv6 = "2001:0db8:0000:0000:0000:0000:0000:0001";
  const std::string version = "1.0.0-android-development";
  for (auto strategy : {Strategy::kDualRollingTunnel, Strategy::kTripleRollingTunnel,
                        Strategy::kBrowserMimicry}) {
    fptn::wrapper::WrapperWebsocketClient client(&env.receiver, host.text, 443,
        "192.0.2.2", ipv6, name.text, "fixture", fingerprint.text, version, Mode::kSni, strategy);
    for (int position = 0; ; ++position) {
      assert(position < 32);
      fixture::fail_config_allocation = position;
      fixture::allocation_failed = false;
      transport::attempts = 0;
      assert(client.Start() && transport::started.try_acquire_for(3s));
      assert(client.IsStarted() && transport::attempts == 1);
      assert(transport::selected == strategy);
      assert(transport::config.common.client_version == version);
      assert(transport::config.common.tun_interface_address_ipv6.text == ipv6);
      assert(client.Stop() && !client.IsStarted() && !env.failed.try_acquire());
      if (!fixture::allocation_failed) break;
    }
  }
}

void testReconnectWindow() {
  transport::attempts = 0;
  transport::expire_window = true;
  auto handle = socketHandle("");
  // The first failure is outside the window. A fresh budget permits the
  // second failure and one more attempt, which connects.
  assert(transport::started.try_acquire_for(3s));
  assert(transport::attempts == 3 && WS(IsStarted)(&env, nullptr, handle));
  assert(WS(Stop)(&env, nullptr, handle));
  WS(Destroy)(&env, nullptr, handle);
  transport::expire_window = false;
  assert(!env.weak && !env.failed.try_acquire());

  transport::null_factory = true;
  handle = socketHandle("");
  assert(env.failed.try_acquire_for(3s));
  assert(transport::attempts == 3);
  assert(!WS(IsStarted)(&env, nullptr, handle));
  WS(Destroy)(&env, nullptr, handle);
  transport::null_factory = false;
}

void testFailureDeliveryUnavailable() {
  transport::retry = true;
  for (std::string fault : {"vm", "class", "onFailureImpl"}) {
    std::promise<void> exited;
    auto done = exited.get_future();
    transport::worker_exited = &exited;
    transport::attempts = 0;
    env.fail = fault;
    if (fault == "vm") vm.status = -1;
    auto handle = socketHandle("");
    assert(done.wait_for(3s) == std::future_status::ready);
    assert(!env.failed.try_acquire() && transport::attempts == 2);
    assert(!WS(IsStarted)(&env, nullptr, handle));
    vm.status = JNI_OK;
    env.fail.clear();
    WS(Destroy)(&env, nullptr, handle);
    transport::worker_exited = nullptr;
    assert(!env.weak && !env.locals && !env.pending);
  }
  transport::retry = false;
}

void testSendDuringStartupAndStop() {
  // Drive the wrapper directly as the Android proxy serializes JNI calls.
  // Pause before a transport exists, then stop after parsing a valid frame
  // begins but before it can be handed to the active transport.
  fptn::wrapper::WrapperWebsocketClient client(&env.receiver, host.text, 443,
      "192.0.2.2", "2001:db8::1", name.text, "fixture", fingerprint.text, "1",
      Mode::kSni, Strategy::kSingleRollingTunnel);
  api::net::IPPacketData frame(20);
  frame[0] = 0x45;
  frame[3] = 20;
  std::binary_semaphore validating{0}, resume{0};
  fixture::before_validation = [&] {
    validating.release();
    resume.acquire();
  };
  transport::sent.clear();
  assert(client.Start() && validating.try_acquire_for(3s));
  assert(!client.IsStarted() && !client.Send(frame) && transport::sent.empty());
  resume.release();
  assert(transport::started.try_acquire_for(3s));
  fixture::before_validation = {};
  fixture::before_parse = [&] { assert(client.Stop()); };
  assert(!client.Send(frame) && transport::sent.empty());
  fixture::before_parse = {};
  assert(!client.IsStarted());
  assert(client.Start() && transport::started.try_acquire_for(3s));
  assert(client.Send(frame) && transport::sent == frame);
  assert(client.Stop());
}

void testCancelDuringAddressValidation() {
  fptn::wrapper::WrapperWebsocketClient client(&env.receiver, host.text, 443,
      "192.0.2.2", "2001:db8::1", name.text, "fixture", fingerprint.text, "1",
      Mode::kSni, Strategy::kSingleRollingTunnel);
  std::promise<void> exited;
  auto done = exited.get_future();
  const auto attempts = transport::attempts;
  fixture::before_validation = [&] {
    assert(client.Stop());
    exited.set_value_at_thread_exit();
  };
  assert(client.Start());
  assert(done.wait_for(3s) == std::future_status::ready);
  fixture::before_validation = {};
  assert(!client.IsStarted() && transport::attempts == attempts);
  assert(!env.failed.try_acquire() && !transport::started.try_acquire());
  assert(client.Start() && transport::started.try_acquire_for(3s));
  assert(client.IsStarted() && transport::attempts == attempts + 1);
  assert(client.Stop());
}

void testStopFromFailureCallback() {
  // The failure callback executes on the reconnect worker. Do not destroy
  // its Java owner or start a replacement until the detached worker exits.
  std::promise<void> exited;
  auto done = exited.get_future();
  transport::worker_exited = &exited;
  transport::retry = true;
  transport::attempts = 0;
  std::promise<jlong> published;
  auto id = published.get_future();
  env.on_failure = [&] {
    const auto handle = id.get();
    assert(!WS(IsStarted)(&env, nullptr, handle));
    WS(Destroy)(&env, nullptr, handle);
    assert(env.pending && env.weak == 1);
    env.ExceptionClear();
    assert(WS(Stop)(&env, nullptr, handle));
  };
  auto handle = socketHandle("");
  published.set_value(handle);
  assert(done.wait_for(3s) == std::future_status::ready);
  assert(env.failed.try_acquire() && transport::attempts == 2);
  assert(!env.locals && !env.pending);
  env.on_failure = {};
  transport::worker_exited = nullptr;
  transport::retry = false;
  assert(WS(Run)(&env, nullptr, handle));
  assert(transport::started.try_acquire_for(3s));
  assert(WS(IsStarted)(&env, nullptr, handle));
  WS(Destroy)(&env, nullptr, handle);
  assert(!env.weak && !env.failed.try_acquire());
}

void testWsNativeAdmissionAndOwnership() {
  auto create = [] {
    return WS(CreateV2)(&env, &env.receiver, &host, 443, &host, &host, &name, &name,
                        &fingerprint, &name, &mode, nullptr);
  };
  for (const auto* fault : {"weak", "weak_without_exception"}) {
    env.fail = fault;
    assert(!create() && env.pending && !env.weak && !env.borrowed && !env.locals);
    env.ExceptionClear();
    env.fail.clear();
  }
  env.pending = true;
  const auto clears = env.clears;
  assert(!create() && env.pending && env.clears == clears && !env.weak);
  env.ExceptionClear();
  for (int position = 0; position < 64; ++position) {
    fixture::allocations_left = position;
    fixture::allocation_failed = false;
    auto handle = create();
    fixture::allocations_left = -1;
    if (handle) {
      assert(!env.pending && env.weak == 1);
      WS(Destroy)(&env, nullptr, handle);
      break;
    }
    assert(fixture::allocation_failed && env.pending && !env.weak && !env.borrowed && !env.locals);
    env.ExceptionClear();
    assert(position < 63);
  }
  auto handle = socketHandle("");
  assert(transport::started.try_acquire_for(3s));
  transport::stop_error = 1;
  assert(!WS(Stop)(&env, nullptr, handle));
  WS(Destroy)(&env, nullptr, handle);
  assert(env.pending && env.weak == 1);
  env.ExceptionClear();
  transport::stop_error = 0;
  WS(Destroy)(&env, nullptr, handle);
  assert(!env.pending && !env.weak);

  const auto old_handle = create();
  assert(old_handle);
  WS(Destroy)(&env, nullptr, old_handle);
  const auto new_handle = create();
  assert(new_handle && new_handle != old_handle);
  // A delayed operation from the released handle must not start or destroy
  // the newly allocated owner, even if the allocator reused the same address.
  assert(!WS(Run)(&env, nullptr, old_handle));
  assert(!WS(Stop)(&env, nullptr, old_handle));
  WS(Destroy)(&env, nullptr, old_handle);
  assert(env.weak == 1);
  assert(WS(Run)(&env, nullptr, new_handle));
  WS(Destroy)(&env, nullptr, new_handle);
  assert(!env.pending && !env.weak);
}

void testFailures() {
  Object invalid{"invalid"};
  auto handle = socketHandle("", &invalid);
  assert(fptn::logger::invalid_ip.try_acquire_for(3s));
  assert(!WS(IsStarted)(&env, nullptr, handle));
  WS(Destroy)(&env, nullptr, handle);

  transport::retry = true;
  transport::attempts = 0;
  env.fail = "callback";
  auto clears = env.clears;
  handle = socketHandle("");
  assert(env.failed.try_acquire_for(3s));
  WS(Destroy)(&env, nullptr, handle);
  assert(transport::attempts == 2 && env.clears == clears + 1);
}
}

int main() {
  assert(!getJniEnv());
  assert(JNI_OnLoad(&vm, nullptr) == JNI_VERSION_1_6);
  testVm();
  testModes();
  testLoggerRetry();
  testHttpTransportFailures();
  testHttp();
  testInputConversionFailures();
  testResponseConstructionRecovery();
  testBorrowedStringCopyFailureRecovery();
  testPendingJniFailures();
  testSniCreateFailureRecovery();
  testSni();
  testSniAllocationFailures();
  testHttpAllocationFailures();
  testSockets();
  testUnavailableCallbacks();
  testRestartAndPendingSend();
  testFactoryFailures();
  testConfigAllocationRecovery();
  testWorkerStartupRecovery();
  testExpandedConfigRecovery();
  testReconnectWindow();
  testFailureDeliveryUnavailable();
  testSendDuringStartupAndStop();
  testCancelDuringAddressValidation();
  testStopFromFailureCallback();
  testWsNativeAdmissionAndOwnership();
  testFailures();
  assert(fptn::logger::initializations == 1);
  assert(!env.locals && !env.globals && !env.weak && !env.borrowed && !env.pending);
  JNI_OnUnload(&vm, nullptr);
  assert(!getJniEnv());
}
