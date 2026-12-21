#define _GNU_SOURCE
#define OZERO_AUTH_TEST
#define OZERO_SESSION_INITIATE(session) fake_session_initiate(session)
#define OZERO_SESSION_CANCEL(session) g_signal_emit_by_name(session, "completed", FALSE)
static void fake_session_initiate(void *session);
#include "../linux/ozero-auth-agent.c"

static unsigned starts;
static void fake_session_initiate(void *session) {
    g_assert_nonnull(session);
    ++starts;
}

typedef struct {
    unsigned callbacks;
    gboolean success;
    GError *error;
} Result;

static void result_ready(GObject *source, GAsyncResult *result, gpointer data) {
    Result *r = data;
    ++r->callbacks;
    r->success = initiate_finish(POLKIT_AGENT_LISTENER(source), result, &r->error);
}

static void await_result(Result *r) {
    while (!r->callbacks) g_main_context_iteration(NULL, TRUE);
}

static void assert_error(Result *r, PolkitError code) {
    await_result(r);
    g_assert_false(r->success);
    g_assert_error(r->error, POLKIT_ERROR, code);
    g_assert_null(strstr(r->error->message, "secret-sentinel"));
    g_assert_cmpuint(r->callbacks, ==, 1);
    g_clear_error(&r->error);
}

static void begin(OzeroListener *listener, GCancellable *cancel, Result *r,
                  const char *action) {
    PolkitDetails *details = polkit_details_new();
    polkit_details_insert(details, "program", OZERO_AUTH_HELPER);
    PolkitIdentity *identity = polkit_unix_user_new(getuid());
    GList *identities = g_list_append(NULL, identity);
    initiate(POLKIT_AGENT_LISTENER(listener), action, "", "", details,
        "secret-sentinel", identities, cancel, result_ready, r);
    g_list_free(identities);
    g_object_unref(identity);
    g_object_unref(details);
}

int main(void) {
    OzeroListener *listener = g_object_new(ozero_listener_get_type(), NULL);
    Result rejected = {0}, active = {0}, repeated = {0};
    begin(listener, NULL, &rejected, "org.other.action");
    assert_error(&rejected, POLKIT_ERROR_FAILED);
    g_assert_cmpuint(starts, ==, 0);
    begin(listener, NULL, &active, OZERO_AUTH_ACTION);
    begin(listener, NULL, &repeated, OZERO_AUTH_ACTION);
    assert_error(&repeated, POLKIT_ERROR_FAILED);
    g_assert_cmpuint(starts, ==, 1);
    listener->submitted = TRUE;
    listener->attempts = 1;
    completed(listener->session, FALSE, listener);
    g_assert_null(listener->session);
    while (starts != 2) g_main_context_iteration(NULL, TRUE);
    g_assert_nonnull(listener->notice);
    listener->submitted = TRUE;
    listener->attempts = 3;
    completed(listener->session, FALSE, listener);
    assert_error(&active, POLKIT_ERROR_FAILED);
    g_object_unref(listener);

    listener = g_object_new(ozero_listener_get_type(), NULL);
    GCancellable *cancel = g_cancellable_new();
    Result cancelled_result = {0};
    begin(listener, cancel, &cancelled_result, OZERO_AUTH_ACTION);
    g_cancellable_cancel(cancel);
    assert_error(&cancelled_result, POLKIT_ERROR_CANCELLED);
    g_assert_null(listener->task);
    g_object_unref(cancel);
    g_object_unref(listener);

    listener = g_object_new(ozero_listener_get_type(), NULL);
    Result success = {0};
    begin(listener, NULL, &success, OZERO_AUTH_ACTION);
    completed(listener->session, TRUE, listener);
    await_result(&success);
    g_assert_true(success.success);
    g_assert_no_error(success.error);
    g_object_unref(listener);
    return 0;
}
