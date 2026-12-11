#pragma once

#include <boost/asio/ip/address_v4.hpp>
#include <string>
#include <cstdlib>
#include <stdexcept>
#include <string_view>

namespace fixture {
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
  Address(const char* text) : value(text) {}
  Address(boost::asio::ip::address_v4 ip) : value(ip.to_string()) {}
  bool IsEmpty() const { return value.empty(); }
  std::string ToString() const {
    // Faults in route metadata supplied by the external network library.
    using fixture::scenario;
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
