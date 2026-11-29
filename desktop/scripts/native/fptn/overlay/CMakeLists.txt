add_library(fptn-desktop-host SHARED fptn_host_api.cpp)
target_link_libraries(
  fptn-desktop-host
  PRIVATE ZLIB::ZLIB
          Boost::boost
          Boost::random
          Boost::filesystem
          Boost::process
          Boost::locale
          OpenSSL::SSL
          OpenSSL::Crypto
          nlohmann_json::nlohmann_json
          spdlog::spdlog
          fmt::fmt
          libidn2::libidn2
          re2::re2
          fptn-protocol-lib_static
          \${TUNTAP_LIB}
          \${BROTLI_DEC_LIB}
          \${BROTLI_COMMON_LIB})
target_include_directories(fptn-desktop-host PRIVATE \${CMAKE_CURRENT_SOURCE_DIR})
set_target_properties(
  fptn-desktop-host
  PROPERTIES
    OUTPUT_NAME "fptn_desktop_host"
    CXX_STANDARD 20
    CXX_STANDARD_REQUIRED ON
    CXX_EXTENSIONS OFF)
