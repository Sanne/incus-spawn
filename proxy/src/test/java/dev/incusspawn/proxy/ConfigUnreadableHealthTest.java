package dev.incusspawn.proxy;

import io.vertx.core.Vertx;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/**
 * A proxy that could not read config.yaml serves none of its accounts, and says so on
 * {@code /health} to the host, for {@code isx proxy status} and the TUI (#2848).
 */
@Timeout(60)
class ConfigUnreadableHealthTest {

    @TempDir
    Path home;
    private String origHome;
    private Vertx vertx;
    private MitmProxy proxy;

    @AfterEach
    void stop() throws Exception {
        try {
            if (proxy != null) proxy.stop();
            if (vertx != null) vertx.close().toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
        } finally {
            if (origHome != null) System.setProperty("user.home", origHome);
        }
    }

    @Test
    void theHostIsToldWhyConfigYamlWasNotRead() throws Exception {
        origHome = System.getProperty("user.home");
        System.setProperty("user.home", home.toString());
        var config = Files.createDirectories(home.resolve(".config/incus-spawn")).resolve("config.yaml");
        Files.writeString(config, "searchPaths: []\nsearchPaths: []\n");
        CertificateAuthority.loadOrCreate();
        vertx = Vertx.vertx();
        proxy = new MitmProxy(vertx, "127.0.0.1", 0, 0, "127.0.0.1", ConfigFingerprint.load());
        ContainerTls.startInBackground(proxy);

        var info = ProxyHealthCheck.fetchProxyInfo("127.0.0.1", proxy.healthPort(), 5_000);
        assertTrue(info.hasConfigUnreadable());
        assertTrue(info.configUnreadable().startsWith("config.yaml:2: duplicate key 'searchPaths'"), info.configUnreadable());

        Files.writeString(config, "searchPaths: []\n");
        proxy.reload();
        assertFalse(ProxyHealthCheck.fetchProxyInfo("127.0.0.1", proxy.healthPort(), 5_000).hasConfigUnreadable());
    }
}
