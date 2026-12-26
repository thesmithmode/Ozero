set(FPTN_DESKTOP_HOST_SOURCES
    fptn_host_api.cpp
    ${CMAKE_CURRENT_SOURCE_DIR}/../vpn/vpn_manager.cpp
    ${CMAKE_CURRENT_SOURCE_DIR}/../vpn/http/client.cpp
    ${CMAKE_CURRENT_SOURCE_DIR}/../routing/route_manager.cpp)

add_library(fptn-desktop-host SHARED ${FPTN_DESKTOP_HOST_SOURCES})
target_link_libraries(
  fptn-desktop-host
  PRIVATE ZLIB::ZLIB
          Boost::boost
          Boost::random
          Boost::filesystem
          Boost::process
          Boost::locale
          httplib::httplib
          OpenSSL::SSL
          OpenSSL::Crypto
          nlohmann_json::nlohmann_json
          spdlog::spdlog
          fmt::fmt
          libidn2::libidn2
          re2::re2
          fptn-protocol-lib_static
          ${TUNTAP_LIB}
          ${BROTLI_DEC_LIB}
          ${BROTLI_COMMON_LIB})
target_include_directories(
  fptn-desktop-host
  PRIVATE ${CMAKE_CURRENT_SOURCE_DIR}
          ${CMAKE_CURRENT_SOURCE_DIR}/..
          ${CMAKE_CURRENT_SOURCE_DIR}/../vpn)
# Override only the desktop host. Upstream server and peer remain unchanged.
if(CMAKE_SYSTEM_NAME STREQUAL "Linux")
  set(OZERO_FPTN_TUN_INCLUDE "${CMAKE_CURRENT_BINARY_DIR}/ozero-owned-tun-overlay")
  file(MAKE_DIRECTORY "${OZERO_FPTN_TUN_INCLUDE}/common/network/tun")
  configure_file(
    "${CMAKE_CURRENT_SOURCE_DIR}/ozero_linux_owned_tun_device.h"
    "${OZERO_FPTN_TUN_INCLUDE}/common/network/tun/linux_tun_device.h"
    COPYONLY)
  target_include_directories(fptn-desktop-host BEFORE PRIVATE "${OZERO_FPTN_TUN_INCLUDE}")
  target_compile_definitions(fptn-desktop-host PRIVATE OZERO_FPTN_REQUIRE_OWNED_TUN=1)
endif()
if(CMAKE_SYSTEM_NAME STREQUAL "Windows")
  set(OZERO_FPTN_TUN_INCLUDE "${CMAKE_CURRENT_BINARY_DIR}/ozero-owned-tun-overlay")
  file(MAKE_DIRECTORY "${OZERO_FPTN_TUN_INCLUDE}/common/network/tun")
  configure_file(
    "${CMAKE_CURRENT_SOURCE_DIR}/ozero_windows_packet_tun_device.h"
    "${OZERO_FPTN_TUN_INCLUDE}/common/network/tun/win_tun_device.h"
    COPYONLY)
  target_include_directories(fptn-desktop-host BEFORE PRIVATE "${OZERO_FPTN_TUN_INCLUDE}")
  target_compile_definitions(fptn-desktop-host PRIVATE OZERO_FPTN_REQUIRE_OWNED_TUN=1)
  target_link_libraries(fptn-desktop-host PRIVATE ws2_32)
  # Built and run only by staging; this harness is never installed or packaged.
  add_executable(fptn-packet-fixture EXCLUDE_FROM_ALL windows_packet_fixture.cpp)
  target_link_libraries(fptn-packet-fixture PRIVATE OpenSSL::Crypto ws2_32)
  set_target_properties(fptn-packet-fixture PROPERTIES CXX_STANDARD 20 CXX_STANDARD_REQUIRED ON)
endif()
set_target_properties(
  fptn-desktop-host
  PROPERTIES
    OUTPUT_NAME "fptn_desktop_host"
    CXX_STANDARD 20
    CXX_STANDARD_REQUIRED ON
    CXX_EXTENSIONS OFF)

add_executable(fptn-desktop-runner fptn_host_runner.cpp)
target_link_libraries(
  fptn-desktop-runner
  PRIVATE fptn-desktop-host nlohmann_json::nlohmann_json OpenSSL::Crypto)
set_target_properties(
  fptn-desktop-runner
  PROPERTIES
    OUTPUT_NAME "fptn-desktop-host"
    BUILD_RPATH "$ORIGIN"
    CXX_STANDARD 20
    CXX_STANDARD_REQUIRED ON
    CXX_EXTENSIONS OFF)
