#include "../linux/ozero-auth-policy.h"
#include <assert.h>

int main(void) {
    /* Exact real challenge details provided by Polkit (no program field). */
    assert(ozero_auth_request_allowed(OZERO_AUTH_ACTION, NULL, "4321", "1234", 4321, 1234, 0, 1));
    assert(ozero_auth_request_allowed(OZERO_AUTH_ACTION, OZERO_AUTH_HELPER, "4321", "1234", 4321, 1234, 0, 1));
    assert(!ozero_auth_request_allowed(NULL, NULL, "4321", "1234", 4321, 1234, 0, 1));
    assert(!ozero_auth_request_allowed("org.freedesktop.policykit.exec", NULL, "4321", "1234", 4321, 1234, 0, 1));
    assert(!ozero_auth_request_allowed(OZERO_AUTH_ACTION, "/usr/bin/true", "4321", "1234", 4321, 1234, 0, 1));
    assert(!ozero_auth_request_allowed(OZERO_AUTH_ACTION, OZERO_AUTH_HELPER, NULL, "1234", 4321, 1234, 0, 1));
    assert(!ozero_auth_request_allowed(OZERO_AUTH_ACTION, OZERO_AUTH_HELPER, "4321", NULL, 4321, 1234, 0, 1));
    assert(!ozero_auth_request_allowed(OZERO_AUTH_ACTION, NULL, "4322", "1234", 4321, 1234, 0, 1));
    assert(!ozero_auth_request_allowed(OZERO_AUTH_ACTION, NULL, "4321", "1235", 4321, 1234, 0, 1));
    assert(!ozero_auth_request_allowed(OZERO_AUTH_ACTION, NULL, "04321", "1234", 4321, 1234, 0, 1));
    assert(!ozero_auth_request_allowed(OZERO_AUTH_ACTION, NULL, "1", "1234", 1, 1234, 0, 1));
    assert(!ozero_auth_request_allowed(OZERO_AUTH_ACTION, NULL, "4321", "4321", 4321, 4321, 0, 1));
    assert(!ozero_auth_request_allowed(OZERO_AUTH_ACTION, NULL, "4321", "1234", 4321, 1234, 1, 1));
    assert(!ozero_auth_request_allowed(OZERO_AUTH_ACTION, NULL, "4321", "1234", 4321, 1234, 0, 0));
    return 0;
}
