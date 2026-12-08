import dev.incusspawn.util.LogHostName;
import io.smallrye.common.net.HostName;

import java.util.concurrent.atomic.AtomicReference;

/**
 * Asks smallrye's {@link HostName} for the host name on a virtual thread, in a native image, as
 * the first log record made on one does in isx (#3030). Run by native-log-check.sh: with no
 * argument it first calls {@link LogHostName#set()}, as both binaries' entry points do, and must
 * get a name; with {@code --unprotected} it does not, and shows that the check still meets the
 * failure the call prevents. Exits 0 when it got a name, 1 when asking threw, printing what it threw.
 */
public final class NativeLogCheck {

    public static void main(String[] args) throws InterruptedException {
        if (args.length == 0) LogHostName.set();
        var thrown = new AtomicReference<Throwable>();
        Thread.ofVirtual().start(() -> {
            try {
                // What every jboss-logmanager record asks when it is made
                HostName.getQualifiedHostName();
            } catch (Throwable t) {
                thrown.set(t);
            }
        }).join();
        var t = thrown.get();
        if (t == null) {
            System.out.println("got the host name on a virtual thread");
            System.exit(0);
        }
        System.out.println("asking for the host name on a virtual thread threw " + t + (t.getCause() == null ? "" : ", caused by " + t.getCause()));
        System.exit(1);
    }
}
