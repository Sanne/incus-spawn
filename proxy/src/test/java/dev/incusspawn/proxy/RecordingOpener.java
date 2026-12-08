package dev.incusspawn.proxy;

import io.vertx.core.Context;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Stands in for {@link CachedFile#opener} while a test serves cached files: records each open,
 * whether it ran on an event loop, and the channel it gave, then opens the file as the proxy does.
 * {@link #close} puts the proxy's own opener back.
 */
final class RecordingOpener implements CachedFile.Opener, AutoCloseable {

    record Opened(Path file, boolean onEventLoop, FileChannel channel) {}

    final List<Opened> opened = new CopyOnWriteArrayList<>();
    /** When set, every open fails with it, as an unreadable file's would. */
    volatile IOException failWith;

    static RecordingOpener install() {
        var opener = new RecordingOpener();
        CachedFile.opener = opener;
        return opener;
    }

    @Override
    public FileChannel open(Path file) throws IOException {
        boolean onEventLoop = Context.isOnEventLoopThread();
        var failure = failWith;
        if (failure != null) {
            opened.add(new Opened(file, onEventLoop, null));
            throw failure;
        }
        var channel = CachedFile.READ.open(file);
        opened.add(new Opened(file, onEventLoop, channel));
        return channel;
    }

    /** Every open so far ran off the event loop, and every channel it gave has been closed. */
    boolean allOffTheEventLoopAndClosed() {
        return opened.stream().noneMatch(o -> o.onEventLoop() || (o.channel() != null && o.channel().isOpen()));
    }

    @Override
    public void close() {
        CachedFile.opener = CachedFile.READ;
    }
}
