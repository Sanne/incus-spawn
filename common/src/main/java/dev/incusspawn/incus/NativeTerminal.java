package dev.incusspawn.incus;

import dev.incusspawn.Platform;

import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.SymbolLookup;
import java.lang.foreign.ValueLayout;
import java.lang.invoke.MethodHandle;

/**
 * Direct POSIX terminal control ({@code ioctl(TIOCGWINSZ)}, {@code tcgetattr}, {@code tcsetattr})
 * over Java 25 FFM so interactive shells open, resize and restore the terminal without forking
 * {@code stty} subprocesses.
 *
 * <p>Downcall handles are resolved lazily at runtime so build-time initialization does no foreign
 * lookups, and the three function descriptors match the ones {@code tamboui-panama-backend}
 * already registers in native-image reachability metadata. Callers fall back to {@code stty} if
 * native access is unavailable or a call fails.
 *
 * <p>For isx's own terminal, on standard input, only the native binary makes these calls: on a JVM
 * linking them can take longer than the {@code stty} runs they replace (design/terminal.md
 * "Interactive shell resize and status bar rendering"). The methods that take a descriptor make
 * them on a JVM too, which is how the unit tests cover them.
 */
final class NativeTerminal {

    /** GraalVM sets this property while it builds an image and in the image, and a JVM never does. */
    private static final boolean NATIVE_IMAGE = System.getProperty("org.graalvm.nativeimage.imagecode") != null;

    private static final int STDIN_FILENO = 0;
    /** At once: TCSAFLUSH would discard what the person typed ahead, and it waits for output to drain with no limit. */
    private static final int TCSANOW = 0;

    // Platform constants (constant-folded at native-image build time via Platform.isMacOS()).
    private static final long TIOCGWINSZ = Platform.isMacOS() ? 0x40087468L : 0x5413L;
    private static final int TERMIOS_BYTES = Platform.isMacOS() ? 72 : 60;

    private record Handles(MethodHandle tcgetattr, MethodHandle tcsetattr, MethodHandle ioctl) {}

    private static volatile Handles handles;
    private static volatile boolean unavailable;

    private NativeTerminal() {}

    private static Handles handles() {
        var current = handles;
        if (current != null) return current;
        if (unavailable) return null;
        synchronized (NativeTerminal.class) {
            if (handles != null) return handles;
            if (unavailable) return null;
            try {
                var linker = Linker.nativeLinker();
                var libc = SymbolLookup.loaderLookup().or(linker.defaultLookup());
                var tcgetattr = linker.downcallHandle(
                        libc.find("tcgetattr").orElseThrow(),
                        FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, ValueLayout.ADDRESS));
                var tcsetattr = linker.downcallHandle(
                        libc.find("tcsetattr").orElseThrow(),
                        FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, ValueLayout.ADDRESS));
                var ioctl = linker.downcallHandle(
                        libc.find("ioctl").orElseThrow(),
                        FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, ValueLayout.JAVA_LONG, ValueLayout.ADDRESS),
                        Linker.Option.firstVariadicArg(2));
                current = new Handles(tcgetattr, tcsetattr, ioctl);
                handles = current;
                return current;
            } catch (Throwable t) {
                unavailable = true;
                return null;
            }
        }
    }

    /**
     * Queries {@code ioctl(STDIN_FILENO, TIOCGWINSZ)} and returns {@code {cols, rows}},
     * or {@code null} on a JVM, when stdin is not a terminal or when native access is unavailable.
     */
    static int[] terminalSize() {
        return NATIVE_IMAGE ? terminalSize(STDIN_FILENO) : null;
    }

    static int[] terminalSize(int fd) {
        var h = handles();
        if (h == null) return null;
        try (var arena = Arena.ofConfined()) {
            var winsize = arena.allocate(8, 2);
            int rc = (int) h.ioctl.invokeExact(fd, TIOCGWINSZ, winsize);
            if (rc != 0) return null;
            int rows = Short.toUnsignedInt(winsize.get(ValueLayout.JAVA_SHORT, 0));
            int cols = Short.toUnsignedInt(winsize.get(ValueLayout.JAVA_SHORT, 2));
            if (rows <= 0 || cols <= 0) return null;
            return new int[]{cols, rows};
        } catch (Throwable t) {
            return null;
        }
    }

    /**
     * Reads the current {@code struct termios} bytes for {@code STDIN_FILENO}, or {@code null}
     * on a JVM, if stdin is not a terminal or if native access is unavailable.
     */
    static byte[] readTermios() {
        return NATIVE_IMAGE ? readTermios(STDIN_FILENO) : null;
    }

    static byte[] readTermios(int fd) {
        var h = handles();
        if (h == null) return null;
        try (var arena = Arena.ofConfined()) {
            var seg = arena.allocate(TERMIOS_BYTES, 8);
            int rc = (int) h.tcgetattr.invokeExact(fd, seg);
            if (rc != 0) return null;
            return seg.toArray(ValueLayout.JAVA_BYTE);
        } catch (Throwable t) {
            return null;
        }
    }

    /**
     * Switches {@code STDIN_FILENO} to raw mode ({@code cfmakeraw} + {@code VMIN=1, VTIME=0})
     * derived from {@code saved} (or a fresh {@code tcgetattr} if {@code saved} is null).
     *
     * @return true if raw mode was applied natively, false to fall back to {@code stty}
     */
    static boolean setRaw(byte[] saved) {
        return NATIVE_IMAGE && setRaw(STDIN_FILENO, saved);
    }

    static boolean setRaw(int fd, byte[] saved) {
        var base = saved != null ? saved : readTermios(fd);
        if (base == null || base.length != TERMIOS_BYTES) return false;
        var raw = makeRawBytes(base, Platform.isMacOS());
        return writeTermios(fd, raw);
    }

    /** Restores previously captured {@code struct termios} bytes onto {@code STDIN_FILENO}. */
    static boolean restoreTermios(byte[] saved) {
        return NATIVE_IMAGE && restoreTermios(STDIN_FILENO, saved);
    }

    static boolean restoreTermios(int fd, byte[] saved) {
        if (saved == null || saved.length != TERMIOS_BYTES) return false;
        return writeTermios(fd, saved);
    }

    private static boolean writeTermios(int fd, byte[] bytes) {
        var h = handles();
        if (h == null) return false;
        try (var arena = Arena.ofConfined()) {
            var seg = arena.allocate(TERMIOS_BYTES, 8);
            MemorySegment.copy(bytes, 0, seg, ValueLayout.JAVA_BYTE, 0, TERMIOS_BYTES);
            int rc = (int) h.tcsetattr.invokeExact(fd, TCSANOW, seg);
            return rc == 0;
        } catch (Throwable t) {
            return false;
        }
    }

    /** Applies POSIX raw-mode flags to a copy of {@code termios} bytes (package-private for tests). */
    static byte[] makeRawBytes(byte[] termios, boolean macOs) {
        var copy = termios.clone();
        var seg = MemorySegment.ofArray(copy);
        if (macOs) {
            long iflag = seg.get(ValueLayout.JAVA_LONG_UNALIGNED, 0);
            long oflag = seg.get(ValueLayout.JAVA_LONG_UNALIGNED, 8);
            long cflag = seg.get(ValueLayout.JAVA_LONG_UNALIGNED, 16);
            long lflag = seg.get(ValueLayout.JAVA_LONG_UNALIGNED, 24);
            iflag &= ~(0x1L | 0x2L | 0x8L | 0x20L | 0x40L | 0x80L | 0x100L | 0x200L);
            oflag &= ~0x1L;
            cflag = (cflag & ~(0x300L | 0x1000L)) | 0x300L;
            lflag &= ~(0x8L | 0x10L | 0x80L | 0x100L | 0x400L);
            seg.set(ValueLayout.JAVA_LONG_UNALIGNED, 0, iflag);
            seg.set(ValueLayout.JAVA_LONG_UNALIGNED, 8, oflag);
            seg.set(ValueLayout.JAVA_LONG_UNALIGNED, 16, cflag);
            seg.set(ValueLayout.JAVA_LONG_UNALIGNED, 24, lflag);
            copy[32 + 16] = 1; // VMIN
            copy[32 + 17] = 0; // VTIME
        } else {
            int iflag = seg.get(ValueLayout.JAVA_INT_UNALIGNED, 0);
            int oflag = seg.get(ValueLayout.JAVA_INT_UNALIGNED, 4);
            int cflag = seg.get(ValueLayout.JAVA_INT_UNALIGNED, 8);
            int lflag = seg.get(ValueLayout.JAVA_INT_UNALIGNED, 12);
            iflag &= ~(0x1 | 0x2 | 0x8 | 0x20 | 0x40 | 0x80 | 0x100 | 0x400);
            oflag &= ~0x1;
            cflag = (cflag & ~(0x30 | 0x100)) | 0x30;
            lflag &= ~(0x1 | 0x2 | 0x8 | 0x40 | 0x8000);
            seg.set(ValueLayout.JAVA_INT_UNALIGNED, 0, iflag);
            seg.set(ValueLayout.JAVA_INT_UNALIGNED, 4, oflag);
            seg.set(ValueLayout.JAVA_INT_UNALIGNED, 8, cflag);
            seg.set(ValueLayout.JAVA_INT_UNALIGNED, 12, lflag);
            copy[17 + 6] = 1; // VMIN
            copy[17 + 5] = 0; // VTIME
        }
        return copy;
    }
}
