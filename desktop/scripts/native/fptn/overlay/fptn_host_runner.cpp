#include "fptn_host_api.h"

#include <openssl/crypto.h>

#include <atomic>
#include <cerrno>
#include <chrono>
#include <condition_variable>
#include <cstdio>
#include <cstdint>
#include <cstdlib>
#include <limits>
#include <memory>
#include <mutex>
#include <set>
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

#if defined(OZERO_FPTN_TEST_WINDOWS_PREFLIGHT) && !defined(_WIN32)
extern "C" int fptn_host_windows_set_packet_channel(uint16_t port, const char* secret, size_t size);
#endif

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

#if defined(_WIN32) || defined(OZERO_FPTN_TEST_WINDOWS_PREFLIGHT)
bool ConfigurePacketChannel(const json& request) {
  if (!request.is_object() || !request.contains("packetPort") ||
      !request.contains("packetSecret")) return false;
  const auto& port = request.at("packetPort");
  const auto& secret = request.at("packetSecret");
  if (!IntegerInRange(port, 1U, std::numeric_limits<std::uint16_t>::max()) ||
      !secret.is_string()) return false;
  const auto& value = secret.get_ref<const std::string&>();
  return fptn_host_windows_set_packet_channel(port.get<std::uint16_t>(),
      value.data(), value.size()) != 0;
}

bool ReadWindowsContinue() {
  std::string line;
  SensitiveString line_scrubber(&line);
  // Keep the frame small and leave subsequent control bytes in the pipe.
  while (line.size() < 512U) {
    char ch = '\0';
    if (ReadInput(&ch, 1) != 1) return false;
    if (ch == '\n') {
      std::set<std::string> keys;
      bool duplicate_key = false;
      const auto callback = [&keys, &duplicate_key](int, json::parse_event_t event, json& value) {
        if (event == json::parse_event_t::key &&
            !keys.insert(value.get_ref<const std::string&>()).second) duplicate_key = true;
        return true;
      };
      json command = json::parse(line, callback, false);
      RequestSecretScrubber scrubber(&command);
      return !duplicate_key && command.is_object() && command.size() == 3U &&
          command.contains("command") && command.at("command").is_string() &&
          command.at("command") == "CONTINUE" && ConfigurePacketChannel(command);
    }
    line.push_back(ch);
  }
  return false;
}
#endif

struct PreflightControl {
  std::shared_ptr<std::atomic<bool>> login_finished;
  bool buffered_stop;
  SensitiveString* username;
  SensitiveString* password;
  RequestSecretScrubber* request;
  SensitiveString* input;
};

int32_t AwaitPreflightAcceptance(void* data) {
  auto* control = static_cast<PreflightControl*>(data);
  if (control->login_finished->exchange(true)) return 0;
  control->username->clear();
  control->password->clear();
  control->request->clear();
  control->input->clear();
  if (control->buffered_stop) return 0;
  WriteEvent({{"event", "AUTHENTICATED"}});
#if defined(_WIN32) || defined(OZERO_FPTN_TEST_WINDOWS_PREFLIGHT)
  return ReadWindowsContinue() ? 1 : 0;
#else
  // Read one byte at a time so a following stop byte remains in the pipe.
  constexpr std::string_view command = "CONTINUE\n";
  for (const char expected : command) {
    char actual = '\0';
    if (ReadInput(&actual, 1) != 1 || actual != expected) return 0;
  }
  return 1;
#endif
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
#if defined(_WIN32) || defined(OZERO_FPTN_TEST_WINDOWS_PREFLIGHT)
          14U) {
#else
          12U) {
#endif
    WriteEvent({{"event", "ERROR"}, {"code", FPTN_HOST_ERROR_INVALID_ARGUMENT},
        {"message", "FPTN start request is invalid"}});
    return 1;
  }
  for (auto field = request.begin(); field != request.end(); ++field) {
    const auto& key = field.key();
    if (key != "version" && key != "serverHost" && key != "serverPort" &&
        key != "sni" && key != "md5Fingerprint" && key != "username" &&
        key != "password" && key != "interfaceName" && key != "mtu" &&
        key != "censorshipStrategy" && key != "preflight" && key != "loginTimeoutMs"
#if defined(_WIN32) || defined(OZERO_FPTN_TEST_WINDOWS_PREFLIGHT)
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
  std::string censorship_strategy;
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
    censorship_strategy = request.value("censorshipStrategy", std::string{});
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
  bool preflight = false;
  std::uint32_t login_timeout_ms = 10000U;
  try {
    if (request.contains("preflight")) {
      if (!request.at("preflight").is_boolean()) throw std::runtime_error("invalid preflight");
      preflight = request.at("preflight").get<bool>();
    }
    if (request.contains("loginTimeoutMs")) {
      const auto& value = request.at("loginTimeoutMs");
      if (!preflight || !IntegerInRange(value, 1U, 15000U)) {
        throw std::runtime_error("invalid login timeout");
      }
      login_timeout_ms = value.get<std::uint32_t>();
    }
#if defined(_WIN32) || defined(OZERO_FPTN_TEST_WINDOWS_PREFLIGHT)
    if (preflight && (request.contains("packetPort") || request.contains("packetSecret"))) {
      throw std::runtime_error("packet channel must follow preflight");
    }
    if (!preflight && !ConfigurePacketChannel(request)) {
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
  config.censorship_strategy = censorship_strategy.data();
  config.censorship_strategy_size = censorship_strategy.size();

  fptn_host_error_v1 error{};
  error.struct_size = sizeof(error);
  PreflightControl preflight_control{nullptr, buffered_stop, &username_scrubber,
      &password_scrubber, &secret_scrubber, &input_scrubber};
  if (preflight) {
    auto login_finished = std::make_shared<std::atomic<bool>>(false);
    preflight_control.login_finished = login_finished;
    // Login is synchronous and may ignore cancellation. Terminating this isolated
    // process is safe here: no TUN or manager can exist before the callback.
    std::thread([login_finished, login_timeout_ms]() {
      std::this_thread::sleep_for(std::chrono::milliseconds(login_timeout_ms));
      if (!login_finished->exchange(true)) std::_Exit(1);
    }).detach();
  }
  fptn_host_session* session = preflight
      ? fptn_host_session_create_deferred(&config, AwaitPreflightAcceptance, &preflight_control, &error)
      : fptn_host_session_create(&config, &error);
  if (preflight) preflight_control.login_finished->store(true);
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
  if (preflight || !buffered_stop) AwaitStopOrExit(control);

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
