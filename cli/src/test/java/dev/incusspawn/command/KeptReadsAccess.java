package dev.incusspawn.command;

import java.time.Instant;

/** Keeps a guest's answer as its last reading, for tests outside this package. */
public final class KeptReadsAccess {
    private KeptReadsAccess() {}

    /** As the read before a stop keeps it, with no {@code last_used_at} recorded. */
    public static void put(KeptReads kept, String name, String incarnation, String output, Instant at) {
        kept.put(name, incarnation, new GuestRead.Answer(0, output, false, at).of(true, null));
    }

    /** As a read while the instance ran keeps it, of an instance whose {@code last_used_at} was {@code lastUsed}. */
    public static void putLive(KeptReads kept, String name, String incarnation, String output, Instant at, String lastUsed) {
        kept.put(name, incarnation, new GuestRead.Answer(0, output, false, at).of(false, lastUsed));
    }

    /** A reading of {@code output}, made at {@code at}. */
    public static GuestRead parsed(String output, Instant at) {
        return new GuestRead.Answer(0, output, false, at).parsed();
    }
}
