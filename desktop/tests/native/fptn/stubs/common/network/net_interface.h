#pragma once

#include "common/network/ip_address.h"

namespace fptn::common::network {
struct TunInterface {
  struct Config {
    std::string name;
    int mtu_size;
    bool using_rate_calculator;
    IPv4Address ipv4_addr;
    int ipv4_netmask;
    IPv6Address ipv6_addr;
    int ipv6_netmask;
  };
  Config config;
  explicit TunInterface(Config input) : config(std::move(input)) {
    if (fixture::scenario == "interface_throw") throw std::runtime_error("interface");
  }
};
}
