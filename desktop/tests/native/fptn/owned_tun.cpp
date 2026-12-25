#include <array>
#include <atomic>
#include <cstddef>
#include <cstring>
#include <stdexcept>
#include <string>
#include <arpa/inet.h>
#include <fcntl.h>
#include <ifaddrs.h>
#include <linux/if_tun.h>
#include <net/if.h>
#include <sys/ioctl.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <sys/sysmacros.h>
#include <unistd.h>

#include <cassert>
#include <cstdarg>
#include <cstdlib>
#include <functional>

// Substitute only the exact production header's syscall references. Global
// linker wrapping would also intercept the gcov runtime's report-file I/O.
extern "C" unsigned __wrap_if_nametoindex(const char*);
extern "C" int __wrap_open(const char*, int, ...);
extern "C" int __wrap_fstat(int, struct stat*);
extern "C" int __wrap_ioctl(int, unsigned long, ...);
extern "C" int __wrap_socket(int, int, int);
extern "C" int __wrap_close(int);
extern "C" int __wrap_getifaddrs(struct ifaddrs**);
extern "C" void __wrap_freeifaddrs(struct ifaddrs*);
extern "C" int __wrap_fcntl(int, int, ...);
extern "C" ssize_t __wrap_read(int, void*, std::size_t);
extern "C" ssize_t __wrap_write(int, const void*, std::size_t);
#define if_nametoindex __wrap_if_nametoindex
#define open __wrap_open
#define fstat __wrap_fstat
#define ioctl __wrap_ioctl
#define socket __wrap_socket
#define close __wrap_close
#define getifaddrs __wrap_getifaddrs
#define freeifaddrs __wrap_freeifaddrs
#define fcntl __wrap_fcntl
#define read __wrap_read
#define write __wrap_write
#include "ozero_linux_owned_tun_device.h"
#undef if_nametoindex
#undef open
#undef fstat
#undef ioctl
#undef socket
#undef close
#undef getifaddrs
#undef freeifaddrs
#undef fcntl
#undef read
#undef write

using fptn::common::network::LinuxTunDevice;

namespace {
constexpr int TUN_FD = 41;
constexpr int CONTROL_FD = 42;
constexpr unsigned INDEX = 53;
constexpr int OK_FLAGS = IFF_TUN | IFF_NO_PI | IFF_PERSIST;
struct Scenario {
  unsigned index = INDEX;
  int opens = 0;
  int tun_closes = 0;
  int control_closes = 0;
  bool open_fails = false;
  bool stat_fails = false;
  bool wrong_device = false;
  bool wrong_owner = false;
  bool wrong_major = false;
  bool wrong_minor = false;
  bool attach_fails = false;
  bool attach_renames = false;
  bool getiff_fails = false;
  bool getiff_renames = false;
  bool replace_link = false;
  int tun_flags = OK_FLAGS;
  bool socket_fails = false;
  bool mtu_ioctl_fails = false;
  bool flags_ioctl_fails = false;
  bool replace_during_control = false;
  int mtu = 1420;
  bool up = true;
  bool addresses_fail = false;
  bool missing_v4 = false;
  bool missing_v6 = false;
  bool wrong_v4_mask = false;
  bool wrong_v6_mask = false;
  bool wrong_v4_address = false;
  bool missing_netmask = false;
  bool duplicate_v6 = false;
  bool extra_v6 = false;
  bool replace_during_addresses = false;
  bool fcntl_get_fails = false;
  bool fcntl_set_fails = false;
  int descriptor_flags = O_NONBLOCK;
  int io_result = 20;
} f;

sockaddr_in v4 {}, mask4 {};
sockaddr_in6 v6 {}, mask6 {}, linklocal {}, extra6 {};
ifaddrs rows[6] {};

void reset() { f = Scenario{}; }

template<class Action>
void expect_runtime_error(Action action) {
  try {
    action();
    assert(false && "expected a native setup failure");
  } catch (const std::runtime_error&) {
  }
}

void configured(LinuxTunDevice& device) {
  assert(device.Open("ozero-fptn"));
  assert(device.ConfigureIPv4("10.0.0.1", 32));
  assert(device.ConfigureIPv6("fd00::1", 126));
  device.SetMTU(1420);
}
}  // namespace

// Intercept only the native adapter's system calls; no real network interface or
// elevated privilege is used. Any administrative ioctl is an immediate failure.
extern "C" unsigned __wrap_if_nametoindex(const char* name) {
  assert(std::strcmp(name, "ozero-fptn") == 0);
  return f.index;
}
extern "C" int __wrap_open(const char* path, int flags, ...) {
  assert(std::strcmp(path, "/dev/net/tun") == 0);
  assert(flags == (O_RDWR | O_NONBLOCK | O_CLOEXEC | O_NOFOLLOW));
  ++f.opens;
  return f.open_fails ? -1 : TUN_FD;
}
extern "C" int __wrap_fstat(int fd, struct stat* info) {
  assert(fd == TUN_FD);
  if (f.stat_fails) return -1;
  info->st_mode = f.wrong_device ? S_IFREG : S_IFCHR;
  info->st_uid = f.wrong_owner ? 1000 : 0;
  info->st_rdev = makedev(f.wrong_major ? 11 : 10, f.wrong_minor ? 201 : 200);
  return 0;
}
extern "C" int __wrap_ioctl(int fd, unsigned long operation, ...) {
  va_list args;
  va_start(args, operation);
  auto* request = va_arg(args, struct ifreq*);
  va_end(args);
  switch (operation) {
    case TUNSETIFF:
      assert(fd == TUN_FD);
      assert(std::strcmp(request->ifr_name, "ozero-fptn") == 0);
      assert(request->ifr_flags == (IFF_TUN | IFF_NO_PI));
      if (f.attach_renames) std::strcpy(request->ifr_name, "wrong");
      return f.attach_fails ? -1 : 0;
    case TUNGETIFF:
      assert(fd == TUN_FD);
      std::strcpy(request->ifr_name, f.getiff_renames ? "wrong" : "ozero-fptn");
      request->ifr_flags = static_cast<short>(f.tun_flags);
      if (f.replace_link) ++f.index;
      return f.getiff_fails ? -1 : 0;
    case SIOCGIFMTU:
      assert(fd == CONTROL_FD);
      assert(std::strcmp(request->ifr_name, "ozero-fptn") == 0);
      request->ifr_mtu = f.mtu;
      if (f.replace_during_control) ++f.index;
      return f.mtu_ioctl_fails ? -1 : 0;
    case SIOCGIFFLAGS:
      assert(fd == CONTROL_FD);
      request->ifr_flags = f.up ? IFF_UP : 0;
      return f.flags_ioctl_fails ? -1 : 0;
    default:
      assert(false && "native adapter attempted an unowned administrative ioctl");
      std::abort();
  }
}
extern "C" int __wrap_socket(int family, int type, int protocol) {
  assert(family == AF_INET && type == (SOCK_DGRAM | SOCK_CLOEXEC) && protocol == 0);
  return f.socket_fails ? -1 : CONTROL_FD;
}
extern "C" int __wrap_close(int fd) {
  if (fd == TUN_FD) ++f.tun_closes;
  else { assert(fd == CONTROL_FD); ++f.control_closes; }
  return 0;
}
extern "C" int __wrap_getifaddrs(struct ifaddrs** result) {
  if (f.addresses_fail) return -1;
  v4.sin_family = mask4.sin_family = AF_INET;
  v6.sin6_family = mask6.sin6_family = linklocal.sin6_family = extra6.sin6_family = AF_INET6;
  assert(inet_pton(AF_INET, f.wrong_v4_address ? "10.0.0.2" : "10.0.0.1", &v4.sin_addr) == 1);
  assert(inet_pton(AF_INET, f.wrong_v4_mask ? "255.255.255.0" : "255.255.255.255", &mask4.sin_addr) == 1);
  assert(inet_pton(AF_INET6, "fd00::1", &v6.sin6_addr) == 1);
  assert(inet_pton(AF_INET6, f.wrong_v6_mask ? "ffff:ffff:ffff:ffff::" : "ffff:ffff:ffff:ffff:ffff:ffff:ffff:fffc",
      &mask6.sin6_addr) == 1);
  assert(inet_pton(AF_INET6, "fe80::1", &linklocal.sin6_addr) == 1);
  assert(inet_pton(AF_INET6, "fd00::2", &extra6.sin6_addr) == 1);
  const auto name = const_cast<char*>("ozero-fptn");
  rows[0].ifa_name = name;
  rows[0].ifa_addr = f.missing_v4 ? nullptr : reinterpret_cast<sockaddr*>(&v4);
  rows[0].ifa_netmask = f.missing_netmask ? nullptr : reinterpret_cast<sockaddr*>(&mask4);
  rows[0].ifa_next = &rows[1];
  rows[1].ifa_name = name;
  rows[1].ifa_addr = f.missing_v6 ? nullptr : reinterpret_cast<sockaddr*>(&v6);
  rows[1].ifa_netmask = reinterpret_cast<sockaddr*>(&mask6);
  rows[1].ifa_next = &rows[2];
  rows[2].ifa_name = name;
  rows[2].ifa_addr = reinterpret_cast<sockaddr*>(&linklocal);
  rows[2].ifa_next = (f.extra_v6 || f.duplicate_v6) ? &rows[3] : &rows[4];
  rows[3].ifa_name = name;
  rows[3].ifa_addr = reinterpret_cast<sockaddr*>(f.duplicate_v6 ? &v6 : &extra6);
  rows[3].ifa_netmask = reinterpret_cast<sockaddr*>(&mask6);
  rows[3].ifa_next = &rows[4];
  rows[4].ifa_name = nullptr;
  rows[4].ifa_next = &rows[5];
  rows[5].ifa_name = const_cast<char*>("lab0");
  rows[5].ifa_addr = reinterpret_cast<sockaddr*>(&v4);
  *result = rows;
  return 0;
}
extern "C" void __wrap_freeifaddrs(ifaddrs* result) {
  assert(result == rows);
  if (f.replace_during_addresses) ++f.index;
}
extern "C" int __wrap_fcntl(int fd, int operation, ...) {
  assert(fd == TUN_FD);
  if (operation == F_GETFL) return f.fcntl_get_fails ? -1 : f.descriptor_flags;
  assert(operation == F_SETFL);
  va_list args;
  va_start(args, operation);
  f.descriptor_flags = va_arg(args, int);
  va_end(args);
  return f.fcntl_set_fails ? -1 : 0;
}
extern "C" ssize_t __wrap_read(int fd, void*, std::size_t) {
  assert(fd == TUN_FD);
  return f.io_result;
}
extern "C" ssize_t __wrap_write(int fd, const void*, std::size_t) {
  assert(fd == TUN_FD);
  return f.io_result;
}

int main() {
  {
    reset();
    LinuxTunDevice device;
    assert(!device.Open("foreign"));
    f.index = 0;
    assert(!device.Open("ozero-fptn"));
    assert(f.opens == 0);
    assert(!device.BringUp());
  }
  for (auto configure : std::array<std::function<void()>, 13>{
      []{ f.stat_fails = true; }, []{ f.wrong_device = true; },
      []{ f.wrong_owner = true; }, []{ f.wrong_major = true; }, []{ f.wrong_minor = true; },
      []{ f.attach_fails = true; }, []{ f.attach_renames = true; },
      []{ f.getiff_fails = true; }, []{ f.getiff_renames = true; },
      []{ f.tun_flags &= ~IFF_PERSIST; }, []{ f.tun_flags |= IFF_VNET_HDR; },
      []{ f.tun_flags |= IFF_MULTI_QUEUE; }, []{ f.replace_link = true; }}) {
    reset();
    configure();
    LinuxTunDevice device;
    assert(!device.Open("ozero-fptn"));
    assert(f.tun_closes == 1);
  }
  {
    reset();
    LinuxTunDevice device;
    f.open_fails = true;
    assert(!device.Open("ozero-fptn"));
    assert(f.tun_closes == 0);
  }
  {
    reset();
    LinuxTunDevice device;
    configured(device);
    assert(device.GetName() == "ozero-fptn");
    assert(!device.Open("ozero-fptn"));
    assert(device.BringUp());
    device.SetNonBlocking(true);
    device.SetNonBlocking(false);
    assert(!(f.descriptor_flags & O_NONBLOCK));
    device.SetNonBlocking(true);
    assert(f.descriptor_flags & O_NONBLOCK);
    char packet[20] {};
    assert(device.Read(packet, sizeof(packet)) == 20);
    assert(device.Write(packet, sizeof(packet)) == 20);
    f.io_result = -1;
    assert(device.Read(packet, sizeof(packet)) == 0);
    assert(device.Write(packet, sizeof(packet)) == -1);
    assert(device.Read(packet, 0) == 0 && device.Write(packet, 0) == -1);
    device.Close();
    device.Close();
    assert(f.tun_closes == 1);
    assert(device.Read(packet, sizeof(packet)) == 0);
    assert(device.Write(packet, sizeof(packet)) == -1);
    assert(!device.ConfigureIPv4("10.0.0.1", 32));
  }
  for (auto configure : std::array<std::function<void()>, 7>{
      []{ f.missing_v4 = true; }, []{ f.wrong_v4_mask = true; },
      []{ f.addresses_fail = true; }, []{ f.index++; },
      []{ f.wrong_v4_address = true; }, []{ f.missing_netmask = true; },
      []{ f.replace_during_addresses = true; }}) {
    reset();
    LinuxTunDevice device;
    assert(device.Open("ozero-fptn"));
    configure();
    assert(!device.ConfigureIPv4("10.0.0.1", 32));
  }
  for (auto configure : std::array<std::function<void()>, 4>{
      []{ f.missing_v6 = true; }, []{ f.wrong_v6_mask = true; }, []{ f.extra_v6 = true; },
      []{ f.duplicate_v6 = true; }}) {
    reset();
    LinuxTunDevice device;
    assert(device.Open("ozero-fptn"));
    assert(device.ConfigureIPv4("10.0.0.1", 32));
    configure();
    assert(!device.ConfigureIPv6("fd00::1", 126));
    device.SetMTU(1420);
    assert(!device.BringUp());
  }
  for (auto configure : std::array<std::function<void()>, 4>{
      []{ f.socket_fails = true; }, []{ f.mtu_ioctl_fails = true; }, []{ f.mtu = 1280; },
      []{ f.replace_during_control = true; }}) {
    reset();
    LinuxTunDevice device;
    assert(device.Open("ozero-fptn"));
    configure();
    expect_runtime_error([&]{ device.SetMTU(1420); });
  }
  for (auto configure : std::array<std::function<void()>, 4>{
      []{ f.up = false; }, []{ f.flags_ioctl_fails = true; },
      []{ f.missing_v6 = true; }, []{ f.index++; }}) {
    reset();
    LinuxTunDevice device;
    configured(device);
    configure();
    assert(!device.BringUp());
  }
  {
    reset();
    LinuxTunDevice device;
    assert(device.Open("ozero-fptn"));
    assert(!device.ConfigureIPv4("invalid", 32));
    assert(!device.ConfigureIPv4("10.0.0.1", 33));
    assert(!device.ConfigureIPv6("fd00::1", -1));
    device.SetMTU(1420);
    assert(device.ConfigureIPv6("fd00::1", 126));
    assert(!device.BringUp());
    expect_runtime_error([&]{ device.SetMTU(0); });
    f.fcntl_get_fails = true;
    expect_runtime_error([&]{ device.SetNonBlocking(true); });
    f.fcntl_get_fails = false;
    f.fcntl_set_fails = true;
    expect_runtime_error([&]{ device.SetNonBlocking(false); });
  }
  return 0;
}
