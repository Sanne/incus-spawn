/*
 * Single-process epoll vsock-to-Unix-socket forwarder for the incus-spawn VM appliance.
 *
 * Replaces `socat -b 65536 -T 180 VSOCK-LISTEN:<port>,reuseaddr,fork,backlog=128 UNIX-CONNECT:<target>`,
 * eliminating per-connection OS process forks inside the guest while preserving every tunnel
 * invariant:
 *   - First EOF ends both sides, after draining bytes already read from the closing side.
 *   - A write error (EPIPE/ECONNRESET) drops that direction without prematurely killing the
 *     reverse direction, so an error response sent before close still arrives whole.
 *   - Single shared 64 KiB scratch buffer; per-direction pending buffers are allocated only on
 *     EAGAIN backpressure and freed immediately on drain (0 bytes per idle connection).
 *   - Descriptors neither direction watches are removed from epoll so a closed peer whose
 *     unwritten bytes are draining never busy-spins.
 *   - Idle connections are reaped after --idle-timeout seconds (default 180s) via an O(1) LRU
 *     list so epoll_wait sleeps with zero periodic wakeups when idle.
 *   - An optional --status-socket answers `1 + active_connections\n` (matching socat's
 *     listener + children semantics for isx-agent's `socat-count`), queried via `--query <path>`.
 */
#define _GNU_SOURCE

#include <errno.h>
#include <fcntl.h>
#include <limits.h>
#include <poll.h>
#include <signal.h>
#include <stdbool.h>
#include <stddef.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/epoll.h>
#include <sys/resource.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <sys/un.h>
#include <linux/vm_sockets.h>
#include <time.h>
#include <unistd.h>

#define CHUNK_SIZE 65536
#define MAX_CHUNKS_PER_TURN 4
#define MAX_EPOLL_EVENTS 64
#define WATCH_READ  (1u << 0)
#define WATCH_WRITE (1u << 1)

static volatile sig_atomic_t g_stop = 0;

static void on_signal(int sig) {
    (void)sig;
    g_stop = 1;
}

static int64_t monotonic_ms(void) {
    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return (int64_t)ts.tv_sec * 1000 + (int64_t)(ts.tv_nsec / 1000000);
}

static void raise_fd_limit(void) {
    struct rlimit rl;
    if (getrlimit(RLIMIT_NOFILE, &rl) != 0) {
        return;
    }
    if (rl.rlim_cur < rl.rlim_max) {
        rl.rlim_cur = rl.rlim_max;
        (void)setrlimit(RLIMIT_NOFILE, &rl);
    }
}

typedef struct Way {
    uint8_t *pending;
    size_t len;
    size_t off;
    bool taken;
} Way;

static inline bool way_has_pending(const Way *w) {
    return w->off < w->len;
}

static void way_clear(Way *w) {
    free(w->pending);
    w->pending = NULL;
    w->len = 0;
    w->off = 0;
}

typedef struct Conn {
    int peer_fd;
    int target_fd;
    uint8_t peer_watch;
    uint8_t target_watch;
    bool connecting;
    bool closed;
    int64_t last_activity_ms;
    Way peer_to_target;
    Way target_to_peer;
    struct Conn *prev;
    struct Conn *next;
} Conn;

typedef enum EntryKind {
    ENTRY_NONE = 0,
    ENTRY_LISTENER,
    ENTRY_STATUS,
    ENTRY_CONN_PEER,
    ENTRY_CONN_TARGET
} EntryKind;

typedef struct FdEntry {
    EntryKind kind;
    Conn *conn;
} FdEntry;

typedef struct Forwarder {
    int epfd;
    int listen_fd;
    int status_fd;
    const char *status_path;
    const char *listen_unix_path;
    struct stat status_id;      /* the status socket file this process bound */
    struct stat listen_unix_id; /* the --listen-unix socket file this process bound */
    struct sockaddr_un target_addr;
    socklen_t target_addr_len;
    int64_t idle_timeout_ms;

    FdEntry *fd_table;
    size_t fd_cap;

    Conn *lru_head; /* oldest activity */
    Conn *lru_tail; /* most recent activity */
    size_t active_conns;
} Forwarder;

static bool fd_table_ensure(Forwarder *fw, int fd) {
    if (fd < 0) {
        return false;
    }
    size_t need = (size_t)fd + 1;
    if (need <= fw->fd_cap) {
        return true;
    }
    size_t new_cap = fw->fd_cap ? fw->fd_cap : 1024;
    while (new_cap < need) {
        if (new_cap > SIZE_MAX / 2) {
            return false;
        }
        new_cap *= 2;
    }
    FdEntry *grown = realloc(fw->fd_table, new_cap * sizeof(FdEntry));
    if (!grown) {
        return false;
    }
    memset(grown + fw->fd_cap, 0, (new_cap - fw->fd_cap) * sizeof(FdEntry));
    fw->fd_table = grown;
    fw->fd_cap = new_cap;
    return true;
}

static void lru_unlink(Forwarder *fw, Conn *c) {
    if (c->prev) {
        c->prev->next = c->next;
    } else if (fw->lru_head == c) {
        fw->lru_head = c->next;
    }
    if (c->next) {
        c->next->prev = c->prev;
    } else if (fw->lru_tail == c) {
        fw->lru_tail = c->prev;
    }
    c->prev = NULL;
    c->next = NULL;
}

static void lru_push_tail(Forwarder *fw, Conn *c) {
    c->prev = fw->lru_tail;
    c->next = NULL;
    if (fw->lru_tail) {
        fw->lru_tail->next = c;
    } else {
        fw->lru_head = c;
    }
    fw->lru_tail = c;
}

static void lru_touch(Forwarder *fw, Conn *c, int64_t now_ms) {
    c->last_activity_ms = now_ms;
    if (fw->lru_tail != c) {
        lru_unlink(fw, c);
        lru_push_tail(fw, c);
    }
}

static void epoll_update(int epfd, int fd, uint8_t old_watch, uint8_t new_watch) {
    if (old_watch == new_watch) {
        return;
    }
    if (new_watch == 0) {
        (void)epoll_ctl(epfd, EPOLL_CTL_DEL, fd, NULL);
        return;
    }
    struct epoll_event ev;
    memset(&ev, 0, sizeof(ev));
    ev.data.fd = fd;
    if (new_watch & WATCH_READ) {
        ev.events |= EPOLLIN;
    }
    if (new_watch & WATCH_WRITE) {
        ev.events |= EPOLLOUT;
    }
    int op = (old_watch == 0) ? EPOLL_CTL_ADD : EPOLL_CTL_MOD;
    (void)epoll_ctl(epfd, op, fd, &ev);
}

static void sync_watch(Forwarder *fw, Conn *c) {
    uint8_t want_peer = 0;
    uint8_t want_target = 0;
    if (c->connecting) {
        want_target = WATCH_WRITE;
    } else {
        if (!way_has_pending(&c->peer_to_target)) {
            want_peer |= WATCH_READ;
        }
        if (way_has_pending(&c->target_to_peer)) {
            want_peer |= WATCH_WRITE;
        }
        if (!way_has_pending(&c->target_to_peer)) {
            want_target |= WATCH_READ;
        }
        if (way_has_pending(&c->peer_to_target)) {
            want_target |= WATCH_WRITE;
        }
    }
    epoll_update(fw->epfd, c->peer_fd, c->peer_watch, want_peer);
    c->peer_watch = want_peer;
    epoll_update(fw->epfd, c->target_fd, c->target_watch, want_target);
    c->target_watch = want_target;
}

static void close_conn(Forwarder *fw, Conn *c) {
    if (c->closed) {
        return;
    }
    c->closed = true;

    if ((size_t)c->peer_fd < fw->fd_cap) {
        fw->fd_table[c->peer_fd].kind = ENTRY_NONE;
        fw->fd_table[c->peer_fd].conn = NULL;
    }
    if ((size_t)c->target_fd < fw->fd_cap) {
        fw->fd_table[c->target_fd].kind = ENTRY_NONE;
        fw->fd_table[c->target_fd].conn = NULL;
    }

    /*
     * close() alone ends both sockets and takes them out of epoll: this process never forks,
     * dups or passes these descriptors on, and every socket is SOCK_CLOEXEC, so each close
     * drops the last reference to its file description. An EPOLL_CTL_DEL or a shutdown()
     * first would be two more system calls per socket that change nothing the peer sees.
     */
    close(c->target_fd);
    close(c->peer_fd);

    way_clear(&c->peer_to_target);
    way_clear(&c->target_to_peer);
    lru_unlink(fw, c);
    fw->active_conns--;
    free(c);
}

static bool flush_pending(Way *w, int to_fd, bool *had_activity) {
    while (w->off < w->len) {
        ssize_t n = send(to_fd, w->pending + w->off, w->len - w->off, MSG_NOSIGNAL | MSG_DONTWAIT);
        if (n > 0) {
            w->off += (size_t)n;
            *had_activity = true;
            continue;
        }
        if (n < 0 && errno == EINTR) {
            continue;
        }
        if (n < 0 && (errno == EAGAIN || errno == EWOULDBLOCK)) {
            return true;
        }
        /* Write refused (EPIPE/ECONNRESET): drop this direction but keep reverse alive. */
        w->taken = false;
        way_clear(w);
        return true;
    }
    way_clear(w);
    return true;
}

static bool pump_read(Way *w, int from_fd, int to_fd, uint8_t *scratch, bool *had_activity) {
    for (int iter = 0; iter < MAX_CHUNKS_PER_TURN; iter++) {
        ssize_t n = recv(from_fd, scratch, CHUNK_SIZE, MSG_DONTWAIT);
        if (n < 0) {
            if (errno == EINTR) {
                iter--;
                continue;
            }
            if (errno == EAGAIN || errno == EWOULDBLOCK) {
                return true;
            }
            return false;
        }
        if (n == 0) {
            return false;
        }
        *had_activity = true;
        if (!w->taken) {
            if (n < CHUNK_SIZE) {
                return true;
            }
            continue;
        }
        size_t off = 0;
        while (off < (size_t)n) {
            ssize_t written = send(to_fd, scratch + off, (size_t)n - off, MSG_NOSIGNAL | MSG_DONTWAIT);
            if (written > 0) {
                off += (size_t)written;
                continue;
            }
            if (written < 0 && errno == EINTR) {
                continue;
            }
            if (written < 0 && (errno == EAGAIN || errno == EWOULDBLOCK)) {
                size_t rem = (size_t)n - off;
                uint8_t *buf = malloc(rem);
                if (!buf) {
                    return false;
                }
                memcpy(buf, scratch + off, rem);
                w->pending = buf;
                w->len = rem;
                w->off = 0;
                return true;
            }
            /* Write refused: discard remainder and subsequent reads in this direction. */
            w->taken = false;
            break;
        }
        if (n < CHUNK_SIZE) {
            return true;
        }
    }
    return true;
}

static void handle_conn_event(Forwarder *fw, Conn *c, int fd, uint32_t events,
                              uint8_t *scratch, int64_t now_ms) {
    if (c->closed) {
        return;
    }
    if (c->connecting) {
        if (fd != c->target_fd) {
            return;
        }
        int err = 0;
        socklen_t errlen = sizeof(err);
        if (getsockopt(c->target_fd, SOL_SOCKET, SO_ERROR, &err, &errlen) != 0 || err != 0) {
            close_conn(fw, c);
            return;
        }
        c->connecting = false;
        lru_touch(fw, c, now_ms);
        sync_watch(fw, c);
        return;
    }

    bool is_peer = (fd == c->peer_fd);
    bool hup_or_err = (events & (EPOLLHUP | EPOLLERR)) != 0;
    bool readable = (events & EPOLLIN) != 0 || hup_or_err;
    bool writable = (events & EPOLLOUT) != 0 || hup_or_err;
    bool activity = false;

    if (writable) {
        /*
         * Once a pending buffer drains, read its source at once: waiting for epoll to report
         * the source readable again costs an epoll_ctl to re-arm it and a whole epoll_wait
         * round for each chunk that hits backpressure. pump_read reads at most
         * MAX_CHUNKS_PER_TURN chunks and stops at the next backpressure, as from an event.
         */
        Way *drained = NULL;
        int from_fd = -1;
        int to_fd = -1;
        if (is_peer && way_has_pending(&c->target_to_peer)) {
            flush_pending(&c->target_to_peer, c->peer_fd, &activity);
            drained = &c->target_to_peer;
            from_fd = c->target_fd;
            to_fd = c->peer_fd;
        } else if (!is_peer && way_has_pending(&c->peer_to_target)) {
            flush_pending(&c->peer_to_target, c->target_fd, &activity);
            drained = &c->peer_to_target;
            from_fd = c->peer_fd;
            to_fd = c->target_fd;
        }
        if (drained && drained->taken && !way_has_pending(drained) &&
                !pump_read(drained, from_fd, to_fd, scratch, &activity)) {
            close_conn(fw, c);
            return;
        }
    }
    if (readable) {
        if (is_peer && !way_has_pending(&c->peer_to_target)) {
            if (!pump_read(&c->peer_to_target, c->peer_fd, c->target_fd, scratch, &activity)) {
                close_conn(fw, c);
                return;
            }
        } else if (!is_peer && !way_has_pending(&c->target_to_peer)) {
            if (!pump_read(&c->target_to_peer, c->target_fd, c->peer_fd, scratch, &activity)) {
                close_conn(fw, c);
                return;
            }
        }
    }
    if (activity) {
        lru_touch(fw, c, now_ms);
    }
    sync_watch(fw, c);
}

static bool accept_all(Forwarder *fw, int64_t now_ms) {
    bool resource_exhausted = false;
    while (true) {
        int peer_fd = accept4(fw->listen_fd, NULL, NULL, SOCK_NONBLOCK | SOCK_CLOEXEC);
        if (peer_fd < 0) {
            if (errno == EINTR) {
                continue;
            }
            if (errno == EAGAIN || errno == EWOULDBLOCK || errno == ECONNABORTED) {
                break;
            }
            /* Out of descriptors or memory, or any other error that would leave the
             * level-triggered listener ready: back off rather than spin on it. */
            resource_exhausted = true;
            break;
        }

        int target_fd = socket(AF_UNIX, SOCK_STREAM | SOCK_NONBLOCK | SOCK_CLOEXEC, 0);
        if (target_fd < 0) {
            close(peer_fd);
            if (errno == EMFILE || errno == ENFILE || errno == ENOMEM) {
                resource_exhausted = true;
                break;
            }
            continue;
        }

        int rc;
        do {
            rc = connect(target_fd, (const struct sockaddr *)&fw->target_addr, fw->target_addr_len);
        } while (rc < 0 && errno == EINTR);

        /*
         * On Linux a non-blocking AF_UNIX connect never returns EINPROGRESS: it completes at once
         * or fails, and fails with EAGAIN when the target's accept queue is full. The connecting
         * path below is kept for a kernel that does return it. EAGAIN drops this client where
         * socat's blocking connect waited. incusd's queue is the kernel's somaxconn, far above
         * the guest connections the launcher's relay lets in at once (GuestRoom), so a full queue
         * means incusd has stopped accepting. Waiting would hold the client on a wedged API,
         * while dropping it fails the request at once.
         */
        bool connecting = false;
        if (rc < 0) {
            if (errno == EINPROGRESS) {
                connecting = true;
            } else {
                close(target_fd);
                close(peer_fd);
                continue;
            }
        }

        Conn *c = calloc(1, sizeof(Conn));
        if (!c || !fd_table_ensure(fw, peer_fd) || !fd_table_ensure(fw, target_fd)) {
            free(c);
            close(target_fd);
            close(peer_fd);
            resource_exhausted = true;
            break;
        }

        c->peer_fd = peer_fd;
        c->target_fd = target_fd;
        c->connecting = connecting;
        c->last_activity_ms = now_ms;
        c->peer_to_target.taken = true;
        c->target_to_peer.taken = true;

        fw->fd_table[peer_fd].kind = ENTRY_CONN_PEER;
        fw->fd_table[peer_fd].conn = c;
        fw->fd_table[target_fd].kind = ENTRY_CONN_TARGET;
        fw->fd_table[target_fd].conn = c;

        lru_push_tail(fw, c);
        fw->active_conns++;
        sync_watch(fw, c);
    }
    return resource_exhausted;
}

/* Returns true when accepting failed for a reason other than an empty queue, so the caller
 * disarms the level-triggered listener for a while instead of spinning on it. */
static bool handle_status_accepts(Forwarder *fw) {
    while (true) {
        int cfd = accept4(fw->status_fd, NULL, NULL, SOCK_NONBLOCK | SOCK_CLOEXEC);
        if (cfd < 0) {
            if (errno == EINTR) {
                continue;
            }
            return !(errno == EAGAIN || errno == EWOULDBLOCK || errno == ECONNABORTED);
        }
        /* Report 1 (listener) + active connections, matching socat's `pgrep -f | wc -l`. */
        char buf[32];
        int len = snprintf(buf, sizeof(buf), "%zu\n", 1 + fw->active_conns);
        if (len > 0) {
            (void)send(cfd, buf, (size_t)len, MSG_NOSIGNAL | MSG_DONTWAIT);
        }
        close(cfd);
    }
    return false;
}

static void reap_idle(Forwarder *fw, int64_t now_ms) {
    if (fw->idle_timeout_ms <= 0) {
        return;
    }
    while (fw->lru_head && (now_ms - fw->lru_head->last_activity_ms) >= fw->idle_timeout_ms) {
        close_conn(fw, fw->lru_head);
    }
}

/*
 * Remove a socket file only while it is still the one this process bound. A restarted forwarder
 * binds the same path before the old one has finished exiting; the old one's cleanup must not
 * delete the new one's socket, or `socat-count` would read 0 for a healthy forwarder.
 */
static void unlink_if_own(const char *path, const struct stat *bound) {
    struct stat now;
    if (path && lstat(path, &now) == 0 && now.st_dev == bound->st_dev && now.st_ino == bound->st_ino) {
        (void)unlink(path);
    }
}

static int listen_unix(const char *path, int backlog, mode_t mode) {
    struct sockaddr_un addr;
    memset(&addr, 0, sizeof(addr));
    addr.sun_family = AF_UNIX;
    size_t len = strlen(path);
    if (len == 0 || len >= sizeof(addr.sun_path)) {
        fprintf(stderr, "isx-vsock-forwarder: invalid unix socket path '%s'\n", path);
        return -1;
    }
    memcpy(addr.sun_path, path, len);

    struct stat st;
    if (lstat(path, &st) == 0) {
        if (!S_ISSOCK(st.st_mode)) {
            fprintf(stderr, "isx-vsock-forwarder: '%s' exists and is not a socket\n", path);
            return -1;
        }
        (void)unlink(path);
    }

    int fd = socket(AF_UNIX, SOCK_STREAM | SOCK_NONBLOCK | SOCK_CLOEXEC, 0);
    if (fd < 0) {
        perror("isx-vsock-forwarder: socket(AF_UNIX)");
        return -1;
    }
    socklen_t addr_len = (socklen_t)(offsetof(struct sockaddr_un, sun_path) + len + 1);
    if (bind(fd, (const struct sockaddr *)&addr, addr_len) != 0) {
        perror("isx-vsock-forwarder: bind(AF_UNIX)");
        close(fd);
        return -1;
    }
    if (chmod(path, mode) != 0) {
        perror("isx-vsock-forwarder: chmod");
        close(fd);
        (void)unlink(path);
        return -1;
    }
    if (listen(fd, backlog) != 0) {
        perror("isx-vsock-forwarder: listen(AF_UNIX)");
        close(fd);
        (void)unlink(path);
        return -1;
    }
    return fd;
}

static int listen_vsock(uint32_t port, int backlog) {
    int fd = socket(AF_VSOCK, SOCK_STREAM | SOCK_NONBLOCK | SOCK_CLOEXEC, 0);
    if (fd < 0) {
        perror("isx-vsock-forwarder: socket(AF_VSOCK)");
        return -1;
    }
    int one = 1;
    (void)setsockopt(fd, SOL_SOCKET, SO_REUSEADDR, &one, sizeof(one));

    struct sockaddr_vm addr;
    memset(&addr, 0, sizeof(addr));
    addr.svm_family = AF_VSOCK;
    addr.svm_cid = VMADDR_CID_ANY;
    addr.svm_port = port;
    if (bind(fd, (const struct sockaddr *)&addr, sizeof(addr)) != 0) {
        perror("isx-vsock-forwarder: bind(AF_VSOCK)");
        close(fd);
        return -1;
    }
    if (listen(fd, backlog) != 0) {
        perror("isx-vsock-forwarder: listen(AF_VSOCK)");
        close(fd);
        return -1;
    }
    return fd;
}

static int query_status(const char *path) {
    struct sockaddr_un addr;
    memset(&addr, 0, sizeof(addr));
    addr.sun_family = AF_UNIX;
    size_t len = strlen(path);
    if (len == 0 || len >= sizeof(addr.sun_path)) {
        puts("0");
        return 0;
    }
    memcpy(addr.sun_path, path, len);
    socklen_t addr_len = (socklen_t)(offsetof(struct sockaddr_un, sun_path) + len + 1);

    int fd = socket(AF_UNIX, SOCK_STREAM | SOCK_NONBLOCK | SOCK_CLOEXEC, 0);
    if (fd < 0) {
        puts("0");
        return 0;
    }
    int rc;
    do {
        rc = connect(fd, (const struct sockaddr *)&addr, addr_len);
    } while (rc < 0 && errno == EINTR);
    if (rc < 0 && errno != EINPROGRESS) {
        close(fd);
        puts("0");
        return 0;
    }

    int64_t deadline = monotonic_ms() + 1000;
    char buf[64];
    size_t got = 0;
    while (got < sizeof(buf) - 1) {
        int64_t left = deadline - monotonic_ms();
        if (left <= 0) {
            break;
        }
        struct pollfd pfd = { .fd = fd, .events = POLLIN, .revents = 0 };
        int pr = poll(&pfd, 1, (int)(left > INT_MAX ? INT_MAX : left));
        if (pr < 0 && errno == EINTR) {
            continue;
        }
        if (pr <= 0) {
            break;
        }
        ssize_t n = recv(fd, buf + got, sizeof(buf) - 1 - got, MSG_DONTWAIT);
        if (n < 0 && (errno == EINTR || errno == EAGAIN || errno == EWOULDBLOCK)) {
            continue;
        }
        if (n <= 0) {
            break;
        }
        got += (size_t)n;
        if (memchr(buf, '\n', got) != NULL) {
            break;
        }
    }
    close(fd);

    if (got == 0) {
        puts("0");
        return 0;
    }
    buf[got] = '\0';
    char *nl = strchr(buf, '\n');
    if (nl) {
        *nl = '\0';
    }
    char *end = NULL;
    unsigned long val = strtoul(buf, &end, 10);
    if (end == buf || *end != '\0') {
        puts("0");
        return 0;
    }
    printf("%lu\n", val);
    return 0;
}

static bool parse_u32(const char *s, uint32_t *out) {
    if (!s || *s == '\0' || *s == '-') {
        return false;
    }
    errno = 0;
    char *end = NULL;
    unsigned long v = strtoul(s, &end, 10);
    if (errno != 0 || end == s || *end != '\0' || v > UINT32_MAX) {
        return false;
    }
    *out = (uint32_t)v;
    return true;
}

static void usage(void) {
    fprintf(stderr,
            "usage:\n"
            "  isx-vsock-forwarder (--vsock <port> | --listen-unix <path>) --target <unix-socket>\n"
            "                      [--idle-timeout <sec>] [--backlog <n>] [--status-socket <path>]\n"
            "  isx-vsock-forwarder --query <status-socket>\n");
}

int main(int argc, char **argv) {
    signal(SIGPIPE, SIG_IGN);

    bool have_vsock = false;
    uint32_t vsock_port = 0;
    const char *listen_unix_path = NULL;
    const char *target_path = NULL;
    const char *status_path = NULL;
    const char *query_path = NULL;
    uint32_t idle_timeout_sec = 180;
    uint32_t backlog = 256;

    for (int i = 1; i < argc; i++) {
        if (strcmp(argv[i], "--query") == 0 && i + 1 < argc) {
            query_path = argv[++i];
        } else if (strcmp(argv[i], "--vsock") == 0 && i + 1 < argc) {
            if (!parse_u32(argv[++i], &vsock_port) || vsock_port == 0) {
                usage();
                return 64;
            }
            have_vsock = true;
        } else if (strcmp(argv[i], "--listen-unix") == 0 && i + 1 < argc) {
            listen_unix_path = argv[++i];
        } else if (strcmp(argv[i], "--target") == 0 && i + 1 < argc) {
            target_path = argv[++i];
        } else if (strcmp(argv[i], "--status-socket") == 0 && i + 1 < argc) {
            status_path = argv[++i];
        } else if (strcmp(argv[i], "--idle-timeout") == 0 && i + 1 < argc) {
            if (!parse_u32(argv[++i], &idle_timeout_sec)) {
                usage();
                return 64;
            }
        } else if (strcmp(argv[i], "--backlog") == 0 && i + 1 < argc) {
            if (!parse_u32(argv[++i], &backlog) || backlog == 0 || backlog > INT_MAX) {
                usage();
                return 64;
            }
        } else {
            usage();
            return 64;
        }
    }

    if (query_path) {
        return query_status(query_path);
    }
    if ((have_vsock == (listen_unix_path != NULL)) || !target_path) {
        usage();
        return 64;
    }

    size_t target_len = strlen(target_path);
    if (target_len == 0 || target_len >= sizeof(((struct sockaddr_un *)0)->sun_path)) {
        fprintf(stderr, "isx-vsock-forwarder: invalid target unix socket path '%s'\n", target_path);
        return 64;
    }

    raise_fd_limit();

    struct sigaction sa;
    memset(&sa, 0, sizeof(sa));
    sa.sa_handler = on_signal;
    sigaction(SIGTERM, &sa, NULL);
    sigaction(SIGINT, &sa, NULL);
    /*
     * Keep SIGTERM and SIGINT blocked except inside epoll_pwait, so one that arrives between the
     * g_stop check and the wait interrupts the wait instead of being handled before it, which
     * would leave an idle forwarder (no timeout) sleeping forever.
     */
    sigset_t stop_signals, wait_mask;
    sigemptyset(&stop_signals);
    sigaddset(&stop_signals, SIGTERM);
    sigaddset(&stop_signals, SIGINT);
    sigprocmask(SIG_BLOCK, &stop_signals, &wait_mask);
    sigdelset(&wait_mask, SIGTERM);
    sigdelset(&wait_mask, SIGINT);

    Forwarder fw;
    memset(&fw, 0, sizeof(fw));
    fw.epfd = -1;
    fw.listen_fd = -1;
    fw.status_fd = -1;
    fw.status_path = status_path;
    fw.listen_unix_path = listen_unix_path;
    fw.idle_timeout_ms = (int64_t)idle_timeout_sec * 1000;
    fw.target_addr.sun_family = AF_UNIX;
    memcpy(fw.target_addr.sun_path, target_path, target_len);
    fw.target_addr_len = (socklen_t)(offsetof(struct sockaddr_un, sun_path) + target_len + 1);

    fw.epfd = epoll_create1(EPOLL_CLOEXEC);
    if (fw.epfd < 0) {
        perror("isx-vsock-forwarder: epoll_create1");
        return 1;
    }

    if (have_vsock) {
        fw.listen_fd = listen_vsock(vsock_port, (int)backlog);
    } else {
        fw.listen_fd = listen_unix(listen_unix_path, (int)backlog, 0600);
        if (fw.listen_fd >= 0 && lstat(listen_unix_path, &fw.listen_unix_id) != 0) {
            perror("isx-vsock-forwarder: lstat(listen socket)");
            close(fw.listen_fd);
            fw.listen_fd = -1;
        }
    }
    if (fw.listen_fd < 0) {
        close(fw.epfd);
        return 1;
    }

    if (status_path) {
        fw.status_fd = listen_unix(status_path, 16, 0600);
        if (fw.status_fd >= 0 && lstat(status_path, &fw.status_id) != 0) {
            perror("isx-vsock-forwarder: lstat(status socket)");
            close(fw.status_fd);
            fw.status_fd = -1;
        }
        if (fw.status_fd < 0) {
            close(fw.listen_fd);
            close(fw.epfd);
            return 1;
        }
    }

    if (!fd_table_ensure(&fw, fw.listen_fd) ||
        (fw.status_fd >= 0 && !fd_table_ensure(&fw, fw.status_fd))) {
        fprintf(stderr, "isx-vsock-forwarder: out of memory\n");
        if (fw.status_fd >= 0) {
            close(fw.status_fd);
            unlink_if_own(status_path, &fw.status_id);
        }
        close(fw.listen_fd);
        close(fw.epfd);
        free(fw.fd_table);
        return 1;
    }

    fw.fd_table[fw.listen_fd].kind = ENTRY_LISTENER;
    epoll_update(fw.epfd, fw.listen_fd, 0, WATCH_READ);
    if (fw.status_fd >= 0) {
        fw.fd_table[fw.status_fd].kind = ENTRY_STATUS;
        epoll_update(fw.epfd, fw.status_fd, 0, WATCH_READ);
    }

    uint8_t *scratch = malloc(CHUNK_SIZE);
    if (!scratch) {
        fprintf(stderr, "isx-vsock-forwarder: out of memory\n");
        goto cleanup;
    }

    struct epoll_event events[MAX_EPOLL_EVENTS];
    bool backoff_accept = false;
    int64_t backoff_until_ms = 0;

    while (!g_stop) {
        int64_t now_ms = monotonic_ms();
        reap_idle(&fw, now_ms);

        int timeout_ms = -1;
        if (fw.idle_timeout_ms > 0 && fw.lru_head) {
            int64_t expires_in = (fw.lru_head->last_activity_ms + fw.idle_timeout_ms) - now_ms;
            if (expires_in < 1) {
                expires_in = 1;
            }
            timeout_ms = (expires_in > INT_MAX) ? INT_MAX : (int)expires_in;
        }
        if (backoff_accept) {
            int64_t left = backoff_until_ms - now_ms;
            if (left <= 0) {
                backoff_accept = false;
                epoll_update(fw.epfd, fw.listen_fd, 0, WATCH_READ);
                if (fw.status_fd >= 0) {
                    epoll_update(fw.epfd, fw.status_fd, 0, WATCH_READ);
                }
            } else if (timeout_ms < 0 || left < timeout_ms) {
                timeout_ms = (int)left;
            }
        }

        int n = epoll_pwait(fw.epfd, events, MAX_EPOLL_EVENTS, timeout_ms, &wait_mask);
        if (n < 0) {
            if (errno == EINTR) {
                continue;
            }
            perror("isx-vsock-forwarder: epoll_wait");
            break;
        }

        now_ms = monotonic_ms();
        bool listener_ready = false;
        bool status_ready = false;

        /* Process existing connection events first so accept4 cannot reuse a closed fd in-batch. */
        for (int i = 0; i < n; i++) {
            int fd = events[i].data.fd;
            if (fd < 0 || (size_t)fd >= fw.fd_cap) {
                continue;
            }
            FdEntry ent = fw.fd_table[fd];
            switch (ent.kind) {
            case ENTRY_LISTENER:
                listener_ready = true;
                break;
            case ENTRY_STATUS:
                status_ready = true;
                break;
            case ENTRY_CONN_PEER:
            case ENTRY_CONN_TARGET:
                handle_conn_event(&fw, ent.conn, fd, events[i].events, scratch, now_ms);
                break;
            case ENTRY_NONE:
                break;
            }
        }

        bool exhausted = false;
        if (listener_ready && !backoff_accept) {
            exhausted = accept_all(&fw, now_ms);
        }
        if (status_ready && !backoff_accept && handle_status_accepts(&fw)) {
            exhausted = true;
        }
        if (exhausted) {
            /* Out of descriptors or memory: disarm both listeners briefly so we do not busy-spin. */
            epoll_update(fw.epfd, fw.listen_fd, WATCH_READ, 0);
            if (fw.status_fd >= 0) {
                epoll_update(fw.epfd, fw.status_fd, WATCH_READ, 0);
            }
            backoff_accept = true;
            backoff_until_ms = now_ms + 100;
        }
    }

cleanup:
    while (fw.lru_head) {
        close_conn(&fw, fw.lru_head);
    }
    free(scratch);
    if (fw.status_fd >= 0) {
        close(fw.status_fd);
        unlink_if_own(fw.status_path, &fw.status_id);
    }
    if (fw.listen_fd >= 0) {
        close(fw.listen_fd);
        if (fw.listen_unix_path) {
            unlink_if_own(fw.listen_unix_path, &fw.listen_unix_id);
        }
    }
    if (fw.epfd >= 0) {
        close(fw.epfd);
    }
    free(fw.fd_table);
    return 0;
}
