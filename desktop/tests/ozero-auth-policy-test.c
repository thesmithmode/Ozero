#include "../linux/ozero-auth-policy.h"
#include <assert.h>

int main(void) {
    assert(ozero_auth_request_allowed(OZERO_AUTH_ACTION, OZERO_AUTH_HELPER, 0, 1));
    assert(!ozero_auth_request_allowed(NULL, OZERO_AUTH_HELPER, 0, 1));
    assert(!ozero_auth_request_allowed(OZERO_AUTH_ACTION, NULL, 0, 1));
    assert(!ozero_auth_request_allowed("org.freedesktop.policykit.exec", OZERO_AUTH_HELPER, 0, 1));
    assert(!ozero_auth_request_allowed(OZERO_AUTH_ACTION, "/usr/bin/true", 0, 1));
    assert(!ozero_auth_request_allowed(OZERO_AUTH_ACTION, OZERO_AUTH_HELPER, 1, 1));
    assert(!ozero_auth_request_allowed(OZERO_AUTH_ACTION, OZERO_AUTH_HELPER, 0, 0));
    return 0;
}
