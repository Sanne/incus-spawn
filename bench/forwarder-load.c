/*
 * Load for isx-vsock-forwarder's copy loop (issue #3113), used by bench/forwarder-copy.sh.
 *
 *   forwarder-load serve <path>                    the forwarder's target: a Unix socket server
 *   forwarder-load upload <path> <bytes>           send <bytes> through, wait for the target's ack
 *   forwarder-load download <path> <bytes>         receive <bytes> the target sends, until EOF
 *   forwarder-load short <path> <count> <parallel> <count> connections of one 64-byte echo each
 *   forwarder-load ready <path>                    exit 0 once the server listens (a connect succeeds), silently
 *
 * Each client prints its wall time in milliseconds on stdout and exits 0 only when every byte
 * arrived. The server serves each connection on its own thread; a connection opens with one
 * request byte ('U', 'D' or 'E') and, for 'U' and 'D', an 8-byte little-endian count.
 */
#define _GNU_SOURCE

#include <errno.h>
#include <pthread.h>
#include <signal.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/socket.h>
#include <sys/un.h>
#include <time.h>
#include <unistd.h>

#define CHUNK 65536
#define ECHO_LEN 64

static int64_t now_ms(void) {
    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return (int64_t)ts.tv_sec * 1000 + ts.tv_nsec / 1000000;
}

static int write_all(int fd, const void *buf, size_t len) {
    const uint8_t *p = buf;
    while (len > 0) {
        ssize_t n = write(fd, p, len);
        if (n < 0 && errno == EINTR) continue;
        if (n <= 0) return -1;
        p += n;
        len -= (size_t)n;
    }
    return 0;
}

static int read_all(int fd, void *buf, size_t len) {
    uint8_t *p = buf;
    while (len > 0) {
        ssize_t n = read(fd, p, len);
        if (n < 0 && errno == EINTR) continue;
        if (n <= 0) return -1;
        p += n;
        len -= (size_t)n;
    }
    return 0;
}

static struct sockaddr_un address(const char *path) {
    struct sockaddr_un a;
    memset(&a, 0, sizeof(a));
    a.sun_family = AF_UNIX;
    if (strlen(path) >= sizeof(a.sun_path)) {
        fprintf(stderr, "forwarder-load: socket path too long: %s\n", path);
        exit(2);
    }
    strcpy(a.sun_path, path);
    return a;
}

static int dial(const char *path) {
    struct sockaddr_un a = address(path);
    int fd = socket(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0);
    if (fd < 0 || connect(fd, (struct sockaddr *)&a, sizeof(a)) != 0) {
        perror("forwarder-load: connect");
        if (fd >= 0) close(fd);
        return -1;
    }
    return fd;
}

static int ready(const char *path) {
    struct sockaddr_un a = address(path);
    int fd = socket(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0);
    int rc = fd >= 0 && connect(fd, (struct sockaddr *)&a, sizeof(a)) == 0 ? 0 : 1;
    if (fd >= 0) close(fd);
    return rc;
}

static int request(int fd, char kind, uint64_t count) {
    uint8_t head[9];
    head[0] = (uint8_t)kind;
    for (int i = 0; i < 8; i++) head[1 + i] = (uint8_t)(count >> (8 * i));
    return write_all(fd, head, kind == 'E' ? 1 : sizeof(head));
}

static void *serve_one(void *arg) {
    int fd = (int)(intptr_t)arg;
    static uint8_t zeros[CHUNK];
    uint8_t buf[CHUNK];
    uint8_t kind;
    if (read_all(fd, &kind, 1) != 0) goto out;
    if (kind == 'E') {
        uint8_t echo[ECHO_LEN];
        if (read_all(fd, echo, sizeof(echo)) == 0) (void)write_all(fd, echo, sizeof(echo));
        goto out;
    }
    uint8_t c[8];
    if (read_all(fd, c, sizeof(c)) != 0) goto out;
    uint64_t count = 0;
    for (int i = 0; i < 8; i++) count |= (uint64_t)c[i] << (8 * i);
    if (kind == 'U') {
        while (count > 0) {
            ssize_t n = read(fd, buf, count < sizeof(buf) ? count : sizeof(buf));
            if (n < 0 && errno == EINTR) continue;
            if (n <= 0) goto out;
            count -= (uint64_t)n;
        }
        (void)write_all(fd, "k", 1);
    } else if (kind == 'D') {
        while (count > 0) {
            size_t len = count < sizeof(zeros) ? count : sizeof(zeros);
            if (write_all(fd, zeros, len) != 0) goto out;
            count -= len;
        }
    }
out:
    close(fd);
    return NULL;
}

static int serve(const char *path) {
    struct sockaddr_un a = address(path);
    unlink(path);
    int lfd = socket(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0);
    if (lfd < 0 || bind(lfd, (struct sockaddr *)&a, sizeof(a)) != 0 || listen(lfd, 1024) != 0) {
        perror("forwarder-load: serve");
        return 2;
    }
    for (;;) {
        int fd = accept4(lfd, NULL, NULL, SOCK_CLOEXEC);
        if (fd < 0) {
            if (errno == EINTR || errno == ECONNABORTED) continue;
            if (errno == EMFILE || errno == ENFILE) {
                /* Wait for descriptors to free up rather than spin on a core the forwarder needs. */
                nanosleep(&(struct timespec){0, 10 * 1000 * 1000}, NULL);
                continue;
            }
            perror("forwarder-load: accept");
            return 2;
        }
        pthread_t t;
        pthread_attr_t attr;
        pthread_attr_init(&attr);
        pthread_attr_setdetachstate(&attr, PTHREAD_CREATE_DETACHED);
        pthread_attr_setstacksize(&attr, 256 * 1024);
        if (pthread_create(&t, &attr, serve_one, (void *)(intptr_t)fd) != 0) close(fd);
        pthread_attr_destroy(&attr);
    }
}

static int upload(const char *path, uint64_t bytes) {
    static uint8_t zeros[CHUNK];
    int fd = dial(path);
    if (fd < 0 || request(fd, 'U', bytes) != 0) return 1;
    uint64_t left = bytes;
    while (left > 0) {
        size_t len = left < sizeof(zeros) ? left : sizeof(zeros);
        if (write_all(fd, zeros, len) != 0) return 1;
        left -= len;
    }
    uint8_t ack;
    int rc = read_all(fd, &ack, 1) == 0 && ack == 'k' ? 0 : 1;
    close(fd);
    return rc;
}

static int download(const char *path, uint64_t bytes) {
    uint8_t buf[CHUNK];
    int fd = dial(path);
    if (fd < 0 || request(fd, 'D', bytes) != 0) return 1;
    uint64_t got = 0;
    for (;;) {
        ssize_t n = read(fd, buf, sizeof(buf));
        if (n < 0 && errno == EINTR) continue;
        if (n < 0) return 1;
        if (n == 0) break;
        got += (uint64_t)n;
    }
    close(fd);
    return got == bytes ? 0 : 1;
}

typedef struct Shorts {
    const char *path;
    long count;
    int failed;
} Shorts;

static void *shorts(void *arg) {
    Shorts *s = arg;
    uint8_t out[ECHO_LEN], in[ECHO_LEN];
    memset(out, 'x', sizeof(out));
    for (long i = 0; i < s->count; i++) {
        int fd = dial(s->path);
        if (fd < 0 || request(fd, 'E', 0) != 0 || write_all(fd, out, sizeof(out)) != 0
                || read_all(fd, in, sizeof(in)) != 0 || memcmp(in, out, sizeof(in)) != 0) {
            s->failed++;
        }
        if (fd >= 0) close(fd);
    }
    return NULL;
}

static int short_connections(const char *path, long count, int parallel) {
    if (parallel < 1 || parallel > 256) return 2;
    pthread_t threads[256];
    Shorts work[256];
    for (int i = 0; i < parallel; i++) {
        work[i] = (Shorts){path, count / parallel + (i < count % parallel ? 1 : 0), 0};
        if (pthread_create(&threads[i], NULL, shorts, &work[i]) != 0) {
            fprintf(stderr, "forwarder-load: cannot start thread %d\n", i);
            exit(1);
        }
    }
    int failed = 0;
    for (int i = 0; i < parallel; i++) {
        pthread_join(threads[i], NULL);
        failed += work[i].failed;
    }
    if (failed) fprintf(stderr, "forwarder-load: %d of %ld short connections failed\n", failed, count);
    return failed ? 1 : 0;
}

int main(int argc, char **argv) {
    signal(SIGPIPE, SIG_IGN);
    if (argc == 3 && strcmp(argv[1], "serve") == 0) return serve(argv[2]);
    if (argc == 3 && strcmp(argv[1], "ready") == 0) return ready(argv[2]);
    int rc;
    int64_t start = now_ms();
    if (argc == 4 && strcmp(argv[1], "upload") == 0) {
        rc = upload(argv[2], strtoull(argv[3], NULL, 10));
    } else if (argc == 4 && strcmp(argv[1], "download") == 0) {
        rc = download(argv[2], strtoull(argv[3], NULL, 10));
    } else if (argc == 5 && strcmp(argv[1], "short") == 0) {
        rc = short_connections(argv[2], atol(argv[3]), atoi(argv[4]));
    } else {
        fprintf(stderr, "usage: forwarder-load serve|ready|upload|download|short <path> ...\n");
        return 2;
    }
    printf("%lld\n", (long long)(now_ms() - start));
    return rc;
}
