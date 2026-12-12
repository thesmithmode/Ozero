#pragma once

#include <atomic>
#include <memory>
#include <thread>
#include "common/network/net_interface.h"
#include "http/client.h"

namespace fixture {
inline thread_local int allocations_before_failure = -1;
inline std::atomic<bool> monitor_polling;
inline std::atomic<bool> release_monitor;
inline std::atomic<bool> checking_terminal;
inline std::atomic<bool> preparing_routes;
inline std::atomic<bool> notified;
}

namespace fptn::vpn {
struct VpnManager {
  struct Config {
    std::unique_ptr<http::Client> http_client;
    void* route_manager;
    std::shared_ptr<common::network::TunInterface> virtual_net_interface;
    int plugins;
  };
  Config config;
  std::thread::id starter;
  int polls = 0;
  bool stopped = false;

  explicit VpnManager(Config input) : config(std::move(input)) {
    if (fixture::scenario == "manager_throw") throw std::runtime_error("manager");
  }

  bool Start() {
    starter = std::this_thread::get_id();
    if (fixture::scenario.starts_with("start_fail")) return false;
    if (!fixture::scenario.starts_with("timeout") &&
        !fixture::scenario.starts_with("early")) {
      config.http_client->config.common.on_connected_callback();
    }
    // After Start returns, the host allocates the monitor thread's state.
    if (fixture::scenario == "monitor_failure") fixture::allocations_before_failure = 0;
    return true;
  }

  bool IsTerminal() {
    if (fixture::scenario == "simultaneous_exit") {
      if (starter == std::this_thread::get_id()) {
        fixture::checking_terminal = true;
        fixture::notified.wait(false);
      }
      return fixture::checking_terminal.load();
    }
    if (starter == std::this_thread::get_id()) {
      if (fixture::scenario == "status_throw") throw std::runtime_error("status");
      return fixture::scenario.starts_with("immediate");
    }
    if (fixture::scenario == "late_exit") {
      fixture::monitor_polling = true;
      fixture::monitor_polling.notify_one();
      fixture::release_monitor.wait(false);
      return true;
    }
    if (fixture::scenario.starts_with("route_exit")) {
      return fixture::preparing_routes.load();
    }
    return fixture::scenario.starts_with("early") ||
        (fixture::scenario == "disconnect" && ++polls >= 3);
  }

  bool Stop() {
    if (fixture::scenario == "stop_throw") throw std::runtime_error("stop");
    stopped = fixture::scenario != "retained";
    return !fixture::scenario.ends_with("stop_fail");
  }

  std::string GetInterfaceName() {
    if (stopped && fixture::scenario == "cleanup_name_throw") throw std::runtime_error("cleanup");
    if (stopped) return {};
    if (fixture::scenario == "name_throw") throw std::runtime_error("name");
    if (fixture::scenario.starts_with("route_exit")) {
      fixture::preparing_routes = true;
      fixture::notified.wait(false);
    }
    if (fixture::scenario.starts_with("oversize")) return std::string(128, 'x');
    return config.virtual_net_interface->config.name;
  }
};
}
