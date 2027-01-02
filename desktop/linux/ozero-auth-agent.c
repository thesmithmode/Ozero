/* A one-use Polkit agent for the direct child pkexec process. */
#ifndef _GNU_SOURCE
#define _GNU_SOURCE
#endif
#include <gtk/gtk.h>
#include <gdk/gdkx.h>
#include <X11/Xatom.h>
#include <X11/Xutil.h>
#include <polkit/polkit.h>
#define POLKIT_AGENT_I_KNOW_API_IS_SUBJECT_TO_CHANGE
#include <polkitagent/polkitagent.h>
#include <sys/prctl.h>
#include <sys/socket.h>
#include <sys/un.h>
#include <glib-unix.h>
#include <sys/resource.h>
#include <sys/wait.h>
#include <unistd.h>
#include <signal.h>
#include <string.h>
#include <fcntl.h>
#include <stdlib.h>
#include <errno.h>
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
    gboolean remember_supported;
    int auth_failure_code;
    gboolean submitted;
    gboolean echo;
    gboolean retry_notice;
    guint attempts;
    PolkitIdentity *identity;
    gchar *cookie;
    gchar *notice;
    int channel;
    guint channel_watch;
    guint channel_timeout;
    GByteArray *channel_input;
} OzeroListener;

typedef struct { PolkitAgentListenerClass parent; } OzeroListenerClass;
G_DEFINE_TYPE(OzeroListener, ozero_listener, POLKIT_AGENT_TYPE_LISTENER)

static const char *tr(const char *en, const char *ru) {
    const char * const *langs = g_get_language_names();
    return langs[0] && g_str_has_prefix(langs[0], "ru") ? ru : en;
}

static gboolean backend_supports_remember(const gchar *name) {
    return g_strcmp0(name, "js") == 0;
}

static const gchar *confirm_label(gboolean remember_supported) {
    return remember_supported
        ? tr("Authorize and remember", "Разрешить и запомнить") : tr("Authorize", "Разрешить");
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
    if (self->channel >= 0 && self->prompted) (void)send(self->channel, "X\n", 2, MSG_NOSIGNAL);
    if (self->channel_input && self->channel_input->len) {
        explicit_bzero(self->channel_input->data, self->channel_input->len);
        g_byte_array_set_size(self->channel_input, 0);
    }
    if (self->channel_timeout) { g_source_remove(self->channel_timeout); self->channel_timeout = 0; }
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
        self->retry_notice = TRUE;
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

/* X11 window metadata is only a placement hint. Polkit alone authenticates
 * the request, its child process, the selected account and the session. */
static gboolean is_broker_window(Display *x, Window window, Atom pid_atom) {
    Atom type;
    int format;
    unsigned long count, remaining;
    unsigned char *value = NULL;
    gboolean matches = XGetWindowProperty(x, window, pid_atom, 0, 1, False, XA_CARDINAL,
        &type, &format, &count, &remaining, &value) == Success &&
        type == XA_CARDINAL && format == 32 && count == 1 && remaining == 0 && value &&
        *(unsigned long *)value == (unsigned long)getppid();
    if (value) XFree(value);
    if (!matches) return FALSE;

    XWindowAttributes attributes;
    Window owner;
    if (!XGetWindowAttributes(x, window, &attributes) || attributes.map_state != IsViewable ||
        attributes.override_redirect || attributes.class != InputOutput ||
        XGetTransientForHint(x, window, &owner)) return FALSE;
    XClassHint hint = {0};
    if (!XGetClassHint(x, window, &hint)) return FALSE;
    matches = g_strcmp0(hint.res_class, "ru-ozero-desktop-MainKt") == 0 ||
        g_strcmp0(hint.res_name, "ru-ozero-desktop-MainKt") == 0;
    if (hint.res_class) XFree(hint.res_class);
    if (hint.res_name) XFree(hint.res_name);
    if (!matches) return FALSE;
    char *title = NULL;
    matches = XFetchName(x, window, &title) && g_strcmp0(title, "Ozero VPN") == 0;
    if (title) XFree(title);
    return matches;
}

static Window find_broker_window(Display *x) {
    Atom clients = XInternAtom(x, "_NET_CLIENT_LIST", True);
    Atom pid_atom = XInternAtom(x, "_NET_WM_PID", True);
    if (pid_atom == None) return None;
    Atom type;
    int format;
    unsigned long count = 0, remaining;
    unsigned char *data = NULL;
    Window *windows = NULL;
    if (clients != None && XGetWindowProperty(x, DefaultRootWindow(x), clients, 0, 4096, False,
            XA_WINDOW, &type, &format, &count, &remaining, &data) == Success &&
            type == XA_WINDOW && format == 32 && data) {
        if (remaining) { XFree(data); return None; }
        windows = (Window *)data;
    } else {
        /* Without an EWMH manager only consider direct root children. */
        if (data) XFree(data);
        Window root, parent;
        unsigned int children = 0;
        if (!XQueryTree(x, DefaultRootWindow(x), &root, &parent, &windows, &children)) return None;
        count = children;
    }
    Window match = None;
    if (count <= 4096) {
        for (unsigned long i = 0; i < count; ++i) {
            if (!is_broker_window(x, windows[i], pid_atom)) continue;
            if (match != None) { match = None; break; }
            match = windows[i];
        }
    }
    if (windows) XFree(windows);
    return match;
}

static void attach_to_broker_window(GtkWidget *dialog) {
    GdkDisplay *display = gtk_widget_get_display(dialog);
    /* Native Wayland placement belongs to the compositor. */
    if (!GDK_IS_X11_DISPLAY(display)) return;
    gdk_x11_display_error_trap_push(display);
    Window id = find_broker_window(GDK_DISPLAY_XDISPLAY(display));
    GdkWindow *parent = id == None ? NULL : gdk_x11_window_foreign_new_for_display(display, id);
    if (parent) {
        gint x, y, width, height;
        gdk_window_get_geometry(parent, NULL, NULL, &width, &height);
        GdkMonitor *monitor = gdk_display_get_monitor_at_window(display, parent);
        if (monitor && gdk_window_get_origin(parent, &x, &y)) {
            GdkRectangle area;
            gdk_monitor_get_workarea(monitor, &area);
            gtk_window_set_position(GTK_WINDOW(dialog), GTK_WIN_POS_NONE);
            gtk_widget_realize(dialog);
            gdk_window_set_transient_for(gtk_widget_get_window(dialog), parent);
            gtk_window_set_skip_taskbar_hint(GTK_WINDOW(dialog), TRUE);
            gint w, h;
            gtk_window_get_size(GTK_WINDOW(dialog), &w, &h);
            x = CLAMP(x + (width - w) / 2, area.x, area.x + MAX(0, area.width - w));
            y = CLAMP(y + (height - h) / 2, area.y, area.y + MAX(0, area.height - h));
            gtk_window_move(GTK_WINDOW(dialog), x, y);
        }
        g_object_unref(parent);
    }
    gdk_x11_display_error_trap_pop_ignored(display);
}

static void style_auth_dialog(GtkWidget *dialog) {
    /* Match OzeroPalette while preserving the native system dialog and focus indicators. */
    static const char css[] =
        "#ozero-auth { background-color: #0d1c3a; color: #f4f7fb; }"
        "#ozero-auth label { color: #f4f7fb; }"
        "#ozero-auth .auth-title { font-size: 120%; font-weight: bold; }"
        "#ozero-auth .auth-notice { color: #ffb86b; }"
        "#ozero-auth entry { background: #0a1220; color: #f4f7fb; border: 1px solid #6b7a93;"
        " border-radius: 10px; padding: 6px 10px; }"
        "#ozero-auth entry:focus { border-color: #5ad6ff; }"
        "#ozero-auth button { background: #1a2f5c; border-radius: 10px; padding: 5px 12px; }"
        "#ozero-auth button.suggested-action { background: #5fdcc1; }"
        "#ozero-auth button.suggested-action label { color: #0a1220; text-shadow: none; }";
    static gboolean installed = FALSE;
    if (!installed) {
        GtkCssProvider *provider = gtk_css_provider_new();
        GError *error = NULL;
        if (gtk_css_provider_load_from_data(provider, css, -1, &error)) {
            gtk_style_context_add_provider_for_screen(gtk_widget_get_screen(dialog),
                GTK_STYLE_PROVIDER(provider), GTK_STYLE_PROVIDER_PRIORITY_APPLICATION);
            installed = TRUE;
        }
        g_clear_error(&error);
        g_object_unref(provider);
    }
    gtk_widget_set_name(dialog, "ozero-auth");
    GtkWidget *confirm = gtk_dialog_get_widget_for_response(GTK_DIALOG(dialog), GTK_RESPONSE_OK);
    gtk_style_context_add_class(gtk_widget_get_style_context(confirm), GTK_STYLE_CLASS_SUGGESTED_ACTION);
}

static GtkWidget *auth_label(GtkWidget *box, const gchar *text) {
    GtkWidget *label = gtk_label_new(text);
    gtk_label_set_xalign(GTK_LABEL(label), 0);
    gtk_label_set_max_width_chars(GTK_LABEL(label), 40);
    gtk_label_set_line_wrap(GTK_LABEL(label), TRUE);
    gtk_label_set_line_wrap_mode(GTK_LABEL(label), PANGO_WRAP_WORD_CHAR);
    gtk_box_pack_start(GTK_BOX(box), label, FALSE, FALSE, 4);
    return label;
}

static gboolean embedded_timeout(gpointer data) {
    OzeroListener *self = data;
    self->channel_timeout = 0;
    cancel_request(self);
    return G_SOURCE_REMOVE;
}

static gboolean embedded_read(gint fd, GIOCondition condition, gpointer data) {
    OzeroListener *self = data;
    if (condition & (G_IO_HUP | G_IO_ERR | G_IO_NVAL)) {
        self->channel_watch = 0;
        cancel_request(self);
        return G_SOURCE_REMOVE;
    }
    char byte;
    ssize_t count;
    while ((count = read(fd, &byte, 1)) == 1) {
        if (byte == '\n') {
            g_byte_array_append(self->channel_input, (guint8 *)"", 1);
            gchar *line = (gchar *)self->channel_input->data;
            if (!self->task || !self->session || !self->channel_timeout || self->channel_input->len < 3 ||
                line[0] != 'A' || line[1] != ' ') {
                explicit_bzero(line, self->channel_input->len);
                g_byte_array_set_size(self->channel_input, 0);
                cancel_request(self);
                return G_SOURCE_CONTINUE;
            }
            gsize length = 0;
            guchar *answer = g_base64_decode(line + 2, &length);
            explicit_bzero(line, self->channel_input->len);
            g_byte_array_set_size(self->channel_input, 0);
            if (!length || length > 4096 || memchr(answer, 0, length)) {
                explicit_bzero(answer, length); g_free(answer); cancel_request(self);
                return G_SOURCE_CONTINUE;
            }
            gchar *text = g_malloc(length + 1);
            memcpy(text, answer, length); text[length] = 0;
            explicit_bzero(answer, length); g_free(answer);
            if (self->channel_timeout) { g_source_remove(self->channel_timeout); self->channel_timeout = 0; }
            self->submitted = TRUE;
            (void)send(self->channel, "X\n", 2, MSG_NOSIGNAL);
            OZERO_SESSION_RESPONSE(self->session, text);
            clear_secret(text);
            return G_SOURCE_CONTINUE;
        }
        if (self->channel_input->len >= 8192) {
            explicit_bzero(self->channel_input->data, self->channel_input->len);
            g_byte_array_set_size(self->channel_input, 0); cancel_request(self);
            return G_SOURCE_CONTINUE;
        }
        g_byte_array_append(self->channel_input, (guint8 *)&byte, 1);
    }
    if (count == 0 || (count < 0 && errno != EAGAIN && errno != EWOULDBLOCK && errno != EINTR)) {
        self->channel_watch = 0;
        cancel_request(self);
        return G_SOURCE_REMOVE;
    }
    return G_SOURCE_CONTINUE;
}

static gboolean embedded_prompt(OzeroListener *self, const gchar *prompt, gboolean echo) {
    gchar *caption = identity_caption(self->identity);
    gchar *encoded = g_base64_encode((const guchar *)prompt, strlen(prompt));
    gchar *identity = g_base64_encode((const guchar *)(caption ? caption : ""), caption ? strlen(caption) : 0);
    const gchar *notice_text = self->retry_notice
        ? tr("Authentication failed. Try again.", "Авторизация не удалась. Повторите ввод.") : "";
    const gchar *button_text = confirm_label(self->remember_supported);
    gchar *notice = g_base64_encode((const guchar *)notice_text, strlen(notice_text));
    gchar *button = g_base64_encode((const guchar *)button_text, strlen(button_text));
    gchar *line = g_strdup_printf("Q %d %s %s %s %s\n", echo ? 1 : 0, encoded, identity, notice, button);
    gsize length = strlen(line);
    gboolean ok = send(self->channel, line, length, MSG_NOSIGNAL) == (ssize_t)length;
    if (ok) self->retry_notice = FALSE;
    g_free(line); g_free(encoded); g_free(identity); g_free(caption); g_free(notice); g_free(button);
    if (ok) self->channel_timeout = g_timeout_add_seconds(120, embedded_timeout, self);
    return ok;
}

static void request(PolkitAgentSession *session, const gchar *prompt, gboolean echo, gpointer data) {
    OzeroListener *self = data;
    if (!self->task || session != self->session) return;
    self->echo = echo;
    self->prompted = TRUE;
    if (self->channel >= 0) {
        if (!embedded_prompt(self, prompt, echo)) cancel_request(self);
        return;
    }
    if (self->dialog) {
        GtkWidget *old = self->dialog;
        clear_entry(self);
        self->dialog = self->entry = NULL;
        gtk_widget_destroy(old);
    }
    self->dialog = gtk_dialog_new_with_buttons("Ozero",
        NULL, GTK_DIALOG_MODAL,
        tr("Cancel", "Отмена"), GTK_RESPONSE_CANCEL,
        confirm_label(self->remember_supported), GTK_RESPONSE_OK, NULL);
    gtk_window_set_position(GTK_WINDOW(self->dialog), GTK_WIN_POS_CENTER);
    gtk_window_set_icon_name(GTK_WINDOW(self->dialog), "ozero-Ozero");
    gtk_window_set_resizable(GTK_WINDOW(self->dialog), FALSE);
    gtk_window_set_default_size(GTK_WINDOW(self->dialog), 360, -1);
    style_auth_dialog(self->dialog);
    GtkWidget *box = gtk_dialog_get_content_area(GTK_DIALOG(self->dialog));
    gtk_container_set_border_width(GTK_CONTAINER(box), 16);
    GtkWidget *title = auth_label(box, tr("Ozero VPN authorization", "Авторизация Ozero VPN"));
    gtk_style_context_add_class(gtk_widget_get_style_context(title), "auth-title");
    auth_label(box, tr("Allow Ozero VPN for this account?",
        "Разрешить Ozero VPN для этой учётной записи?"));
    gchar *caption = identity_caption(self->identity);
    if (caption) {
        auth_label(box, caption);
        g_free(caption);
    }
    if (self->notice) {
        GtkWidget *notice = auth_label(box, self->notice);
        gtk_style_context_add_class(gtk_widget_get_style_context(notice), "auth-notice");
        g_clear_pointer(&self->notice, g_free);
    }
    GtkWidget *prompt_label = auth_label(box, prompt);
    self->entry = gtk_entry_new();
    gtk_label_set_mnemonic_widget(GTK_LABEL(prompt_label), self->entry);
    gtk_entry_set_visibility(GTK_ENTRY(self->entry), echo);
    if (!echo) gtk_entry_set_input_purpose(GTK_ENTRY(self->entry), GTK_INPUT_PURPOSE_PASSWORD);
    gtk_entry_set_activates_default(GTK_ENTRY(self->entry), TRUE);
    gtk_box_pack_start(GTK_BOX(box), self->entry, FALSE, FALSE, 4);
    gtk_dialog_set_default_response(GTK_DIALOG(self->dialog), GTK_RESPONSE_OK);
    g_signal_connect(self->dialog, "response", G_CALLBACK(dialog_response), self);
    gtk_widget_show_all(box);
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
static void ozero_listener_init(OzeroListener *self) { self->channel = -1; }

typedef struct {
    OzeroListener *listener;
    int result;
    GMainLoop *loop;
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
    g_main_loop_quit(child->loop);
}

static int embedded_connect(void) {
    char line[512]; size_t used = 0; char byte = 0; int fd = -1;
    while (used < sizeof(line) - 1 && read(STDIN_FILENO, &byte, 1) == 1 && byte != '\n') line[used++] = byte;
    if (byte != '\n') goto fail;
    line[used] = 0;
    char *secret = strchr(line, ' ');
    if (!secret) goto fail;
    *secret++ = 0;
    if (strlen(secret) != 64 || strlen(line) >= sizeof(((struct sockaddr_un *)0)->sun_path)) goto fail;
    fd = socket(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0);
    if (fd < 0) goto fail;
    struct sockaddr_un address = { .sun_family = AF_UNIX };
    strcpy(address.sun_path, line);
    struct ucred peer; socklen_t size = sizeof(peer);
    if (connect(fd, (struct sockaddr *)&address, sizeof(address)) ||
        getsockopt(fd, SOL_SOCKET, SO_PEERCRED, &peer, &size) ||
        size != sizeof(peer) || peer.uid != getuid() || peer.pid != getppid() ||
        send(fd, secret, 64, MSG_NOSIGNAL) != 64 || send(fd, "\n", 1, MSG_NOSIGNAL) != 1 ||
        fcntl(fd, F_SETFL, fcntl(fd, F_GETFL) | O_NONBLOCK) < 0) {
        goto fail;
    }
    explicit_bzero(line, sizeof(line));
    return fd;
fail:
    explicit_bzero(line, sizeof(line));
    if (fd >= 0) close(fd);
    return -1;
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
    gboolean embedded = g_strcmp0(g_getenv("OZERO_EMBEDDED_AUTH"), "1") == 0;
    if (!embedded && !gtk_init_check(NULL, NULL)) return 80;
    OzeroListener *listener = g_object_new(ozero_listener_get_type(), NULL);
    if (embedded) {
        listener->channel = embedded_connect();
        if (listener->channel < 0) { g_object_unref(listener); return 82; }
        listener->channel_input = g_byte_array_new();
        listener->channel_watch = g_unix_fd_add(listener->channel, G_IO_IN | G_IO_HUP | G_IO_ERR, embedded_read, listener);
    }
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
    PolkitAuthority *authority = polkit_authority_get_sync(NULL, &error);
    if (authority) {
        listener->remember_supported = backend_supports_remember(polkit_authority_get_backend_name(authority));
        g_object_unref(authority);
    }
    g_clear_error(&error);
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
    GMainLoop *loop = g_main_loop_new(NULL, FALSE);
    ChildResult child_result = {listener, 1, loop};
    g_child_watch_add(child, child_done, &child_result);
    g_main_loop_run(loop);
    g_main_loop_unref(loop);
    polkit_agent_listener_unregister(registration);
    if (listener->channel_watch) g_source_remove(listener->channel_watch);
    if (listener->channel >= 0) close(listener->channel);
    if (listener->channel_input) g_byte_array_unref(listener->channel_input);
    g_object_unref(subject);
    g_object_unref(listener);
    return child_result.result;
}
#endif
