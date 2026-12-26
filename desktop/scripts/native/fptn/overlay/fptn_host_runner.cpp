#include "fptn_host_api.h"

#include <openssl/crypto.h>

#include <cerrno>
#include <condition_variable>
#include <cstdio>
#include <cstdint>
#include <limits>
#include <memory>
#include <mutex>
#include <stdexcept>
#include <string>
#include <string_view>
#include <thread>

#ifdef _WIN32
#ifndef NOMINMAX
#define NOMINMAX
#endif
#include <io.h>
#include <windows.h>
#else
#include <unistd.h>
#endif

#include <nlohmann/json.hpp>

namespace {
using nlohmann::json;

constexpr std::size_t kMaxRequestBytes = 64U * 1024U;
constexpr std::uint32_t kStartTimeoutMs = 30000U;

std::FILE* event_stream = nullptr;

bool SeparateEventStream() {
#ifdef _WIN32
  const int event_fd = _dup(_fileno(stdout));
  if (event_fd < 0) return false;
  std::FILE* sink = nullptr;
  if (::fopen_s(&sink, "NUL", "w") != 0 || sink == nullptr) {
    _close(event_fd);
    return false;
  }
  const int redirected = _dup2(_fileno(sink), _fileno(stdout));
  std::fclose(sink);
  if (redirected != 0 || !SetStdHandle(STD_OUTPUT_HANDLE,
          reinterpret_cast<HANDLE>(_get_osfhandle(_fileno(stdout))))) {
    _close(event_fd);
    return false;
  }
  event_stream = _fdopen(event_fd, "wb");
  if (event_stream == nullptr) _close(event_fd);
#else
  const int event_fd = dup(fileno(stdout));
  std::FILE* sink = std::fopen("/dev/null", "w");
  if (event_fd < 0 || sink == nullptr) {
    if (event_fd >= 0) close(event_fd);
    if (sink != nullptr) std::fclose(sink);
    return false;
  }
  const int redirected = dup2(fileno(sink), fileno(stdout));
  std::fclose(sink);
  if (redirected < 0) {
    close(event_fd);
    return false;
  }
  event_stream = fdopen(event_fd, "w");
  if (event_stream == nullptr) close(event_fd);
#endif
  return event_stream != nullptr;
}

struct ControlState {
  std::mutex mutex;
  std::condition_variable condition;
  bool stop_requested = false;
  bool terminal = false;
};

class SensitiveString final {
 public:
  explicit SensitiveString(std::string* value) : value_(value) {}
  ~SensitiveString() {
    clear();
  }

  void clear() {
    if (value_ != nullptr && !value_->empty()) {
      OPENSSL_cleanse(value_->data(), value_->size());
      value_->clear();
    }
  }

 private:
  std::string* value_;
};

class RequestSecretScrubber final {
 public:
  explicit RequestSecretScrubber(json* request) : request_(request) {}
  ~RequestSecretScrubber() {
    clear();
  }

  void clear() {
    if (request_ == nullptr || !request_->is_object()) {
      return;
    }
    for (const char* key : {"username", "password", "packetSecret"}) {
      auto found = request_->find(key);
      if (found != request_->end() && found->is_string()) {
        auto& value = found->get_ref<std::string&>();
        if (!value.empty()) {
          OPENSSL_cleanse(value.data(), value.size());
        }
        value.clear();
      }
    }
  }

 private:
  json* request_;
};

// A controller may keep stdin open even after the session has terminated.
// Never hold a C/C++ stream lock in the detached control reader: runtime
// teardown can need that same lock before the process has actually exited.
std::size_t ReadInput(char* buffer, unsigned int size) {
#ifdef _WIN32
  DWORD count = 0;
  return ReadFile(GetStdHandle(STD_INPUT_HANDLE), buffer, size, &count, nullptr) ? count : 0;
#else
  ssize_t count;
  do {
    count = read(STDIN_FILENO, buffer, size);
  } while (count < 0 && errno == EINTR);
  return count > 0 ? static_cast<std::size_t>(count) : 0;
#endif
}

// The request and a stop byte can arrive in the same pipe write.
bool ReadRequest(std::string& request) {
  std::string buffer(4096, '\0');
  SensitiveString scrubber(&buffer);
  while (const auto count = ReadInput(buffer.data(), static_cast<unsigned int>(buffer.size()))) {
    const std::string_view chunk(buffer.data(), count);
    const auto newline = chunk.find('\n');
    const auto part = chunk.substr(0, newline);
    if (part.size() > kMaxRequestBytes - request.size()) {
      throw std::runtime_error("request too large");
    }
    request.append(part);
    if (newline != std::string_view::npos) {
      return newline + 1 < count;
    }
  }
  throw std::runtime_error("request missing");
}

// nlohmann's arithmetic conversions also accept booleans, truncate fractions
// and narrow large values. Check the original JSON number before conversion.
bool IntegerInRange(const json& value, std::uint64_t minimum, std::uint64_t maximum) {
  return value.is_number_integer() && value >= minimum && value <= maximum;
}

void WriteEvent(const json& event) {
  const auto line = event.dump() + '\n';
  if (event_stream == nullptr ||
      std::fwrite(line.data(), 1, line.size(), event_stream) != line.size() ||
      std::fflush(event_stream) != 0) {
    throw std::runtime_error("FPTN event stream is unavailable");
  }
}

void OnExit(void* user_data, fptn_host_state state) {
  auto* control = static_cast<ControlState*>(user_data);
  if (control == nullptr || state != FPTN_HOST_STATE_TERMINAL) {
    return;
  }
  {
    const std::scoped_lock lock(control->mutex);
    control->terminal = true;
  }
  control->condition.notify_all();
}

void AwaitStopOrExit(const std::shared_ptr<ControlState>& control) {
  std::thread([control]() {
    char unexpected_input = '\0';
    ReadInput(&unexpected_input, 1);
    {
      const std::scoped_lock lock(control->mutex);
      control->stop_requested = true;
    }
    control->condition.notify_all();
  }).detach();

  std::unique_lock<std::mutex> lock(control->mutex);
  control->condition.wait(lock, [&control]() {
    return control->stop_requested || control->terminal;
  });
}

json RoutePlanJson(const fptn_host_route_plan_v1& plan) {
  return json{
      {"event", "READY"},
      {"version", plan.version},
      {"interfaceName", plan.interface_name},
      {"mtu", plan.mtu},
      {"addresses", {plan.interface_ipv4_cidr, plan.interface_ipv6_cidr}},
      {"tunnelRoutes", {plan.tunnel_route_ipv4, plan.tunnel_route_ipv6}},
      {"bypassRoutes", {plan.endpoint_bypass_ipv4}},
      {"dnsServers", {plan.dns_ipv4, plan.dns_ipv6}},
  };
}

int Fail(fptn_host_session* session, std::int32_t code, const char* message) {
  if (session != nullptr) {
    fptn_host_error_v1 cleanup{};
    cleanup.struct_size = sizeof(cleanup);
    if (!fptn_host_session_destroy(session, &cleanup)) {
      WriteEvent({{"event", "ERROR"}, {"code", cleanup.code},
          {"message", cleanup.message}});
      return 1;
    }
  }
  WriteEvent({{"event", "ERROR"}, {"code", code}, {"message", message}});
  return 1;
}

int Run() {
  std::string input;
  SensitiveString input_scrubber(&input);
  const bool buffered_stop = ReadRequest(input);

  json request;
  try {
    request = json::parse(input);
  } catch (...) {
    WriteEvent({{"event", "ERROR"}, {"code", FPTN_HOST_ERROR_INVALID_ARGUMENT},
        {"message", "FPTN start request is invalid"}});
    return 1;
  }
  RequestSecretScrubber secret_scrubber(&request);
  if (!request.is_object() || !request.contains("version") ||
      !IntegerInRange(request.at("version"), 1U, 1U) ||
      request.size() < 5U || request.size() >
#ifdef _WIN32
          11U) {
#else
          9U) {
#endif
    WriteEvent({{"event", "ERROR"}, {"code", FPTN_HOST_ERROR_INVALID_ARGUMENT},
        {"message", "FPTN start request is invalid"}});
    return 1;
  }
  for (auto field = request.begin(); field != request.end(); ++field) {
    const auto& key = field.key();
    if (key != "version" && key != "serverHost" && key != "serverPort" &&
        key != "sni" && key != "md5Fingerprint" && key != "username" &&
        key != "password" && key != "interfaceName" && key != "mtu"
#ifdef _WIN32
        && key != "packetPort" && key != "packetSecret"
#endif
        ) {
      WriteEvent({{"event", "ERROR"}, {"code", FPTN_HOST_ERROR_INVALID_ARGUMENT},
          {"message", "FPTN start request is invalid"}});
      return 1;
    }
  }

  std::string server_host;
  std::string sni;
  std::string fingerprint;
  std::string username;
  std::string password;
  std::string interface_name;
  SensitiveString server_host_scrubber(&server_host);
  SensitiveString sni_scrubber(&sni);
  SensitiveString fingerprint_scrubber(&fingerprint);
  SensitiveString username_scrubber(&username);
  SensitiveString password_scrubber(&password);
  SensitiveString interface_name_scrubber(&interface_name);
  try {
    server_host = request.at("serverHost").get<std::string>();
    sni = request.value("sni", std::string{});
    fingerprint = request.value("md5Fingerprint", std::string{});
    username = request.at("username").get<std::string>();
    password = request.at("password").get<std::string>();
    interface_name = request.value("interfaceName", std::string("ozero-fptn"));
  } catch (...) {
    WriteEvent({{"event", "ERROR"}, {"code", FPTN_HOST_ERROR_INVALID_ARGUMENT},
        {"message", "FPTN start request is invalid"}});
    return 1;
  }
  if (interface_name != "ozero-fptn") {
    WriteEvent({{"event", "ERROR"}, {"code", FPTN_HOST_ERROR_INVALID_ARGUMENT},
        {"message", "FPTN interface name is invalid"}});
    return 1;
  }

  std::uint32_t mtu = 1420U;
  std::uint16_t server_port = 0U;
  try {
#ifdef _WIN32
    const auto& packet_port = request.at("packetPort");
    const auto& packet_secret = request.at("packetSecret");
    if (!IntegerInRange(packet_port, 1U, std::numeric_limits<std::uint16_t>::max()) ||
        !packet_secret.is_string()) {
      throw std::runtime_error("invalid packet channel");
    }
    const auto& secret = packet_secret.get_ref<const std::string&>();
    if (!fptn_host_windows_set_packet_channel(packet_port.get<std::uint16_t>(), secret.data(), secret.size())) {
      throw std::runtime_error("invalid packet channel");
    }
#endif
    const auto& port = request.at("serverPort");
    if (!IntegerInRange(port, 1U, std::numeric_limits<std::uint16_t>::max())) {
      throw std::runtime_error("invalid port");
    }
    server_port = port.get<std::uint16_t>();
    if (request.contains("mtu")) {
      const auto& value = request.at("mtu");
      // The C API handles the supported MTU range and its zero default.
      if (!IntegerInRange(value, 0U, std::numeric_limits<std::uint32_t>::max())) {
        throw std::runtime_error("invalid MTU");
      }
      mtu = value.get<std::uint32_t>();
    }
  } catch (...) {
    WriteEvent({{"event", "ERROR"}, {"code", FPTN_HOST_ERROR_INVALID_ARGUMENT},
        {"message", "FPTN start request is invalid"}});
    return 1;
  }

  fptn_host_config_v1 config{};
  config.struct_size = sizeof(config);
  config.abi_version = FPTN_HOST_API_VERSION;
  config.server_host = server_host.data();
  config.server_host_size = server_host.size();
  config.server_port = server_port;
  config.sni = sni.data();
  config.sni_size = sni.size();
  config.md5_fingerprint = fingerprint.data();
  config.md5_fingerprint_size = fingerprint.size();
  config.username = username.data();
  config.username_size = username.size();
  config.password = password.data();
  config.password_size = password.size();
  config.interface_name = interface_name.data();
  config.interface_name_size = interface_name.size();
  config.mtu = mtu;

  fptn_host_error_v1 error{};
  error.struct_size = sizeof(error);
  fptn_host_session* session = fptn_host_session_create(&config, &error);
  server_host_scrubber.clear();
  sni_scrubber.clear();
  fingerprint_scrubber.clear();
  username_scrubber.clear();
  password_scrubber.clear();
  interface_name_scrubber.clear();
  secret_scrubber.clear();
  input_scrubber.clear();
  if (session == nullptr) {
    WriteEvent({{"event", "ERROR"}, {"code", error.code}, {"message", error.message}});
    return 1;
  }

  auto control = std::make_shared<ControlState>();
  if (!fptn_host_session_set_exit_callback(session, OnExit, control.get())) {
    return Fail(session, FPTN_HOST_ERROR_INTERNAL,
        "FPTN exit monitoring could not start");
  }

  fptn_host_route_plan_v1 route_plan{};
  route_plan.struct_size = sizeof(route_plan);
  if (!fptn_host_session_start(session, kStartTimeoutMs, &route_plan, &error)) {
    return Fail(session, error.code, error.message);
  }
  {
    // Serialize the first protocol event with the exit callback. Once that
    // callback has observed a terminal session, its routes are not ready.
    std::unique_lock<std::mutex> lock(control->mutex);
    if (control->terminal) {
      lock.unlock();  // Destruction may wait for the callback.
      return Fail(session, FPTN_HOST_ERROR_TERMINATED,
          "FPTN stopped before the connection became ready");
    }
    WriteEvent(RoutePlanJson(route_plan));
  }
  if (!buffered_stop) AwaitStopOrExit(control);

  bool terminal = false;
  {
    const std::scoped_lock lock(control->mutex);
    terminal = control->terminal;
  }
  if (terminal) {
    WriteEvent({{"event", "TERMINAL"}});
    return Fail(session, FPTN_HOST_ERROR_TERMINATED,
        "FPTN session ended unexpectedly");
  }

  if (!fptn_host_session_destroy(session, &error)) {
    WriteEvent({{"event", "ERROR"}, {"code", error.code}, {"message", error.message}});
    return 1;
  }
  WriteEvent({{"event", "STOPPED"}});
  return 0;
}
}  // namespace

int main() {
  // Upstream log sinks can write to stdout through either C or C++ streams.
  if (!SeparateEventStream()) return 1;
  try {
    return Run();
  } catch (...) {
    WriteEvent({{"event", "ERROR"}, {"code", FPTN_HOST_ERROR_INVALID_ARGUMENT},
        {"message", "FPTN host runner failed"}});
    return 1;
  }
}
