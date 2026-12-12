#define _GNU_SOURCE
#include "listener-control.h"
#include <assert.h>
#include <errno.h>
#include <fcntl.h>
#include <netinet/in.h>
#include <pthread.h>
#include <sys/socket.h>
#include <unistd.h>

static int listener(void) {
    int fd = socket(AF_INET, SOCK_STREAM, 0);
    assert(fd >= 0);
    struct sockaddr_in addr = {.sin_family = AF_INET, .sin_addr.s_addr = htonl(INADDR_LOOPBACK)};
    assert(bind(fd, (struct sockaddr *)&addr, sizeof(addr)) == 0);
    assert(listen(fd, 1) == 0);
    return fd;
}

static void *stop_many(void *unused) {
    (void)unused;
    for (int i = 0; i < 1000; i++) ozero_listener_stop();
    return NULL;
}

static void stop_published_socket(void) {
    int pair[2];
    assert(socketpair(AF_UNIX, SOCK_STREAM, 0, pair) == 0);
    assert(ozero_listener_begin());
    assert(ozero_listener_publish(pair[0]) == 0);
    assert(close(pair[0]) == 0);
    char byte;
    assert(recv(pair[1], &byte, 1, MSG_DONTWAIT) == -1);
    assert(errno == EAGAIN || errno == EWOULDBLOCK);
    assert(ozero_listener_stop() == 0);
    assert(recv(pair[1], &byte, 1, MSG_DONTWAIT) == 0);
    ozero_listener_finish();
    assert(ozero_listener_stop() == -1);
    assert(close(pair[1]) == 0);
}

int main(void) {
    stop_published_socket();
    for (int i = 0; i < 100; i++) {
        int before_start = listener();
        assert(ozero_listener_publish(before_start) == -1);
        assert(close(before_start) == 0);

        assert(ozero_listener_begin());
        assert(!ozero_listener_begin());
        assert(ozero_listener_publish(-1) == -1);
        int original = listener();
        assert(ozero_listener_publish(original) == 0);
        assert(ozero_listener_publish(original) == -1);
        assert(close(original) == 0);
        int unrelated = open("/dev/null", O_RDONLY);
        assert(unrelated >= 0);
        if (unrelated != original) {
            assert(dup2(unrelated, original) == original);
            close(unrelated);
            unrelated = original;
        }
        pthread_t stopper;
        assert(pthread_create(&stopper, NULL, stop_many, NULL) == 0);
        ozero_listener_finish();
        assert(pthread_join(stopper, NULL) == 0);
        assert(fcntl(unrelated, F_GETFD) != -1);
        assert(close(unrelated) == 0);
        assert(ozero_listener_stop() == -1);

        assert(ozero_listener_begin());
        assert(ozero_listener_stop() == 0);
        original = listener();
        assert(ozero_listener_publish(original) == -1);
        assert(close(original) == 0);
        ozero_listener_finish();
    }
    return 0;
}
