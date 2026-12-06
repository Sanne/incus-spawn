package dev.incusspawn.proxy;

import io.vertx.core.Vertx;
import dev.incusspawn.util.Eventually;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/** {@code /health}'s config-drift check runs on a worker, once for every request that comes while it runs. */
class HealthDriftCheckTest {

    @TempDir
    Path home;
    String origHome;
    Vertx vertx;

    @BeforeEach
    void start() throws Exception {
        origHome = System.getProperty("user.home");
        System.setProperty("user.home", home.toString());
        Files.createDirectories(home.resolve(".config/incus-spawn"));
        vertx = Vertx.vertx();
    }

    @AfterEach
    void stop() throws Exception {
        vertx.close().toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS);
        System.setProperty("user.home", origHome);
    }

    /** A proxy whose drift check reads {@code edited} when it starts, then waits for {@code release}. */
    MitmProxy proxy(AtomicBoolean edited, AtomicInteger checks, CountDownLatch release) {
        return new MitmProxy(vertx, "127.0.0.1", 0, 0, "127.0.0.1",
                new ProxyCredentials("", "", false, "", "", java.util.List.of())) {
            @Override
            boolean hasConfigChangedSinceLoad() {
                var read = edited.get();
                checks.incrementAndGet();
                try {
                    release.await(10, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                return read;
            }
        };
    }

    static boolean answer(io.vertx.core.Future<Boolean> f) throws Exception {
        return f.toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS);
    }

    @Test
    void aRequestAfterAnEditSeesItThoughACheckFromBeforeIsRunning() throws Exception {
        var edited = new AtomicBoolean();
        var release = new CountDownLatch(1);
        var checks = new AtomicInteger();
        var proxy = proxy(edited, checks, release);
        var before = proxy.driftCheck();
        Eventually.await("the first check read the files", () -> checks.get() == 1);
        edited.set(true);
        var after = proxy.driftCheck();
        release.countDown();
        assertFalse(answer(before), "the check that read the files before the edit");
        assertTrue(answer(after), "a one-shot command asking after the edit is told of it");
    }

    @Test
    void requestsDuringACheckShareOneCheckQueuedBehindIt() throws Exception {
        var checks = new AtomicInteger();
        var release = new CountDownLatch(1);
        var proxy = proxy(new AtomicBoolean(true), checks, release);
        var first = proxy.driftCheck();
        Eventually.await("the first check started", () -> checks.get() == 1);
        var waiting = new java.util.ArrayList<io.vertx.core.Future<Boolean>>();
        for (int i = 0; i < 100; i++) waiting.add(proxy.driftCheck());
        release.countDown();
        assertTrue(answer(first));
        for (var w : waiting) assertTrue(answer(w));
        assertEquals(2, checks.get(), "the running check and one behind it, not one each");

        assertTrue(answer(proxy.driftCheck()));
        assertEquals(3, checks.get(), "a request after both ended reads the files again");
    }
}
