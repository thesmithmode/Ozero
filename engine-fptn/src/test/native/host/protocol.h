#pragma once

#include <arpa/inet.h>
#include <atomic>
#include <cassert>
#include <chrono>
#include <future>
#include <functional>
#include <memory>
#include <mutex>
#include <semaphore>
#include <stdexcept>
#include <string>
#include <thread>
#include <vector>

namespace fixture {
inline int fail_config_allocation = -1;
inline int fail_sni_allocation = -1;
inline thread_local int allocations_left = -1;
inline bool allocation_failed = false;
inline std::function<void()> before_validation;
inline std::function<void()> before_parse;
}

namespace fptn::logger {
inline int initializations = 0;
inline bool init(std::string name) {
  assert(name == "fptn-android-client");
  ++initializations;
  return true;
}
inline std::binary_semaphore invalid_ip{0};
template<class... Args>
void log(std::string message, Args&&...) {
  if (fixture::fail_sni_allocation >= 0) {
    fixture::allocations_left = fixture::fail_sni_allocation;
    fixture::fail_sni_allocation = -1;
  }
  if (message == "Invalid server IP address") invalid_ip.release();
}
}
#define SPDLOG_INFO fptn::logger::log
#define SPDLOG_WARN fptn::logger::log
#define SPDLOG_ERROR fptn::logger::log

namespace fptn::common::network {
struct IPv4Address {
  std::string text;
  static IPv4Address Create(std::string ip) { return {ip}; }
  bool IsValid() const {
    // Arm once per test after the worker starts, before copying config.
    if (fixture::fail_config_allocation >= 0) {
      fixture::allocations_left = fixture::fail_config_allocation;
      fixture::fail_config_allocation = -1;
    }
    if (fixture::before_validation) fixture::before_validation();
    in_addr address{};
    return inet_pton(AF_INET, text.c_str(), &address) == 1;
  }
};
struct IPv6Address { std::string text; };
using IPPacketData = std::vector<uint8_t>;
struct IPPacket {
  IPPacketData data;
  const IPPacketData& Data() const { return data; }
  static std::shared_ptr<IPPacket> Parse(IPPacketData data) {
    if (fixture::before_parse) fixture::before_parse();
    if (data.size() < 20 || data.front() >> 4 != 4) return nullptr;
    return std::make_shared<IPPacket>(std::move(data));
  }
};
using BatchIPPacketPtr = std::vector<std::shared_ptr<IPPacket>>;
}

namespace fptn::protocol::https {
enum class CensorshipStrategy {
  kSni, kTlsObfuscator, kSniRealityMode,
  kSniRealityModeChrome149, kSniRealityModeChrome148, kSniRealityModeChrome147,
  kSniRealityModeChrome146, kSniRealityModeChrome145,
  kSniRealityModeFirefox151, kSniRealityModeFirefox150, kSniRealityModeFirefox149,
  kSniRealityModeYandex26_4, kSniRealityModeYandex26_3, kSniRealityModeYandex25,
  kSniRealityModeYandex24, kSniRealityModeSafari26_5, kSniRealityModeSafari26_4
};
struct Response {
  int code;
  std::string body, errmsg;
};
struct Endpoint {
  std::string host;
  int port;
  std::string sni, fingerprint;
  CensorshipStrategy strategy;
};
inline Endpoint endpoint;
inline Response response;
inline bool handshake = true, throw_download = false;
inline bool fail_handshake = false, fail_constructor = false;
inline bool fail_after_handshake = false;
inline int downloads = 0, timeout = 0;
inline std::string path, payload, content_type;
struct ApiClient {
  ApiClient(std::string host, int port, CensorshipStrategy strategy)
      : ApiClient(host, port, "", "", strategy) {}
  ApiClient(std::string host, int port, std::string sni, std::string fingerprint,
            CensorshipStrategy strategy) {
    if (fail_constructor) throw std::runtime_error("client unavailable");
    endpoint = {host, port, sni, fingerprint, strategy};
  }
  bool TestHandshake(int seconds) {
    assert(seconds == 10);
    if (fail_handshake) throw std::runtime_error("timeout");
    if (fail_after_handshake) fail_constructor = true;
    return handshake;
  }
  Response Get(std::string handle, int seconds) {
    ++downloads;
    timeout = seconds;
    path = handle;
    if (throw_download) throw std::runtime_error("download");
    return response;
  }
  Response Post(std::string handle, std::string body, std::string type, int seconds) {
    path = handle;
    payload = body;
    content_type = type;
    if (throw_download) throw std::runtime_error("download");
    timeout = seconds;
    return response;
  }
};
namespace net = fptn::common::network;
struct ConnectionConfig {
  struct {
    net::IPv4Address server_ip;
    uint16_t server_port;
    std::string sni, md5_fingerprint, client_version;
    CensorshipStrategy censorship_strategy;
    net::IPv4Address tun_interface_address_ipv4;
    net::IPv6Address tun_interface_address_ipv6;
    std::function<void()> on_connected_callback;
    std::function<void(net::BatchIPPacketPtr)> recv_ip_packet_batch_callback;
    std::function<void(int)> on_socket_opened_callback;
  } common;
};
}

namespace fptn::protocol::connection::strategies {
enum class ConnectionStrategy { kSingleRollingTunnel, kDualRollingTunnel,
                                kTripleRollingTunnel, kBrowserMimicry };
inline ConnectionStrategy selected;
inline https::ConnectionConfig config;
inline std::binary_semaphore started{0};
inline bool retry = false, ready = true;
inline bool fail_factory = false, null_factory = false, expire_window = false;
inline thread_local std::chrono::seconds offset{};
inline std::promise<void>* worker_exited = nullptr;
inline int attempts = 0, send_error = 0, stop_error = 0;
inline common::network::IPPacketData sent;
struct Connection {
  std::atomic<bool> stopped{false};
  void Start() {
    fixture::allocations_left = -1;
    ++attempts;
    if (worker_exited && attempts == 1) worker_exited->set_value_at_thread_exit();
    if (expire_window && attempts <= 2) {
      if (attempts == 1) offset += std::chrono::seconds(61);
      throw std::runtime_error("connection lost");
    }
    if (retry) {
      if (attempts == 1) throw std::runtime_error("start");
      throw 1;
    }
    started.release();
    stopped.wait(false);
  }
  void Stop() {
    if (stop_error) throw std::runtime_error("stop failed");
    stopped = true;
    stopped.notify_all();
  }
  bool IsStarted() const { return ready && !stopped; }
  void Send(std::shared_ptr<common::network::IPPacket> packet) {
    if (send_error == 1) throw std::runtime_error("send");
    if (send_error == 2) throw 2;
    sent = packet->Data();
  }
};
using StrategyConnectionPtr = std::shared_ptr<Connection>;
template<ConnectionStrategy strategy>
struct Factory {
  static StrategyConnectionPtr Create(std::string credential, https::ConnectionConfig input) {
    assert(credential == "fixture");
    if (null_factory) return nullptr;
    if (fail_factory) throw std::runtime_error("factory");
    selected = strategy;
    config = std::move(input);
    return std::make_shared<Connection>();
  }
};
using SingleRollingTunnel = Factory<ConnectionStrategy::kSingleRollingTunnel>;
using DualRollingTunnel = Factory<ConnectionStrategy::kDualRollingTunnel>;
using TripleRollingTunnel = Factory<ConnectionStrategy::kTripleRollingTunnel>;
using BrowserMimicry = Factory<ConnectionStrategy::kBrowserMimicry>;
}
