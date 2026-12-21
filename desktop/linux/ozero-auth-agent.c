/* A one-use Polkit agent for the direct child pkexec process. */
#include <gtk/gtk.h>
#include <gdk/gdkx.h>
#include <X11/Xatom.h>
#include <polkit/polkit.h>
#define POLKIT_AGENT_I_KNOW_API_IS_SUBJECT_TO_CHANGE
#include <polkitagent/polkitagent.h>
#include <sys/prctl.h>
#include <sys/wait.h>
#include <unistd.h>
#include <signal.h>
#include <string.h>
#include <fcntl.h>
#include "ozero-auth-policy.h"

#define PKEXEC "/usr/bin/pkexec"
#define HELPER OZERO_AUTH_HELPER

typedef struct {
    PolkitAgentListener parent;
    GTask *task;
    PolkitAgentSession *session;
    GtkWidget *dialog;
    GtkWidget *entry;
    GCancellable *cancel;
    gulong cancel_handler;
    gboolean used;
    gchar *notice;
} OzeroListener;

typedef struct { PolkitAgentListenerClass parent; } OzeroListenerClass;
G_DEFINE_TYPE(OzeroListener, ozero_listener, POLKIT_AGENT_TYPE_LISTENER)

static const char *tr(const char *en, const char *ru) {
    const char * const *langs = g_get_language_names();
    return langs[0] && g_str_has_prefix(langs[0], "ru") ? ru : en;
}

static void finish_request(OzeroListener *self, gboolean success) {
    if (!self->task) return;
    if (self->cancel_handler) {
        g_signal_handler_disconnect(self->cancel, self->cancel_handler);
        self->cancel_handler = 0;
    }
    g_clear_object(&self->cancel);
    if (self->dialog) {
        GtkWidget *dialog = self->dialog;
        self->dialog = self->entry = NULL;
        gtk_widget_destroy(dialog);
    }
    g_clear_object(&self->session);
    GTask *task = self->task;
    self->task = NULL;
    g_task_return_boolean(task, success);
    g_object_unref(task);
}

static void completed(PolkitAgentSession *session, gboolean gained, gpointer data) {
    (void)session;
    finish_request(data, gained);
}

static void cancel_request(OzeroListener *self) {
    if (self->session) {
        PolkitAgentSession *session = g_object_ref(self->session);
        polkit_agent_session_cancel(session);
        g_object_unref(session);
    }
    finish_request(self, FALSE);
}

static void cancelled(GCancellable *cancel, gpointer data) {
    (void)cancel;
    cancel_request(data);
}

static void dialog_response(GtkDialog *dialog, gint response, gpointer data) {
    OzeroListener *self = data;
    if (response != GTK_RESPONSE_OK) {
        cancel_request(self);
        return;
    }
    if (!self->session || !self->entry) return;
    gchar *answer = g_strdup(gtk_entry_get_text(GTK_ENTRY(self->entry)));
    gtk_entry_set_text(GTK_ENTRY(self->entry), "");
    gtk_widget_hide(GTK_WIDGET(dialog));
    polkit_agent_session_response(self->session, answer);
    if (answer) {
        volatile char *p = answer;
        for (gsize n = strlen(answer); n; --n) *p++ = 0;
        g_free(answer);
    }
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
    (void)session;
    if (self->dialog) {
        GtkWidget *old = self->dialog;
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
    gtk_widget_grab_focus(self->entry);
}

static void message(PolkitAgentSession *session, const gchar *text, gpointer data) {
    OzeroListener *self = data;
    (void)session;
    g_free(self->notice);
    self->notice = g_strdup(text);
}

static void initiate(PolkitAgentListener *listener, const gchar *action_id,
    const gchar *message_text, const gchar *icon, PolkitDetails *details,
    const gchar *cookie, GList *identities, GCancellable *cancellable,
    GAsyncReadyCallback callback, gpointer user_data) {
    OzeroListener *self = (OzeroListener *)listener;
    (void)message_text; (void)icon;
    GTask *task = g_task_new(G_OBJECT(listener), cancellable, callback, user_data);
    const gchar *program = details ? polkit_details_lookup(details, "program") : NULL;
    if (!ozero_auth_request_allowed(action_id, program, self->used, identities != NULL) ||
        (cancellable && g_cancellable_is_cancelled(cancellable))) {
        g_task_return_boolean(task, FALSE);
        g_object_unref(task);
        return;
    }
    self->used = TRUE;
    self->task = task;
    /* Prefer the current user when offered. Polkit decides the allowed identities. */
    PolkitIdentity *identity = identities->data;
    for (GList *item = identities; item; item = item->next) {
        if (POLKIT_IS_UNIX_USER(item->data) &&
            polkit_unix_user_get_uid(POLKIT_UNIX_USER(item->data)) == getuid()) {
            identity = item->data;
            break;
        }
    }
    self->session = polkit_agent_session_new(identity, cookie);
    if (cancellable) {
        self->cancel = g_object_ref(cancellable);
        self->cancel_handler = g_signal_connect(cancellable, "cancelled", G_CALLBACK(cancelled), self);
    }
    g_signal_connect(self->session, "request", G_CALLBACK(request), self);
    g_signal_connect(self->session, "show-info", G_CALLBACK(message), self);
    g_signal_connect(self->session, "show-error", G_CALLBACK(message), self);
    g_signal_connect(self->session, "completed", G_CALLBACK(completed), self);
    polkit_agent_session_initiate(self->session);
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

static void child_done(GPid pid, gint status, gpointer data) {
    (void)pid;
    int *result = data;
    *result = WIFEXITED(status) ? WEXITSTATUS(status) :
        WIFSIGNALED(status) ? 128 + WTERMSIG(status) : 1;
    g_spawn_close_pid(pid);
    gtk_main_quit();
}

static int fallback(void) {
    execl(PKEXEC, PKEXEC, HELPER, "session", (char *)NULL);
    return 127;
}

int main(int argc, char **argv) {
    (void)argv;
    if (argc != 1) return 2;
    /* The broker owns this process. Do not outlive it. */
    pid_t parent = getppid();
    if (parent == 1 || prctl(PR_SET_PDEATHSIG, SIGTERM) || getppid() != parent) return 1;
    if (!gtk_init_check(NULL, NULL)) return fallback();
    OzeroListener *listener = g_object_new(ozero_listener_get_type(), NULL);
    PolkitSubject *subject = polkit_unix_process_new_for_owner(getpid(), 0, getuid());
    GError *error = NULL;
    gpointer registration = polkit_agent_listener_register(POLKIT_AGENT_LISTENER(listener),
        POLKIT_AGENT_REGISTER_FLAGS_NONE, subject, NULL, NULL, &error);
    if (!registration) {
        g_clear_error(&error);
        g_object_unref(subject);
        g_object_unref(listener);
        return fallback();
    }
    gchar *args[] = { PKEXEC, HELPER, "session", NULL };
    GPid child;
    if (!g_spawn_async(NULL, args, NULL,
        G_SPAWN_DO_NOT_REAP_CHILD | G_SPAWN_CHILD_INHERITS_STDIN,
        NULL, NULL, &child, &error)) {
        g_clear_error(&error);
        polkit_agent_listener_unregister(registration);
        g_object_unref(subject);
        g_object_unref(listener);
        return 127;
    }
    /* Only pkexec/the helper owns the protocol streams after launch. */
    int null_fd = open("/dev/null", O_RDWR);
    if (null_fd < 0 || dup2(null_fd, STDIN_FILENO) < 0 ||
        dup2(null_fd, STDOUT_FILENO) < 0 || dup2(null_fd, STDERR_FILENO) < 0) return 1;
    if (null_fd > STDERR_FILENO) close(null_fd);
    int result = 1;
    g_child_watch_add(child, child_done, &result);
    gtk_main();
    polkit_agent_listener_unregister(registration);
    g_object_unref(subject);
    g_free(listener->notice);
    g_object_unref(listener);
    return result;
}
