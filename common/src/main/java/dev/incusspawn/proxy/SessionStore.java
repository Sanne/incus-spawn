package dev.incusspawn.proxy;

import dev.incusspawn.OwnDirectory;
import dev.incusspawn.config.Jjq;
import dev.incusspawn.util.FileLocks;
import dev.incusspawn.util.HostFile;
import io.hyperfoil.tools.jjq.value.JqNumber;
import io.hyperfoil.tools.jjq.value.JqObject;
import io.hyperfoil.tools.jjq.value.JqString;
import io.hyperfoil.tools.jjq.value.JqValue;
import io.hyperfoil.tools.jjq.value.JqValues;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Supplier;

/**
 * The host's copy of a sign-in session a guest's tool would otherwise keep itself: one file per
 * account of a credential namespace, under {@code ~/.config/incus-spawn/<namespace>/<account>/session.json},
 * readable by the user only. {@link ChatGptSessionStore} holds Codex's ChatGPT sessions (#1332)
 * and {@link GoogleSessionStore} Antigravity's Google sign-ins (#2443); what differs between them
 * is the tokens a session holds, which each subclass encodes.
 *
 * <h3>One writer at a time, and only for the session it read</h3>
 * A provider may rotate the refresh token on every refresh and reject a reused one, so a write
 * that lands on the wrong session loses it. Every write therefore takes the account's lock -- an
 * in-process lock and a {@code flock} on {@code <account>/lock}, which the CLI shares -- and a
 * refresh {@link #commit commits} only if the file still holds the session id and generation the
 * refresh started from. A sign-in again changes the id; removal deletes the file. Either way a
 * late refresh is told so, and the proxy never creates a session file by refreshing: only a
 * sign-in does.
 *
 * <h3>The window atomic replacement cannot close</h3>
 * Between the provider answering a refresh and the commit's {@code fsync}, the new tokens exist
 * only in that answer. {@link #beginRefresh} records the attempt first, so a proxy that dies in
 * between leaves {@code refreshing} behind and the next start knows the session may need a new
 * sign-in.
 *
 * <p>Every method blocks on the file system: the proxy calls them off the event loop.
 *
 * @param <T> the tokens of one session, a record whose {@code toString} redacts them
 */
public abstract class SessionStore<T> {

    /**
     * One account's session.
     *
     * @param refreshing when an unfinished refresh started, or null: set by {@link #beginRefresh}
     */
    public record Session<T>(String account, String sessionId, long generation, T tokens, Instant refreshing) {
        Session<T> withRefreshing(Instant started) {
            return new Session<>(account, sessionId, generation, tokens, started);
        }

        /** The session after a committed refresh: the next generation, nothing in flight. */
        Session<T> next(T refreshed) {
            return new Session<>(account, sessionId, generation + 1, refreshed, null);
        }
    }

    /** What became of a refresh's tokens. */
    public enum Commit {
        /** Written: the file held the session and generation the refresh started from. */
        COMMITTED,
        /** Discarded: the account signed in again, or another refresh landed first. */
        SUPERSEDED,
        /** Discarded: the session is gone, e.g. the account was removed. */
        GONE
    }

    private static final int MAX_SESSION_BYTES = 1024 * 1024;
    private static final Map<Path, ReentrantLock> LOCKS = new ConcurrentHashMap<>();

    /** A decoded session, kept while one look at its file still says what it said when it was read. */
    private record CachedSession<T>(OwnDirectory.FileFacts facts, Session<T> session) {}

    private final Supplier<Path> root;
    private final Map<Path, CachedSession<T>> readCache = new ConcurrentHashMap<>();
    /** The clock a decoded session's settling is judged on. */
    private final Supplier<Instant> now;

    /**
     * How long a file's change time must lie in the past before its decoded session is kept. A
     * file system stamps times at a coarse tick (a jiffy, or a second on some), so a file written
     * in the same tick, even on a reused inode, can show the very same four facts.
     */
    static final java.time.Duration SETTLED = java.time.Duration.ofSeconds(2);

    protected SessionStore(Supplier<Path> root) {
        this(root, Instant::now);
    }

    /** A store that judges settling on {@code now}, for a test to set. */
    SessionStore(Supplier<Path> root, Supplier<Instant> now) {
        this.root = root;
        this.now = now;
    }

    /** The tokens as the file holds them. */
    protected abstract JqObject encode(T tokens);

    /** The tokens read back from {@code node}, the file's {@code tokens} object. */
    protected abstract T decode(JqValue node);

    /**
     * {@code account}'s session, or null when it has none.
     *
     * <p>Every call checks the directories and the file as {@link #verifyFile} does. It returns the
     * session it decoded last while the file's identity, mtime, change time and size are those it
     * had then, without opening the file again (design/proxy.md "The session").
     */
    public Session<T> read(String account) {
        return readInternal(account, true);
    }

    /** {@code account}'s session read from its file, for a write that must start from what the file holds. */
    private Session<T> readUncached(String account) {
        return readInternal(account, false);
    }

    private Session<T> readInternal(String account, boolean useCache) {
        var file = file(account);
        var dir = file.getParent();
        var rootDir = root.get();
        String text;
        OwnDirectory.CheckedFile checked;
        try {
            if (Files.isSymbolicLink(rootDir)) throw new IOException(OwnDirectory.isALink(rootDir, "isx"));
            if (HostFile.isAbsent(rootDir)) return forget(file);
            if (Files.isSymbolicLink(dir)) throw new IOException(OwnDirectory.isALink(dir, "isx"));
            if (HostFile.isAbsent(dir)) return forget(file);
            if (HostFile.isAbsent(file)) return forget(file);
            var uid = HostRouteSecret.ownUid(rootDir);
            checked = verifyFile(rootDir, dir, file, uid);
            if (useCache) {
                var hit = readCache.get(file);
                if (hit != null && hit.facts().equals(checked.facts())) return hit.session();
            }
            text = new String(checked.read(), StandardCharsets.UTF_8);
        } catch (NoSuchFileException e) {
            return forget(file);
        } catch (IOException e) {
            forget(file);
            throw new UncheckedIOException(e);
        }
        JqValue rootNode;
        try {
            rootNode = JqValues.parseStrict(text);
        } catch (IllegalArgumentException e) {
            // Not the cause: its message quotes the file, which holds the session's tokens
            throw new IllegalStateException("Malformed session file: " + file + ": " + Jjq.brief(e));
        }
        var sessionId = rootNode.pathText("session_id", "");
        var refreshing = rootNode.pathText("refreshing", "");
        if (!SessionNames.isValid(sessionId)) throw new IllegalStateException("Malformed session file: " + file);
        var session = new Session<>(account, sessionId, rootNode.path("generation").asLong(0),
                decode(rootNode.path("tokens")), refreshing.isEmpty() ? null : Instant.parse(refreshing));
        var facts = checked.facts();
        if (useCache && facts.fileKey() != null && facts.changed() != null
                && facts.changed().toInstant().isBefore(now.get().minus(SETTLED))) {
            try {
                // kept only when the file did not change while it was read
                if (facts.equals(OwnDirectory.verifyOwnerOnly(file, null, MAX_SESSION_BYTES, "isx").facts())) {
                    readCache.put(file, new CachedSession<>(facts, session));
                }
            } catch (IOException changed) {
                // gone or replaced since: the next read looks again
            }
        }
        return session;
    }

    /** Drops what was decoded from {@code file}, which is gone or refused: null, as for no session. */
    private Session<T> forget(Path file) {
        readCache.remove(file);
        return null;
    }

    /**
     * That {@code file} may be read: both directories {@code uid}'s and writable by nobody else,
     * the file a regular one of theirs readable by them alone ({@link OwnDirectory#verifyOwnerOnly}),
     * judged without following a link and without opening it.
     */
    static OwnDirectory.CheckedFile verifyFile(Path rootDir, Path accountDir, Path file, Integer uid) throws IOException {
        try {
            OwnDirectory.require(rootDir, uid, uid, "isx");
            OwnDirectory.require(accountDir, uid, null, "isx");
            return OwnDirectory.verifyOwnerOnly(file, uid, MAX_SESSION_BYTES, "isx");
        } catch (OwnDirectory.NotOwn e) {
            throw new IOException(file + " " + e.getMessage(), e);
        }
    }

    /**
     * Signs {@code account} in with {@code tokens} as a new session, replacing any it had: a new
     * session id, so every proof made for the previous one stops working.
     */
    public Session<T> create(String account, T tokens) {
        return locked(account, () -> {
            var previous = readUncached(account);
            var session = new Session<>(account, UUID.randomUUID().toString(),
                    previous == null ? 0 : previous.generation() + 1, tokens, null);
            write(session);
            return session;
        });
    }

    /** Removes {@code account}'s session. A refresh still in flight then finds it {@link Commit#GONE}. */
    public void remove(String account) {
        locked(account, () -> {
            var file = file(account);
            readCache.remove(file);
            try {
                HostFile.delete(file).under(root.get()).ifPresent();
                // Best effort: the session is gone, and a leftover is tried again by the next save
                try {
                    removeTemporaries(file);
                } catch (IOException leftover) {
                    // kept until then
                }
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
            return null;
        });
    }

    /**
     * Moves {@code from}'s session to {@code to}, as an account rename does, keeping its id and
     * generation so what was made for it still works. Replaces a session {@code to} had, which
     * only an account removed under that name could have left. A refresh of {@code from} still
     * in flight then finds it {@link Commit#GONE}.
     *
     * @return whether {@code from} had a session
     */
    public boolean move(String from, String to) {
        file(from);
        file(to);
        if (from.equals(to)) {
            return locked(from, () -> readUncached(from) != null);
        }
        var first = from.compareTo(to) < 0 ? from : to;
        var second = from.compareTo(to) < 0 ? to : from;
        return locked(first, () -> locked(second, () -> {
            var session = readUncached(from);
            if (session == null) return false;
            write(new Session<>(to, session.sessionId(), session.generation(), session.tokens(), session.refreshing()));
            var fromFile = file(from);
            readCache.remove(fromFile);
            try {
                HostFile.delete(fromFile).under(root.get()).ifPresent();
                // Best effort: the session is gone, and a leftover is tried again by the next save
                try {
                    removeTemporaries(fromFile);
                } catch (IOException leftover) {
                    // kept until then
                }
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
            return true;
        }));
    }

    /**
     * Records that a refresh of {@code session} is about to be sent, if the file still holds it;
     * returns whether it does. The record outlives a crash between the provider's answer and the commit.
     */
    public boolean beginRefresh(Session<T> session) {
        return locked(session.account(), () -> {
            var current = readUncached(session.account());
            if (!sameSession(current, session)) return false;
            write(current.withRefreshing(Instant.now()));
            return true;
        });
    }

    /** Clears the record of an unfinished refresh of {@code session} that the provider refused or, for Google, never answered. */
    public void abandonRefresh(Session<T> session) {
        locked(session.account(), () -> {
            var current = readUncached(session.account());
            if (sameSession(current, session) && current.refreshing() != null) {
                write(current.withRefreshing(null));
            }
            return null;
        });
    }

    /**
     * Writes the tokens a refresh of {@code session} returned, only if the file still holds that
     * session at that generation; the new generation is one higher.
     */
    public Commit commit(Session<T> session, T refreshed) {
        return locked(session.account(), () -> {
            var current = readUncached(session.account());
            if (current == null) return Commit.GONE;
            if (!sameSession(current, session)) return Commit.SUPERSEDED;
            write(current.next(refreshed));
            return Commit.COMMITTED;
        });
    }

    private static <T> boolean sameSession(Session<T> current, Session<T> expected) {
        return current != null && current.sessionId().equals(expected.sessionId())
                && current.generation() == expected.generation();
    }

    Path file(String account) {
        if (!SessionNames.isValid(account)) throw new IllegalArgumentException("Not a valid account name: " + account);
        return root.get().resolve(account).resolve("session.json");
    }

    private void write(Session<T> session) {
        var json = JqObject.builder(4)
                .put("session_id", JqString.of(session.sessionId()))
                .put("generation", JqNumber.of(session.generation()))
                .put("tokens", encode(session.tokens()));
        if (session.refreshing() != null) json.put("refreshing", JqString.of(session.refreshing().toString()));
        var target = file(session.account());
        readCache.remove(target);
        writeAtomically(target, json.build().toJsonString());
    }

    /**
     * Replaces {@code file} with {@code content}, owner-only and durably, so a crash leaves either
     * the old file or the new one. Its directory exists: {@link #locked} made it, and a link at the
     * name is replaced rather than followed.
     */
    private static void writeAtomically(Path file, String content) {
        try {
            try {
                removeTemporaries(file);
            } catch (IOException leftover) {
                // Best effort: a leftover that cannot go must not stop the save, and the next one tries again
            }
            HostFile.at(file).durable().notFollowingLinks().ownerOnly().replace(content);
        } catch (HostFile.Failure e) {
            // Its message names the file and the fix; the class name in front of it helps nobody
            throw new UncheckedIOException(e.getMessage(), e);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /**
     * The temporary copies of {@code file} a save cut off by a crash left beside it, each holding
     * the session's tokens. Called holding the account's lock, so no save of this account is under
     * way; never through a link, which a pattern listing does not follow into.
     */
    private static void removeTemporaries(Path file) throws IOException {
        var dir = file.getParent();
        if (!Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS)) return;
        // The one name an earlier isx gave its temporary copy
        HostFile.delete(dir.resolve(file.getFileName() + ".tmp")).under(dir).ifPresent();
        HostFile.removeLeftovers(file);
    }

    /** Runs {@code action} holding {@code account}'s lock, in this process and on the file. */
    private <R> R locked(String account, Supplier<R> action) {
        var dir = file(account).getParent();
        var rootDir = root.get();
        var lock = LOCKS.computeIfAbsent(dir, d -> new ReentrantLock());
        lock.lock();
        try {
            if (Files.isSymbolicLink(rootDir)) throw new IOException(OwnDirectory.isALink(rootDir, "isx"));
            // 0700, as any missing directory on the way: other users must not list which accounts hold a session
            OwnDirectory.createPrivate(dir);
            var uid = HostRouteSecret.ownUid(rootDir);
            var lockFile = dir.resolve("lock");
            try {
                OwnDirectory.require(rootDir, uid, uid, "isx");
                OwnDirectory.require(dir, uid, null, "isx");
                // Its mode is not checked: it holds nothing, and older ones have the umask's
                if (Files.exists(lockFile, LinkOption.NOFOLLOW_LINKS)) OwnDirectory.requireOwnFile(lockFile, uid, "isx");
            } catch (OwnDirectory.NotOwn e) {
                throw new IOException(lockFile + " " + e.getMessage(), e);
            }
            try (var channel = FileChannel.open(lockFile, StandardOpenOption.CREATE, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS);
                 var ignored = FileLocks.lock(channel, false)) {
                return action.get();
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        } finally {
            lock.unlock();
        }
    }
}
