#include <cassert>
#include <cstdio>
#include <cstdlib>
#include <memory>
#include <nlohmann/json.hpp>
#include <string_view>
#include "fptn_host_api.h"

// Exercise the runner's error handling at its C ABI boundary. All other
// calls, including destruction after a registration error, use the real API.
extern "C" int32_t __real_fptn_host_session_set_exit_callback(
    fptn_host_session*, fptn_host_exit_callback, void*);
extern "C" int32_t __wrap_fptn_host_session_set_exit_callback(
    fptn_host_session* session, fptn_host_exit_callback callback, void* data) {
  const char* mode = std::getenv("FPTN_TEST_CASE");
  if (mode && std::string_view(mode).starts_with("registration_fail")) return 0;
  if (mode && std::string_view(mode).starts_with("terminal_before_wait")) {
    callback(data, FPTN_HOST_STATE_TERMINAL);
  }
  if (mode && std::string_view(mode) == "spurious_exit") {
    callback(nullptr, FPTN_HOST_STATE_TERMINAL);
    callback(data, FPTN_HOST_STATE_STOPPED);
  }
  return __real_fptn_host_session_set_exit_callback(session, callback, data);
}

namespace {
thread_local int remaining = -1;
thread_local void* allocator_sites[3]{};
thread_local void** probe_site = nullptr;

template<class T>
void ProbeAllocator(void*& site) {
  std::allocator<T> allocator;
  probe_site = &site;
  auto* probe = allocator.allocate(1);
  probe_site = nullptr;
  allocator.deallocate(probe, 1);
  assert(site);
}
}

extern "C" void* __real__Znwm(std::size_t);
extern "C" void* __wrap__Znwm(std::size_t size) {
  // JSON destruction also allocates. Restrict each sweep to the selected allocator types.
  auto caller = __builtin_return_address(0);
  if (probe_site) *probe_site = caller;
  if (remaining >= 0) {
    for (auto site : allocator_sites) {
      if (caller == site && remaining-- == 0) throw std::bad_alloc();
    }
  }
  return __real__Znwm(size);
}

extern "C" int __real_main();
extern "C" int __wrap_main() {
  const char* index = std::getenv("FPTN_FAIL_JSON");
  if (!index) return __real_main();
  using Json = nlohmann::json;
  if (std::getenv("FPTN_FAIL_STRINGS")) {
    ProbeAllocator<char>(allocator_sites[0]);
  } else {
    ProbeAllocator<Json::string_t>(allocator_sites[0]);
    ProbeAllocator<Json::array_t>(allocator_sites[1]);
    ProbeAllocator<Json::object_t>(allocator_sites[2]);
  }
  remaining = std::atoi(index);
  int result;
  try {
    result = __real_main();
  } catch (const std::bad_alloc&) {
    // When the last-resort ERROR itself cannot be constructed, no partial
    // event or request content may have been written.
    assert(std::getenv("FPTN_FAIL_FALLBACK") && remaining < 0);
    std::fputs("fallback unavailable\n", stderr);
    return 1;
  }
  if (remaining >= 0) std::fputs("no fault\n", stderr);
  else assert(result == 1);
  return result;
}
