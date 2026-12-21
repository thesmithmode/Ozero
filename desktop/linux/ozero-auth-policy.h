#ifndef OZERO_AUTH_POLICY_H
#define OZERO_AUTH_POLICY_H
#include <string.h>

#define OZERO_AUTH_ACTION "org.ozero.vpn.session"
#define OZERO_AUTH_HELPER "/usr/libexec/ozero/ozero-net-helper"

static inline int ozero_auth_request_allowed(const char *action, const char *program,
                                             int used, int has_identities) {
    return action && program && !used && has_identities &&
        strcmp(action, OZERO_AUTH_ACTION) == 0 && strcmp(program, OZERO_AUTH_HELPER) == 0;
}
#endif
