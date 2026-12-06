#ifndef ISX_EPOLL_H
#define ISX_EPOLL_H

#include <stdint.h>

typedef struct {
    int32_t fd;
    uint32_t events;
} isx_epoll_event_t;

int32_t isx_epoll_create(void);
int32_t isx_eventfd_create(void);
int32_t isx_epoll_ctl(int32_t epfd, int32_t op, int32_t fd, uint32_t events);
int32_t isx_epoll_wait(int32_t epfd, isx_epoll_event_t *out, int32_t max_events, int32_t timeout_ms);

extern const int32_t ISX_EPOLL_CTL_ADD;
extern const int32_t ISX_EPOLL_CTL_MOD;
extern const int32_t ISX_EPOLL_CTL_DEL;
extern const uint32_t ISX_EPOLLIN;
extern const uint32_t ISX_EPOLLOUT;
extern const uint32_t ISX_EPOLLRDHUP;
extern const uint32_t ISX_EPOLLHUP;
extern const uint32_t ISX_EPOLLERR;

#endif
