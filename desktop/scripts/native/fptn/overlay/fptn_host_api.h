#ifndef FPTN_DESKTOP_HOST_API_H_
#define FPTN_DESKTOP_HOST_API_H_

#include <stddef.h>
#include <stdint.h>

#if defined(_WIN32)
#define FPTN_HOST_API __declspec(dllexport)
#elif defined(__GNUC__)
#define FPTN_HOST_API __attribute__((visibility("default")))
#else
#define FPTN_HOST_API
#endif

#ifdef __cplusplus
extern "C" {
#endif

#define FPTN_HOST_API_VERSION 1U

#ifdef _WIN32
/* One-shot channel credentials are delivered by the runner over stdin. */
FPTN_HOST_API int fptn_host_windows_set_packet_channel(uint16_t port, const char* secret, size_t size);
#endif

typedef struct fptn_host_session fptn_host_session;

typedef enum fptn_host_state {
  FPTN_HOST_STATE_CREATED = 0,
  FPTN_HOST_STATE_STARTING = 1,
  FPTN_HOST_STATE_READY = 2,
  FPTN_HOST_STATE_TERMINAL = 3,
  FPTN_HOST_STATE_STOPPING = 4,
  FPTN_HOST_STATE_STOPPED = 5,
  FPTN_HOST_STATE_FAILED = 6
} fptn_host_state;

typedef enum fptn_host_error_code {
  FPTN_HOST_ERROR_NONE = 0,
  FPTN_HOST_ERROR_INVALID_ARGUMENT = 1,
  FPTN_HOST_ERROR_RESOLVE_FAILED = 2,
  FPTN_HOST_ERROR_AUTHENTICATION_FAILED = 3,
  FPTN_HOST_ERROR_DNS_FAILED = 4,
  FPTN_HOST_ERROR_TUN_START_FAILED = 5,
  FPTN_HOST_ERROR_TIMEOUT = 6,
  FPTN_HOST_ERROR_TERMINATED = 7,
  FPTN_HOST_ERROR_STOP_FAILED = 8,
  FPTN_HOST_ERROR_INTERNAL = 9,
  FPTN_HOST_ERROR_CREDENTIAL_REJECTED = 10
} fptn_host_error_code;

typedef struct fptn_host_config_v1 {
  uint32_t struct_size;
  uint32_t abi_version;
  const char* server_host;
  size_t server_host_size;
  uint16_t server_port;
  uint16_t reserved;
  const char* sni;
  size_t sni_size;
  const char* md5_fingerprint;
  size_t md5_fingerprint_size;
  const char* username;
  size_t username_size;
  const char* password;
  size_t password_size;
  const char* interface_name;
  size_t interface_name_size;
  uint32_t mtu;
  /* Optional extension; callers using the original v1 size default to SNI. */
  const char* censorship_strategy;
  size_t censorship_strategy_size;
} fptn_host_config_v1;

typedef struct fptn_host_error_v1 {
  uint32_t struct_size;
  int32_t code;
  char message[128];
} fptn_host_error_v1;

typedef struct fptn_host_route_plan_v1 {
  uint32_t struct_size;
  uint32_t version;
  uint32_t mtu;
  char interface_name[128];
  char interface_ipv4_cidr[32];
  char interface_ipv6_cidr[64];
  char tunnel_route_ipv4[32];
  char tunnel_route_ipv6[64];
  char endpoint_bypass_ipv4[32];
  char dns_ipv4[32];
  char dns_ipv6[64];
} fptn_host_route_plan_v1;

typedef void (*fptn_host_exit_callback)(void* user_data, fptn_host_state state);

/* Credentials are borrowed only for this call and are never written to disk. */
FPTN_HOST_API fptn_host_session* fptn_host_session_create(
    const fptn_host_config_v1* config, fptn_host_error_v1* error);

/* Called after Login succeeds and before DNS, TUN or manager creation.
 * Return 1 to continue; any other value discards the authenticated client. */
typedef int32_t (*fptn_host_authenticated_callback)(void* user_data);
FPTN_HOST_API fptn_host_session* fptn_host_session_create_deferred(
    const fptn_host_config_v1* config, fptn_host_authenticated_callback callback,
    void* user_data, fptn_host_error_v1* error);

/* Returns only after FPTN's on_connected callback, or a timeout/terminal error. */
FPTN_HOST_API int32_t fptn_host_session_start(
    fptn_host_session* session,
    uint32_t timeout_ms,
    fptn_host_route_plan_v1* route_plan,
    fptn_host_error_v1* error);

FPTN_HOST_API int32_t fptn_host_session_set_exit_callback(
    fptn_host_session* session,
    fptn_host_exit_callback callback,
    void* user_data);
FPTN_HOST_API fptn_host_state fptn_host_session_state(
    fptn_host_session* session);
FPTN_HOST_API int32_t fptn_host_session_is_alive(
    fptn_host_session* session);

/* stop is idempotent and may be retried after an incomplete cleanup. */
FPTN_HOST_API int32_t fptn_host_session_stop(
    fptn_host_session* session, fptn_host_error_v1* error);
FPTN_HOST_API int32_t fptn_host_session_destroy(
    fptn_host_session* session, fptn_host_error_v1* error);

#ifdef __cplusplus
}
#endif

#endif  // FPTN_DESKTOP_HOST_API_H_
