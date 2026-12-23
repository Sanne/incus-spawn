package dev.incusspawn.proxy;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

/** Every way an install channel runs the proxy is recognised, or its proxy could not be signalled (#3400). */
class ProxyProcessTest {

    private static final String JAVA = "/usr/lib/jvm/java-25/bin/java";

    @TempDir
    Path dir;

    @Test
    void aNativeProxyIsRecognised() {
        assertTrue(ProxyProcess.is("/usr/bin/isx-proxy"));
        assertTrue(ProxyProcess.is("/home/u/.local/bin/isx-proxy (deleted)"), "replaced by an upgrade while it runs");
        assertTrue(ProxyProcess.is("/src/proxy/target/incus-spawn-proxy-1.0-runner"));
        assertFalse(ProxyProcess.is("/usr/bin/isx"));
        assertFalse(ProxyProcess.is("/opt/isx-proxy/bin/postgres"), "a directory's name says nothing");
        assertFalse(ProxyProcess.is(""), "a program that cannot be read");
    }

    @Test
    void aJBangProxyIsRecognised() {
        assertTrue(ProxyProcess.is(JAVA, "-XX:CompileCommand=quiet", "--add-opens=java.base/java.lang=ALL-UNNAMED",
                "--add-exports", "a/b=ALL-UNNAMED", "-classpath", "/home/u/.jbang/cache/urls/ab/isx-proxy-runner.jar",
                "dev.incusspawn.proxy.ProxyMain"));
        assertFalse(ProxyProcess.is(JAVA, "-classpath", "/x/incus-spawn-runner.jar", "Main"));
    }

    @Test
    void anInstalledJvmProxyIsRecognisedByItsApplication() throws Exception {
        var run = app("proxy", "incus-spawn-proxy-1.0.jar");
        assertTrue(ProxyProcess.is(JAVA, "-XX:CompileCommand=quiet", "-jar", run, "--debug"));
        assertFalse(ProxyProcess.is(JAVA, "-jar", app("cli", "incus-spawn-1.0.jar"), "list"));
        assertFalse(ProxyProcess.is(JAVA, "-jar", dir.resolve("gone/quarkus-run.jar").toString()));
    }

    @Test
    void anotherProgramNamingTheProxysJarIsNotTheProxy() {
        assertFalse(ProxyProcess.is(JAVA, "-jar", "/x/scanner.jar", "/x/isx-proxy-runner.jar"));
        assertFalse(ProxyProcess.is(JAVA, "Scanner", "-jar", "/x/isx-proxy-runner.jar"));
        assertFalse(ProxyProcess.is("/usr/bin/vim", "-jar", "/x/isx-proxy-runner.jar"));
    }

    /** The service's proxy runs under `sg incus-admin`: a plain shell's isx may not read its /proc/<pid>/exe. */
    @Test
    @EnabledOnOs(OS.LINUX)
    void aProxyInAnotherGroupIsKnownByHowItWasStarted() throws Exception {
        var proxy = StandInProxy.start(dir);
        try {
            var program = ProxyProcess.startedAs(proxy.pid());
            assertEquals(Path.of(System.getProperty("java.home"), "bin", "java").toString(), program);
            assertTrue(ProxyProcess.is(program, proxy.info().arguments().orElseThrow()));
        } finally {
            proxy.destroyForcibly();
        }
        assertEquals("", ProxyProcess.startedAs(Long.MAX_VALUE), "no such process");
    }

    private String app(String name, String jar) throws Exception {
        var app = Files.createDirectories(dir.resolve(name).resolve("app"));
        Files.createFile(app.resolve(jar));
        return app.resolveSibling("quarkus-run.jar").toString();
    }
}
