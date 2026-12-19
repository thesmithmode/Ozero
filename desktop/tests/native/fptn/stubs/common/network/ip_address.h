#pragma once

#include <boost/asio/ip/address_v4.hpp>
#include <semaphore>
#include <string>
#include <cstdlib>
#include <stdexcept>
#include <string_view>

namespace fixture {
inline std::binary_semaphore formatting{0}, resume_format{0};
inline std::string_view scenario = [] {
  const char* value = std::getenv("FPTN_TEST_CASE");
  return value ? value : "";
}();
}

constexpr auto FPTN_CLIENT_DEFAULT_ADDRESS_IP4 = "192.0.2.2";
constexpr auto FPTN_CLIENT_DEFAULT_ADDRESS_IP6 = "2001:db8::2";

namespace fptn::common::network {
struct Address {
  std::string value;
  Address() = default;
  Address(Address&&) = default;
  Address& operator=(Address&&) = default;
  Address(const Address& other) { *this = other; }
  Address& operator=(const Address& other) {
    if (fixture::scenario.starts_with("copy_address:") &&
        fixture::scenario.substr(13) == other.value) throw std::runtime_error("copy address");
    value = other.value;
    return *this;
  }
  Address(const char* text) : value(text) {
    if (fixture::scenario.starts_with("reject_address:") &&
        fixture::scenario.substr(15) == value) throw std::invalid_argument("address");
  }
  Address(boost::asio::ip::address_v4 ip) : value(ip.to_string()) {
    if (fixture::scenario == "reject_endpoint") throw std::invalid_argument("endpoint");
  }
  bool IsEmpty() const { return value.empty(); }
  std::string ToString() const {
    // Faults in route metadata supplied by the external network library.
    using fixture::scenario;
    if (scenario == "stop_during_format" && value == FPTN_CLIENT_DEFAULT_ADDRESS_IP4) {
      // The interface name has been copied. Hold the formatter, not the
      // manager, so shutdown can finish while the route plan is being built.
      fixture::formatting.release();
      fixture::resume_format.acquire();
    }
    if (scenario.starts_with("format_throw:") && scenario.substr(13) == value)
      throw std::runtime_error("address conversion");
    if (scenario.starts_with("too_long:") && scenario.substr(9) == value)
      return std::string(128, 'x');
    return value;
  }
};
using IPv4Address = Address;
using IPv6Address = Address;
}
