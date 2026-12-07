package dev.incusspawn.incus;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.OpenOption;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * A POSIX tar archive (pax format) of a host directory tree, produced as it is read: no archive
 * is written to disk and no thread or host {@code tar} is involved. {@link IncusApi} sends it to
 * an exec's stdin, so one directory push is one exec rather than a request per entry (#3020).
 *
 * <p>The tree is listed up front ({@link #list}); each file's bytes are read when the stream gets
 * to them, and a file that is shorter or longer than it was when listed fails the stream rather
 * than sending a wrong archive. Whether the stream ended, and how it failed, is kept, since the
 * exec's stdin forwarder discards a read error.
 */
final class TarStream extends InputStream {

    /** What a symlink in the tree becomes. */
    enum Links {
        /** A symlink, with the target it holds, never followed on the host. */
        KEEP,
        /**
         * Followed as a per-file push follows it: a link to a file sends that file's bytes and mode,
         * a link to a directory becomes an empty directory, a dangling link fails.
         */
        FOLLOW_FILES
    }

    /** One archive member: {@code name} relative to the tree's root, with {@code /} separators. */
    record Entry(String name, Type type, int mode, long size, long mtime, String linkTarget, Path file) {}

    enum Type { DIRECTORY, FILE, SYMLINK }

    static final int BLOCK = 512;
    /** The largest size a ustar header's 11 octal digits hold; a larger one goes in a pax record. */
    private static final long USTAR_MAX_SIZE = 077777777777L;
    /** The mode every directory gets, as {@link IncusApi#mkdirInInstance} gives it. */
    static final int DIRECTORY_MODE = 0755;

    private final List<Entry> entries;
    private final boolean nofollow;
    private int next;
    private byte[] pending;
    private int pendingPos;
    private InputStream body;
    private Entry bodyEntry;
    private long bodyLeft;
    private boolean trailerQueued;
    private boolean closed;
    private volatile boolean complete;
    private volatile IOException failure;

    TarStream(List<Entry> entries, Links links) {
        this.entries = List.copyOf(entries);
        this.nofollow = links == Links.KEEP;
    }

    /** Whether the whole archive, its end blocks included, has been read. */
    boolean complete() {
        return complete;
    }

    /** Why reading the archive failed, or null. */
    IOException failure() {
        return failure;
    }

    /**
     * The members of the tree at {@code root}, parents before children, the root itself left out.
     * Symlinks are treated as {@code links} says; with {@link Links#FOLLOW_FILES} a symlinked
     * {@code root} is followed too, where a walk of the link itself would list nothing.
     */
    static List<Entry> list(Path root, Links links) throws IOException {
        if (links == Links.FOLLOW_FILES) root = root.toRealPath();
        var result = new ArrayList<Entry>();
        try (var stream = Files.walk(root)) {
            for (var p : (Iterable<Path>) stream::iterator) {
                var relative = root.relativize(p).toString();
                if (relative.isEmpty()) continue;
                var name = relative.replace(p.getFileSystem().getSeparator(), "/");
                result.add(entry(p, name, links));
            }
        } catch (java.io.UncheckedIOException e) {
            throw e.getCause();
        }
        return result;
    }

    private static Entry entry(Path p, String name, Links links) throws IOException {
        if (Files.isSymbolicLink(p) && links == Links.KEEP) {
            return new Entry(name, Type.SYMLINK, 0777, 0, mtime(p, LinkOption.NOFOLLOW_LINKS),
                    Files.readSymbolicLink(p).toString(), null);
        }
        var options = links == Links.KEEP ? new LinkOption[] {LinkOption.NOFOLLOW_LINKS} : new LinkOption[0];
        if (Files.isDirectory(p, options)) {
            return new Entry(name, Type.DIRECTORY, DIRECTORY_MODE, 0, mtime(p, options), null, null);
        }
        if (!Files.isRegularFile(p, options)) {
            throw new IOException(p + " is neither a regular file, a directory nor a symlink");
        }
        return new Entry(name, Type.FILE, mode(p, options), Files.size(p), mtime(p, options), null, p);
    }

    private static long mtime(Path p, LinkOption... options) throws IOException {
        return Files.getLastModifiedTime(p, options).toMillis() / 1000;
    }

    /** The file's permission bits, as {@code IncusApi.posixModeString} reads them; 0644 where it cannot. */
    private static int mode(Path p, LinkOption... options) {
        try {
            int mode = 0;
            for (var perm : Files.getPosixFilePermissions(p, options)) mode |= bit(perm);
            return mode;
        } catch (IOException | UnsupportedOperationException e) {
            return 0644;
        }
    }

    private static int bit(PosixFilePermission perm) {
        return switch (perm) {
            case OWNER_READ -> 0400; case OWNER_WRITE -> 0200; case OWNER_EXECUTE -> 0100;
            case GROUP_READ -> 0040; case GROUP_WRITE -> 0020; case GROUP_EXECUTE -> 0010;
            case OTHERS_READ -> 0004; case OTHERS_WRITE -> 0002; case OTHERS_EXECUTE -> 0001;
        };
    }

    @Override
    public int read() throws IOException {
        var one = new byte[1];
        return read(one, 0, 1) < 0 ? -1 : one[0] & 0xff;
    }

    @Override
    public synchronized int read(byte[] b, int off, int len) throws IOException {
        if (closed) throw new IOException("the archive was closed before it was read to its end");
        if (len == 0) return 0;
        try {
            while (true) {
                if (pending != null) {
                    int n = Math.min(len, pending.length - pendingPos);
                    System.arraycopy(pending, pendingPos, b, off, n);
                    pendingPos += n;
                    if (pendingPos == pending.length) pending = null;
                    return n;
                }
                if (body != null) {
                    if (bodyLeft > 0) {
                        int n = body.read(b, off, (int) Math.min(len, bodyLeft));
                        if (n < 0) throw new SizeChanged(bodyEntry.file() + " got shorter while it was sent");
                        bodyLeft -= n;
                        return n;
                    }
                    if (body.read() != -1) throw new SizeChanged(bodyEntry.file() + " got longer while it was sent");
                    body.close();
                    body = null;
                    queue(new byte[padding(bodyEntry.size())]);
                    continue;
                }
                if (next < entries.size()) {
                    start(entries.get(next++));
                    continue;
                }
                if (!trailerQueued) {
                    trailerQueued = true;
                    queue(new byte[2 * BLOCK]);
                    continue;
                }
                complete = true;
                return -1;
            }
        } catch (IOException e) {
            if (failure == null) failure = e;
            closeBody();
            throw e;
        }
    }

    /**
     * A file's size differs from the one its header declared: a program on the host was writing it,
     * or it is a file whose listed size is not its length, such as one under {@code /proc}.
     */
    static final class SizeChanged extends IOException {
        SizeChanged(String message) {
            super(message);
        }
    }

    private void start(Entry e) throws IOException {
        queue(headers(e));
        if (e.type() != Type.FILE) return;
        body = nofollow
                ? Files.newInputStream(e.file(), new OpenOption[] {LinkOption.NOFOLLOW_LINKS})
                : Files.newInputStream(e.file());
        bodyEntry = e;
        bodyLeft = e.size();
    }

    private void queue(byte[] bytes) {
        if (bytes.length == 0) return;
        pending = bytes;
        pendingPos = 0;
    }

    /**
     * Ends the archive and closes the file being read. The exec closes it from its own thread once
     * it gave up on the stdin forwarder, which may still be in a read: reads hold the same lock.
     */
    @Override
    public synchronized void close() {
        closed = true;
        closeBody();
    }

    private void closeBody() {
        if (body == null) return;
        try {
            body.close();
        } catch (IOException ignored) {
            // the stream is over either way
        }
        body = null;
    }

    static int padding(long size) {
        return (int) ((BLOCK - size % BLOCK) % BLOCK);
    }

    /** The header blocks of {@code e}: a pax extended header first when ustar cannot hold its values. */
    static byte[] headers(Entry e) {
        var pax = new java.io.ByteArrayOutputStream();
        if (!fitsUstar(e.name(), e.type() == Type.DIRECTORY ? 99 : 100)) paxRecord(pax, "path", e.name());
        if (e.linkTarget() != null && !fitsUstar(e.linkTarget(), 100)) paxRecord(pax, "linkpath", e.linkTarget());
        if (e.size() > USTAR_MAX_SIZE) paxRecord(pax, "size", Long.toString(e.size()));
        var member = ustar(ustarName(e), typeFlag(e.type()), e.mode(), e.size() > USTAR_MAX_SIZE ? 0 : e.size(),
                e.mtime(), e.linkTarget() == null ? "" : ascii(e.linkTarget(), 100));
        if (pax.size() == 0) return member;
        var records = pax.toByteArray();
        var out = new java.io.ByteArrayOutputStream();
        out.writeBytes(ustar("PaxHeaders/" + ascii(e.name(), 80), (byte) 'x', 0644, records.length, e.mtime(), ""));
        out.writeBytes(records);
        out.writeBytes(new byte[padding(records.length)]);
        out.writeBytes(member);
        return out.toByteArray();
    }

    private static String ustarName(Entry e) {
        return e.type() == Type.DIRECTORY ? ascii(e.name(), 99) + "/" : ascii(e.name(), 100);
    }

    private static byte typeFlag(Type type) {
        return switch (type) {
            case DIRECTORY -> '5';
            case FILE -> '0';
            case SYMLINK -> '2';
        };
    }

    /** Whether {@code value} goes in a ustar field of {@code max} bytes as it is. */
    private static boolean fitsUstar(String value, int max) {
        if (value.length() > max) return false;
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c < 0x20 || c > 0x7e) return false;
        }
        return true;
    }

    /** {@code value} as a ustar field can hold it: printable ASCII, at most {@code max} bytes. */
    private static String ascii(String value, int max) {
        var sb = new StringBuilder();
        for (int i = 0; i < value.length() && sb.length() < max; i++) {
            char c = value.charAt(i);
            sb.append(c < 0x20 || c > 0x7e ? '_' : c);
        }
        return sb.toString();
    }

    /** One pax record, {@code "<length> <key>=<value>\n"}, whose length counts its own digits. */
    static void paxRecord(OutputStream out, String key, String value) {
        var body = (" " + key + "=" + value + "\n").getBytes(StandardCharsets.UTF_8);
        int digits = 1;
        while (Integer.toString(body.length + digits).length() != digits) digits++;
        int length = body.length + digits;
        try {
            out.write(Integer.toString(length).getBytes(StandardCharsets.US_ASCII));
            out.write(body);
        } catch (IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
    }

    private static byte[] ustar(String name, byte type, int mode, long size, long mtime, String linkName) {
        var h = new byte[BLOCK];
        put(h, 0, 100, name);
        octal(h, 100, 8, mode & 07777);
        octal(h, 108, 8, 0);
        octal(h, 116, 8, 0);
        octal(h, 124, 12, size);
        octal(h, 136, 12, Math.max(0, Math.min(mtime, USTAR_MAX_SIZE)));
        Arrays.fill(h, 148, 156, (byte) ' ');
        h[156] = type;
        put(h, 157, 100, linkName);
        put(h, 257, 6, "ustar");
        put(h, 263, 2, "00");
        put(h, 265, 32, "root");
        put(h, 297, 32, "root");
        long sum = 0;
        for (byte x : h) sum += x & 0xff;
        var checksum = String.format("%06o", sum).getBytes(StandardCharsets.US_ASCII);
        System.arraycopy(checksum, 0, h, 148, 6);
        h[154] = 0;
        h[155] = ' ';
        return h;
    }

    private static void put(byte[] h, int at, int width, String value) {
        var bytes = value.getBytes(StandardCharsets.US_ASCII);
        System.arraycopy(bytes, 0, h, at, Math.min(width, bytes.length));
    }

    /** {@code value} in octal, zero-padded to fill the field but its last byte, which stays NUL. */
    private static void octal(byte[] h, int at, int width, long value) {
        var digits = Long.toOctalString(value);
        var padded = "0".repeat(Math.max(0, width - 1 - digits.length())) + digits;
        put(h, at, width - 1, padded);
    }
}
