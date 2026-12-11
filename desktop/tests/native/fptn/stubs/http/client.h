#pragma once

#include <cstdlib>
#include <stdexcept>
#include <string_view>
#include "fptn-protocol-lib/https/connection_config.h"

namespace fixture {
inline std::string_view scenario = [] {
  const char* value = std::getenv("FPTN_TEST_CASE");
  return value ? value : "";
}();
}

namespace fptn::vpn::http {
struct Client {
  protocol::https::ConnectionConfig config;
  explicit Client(protocol::https::ConnectionConfig input) : config(std::move(input)) {}

  bool Login(const std::string& username, const std::string& password) {
    if (fixture::scenario == "throw") throw std::runtime_error(password);
    return username == "u" && password == "p" && !config.common.sni.empty();
  }

  std::pair<common::network::IPv4Address, common::network::IPv6Address> GetDns() {
    return {fixture::scenario == "no4" ? "" : "192.0.2.53",
            fixture::scenario == "no6" ? "" : "2001:db8::53"};
  }
};
}
