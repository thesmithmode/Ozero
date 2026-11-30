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
