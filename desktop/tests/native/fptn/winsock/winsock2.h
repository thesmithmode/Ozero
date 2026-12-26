#pragma once

// Host coverage of the packet adapter uses real loopback I/O. Only the WinSock
// API differences live here. Windows staging separately checks PID ownership.
#include <arpa/inet.h>
#include <cerrno>
#include <cstdint>
#include <cstring>
#include <sys/ioctl.h>
#include <sys/socket.h>
#include <unistd.h>

using SOCKET = int;
using DWORD = std::uint32_t;
struct WSADATA {};
constexpr int INVALID_SOCKET = -1;
constexpr int SD_BOTH = SHUT_RDWR;
constexpr int WSAEWOULDBLOCK = EWOULDBLOCK;
inline int MAKEWORD(int low, int high) { return low | (high << 8); }
inline int WSAStartup(int, WSADATA*) { return 0; }
inline int WSACleanup() { return 0; }
inline int WSAGetLastError() { return errno; }
inline int closesocket(SOCKET fd) { return close(fd); }
inline int ioctlsocket(SOCKET fd, unsigned long request, unsigned long* mode) {
  int flag = static_cast<int>(*mode);
  return ioctl(fd, request, &flag);
}

inline int setsockopt(SOCKET fd, int level, int option, const char* value, std::size_t size) {
  if (level != SOL_SOCKET || option != SO_RCVTIMEO || size != sizeof(DWORD)) return -1;
  DWORD millis;
  std::memcpy(&millis, value, sizeof(millis));
  const timeval timeout {millis / 1000, (millis % 1000) * 1000};
  return ::setsockopt(fd, level, option, &timeout, sizeof(timeout));
}
