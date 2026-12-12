#include <cstdlib>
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
  if (mode && std::string_view(mode) == "spurious_exit") {
    callback(nullptr, FPTN_HOST_STATE_TERMINAL);
    callback(data, FPTN_HOST_STATE_STOPPED);
  }
  return __real_fptn_host_session_set_exit_callback(session, callback, data);
}
