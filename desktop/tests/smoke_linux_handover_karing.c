/* Isolated acceptance fixture: persistent UI process and URI forwarding. */
#include <signal.h>
#include <stdio.h>
#include <string.h>
#include <sys/socket.h>
#include <sys/time.h>
#include <sys/un.h>
#include <unistd.h>

int main(int argc, char **argv) {
    if (argc == 1) {
        puts("ready");
        fflush(stdout);
        for (;;) pause();
    }
    if (argc != 2) return 1;
    const char *command;
    if (strcmp(argv[1], "karing://connect?background=true") == 0) {
        command = "connect\n";
    } else if (strcmp(argv[1], "karing://disconnect?background=true") == 0) {
        command = "disconnect\n";
    } else {
        return 1;
    }
    int fd = socket(AF_UNIX, SOCK_STREAM, 0);
    if (fd < 0) return 1;
    struct timeval timeout = {.tv_sec = 20};
    if (setsockopt(fd, SOL_SOCKET, SO_RCVTIMEO, &timeout, sizeof(timeout)) != 0) {
        close(fd);
        return 1;
    }
    struct sockaddr_un address = {.sun_family = AF_UNIX, .sun_path = "/run/ozero-handover/control.sock"};
    if (connect(fd, (struct sockaddr *)&address, sizeof(address)) != 0 ||
        write(fd, command, strlen(command)) != (ssize_t)strlen(command)) {
        close(fd);
        return 1;
    }
    char reply[3];
    ssize_t received = recv(fd, reply, sizeof(reply), MSG_WAITALL);
    close(fd);
    return received == 3 && memcmp(reply, "ok\n", 3) == 0 ? 0 : 1;
}
