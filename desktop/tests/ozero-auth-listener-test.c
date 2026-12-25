#define _GNU_SOURCE
#define OZERO_AUTH_TEST
#define OZERO_SESSION_INITIATE(session) fake_session_initiate(session)
#define OZERO_SESSION_CANCEL(session) g_signal_emit_by_name(session, "completed", FALSE)
#define OZERO_SESSION_RESPONSE(session, answer) fake_session_response(session, answer)
static void fake_session_initiate(void *session);
static void fake_session_response(void *session, const char *answer);
#include "../linux/ozero-auth-agent.c"

/* Exercise the same spawn flags with a harmless child and real protocol pipes. */
static int spawn_probe(const char *executable) {
    gchar *args[] = { (gchar *)executable, "--stream-echo", NULL };
    GPid child;
    GError *error = NULL;
    if (!g_spawn_async(NULL, args, NULL, OZERO_AUTH_SPAWN_FLAGS,
                       NULL, NULL, &child, &error)) {
        g_clear_error(&error);
        return 1;
    }
    int status;
    if (waitpid(child, &status, 0) != child) return 1;
    g_spawn_close_pid(child);
    return WIFEXITED(status) ? WEXITSTATUS(status) : 1;
}

static void check_protocol_streams(const char *executable) {
    gchar *args[] = { (gchar *)executable, "--spawn-probe", NULL };
    GPid child;
    gint input, output;
    GError *error = NULL;
    g_assert_true(g_spawn_async_with_pipes(NULL, args, NULL, G_SPAWN_DO_NOT_REAP_CHILD,
        NULL, NULL, &child, &input, &output, NULL, &error));
    g_assert_no_error(error);
    g_assert_cmpint(write(input, "x", 1), ==, 1);
    close(input);
    char value = 0;
    g_assert_cmpint(read(output, &value, 1), ==, 1);
    g_assert_cmpint(value, ==, 'x');
    close(output);
    int status;
    g_assert_cmpint(waitpid(child, &status, 0), ==, child);
    g_assert_true(WIFEXITED(status));
    g_assert_cmpint(WEXITSTATUS(status), ==, 0);
    g_spawn_close_pid(child);
}

static unsigned starts;
static unsigned responses;
static void fake_session_initiate(void *session) {
    g_assert_nonnull(session);
    ++starts;
}
static void fake_session_response(void *session, const char *answer) {
    g_assert_nonnull(session);
    g_assert_true(strcmp(answer, "test-input") == 0);
    ++responses;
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

static void check_identity_matching(void) {
    PolkitIdentity *own = getuid() <= (uid_t)G_MAXINT ? polkit_unix_user_new((gint)getuid()) : NULL;
    PolkitIdentity *other = polkit_unix_user_new(getuid() == 0 ? 1 : 0);
    PolkitIdentity *invalid = polkit_unix_user_new(-2);
    g_assert_cmpint(identity_is_current_user(own), ==, getuid() <= (uid_t)G_MAXINT);
    g_assert_false(identity_is_current_user(other));
    g_assert_false(identity_is_current_user(invalid));
    g_assert_false(identity_is_current_user(NULL));
    if (own) g_object_unref(own);
    g_object_unref(other);
    g_object_unref(invalid);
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
    listener->child_pid = getpid() == 4321 ? 4322 : 4321;
    gchar *caller = g_strdup_printf("%ld", (long)listener->child_pid);
    gchar *subject = g_strdup_printf("%ld", (long)getpid());
    /* The actual localized Polkit challenge contains PID fields, not program. */
    polkit_details_insert(details, "polkit.caller-pid", caller);
    polkit_details_insert(details, "polkit.subject-pid", subject);
    g_free(caller);
    g_free(subject);
    PolkitIdentity *identity = polkit_unix_user_new(getuid());
    GList *identities = g_list_append(NULL, identity);
    initiate(POLKIT_AGENT_LISTENER(listener), action, "", "", details,
        "secret-sentinel", identities, cancel, result_ready, r);
    g_list_free(identities);
    g_object_unref(identity);
    g_object_unref(details);
}

static Window mock_broker_window(Display *x) {
    Window window = XCreateSimpleWindow(x, DefaultRootWindow(x), 80, 60, 480, 640, 0, 0, 0);
    XClassHint hint = { .res_name = "Ozero", .res_class = "ru-ozero-desktop-MainKt" };
    XSetClassHint(x, window, &hint);
    XStoreName(x, window, "Ozero VPN");
    Atom atom = XInternAtom(x, "_NET_WM_PID", False);
    unsigned long pid = (unsigned long)getpid();
    XChangeProperty(x, window, atom, XA_CARDINAL, 32, PropModeReplace, (unsigned char *)&pid, 1);
    XMapWindow(x, window);
    g_assert_cmpuint(find_broker_window(x), ==, None);
    pid = (unsigned long)getppid();
    XChangeProperty(x, window, atom, XA_CARDINAL, 32, PropModeReplace, (unsigned char *)&pid, 1);
    XStoreName(x, window, "Other window");
    g_assert_cmpuint(find_broker_window(x), ==, None);
    XStoreName(x, window, "Ozero VPN");
    XUnmapWindow(x, window);
    g_assert_cmpuint(find_broker_window(x), ==, None);
    XMapWindow(x, window);
    g_assert_cmpuint(find_broker_window(x), ==, window);
    return window;
}

static void check_gtk_form(void) {
    Display *x = GDK_DISPLAY_XDISPLAY(gdk_display_get_default());
    Window owner = mock_broker_window(x);
    OzeroListener *listener = g_object_new(ozero_listener_get_type(), NULL);
    Result result = {0};
    begin(listener, NULL, &result, OZERO_AUTH_ACTION);
    request(listener->session, "Password:", FALSE, listener);
    g_assert_true(gtk_widget_get_visible(listener->dialog));
    GtkWindow *dialog = GTK_WINDOW(listener->dialog);
    g_assert_cmpstr(gtk_window_get_title(dialog), ==, "Ozero");
    g_assert_true(gtk_window_get_modal(dialog));
    g_assert_true(gtk_window_get_focus(dialog) == listener->entry);
    g_assert_true(gtk_entry_get_activates_default(GTK_ENTRY(listener->entry)));
    Window child = GDK_WINDOW_XID(gtk_widget_get_window(listener->dialog));
    Window transient = None;
    g_assert_true(XGetTransientForHint(x, child, &transient));
    g_assert_cmpuint(transient, ==, owner);
    g_assert_false(gtk_entry_get_visibility(GTK_ENTRY(listener->entry)));
    g_assert_cmpint(gtk_entry_get_input_purpose(GTK_ENTRY(listener->entry)), ==, GTK_INPUT_PURPOSE_PASSWORD);
    gtk_dialog_response(GTK_DIALOG(listener->dialog), GTK_RESPONSE_OK);
    g_assert_cmpuint(responses, ==, 0);
    g_assert_true(gtk_widget_get_visible(listener->dialog));
    gtk_entry_set_text(GTK_ENTRY(listener->entry), "test-input");
    gtk_dialog_response(GTK_DIALOG(listener->dialog), GTK_RESPONSE_OK);
    g_assert_cmpuint(responses, ==, 1);
    g_assert_cmpstr(gtk_entry_get_text(GTK_ENTRY(listener->entry)), ==, "");
    g_assert_false(gtk_widget_get_visible(listener->dialog));
    request(listener->session, "Second factor:", FALSE, listener);
    gtk_entry_set_text(GTK_ENTRY(listener->entry), "test-input");
    gtk_dialog_response(GTK_DIALOG(listener->dialog), GTK_RESPONSE_OK);
    g_assert_cmpuint(listener->attempts, ==, 1);
    PolkitAgentSession *old_session = g_object_ref(listener->session);
    unsigned previous_starts = starts;
    completed(listener->session, FALSE, listener);
    while (starts == previous_starts) g_main_context_iteration(NULL, TRUE);
    g_assert_nonnull(listener->notice);
    message(old_session, "stale", listener);
    g_assert_cmpstr(listener->notice, !=, "stale");
    g_object_unref(old_session);
    request(listener->session, "Password:", FALSE, listener);
    g_assert_null(listener->notice);
    g_assert_false(gtk_entry_get_visibility(GTK_ENTRY(listener->entry)));
    GtkEntryBuffer *buffer = g_object_ref(gtk_entry_get_buffer(GTK_ENTRY(listener->entry)));
    gtk_entry_set_text(GTK_ENTRY(listener->entry), "test-input");
    gtk_dialog_response(GTK_DIALOG(listener->dialog), GTK_RESPONSE_CANCEL);
    g_assert_cmpstr(gtk_entry_buffer_get_text(buffer), ==, "");
    g_object_unref(buffer);
    assert_error(&result, POLKIT_ERROR_CANCELLED);
    g_assert_cmpuint(responses, ==, 2);
    g_object_unref(listener);
    XDestroyWindow(x, owner);

    PolkitIdentity *own = polkit_unix_user_new(getuid());
    PolkitIdentity *other = polkit_unix_user_new(getuid() == 0 ? 1 : 0);
    g_assert_null(identity_caption(own));
    gchar *caption = identity_caption(other);
    g_assert_nonnull(caption);
    g_free(caption);
    g_object_unref(own);
    g_object_unref(other);
}

int main(int argc, char **argv) {
    if (argc == 2 && strcmp(argv[1], "--stream-echo") == 0) {
        char value;
        return read(STDIN_FILENO, &value, 1) == 1 && write(STDOUT_FILENO, &value, 1) == 1 ? 0 : 1;
    }
    if (argc == 2 && strcmp(argv[1], "--spawn-probe") == 0) return spawn_probe(argv[0]);
    gchar *executable = g_canonicalize_filename(argv[0], NULL);
    check_protocol_streams(executable);
    g_free(executable);
    check_identity_matching();
    g_assert_cmpint(reported_child_status(127, AUTH_REQUEST_REJECTED), ==, AUTH_REQUEST_REJECTED);
    g_assert_cmpint(reported_child_status(127, AUTH_NO_PROMPT), ==, AUTH_NO_PROMPT);
    g_assert_cmpint(reported_child_status(127, AUTH_REJECTED_AFTER_PROMPT), ==, AUTH_REJECTED_AFTER_PROMPT);
    g_assert_cmpint(reported_child_status(127, 0), ==, 127);
    g_assert_cmpint(reported_child_status(126, AUTH_REQUEST_REJECTED), ==, 126);
    g_assert_cmpint(reported_child_status(0, AUTH_REQUEST_REJECTED), ==, 0);
    if (argc == 2 && strcmp(argv[1], "--gtk") == 0) {
        g_assert_true(gtk_init_check(NULL, NULL));
        check_gtk_form();
        return 0;
    }
    OzeroListener *listener = g_object_new(ozero_listener_get_type(), NULL);
    Result wrong_caller = {0};
    listener->child_pid = 4321;
    PolkitDetails *wrong = polkit_details_new();
    polkit_details_insert(wrong, "polkit.caller-pid", "4322");
    gchar *own_pid = g_strdup_printf("%ld", (long)getpid());
    polkit_details_insert(wrong, "polkit.subject-pid", own_pid);
    g_free(own_pid);
    PolkitIdentity *own_identity = polkit_unix_user_new(getuid());
    GList *own_identities = g_list_append(NULL, own_identity);
    initiate(POLKIT_AGENT_LISTENER(listener), OZERO_AUTH_ACTION, "", "", wrong,
        "secret-sentinel", own_identities, NULL, result_ready, &wrong_caller);
    g_list_free(own_identities);
    g_object_unref(own_identity);
    g_object_unref(wrong);
    assert_error(&wrong_caller, POLKIT_ERROR_FAILED);
    g_assert_cmpint(listener->auth_failure_code, ==, AUTH_REQUEST_REJECTED);
    g_assert_cmpuint(starts, ==, 0);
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
    g_assert_cmpint(listener->auth_failure_code, ==, AUTH_NO_PROMPT);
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
