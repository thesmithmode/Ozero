#include "jnienv/jnienv.h"
#include "censorship_strategy.h"
#include "wrappers/utils/utils.h"

extern "C" std::chrono::steady_clock::time_point __real__ZNSt6chrono3_V212steady_clock3nowEv();
extern "C" std::chrono::steady_clock::time_point __wrap__ZNSt6chrono3_V212steady_clock3nowEv() {
  return __real__ZNSt6chrono3_V212steady_clock3nowEv() +
      fptn::protocol::connection::strategies::offset;
}

// Limit the allocation fault to the reconnect worker between address
// validation and Start. The JNI caller and error handling remain usable.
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
  assert(fptn::wrapper::ConvertToCString(&env, nullptr).empty());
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
    assert(env.locals == 0);
  }
  env.fail.clear();
  HTTP(Destroy)(&env, nullptr, handle);
  HTTP(Destroy)(&env, nullptr, 0);
  expectResponse(HTTP(Get)(&env, nullptr, 0, &path, 1), 400, "{}", "Object is empty");
  expectResponse(HTTP(Post)(&env, nullptr, 0, &path, &body, 1), 400, "{}", "Object is empty");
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
  assert(!send(0) && !send(1));
  for (int fault : {1, 2}) {
    transport::send_error = fault;
    assert(!send(20));
  }
  transport::send_error = 0;
  assert(send(20) && env.releases == 5);
  assert(transport::sent == api::net::IPPacketData(data.bytes.begin(), data.bytes.end() - 1));
  assert(WS(Stop)(&env, nullptr, handle));
  assert(!send(20) && env.releases == 6);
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
  env.fail = "array";
  receive(packets);
  env.fail = "bytes";
  receive(packets);
  assert(env.messages == 0 && env.clears == 1);
  env.fail = "callback";
  receive(packets);
  callbacks.on_socket_opened_callback(42);
  callbacks.on_connected_callback();
  callbacks.on_connected_callback();
  assert(env.opens == 1 && env.socket_fd == 42 && env.clears == 4 && !env.pending);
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
  assert(JNI_OnLoad(&vm, nullptr) == JNI_VERSION_1_6);
  testVm();
  testModes();
  testHttp();
  testSni();
  testSockets();
  testUnavailableCallbacks();
  testRestartAndPendingSend();
  testFactoryFailures();
  testConfigAllocationRecovery();
  testReconnectWindow();
  testFailureDeliveryUnavailable();
  testFailures();
  assert(fptn::logger::initializations == 1);
  assert(!env.locals && !env.globals && !env.weak && !env.borrowed && !env.pending);
  JNI_OnUnload(&vm, nullptr);
}
