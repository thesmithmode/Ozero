#include "fptn_host_api.h"

#include <algorithm>
#include <array>
#include <chrono>
#include <condition_variable>
#include <cstring>
#include <memory>
#include <mutex>
#include <stdexcept>
#include <string>
#include <thread>
#include <utility>

#include <openssl/crypto.h>

#include <boost/asio/ip/address_v4.hpp>

#include "common/network/ip_address.h"
#include "common/network/net_interface.h"

#if defined(OZERO_FPTN_REQUIRE_OWNED_TUN) && !defined(OZERO_FPTN_OWNED_TUN_DEVICE)
#error "The desktop host must use the Ozero owned TUN device"
#endif
#include "fptn-protocol-lib/https/connection_config.h"
#include "censorship_strategy.h"
#include "http/client.h"
#include "vpn/vpn_manager.h"

#ifdef _WIN32
int fptn_host_windows_set_packet_channel(uint16_t port, const char* secret, size_t size) {
  return fptn::common::network::ConfigurePacketChannel(port, secret, size) ? 1 : 0;
}
#endif

namespace {
using fptn::common::network::IPv4Address;
using fptn::common::network::IPv6Address;

constexpr std::uint32_t kDefaultMtu = 1420;
constexpr std::uint32_t kMinMtu = 576;
constexpr std::uint32_t kMaxMtu = 9000;
constexpr std::size_t kMaxHostLength = 253;
constexpr std::size_t kMaxCredentialLength = 16U * 1024U;
constexpr std::size_t kMaxFingerprintLength = 128;
constexpr std::size_t kMaxInterfaceNameLength = 127;

class SensitiveStringWiper final {
 public:
  explicit SensitiveStringWiper(std::string* value) : value_(value) {}
  ~SensitiveStringWiper() {
    if (value_ != nullptr && !value_->empty()) {
      OPENSSL_cleanse(value_->data(), value_->size());
    }
  }

 private:
  std::string* value_;
};

struct SharedState {
  std::mutex mutex;
  std::condition_variable condition;
  fptn_host_state state = FPTN_HOST_STATE_CREATED;
  bool connected = false;
  bool stop_requested = false;
  bool monitor_stop = false;
  fptn_host_exit_callback exit_callback = nullptr;
  void* exit_user_data = nullptr;
};

void SetError(fptn_host_error_v1* error,
    fptn_host_error_code code,
    const char* message) {
  if (error == nullptr) {
    return;
  }
  error->struct_size = sizeof(*error);
  error->code = static_cast<std::int32_t>(code);
  const auto length = std::min(std::strlen(message), sizeof(error->message) - 1U);
  std::memcpy(error->message, message, length);
  error->message[length] = '\0';
}

bool CopyInput(const char* data,
    std::size_t size,
    std::size_t max_size,
    bool allow_empty,
    std::string* output) {
  if (output == nullptr || size > max_size || (size != 0U && data == nullptr) ||
      (!allow_empty && size == 0U)) {
    return false;
  }
  if (size != 0U && std::memchr(data, '\0', size) != nullptr) {
    return false;
  }
  output->assign(data == nullptr ? "" : data, size);
  return true;
}

IPv4Address ResolveIPv4(const std::string& host, std::uint16_t port) {
  (void)port;
  boost::system::error_code error;
  const auto address = boost::asio::ip::make_address_v4(host, error);
  if (error) {
    return {};
  }
  return IPv4Address(address);
}

template <std::size_t N>
bool CopyField(char (&destination)[N], const std::string& source) {
  if (source.size() >= N) {
    return false;
  }
  std::memcpy(destination, source.data(), source.size());
  destination[source.size()] = '\0';
  return true;
}

void NotifyExit(const std::shared_ptr<SharedState>& shared,
    fptn_host_state terminal_state) {
  fptn_host_exit_callback callback = nullptr;
  void* user_data = nullptr;
  {
    const std::scoped_lock lock(shared->mutex);
    if (shared->state == FPTN_HOST_STATE_STOPPING ||
        shared->state == FPTN_HOST_STATE_STOPPED ||
        shared->state == FPTN_HOST_STATE_TERMINAL) {
      return;
    }
    shared->state = terminal_state;
    callback = shared->exit_callback;
    user_data = shared->exit_user_data;
  }
  shared->condition.notify_all();
  if (callback != nullptr) {
    callback(user_data, terminal_state);
  }
}
}  // namespace

struct fptn_host_session {
  std::mutex operation_mutex;
  std::shared_ptr<SharedState> shared = std::make_shared<SharedState>();
  std::unique_ptr<fptn::vpn::VpnManager> manager;
  std::thread monitor;
  IPv4Address server_ip;
  IPv4Address dns_ipv4;
  IPv6Address dns_ipv6;
  std::uint32_t mtu = kDefaultMtu;
};

namespace {
void StartMonitor(fptn_host_session* session) {
  const auto shared = session->shared;
  auto* manager = session->manager.get();
  session->monitor = std::thread([shared, manager]() {
    std::unique_lock<std::mutex> lock(shared->mutex);
    while (!shared->monitor_stop) {
      lock.unlock();
      const bool terminal = manager != nullptr && manager->IsTerminal();
      lock.lock();
      if (terminal) {
        lock.unlock();
        NotifyExit(shared, FPTN_HOST_STATE_TERMINAL);
        lock.lock();
        break;
      }
      shared->condition.wait_for(lock, std::chrono::milliseconds(100),
          [&shared]() { return shared->monitor_stop; });
    }
  });
}

void FillRoutePlan(fptn_host_session* session,
    fptn_host_route_plan_v1* plan) {
  const auto interface_name = session->manager->GetInterfaceName();
  const auto address_ipv4 =
      fptn::common::network::IPv4Address(FPTN_CLIENT_DEFAULT_ADDRESS_IP4)
          .ToString() +
      "/32";
  const auto address_ipv6 =
      fptn::common::network::IPv6Address(FPTN_CLIENT_DEFAULT_ADDRESS_IP6)
          .ToString() +
      "/126";
  const auto endpoint_bypass = session->server_ip.ToString() + "/32";
  plan->struct_size = sizeof(*plan);
  plan->version = 1U;
  plan->mtu = session->mtu;
  if (!CopyField(plan->interface_name, interface_name) ||
      !CopyField(plan->interface_ipv4_cidr, address_ipv4) ||
      !CopyField(plan->interface_ipv6_cidr, address_ipv6) ||
      !CopyField(plan->tunnel_route_ipv4, "0.0.0.0/0") ||
      !CopyField(plan->tunnel_route_ipv6, "::/0") ||
      !CopyField(plan->endpoint_bypass_ipv4, endpoint_bypass) ||
      !CopyField(plan->dns_ipv4, session->dns_ipv4.ToString()) ||
      !CopyField(plan->dns_ipv6, session->dns_ipv6.ToString())) {
    throw std::runtime_error("FPTN route metadata is outside ABI limits");
  }
}
}  // namespace

extern "C" {
fptn_host_session* fptn_host_session_create(
    const fptn_host_config_v1* config, fptn_host_error_v1* error) {
  return fptn_host_session_create_deferred(config, nullptr, nullptr, error);
}

fptn_host_session* fptn_host_session_create_deferred(
    const fptn_host_config_v1* config, fptn_host_authenticated_callback callback,
    void* user_data, fptn_host_error_v1* error) {
  if (config == nullptr || config->struct_size < offsetof(fptn_host_config_v1, censorship_strategy) ||
      (config->struct_size > offsetof(fptn_host_config_v1, censorship_strategy) &&
       config->struct_size < sizeof(*config)) ||
      config->abi_version != FPTN_HOST_API_VERSION || config->server_port == 0U) {
    SetError(error, FPTN_HOST_ERROR_INVALID_ARGUMENT,
        "FPTN host configuration is invalid");
    return nullptr;
  }

  try {
    std::string host;
    std::string sni;
    std::string fingerprint;
    std::string username;
    std::string password;
    SensitiveStringWiper username_wiper(&username);
    SensitiveStringWiper password_wiper(&password);
    std::string interface_name;
    std::string censorship_strategy;
    if (config->struct_size >= sizeof(*config) &&
        !CopyInput(config->censorship_strategy, config->censorship_strategy_size,
            64, true, &censorship_strategy)) {
      SetError(error, FPTN_HOST_ERROR_INVALID_ARGUMENT,
          "FPTN host configuration contains an invalid field");
      return nullptr;
    }
    if (!CopyInput(config->server_host, config->server_host_size, kMaxHostLength,
            false, &host) ||
        !CopyInput(config->sni, config->sni_size, kMaxHostLength, true, &sni) ||
        !CopyInput(config->md5_fingerprint, config->md5_fingerprint_size,
            kMaxFingerprintLength, true, &fingerprint) ||
        !CopyInput(config->username, config->username_size, kMaxCredentialLength,
            false, &username) ||
        !CopyInput(config->password, config->password_size, kMaxCredentialLength,
            false, &password) ||
        !CopyInput(config->interface_name, config->interface_name_size,
            kMaxInterfaceNameLength, true, &interface_name)) {
      SetError(error, FPTN_HOST_ERROR_INVALID_ARGUMENT,
          "FPTN host configuration contains an invalid field");
      return nullptr;
    }

    auto session = std::make_unique<fptn_host_session>();
    session->mtu =
        config->mtu == 0U ? kDefaultMtu : static_cast<std::uint32_t>(config->mtu);
    if (session->mtu < kMinMtu || session->mtu > kMaxMtu) {
      SetError(error, FPTN_HOST_ERROR_INVALID_ARGUMENT,
          "FPTN MTU is outside the supported range");
      return nullptr;
    }

    session->server_ip = ResolveIPv4(host, config->server_port);
    if (session->server_ip.IsEmpty()) {
      SetError(error, FPTN_HOST_ERROR_RESOLVE_FAILED,
          "FPTN server did not resolve to an IPv4 address");
      return nullptr;
    }
    if (sni.empty()) {
      sni = FPTN_DEFAULT_SNI;
    }
    if (interface_name.empty()) {
      interface_name = "ozero-fptn";
    }

    const auto tun_ipv4 =
        fptn::common::network::IPv4Address(FPTN_CLIENT_DEFAULT_ADDRESS_IP4);
    const auto tun_ipv6 =
        fptn::common::network::IPv6Address(FPTN_CLIENT_DEFAULT_ADDRESS_IP6);
    auto shared = session->shared;
    auto http_client = std::make_unique<fptn::vpn::http::Client>(
        fptn::protocol::https::ConnectionConfig{
            .common = {
                .server_ip = session->server_ip,
                .server_port = config->server_port,
                .sni = std::move(sni),
                .md5_fingerprint = std::move(fingerprint),
                .client_version = FPTN_VERSION,
                .censorship_strategy = fptn::wrapper::ParseCensorshipStrategy(censorship_strategy),
                .tun_interface_address_ipv4 = tun_ipv4,
                .tun_interface_address_ipv6 = tun_ipv6,
                .on_connected_callback = [shared]() {
                  {
                    const std::scoped_lock lock(shared->mutex);
                    shared->connected = true;
                  }
                  shared->condition.notify_all();
                },
            }});

    const bool login_ok = http_client->Login(username, password);
    if (!username.empty()) {
      std::fill(username.begin(), username.end(), '\0');
    }
    if (!password.empty()) {
      std::fill(password.begin(), password.end(), '\0');
    }
    username.clear();
    password.clear();
    if (!login_ok) {
      const auto code = http_client->LatestErrorCode();
      SetError(error, (code == 401 || code == 403) ? FPTN_HOST_ERROR_CREDENTIAL_REJECTED
                                                 : FPTN_HOST_ERROR_AUTHENTICATION_FAILED,
          "FPTN authentication failed");
      return nullptr;
    }
    if (callback != nullptr && callback(user_data) != 1) {
      SetError(error, FPTN_HOST_ERROR_TERMINATED, "FPTN authentication was not accepted");
      return nullptr;
    }
    const auto dns = http_client->GetDns();
    session->dns_ipv4 = dns.first;
    session->dns_ipv6 = dns.second;
    if (session->dns_ipv4.IsEmpty() || session->dns_ipv6.IsEmpty()) {
      SetError(error, FPTN_HOST_ERROR_DNS_FAILED,
          "FPTN did not provide usable DNS addresses");
      return nullptr;
    }

    auto virtual_interface =
        std::make_shared<fptn::common::network::TunInterface>(
            fptn::common::network::TunInterface::Config{
                .name = std::move(interface_name),
                .mtu_size = static_cast<int>(session->mtu),
                .using_rate_calculator = false,
                .ipv4_addr = tun_ipv4,
                .ipv4_netmask = 32,
                .ipv6_addr = tun_ipv6,
                .ipv6_netmask = 126});
    session->manager = std::make_unique<fptn::vpn::VpnManager>(
        fptn::vpn::VpnManager::Config{
            .http_client = std::move(http_client),
            .route_manager = nullptr,
            .virtual_net_interface = std::move(virtual_interface),
            .plugins = {}});
    SetError(error, FPTN_HOST_ERROR_NONE, "");
    return session.release();
  } catch (...) {
    SetError(error, FPTN_HOST_ERROR_INTERNAL,
        "FPTN host session initialization failed");
    return nullptr;
  }
}

int32_t fptn_host_session_start(fptn_host_session* session,
    uint32_t timeout_ms,
    fptn_host_route_plan_v1* route_plan,
    fptn_host_error_v1* error) {
  if (session == nullptr || route_plan == nullptr ||
      route_plan->struct_size < sizeof(*route_plan) || timeout_ms == 0U ||
      timeout_ms > 300000U) {
    SetError(error, FPTN_HOST_ERROR_INVALID_ARGUMENT,
        "FPTN start arguments are invalid");
    return 0;
  }
  {
    const std::scoped_lock lock(session->operation_mutex);
    {
      const std::scoped_lock state_lock(session->shared->mutex);
      if (session->shared->state != FPTN_HOST_STATE_CREATED ||
          session->shared->stop_requested) {
        SetError(error, FPTN_HOST_ERROR_INVALID_ARGUMENT,
            "FPTN session cannot be started in its current state");
        return 0;
      }
      session->shared->state = FPTN_HOST_STATE_STARTING;
    }
    if (!session->manager || !session->manager->Start()) {
      if (session->manager) {
        session->manager->Stop();
      }
      {
        const std::scoped_lock state_lock(session->shared->mutex);
        session->shared->state = FPTN_HOST_STATE_FAILED;
      }
      session->shared->condition.notify_all();
      SetError(error, FPTN_HOST_ERROR_TUN_START_FAILED,
          "FPTN native tunnel could not start");
      return 0;
    }
    try {
      StartMonitor(session);
    } catch (...) {
      session->manager->Stop();
      const std::scoped_lock state_lock(session->shared->mutex);
      session->shared->state = FPTN_HOST_STATE_FAILED;
      SetError(error, FPTN_HOST_ERROR_INTERNAL,
          "FPTN runtime monitor could not start");
      return 0;
    }
  }

  const auto shared = session->shared;
  std::unique_lock<std::mutex> lock(shared->mutex);
  const bool signaled = shared->condition.wait_for(lock,
      std::chrono::milliseconds(timeout_ms), [&shared]() {
        return shared->connected || shared->stop_requested ||
               shared->state == FPTN_HOST_STATE_TERMINAL;
      });
  if (!signaled) {
    shared->state = FPTN_HOST_STATE_FAILED;
    lock.unlock();
    if (!fptn_host_session_stop(session, error)) {
      return 0;
    }
    SetError(error, FPTN_HOST_ERROR_TIMEOUT, "FPTN connection readiness timed out");
    return 0;
  }
  if (shared->stop_requested) {
    SetError(error, FPTN_HOST_ERROR_STOP_FAILED,
        "FPTN start was cancelled during shutdown");
    return 0;
  }
  if (shared->state == FPTN_HOST_STATE_TERMINAL) {
    lock.unlock();
    if (!fptn_host_session_stop(session, error)) {
      return 0;
    }
    SetError(error, FPTN_HOST_ERROR_TERMINATED,
        "FPTN stopped before the connection became ready");
    return 0;
  }
  lock.unlock();

  try {
    if (session->manager->IsTerminal()) {
      NotifyExit(shared, FPTN_HOST_STATE_TERMINAL);
      if (!fptn_host_session_stop(session, error)) {
        return 0;
      }
      SetError(error, FPTN_HOST_ERROR_TERMINATED,
          "FPTN stopped before the connection became ready");
      return 0;
    }
    FillRoutePlan(session, route_plan);
  } catch (...) {
    if (!fptn_host_session_stop(session, error)) {
      return 0;
    }
    SetError(error, FPTN_HOST_ERROR_INTERNAL,
        "FPTN route metadata could not be created");
    return 0;
  }

  bool ready = false;
  {
    const std::scoped_lock state_lock(shared->mutex);
    if (shared->state != FPTN_HOST_STATE_TERMINAL &&
        !shared->stop_requested) {
      shared->state = FPTN_HOST_STATE_READY;
      ready = true;
    }
  }
  if (!ready) {
    if (!fptn_host_session_stop(session, error)) {
      return 0;
    }
    SetError(error, FPTN_HOST_ERROR_TERMINATED,
        "FPTN stopped before the connection became ready");
    return 0;
  }
  SetError(error, FPTN_HOST_ERROR_NONE, "");
  return 1;
}

int32_t fptn_host_session_set_exit_callback(fptn_host_session* session,
    fptn_host_exit_callback callback,
    void* user_data) {
  if (session == nullptr) {
    return 0;
  }
  fptn_host_state current_state;
  {
    const std::scoped_lock lock(session->shared->mutex);
    session->shared->exit_callback = callback;
    session->shared->exit_user_data = user_data;
    current_state = session->shared->state;
  }
  if (callback != nullptr &&
      (current_state == FPTN_HOST_STATE_TERMINAL ||
          current_state == FPTN_HOST_STATE_STOPPED)) {
    callback(user_data, current_state);
  }
  return 1;
}

fptn_host_state fptn_host_session_state(fptn_host_session* session) {
  if (session == nullptr) {
    return FPTN_HOST_STATE_FAILED;
  }
  const std::scoped_lock lock(session->shared->mutex);
  return session->shared->state;
}

int32_t fptn_host_session_is_alive(fptn_host_session* session) {
  if (session == nullptr) {
    return 0;
  }
  const std::scoped_lock lock(session->shared->mutex);
  return session->shared->state == FPTN_HOST_STATE_READY ? 1 : 0;
}

int32_t fptn_host_session_stop(
    fptn_host_session* session, fptn_host_error_v1* error) {
  if (session == nullptr) {
    SetError(error, FPTN_HOST_ERROR_INVALID_ARGUMENT,
        "FPTN session handle is null");
    return 0;
  }
  {
    const std::scoped_lock state_lock(session->shared->mutex);
    if (session->shared->state == FPTN_HOST_STATE_STOPPED &&
        session->manager == nullptr) {
      SetError(error, FPTN_HOST_ERROR_NONE, "");
      return 1;
    }
    session->shared->state = FPTN_HOST_STATE_STOPPING;
    session->shared->stop_requested = true;
    session->shared->monitor_stop = true;
  }
  session->shared->condition.notify_all();

  std::unique_lock<std::mutex> operation_lock(session->operation_mutex);
  if (session->monitor.joinable()) {
    session->monitor.join();
  }
  try {
    if (session->manager && !session->manager->Stop()) {
      SetError(error, FPTN_HOST_ERROR_STOP_FAILED,
          "FPTN native tunnel cleanup is incomplete");
      const std::scoped_lock state_lock(session->shared->mutex);
      session->shared->state = FPTN_HOST_STATE_FAILED;
      return 0;
    }
    if (session->manager &&
        !session->manager->GetInterfaceName().empty()) {
      SetError(error, FPTN_HOST_ERROR_STOP_FAILED,
          "FPTN native interface is still owned");
      const std::scoped_lock state_lock(session->shared->mutex);
      session->shared->state = FPTN_HOST_STATE_FAILED;
      return 0;
    }
    session->manager.reset();
    {
      const std::scoped_lock state_lock(session->shared->mutex);
      session->shared->state = FPTN_HOST_STATE_STOPPED;
    }
    SetError(error, FPTN_HOST_ERROR_NONE, "");
    return 1;
  } catch (...) {
    const std::scoped_lock state_lock(session->shared->mutex);
    session->shared->state = FPTN_HOST_STATE_FAILED;
    SetError(error, FPTN_HOST_ERROR_STOP_FAILED,
        "FPTN native tunnel cleanup failed");
    return 0;
  }
}

int32_t fptn_host_session_destroy(
    fptn_host_session* session, fptn_host_error_v1* error) {
  if (session == nullptr) {
    SetError(error, FPTN_HOST_ERROR_NONE, "");
    return 1;
  }
  if (!fptn_host_session_stop(session, error)) {
    return 0;
  }
  delete session;
  return 1;
}
}  // extern "C"
