// Linux desktop host only: the privileged Ozero helper owns persistent TUN
// creation, addressing and link setup. This process exclusively attaches to it.
#pragma once
#define OZERO_FPTN_OWNED_TUN_DEVICE 1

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

namespace fptn::common::network {

class LinuxTunDevice {
 public:
  LinuxTunDevice() = default;
  LinuxTunDevice(const LinuxTunDevice&) = delete;
  LinuxTunDevice& operator=(const LinuxTunDevice&) = delete;
  ~LinuxTunDevice() { Close(); }

  bool Open(const std::string& name) {
    if (fd_ >= 0 || name != "ozero-fptn") return false;
    const auto index = ::if_nametoindex(name.c_str());
    if (index == 0) return false;

    const int fd = ::open("/dev/net/tun", O_RDWR | O_NONBLOCK | O_CLOEXEC | O_NOFOLLOW);
    if (fd < 0) return false;
    struct stat device {};
    if (::fstat(fd, &device) != 0 || !S_ISCHR(device.st_mode) ||
        device.st_uid != 0 || major(device.st_rdev) != 10 ||
        minor(device.st_rdev) != 200) {
      ::close(fd);
      return false;
    }

    struct ifreq request {};
    std::memcpy(request.ifr_name, name.c_str(), name.size() + 1);
    request.ifr_flags = IFF_TUN | IFF_NO_PI;
    struct ifreq observed {};
    constexpr unsigned required = IFF_TUN | IFF_NO_PI | IFF_PERSIST;
    constexpr unsigned prohibited = IFF_TAP | IFF_VNET_HDR | IFF_MULTI_QUEUE | IFF_DETACH_QUEUE;
    if (::ioctl(fd, TUNSETIFF, &request) != 0 ||
        std::strncmp(request.ifr_name, name.c_str(), IFNAMSIZ) != 0 ||
        ::ioctl(fd, TUNGETIFF, &observed) != 0 ||
        std::strncmp(observed.ifr_name, name.c_str(), IFNAMSIZ) != 0 ||
        (static_cast<unsigned short>(observed.ifr_flags) & required) != required ||
        (static_cast<unsigned short>(observed.ifr_flags) & prohibited) != 0 ||
        ::if_nametoindex(name.c_str()) != index) {
      ::close(fd);
      return false;
    }

    fd_ = fd;
    index_ = index;
    name_ = name;
    return true;
  }

  void Close() {
    if (fd_ >= 0) ::close(fd_);
    fd_ = -1;
    index_ = 0;
    name_.clear();
    address4_.clear();
    address6_.clear();
    mtu_ = 0;
  }

  [[nodiscard]] const std::string& GetName() const { return name_; }

  bool ConfigureIPv4(const std::string& address, int prefix) {
    if (!AddressMatches(AF_INET, address, prefix)) return false;
    address4_ = address;
    prefix4_ = prefix;
    return true;
  }

  bool ConfigureIPv6(const std::string& address, int prefix) {
    if (!AddressMatches(AF_INET6, address, prefix)) return false;
    address6_ = address;
    prefix6_ = prefix;
    return true;
  }

  void SetNonBlocking(bool enabled) const {
    const int flags = ::fcntl(fd_, F_GETFL);
    if (flags < 0) throw std::runtime_error("FPTN TUN descriptor is unavailable");
    const int wanted = enabled ? flags | O_NONBLOCK : flags & ~O_NONBLOCK;
    if (wanted != flags && ::fcntl(fd_, F_SETFL, wanted) != 0) {
      throw std::runtime_error("FPTN TUN nonblocking mode is unavailable");
    }
  }

  // These are read-only checks. Never perform SIOCSIF* or TUNSETPERSIST
  // in the caller's process, including when it happens to be privileged.
  void SetMTU(int mtu) {
    if (!LinkMatches(mtu, false)) throw std::runtime_error("FPTN TUN MTU does not match");
    mtu_ = mtu;
  }

  bool BringUp() const {
    // The pinned native route plan advertises both addresses; a missing
    // IPv6 address cannot be silently converted into a dual-stack READY.
    return mtu_ > 0 && !address4_.empty() && !address6_.empty() &&
        AddressMatches(AF_INET, address4_, prefix4_) &&
        AddressMatches(AF_INET6, address6_, prefix6_) &&
        LinkMatches(mtu_, true);
  }

  int Read(void* buffer, int size) const {
    if (fd_ < 0 || size <= 0) return 0;
    const auto result = ::read(fd_, buffer, static_cast<std::size_t>(size));
    return result > 0 ? static_cast<int>(result) : 0;
  }

  int Write(const void* data, int size) const {
    if (fd_ < 0 || size <= 0) return -1;
    return static_cast<int>(::write(fd_, data, static_cast<std::size_t>(size)));
  }

  static void SetStopFlag(const std::atomic<bool>*) {}

 private:
  bool SameLink() const {
    return fd_ >= 0 && index_ != 0 && ::if_nametoindex(name_.c_str()) == index_;
  }

  bool LinkMatches(int mtu, bool require_up) const {
    if (!SameLink() || mtu <= 0) return false;
    const int fd = ::socket(AF_INET, SOCK_DGRAM | SOCK_CLOEXEC, 0);
    if (fd < 0) return false;
    struct ifreq request {};
    std::memcpy(request.ifr_name, name_.c_str(), name_.size() + 1);
    bool matches = ::ioctl(fd, SIOCGIFMTU, &request) == 0 && request.ifr_mtu == mtu;
    if (matches && require_up) {
      matches = ::ioctl(fd, SIOCGIFFLAGS, &request) == 0 &&
          (request.ifr_flags & IFF_UP) != 0;
    }
    ::close(fd);
    return matches && SameLink();
  }

  static const void* AddressBytes(const sockaddr* address, int family) {
    if (address == nullptr || address->sa_family != family) return nullptr;
    if (family == AF_INET) return &reinterpret_cast<const sockaddr_in*>(address)->sin_addr;
    return &reinterpret_cast<const sockaddr_in6*>(address)->sin6_addr;
  }

  static std::array<unsigned char, 16> PrefixMask(int prefix) {
    std::array<unsigned char, 16> mask {};
    for (auto& byte : mask) {
      if (prefix <= 0) break;
      if (prefix >= 8) {
        byte = 0xff;
        prefix -= 8;
      } else {
        byte = static_cast<unsigned char>(0xffU << (8 - prefix));
        prefix = 0;
      }
    }
    return mask;
  }

  bool AddressMatches(int family, const std::string& address, int prefix) const {
    const std::size_t size = family == AF_INET ? 4 : 16;
    std::array<unsigned char, 16> expected {};
    if (!SameLink() || prefix < 0 || prefix > static_cast<int>(size * 8) ||
        ::inet_pton(family, address.c_str(), expected.data()) != 1) return false;
    const auto mask = PrefixMask(prefix);
    struct ifaddrs* interfaces = nullptr;
    if (::getifaddrs(&interfaces) != 0) return false;

    unsigned matches = 0;
    bool unexpected = false;
    for (auto* row = interfaces; row != nullptr; row = row->ifa_next) {
      if (row->ifa_name == nullptr || name_ != row->ifa_name) continue;
      const void* observed = AddressBytes(row->ifa_addr, family);
      if (observed == nullptr) continue;
      const void* netmask = AddressBytes(row->ifa_netmask, family);
      if (std::memcmp(observed, expected.data(), size) == 0) {
        if (netmask != nullptr && std::memcmp(netmask, mask.data(), size) == 0) {
          ++matches;
        } else {
          unexpected = true;
        }
      } else if (family != AF_INET6 ||
          !IN6_IS_ADDR_LINKLOCAL(&reinterpret_cast<const sockaddr_in6*>(row->ifa_addr)->sin6_addr)) {
        unexpected = true;
      }
    }
    ::freeifaddrs(interfaces);
    return matches == 1 && !unexpected && SameLink();
  }

  int fd_ = -1;
  unsigned index_ = 0;
  std::string name_;
  std::string address4_;
  std::string address6_;
  int prefix4_ = 0;
  int prefix6_ = 0;
  int mtu_ = 0;
};

}  // namespace fptn::common::network
