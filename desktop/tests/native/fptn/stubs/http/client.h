#pragma once

#include <cstdlib>
#include <cstdio>
#include <iostream>
#include <stdexcept>
#include <string_view>
#include "fptn-protocol-lib/https/connection_config.h"

namespace fixture {
inline void (*observe_credentials)(const std::string&, const std::string&) = nullptr;
}

namespace fptn::vpn::http {
struct Client {
  protocol::https::ConnectionConfig config;
  explicit Client(protocol::https::ConnectionConfig input) : config(std::move(input)) {
    if (fixture::scenario == "client_throw") throw std::runtime_error("client");
  }

  bool Login(const std::string& username, const std::string& password) {
    if (fixture::scenario == "stdout_log" || fixture::scenario == "stdout_log_fail") {
      std::printf("native C log: %s\n", password.c_str());
      std::cout << "native C++ log: " << password << std::endl;
      std::fflush(stdout);
      if (fixture::scenario == "stdout_log_fail") return false;
    }
    if (fixture::observe_credentials) fixture::observe_credentials(username, password);
    if (fixture::scenario == "throw") throw std::runtime_error(password);
    return username == "u" && password == "p" && !config.common.sni.empty();
  }

  std::pair<common::network::IPv4Address, common::network::IPv6Address> GetDns() {
    if (fixture::scenario == "dns_throw") throw std::runtime_error("dns");
    if (fixture::scenario == "expanded_dns")
      return {"192.0.2.53", "2001:0db8:0000:0000:0000:0000:0000:0053"};
    return {fixture::scenario == "no4" ? "" : "192.0.2.53",
            fixture::scenario == "no6" ? "" : "2001:db8::53"};
  }
};
}
