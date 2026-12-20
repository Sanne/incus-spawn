package dev.incusspawn.tailscale;

import dev.incusspawn.config.Jjq;
import dev.incusspawn.tailscale.TailscaleUnavailable.Reason;
import dev.incusspawn.util.Subprocess;
import dev.incusspawn.util.Subprocess.Outcome;
import io.hyperfoil.tools.jjq.value.JqValue;

import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Optional;

/**
 * The host's Tailscale on macOS through the App Store {@code Tailscale.app}'s bundled CLI, which
 * reaches the app's network extension without a macOS permission prompt.
 *
 * <p>Every question is one process start: {@code status --json}, {@code whois --json} and
 * {@code cert} with both files written to stdout, so the key never reaches a file. The JSON is
 * the LocalAPI's own, read by {@link LocalApiClient}'s parsers.
 */
final class AppStoreCliClient implements TailscaleClient {

    /** Where the App Store installs Tailscale.app. */
    static final Path APP = Path.of("/Applications/Tailscale.app");

    // A status and a whois come straight from memory, plus a process start.
    static final Duration QUICK = LocalApiClient.QUICK;
    // Issuing a certificate runs an ACME exchange with Let's Encrypt.
    static final Duration ISSUE = LocalApiClient.ISSUE;
    // Far above any answer isx asks for (status without peers, one certificate chain).
    private static final int MAX_OUTPUT = 4 * 1024 * 1024;
    private static final int MAX_ERRORS = 16 * 1024;

    private final Path cli;
    private final Duration quick;
    private final Duration issue;

    AppStoreCliClient(Path cli, Duration quick, Duration issue) {
        this.cli = cli;
        this.quick = quick;
        this.issue = issue;
    }

    /** The bundled CLI of {@code app}, the app's own executable run with arguments. */
    static Path cliOf(Path app) {
        return app.resolve("Contents/MacOS/Tailscale");
    }

    /**
     * Whether {@code app} came from the App Store: only that build carries a receipt. The
     * standalone build reaches its LocalAPI another way and is not this client's.
     */
    static boolean isAppStoreBuild(Path app) {
        return Files.isRegularFile(app.resolve("Contents/_MASReceipt/receipt"));
    }

    static AppStoreCliClient macOs() {
        return new AppStoreCliClient(cliOf(APP), QUICK, ISSUE);
    }

    @Override
    public TailscaleStatus status() throws TailscaleUnavailable {
        return LocalApiClient.parseStatus(json(run("status", quick, "status", "--json", "--peers=false"), "status"));
    }

    @Override
    public Optional<TailscaleCaller> whois(InetAddress address) throws TailscaleUnavailable {
        Outcome.Exited exited = start("whois", quick, "whois", "--json", address.getHostAddress());
        if (exited.code() != 0) {
            // The CLI turns LocalAPI's 404 into an error of its own words, which changed over time.
            var errors = exited.out().stderr().toLowerCase(Locale.ROOT);
            if (errors.contains("peer not found") || errors.contains("no match for")) return Optional.empty();
            throw failed("whois", exited);
        }
        return Optional.of(LocalApiClient.parseWhois(json(exited, "whois")));
    }

    /**
     * Always {@link CertState#UNKNOWN}: isx reads no {@code cert-status} through the CLI, so it takes
     * the name as published, as with a tailscaled that predates it.
     */
    @Override
    public CertState certState(String domain) throws TailscaleUnavailable {
        LocalApiClient.checkedDomain(domain);
        return CertState.UNKNOWN;
    }

    @Override
    public TailscaleCertificate certificate(String domain) throws TailscaleUnavailable {
        var exited = run("cert", issue, "cert", "--cert-file=-", "--key-file=-", LocalApiClient.checkedDomain(domain));
        try {
            return TailscaleCertificate.fromPemPair(exited.out().stdout().getBytes(StandardCharsets.US_ASCII));
        } catch (GeneralSecurityException | IllegalArgumentException e) {
            throw new TailscaleUnavailable(Reason.FAILED, "isx could not read the certificate: " + e.getMessage(), e);
        }
    }

    /** Runs the CLI and wants exit 0. */
    private Outcome.Exited run(String what, Duration limit, String... args) throws TailscaleUnavailable {
        var exited = start(what, limit, args);
        if (exited.code() != 0) throw failed(what, exited);
        return exited;
    }

    /** Runs the CLI with {@code args}: an exit, whatever its code, or why there was none. */
    private Outcome.Exited start(String what, Duration limit, String... args) throws TailscaleUnavailable {
        if (!Files.isExecutable(cli)) throw new TailscaleUnavailable(Reason.NOT_INSTALLED, cli + " is missing");
        var command = new ArrayList<String>(args.length + 1);
        command.add(cli.toString());
        command.addAll(List.of(args));
        // The app's one executable is its window too, and guesses which from a shell's variables (TERM, SHLVL),
        // which the proxy under launchd does not have: say it is the CLI.
        var outcome = Subprocess.command(command).timeout(limit).noInput().capture(MAX_OUTPUT, MAX_ERRORS)
                .env("TAILSCALE_BE_CLI", "1").run();
        return switch (outcome) {
            case Outcome.Exited exited when exited.out().truncated() -> throw new TailscaleUnavailable(Reason.FAILED,
                    exited.out().stdoutBytes() > MAX_OUTPUT
                            ? what + " answered more than " + MAX_OUTPUT + " bytes"
                            : what + " printed more than " + MAX_ERRORS + " bytes of errors");
            case Outcome.Exited exited -> exited;
            case Outcome.TimedOut t ->
                    throw new TailscaleUnavailable(Reason.UNREACHABLE, what + ": no answer within " + limit.toSeconds() + " s");
            case Outcome.Cancelled c -> throw new TailscaleUnavailable(Reason.FAILED, what + " was cancelled");
            case Outcome.Interrupted i -> throw new TailscaleUnavailable(Reason.FAILED, what + " was interrupted");
            case Outcome.FailedToStart f ->
                    throw new TailscaleUnavailable(Reason.NOT_INSTALLED, cli + ": " + f.cause().getMessage(), f.cause());
        };
    }

    private static JqValue json(Outcome.Exited exited, String what) throws TailscaleUnavailable {
        try {
            return Jjq.parseForeign(exited.out().stdout().getBytes(StandardCharsets.UTF_8), "Tailscale's " + what);
        } catch (IllegalArgumentException e) {
            throw new TailscaleUnavailable(Reason.FAILED, e.getMessage(), e);
        }
    }

    /**
     * A failed run: unreachable when the CLI says it found no Tailscale to ask (the app is not
     * running), otherwise failed with the CLI's first line that is not a warning. It warns before
     * the error, about a version unlike the daemon's after an update for one.
     */
    private static TailscaleUnavailable failed(String what, Outcome.Exited exited) {
        var errors = exited.out().stderr();
        var said = errors.lines().filter(l -> !l.isBlank() && !l.startsWith("Warning: ")).findFirst().orElse(errors);
        var line = LocalApiClient.firstLine(said.getBytes(StandardCharsets.UTF_8));
        var lower = errors.toLowerCase(Locale.ROOT);
        if (lower.contains("failed to connect") || lower.contains("is tailscale running")) {
            return new TailscaleUnavailable(Reason.UNREACHABLE, line);
        }
        return new TailscaleUnavailable(Reason.FAILED, what + " exited " + exited.code() + " " + line);
    }
}
