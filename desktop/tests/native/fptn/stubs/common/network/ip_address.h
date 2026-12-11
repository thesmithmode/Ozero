#pragma once

#include <boost/asio/ip/address_v4.hpp>
#include <string>

constexpr auto FPTN_CLIENT_DEFAULT_ADDRESS_IP4 = "192.0.2.2";
constexpr auto FPTN_CLIENT_DEFAULT_ADDRESS_IP6 = "2001:db8::2";

namespace fptn::common::network {
struct Address {
  std::string value;
  Address() = default;
  Address(const char* text) : value(text) {}
  Address(boost::asio::ip::address_v4 ip) : value(ip.to_string()) {}
  bool IsEmpty() const { return value.empty(); }
  std::string ToString() const { return value; }
};
using IPv4Address = Address;
using IPv6Address = Address;
}
