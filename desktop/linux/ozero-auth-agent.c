/* A one-use Polkit agent for the direct child pkexec process. */
#ifndef _GNU_SOURCE
#define _GNU_SOURCE
#endif
#include <gtk/gtk.h>
#include <gdk/gdkx.h>
#include <X11/Xatom.h>
#include <polkit/polkit.h>
#define POLKIT_AGENT_I_KNOW_API_IS_SUBJECT_TO_CHANGE
#include <polkitagent/polkitagent.h>
#include <sys/prctl.h>
#include <sys/resource.h>
#include <sys/wait.h>
#include <unistd.h>
#include <signal.h>
#include <string.h>
#include <fcntl.h>
#include <stdlib.h>
#include <pwd.h>
#include "ozero-auth-policy.h"

#define PKEXEC "/usr/bin/pkexec"
#define HELPER OZERO_AUTH_HELPER
/* Preserve the broker protocol streams for pkexec and the helper. */
#define OZERO_AUTH_SPAWN_FLAGS (G_SPAWN_DO_NOT_REAP_CHILD | G_SPAWN_CHILD_INHERITS_STDIN)
#ifndef OZERO_SESSION_INITIATE
#define OZERO_SESSION_INITIATE(session) polkit_agent_session_initiate(session)
#endif
#ifndef OZERO_SESSION_CANCEL
#define OZERO_SESSION_CANCEL(session) polkit_agent_session_cancel(session)
#endif
#ifndef OZERO_SESSION_RESPONSE
#define OZERO_SESSION_RESPONSE(session, answer) polkit_agent_session_response(session, answer)
#endif

typedef struct {
    PolkitAgentListener parent;
    GTask *task;
    PolkitAgentSession *session;
    GtkWidget *dialog;
    GtkWidget *entry;
    GCancellable *cancel;
    gulong cancel_handler;
    gboolean used;
    GPid child_pid;
    gboolean prompted;
    int auth_failure_code;
    gboolean submitted;
    gboolean echo;
    guint attempts;
    PolkitIdentity *identity;
    gchar *cookie;
    gchar *notice;
} OzeroListener;

typedef struct { PolkitAgentListenerClass parent; } OzeroListenerClass;
G_DEFINE_TYPE(OzeroListener, ozero_listener, POLKIT_AGENT_TYPE_LISTENER)

static const char *tr(const char *en, const char *ru) {
    const char * const *langs = g_get_language_names();
    return langs[0] && g_str_has_prefix(langs[0], "ru") ? ru : en;
}

typedef enum { AUTH_OK, AUTH_CANCELLED, AUTH_FAILED } AuthResult;

/* Only emitted when pkexec itself reports failed authorization (127). */
enum {
    AUTH_REQUEST_REJECTED = 84,
    AUTH_NO_PROMPT = 85,
    AUTH_REJECTED_AFTER_PROMPT = 86
};

static void clear_secret(gchar *text) {
    if (!text) return;
    volatile gchar *p = text;
    for (gsize n = strlen(text); n; --n) *p++ = 0;
    g_free(text);
}

static void clear_entry(OzeroListener *self) {
    if (self->entry) gtk_entry_set_text(GTK_ENTRY(self->entry), "");
}

static gboolean identity_is_current_user(PolkitIdentity *identity) {
    if (!identity || !POLKIT_IS_UNIX_USER(identity)) return FALSE;
    gint uid = polkit_unix_user_get_uid(POLKIT_UNIX_USER(identity));
    return uid >= 0 && (uid_t)uid == getuid();
}

/* Polkit can select an administrator other than the desktop user. */
static gchar *identity_caption(PolkitIdentity *identity) {
    gchar *name = NULL;
    if (POLKIT_IS_UNIX_USER(identity)) {
        if (identity_is_current_user(identity)) return NULL;
        gint uid = polkit_unix_user_get_uid(POLKIT_UNIX_USER(identity));
        if (uid < 0) {
            name = g_strdup(tr("Unknown user", "Неизвестный пользователь"));
        } else {
            struct passwd entry, *found = NULL;
            char buffer[16384];
            if (getpwuid_r((uid_t)uid, &entry, buffer, sizeof(buffer), &found) == 0 && found)
                name = g_strdup(found->pw_name);
            else name = g_strdup_printf("UID %lu", (unsigned long)uid);
        }
    } else if (identity) {
        name = polkit_identity_to_string(identity);
    }
    if (!name) return NULL;
    gchar *caption = g_strdup_printf(tr("Authenticate as %s", "Авторизация от имени %s"), name);
    g_free(name);
    return caption;
}

static void finish_request(OzeroListener *self, AuthResult result) {
    if (!self->task) return;
    self->auth_failure_code = result == AUTH_FAILED
        ? (self->prompted ? AUTH_REJECTED_AFTER_PROMPT : AUTH_NO_PROMPT) : 0;
    if (self->cancel_handler) {
        g_cancellable_disconnect(self->cancel, self->cancel_handler);
        self->cancel_handler = 0;
    }
    g_clear_object(&self->cancel);
    if (self->dialog) {
        GtkWidget *dialog = self->dialog;
        clear_entry(self);
        self->dialog = self->entry = NULL;
        gtk_widget_destroy(dialog);
    }
    if (self->session) g_signal_handlers_disconnect_by_data(self->session, self);
    g_clear_object(&self->session);
    g_clear_object(&self->identity);
    clear_secret(self->cookie);
    self->cookie = NULL;
    g_clear_pointer(&self->notice, g_free);
    GTask *task = self->task;
    self->task = NULL;
    if (result == AUTH_OK) g_task_return_boolean(task, TRUE);
    else g_task_return_new_error(task, POLKIT_ERROR,
        result == AUTH_CANCELLED ? POLKIT_ERROR_CANCELLED : POLKIT_ERROR_FAILED,
        "%s", result == AUTH_CANCELLED ? "Authentication cancelled" : "Authentication failed");
    g_object_unref(task);
}

static void start_session(OzeroListener *self);
static void cancel_request(OzeroListener *self);

static gboolean retry_session(gpointer data) {
    OzeroListener *self = data;
    if (self->task) {
        if (self->cancel && g_cancellable_is_cancelled(self->cancel)) cancel_request(self);
        else start_session(self);
    }
    return G_SOURCE_REMOVE;
}

static void completed(PolkitAgentSession *session, gboolean gained, gpointer data) {
    OzeroListener *self = data;
    if (!self->task || session != self->session) return;
    if (self->cancel && g_cancellable_is_cancelled(self->cancel)) {
        finish_request(self, AUTH_CANCELLED);
    } else if (gained) {
        finish_request(self, AUTH_OK);
    } else if (self->submitted && self->attempts < 3) {
        g_signal_handlers_disconnect_by_data(session, self);
        g_clear_object(&self->session);
        g_clear_pointer(&self->notice, g_free);
        self->notice = g_strdup(tr("Authentication failed. Try again.", "Авторизация не удалась. Повторите ввод."));
        /* Starting a session inside the completed signal can reenter Polkit. */
        g_idle_add_full(G_PRIORITY_DEFAULT_IDLE, retry_session, g_object_ref(self), g_object_unref);
    } else {
        finish_request(self, AUTH_FAILED);
    }
}

static void cancel_request(OzeroListener *self) {
    if (self->session) {
        PolkitAgentSession *session = g_object_ref(self->session);
        g_signal_handlers_disconnect_by_data(session, self);
        OZERO_SESSION_CANCEL(session);
        g_object_unref(session);
    }
    finish_request(self, AUTH_CANCELLED);
}

static gboolean retry_session_cancelled(gpointer data) {
    cancel_request(data);
    return G_SOURCE_REMOVE;
}

static void cancelled(GCancellable *cancel, gpointer data) {
    (void)cancel;
    /* GCancellable can be cancelled from another thread. */
    g_idle_add_full(G_PRIORITY_HIGH, retry_session_cancelled, g_object_ref(data), g_object_unref);
}

static void dialog_response(GtkDialog *dialog, gint response, gpointer data) {
    OzeroListener *self = data;
    if (response != GTK_RESPONSE_OK) {
        cancel_request(self);
        return;
    }
    if (!self->session || !self->entry) return;
    if (!self->echo && !*gtk_entry_get_text(GTK_ENTRY(self->entry))) {
        gtk_widget_error_bell(GTK_WIDGET(self->entry));
        return;
    }
    gchar *answer = g_strdup(gtk_entry_get_text(GTK_ENTRY(self->entry)));
    clear_entry(self);
    gtk_widget_hide(GTK_WIDGET(dialog));
    self->submitted = TRUE;
    OZERO_SESSION_RESPONSE(self->session, answer);
    clear_secret(answer);
}

/* Best effort on X11. Wayland does not allow cross-process window parenting. */
static void attach_to_broker_window(GtkWidget *dialog) {
    GdkDisplay *display = gtk_widget_get_display(dialog);
    if (!GDK_IS_X11_DISPLAY(display)) return;
    Display *x = GDK_DISPLAY_XDISPLAY(display);
    Atom clients = XInternAtom(x, "_NET_CLIENT_LIST", True);
    Atom pid_atom = XInternAtom(x, "_NET_WM_PID", True);
    if (clients == None || pid_atom == None) return;
    Atom type;
    int format;
    unsigned long count, remaining;
    unsigned char *windows = NULL;
    gdk_x11_display_error_trap_push(display);
    if (XGetWindowProperty(x, DefaultRootWindow(x), clients, 0, 4096, False,
            XA_WINDOW, &type, &format, &count, &remaining, &windows) == Success &&
        type == XA_WINDOW && format == 32 && windows) {
        for (unsigned long i = 0; i < count; ++i) {
            unsigned char *value = NULL;
            unsigned long n = 0, rest = 0;
            if (XGetWindowProperty(x, ((Window *)windows)[i], pid_atom, 0, 1, False,
                    XA_CARDINAL, &type, &format, &n, &rest, &value) == Success &&
                type == XA_CARDINAL && format == 32 && n == 1 && value &&
                *(unsigned long *)value == (unsigned long)getppid()) {
                GdkWindow *parent = gdk_x11_window_foreign_new_for_display(display, ((Window *)windows)[i]);
                if (parent) {
                    gtk_widget_realize(dialog);
                    gdk_window_set_transient_for(gtk_widget_get_window(dialog), parent);
                    g_object_unref(parent);
                }
                XFree(value);
                break;
            }
            if (value) XFree(value);
        }
    }
    if (windows) XFree(windows);
    gdk_x11_display_error_trap_pop_ignored(display);
}

static void request(PolkitAgentSession *session, const gchar *prompt, gboolean echo, gpointer data) {
    OzeroListener *self = data;
    if (!self->task || session != self->session) return;
    self->echo = echo;
    self->prompted = TRUE;
    if (self->dialog) {
        GtkWidget *old = self->dialog;
        clear_entry(self);
        self->dialog = self->entry = NULL;
        gtk_widget_destroy(old);
    }
    self->dialog = gtk_dialog_new_with_buttons("Ozero",
        NULL, GTK_DIALOG_MODAL,
        tr("Cancel", "Отмена"), GTK_RESPONSE_CANCEL,
        tr("Authenticate", "Авторизовать"), GTK_RESPONSE_OK, NULL);
    gtk_window_set_position(GTK_WINDOW(self->dialog), GTK_WIN_POS_CENTER);
    gtk_window_set_icon_name(GTK_WINDOW(self->dialog), "ozero");
    GtkWidget *box = gtk_dialog_get_content_area(GTK_DIALOG(self->dialog));
    gtk_container_set_border_width(GTK_CONTAINER(box), 16);
    GtkWidget *label = gtk_label_new(tr("Administrator authorization is required to start the Ozero VPN session.",
        "Для запуска VPN-сессии Ozero нужны права администратора."));
    gtk_label_set_line_wrap(GTK_LABEL(label), TRUE);
    gtk_box_pack_start(GTK_BOX(box), label, FALSE, FALSE, 8);
    gchar *caption = identity_caption(self->identity);
    if (caption) {
        GtkWidget *account = gtk_label_new(caption);
        gtk_label_set_line_wrap(GTK_LABEL(account), TRUE);
        gtk_box_pack_start(GTK_BOX(box), account, FALSE, FALSE, 4);
        g_free(caption);
    }
    if (self->notice) {
        GtkWidget *notice = gtk_label_new(self->notice);
        gtk_label_set_line_wrap(GTK_LABEL(notice), TRUE);
        gtk_box_pack_start(GTK_BOX(box), notice, FALSE, FALSE, 4);
        g_clear_pointer(&self->notice, g_free);
    }
    GtkWidget *prompt_label = gtk_label_new(prompt);
    gtk_box_pack_start(GTK_BOX(box), prompt_label, FALSE, FALSE, 4);
    self->entry = gtk_entry_new();
    gtk_entry_set_visibility(GTK_ENTRY(self->entry), echo);
    if (!echo) gtk_entry_set_input_purpose(GTK_ENTRY(self->entry), GTK_INPUT_PURPOSE_PASSWORD);
    gtk_entry_set_activates_default(GTK_ENTRY(self->entry), TRUE);
    gtk_box_pack_start(GTK_BOX(box), self->entry, FALSE, FALSE, 4);
    gtk_dialog_set_default_response(GTK_DIALOG(self->dialog), GTK_RESPONSE_OK);
    g_signal_connect(self->dialog, "response", G_CALLBACK(dialog_response), self);
    attach_to_broker_window(self->dialog);
    gtk_widget_show_all(self->dialog);
    gtk_window_present(GTK_WINDOW(self->dialog));
    gtk_widget_grab_focus(self->entry);
}

static void message(PolkitAgentSession *session, const gchar *text, gpointer data) {
    OzeroListener *self = data;
    if (!self->task || session != self->session) return;
    g_free(self->notice);
    self->notice = g_strdup(text);
}

static void start_session(OzeroListener *self) {
    self->submitted = FALSE;
    self->session = polkit_agent_session_new(self->identity, self->cookie);
    if (!self->session) {
        finish_request(self, AUTH_FAILED);
        return;
    }
    g_signal_connect(self->session, "request", G_CALLBACK(request), self);
    g_signal_connect(self->session, "show-info", G_CALLBACK(message), self);
    g_signal_connect(self->session, "show-error", G_CALLBACK(message), self);
    g_signal_connect(self->session, "completed", G_CALLBACK(completed), self);
    self->attempts++;
    OZERO_SESSION_INITIATE(self->session);
}

static void initiate(PolkitAgentListener *listener, const gchar *action_id,
    const gchar *message_text, const gchar *icon, PolkitDetails *details,
    const gchar *cookie, GList *identities, GCancellable *cancellable,
    GAsyncReadyCallback callback, gpointer user_data) {
    OzeroListener *self = (OzeroListener *)listener;
    (void)message_text; (void)icon;
    GTask *task = g_task_new(G_OBJECT(listener), cancellable, callback, user_data);
    g_task_set_check_cancellable(task, FALSE);
    const gchar *program = details ? polkit_details_lookup(details, "program") : NULL;
    const gchar *caller = details ? polkit_details_lookup(details, "polkit.caller-pid") : NULL;
    const gchar *subject = details ? polkit_details_lookup(details, "polkit.subject-pid") : NULL;
    if (!cookie || !*cookie ||
        !ozero_auth_request_allowed(action_id, program, caller, subject,
            (long)self->child_pid, (long)getpid(), self->used, identities != NULL) ||
        (cancellable && g_cancellable_is_cancelled(cancellable))) {
        if (!self->used && action_id && strcmp(action_id, OZERO_AUTH_ACTION) == 0 &&
            !(cancellable && g_cancellable_is_cancelled(cancellable))) {
            self->auth_failure_code = AUTH_REQUEST_REJECTED;
        }
        g_task_return_new_error(task, POLKIT_ERROR,
            cancellable && g_cancellable_is_cancelled(cancellable) ? POLKIT_ERROR_CANCELLED : POLKIT_ERROR_FAILED,
            "%s", "Authentication request unavailable");
        g_object_unref(task);
        return;
    }
    self->used = TRUE;
    self->auth_failure_code = 0;
    self->task = task;
    /* Prefer the current user when offered. Polkit decides the allowed identities. */
    PolkitIdentity *identity = identities->data;
    for (GList *item = identities; item; item = item->next) {
        if (identity_is_current_user(item->data)) {
            identity = item->data;
            break;
        }
    }
    self->identity = g_object_ref(identity);
    self->cookie = g_strdup(cookie);
    if (cancellable) {
        self->cancel = g_object_ref(cancellable);
        self->cancel_handler = g_cancellable_connect(cancellable, G_CALLBACK(cancelled), self, NULL);
        if (g_cancellable_is_cancelled(cancellable)) {
            cancel_request(self);
            return;
        }
    }
    start_session(self);
}

static gboolean initiate_finish(PolkitAgentListener *listener, GAsyncResult *result, GError **error) {
    (void)listener;
    return g_task_propagate_boolean(G_TASK(result), error);
}

static void ozero_listener_class_init(OzeroListenerClass *klass) {
    PolkitAgentListenerClass *agent = POLKIT_AGENT_LISTENER_CLASS(klass);
    agent->initiate_authentication = initiate;
    agent->initiate_authentication_finish = initiate_finish;
}
static void ozero_listener_init(OzeroListener *self) { (void)self; }

typedef struct {
    OzeroListener *listener;
    int result;
} ChildResult;

static int reported_child_status(int exit_status, int auth_failure_code) {
    if (exit_status == 127 && auth_failure_code >= AUTH_REQUEST_REJECTED &&
        auth_failure_code <= AUTH_REJECTED_AFTER_PROMPT) return auth_failure_code;
    return exit_status;
}

static void child_done(GPid pid, gint status, gpointer data) {
    ChildResult *child = data;
    int exit_status = WIFEXITED(status) ? WEXITSTATUS(status) :
        WIFSIGNALED(status) ? 128 + WTERMSIG(status) : 1;
    child->listener->child_pid = 0;
    child->result = reported_child_status(exit_status, child->listener->auth_failure_code);
    g_spawn_close_pid(pid);
    gtk_main_quit();
}

#ifndef OZERO_AUTH_TEST
int main(int argc, char **argv) {
    (void)argv;
    if (argc != 1) return 2;
    /* The broker owns this process. Do not outlive it. */
    pid_t parent = getppid();
    struct rlimit no_core = { 0, 0 };
    if (parent == 1 || setrlimit(RLIMIT_CORE, &no_core) || prctl(PR_SET_DUMPABLE, 0) ||
        prctl(PR_SET_PDEATHSIG, SIGTERM) || getppid() != parent) return 82;
    unsetenv("POLKIT_DEBUG");
    unsetenv("G_MESSAGES_DEBUG");
    /* Polkit represents the real UID as gint, with -1 meaning unknown. */
    uid_t uid = getuid();
    if ((guint64)uid > G_MAXINT) return 80;
    if (!gtk_init_check(NULL, NULL)) return 80;
    OzeroListener *listener = g_object_new(ozero_listener_get_type(), NULL);
    PolkitSubject *subject = polkit_unix_process_new_for_owner(getpid(), 0, (gint)uid);
    GError *error = NULL;
    gpointer registration = polkit_agent_listener_register(POLKIT_AGENT_LISTENER(listener),
        POLKIT_AGENT_REGISTER_FLAGS_NONE, subject, NULL, NULL, &error);
    if (!registration) {
        g_clear_error(&error);
        g_object_unref(subject);
        g_object_unref(listener);
        return 81;
    }
    int null_fd = open("/dev/null", O_RDWR | O_CLOEXEC);
    if (null_fd < 0) {
        polkit_agent_listener_unregister(registration);
        g_object_unref(subject);
        g_object_unref(listener);
        return 83;
    }
    gchar *args[] = { PKEXEC, "--disable-internal-agent", HELPER, "session", NULL };
    GPid child;
    if (!g_spawn_async(NULL, args, NULL, OZERO_AUTH_SPAWN_FLAGS,
        NULL, NULL, &child, &error)) {
        g_clear_error(&error);
        close(null_fd);
        polkit_agent_listener_unregister(registration);
        g_object_unref(subject);
        g_object_unref(listener);
        return 83;
    }
    listener->child_pid = child;
    /* Only pkexec/the helper owns the protocol streams after launch. */
    if (dup2(null_fd, STDIN_FILENO) < 0 || dup2(null_fd, STDOUT_FILENO) < 0 ||
        dup2(null_fd, STDERR_FILENO) < 0) {
        kill(child, SIGTERM);
        waitpid(child, NULL, 0);
        g_spawn_close_pid(child);
        close(null_fd);
        polkit_agent_listener_unregister(registration);
        g_object_unref(subject);
        g_object_unref(listener);
        return 83;
    }
    if (null_fd > STDERR_FILENO) close(null_fd);
    ChildResult child_result = {listener, 1};
    g_child_watch_add(child, child_done, &child_result);
    gtk_main();
    polkit_agent_listener_unregister(registration);
    g_object_unref(subject);
    g_object_unref(listener);
    return child_result.result;
}
#endif
