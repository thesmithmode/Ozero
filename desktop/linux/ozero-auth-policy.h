#ifndef OZERO_AUTH_POLICY_H
#define OZERO_AUTH_POLICY_H
#include <stdio.h>
#include <string.h>

#define OZERO_AUTH_ACTION "org.ozero.vpn.session.v2"
#define OZERO_AUTH_HELPER "/usr/libexec/ozero/ozero-net-helper"

/*
 * Polkit sends the agent localized details, not the details pkexec sends to
 * CheckAuthorization. Its supported backends (including 0.105 and 124)
 * always add the caller and subject PIDs when they can identify them.
 * The one-use listener belongs to the exact subject (this agent), and only
 * the direct pkexec child it launched may initiate our annotated action.
 */
static inline int ozero_auth_request_allowed(const char *action, const char *program,
                                             const char *caller, const char *subject,
                                             long child_pid, long agent_pid,
                                             int used, int has_identities) {
    if (!action || !caller || !subject || child_pid <= 1 || agent_pid <= 1 ||
        child_pid == agent_pid || used || !has_identities ||
        strcmp(action, OZERO_AUTH_ACTION) != 0 ||
        (program && strcmp(program, OZERO_AUTH_HELPER) != 0)) return 0;
    char expected_caller[32], expected_subject[32];
    snprintf(expected_caller, sizeof(expected_caller), "%ld", child_pid);
    snprintf(expected_subject, sizeof(expected_subject), "%ld", agent_pid);
    return strcmp(caller, expected_caller) == 0 && strcmp(subject, expected_subject) == 0;
}
#endif
