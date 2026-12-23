package dev.incusspawn.proxy;

import java.io.IOException;
import java.nio.file.Path;

/** A process that runs as JBang runs the proxy, from an {@code isx-proxy-runner.jar}, and only waits. */
final class StandInProxy {

    private StandInProxy() {}

    static Process start(Path dir) throws IOException {
        var java = Path.of(System.getProperty("java.home"), "bin", "java").toString();
        // The jar need not exist: java skips a missing classpath entry
        var classes = Path.of("target", "test-classes").toAbsolutePath();
        var process = new ProcessBuilder(java, "-Xshare:auto", "-classpath",
                dir.resolve("isx-proxy-runner.jar") + ":" + classes, StandInProxy.class.getName())
                .redirectError(ProcessBuilder.Redirect.DISCARD).start();
        // Its first byte: java has replaced the forked child, so its command line is its own
        if (process.getInputStream().read() < 0) throw new IOException("the stand-in proxy did not start");
        return process;
    }

    public static void main(String[] args) throws Exception {
        System.out.write('\n');
        System.out.flush();
        // Ends with the test's JVM too, which holds the other end of this pipe
        System.in.read();
    }
}
