package dev.incusspawn.command;

import dev.incusspawn.git.GitPreparation;
import dev.incusspawn.git.GitRemoteUtils;
import dev.incusspawn.util.Subprocess;

import java.net.URI;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.regex.Pattern;

/**
 * The repository an {@code isx workshop} hands to its instance (#3339): a remote the guest clones
 * through the proxy, a snapshot of a local checkout's commits ({@code git bundle}), or none.
 *
 * <p>The host never mounts the checkout and never copies a file from its working tree: a bundle
 * holds commits alone, so untracked and ignored files (a {@code .env}) stay on the host, and so do
 * changes not yet committed. A remote's URL is a network URL ({@link GitPreparation#isRemoteUrl})
 * with any credential in it removed, since the agent reads it.
 */
final class WorkshopRepo {

    private WorkshopRepo() {}

    /** How long one read of the checkout's Git may take. */
    private static final Duration GIT_READ_LIMIT = Duration.ofSeconds(10);
    /** The most of one Git read's output kept. */
    private static final int GIT_READ_OUTPUT = 4096;
    /** GitHub over SSH, which the guest has no key for: cloned over HTTPS, where the proxy adds the account. */
    private static final Pattern GITHUB_SCP = Pattern.compile("git@github\\.com:(.+)");
    /** A directory name for the clone: letters, digits, '.', '-' and '_', not starting with '.'. */
    private static final Pattern DIR_NAME = Pattern.compile("[A-Za-z0-9_-][A-Za-z0-9._-]{0,99}");

    /** What the instance gets. */
    sealed interface Choice {
        /** A label for the session's manifest and the brief: the URL, or what the snapshot is of. */
        String label();
        /** The directory in the guest's {@code ~/workspace} it is cloned into. */
        String dir();
    }

    /** A remote the guest clones, at {@code branch} when not null. */
    record Remote(String url, String branch, String dir) implements Choice {
        public String label() { return url; }
    }

    /** The commits of {@code checkout}'s {@code HEAD}, on {@code branch} when it is on one. */
    record Snapshot(Path checkout, String branch, String dir) implements Choice {
        public String label() { return "a snapshot of " + checkout.getFileName() + "'s commits"; }
    }

    /** The checkout the current directory is in, as Git reads it. */
    record Checkout(Path top, String originUrl, String branch, boolean pushed, boolean shallow) {}

    /**
     * {@code url} as the guest clones it, or null when it is no network URL: a credential in an
     * HTTPS URL removed, and GitHub over SSH made HTTPS.
     */
    static String cloneUrl(String url) {
        if (url == null) return null;
        var stripped = url.strip();
        var github = GITHUB_SCP.matcher(stripped);
        if (github.matches()) stripped = "https://github.com/" + github.group(1);
        else if (stripped.startsWith("ssh://git@github.com/")) stripped = "https://github.com/" + stripped.substring("ssh://git@github.com/".length());
        if (!GitPreparation.isRemoteUrl(stripped)) return null;
        if (stripped.startsWith("https://")) {
            try {
                var uri = URI.create(stripped);
                if (uri.getRawUserInfo() != null) {
                    var rebuilt = new URI(uri.getScheme(), null, uri.getHost(), uri.getPort(), uri.getPath(), uri.getQuery(), uri.getFragment());
                    stripped = rebuilt.toString();
                }
            } catch (IllegalArgumentException | java.net.URISyntaxException e) {
                return null;
            }
        }
        return GitPreparation.isRemoteUrl(stripped) ? stripped : null;
    }

    /** The directory a clone of {@code url} goes into: the repository's name, else {@code repo}. */
    static String dirFor(String url) {
        var name = GitRemoteUtils.repoNameFromUrl(url);
        return name != null && DIR_NAME.matcher(name).matches() ? name : "repo";
    }

    /** The checkout {@code dir} is in, or null when it is in none or Git cannot say. */
    static Checkout detect(Path dir) {
        var top = git(dir, "rev-parse", "--show-toplevel");
        if (top == null || top.isBlank()) return null;
        var topPath = Path.of(top);
        var origin = git(topPath, "config", "--get", "remote.origin.url");
        var branch = git(topPath, "symbolic-ref", "--short", "-q", "HEAD");
        // Pushed when the upstream is origin's branch of the same name, which the guest's clone
        // asks for, and HEAD is an ancestor of it or is it: origin then holds every commit
        var upstream = branch == null ? null : git(topPath, "rev-parse", "--abbrev-ref", "--symbolic-full-name", "@{u}");
        var pushed = ("origin/" + branch).equals(upstream)
                && "0".equals(git(topPath, "rev-list", "--count", "@{u}..HEAD"));
        var shallow = "true".equals(git(topPath, "rev-parse", "--is-shallow-repository"));
        return new Checkout(topPath, origin, branch, pushed, shallow);
    }

    /** The branch a remote clone checks out: the checkout's, when its upstream is origin's branch of that name. */
    static String remoteBranch(Checkout checkout) {
        return checkout.branch() != null && checkout.pushed() && validBranch(checkout.branch()) ? checkout.branch() : null;
    }

    /** Whether {@code branch} is safe to name on a command line: no option, no control character. */
    static boolean validBranch(String branch) {
        return branch != null && !branch.isEmpty() && !branch.startsWith("-")
                && branch.chars().noneMatch(c -> Character.isWhitespace(c) || Character.isISOControl(c));
    }

    /**
     * Writes a bundle of {@code checkout}'s {@code HEAD}, and its branch when it is on one, to
     * {@code bundle}; null on success, else why it failed. Git runs with the checkout's file system
     * monitor off, so it starts nothing the checkout's config names.
     */
    static String bundle(Snapshot snapshot, Path bundle) {
        var refs = snapshot.branch() != null ? List.of("HEAD", "refs/heads/" + snapshot.branch()) : List.of("HEAD");
        var command = new java.util.ArrayList<>(List.of("git", "-c", "core.fsmonitor=false", "-C", snapshot.checkout().toString(),
                "bundle", "create", "--quiet", bundle.toString()));
        command.addAll(refs);
        var outcome = Subprocess.command(command)
                .unbounded("a bundle of a large history takes as long as Git needs")
                .noInput().capture(GIT_READ_OUTPUT, GIT_READ_OUTPUT)
                .run();
        if (outcome instanceof Subprocess.Outcome.Exited exited) {
            if (exited.code() == 0) return null;
            var err = exited.out().stderr().toString();
            return err.isEmpty() ? "git bundle exited with " + exited.code() : err;
        }
        return "git bundle did not finish";
    }

    /** The shell, run as the agent, that clones {@code choice} into {@code ~/workspace}, from the bundle on stdin for a snapshot. */
    static String guestScript(Choice choice) {
        var target = "\"$HOME/workspace/" + choice.dir() + "\"";
        return switch (choice) {
            case Remote remote -> "mkdir -p \"$HOME/workspace\" && git clone --quiet"
                    + (remote.branch() != null ? " --branch " + dev.incusspawn.incus.Container.shellQuote(remote.branch()) : "")
                    + " -- " + dev.incusspawn.incus.Container.shellQuote(remote.url()) + " " + target;
            case Snapshot snapshot -> "set -e; mkdir -p \"$HOME/workspace\"; b=$(mktemp \"$HOME/.isx-workshop-XXXXXX.bundle\"); "
                    + "trap 'rm -f \"$b\"' EXIT; cat > \"$b\"; git clone --quiet"
                    + (snapshot.branch() != null ? " --branch " + dev.incusspawn.incus.Container.shellQuote(snapshot.branch()) : "")
                    + " -- \"$b\" " + target + "; git -C " + target + " remote remove origin";
        };
    }

    private static String git(Path dir, String... args) {
        var command = new java.util.ArrayList<>(List.of("git", "-c", "core.fsmonitor=false", "-C", dir.toString()));
        command.addAll(List.of(args));
        var outcome = Subprocess.command(command)
                .timeout(GIT_READ_LIMIT).noInput().capture(GIT_READ_OUTPUT, 0)
                .run();
        if (!(outcome instanceof Subprocess.Outcome.Exited exited) || exited.code() != 0
                || exited.out().stdoutBytes() > GIT_READ_OUTPUT) return null;
        var out = exited.out().stdout().forParsing().strip();
        return out.isEmpty() ? null : out;
    }
}
