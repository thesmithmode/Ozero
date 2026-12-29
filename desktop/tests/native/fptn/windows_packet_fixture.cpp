// Build-time integration fixture only; never copied into the desktop package.
#include "ozero_windows_packet_tun_device.h"

#include <chrono>
#include <cstdint>
#include <iostream>
#include <string>
#include <thread>

int main() {
  unsigned port = 0;
  std::string secret;
  if (!(std::cin >> port >> secret) || port == 0 || port > 65535 ||
      !fptn::common::network::ConfigurePacketChannel(static_cast<std::uint16_t>(port), secret.data(), secret.size())) {
    return 1;
  }
  OPENSSL_cleanse(secret.data(), secret.size());
  fptn::common::network::WinTunDevice device;
  if (!device.Open("ozero-fptn")) return 2;
  if (!device.ConfigureIPv4("10.0.0.1", 32) || !device.ConfigureIPv6("fd00::1", 126)) return 3;
  device.SetMTU(1420);
  if (!device.BringUp()) return 4;
  std::array<unsigned char, 20> packet {};
  const auto deadline = std::chrono::steady_clock::now() + std::chrono::seconds(5);
  int count = 0;
  while (count == 0 && std::chrono::steady_clock::now() < deadline) {
    count = device.Read(packet.data(), static_cast<int>(packet.size()));
  }
  if (count != static_cast<int>(packet.size()) || packet[0] != 0x45 || packet[3] != 20 || packet[19] != 0x17) {
    return 5;
  }
  packet[19] = 0x29;
  if (device.Write(packet.data(), static_cast<int>(packet.size())) != static_cast<int>(packet.size())) return 6;
  device.Close();
  return 0;
}
