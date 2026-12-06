#include "isx_epoll.h"

#include <stddef.h>
#include <sys/epoll.h>
#include <sys/eventfd.h>

const int32_t ISX_EPOLL_CTL_ADD = EPOLL_CTL_ADD;
const int32_t ISX_EPOLL_CTL_MOD = EPOLL_CTL_MOD;
const int32_t ISX_EPOLL_CTL_DEL = EPOLL_CTL_DEL;
const uint32_t ISX_EPOLLIN = EPOLLIN;
const uint32_t ISX_EPOLLOUT = EPOLLOUT;
const uint32_t ISX_EPOLLRDHUP = EPOLLRDHUP;
const uint32_t ISX_EPOLLHUP = EPOLLHUP;
const uint32_t ISX_EPOLLERR = EPOLLERR;

int32_t isx_epoll_create(void) {
    return epoll_create1(EPOLL_CLOEXEC);
}

int32_t isx_eventfd_create(void) {
    return eventfd(0, EFD_NONBLOCK | EFD_CLOEXEC);
}

int32_t isx_epoll_ctl(int32_t epfd, int32_t op, int32_t fd, uint32_t events) {
    if (op == EPOLL_CTL_DEL) {
        return epoll_ctl(epfd, op, fd, NULL);
    }
    struct epoll_event ev;
    ev.events = events;
    ev.data.fd = fd;
    return epoll_ctl(epfd, op, fd, &ev);
}

int32_t isx_epoll_wait(int32_t epfd, isx_epoll_event_t *out, int32_t max_events, int32_t timeout_ms) {
    struct epoll_event raw[64];
    int32_t limit = max_events < 64 ? max_events : 64;
    int32_t n = epoll_wait(epfd, raw, limit, timeout_ms);
    if (n <= 0) {
        return n;
    }
    for (int32_t i = 0; i < n; i++) {
        out[i].fd = raw[i].data.fd;
        out[i].events = raw[i].events;
    }
    return n;
}
