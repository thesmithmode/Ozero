#include <cstddef>
#include <cstdint>
#include <cstdlib>
#include <string_view>

extern "C" int fptn_host_windows_set_packet_channel(
    std::uint16_t port, const char* secret, std::size_t size) {
  if (std::getenv("FPTN_REJECT_PACKET_CHANNEL") || port == 0 || !secret || size != 64) return 0;
  for (const char digit : std::string_view(secret, size)) {
    if (!((digit >= '0' && digit <= '9') || (digit >= 'a' && digit <= 'f'))) return 0;
  }
  return 1;
}
