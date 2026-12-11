#ifndef OZERO_TEST_BYEDPI_ERROR_H
#define OZERO_TEST_BYEDPI_ERROR_H

#include <netinet/in.h>

struct params {
    int await_int;
    int ipv6;
    int resolve;
    int udp;
    int max_open;
    int bfsize;
    union {
        struct sockaddr_in in;
        struct sockaddr_in6 in6;
    } baddr;
    union {
        struct sockaddr_in in;
        struct sockaddr_in6 in6;
    } laddr;
    int debug;
};

extern struct params params;

#endif
