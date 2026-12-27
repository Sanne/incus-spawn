package dev.incusspawn.proxy;

import dev.incusspawn.OwnDirectory;
import dev.incusspawn.Environment;
import dev.incusspawn.incus.Metadata;
import dev.incusspawn.util.HostFile;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/** Stable credential proofs, independent of the rotating MCP/host-service secret. */
public final class CredentialProof {
    private static final Pattern HEX_64 = Pattern.compile("[0-9a-f]{64}");
    public static final String GUEST_PATH = "/run/isx/credential-secret";
    public static final String FILE_ENV_VAR = "ISX_CREDENTIAL_SECRET_FILE";
    public static final String DELIVERY_ENV = "ISX_CREDENTIAL_SECRET";

    private CredentialProof() {}

    /** Public generation identifiers are safe in metadata; only the host key can derive a seed. */
    public record Seed(String generation, String secret) {
        @Override public String toString() { return "CredentialProof.Seed[redacted]"; }
    }

    public static Seed fresh() { return derive(InstanceSecret.generate(), true); }

    /** Empty means an upgrade or a revoked build; a lost host key never silently rotates an existing grant. */
    public static Seed retain(String generation) {
        return generation == null || generation.isBlank() ? fresh() : derive(generation, false);
    }

    /** A replaced host key must not silently rotate every other instance when it next starts. */
    public static Seed retain(String generation, String verifierStamp) {
        var seed = retain(generation);
        for (var verifier : ProofVerifier.parse(verifierStamp).entrySet()) {
            if (!ProofVerifier.matches(ProofToken.derive(seed.secret(), verifier.getKey()), verifier.getValue())) {
                throw new IllegalStateException("Credential proof host key does not match this instance; restore it or run 'isx account reset-proofs <instance>'");
            }
        }
        return seed;
    }

    public static void stampInto(Map<String, String> updates, Seed seed, List<ProofToken.Placeholder> placeholders) {
        updates.put(Metadata.INSTANCE_PROOF_ID, seed.generation());
        updates.put(Metadata.INSTANCE_PROOF_SHA256, ProofVerifier.stamp(seed.secret(), placeholders));
    }

    public static Path keyFile() { return Environment.configDir().resolve("credential-proofs/host.key"); }

    public static dev.incusspawn.util.HostLock lock(String instance) {
        return dev.incusspawn.util.HostLock.acquire(lockFile(instance),
                "updating credential proofs for " + instance,
                waiting -> dev.incusspawn.Warnings.warn(dev.incusspawn.util.TerminalText.lines(waiting)));
    }

    /** The file {@link #lock} takes (public for the test of the reset, in another package). */
    public static Path lockFile(String instance) {
        return Environment.lockDir().resolve("credential-proofs")
                .resolve(dev.incusspawn.tool.ToolDef.sha256hex(instance) + ".lock");
    }

    /**
     * A reset invalidates prefetched listings before changing Incus. This is only a hint to
     * re-read authoritative metadata, never an authorization source. Keep the marker even if
     * the reset fails: a crash between the two writes must not leave an old listing usable.
     */
    public static void invalidate(String generation) {
        // A malformed generation never authorized a proof; reset must still be able to repair it.
        if (generation == null || !HEX_64.matcher(generation).matches()) return;
        var marker = invalidationFile(generation);
        try {
            Files.createDirectories(marker.getParent());
            try {
                Files.createFile(marker);
            } catch (java.nio.file.FileAlreadyExistsException alreadyInvalidated) {
                // A retry keeps the same invalidation; never follow or overwrite an existing entry.
            }
        } catch (java.io.IOException e) {
            throw new IllegalStateException("Cannot invalidate prefetched credential proofs", e);
        }
    }

    public static boolean invalidated(String generation) {
        return generation != null && !generation.isBlank()
                && !Files.notExists(invalidationFile(generation), LinkOption.NOFOLLOW_LINKS);
    }

    private static Path invalidationFile(String generation) {
        if (!HEX_64.matcher(generation).matches()) throw new IllegalStateException("Invalid credential proof generation; reset the instance's proofs");
        return Environment.lockDir().resolve("credential-proofs/invalidated").resolve(generation);
    }

    private static Seed derive(String generation, boolean createKey) {
        if (!HEX_64.matcher(generation).matches()) throw new IllegalStateException("Invalid credential proof generation; reset the instance's proofs");
        try {
            var configDir = Environment.configDir();
            OwnDirectory.create(configDir);
            configDir = configDir.toRealPath();
            var uid = HostRouteSecret.ownUid(configDir);
            var file = configDir.resolve("credential-proofs/host.key");
            var dir = HostRouteSecret.ownerOnlyDirectory(configDir, file.getParent(), uid, uid);
            if (HostFile.isAbsent(file)) {
                if (!createKey) throw new IllegalStateException("Credential proof host key is missing; restore it or run 'isx account reset-proofs <instance>'");
                HostRouteSecret.create(dir, file);
            }
            var key = HostRouteSecret.read(file, uid);
            if (!HEX_64.matcher(key).matches()) throw new IllegalStateException("Credential proof host key is invalid");
            var mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(HexFormat.of().parseHex(key), "HmacSHA256"));
            return new Seed(generation, HexFormat.of().formatHex(mac.doFinal(
                    ("isx-credential-proof-seed:" + generation).getBytes(StandardCharsets.US_ASCII))));
        } catch (java.io.IOException | java.security.GeneralSecurityException e) {
            throw new IllegalStateException("Cannot use credential proof host key: " + e.getMessage(), e);
        }
    }
}
