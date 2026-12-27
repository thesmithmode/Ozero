#pragma once

#include <cstdlib>
#include <chrono>
#include <cstdio>
#include <iostream>
#include <stdexcept>
#include <string_view>
#include <thread>
#include "fptn-protocol-lib/https/connection_config.h"

namespace fixture {
inline void (*observe_credentials)(const std::string&, const std::string&) = nullptr;
inline void (*observe_strategy)(fptn::protocol::https::CensorshipStrategy) = nullptr;
}

namespace fptn::vpn::http {
struct Client {
  protocol::https::ConnectionConfig config;
  explicit Client(protocol::https::ConnectionConfig input) : config(std::move(input)) {
    if (fixture::scenario == "client_throw") throw std::runtime_error("client");
  }

  bool Login(const std::string& username, const std::string& password) {
    if (fixture::scenario == "login_401" || fixture::scenario == "login_403" || fixture::scenario == "login_500") return false;
    if (fixture::scenario == "slow_login") std::this_thread::sleep_for(std::chrono::seconds(2));
    if (fixture::scenario == "stdout_log" || fixture::scenario == "stdout_log_fail") {
      std::printf("native C log: %s\n", password.c_str());
      std::cout << "native C++ log: " << password << std::endl;
      std::fflush(stdout);
      if (fixture::scenario == "stdout_log_fail") return false;
    }
    if (fixture::observe_credentials) fixture::observe_credentials(username, password);
    if (fixture::observe_strategy) fixture::observe_strategy(config.common.censorship_strategy);
    using Strategy = protocol::https::CensorshipStrategy;
    if (fixture::scenario == "expect_sni" && config.common.censorship_strategy != Strategy::kSni) return false;
    if (fixture::scenario == "expect_chrome" && config.common.censorship_strategy != Strategy::kSniRealityModeChrome149) return false;
    if (fixture::scenario == "throw") throw std::runtime_error(password);
    return username == "u" && password == "p" && !config.common.sni.empty();
  }

  int LatestErrorCode() const {
    if (fixture::scenario == "login_401") return 401;
    if (fixture::scenario == "login_403") return 403;
    if (fixture::scenario == "login_500") return 500;
    return 0;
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
