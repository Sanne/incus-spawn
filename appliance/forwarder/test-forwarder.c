/*
 * Unit test suite for appliance/forwarder/isx-vsock-forwarder.c.
 *
 * Drives the compiled isx-vsock-forwarder binary in `--listen-unix` mode against real AF_UNIX
 * sockets (so no AF_VSOCK or VM is required) and verifies every tunnel invariant:
 *   1. Bidirectional transfer and status-socket connection count (`1 + active`).
 *   2. First-EOF propagation in both directions.
 *   3. Draining a 1 MiB reply sent immediately before close.
 *   4. Full-duplex 1 MiB concurrent transfer under backpressure.
 *   5. No busy-spin CPU while waiting for a slow reader after the sender closed.
 *   6. 100 rounds of a target replying and closing while the peer continuously writes (no SIGPIPE).
 *   6b. A target that refuses writes (SHUT_RD) still gets its later answer to the peer.
 *   6c. A reader taking 4 KiB at a time gets 16 MiB whole in each direction, then EOF, no fd leak.
 *   7. 64-connection burst with zero leaked descriptors in /proc/<pid>/fd.
 *   8. Idle-timeout reaping (--idle-timeout 2) and activity-based timer reset.
 *   9. Clean SIGTERM shutdown and --query returning 0 when stopped.
 */
#define _GNU_SOURCE

#include <dirent.h>
#include <errno.h>
#include <fcntl.h>
#include <poll.h>
#include <pthread.h>
#include <signal.h>
#include <stdbool.h>
#include <stddef.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/prctl.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <sys/un.h>
#include <sys/wait.h>
#include <time.h>
#include <unistd.h>

static const char *g_bin = NULL;

#define FAIL(msg, ...) do { \
    fprintf(stderr, "FAIL (%s:%d): " msg "\n", __FILE__, __LINE__, ##__VA_ARGS__); \
    exit(1); \
} while (0)

#define CHECK(cond, msg, ...) do { \
    if (!(cond)) { FAIL(msg, ##__VA_ARGS__); } \
} while (0)

static int64_t now_ms(void) {
    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return (int64_t)ts.tv_sec * 1000 + (int64_t)(ts.tv_nsec / 1000000);
}

static int listen_unix_path(const char *path) {
    struct sockaddr_un addr;
    memset(&addr, 0, sizeof(addr));
    addr.sun_family = AF_UNIX;
    size_t len = strlen(path);
    CHECK(len < sizeof(addr.sun_path), "path too long: %s", path);
    memcpy(addr.sun_path, path, len);
    unlink(path);
    int fd = socket(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0);
    CHECK(fd >= 0, "socket: %s", strerror(errno));
    CHECK(bind(fd, (struct sockaddr *)&addr, sizeof(addr)) == 0, "bind %s: %s", path, strerror(errno));
    CHECK(listen(fd, 128) == 0, "listen %s: %s", path, strerror(errno));
    return fd;
}

static int connect_unix_path(const char *path) {
    struct sockaddr_un addr;
    memset(&addr, 0, sizeof(addr));
    addr.sun_family = AF_UNIX;
    size_t len = strlen(path);
    CHECK(len < sizeof(addr.sun_path), "path too long: %s", path);
    memcpy(addr.sun_path, path, len);
    int fd = socket(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0);
    CHECK(fd >= 0, "socket: %s", strerror(errno));
    int rc;
    do {
        rc = connect(fd, (struct sockaddr *)&addr, sizeof(addr));
    } while (rc < 0 && errno == EINTR);
    if (rc < 0) {
        close(fd);
        return -1;
    }
    return fd;
}

static bool write_all(int fd, const uint8_t *buf, size_t len) {
    size_t off = 0;
    while (off < len) {
        ssize_t n = send(fd, buf + off, len - off, MSG_NOSIGNAL);
        if (n < 0 && errno == EINTR) continue;
        if (n <= 0) return false;
        off += (size_t)n;
    }
    return true;
}

static ssize_t read_some(int fd, uint8_t *buf, size_t cap, int timeout_ms) {
    struct pollfd pfd = { .fd = fd, .events = POLLIN, .revents = 0 };
    int r;
    do {
        r = poll(&pfd, 1, timeout_ms);
    } while (r < 0 && errno == EINTR);
    if (r <= 0) return -1;
    ssize_t n;
    do {
        n = recv(fd, buf, cap, 0);
    } while (n < 0 && errno == EINTR);
    return n;
}

static size_t read_exact(int fd, uint8_t *buf, size_t want, int timeout_ms) {
    size_t got = 0;
    int64_t deadline = now_ms() + timeout_ms;
    while (got < want) {
        int64_t left = deadline - now_ms();
        if (left <= 0) break;
        ssize_t n = read_some(fd, buf + got, want - got, (int)left);
        if (n <= 0) break;
        got += (size_t)n;
    }
    return got;
}

static bool sees_eof(int fd, int timeout_ms) {
    uint8_t b[16];
    ssize_t n = read_some(fd, b, sizeof(b), timeout_ms);
    return n == 0;
}

static int accept_timed(int lfd, int timeout_ms) {
    struct pollfd pfd = { .fd = lfd, .events = POLLIN, .revents = 0 };
    int r;
    do {
        r = poll(&pfd, 1, timeout_ms);
    } while (r < 0 && errno == EINTR);
    if (r <= 0) return -1;
    int fd;
    do {
        fd = accept4(lfd, NULL, NULL, SOCK_CLOEXEC);
    } while (fd < 0 && errno == EINTR);
    return fd;
}

static int query_count(const char *status_sock) {
    int pipefd[2];
    CHECK(pipe2(pipefd, O_CLOEXEC) == 0, "pipe2");
    pid_t pid = fork();
    CHECK(pid >= 0, "fork");
    if (pid == 0) {
        dup2(pipefd[1], STDOUT_FILENO);
        close(pipefd[0]);
        close(pipefd[1]);
        execl(g_bin, g_bin, "--query", status_sock, (char *)NULL);
        _exit(127);
    }
    close(pipefd[1]);
    char buf[64];
    ssize_t n = read(pipefd[0], buf, sizeof(buf) - 1);
    close(pipefd[0]);
    int status = 0;
    waitpid(pid, &status, 0);
    CHECK(WIFEXITED(status) && WEXITSTATUS(status) == 0, "--query exited abnormally");
    CHECK(n > 0, "--query returned empty output");
    buf[n] = '\0';
    return atoi(buf);
}

static bool wait_for_count(const char *status_sock, int expected, int timeout_ms) {
    int64_t deadline = now_ms() + timeout_ms;
    while (now_ms() < deadline) {
        if (query_count(status_sock) == expected) return true;
        usleep(10000);
    }
    return query_count(status_sock) == expected;
}

static int count_proc_fds(pid_t pid) {
    char path[64];
    snprintf(path, sizeof(path), "/proc/%d/fd", (int)pid);
    DIR *d = opendir(path);
    if (!d) return -1;
    int count = 0;
    struct dirent *ent;
    while ((ent = readdir(d)) != NULL) {
        if (ent->d_name[0] != '.') count++;
    }
    closedir(d);
    return count;
}

/* A status query returns once the forwarder has sent its answer, before it closes its end of
 * that connection, so a count read right after a query can hold one extra fd. The baseline is
 * read once the count has stayed the same for several polls, and is the lowest count seen, since
 * that connection only ever adds one. */
static int settled_proc_fds(pid_t pid) {
    int64_t deadline = now_ms() + 2000;
    int last = count_proc_fds(pid);
    int lowest = last;
    int same = 0;
    while (same < 5 && now_ms() < deadline) {
        usleep(10000);
        int n = count_proc_fds(pid);
        same = (n == last) ? same + 1 : 0;
        last = n;
        if (n < lowest) lowest = n;
    }
    return lowest;
}

/* Waits for the count to come back to the baseline or below: the status connection of the last
 * query may still be open, but a leaked fd keeps it above for good. */
static int wait_for_fds_at_most(pid_t pid, int limit, int timeout_ms) {
    int64_t deadline = now_ms() + timeout_ms;
    int n = count_proc_fds(pid);
    while (n > limit && now_ms() < deadline) {
        usleep(10000);
        n = count_proc_fds(pid);
    }
    return n;
}

static double proc_cpu_seconds(pid_t pid) {
    char path[64];
    snprintf(path, sizeof(path), "/proc/%d/stat", (int)pid);
    FILE *f = fopen(path, "r");
    if (!f) return -1.0;
    char buf[1024];
    size_t n = fread(buf, 1, sizeof(buf) - 1, f);
    fclose(f);
    buf[n] = '\0';
    char *rparen = strrchr(buf, ')');
    if (!rparen) return -1.0;
    unsigned long utime = 0, stime = 0;
    /* Fields after ") ": 3=state ... 14=utime, 15=stime */
    int matched = sscanf(rparen + 2,
                         "%*c %*d %*d %*d %*d %*d %*u %*u %*u %*u %*u %lu %lu",
                         &utime, &stime);
    if (matched != 2) return -1.0;
    long hz = sysconf(_SC_CLK_TCK);
    return (double)(utime + stime) / (double)(hz > 0 ? hz : 100);
}

typedef struct Rig {
    char dir[128];
    char listen_sock[256];
    char target_sock[256];
    char status_sock[256];
    int target_lfd;
    pid_t pid;
} Rig;

static void rig_start(Rig *rig, const char *idle_timeout_sec) {
    memset(rig, 0, sizeof(*rig));
    strcpy(rig->dir, "/tmp/isx-fw-test-XXXXXX");
    CHECK(mkdtemp(rig->dir) != NULL, "mkdtemp");
    snprintf(rig->listen_sock, sizeof(rig->listen_sock), "%s/listen.sock", rig->dir);
    snprintf(rig->target_sock, sizeof(rig->target_sock), "%s/target.sock", rig->dir);
    snprintf(rig->status_sock, sizeof(rig->status_sock), "%s/status.sock", rig->dir);
    rig->target_lfd = listen_unix_path(rig->target_sock);

    pid_t pid = fork();
    CHECK(pid >= 0, "fork");
    if (pid == 0) {
        /* A failed CHECK exits the test; take the forwarder down with it. */
        prctl(PR_SET_PDEATHSIG, SIGKILL);
        if (getppid() == 1) _exit(1);
        close(rig->target_lfd);
        execl(g_bin, g_bin,
              "--listen-unix", rig->listen_sock,
              "--target", rig->target_sock,
              "--idle-timeout", idle_timeout_sec,
              "--backlog", "128",
              "--status-socket", rig->status_sock,
              (char *)NULL);
        perror("execl");
        _exit(127);
    }
    rig->pid = pid;
    CHECK(wait_for_count(rig->status_sock, 1, 2000), "forwarder did not come up");
}

static void rig_stop(Rig *rig) {
    if (rig->pid > 0) {
        kill(rig->pid, SIGTERM);
        int status = 0;
        waitpid(rig->pid, &status, 0);
        CHECK(WIFEXITED(status) && WEXITSTATUS(status) == 0,
              "forwarder exited with status %d", status);
        rig->pid = 0;
    }
    if (rig->target_lfd >= 0) {
        close(rig->target_lfd);
        rig->target_lfd = -1;
    }
    unlink(rig->listen_sock);
    unlink(rig->target_sock);
    unlink(rig->status_sock);
    rmdir(rig->dir);
}

static void test_bidirectional_and_eof(void) {
    Rig rig;
    rig_start(&rig, "60");
    CHECK(query_count(rig.status_sock) == 1, "baseline count should be 1");

    int client = connect_unix_path(rig.listen_sock);
    CHECK(client >= 0, "connect client");
    int target = accept_timed(rig.target_lfd, 2000);
    CHECK(target >= 0, "accept target");
    CHECK(wait_for_count(rig.status_sock, 2, 1000), "count should be 2 with 1 active conn");

    const uint8_t ping[] = "ping";
    const uint8_t pong[] = "pong";
    uint8_t buf[16];
    CHECK(write_all(client, ping, 4), "write ping");
    CHECK(read_exact(target, buf, 4, 2000) == 4 && memcmp(buf, ping, 4) == 0, "read ping");
    CHECK(write_all(target, pong, 4), "write pong");
    CHECK(read_exact(client, buf, 4, 2000) == 4 && memcmp(buf, pong, 4) == 0, "read pong");

    /* Host/peer close reaches target. */
    close(client);
    CHECK(sees_eof(target, 1000), "target should see EOF");
    close(target);
    CHECK(wait_for_count(rig.status_sock, 1, 1000), "count should return to 1");

    /* Target close reaches peer. */
    client = connect_unix_path(rig.listen_sock);
    target = accept_timed(rig.target_lfd, 2000);
    CHECK(client >= 0 && target >= 0, "second conn");
    close(target);
    CHECK(sees_eof(client, 1000), "client should see EOF");
    close(client);
    CHECK(wait_for_count(rig.status_sock, 1, 1000), "count should return to 1 again");

    rig_stop(&rig);
    CHECK(query_count(rig.status_sock) == 0, "--query should return 0 after SIGTERM");
    printf("  PASS: test_bidirectional_and_eof\n");
}

typedef struct WriteJob {
    int fd;
    const uint8_t *data;
    size_t len;
    bool close_after;
} WriteJob;

static void *writer_thread(void *arg) {
    WriteJob *job = (WriteJob *)arg;
    (void)write_all(job->fd, job->data, job->len);
    if (job->close_after) {
        close(job->fd);
    }
    return NULL;
}

static void test_reply_before_close_arrives_whole(void) {
    Rig rig;
    rig_start(&rig, "60");
    int client = connect_unix_path(rig.listen_sock);
    int target = accept_timed(rig.target_lfd, 2000);
    CHECK(client >= 0 && target >= 0, "connect");

    const size_t total = 1u << 20;
    uint8_t *reply = malloc(total);
    uint8_t *got = malloc(total);
    for (size_t i = 0; i < total; i++) reply[i] = (uint8_t)((i * 31u) & 0xffu);

    WriteJob job = { .fd = target, .data = reply, .len = total, .close_after = true };
    pthread_t th;
    CHECK(pthread_create(&th, NULL, writer_thread, &job) == 0, "pthread_create");

    size_t n = read_exact(client, got, total, 5000);
    CHECK(n == total, "got %zu of %zu bytes", n, total);
    CHECK(memcmp(got, reply, total) == 0, "payload mismatch");
    CHECK(sees_eof(client, 1000), "expected EOF after reply");

    pthread_join(th, NULL);
    close(client);
    free(reply);
    free(got);
    CHECK(wait_for_count(rig.status_sock, 1, 1000), "count back to 1");
    rig_stop(&rig);
    printf("  PASS: test_reply_before_close_arrives_whole\n");
}

static void test_full_duplex_backpressure(void) {
    Rig rig;
    rig_start(&rig, "60");
    int client = connect_unix_path(rig.listen_sock);
    int target = accept_timed(rig.target_lfd, 2000);
    CHECK(client >= 0 && target >= 0, "connect");

    const size_t total = 1u << 20;
    uint8_t *a = malloc(total), *b = malloc(total);
    uint8_t *ra = malloc(total), *rb = malloc(total);
    for (size_t i = 0; i < total; i++) {
        a[i] = (uint8_t)((i * 31u) & 0xffu);
        b[i] = (uint8_t)((i * 17u + 5u) & 0xffu);
    }

    WriteJob ja = { .fd = client, .data = a, .len = total, .close_after = false };
    WriteJob jb = { .fd = target, .data = b, .len = total, .close_after = false };
    pthread_t ta, tb;
    CHECK(pthread_create(&ta, NULL, writer_thread, &ja) == 0, "ta");
    CHECK(pthread_create(&tb, NULL, writer_thread, &jb) == 0, "tb");
    usleep(50000); /* let both sides hit backpressure */

    size_t na = read_exact(target, ra, total, 10000);
    size_t nb = read_exact(client, rb, total, 10000);
    pthread_join(ta, NULL);
    pthread_join(tb, NULL);

    CHECK(na == total && memcmp(ra, a, total) == 0, "peer->target mismatch (%zu)", na);
    CHECK(nb == total && memcmp(rb, b, total) == 0, "target->peer mismatch (%zu)", nb);

    close(client);
    close(target);
    free(a); free(b); free(ra); free(rb);
    CHECK(wait_for_count(rig.status_sock, 1, 1000), "count back to 1");
    rig_stop(&rig);
    printf("  PASS: test_full_duplex_backpressure\n");
}

static void test_late_reader_no_busy_spin(void) {
    Rig rig;
    rig_start(&rig, "60");
    int client = connect_unix_path(rig.listen_sock);
    int target = accept_timed(rig.target_lfd, 2000);
    CHECK(client >= 0 && target >= 0, "connect");

    int flags = fcntl(client, F_GETFL, 0);
    fcntl(client, F_SETFL, flags | O_NONBLOCK);

    uint8_t chunk[4096];
    for (size_t i = 0; i < sizeof(chunk); i++) chunk[i] = (uint8_t)((i * 31u) & 0xffu);
    size_t cap = 4 * 1024 * 1024;
    uint8_t *sent = malloc(cap);
    size_t sent_len = 0;
    int64_t full_until = now_ms() + 150;
    while (now_ms() < full_until && sent_len + sizeof(chunk) <= cap) {
        ssize_t w = send(client, chunk, sizeof(chunk), MSG_NOSIGNAL | MSG_DONTWAIT);
        if (w > 0) {
            memcpy(sent + sent_len, chunk, (size_t)w);
            sent_len += (size_t)w;
            full_until = now_ms() + 150;
        } else {
            usleep(2000);
        }
    }
    close(client);

    double cpu_before = proc_cpu_seconds(rig.pid);
    usleep(400000);
    double cpu_used = proc_cpu_seconds(rig.pid) - cpu_before;
    CHECK(cpu_used < 0.15, "forwarder busy-spun while waiting for slow reader (cpu=%.3fs)", cpu_used);
    CHECK(query_count(rig.status_sock) == 2, "forwarder dropped buffered bytes before target read");

    uint8_t *got = malloc(sent_len);
    size_t n = read_exact(target, got, sent_len, 5000);
    CHECK(n == sent_len && memcmp(got, sent, sent_len) == 0, "received %zu of %zu bytes", n, sent_len);
    CHECK(sees_eof(target, 1000), "expected EOF after draining");

    close(target);
    free(sent);
    free(got);
    CHECK(wait_for_count(rig.status_sock, 1, 1000), "count back to 1");
    rig_stop(&rig);
    printf("  PASS: test_late_reader_no_busy_spin (cpu=%.4fs)\n", cpu_used);
}

static void *pump_until_error(void *arg) {
    int fd = *(int *)arg;
    uint8_t chunk[65536];
    memset(chunk, 7, sizeof(chunk));
    while (write_all(fd, chunk, sizeof(chunk))) {}
    return NULL;
}

static void test_answer_from_target_closing_while_peer_sends(void) {
    Rig rig;
    rig_start(&rig, "60");
    const uint8_t answer[] = "refused";
    for (int round = 0; round < 100; round++) {
        int client = connect_unix_path(rig.listen_sock);
        int target = accept_timed(rig.target_lfd, 2000);
        CHECK(client >= 0 && target >= 0, "round %d connect", round);

        uint8_t put[3] = { 'p', 'u', 't' };
        uint8_t buf[32];
        CHECK(write_all(client, put, 3), "round %d write put", round);
        CHECK(read_exact(target, buf, 3, 2000) == 3, "round %d read put", round);

        pthread_t th;
        CHECK(pthread_create(&th, NULL, pump_until_error, &client) == 0, "round %d pthread", round);
        usleep(1000);
        CHECK(write_all(target, answer, 7), "round %d write answer", round);
        close(target);

        size_t got = 0;
        while (got < sizeof(buf)) {
            ssize_t n = read_some(client, buf + got, sizeof(buf) - got, 2000);
            if (n <= 0) break;
            got += (size_t)n;
        }
        CHECK(got == 7 && memcmp(buf, answer, 7) == 0,
              "round %d expected 'refused', got %zu bytes", round, got);
        pthread_join(th, NULL);
        close(client);
    }
    CHECK(wait_for_count(rig.status_sock, 1, 2000), "count back to 1 after 100 rounds");
    rig_stop(&rig);
    printf("  PASS: test_answer_from_target_closing_while_peer_sends (100 rounds)\n");
}

/*
 * The target stops reading (SHUT_RD), so the forwarder's writes to it are refused with EPIPE
 * while the peer keeps sending. The connection must stay up: the target's answer, written only
 * after the refusal, still reaches the peer, followed by EOF when the target closes.
 */
static void test_write_refusal_keeps_reverse_direction(void) {
    Rig rig;
    rig_start(&rig, "60");
    int client = connect_unix_path(rig.listen_sock);
    int target = accept_timed(rig.target_lfd, 2000);
    CHECK(client >= 0 && target >= 0, "connect");

    CHECK(shutdown(target, SHUT_RD) == 0, "shutdown(SHUT_RD): %s", strerror(errno));
    pthread_t th;
    CHECK(pthread_create(&th, NULL, pump_until_error, &client) == 0, "pthread");
    usleep(200000); /* the forwarder's writes to the target are refused by now */
    CHECK(query_count(rig.status_sock) == 2, "forwarder closed the connection on a refused write");

    const uint8_t answer[] = "refused";
    CHECK(write_all(target, answer, 7), "write answer");
    uint8_t buf[16];
    CHECK(read_exact(client, buf, 7, 2000) == 7 && memcmp(buf, answer, 7) == 0,
          "answer after a refused write did not arrive");
    close(target);
    pthread_join(th, NULL);
    close(client);
    CHECK(wait_for_count(rig.status_sock, 1, 1000), "count back to 1");
    rig_stop(&rig);
    printf("  PASS: test_write_refusal_keeps_reverse_direction\n");
}

/*
 * A reader that takes small pieces keeps the forwarder's pending buffer filling and draining,
 * so every drain is followed by a read of the source in the same turn. Every byte must still
 * arrive once and in order, in each direction, the writer's close must end the reader's side,
 * and the closed connection must leave no descriptor behind.
 */
static void slow_read_whole(int writer, int reader, const uint8_t *data, uint8_t *got,
                            size_t total, const char *dir) {
    WriteJob job = { .fd = writer, .data = data, .len = total, .close_after = true };
    pthread_t th;
    CHECK(pthread_create(&th, NULL, writer_thread, &job) == 0, "pthread_create");
    size_t n = 0;
    while (n < total) {
        size_t want = total - n < 4096 ? total - n : 4096;
        ssize_t r = read_some(reader, got + n, want, 5000);
        CHECK(r > 0, "%s: read stopped at %zu of %zu bytes", dir, n, total);
        n += (size_t)r;
    }
    CHECK(memcmp(got, data, total) == 0, "%s: payload mismatch", dir);
    CHECK(sees_eof(reader, 1000), "%s: expected EOF after the writer closed", dir);
    pthread_join(th, NULL);
    close(reader);
}

static void test_slow_reader_gets_every_byte_and_close(void) {
    Rig rig;
    rig_start(&rig, "60");
    int fds_before = settled_proc_fds(rig.pid);
    CHECK(fds_before > 0, "count_proc_fds");

    const size_t total = 16u << 20;
    uint8_t *data = malloc(total);
    uint8_t *got = malloc(total);
    CHECK(data && got, "malloc");
    uint32_t x = 2463534242u;
    for (size_t i = 0; i < total; i++) {
        x ^= x << 13; x ^= x >> 17; x ^= x << 5;
        data[i] = (uint8_t)x;
    }

    int client = connect_unix_path(rig.listen_sock);
    int target = accept_timed(rig.target_lfd, 2000);
    CHECK(client >= 0 && target >= 0, "connect");
    slow_read_whole(target, client, data, got, total, "target to peer");
    CHECK(wait_for_count(rig.status_sock, 1, 1000), "count back to 1");

    client = connect_unix_path(rig.listen_sock);
    target = accept_timed(rig.target_lfd, 2000);
    CHECK(client >= 0 && target >= 0, "connect");
    memset(got, 0, total);
    slow_read_whole(client, target, data, got, total, "peer to target");
    CHECK(wait_for_count(rig.status_sock, 1, 1000), "count back to 1");

    int fds_after = wait_for_fds_at_most(rig.pid, fds_before, 2000);
    CHECK(fds_after <= fds_before, "fd leak: before=%d after=%d", fds_before, fds_after);
    free(data);
    free(got);
    rig_stop(&rig);
    printf("  PASS: test_slow_reader_gets_every_byte_and_close (16 MiB each way)\n");
}

static void test_burst_and_no_fd_leak(void) {
    Rig rig;
    rig_start(&rig, "60");
    int fds_before = settled_proc_fds(rig.pid);
    CHECK(fds_before > 0, "count_proc_fds");

    enum { BURST = 64 };
    int clients[BURST];
    int targets[BURST];
    for (int i = 0; i < BURST; i++) {
        clients[i] = connect_unix_path(rig.listen_sock);
        CHECK(clients[i] >= 0, "burst connect %d", i);
        uint8_t tag = (uint8_t)i;
        CHECK(write_all(clients[i], &tag, 1), "burst write %d", i);
    }
    for (int i = 0; i < BURST; i++) {
        int t = accept_timed(rig.target_lfd, 5000);
        CHECK(t >= 0, "burst accept %d", i);
        uint8_t tag = 0;
        CHECK(read_exact(t, &tag, 1, 2000) == 1 && tag < BURST, "burst tag %d", i);
        targets[tag] = t;
    }
    CHECK(wait_for_count(rig.status_sock, 1 + BURST, 2000), "count should be 1 + BURST");

    for (int i = 0; i < BURST; i++) {
        close((i % 2 == 0) ? clients[i] : targets[i]);
    }
    CHECK(wait_for_count(rig.status_sock, 1, 2000), "count should return to 1 after burst");
    for (int i = 0; i < BURST; i++) {
        close((i % 2 == 0) ? targets[i] : clients[i]);
    }

    int fds_after = wait_for_fds_at_most(rig.pid, fds_before, 2000);
    CHECK(fds_after <= fds_before, "fd leak: before=%d after=%d", fds_before, fds_after);
    rig_stop(&rig);
    printf("  PASS: test_burst_and_no_fd_leak (64 conns, fds=%d)\n", fds_after);
}

static void test_idle_timeout_and_activity_reset(void) {
    Rig rig;
    rig_start(&rig, "2");

    int64_t t0 = now_ms();
    int silent_c = connect_unix_path(rig.listen_sock);
    int silent_t = accept_timed(rig.target_lfd, 2000);
    int active_c = connect_unix_path(rig.listen_sock);
    int active_t = accept_timed(rig.target_lfd, 2000);
    CHECK(silent_c >= 0 && silent_t >= 0 && active_c >= 0 && active_t >= 0, "connect");
    CHECK(wait_for_count(rig.status_sock, 3, 1000), "count should be 3");

    /* Keep active connection alive at 1.0s while silent stays quiet. */
    usleep(1000000);
    uint8_t ping = 'x', got = 0;
    CHECK(write_all(active_c, &ping, 1), "keepalive write 1");
    CHECK(read_exact(active_t, &got, 1, 1000) == 1 && got == 'x', "keepalive read 1");

    /* Silent connection should be reaped right around 2.0s from t0. */
    CHECK(sees_eof(silent_c, 2500), "silent client should be reaped");
    int64_t reaped_ms = now_ms() - t0;
    CHECK(reaped_ms >= 1800 && reaped_ms <= 3500, "silent reaped at %lldms", (long long)reaped_ms);
    CHECK(sees_eof(silent_t, 500), "silent target should also be closed");
    close(silent_c);
    close(silent_t);

    /* Active connection is still open after silent was reaped! */
    CHECK(write_all(active_c, &ping, 1), "keepalive write 2");
    CHECK(read_exact(active_t, &got, 1, 1000) == 1 && got == 'x', "keepalive read 2");
    CHECK(wait_for_count(rig.status_sock, 2, 1000), "count should be 2 (active still open)");

    /* Now stop sending on active: it should be reaped ~2s later. */
    CHECK(sees_eof(active_c, 3500), "active client should be reaped after going idle");
    close(active_c);
    close(active_t);
    CHECK(wait_for_count(rig.status_sock, 1, 1000), "count should return to 1");

    rig_stop(&rig);
    printf("  PASS: test_idle_timeout_and_activity_reset (reaped at %lldms)\n", (long long)reaped_ms);
}

int main(int argc, char **argv) {
    CHECK(argc == 2, "usage: test-forwarder <path-to-isx-vsock-forwarder>");
    g_bin = argv[1];
    signal(SIGPIPE, SIG_IGN);

    printf("Running isx-vsock-forwarder unit tests...\n");
    test_bidirectional_and_eof();
    test_reply_before_close_arrives_whole();
    test_full_duplex_backpressure();
    test_late_reader_no_busy_spin();
    test_answer_from_target_closing_while_peer_sends();
    test_write_refusal_keeps_reverse_direction();
    test_slow_reader_gets_every_byte_and_close();
    test_burst_and_no_fd_leak();
    test_idle_timeout_and_activity_reset();
    printf("All 9 isx-vsock-forwarder unit tests passed.\n");
    return 0;
}
