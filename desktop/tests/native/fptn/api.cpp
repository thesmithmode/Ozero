#include <cassert>
#include <cstdlib>
#include <cstring>
#include <new>
#include <future>
#include <thread>
#include "fptn_host_api.h"
#include "vpn/vpn_manager.h"

// Fail exactly one allocation in the starting thread, leaving cleanup and
// concurrent monitor threads unaffected. This override only links into api.
void* operator new(std::size_t size) {
  auto& countdown = fixture::allocations_before_failure;
  if (countdown >= 0 && countdown-- == 0) throw std::bad_alloc();
  if (auto* ptr = std::malloc(size ? size : 1)) return ptr;
  throw std::bad_alloc();
}

namespace {
thread_local std::string_view copied_username, copied_password;
thread_local bool observed_credentials = false;

// Inspect only the two observed login buffers, before the allocator reclaims their storage.
void Release(void* ptr) noexcept {
  if (!ptr) return;
  for (auto* credential : {&copied_username, &copied_password}) {
    if (credential->data() != ptr) continue;
    for (char byte : *credential) assert(byte == 0);
    *credential = {};
  }
  std::free(ptr);
}
}

void operator delete(void* ptr) noexcept { Release(ptr); }
void operator delete(void* ptr, std::size_t) noexcept { Release(ptr); }

namespace {
using fixture::scenario;
fptn_host_error_v1 error{};
fptn_host_route_plan_v1 plan{sizeof(plan)};

fptn_host_config_v1 Config() {
  fptn_host_config_v1 config{};
  config.struct_size = sizeof(config);
  config.abi_version = FPTN_HOST_API_VERSION;
  config.server_host = "192.0.2.1";
  config.server_host_size = 9;
  config.server_port = 443;
  config.username = "u";
  config.username_size = 1;
  config.password = "p";
  config.password_size = 1;
  return config;
}

fptn_host_session* Create() {
  auto config = Config();
  auto* session = fptn_host_session_create(&config, &error);
  assert(session && error.code == FPTN_HOST_ERROR_NONE);
  assert(fptn_host_session_state(session) == FPTN_HOST_STATE_CREATED);
  return session;
}

using Strategy = fptn::protocol::https::CensorshipStrategy;
Strategy observed_strategy = Strategy::kSni;
void StrategySelection() {
  fixture::observe_strategy = +[](Strategy value) { observed_strategy = value; };
  auto config = Config();
  config.struct_size = offsetof(fptn_host_config_v1, censorship_strategy);
  auto* old = fptn_host_session_create(&config, &error);
  assert(old && observed_strategy == Strategy::kSni);
  assert(fptn_host_session_destroy(old, &error));
  config = Config();
  const char strategy[] = "SNI-REALITY-CHROME-149";
  config.censorship_strategy = strategy;
  config.censorship_strategy_size = sizeof(strategy) - 1;
  auto* selected = fptn_host_session_create(&config, &error);
  assert(selected && observed_strategy == Strategy::kSniRealityModeChrome149);
  assert(fptn_host_session_destroy(selected, &error));
  fixture::observe_strategy = nullptr;
}

void InvalidArguments() {
  assert(!fptn_host_session_create(nullptr, nullptr));
  assert(!fptn_host_session_set_exit_callback(nullptr, nullptr, nullptr));
  assert(!fptn_host_session_is_alive(nullptr));
  assert(fptn_host_session_state(nullptr) == FPTN_HOST_STATE_FAILED);
  assert(!fptn_host_session_stop(nullptr, &error));
  assert(error.code == FPTN_HOST_ERROR_INVALID_ARGUMENT);
  assert(fptn_host_session_destroy(nullptr, &error) && !error.code);
  assert(!fptn_host_session_start(nullptr, 1, &plan, &error));
  auto invalid = [](auto change) {
    auto config = Config();
    change(config);
    assert(!fptn_host_session_create(&config, &error));
    assert(error.code == FPTN_HOST_ERROR_INVALID_ARGUMENT);
  };
  invalid([](auto& c) { c.struct_size = offsetof(fptn_host_config_v1, censorship_strategy) - 1; });
  invalid([](auto& c) { c.struct_size = offsetof(fptn_host_config_v1, censorship_strategy) + 1; });
  invalid([](auto& c) { c.censorship_strategy_size = 65; });
  invalid([](auto& c) { ++c.abi_version; });
  invalid([](auto& c) { c.server_port = 0; });
  invalid([](auto& c) { c.server_host = nullptr; });
  invalid([](auto& c) { c.sni_size = 254; });
  invalid([](auto& c) { c.sni_size = 1; });
  invalid([](auto& c) { c.interface_name = "bad\0name"; c.interface_name_size = 8; });
  invalid([](auto& c) { c.md5_fingerprint_size = 1; });
  invalid([](auto& c) { c.md5_fingerprint_size = 129; });
  invalid([](auto& c) { c.username_size = 0; });
  invalid([](auto& c) { c.password_size = 2; });
  invalid([](auto& c) { c.interface_name_size = 128; });
  invalid([](auto& c) { c.mtu = 575; });
  invalid([](auto& c) { c.mtu = 9001; });
}

void Lifecycle() {
  auto* session = Create();
  assert(!fptn_host_session_is_alive(session));
  assert(!fptn_host_session_start(session, 1, nullptr, &error));
  --plan.struct_size;
  assert(!fptn_host_session_start(session, 1, &plan, &error));
  ++plan.struct_size;
  assert(!fptn_host_session_start(session, 0, &plan, &error));
  assert(!fptn_host_session_start(session, 300001, &plan, &error));
  assert(fptn_host_session_start(session, 300000, &plan, &error));
  assert(plan.mtu == 1420 && std::string(plan.interface_name) == "ozero-fptn");
  assert(fptn_host_session_is_alive(session));
  assert(!fptn_host_session_start(session, 1, &plan, &error));
  assert(error.code == FPTN_HOST_ERROR_INVALID_ARGUMENT);
  assert(fptn_host_session_stop(session, &error));
  fptn_host_state observed = FPTN_HOST_STATE_CREATED;
  assert(fptn_host_session_set_exit_callback(session, [](void* data, auto state) {
    *static_cast<fptn_host_state*>(data) = state;
  }, &observed));
  assert(observed == FPTN_HOST_STATE_STOPPED);
  assert(fptn_host_session_destroy(session, &error));
}

void StopBeforeStart() {
  auto* session = Create();
  assert(fptn_host_session_stop(session, nullptr));
  assert(fptn_host_session_state(session) == FPTN_HOST_STATE_STOPPED);
  assert(!fptn_host_session_start(session, 3000, &plan, &error));
  assert(error.code == FPTN_HOST_ERROR_INVALID_ARGUMENT);
  assert(!fptn_host_session_is_alive(session));
  assert(fptn_host_session_stop(session, &error) && !error.code);
  assert(fptn_host_session_destroy(session, nullptr));
}

void InitializationAllocationFailures() {
  scenario = {};
  auto config = Config();
  std::string interface_name(80, 'a');
  config.interface_name = interface_name.data();
  config.interface_name_size = interface_name.size();
  for (int index = 0; index < 100; ++index) {
    fixture::allocations_before_failure = index;
    auto* session = fptn_host_session_create(&config, &error);
    fixture::allocations_before_failure = -1;
    if (session) {
      assert(index > 0 && !error.code);
      assert(fptn_host_session_destroy(session, &error));
      return;
    }
    assert(error.code == FPTN_HOST_ERROR_INTERNAL);
    assert(std::string(error.message) == "FPTN host session initialization failed");
  }
  assert(false && "session creation never recovered");
}

void InputAllocationFailures() {
  const std::string host(253, 'h'), sni(253, 's'), fingerprint(128, 'f');
  const std::string username(16384, 'u'), password(16384, 'p');
  for (bool valid_address : {false, true}) {
    auto config = Config();
    if (!valid_address) {
      config.server_host = host.data();
      config.server_host_size = host.size();
    }
    config.sni = sni.data();
    config.sni_size = sni.size();
    config.md5_fingerprint = fingerprint.data();
    config.md5_fingerprint_size = fingerprint.size();
    config.username = username.data();
    config.username_size = username.size();
    config.password = password.data();
    config.password_size = password.size();
    for (int position = 0; ; ++position) {
      assert(position < 100);
      fixture::allocations_before_failure = position;
      assert(!fptn_host_session_create(&config, &error));
      const bool failed = fixture::allocations_before_failure < 0;
      fixture::allocations_before_failure = -1;
      if (!failed) {
        assert(position >= 4);
        assert(error.code == (valid_address ? FPTN_HOST_ERROR_AUTHENTICATION_FAILED
                                             : FPTN_HOST_ERROR_RESOLVE_FAILED));
        break;
      }
      assert(error.code == FPTN_HOST_ERROR_INTERNAL);
      assert(std::string(error.message) == "FPTN host session initialization failed");
    }
  }
}

void CredentialCleanup() {
  const std::string username(128, 'u'), password(128, 'p');
  auto config = Config();
  config.username = username.data();
  config.username_size = username.size();
  config.password = password.data();
  config.password_size = password.size();
  for (auto mode : {"", "throw"}) {
    scenario = mode;
    observed_credentials = false;
    fixture::observe_credentials = [](const std::string& user, const std::string& secret) {
      assert(user.size() == 128 && secret.size() == 128);
      observed_credentials = true;
      copied_username = user;
      copied_password = secret;
    };
    assert(!fptn_host_session_create(&config, &error));
    fixture::observe_credentials = nullptr;
    assert(error.code == (scenario.empty() ? FPTN_HOST_ERROR_AUTHENTICATION_FAILED : FPTN_HOST_ERROR_INTERNAL));
    assert(observed_credentials && copied_username.empty() && copied_password.empty());
    assert(username == std::string(128, 'u') && password == std::string(128, 'p'));
    const std::string_view message(error.message);
    assert(message.find(std::string_view(password).substr(0, 8)) == std::string_view::npos);
    assert(message.find(std::string_view(username).substr(0, 8)) == std::string_view::npos);
  }
  scenario = {};
}

void CredentialRejection() {
  auto config = Config();
  for (auto mode : {"login_401", "login_403"}) {
    scenario = mode;
    assert(!fptn_host_session_create(&config, &error));
    assert(error.code == FPTN_HOST_ERROR_CREDENTIAL_REJECTED);
  }
  scenario = "login_500";
  assert(!fptn_host_session_create(&config, &error));
  assert(error.code == FPTN_HOST_ERROR_AUTHENTICATION_FAILED);
  scenario = {};
}

void AddressFailures() {
  const auto config = Config();
  for (auto fault : {"copy_address:192.0.2.1", "copy_address:192.0.2.2", "copy_address:2001:db8::2",
                     "copy_address:192.0.2.53", "copy_address:2001:db8::53",
                     "reject_endpoint", "reject_address:192.0.2.2", "reject_address:2001:db8::2",
                     "reject_address:192.0.2.53", "reject_address:2001:db8::53"}) {
    scenario = fault;
    assert(!fptn_host_session_create(&config, &error));
    assert(error.code == FPTN_HOST_ERROR_INTERNAL);
    assert(std::string_view(error.message) == "FPTN host session initialization failed");
  }
  for (auto fault : {"reject_address:192.0.2.2", "reject_address:2001:db8::2"}) {
    scenario = {};
    auto* session = Create();
    scenario = fault;
    fptn_host_route_plan_v1 route{sizeof(route)};
    assert(!fptn_host_session_start(session, 3000, &route, &error));
    assert(error.code == FPTN_HOST_ERROR_INTERNAL && route.version == 0);
    assert(std::string_view(error.message) == "FPTN route metadata could not be created");
    assert(fptn_host_session_state(session) == FPTN_HOST_STATE_STOPPED);
    assert(!fptn_host_session_is_alive(session));
    assert(fptn_host_session_destroy(session, &error) && !error.code);
  }
  scenario = {};
}

void RouteAllocationFailures() {
  scenario = "expanded_dns";
  auto config = Config();
  config.server_host = "198.51.100.200";
  config.server_host_size = std::strlen(config.server_host);
  const std::string name(127, 'a');
  config.interface_name = name.data();
  config.interface_name_size = name.size();
  for (int position = 0; position < 64; ++position) {
    auto* session = fptn_host_session_create(&config, &error);
    assert(session && !error.code);
    fptn_host_route_plan_v1 route{sizeof(route)};
    fixture::allocations_before_failure = position;
    const bool ready = fptn_host_session_start(session, 3000, &route, &error);
    const bool injected = fixture::allocations_before_failure < 0;
    fixture::allocations_before_failure = -1;
    if (ready) {
      assert(!injected && !error.code);
      assert(name == route.interface_name);
      assert(std::string_view(route.endpoint_bypass_ipv4) == "198.51.100.200/32");
      assert(std::string_view(route.dns_ipv6) == "2001:0db8:0000:0000:0000:0000:0000:0053");
      assert(fptn_host_session_destroy(session, &error));
      scenario = {};
      return;
    }
    assert(injected && error.code == FPTN_HOST_ERROR_INTERNAL);
    const auto state = fptn_host_session_state(session);
    if (state == FPTN_HOST_STATE_FAILED) {
      assert(std::string_view(error.message) == "FPTN runtime monitor could not start");
    } else {
      assert(state == FPTN_HOST_STATE_STOPPED);
      assert(std::string_view(error.message) == "FPTN route metadata could not be created");
    }
    assert(!fptn_host_session_is_alive(session));
    assert(fptn_host_session_destroy(session, &error) && !error.code);
  }
  assert(false && "route preparation did not recover");
}

void MonitorCreationFailure() {
  scenario = "monitor_failure";
  auto* session = Create();
  assert(!fptn_host_session_start(session, 3000, &plan, &error));
  assert(error.code == FPTN_HOST_ERROR_INTERNAL);
  assert(std::string(error.message) == "FPTN runtime monitor could not start");
  assert(fptn_host_session_state(session) == FPTN_HOST_STATE_FAILED);
  assert(!fptn_host_session_is_alive(session));
  assert(!fptn_host_session_start(session, 3000, &plan, nullptr));
  assert(fptn_host_session_destroy(session, nullptr));
}

void PrepareMonitorExit() {
  scenario = "late_exit";
  fixture::monitor_polling = false;
  fixture::release_monitor = false;
}

void MonitorExitDuringStop() {
  PrepareMonitorExit();
  auto* session = Create();
  bool notified = false;
  assert(fptn_host_session_set_exit_callback(session, [](void* data, auto) {
    *static_cast<bool*>(data) = true;
  }, &notified));
  assert(fptn_host_session_start(session, 3000, &plan, &error));
  fixture::monitor_polling.wait(false);
  auto stop = std::async(std::launch::async, [session] {
    return fptn_host_session_stop(session, &error);
  });
  while (fptn_host_session_state(session) != FPTN_HOST_STATE_STOPPING) {
    std::this_thread::yield();
  }
  fixture::release_monitor = true;
  fixture::release_monitor.notify_one();
  assert(stop.get() && !error.code && !notified);
  assert(fptn_host_session_state(session) == FPTN_HOST_STATE_STOPPED);
  assert(fptn_host_session_destroy(session, &error));
}

void LateRegistration() {
  PrepareMonitorExit();
  auto* session = Create();
  std::promise<fptn_host_state> notification;
  auto result = notification.get_future();
  assert(fptn_host_session_set_exit_callback(session, [](void* data, auto state) {
    static_cast<std::promise<fptn_host_state>*>(data)->set_value(state);
  }, &notification));
  assert(fptn_host_session_start(session, 3000, &plan, &error));
  fixture::release_monitor = true;
  fixture::release_monitor.notify_one();
  assert(result.get() == FPTN_HOST_STATE_TERMINAL);
  assert(!fptn_host_session_is_alive(session));
  assert(fptn_host_session_set_exit_callback(session, nullptr, nullptr));
  int calls = 0;
  assert(fptn_host_session_set_exit_callback(session, [](void* data, auto state) {
    assert(state == FPTN_HOST_STATE_TERMINAL);
    ++*static_cast<int*>(data);
  }, &calls));
  assert(calls == 1);
  assert(fptn_host_session_destroy(session, &error) && calls == 1);
}

void TerminalDuringReadinessCheck() {
  scenario = "simultaneous_exit";
  fixture::checking_terminal = false;
  fixture::notified = false;
  auto* session = Create();
  std::atomic<int> calls{0};
  assert(fptn_host_session_set_exit_callback(session, [](void* data, auto state) {
    assert(state == FPTN_HOST_STATE_TERMINAL);
    ++*static_cast<std::atomic<int>*>(data);
    fixture::notified = true;
    fixture::notified.notify_one();
  }, &calls));
  assert(!fptn_host_session_start(session, 3000, &plan, &error));
  assert(error.code == FPTN_HOST_ERROR_TERMINATED);
  assert(calls == 1 && !fptn_host_session_is_alive(session));
  assert(fptn_host_session_state(session) == FPTN_HOST_STATE_STOPPED);
  assert(fptn_host_session_destroy(session, &error) && calls == 1);
  scenario = {};
}

void CancelStart() {
  scenario = "timeout";
  auto* session = Create();
  auto result = std::async(std::launch::async, [session] {
    return fptn_host_session_start(session, 5000, &plan, &error);
  });
  while (fptn_host_session_state(session) == FPTN_HOST_STATE_CREATED) {
    std::this_thread::yield();
  }
  assert(fptn_host_session_stop(session, nullptr));
  assert(!result.get() && error.code == FPTN_HOST_ERROR_STOP_FAILED);
  assert(fptn_host_session_destroy(session, &error));
}

void StopDuringRoutePreparation() {
  scenario = "stop_during_format";
  auto* session = Create();
  auto result = std::async(std::launch::async, [session] {
    return fptn_host_session_start(session, 3000, &plan, &error);
  });
  assert(fixture::formatting.try_acquire_for(std::chrono::seconds(3)));
  assert(fptn_host_session_state(session) == FPTN_HOST_STATE_STARTING);
  fptn_host_error_v1 cleanup{};
  assert(fptn_host_session_stop(session, &cleanup) && !cleanup.code);
  assert(fptn_host_session_state(session) == FPTN_HOST_STATE_STOPPED);
  fixture::resume_format.release();
  assert(!result.get() && error.code == FPTN_HOST_ERROR_TERMINATED);
  assert(!fptn_host_session_is_alive(session));
  assert(fptn_host_session_state(session) == FPTN_HOST_STATE_STOPPED);
  assert(fptn_host_session_destroy(session, &cleanup) && !cleanup.code);
  scenario = {};
}

void IndependentSessionsAndCleanupRetry() {
  auto config = Config();
  std::string name(sizeof(plan.interface_name) - 1, 'a');
  config.interface_name = name.data();
  config.interface_name_size = name.size();
  config.mtu = 9000;
  auto* first = fptn_host_session_create(&config, &error);
  assert(first && !error.code);
  name.assign(name.size(), 'b');  // The caller's storage is no longer borrowed.
  auto* second = Create();
  assert(fptn_host_session_start(first, 3000, &plan, &error));
  assert(std::string(plan.interface_name) == std::string(name.size(), 'a'));
  assert(plan.interface_name[sizeof(plan.interface_name) - 1] == '\0');
  assert(plan.mtu == 9000);
  assert(fptn_host_session_start(second, 3000, &plan, &error));
  assert(std::string(plan.interface_name) == "ozero-fptn" && plan.mtu == 1420);
  assert(fptn_host_session_stop(first, &error));
  assert(fptn_host_session_is_alive(second));
  assert(fptn_host_session_destroy(first, &error));
  assert(fptn_host_session_destroy(second, &error));

  // Failed cleanup can be retried on the same handle. No start is allowed
  // between attempts, even if the manager is still retained.
  scenario = "stop_fail";
  auto* retained = Create();
  assert(fptn_host_session_start(retained, 3000, &plan, &error));
  assert(!fptn_host_session_stop(retained, &error));
  assert(error.code == FPTN_HOST_ERROR_STOP_FAILED);
  assert(fptn_host_session_state(retained) == FPTN_HOST_STATE_FAILED);
  assert(!fptn_host_session_start(retained, 3000, &plan, &error));
  assert(error.code == FPTN_HOST_ERROR_INVALID_ARGUMENT);
  scenario = {};
  assert(fptn_host_session_stop(retained, &error) && !error.code);
  assert(fptn_host_session_stop(retained, &error) && !error.code);
  assert(fptn_host_session_destroy(retained, &error));
}

void StartFailure(std::string_view mode, int code) {
  scenario = mode;
  auto* session = Create();
  if (mode.starts_with("route_exit")) {
    fixture::preparing_routes = false;
    fixture::notified = false;
    assert(fptn_host_session_set_exit_callback(session, [](void*, auto state) {
      assert(state == FPTN_HOST_STATE_TERMINAL);
      fixture::notified = true;
      fixture::notified.notify_one();
    }, nullptr));
  }
  assert(!fptn_host_session_start(session, mode.starts_with("timeout") ? 1 : 3000,
                                  &plan, &error));
  assert(error.code == code);
  scenario = {};
  assert(fptn_host_session_destroy(session, &error));
}
}

int main() {
  scenario = {};
  InvalidArguments();
  StrategySelection();
  Lifecycle();
  StopBeforeStart();
  InitializationAllocationFailures();
  InputAllocationFailures();
  CredentialCleanup();
  CredentialRejection();
  AddressFailures();
  RouteAllocationFailures();
  MonitorCreationFailure();
  MonitorExitDuringStop();
  LateRegistration();
  TerminalDuringReadinessCheck();
  CancelStart();
  StopDuringRoutePreparation();
  IndependentSessionsAndCleanupRetry();
  StartFailure("timeout", FPTN_HOST_ERROR_TIMEOUT);
  StartFailure("early", FPTN_HOST_ERROR_TERMINATED);
  StartFailure("route_exit", FPTN_HOST_ERROR_TERMINATED);
  StartFailure("immediate", FPTN_HOST_ERROR_TERMINATED);
  StartFailure("oversize", FPTN_HOST_ERROR_INTERNAL);
  for (auto mode : {"timeout_stop_fail", "early_stop_fail", "immediate_stop_fail",
                    "oversize_stop_fail", "route_exit_stop_fail"}) {
    StartFailure(mode, FPTN_HOST_ERROR_STOP_FAILED);
  }
  for (auto mode : {"status_throw", "name_throw"}) {
    StartFailure(mode, FPTN_HOST_ERROR_INTERNAL);
  }
  for (auto address : {"192.0.2.2", "2001:db8::2", "192.0.2.1", "192.0.2.53", "2001:db8::53"}) {
    for (auto prefix : {"format_throw:", "too_long:"}) {
      const auto mode = std::string(prefix) + address;
      StartFailure(mode, FPTN_HOST_ERROR_INTERNAL);
    }
  }
  for (auto mode : {"retained", "stop_throw", "stop_fail", "cleanup_name_throw"}) {
    scenario = mode;
    auto* session = Create();
    assert(!fptn_host_session_destroy(session, &error));
    assert(error.code == FPTN_HOST_ERROR_STOP_FAILED);
    assert(fptn_host_session_state(session) == FPTN_HOST_STATE_FAILED);
    scenario = {};
    assert(fptn_host_session_destroy(session, &error));
  }
}
