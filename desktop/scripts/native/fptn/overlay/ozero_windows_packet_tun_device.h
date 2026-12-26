// Windows desktop host: the broker owns Wintun; this device exchanges framed
// IP packets with the authenticated parent process over a one-shot loopback socket.
#pragma once
#define OZERO_FPTN_OWNED_TUN_DEVICE 1

#include <winsock2.h>
#include <ws2tcpip.h>
#include <openssl/crypto.h>
#include <array>
#include <atomic>
#include <chrono>
#include <cstdint>
#include <cstring>
#include <mutex>
#include <stdexcept>
#include <string>
#include <thread>

namespace fptn::common::network {

inline std::mutex packet_config_mutex;
inline std::array<unsigned char, 32> packet_secret {};
inline std::uint16_t packet_port = 0;

inline bool ConfigurePacketChannel(std::uint16_t port, const char* hex, std::size_t size) {
  if (port == 0 || hex == nullptr || size != 64) return false;
  std::array<unsigned char, 32> decoded {};
  for (std::size_t i = 0; i < decoded.size(); ++i) {
    const auto digit = [](char c) -> int {
      if (c >= '0' && c <= '9') return c - '0';
      if (c >= 'a' && c <= 'f') return c - 'a' + 10;
      return -1;
    };
    const int high = digit(hex[i * 2]);
    const int low = digit(hex[i * 2 + 1]);
    if (high < 0 || low < 0) {
      OPENSSL_cleanse(decoded.data(), decoded.size());
      return false;
    }
    decoded[i] = static_cast<unsigned char>((high << 4) | low);
  }
  std::lock_guard<std::mutex> lock(packet_config_mutex);
  if (packet_port != 0) {
    OPENSSL_cleanse(decoded.data(), decoded.size());
    return false;
  }
  packet_port = port;
  packet_secret = decoded;
  OPENSSL_cleanse(decoded.data(), decoded.size());
  return true;
}

class WinTunDevice {
 public:
  WinTunDevice() = default;
  WinTunDevice(const WinTunDevice&) = delete;
  WinTunDevice& operator=(const WinTunDevice&) = delete;
  ~WinTunDevice() { Close(); }

  bool Open(const std::string& name) {
    if (name != "ozero-fptn" || socket_ != INVALID_SOCKET) return false;
    std::array<unsigned char, 32> expected {};
    std::uint16_t port;
    {
      std::lock_guard<std::mutex> lock(packet_config_mutex);
      port = packet_port;
      expected = packet_secret;
      packet_port = 0;
      OPENSSL_cleanse(packet_secret.data(), packet_secret.size());
    }
    if (port == 0) return false;
    WSADATA data {};
    if (WSAStartup(MAKEWORD(2, 2), &data) != 0) {
      OPENSSL_cleanse(expected.data(), expected.size());
      return false;
    }
    started_ = true;
    socket_ = ::socket(AF_INET, SOCK_STREAM, IPPROTO_TCP);
    sockaddr_in address {};
    address.sin_family = AF_INET;
    address.sin_addr.s_addr = htonl(INADDR_LOOPBACK);
    address.sin_port = htons(port);
    DWORD timeout = 5000;
    bool ok = socket_ != INVALID_SOCKET &&
        setsockopt(socket_, SOL_SOCKET, SO_RCVTIMEO, reinterpret_cast<const char*>(&timeout), sizeof(timeout)) == 0 &&
        connect(socket_, reinterpret_cast<const sockaddr*>(&address), sizeof(address)) == 0;
    std::array<unsigned char, 32> received {};
    std::size_t offset = 0;
    while (ok && offset < received.size()) {
      const int count = recv(socket_, reinterpret_cast<char*>(received.data() + offset),
          static_cast<int>(received.size() - offset), 0);
      if (count <= 0) { ok = false; break; }
      offset += static_cast<std::size_t>(count);
    }
    ok = ok && CRYPTO_memcmp(expected.data(), received.data(), expected.size()) == 0;
    OPENSSL_cleanse(expected.data(), expected.size());
    OPENSSL_cleanse(received.data(), received.size());
    u_long nonblocking = 1;
    ok = ok && ioctlsocket(socket_, FIONBIO, &nonblocking) == 0;
    if (!ok) { Close(); return false; }
    name_ = name;
    return true;
  }

  void Close() {
    if (socket_ != INVALID_SOCKET) {
      shutdown(socket_, SD_BOTH);
      closesocket(socket_);
      socket_ = INVALID_SOCKET;
    }
    if (started_) { WSACleanup(); started_ = false; }
    name_.clear();
  }
  [[nodiscard]] const std::string& GetName() const { return name_; }
  bool ConfigureIPv4(const std::string& address, int prefix) {
    ipv4_ = address == "10.0.0.1" && prefix == 32;
    return ipv4_;
  }
  bool ConfigureIPv6(const std::string& address, int prefix) {
    in6_addr observed {}, expected {};
    ipv6_ = prefix == 126 && inet_pton(AF_INET6, address.c_str(), &observed) == 1 &&
        inet_pton(AF_INET6, "fd00::1", &expected) == 1 &&
        std::memcmp(&observed, &expected, sizeof(expected)) == 0;
    return ipv6_;
  }
  void SetNonBlocking(bool) const {}
  void SetMTU(int mtu) {
    if (mtu != 1420) throw std::runtime_error("FPTN packet MTU is invalid");
    mtu_ = mtu;
  }
  bool BringUp() const { return socket_ != INVALID_SOCKET && ipv4_ && ipv6_ && mtu_ == 1420; }
  static void SetStopFlag(const std::atomic<bool>*) {}

  int Read(void* buffer, int size) {
    if (socket_ == INVALID_SOCKET || buffer == nullptr || size <= 0) return 0;
    while (header_used_ < header_.size()) {
      const int count = recv(socket_, reinterpret_cast<char*>(header_.data() + header_used_),
          static_cast<int>(header_.size() - header_used_), 0);
      if (count <= 0) return ReceiveFailure(count);
      header_used_ += static_cast<std::size_t>(count);
    }
    if (body_size_ == 0) {
      body_size_ = (static_cast<std::uint32_t>(header_[0]) << 24) |
          (static_cast<std::uint32_t>(header_[1]) << 16) |
          (static_cast<std::uint32_t>(header_[2]) << 8) | header_[3];
      if (body_size_ == 0 || body_size_ > packet_.size() || body_size_ > static_cast<unsigned>(size)) {
        shutdown(socket_, SD_BOTH);
        return 0;
      }
    }
    while (body_used_ < body_size_) {
      const int count = recv(socket_, reinterpret_cast<char*>(packet_.data() + body_used_),
          static_cast<int>(body_size_ - body_used_), 0);
      if (count <= 0) return ReceiveFailure(count);
      body_used_ += static_cast<std::size_t>(count);
    }
    std::memcpy(buffer, packet_.data(), body_size_);
    const int result = static_cast<int>(body_size_);
    header_used_ = body_used_ = body_size_ = 0;
    return result;
  }

  int Write(const void* data, int size) {
    if (socket_ == INVALID_SOCKET || data == nullptr || size <= 0 || size > 65535) return 0;
    const std::array<unsigned char, 4> header {
        static_cast<unsigned char>(size >> 24), static_cast<unsigned char>(size >> 16),
        static_cast<unsigned char>(size >> 8), static_cast<unsigned char>(size)};
    const auto deadline = std::chrono::steady_clock::now() + std::chrono::seconds(2);
    if (!SendAll(header.data(), header.size(), deadline) ||
        !SendAll(static_cast<const unsigned char*>(data), static_cast<std::size_t>(size), deadline)) {
      shutdown(socket_, SD_BOTH);
      return 0;
    }
    return size;
  }

 private:
  int ReceiveFailure(int count) {
    if (count < 0 && WSAGetLastError() == WSAEWOULDBLOCK) {
      std::this_thread::sleep_for(std::chrono::milliseconds(1));
    } else {
      shutdown(socket_, SD_BOTH);
    }
    return 0;
  }
  bool SendAll(const unsigned char* data, std::size_t size, std::chrono::steady_clock::time_point deadline) {
    std::size_t offset = 0;
    while (offset < size && std::chrono::steady_clock::now() < deadline) {
      const int count = send(socket_, reinterpret_cast<const char*>(data + offset),
          static_cast<int>(size - offset), 0);
      if (count > 0) { offset += static_cast<std::size_t>(count); continue; }
      if (count == 0 || WSAGetLastError() != WSAEWOULDBLOCK) return false;
      std::this_thread::sleep_for(std::chrono::milliseconds(1));
    }
    return offset == size;
  }
  SOCKET socket_ = INVALID_SOCKET;
  bool started_ = false;
  bool ipv4_ = false;
  bool ipv6_ = false;
  int mtu_ = 0;
  std::string name_;
  std::array<unsigned char, 4> header_ {};
  std::array<unsigned char, 65535> packet_ {};
  std::size_t header_used_ = 0;
  std::size_t body_used_ = 0;
  std::size_t body_size_ = 0;
};
}  // namespace fptn::common::network
