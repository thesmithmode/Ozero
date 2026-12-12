#include <cassert>
#include <cstdlib>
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

void operator delete(void* ptr) noexcept { std::free(ptr); }
void operator delete(void* ptr, std::size_t) noexcept { std::free(ptr); }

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
  invalid([](auto& c) { --c.struct_size; });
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

void InitializationAllocationFailures() {
  // Keep inputs short so CopyInput uses inline storage. Walk the allocations
  // inside session initialization until one complete create succeeds.
  scenario = {};
  auto config = Config();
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
  Lifecycle();
  InitializationAllocationFailures();
  MonitorCreationFailure();
  MonitorExitDuringStop();
  LateRegistration();
  CancelStart();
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
