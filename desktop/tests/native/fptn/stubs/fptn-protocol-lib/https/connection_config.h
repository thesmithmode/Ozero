#pragma once

#include <functional>
#include "common/network/ip_address.h"
#include "fptn-protocol-lib/https/censorship_strategy.h"

constexpr auto FPTN_DEFAULT_SNI = "example.invalid";
constexpr auto FPTN_VERSION = "test";

namespace fptn::protocol::https {
struct ConnectionConfig {
  struct Common {
    common::network::IPv4Address server_ip;
    std::uint16_t server_port;
    std::string sni, md5_fingerprint, client_version;
    CensorshipStrategy censorship_strategy = CensorshipStrategy::kSni;
    common::network::IPv4Address tun_interface_address_ipv4;
    common::network::IPv6Address tun_interface_address_ipv6;
    std::function<void()> on_connected_callback;
  } common;
};
}
