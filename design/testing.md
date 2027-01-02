# Testing

How isx is tested without and with a real Incus.

**Unit tests** (`mvn test`, no Incus needed):
- `ToolDefTest` — YAML tool parsing, fingerprinting, composite fingerprints with transitive dependencies
- `ToolDefLoaderTest` — resolution order (builtins, user overrides, unknown tools)
- `YamlToolSetupTest` — execution order with mocked Container
- `ImageDefTest` — image definition loading, parent chain, descriptions, fingerprinting
- `BuildCommandTest` — `.claude.json` trust configuration, skill deduplication across inheritance chains, agent context collection (notes root-first, ancestor repos), shell quoting, GitHub URL parsing
- `AgentContextGeneratorTest` — generated agent instructions content: preamble, empty-section omission, note ordering, heredoc-marker neutralization
- `GitRemoteUtilsTest` — URL normalization (SSH/HTTPS/case), protocol-lenient matching, reference device naming (hash-based, truncation, collision resistance), host repo matching across multiple remotes
- `IncusApiTest` — REST API request/response parsing, exec body format, default exec environment, LOGIN_PATH_PREFIX
- `InstanceLifecycleRequestBudgetTest` — exact Incus round-trip counts for the start/shell/branch flows (see "Request budgets" below)
- `ActionResolverRequestBudgetTest` — the same for building an action context, paid before every `isx run` action
- `StartRequestBudgetTest` — the same for `isx start` of a stopped and of a running container, through the command with the proxy's real health check, a stopped container's readiness exec left out
- `HelpChatModalTest` — the TUI's AI Help dialog, rendered headlessly and compared against golden text snapshots (see below), plus its key handling

CI runs them on Linux (`unit-tests`) and on an arm64 macOS runner (`unit-tests-macos`) on every PR.
A test that leans on GNU tools or Linux kernel behaviour fails on a Mac, and with only release builds on macOS, eight such tests failed on every Mac without CI noticing (#970).
A test that genuinely needs Linux skips with `assumeTrue(Platform.isLinux())` and a reason.
Intel Macs are not covered: arm64 is what Mac users run, and macOS runners are scarce and, where billed, cost several times Linux ones (#974).

**The Git tests are paced by process starts on macOS.**
`GitPreparationTest` ran some 4,500 Git processes, which came to about 27 ms each on a macOS runner, 83 ms on a slow one and 8 ms on Linux.
On the slow runner it took 373 s instead of 122 s, and `unit-tests-macos` overran its 20-minute timeout with every test passed (#1839).
So `GitTestUtils.releasesFixture` builds its repository once per JVM and copies it, which saves fifteen Git processes per test.
`GitPreparationTest` also runs its tests concurrently (`@Execution(CONCURRENT)`): each owns its directories, cache root and Git server, and the process-wide lease and lock maps it reaches are keyed by path.
The methods carry the annotation, not the class: a concurrent class runs beside every other class in the module.
Its Git processes then inherit stub scripts other tests are still writing, and a stub's exec fails with ETXTBSY (#1846).
Under dash that failure is silent, since the shell runs the host's command of the same name instead.
`ConcurrentTestClassesTest` refuses a class-level `@Execution(CONCURRENT)` in `common`.
`common`'s surefire configuration enables JUnit's parallel execution for that, with every other class still running one test at a time.
`GitTestServer` holds its listening socket and serves each connection with `git daemon --inetd`, since a port released for a daemon to bind could be taken by a concurrent test first.
Four run at a time, and on three CPUs the class takes 10 s instead of 36 s.
The suite kept growing, and by November 2026 green runs on `macos-15` took 16 to 19 minutes, so a 20-minute limit cancelled runs with every test passed.
So `unit-tests-macos` and its fallback were given 30 minutes, which still stops a hung run (#1839).
A retried checkout can add about 15 minutes before the tests start, so they now have 45 (#3417).
A class added to the concurrent set must share no state between its tests: no bound `Output`, system property or fixed port.

**A docs-only change runs the docs gates** (#1960).
`test-integration.yml` runs no test for a change to root Markdown, `docs/`, `site/`, `design/` or `.claude/` alone, which keeps its Incus jobs off such a change ("CI runs the jobs a change can affect").
So the tests guarding those files would not run on such a change, and one breaking them would merge green.
The next code PR would then fail on a test it did not touch.
`docs-gates.yml` runs on exactly those paths and runs only the tests tagged `docs`, in `common` and `cli`, in well under a minute.
A test that reads the repository's own docs carries `@Tag("docs")`, on its class or on the methods that do.
`DocsGatesWorkflowTest` holds both halves: the paths equal those `test-integration.yml` runs no test for, and a test source naming a repository doc is tagged.

**An artifact upload that other jobs need is retried once.**
A hosted runner now and then times out reaching GitHub's artifact service (`CreateArtifact: ETIMEDOUT`), failing a job whose build had passed, and every job downloading its artifact with it (#1672).
`actions/upload-artifact` has no retry input, and its client does not retry a network error such as `ETIMEDOUT`.
So deliverable uploads go through the local composite action `.github/actions/upload-artifact-retry`.
Its first attempt continues on error, and a second one with `overwrite: true` runs only when it failed, 15 seconds later, replacing any partial artifact under that name.
The second does not continue on error, so two failures still fail the job, and one timeout costs a retry rather than a re-run.
A local action keeps the pair in one place with no third-party dependency in the release path.
Diagnostic uploads keep a single attempt, since nothing downloads them.
`WorkflowArtifactUploadRetryTest` checks both the action and that no deliverable upload bypasses it.

**Every checkout is retried once.**
A hosted runner has failed to reach github.com for all three of `actions/checkout`'s own fetches, about two minutes each, failing the job before it ran anything (#3417).
So every `actions/checkout` step continues on error, and a short pause and a second checkout with the same pinned action and the same inputs run only when it failed.
A local composite action cannot hold the pair, since its file reaches the runner only through the checkout, so each workflow writes the three steps out.
A step's own `if:` is kept on its pause and retry, so a gated job's steps all still read the gate.
The retry does not continue on error, so two failures still fail the job.
A job that checks out has a time limit both attempts fit in, or the limit would end it before the retry runs.
`release.yml` fetches the run's commit with `git fetch`, which retries nothing, so each of its checkouts runs the fetch in a loop that pauses between tries.
The retry gives up when the route stays down for longer than its attempts last, and then the job still has to be re-run.
`WorkflowCheckoutRetryTest` holds both shapes.

**GraalVM's setup is cached and retried once.**
Oracle's GraalVM download has answered `Unexpected HTTP response: 500` for longer than `setup-graalvm`'s own three tries, about 30 seconds, failing a job before any build step ran (#2873).
So every workflow sets GraalVM up through the local composite action `.github/actions/setup-graalvm-retry`, the same shape as the artifact upload's.
Its first attempt continues on error, and a second one runs only when it failed, after the pause the action sets, with the same pinned action and the same inputs.
The retry downloads and checks exactly what the first attempt would have, so no check is loosened, and two failures still fail the job.
Oracle's API has also answered an HTML page instead of JSON for over an hour, past the retry, failing every job that sets GraalVM up (#3013).
So the action first restores the directory `setup-graalvm` installs into from an `actions/cache` entry keyed on its inputs and the runner's OS and architecture.
`setup-graalvm` looks in that directory before it asks Oracle anything, so a hit sends no request to Oracle.
On a miss, a run on `main` saves the install as soon as the setup succeeded, so a job that fails later still fills the cache.
Only `main` saves, since every branch reads `main`'s entries and a pull request's own would be several hundred megabytes only it reads, crowding the Maven caches out of the repository's quota.
What this gives up is the per-run check: a hit serves a copy that was checked against Oracle's checksum when it was saved, not on this run.
It also gives up the newest build: Oracle answers the version the workflows pin with its latest build of that line, so the key holds the month and a cached build lags a release's by a month at most while Oracle answers.
A new month starts with no entry, so when the first attempt fails the action restores the newest earlier month's entry for the retry.
That build is never saved under the new month's key, so the month's first install from Oracle still is.
A release passes `cache: 'false'` and builds with a GraalVM it downloaded and checked itself, as it keeps no Maven cache either.
The Mac Mini keeps its tool cache between jobs and skips the cache steps, and the jobs the Linux runner takes skip the setup, since its template bakes GraalVM in.
`WorkflowGraalVmSetupRetryTest` checks the action, its cache key, that a release does not use the cache, and that no workflow calls `setup-graalvm` directly.

**Swift comes from its publisher, not from a registry.**
`launcher-linux` ran in Docker's official Swift image, and the pull failed the job before its first step whenever a registry limited the runner's address, which other projects' jobs share.
Docker Hub did so first (#3297), then Amazon ECR Public (#3543), so another public registry would only have been the next one.
The job now runs on the runner itself, and `.github/scripts/install-swift.sh` downloads the archive that image is built from, from swift.org.
The SHA-256 the script pins is checked on every run before the archive is unpacked, as the image's digest was.
What this gives up is the image's fixed set of system packages: the C library, linker and C++ headers are now the runner image's, which GitHub updates.
The archive is kept in `actions/cache`, so a run that finds it there needs nothing from swift.org.
The cache holds the archive as published, not the unpacked toolchain, so the pinned SHA-256 is checked on a hit as on a download.
A cached archive that does not match is dropped with a warning and downloaded again.
The entry itself stays until someone deletes it: `main` saves only on a miss, so until then every run downloads again.
Its key holds the version, the platform, the architecture and the SHA-256, so a bump starts a new entry.
What the cache gives up is room: the two archives are about 1.7 GB of the repository's quota, and GitHub makes that room by dropping the entries unused for longest.
So only `main` saves them, as for GraalVM, and a pull request reads `main`'s entry.
When `main` has none, as on a pull request that bumps Swift, each run downloads from swift.org, retried when it fails.
A copy in GitHub's own registry would need a package that someone sets up and refills at each bump.

**A runner installs packages within a time bound.**
A hosted Ubuntu runner reads its archive from a mirror list, Azure's mirror first.
One afternoon that mirror crawled at about 90 kB/s, and every apt step took 4 to 19 minutes with no output; `macos-role` ran into its 20-minute timeout with no test run (#1993).
apt's own `Acquire::http::Timeout` cannot help, since a slow mirror still sends data.
So workflows install through `.github/scripts/apt-install.sh`, which bounds the index update and the package download with `timeout`, two minutes each.
A phase that stalls or fails drops the mirror apt tries first (the lowest `priority:`) from `/etc/apt/apt-mirrors.txt`, while another remains, and runs again, three attempts in all.
Killing either phase leaves the system as it was; dpkg runs once, after everything is downloaded, with `--no-download`.
A bound with no fallback would only turn a lost job into a failed one, since the same mirror stays slow for the next attempt.
Another afternoon the runners' resolver failed every `ubuntu.com` name for hours, so each index waited out the resolver on every mirror and all three attempts ran out (#2146).
So the script first lists `https://mirrors.edge.kernel.org/ubuntu/` last, and drops every mirror whose host does not resolve, unless none does.
Each failed attempt drops one mirror, so the fallback listed fourth never got its turn the day all three `ubuntu.com` mirrors resolved but timed out (#2388).
So the last attempt keeps only the fallback, when it is listed, however long the list.
The bound stays three attempts, at most 12 minutes, which a 20-minute job such as `macos-role` still fits.
That last attempt gives up the remaining `ubuntu.com` mirror, which had failed in every attempt that day.
A ports list, an arm64 runner's, gets no fallback, since that mirror carries amd64's archive only.
The archive's signatures are checked whichever mirror serves it.
The runner image also lists sources of its own, such as `packages.microsoft.com`, and the day that one answered 403 every attempt's update failed (#2699).
Each attempt then dropped a mirror that was never the problem, and the job failed.
So of `sources.list.d`, apt reads only Ubuntu's `ubuntu.sources` and the sources a caller names, from a copy, and the image's own files stay as they are.
`/etc/apt/sources.list` is still read in full.
That gives up the image's sources for these installs, which no workflow is supposed to install a package from.
`WorkflowAptInstallTest` fails on a workflow that runs apt directly, and drives the script against a stand-in `apt-get` that stalls on a named mirror or fails on the image's own source, and a stand-in resolver.
host-distro's Ubuntu guest resolves through the runner too, so in the same outage its own apt failed every index and `isx init` found no `incus` package (#2148).
So `distro-vm.sh boot` runs `scripts/distro-vm-apt-fallback.sh` in an apt guest, which points each `ubuntu.com` archive host that does not resolve at the same kernel.org mirror.
That stays in the harness: `isx init`'s own apt on a user's host is unchanged.
`DistroVmAptFallbackTest` drives the script against sample sources and a stand-in resolver.

**An outage of a download service is ridden out, never skipped.**
For most of an hour GitHub answered release downloads with 503s and 504s and let connections time out, failing the gitleaks install, isx's base-image download and host-distro's HTTPS check on `main` and on unrelated PRs (#2042).
isx's own `DownloadCache` retries a transient failure for about four minutes, which suits a user but not an outage that long.
So `allowlist-test` downloads gitleaks through `net-retry.sh`'s `fetch_pinned`, which gives `curl` about four minutes of backoff and keeps only a file that matches its pinned SHA-256.
Fedora's mirror list has given dnf no usable URL as well, in a build and in an instance (#3652).
So every CI build of a template runs through `.github/scripts/net-retry.sh`'s `retry_download_outage`, which runs it again after growing pauses only when an outage is the error that ended it.
What counts as an outage is one list in that script, `NET_RETRY_OUTAGES`: each message with its pauses, so the next service to fail is a new entry there and no new helper (#3795).
Reruns are counted for each message apart, so a build that rode out GitHub's outage still has all of dnf's.
The error that ended a build is its `Build failed for` line, and that of any other command its last line.
Where that line names only the exit code of a tool's `run:` step, such as docker's `dnf install`, the last line the step printed counts too.
An outage printed anywhere else does not count: a build goes on without the optional libeatmydata, and a later failure of that build is its own.
Any other failure, a checksum mismatch included, is returned at once, and a rerun verifies its download as the first run did.
An outage longer than the pauses still fails the job, only later.
`apt-install.sh`, `maven-ci.sh` and `setup-graalvm-retry` stay apart, since they change mirror, read `Retry-After` or retry an action, which running a command again cannot do.
No gate looks for downloads that bypass the list: one fails visibly in CI, so the rule in `.claude/rules/ci.md` is enough.
host-distro's check that an HTTPS reply comes back through the host's firewall asks github.com, Cloudflare and Fedora's mirror in three rounds (`https_reply_from_any`).
Any status from any of them passes, since a reply from any host proves the firewall passes it, and the log names which one answered when github.com did not.
`NetRetryScriptTest` drives them against stand-in commands, and checks the workflows and scripts call them.

**A pinned download is cached as published, and only `main` saves it.**
A retry gives up after about a quarter of an hour at most, and GitHub's outage lasted about an hour, which only a copy CI already has gets a job through (#3795).
So the Actions cache also holds isx's base images and the gitleaks archive, each under a key that is its SHA-256, so a bump starts a new entry.
A base image is restored into isx's own download cache, where a build hashes it against its pin before using it and downloads it when the two differ, so CI needs no switch in isx.
`.github/scripts/base-image.sh` prints that file's name, and `BaseImageCacheScriptTest` compares it with `DownloadCache`'s: were they to differ, every job would still pass by downloading.
`isx-integration-tests-native` saves the container and VM images of x86_64, `test-vm-kernel.yml` the VM images it boots, and `host-distro` and `macos-role` only restore, handing the file to the isx they test.
Only `main` saves these, the kernel source and `macos-keychain-trust.yml`'s Maven repository, as for GraalVM and Swift.
Every branch reads `main`'s entries, while pull requests' own copies of the last two had taken about 2.6 GB of the repository's quota.
What this gives up is a cached copy on a pull request that changes a pin: each of its runs downloads the file until `main` has saved it.
GitHub also drops an entry that no run has read for a week.
`main` reads the kernel source only when it rebuilds the appliance or runs `test-vm-kernel.yml`, and the aarch64 VM image only in that workflow, which runs when its paths change.
So after a quiet week a pull request that needs one of them downloads it on each run.
A pull request that changes a pom likewise starts the Keychain job from `main`'s older repository, until `main`'s weekly run.
apt and dnf packages are not cached, since what failed there was an index or a mirror list, and a cached index names packages the mirrors have dropped.
A release downloads its GraalVM and Maven dependencies itself.

**A guest's dnf without a usable mirror is run again.**
dnf inside an instance has failed with `Usable URL not found` for the metalink of Fedora's `updates` repository, in three runs on one day, and the next dnf in the same guest succeeded (#3652).
Whether Fedora's mirror service or the path to it was at fault is not known.
So the `dnf install`s of `test-instance.sh` and of the ChatGPT session step run through `retry_download_outage` too, with shorter pauses for that message than for GitHub's.
Any other dnf failure is returned at once, and dnf checks its packages' signatures on a rerun as on the first run.
What this gives up: a run that passed on a rerun does not say so in the log of `test-instance.sh`, which prints a check's output only when it fails.

**Maven Central throttling the runner is told apart from a proxy fault.**
Maven Central has answered a runner with HTTP 429 past all six of `test-instance.sh`'s attempts, about two minutes of waiting (#2278).
When every failed check was such a 429, the script exits 75 instead of 1.
The host-distro jobs then ask Maven Central from the host, without the proxy and from the same address (`instance_checks_pass` in `test-host-distro.sh`).
A 429 there too passes the check with a `::warning::`, so the leg did not check the Maven downloads.
Any other answer, or no answer, fails it, and the other jobs that run the script still fail on 75.
Since #2447 CI no longer asks Central for a cold download.
Its `config.yaml` names Google's mirror in `maven-mirrors:`, the first end-to-end use of that feature, and the host's proxy log proves the mirror served the test jar.
The jar's second fetch is then the one request Central gets, through the proxy's confirmation of the mirrored copy, and a throttle there passes with a warning.
The jar's `.sha1` is fetched after that, from the proxy's store, since one asked before would go to Central as well.
A `Retry-After` longer than the wait left ends `fetch_matching` at once.
A 404 with a `Retry-After` is read as a throttle (#2422).
A daily job on `main` (`maven-central-watch.yml`) downloads one artifact from Central itself and opens an issue after three refusals in a row, so the lost coverage is noticed.
`TestInstanceScriptTest` and `TestHostDistroScriptTest` drive both scripts against a stand-in server.

**An exec Incus could not attach is tried again.**
On an Arch host, incusd answered an exec into a container that had just started, 150 ms after another exec had run, with `Failed to retrieve PID of executing child process` and exit 255, and host-distro's proxy-only phase failed with no change to blame (#2084).
That message means its forkexec helper could not attach to the guest (liblxc's attach failed), so the command never ran, and running it again is safe whatever it does.
Incus 7.8 and later end an attach that stalls with `Timed out attaching to the instance` after 30 s, which failed that phase again until the helper knew that message too (#3849).
They keep the older message for a forkexec that ends without reporting a PID.
isx's own execs retry both messages as well ([host-processes.md](host-processes.md) "A guest command Incus could not attach is run again").
So `test-proxy-only.sh` and `test-host-distro.sh` exec only through `.github/scripts/guest-exec.sh`'s `guest_exec`, which tries such an exec again after 1, 2 and 4 seconds and prints the instance's `forkexec.log` before each new try.
Any other result is returned at once, since the no-egress checks rely on a command's own failure.
It did not reproduce on a Fedora host, idle or loaded, in 27 branches of 30 execs each, so the cause in liblxc is not known.
`GuestExecScriptTest` drives the helper against a stand-in `incus` and checks both scripts exec through it.

**The test JVM keeps `AESCrypt.makeSessionKey` out of the JIT.**
CI tests on GraalVM 25, whose JIT, in 25.4 and 25.5 at least, now and then gave one AES-256 cipher a wrong key schedule while it deoptimized the compiled and OSR versions of `com.sun.crypto.provider.AESCrypt.makeSessionKey` during warm-up.
TLS 1.3 prefers `TLS_AES_256_GCM_SHA384`, so that connection fails with `bad_record_mac` (or `Tag mismatch`, followed by a "record" of zeros, which is the JDK wiping the plaintext it refused).
The proxy tests run every TLS hop in one JVM.
So this showed up as a flake on whichever hop and test happened to be running: client to MITM, MITM to mock upstream, in either direction, sometimes twice within milliseconds as the method was recompiled (#940).
A standalone loop of `Cipher.init` + `doFinal` with fresh AES-256 keys, run in fresh JVMs, gave a wrong ciphertext in 24 of 960 GraalVM JVMs.
It gave none in 480 with `-XX:-UseOnStackReplacement`, none in 480 with the method excluded from compilation, none in 96 with C2 in the same JDK (`-XX:-UseJVMCICompiler`), and none on OpenJDK's C2.
AES-128 never failed.
The root pom's `argLine` property excludes the method, which runs once per cipher and costs nothing interpreted.
It is a property, not surefire configuration, because the Quarkus plugin adds its own arguments to it.
`JitWorkaroundTest` fails if the proxy tests' JVM loses the flag, or if a JDK running the Graal JIT stops having that method.
On any other JDK the exclude is a no-op and that check is skipped: JDK 27 renamed the class to `AES_Crypt` and has no `makeSessionKey`, so requiring it there failed every build on a stock JDK 27 (#1050).
A native image is unaffected, since it never deoptimizes into a recompiled method.
A JVM install run on a GraalVM JDK is affected, though, so the launchers carry the same exclude (#1018).
`install.sh` adds it to the generated wrapper only when the JDK it pins runs the Graal JIT (`UseJVMCICompiler` is `true`; a stock JDK has no such flag).
The JBang aliases set it as `java-options` unconditionally, since a catalog cannot ask which JDK it lands on and every HotSpot JDK accepts it.
`LauncherJitWorkaroundTest` keeps both equal to the `-XX:CompileCommand` options in the pom's `argLine`.
The upstream finding that `-Djdk.graal.OptimisticAliasingAnalysis=false` also avoids the bug is not used: it disables a whole optimization rather than one method.
The bug is GraalVM-only (Temurin 25 and 27 do not reproduce it).
It was reported upstream as [oracle/graal#14599](https://github.com/oracle/graal/issues/14599), whose fix was not enough: [oracle/graal#15090](https://github.com/oracle/graal/issues/15090) found wrong results on 25.5.5.0.3, which contains it.
That issue was closed with a second fix, `c12301dac479`, which the compiler of 25.6.5.1 contains.
Without the exclude, 25.6.5.1 gave no wrong result on a machine where 25.5.5.0.3 failed, but the x86_64 builds could only be run there under emulation (docs/dev/PERFORMANCE-NOTES.md "AES key schedules on GraalVM 25.5 and 25.6 (issue #3720)").
The exclude stays until the same runs are clean on an x86_64 machine, where most of CI's test jobs run: a wrong answer brings back rare failures that nothing explains.
Once they are, the test JVM's can go, since the project chooses the JDK CI runs on.
The launchers' has to stay even then, or `install.sh` has to check the version, since they run on whatever JDK the person has, which may be an older GraalVM.

**Request budgets**: CLI latency regressions almost always arrive as extra Incus round trips -- a `configGet` per key, a GET per listed instance -- and each one is paid in sequence before the user gets a prompt, at well under a millisecond each, over a local Unix socket and over the macOS vsock tunnel alike (see docs/dev/PERFORMANCE-NOTES.md "CLI latency baseline" and docs/dev/PERFORMANCE-NOTES.md "CLI latency on macOS").
A settings write costs about 10 ms: 6-10 ms in a branch on macOS, 11-13 ms on Linux btrfs.
Wall-clock benchmarks cannot gate PRs on shared CI runners, but a round-trip count is deterministic.
`FakeIncusDaemon` (test scope, `common/src/test/.../incus/`) is an in-memory `IncusTransport` behind a real `IncusClient` (via its package-private `IncusClient(IncusApi)` constructor) that records every request; budget tests pin the exact count for a flow.
`common` publishes its test classes as a test-jar that `cli` depends on in test scope, so a command's own wiring is pinned against the same fake (`BuildCommandAccountsWiringTest`, #932).
Exact rather than at-most, so they ratchet: an improvement fails the test until the budget is lowered in the same change.
The failure lists every request made, which is usually enough to spot the duplicate.
A flow on the start/shell/branch path gets a budget; a known waste is pinned at its current count with a comment saying what the fixed count will be.
Wall-clock measurement belongs in `bench/`, not in the shipped CLI: `bench/cli.sh` times real `isx` commands, JVM against native, on a throwaway instance.

**TUI snapshot tests**: TUI screens are only reviewable if they can be rendered without a terminal or an Incus daemon.
`TuiSnapshot` (test scope, `cli/src/test/.../tui/`) renders into an in-memory Tamboui `Buffer` via `Frame.forTesting` and compares the plain text against golden files in `cli/src/test/resources/tui-snapshots/`.
Every run also writes the actual rendering to `cli/target/tui-snapshots/` as `.txt` and `.ansi` (colours; view with `less -R`), which is how a reviewer -- human or agent -- sees a UI change.
A missing golden fails rather than being created silently.
Accept a changed rendering with `-Dtui.snapshots.update=true` and review the golden diff.
This requires the screen to be decoupled from `Tui`: a modal gets its own class holding its state, key handling and rendering, with side effects (the AI call, the executor) injected -- `HelpChatModal` is the first.
Snapshot at several terminal sizes (80×24 is the floor), since truncation and wrapping bugs only show at some widths.

**Interactive init flows**: `isx init`'s credential steps are where a token gets written to the wrong place, silently cleared, or an operator's personal `gh` identity reused when a dedicated one was intended -- failures that announce nothing.
CI cannot reach them (it runs `isx init </dev/null`, so every prompt hits EOF), and `java.io.Console` is final, so code that takes one cannot be driven by a test at all; that is how #740 shipped.
So interactive code reads from `Prompts` (line / secret, `null` at EOF) instead: production wraps the terminal, tests pass `ScriptedPrompts`.
Each step's logic lives in a `(SpawnConfig, Prompts)` overload, and every effect outside the process -- token verification, the host's `gh` login, the browser, environment variables -- is a package-private method a test overrides.
`GitHubAuthFlowTest`, `ClaudeAuthFlowTest`, `CredentialPromptsTest`, `PathListPromptsTest` and `AccountMenuTest` drive the flows end to end under `IsolatedHome` and assert on the config.yaml actually written.
`IsolatedHome` also swaps the Incus the account flows ask for an empty `FakeIncusDaemon`, the way it swaps the proxy signal.
Surefire also gives every test JVM a `user.home` under `target/test-home` (parent `pom.xml`, `TestHomeGateTest`), so a test that does not use `IsolatedHome` or `TempHome` never reads or writes the developer's own `~/.config/incus-spawn` (#2426, #2433).
It also sets `ISX_TEST_ISOLATED`, under which a test JVM and any process it starts look for no Incus socket (`UnixSocketTransport.SOCKET_CANDIDATES`), and a test JVM drops the proxy's account-refresh signal (`NoProxySignals`, registered by the common test-jar) (#3864).
Nor does a test JVM read the host's btrfs accounting or run a `btrfs` command on it (`NoHostBtrfs`, registered the same way): a `FakeIncusDaemon` pool has the name of a real one, so the TUI under test showed the host's quota state and could ask it for a rescan (#3917).
The live tests that delete real instances get the host's btrfs back while they run (`NoHostBtrfs.Lifted`).
That is a default rather than a hook per class, since classes that forgot the hook reached the developer's Incus and proxy twice (#871, #3863); it gives up a unit test noticing by itself that a daemon is there, so the live tests below name the real sockets (`LiveIncus`, `UnixSocketTransport.MACHINE_SOCKETS`).
`IsolatedHome`'s empty daemon is still what an account flow needs, which without it finds no Incus at all.
One opt-in covers every flow, where an override per test class was missed once and made four tests fail on any host whose Incus had instances (#1965).
`ScriptedPrompts` also fails a test when a value scripted as a secret is read through an echoing prompt, so a token prompt cannot quietly start printing the token.
The question is shown by the same `Prompts` (`show`, `ask`, `say` for its options or a re-ask), so what a flow asks and what it reads live in one place, and `ScriptedPrompts.conversation()` lets a test assert on both (#1703).
Prompts show at the output's step indent, so a question asked inside a group sits in it, where a literal indent in the question used to place it by hand.
What a flow reports between questions is not the conversation and goes through `BuildOutput`; init's frames, which it lays out itself, are an `Output.frame`: not a result, which a script reads, and nothing off a terminal.
A question is an `Output.prompt`, so the terminal shows it at the step indent and a live step is frozen first, as for any line.
`ScriptedPrompts` shows its questions and said lines through the bound output too, as the terminal's prompts do, so a test that records the output reads the whole conversation in order, and the old `askConfirmation` overloads, which printed the question as each caller wrote it, are gone.
Every question in `cli/command` is asked this way, `isx update-base`'s choice between tracking and pinning and `isx run`'s wait after an action included.
Init's narration sits at the same step indent as every command's, for consistency, so the step boxes alone keep init's own look.

**The macOS tunnel, without a Mac**: the compensations described in design/macos-and-vms.md "macOS vsock robustness" exist because of how vfkit's tunnel *behaved*, and Java never touches vsock -- the launcher hands the host an ordinary Unix socket, as vfkit did.
So the behaviour is faked instead of the hypervisor.
`LossyIncusServer` (test scope, `common/src/test/.../incus/`) binds a real Unix socket, speaks just enough of the REST API for exec (`POST .../exec`, the four fd WebSockets, operation `/wait`), and can withhold close frames and EOF, keep sending output after the process exits, accept and never answer, stall after reading a request, drop an idle keep-alive connection, or truncate a body.
`IncusApiLossyTunnelTest` asserts exec completes from `/wait` with no close frame, a batched exec from its operation event (and from `/wait` once the subscription drops), the four fd handshakes are in flight together, `/wait` is re-polled while `Running`, the adaptive drain both extends for late output and stops at its ceiling, every exec fd is pinged, and `tryConnect` fails at the probe timeout.
`UnixSocketTransportTest`, `ConnectionPoolTest`, `KeepAliveConnectionTest` and `HttpResponseReaderTest` cover the watchdogs (the WebSocket handshake's included), responses and handshakes cut off at every stage, the once-only stale retry (and that a truncated, possibly-executed request is never replayed), pool expiry, and that the connection gauge returns to its baseline after every failure.
Each of these was checked by breaking the compensation and watching its test fail; the cut-off cases were found this way, as real bugs, and fixed with tests that failed first.
Timing seams are package-private constructors (`IncusApi(transport, pingIntervalMs)`, `ConnectionPool(idleTtlNanos)`) and `IncusApi.tryConnect(List)`, rather than waiting out production intervals.
Output a test needs inside the drain's window is timed by the drain itself: `IncusApi(transport, pingIntervalMs, DrainClock)` replaces the time the drain reads and its pause between polls, and the test sends each chunk from the pause that reaches it.
A fake that slept between chunks on its own thread assumed the thread woke on time; on a loaded macOS runner it woke late, the gap outgrew the window, and the drain, correctly, read the output as finished (#1208).
The guest half is covered too, in `integration-tests`.
The appliance boots under QEMU with a `vhost-vsock-pci` device, the launcher's relay bridges its vsock ports to Unix sockets on the paths isx uses (`isx-vsock-bridge`, the relay a Mac runs with `AF_VSOCK` in place of Virtualization.framework, #2031), and `appliance/test-tunnel.sh` checks the forwarder, every `isx-agent` verb, concurrent-connection accounting, that silent and partial clients stall no request, the `-T` backstop against a test-only silent endpoint, and no-reboot recovery.
The native `isx` then connects through the same socket.
A second boot, in `remote` proxy mode on a tap network, checks the macOS data path: the guest's DNAT of the gateway's `:443` to the host and the masquerade that makes every container arrive from the VM's address (`appliance/test-proxy-remote.sh`, #1585).
Both arches run it: x86_64 under KVM, aarch64 (the arch Apple Silicon runs) under TCG, since GitHub's arm64 runners expose no `/dev/kvm`.

**The macOS roles, tested on Linux** (#1800).
Both binaries take their platform role from the OS they run on, and the role decides what the proxy trusts: on macOS a credential proof identifies a caller whose address names no instance, on Linux the address check stays.
A runtime switch that selected macOS's role on Linux would be a switch that turns that check off, so released binaries have none, and CI runs a test-only build instead.
The wording of the role is apart from it: `Platform.wordedAs` binds what `Platform.thisComputer` says, "this Mac" or "this computer", for one call's scope, and nothing it decides (#2588).
The transcript tests use it to show a Mac's text from a Linux job.
`scripts/macos-role-build.sh` copies the `-Prelease` uber-jars and replaces their `Platform.class` with one compiled from `Platform.java` with its one `OS_NAME` line pinned to macOS, marked in the class and the manifest.
`appliance/test-macos-role.sh` boots the appliance as isx boots it on macOS and runs those jars against it, with stand-ins for what only macOS has.
QEMU stands in for the launcher: `vm.pid` names it (`VmManager.isRunning()` accepts `qemu` for that alone) and the launcher's relay bridges its vsock ports (`isx-vsock-bridge`, #2031; socat in a run by hand without it), and a tap device with DHCP, DNS and NAT stands in for the Mac's network.
The VM's lease is written to `/var/db/dhcpd_leases` for `VmNetwork`, and a `/usr/bin/security` answers the Keychain's admin trust settings with the one CA the GitHub stand-in's certificate chains to.
It checks what #1582 broke and the Linux jobs cannot reach: a template build that runs `gh` is served the template's account, a pinned branch its pin, no known instance's proof is refused, an `--mcp-client` branch reaches `isx mcp`, and a forged proof or the host's own request gets no credential.
Breaking `proofMayIdentify`'s macOS branch fails its template build with #1582's error, and the job also found that every `--mcp-client` branch was refused its first call (`CallerCheck`).
It also checks the `exposed-host-ports:` relay in macOS's role, where `RelayCallers` admits only the VM's address as `VmNetwork.discoverVmIp()` reads it from the leases (#2135).
An instance reaches a listed loopback port at `host.isx.internal`, which bridge DNS names the Mac's end of the VM link for.
The host's own connection and a peer in a network namespace that routes the VM network through the host are closed and logged as refused.
An unlisted loopback port and a `--proxy-only` instance reach nothing.
Giving the macOS branch Linux's subnet rule fails the host's check, and a VM address that is not read fails the instance's.
It runs in about a minute, in parallel with the other jobs, from `uber-jar-smoke`'s jars.

Three guards keep the test build out of a release.
`release.yml` runs `scripts/check-platform-role.sh` on the uber-jars it uploads, as `uber-jar-smoke` does on every PR: each `Platform.class` must be byte for byte the one the build compiled, unmarked, and `-Dos.name` must not give the CLI macOS's `vm` command.
`PlatformRoleFeature` fails a native build whose role is not its target OS's, so no native binary can carry a pinned `Platform` or a builder's `-Dos.name`.
`PlatformRoleBuildGuardTest` fails if anything but the `macos-role` job makes the test build, if that job uploads more than its logs, or if `release.yml` stops checking.
Making this sound found a switch the released uber-jars already had: a JVM reads `os.name` from its command line, so `-Dos.name` or `JAVA_TOOL_OPTIONS` put them in macOS's role.
`Platform` now checks an `os.name` that claims macOS against the host: a Linux kernel (`/proc/sys/kernel/ostype`) makes it Linux, and without macOS's `/System/Library/CoreServices/SystemVersion.plist` isx refuses to start rather than run half as Linux.
The test build runs the JVM, not the native macOS binaries, and none of the launcher, the macOS network stack or the real Keychain.
A runtime seam in the shipped code, defaulted off, was rejected for the reason above; an in-process harness over `MitmProxy` alone was rejected because it would run neither the CLI's macOS branch nor the real network path.

What remains uncovered is the launcher's machine itself.
It cannot run on GitHub-hosted macOS runners at all -- they are macOS VMs, and Virtualization.framework nests only Linux guests -- so it needs a bare-metal Mac, as a self-hosted release gate or the manual pre-release run of `test-boot.sh` / `test-with-isx.sh` (#774).

**Hosts as users install them** (#1972).
`isx init` sets up the host itself: it installs Incus with the distribution's package manager and writes the host's firewall rules.
`isx-integration-tests-native` runs on the runner's Ubuntu, where ufw is never active and init installs firewalld, so the ufw path shipped on unit tests alone.
That is how #1932 passed: init wrote its forward block into a comment of ufw's `before.rules`, ufw failed to load, and an Arch host lost loopback and reply traffic.
So three `host-distro` jobs boot a distribution's own cloud image as a KVM guest on the hosted runner and run what a user runs there, from `isx init` to `isx destroy`.
The shapes are stock Arch (init installs firewalld through pacman), Arch with ufw enabled, and Ubuntu 24.04 with ufw enabled and its own Incus 6.0.
Arch ships the newest Incus, ufw and iptables-nft and has dropped `sg` (#700), so it breaks first; Ubuntu is where ufw is the firewall users enable.
A KVM guest, not the runner itself, because a broken host firewall would cut the runner off from GitHub mid-job, while in a guest the failure stays reportable.
Not Incus VMs from images.linuxcontainers.org, whose outages already moved `fresh-daemon-init` off them (#1558), and whose images come pre-wired unlike a host a user installs.
Not containers with nested Incus either: their kernel, nftables and AppArmor are the runner's, and the firewall is what is under test.
Not a self-hosted runner: they change the host they run on, so only a runner thrown away after the job may run them, and on a public repository a self-hosted one would also run fork PRs' code.
The project's Mac Mini takes only trusted code, and no job that changes the machine for later jobs or for the agent runner ("The Mac Mini runs the trusted macOS jobs" below).
They run on every PR, beside the native job, since host-setup code is spread across packages no path filter could name.
Reverting #1936's line-anchored `COMMIT` lookup fails both `-ufw` legs at "ufw still loads after isx init", and `arch` not at all, which is why it is a separate leg.
The Arch leg found at once that isx init needed `which`, which Arch's base system does not ship; host commands are now found on the `PATH` in-process (`HostPath.find`).

A WSL2 distribution on Windows is such a host too, with a kernel no Linux distribution ships: Microsoft's, which has btrfs, KVM and nftables but no nftables bridge family.
GitHub's `windows-2025` runner has WSL2, free for a public repository, so two `host-wsl` jobs install Fedora's and Ubuntu's own WSL images there and run the same phases.
The first runs found three things the `host-distro` legs never show.
WSL stops a distribution when its last `wsl.exe` session ends, whatever runs in it, so the job also stops it under a running instance and checks that the proxy service and the instance come back.
Incus cannot restrict a NIC without the bridge family, so a proxy-only branch fails there, and the job checks only that it fails for that reason and leaves nothing behind.
Incus cannot enforce IP spoofing protection there either, so isx warns and runs every instance without it (#3931).
Ubuntu 24.04's WSL image is not a leg: its Incus 6.0.0 could not start the build's container on that kernel, while 26.04's Incus could.
The runner is Windows Server and has no desktop session, so the job says nothing of a window drawn through WSLg, of a VM started with `--kvm`, or of sleep and resume; those need a person's Windows machine.

**Live tests** (`sg incus-admin -c "mvn test"`, requires Incus daemon + cached test image):
- `IncusApiLiveTest` — REST protocol against real Incus: all endpoints, exec capture/stream, device ops, copy, launch, logs
- `IncusClientSmokeTest` — high-level API: pollUntilReady, shellExec, execBidirectional, execPty, runAsUser, copy, filePush, filePushRecursive (directory placement + permission preservation), login PATH
- `BuildPipelineSmokeTest` — full buildFromScratch + buildFromParent operation sequence

On a Mac they run only when a person names the VM's socket with `-Disx.test.incus-socket=$HOME/.local/state/incus-spawn/vm.incus.sock` (`LiveIncus`, #3873).
`ExecStreamLiveTest`, `BranchAndShellIT` and `InitSafetyIT`, each run by name with `-Dtest`, take the same property.
Surefire's `user.home` hides that socket, which keeps an ordinary `mvn test` off the VM, so the tests take a path rather than look in the real home.
A named socket that does not answer fails the tests, since a skip would pass for the run that was asked for.

The live tests skip without an Incus socket, so CI never runs them, and the exec that outlives its stdin needs a real Incus to fail (#2734).
Incus 7.7 started sending SIGPIPE to a command whose stdin socket closed without status 1000 (#2720), which killed `git receive-pack` after it read the pack.
Only `release.yml`'s `profiles` job noticed, through the PGO flows of `bench/cli.sh`, which do not run on PRs.
So `isx-integration-tests-native` runs `.github/scripts/test-exec-stdin.sh` on every PR, whose checks `.claude/rules/ci.md` lists.
Only the git checks fail on Incus 7.7 without the fix: run 46137570542, of an earlier version of the script with nine checks, failed seven of them and passed the `isx exec -i` check.
Incus sends the SIGPIPE to the exec's own process, and `isx exec` runs its command under `su - agentuser`, which survives it and waits for its child.
`git-remote-isx` runs `git receive-pack` as the exec's process, so the push is the check that catches the bug.
A script, not `IncusApiLiveTest` in CI: that class needs a cached test image and has flaky exec tests (#2711), and the script runs the native binaries and the shipped `git-remote-isx` as a user's push does.
It does not run `isx mcp`'s exec with stdin, which runs its command under `su` as `isx exec` does.

**Integration tests** (`mvn verify -DskipITs=false`, requires Incus):
- `TemplateBuildIT` — builds actual images, verifies metadata, agentuser, and that the generated agent context file lands without touching the user-layer CLAUDE.md

## What earns a test

Tests cost on every later change: an agent reads them, runs them and repairs them.
So a test is added for what it protects, not because a change was made.

A test holds behaviour that a user, a script or a security boundary depends on: an output contract, a refusal, a credential that must not leave the host, a request budget.
It is written against a public seam, such as a command against `FakeIncusDaemon` or a proxy route against a request, so a refactor that keeps the behaviour keeps the test green.
It does not hold how the code is arranged today: a private method, the order of calls, a step's label, an error's wording, a string in a workflow or a script.
Extend an existing test before adding a class.
A change with no behaviour of its own, such as a pin, a rename, a move or docs, owes no new test, and its PR says "no behaviour change".

A test that reads the repository's own files (workflows, scripts, docs) is added only in two cases.
Either the rule it holds was already broken on `main` once, or a breach would be silent and would touch security or a release.
Its javadoc names which.
A breach that already fails a CI job with a message naming the cause needs no test.

When a refactor that changed no behaviour fails a test, loosen or delete the test in that change.
Never edit its expected strings to match: that keeps the cost and shows the test held the arrangement.

**A value written in several places is a defect to remove, not to guard.**
Give it one definition that the rest read: a workflow `env`, a composite action, a Maven property.
A test that holds copies equal is the last resort, for a copy nothing can derive.
A change that meets one more unguarded copy removes copies or opens an issue for it, and does not add a test for that copy.

This gives up catching a missed copy or a reworded message in `mvn test`: CI or review catches it later.
The gates that exist pass this bar and stay: request budgets, output contracts, `RawOutputGateTest`, the checksum and platform-role checks.

**A bug fixed a second time gets an issue for its kind** (#3195).
Several kinds of mistake were fixed one site at a time before anyone gave their rule one home.
The cached copy's open race was fixed three times, once per serve path.
Unbounded guest execs were fixed twice, and host processes site by site until `Subprocess`.
Each fix did its own job, and nothing asked it to notice that its bug was the second of its kind.
So a fix whose kind was fixed before, as a closed issue or a gate test's doc shows, must open a dedicated issue for that kind, and its PR must name that issue among its follow-ups.
The fix itself stays the size of its bug.
That issue analyses the kind and judges whether anything would keep it from coming back: a helper that gives a frequent operation one consistent handling, or a type and a gate that keeps new code on it.
That helper or gate is added only when its performance and efficiency cost is negligible and it moves the code's quality forward.
One that removes lines and complexity is the likelier to be taken.
Otherwise the issue is to be closed with its reasoning, where the next fix of the kind finds it.
A rule that lives in one type and one gate cannot be forgotten by the next caller, as a rule kept in a reviewer's memory can.
This gives up an issue to triage each time a kind repeats, and buys the third and later fixes of a kind prevented rather than written.

## Guest scripts see only the test's own processes

The scripts of `isx mcp` read every process in `/proc`, which is right inside an instance.
`TaskScriptsTest` runs them on the machine that runs the tests, where a probe took a tmux session for a person, and a cancel killed the task of another run of the tests (#3145, #3916).
So the test starts every process the scripts are to see with a mark in its environment, which what it starts inherits, and narrows each script's `/proc/[0-9]*` to the processes that carry its own mark (#3928).
A stand-in started without the mark is not found, so the test that forgot it fails.
A script that finds processes another way is not narrowed, so write a new scan as `/proc/[0-9]*` too.

A PID namespace for each test would hide the other processes from any script.
It was not taken, because it needs user namespaces, which a machine may refuse an unprivileged user, and the tests would then run without it there.
The tests also compare the process IDs the scripts print with those Java reports, and the two differ across a namespace.

## Waiting for another thread or process

A test that waits for something asynchronous uses `Eventually` (`common` test-jar, `dev.incusspawn.util`), never its own `Thread.sleep` loop (#2504).
It samples after 1 ms, doubling up to 10 ms, so a wait lasts barely longer than the condition takes.
A long timeout therefore costs nothing when the condition is met, and only a hung test pays it.
`Eventually.await(what, timeout, condition)` fails naming what was awaited, `poll` returns the first non-null value, and `holdsWithin` answers a boolean for a test that asserts afterwards.
A test that something does not happen waits for the event after which it no longer can, never for a while (#3788).
A pause passes over a bug that comes later than the pause, as it does on a busy host, while an event that never comes fails the test by name.
For a second holder of a lock, that event is its thread having found the lock held (`HostLockWaiter`), and for a thread that must wait elsewhere, the thread being inside the method that waits (`ThreadStack`).
For work that runs on by itself, it is the end of the thread or process that would do it, or the map of the work under way becoming empty.
An empty map settles it only when the entry is made before the test can look, since otherwise it can also mean that the work has not begun (`ArtifactCacheProxyTest.awaitDownloadsSettled`).
For an event loop, it is a task queued behind what must not have run.
For a peer that reads too slowly, it is the relay having stopped reading its source and not started again (`EventLoops.awaitHeldBack`), since a count of bytes only guesses when the sockets between are full.
Such a peer caps its receive buffer, since Linux may otherwise grow it until it takes the whole body and nothing is held back.
A stand-in that is slow or hangs waits for the test or for its peer to leave, never for a time.
A stand-in process runs until its input ends, so it does not outlive a test that is killed.
A shell stand-in that has to wait reads from a `ShellGate`, a named pipe that the test opens, and never sleeps for a guessed time.
A time limit that has to pass is on a clock the test moves ("A test moves the clock instead of waiting it out").
Work that must overlap is held until as much of it runs at once as may, with the rest queued, so that one too many would show.
A file that must not be written again is first given an old time.
The price is a few package-private accessors in the code under test that only tests read, and a test that knows what the code waits on.
Such a test is run once against code broken on purpose, since one that waits for the wrong event passes just as well.
`TestSleepGateTest` fails any sleep, park or spin in the test sources of every module, since new ones went in unnoticed while only the rule was written down (#2686).
It also fails the same pause under another name:
- a timer set on anything but a clock;
- an assertion that a bounded wait timed out, such as `assertFalse(latch.await(...))`;
- a bounded wait on a latch made in the same expression, which nobody can open.

No comment excuses any of these: a reason written beside a pause left it in place, and most pauses had one (#3788).
The gate leaves out `Eventually` itself with its test, `AdvancingClock`, which sets the timers it fires early, and `TuiDemo`, a scripted demonstration that asserts nothing.
It reads one call at a time, so it misses a wait whose result is kept in a variable or dropped, such as a bare `latch.await(200, MILLISECONDS)`, and a `sleep` in a shell script.
It cannot fail every dropped result, since many tests bound a wait for a real event that way.
A test may still run into a real time limit of isx's, of a socket or of a process: it waits for the limit's effect and does not guess when that comes.

A test that needs a real process named like another program, such as the VM's launcher, starts it with `StandInProcess` (`common` test-jar, `dev.incusspawn.util`).
It returns the process once its name and arguments can be read, so the test may ask isx about it at once.
Before, each moment the kernel had not settled yet was found as one more flaky test and fixed in one class (#3829).
`VmManager` is not given a seam to replace the process, since these tests check what the kernel really shows of one.
There is no gate, since only two test classes start such a process: a third one written by hand can meet the same races.

## Reading a response's body where it arrives

A Vert.x client drops the parts of a response that arrive before a handler is set, and `body()` then answers an empty buffer, not a failure.
A test that chains `client.request(...).compose(req -> req.send()).compose(resp -> resp.body())` from its own thread attaches the second step from that thread.
When a busy host holds the thread between the two, the response has come and gone, and the test sees a `200` with an empty body, as if the proxy had lost it (#3537).
So the read is nested in the step that sends, `.compose(req -> req.send().compose(resp -> resp.body()))`, or the whole chain runs on the client's context.
Either way the read is attached on the event loop that delivers the response, before it can deliver anything.
`ResponseBodyReadGateTest` fails any other such chain in the proxy's tests, since the race was fixed in one test class at a time before (#2824) and the others kept it.
It reads the source as text, so it does not see a response future kept in a variable and read later.

## A test moves the clock instead of waiting it out

Most of `mvn test`'s time once went to tests waiting for real time to pass: a backoff, a `Retry-After`, a stall budget (#3425).
The tests run one class at a time, and stay that way, since parallel test JVMs could collide on ports, `/tmp` or Git daemons.
So the time-dependent code reads the time from a clock it is given, and a test moves that clock on instead of sleeping.
Outside the proxy that clock is a `LongSupplier` or `InstantSource` the class is given, and the system's unless a test gives another.
An upload's timeout is a timer rather than a reading, so there the test gives the timer (`MovedTimer`).
In the proxy that clock is `ProxyClock`, held by `Upstream.clock` and read by the caches built on it, the time each request started included.
It gives a monotonic reading, the wall clock and the timers, since a backoff on the event loop is a timer.
A test gives the proxy an `AdvancingClock` (proxy tests), which runs with the system clock until the test calls `advance`.
That adds to every later monotonic reading and fires at once each timer then due, on the context that set it.
Called from the test's own thread, it returns once their handlers have run, so the next `advance` does not fall between such a handler's read of the time and the timer it sets from it (#3947).
Called on a Vert.x context, as `advancePastTimerWhile` does, it does not wait, since a handler may need that same thread.
Its wall clock stays real, since the caches' confirmation times are file times that `VerifiedArtifactStore` compares with the real time.
`advancePastTimer` first waits until the code has set a timer of the expected length, so the test advances only once the code is waiting.
Where the code's state can still change by itself, `advancePastTimerWhile` moves the clock on the code's own event loop and only while that state holds, so the move never falls in a gap that lasts milliseconds in real time (#3918).
A test of a budget first waits until the client has read part of the answer, so the budget counts from that last byte.
A test of a download that stalls first waits until the client has read all that upstream sent, since moving the clock during a transfer would cut one that is still arriving.
A clock that ran with the system clock is what lets the same test class keep tests of real sockets beside these.
The price is that a moved clock stays moved for the rest of the class, which is harmless as long as every reading of the migrated classes goes through it.
`ClockGateTest` holds that: in the classes its `MIGRATED` list names, a direct reading of the system clock or a timer set on Vert.x itself fails, unless a `// system clock:` comment says why it must stay.
An HTTP date in a `Retry-After` is one, since it names the real time.
The list grows as each slow test class moves to the clock.
A refused proof or caller waits up to a second for the next instance listing, on a timer of the same clock (`CallerCheck`, `ListingWait`, the proof refresh in `MitmProxy`).
A class that sends many refused proofs calls `passListingWaitsUpTo`, and each such wait up to that length then fires as soon as it is set, the clock moved forward by its delay.
The code sets that wait with `ProxyClock.setListingWait`, so every other timer of the class still runs in real time.
The test gives its `InstanceRegistry` the clock's `epochMillis` too, so the listing's age grows with the waits passed and the next one is due.
A test of the wait itself, such as one that a burst of refused proofs shares one listing, keeps it in real time.
A relay's cut after its client's silence is on the clock too, over real sockets (`RelayRequestBodyTest`).
Such a test first waits until the other end has the bytes sent so far, and only then moves the clock, or it would cut an exchange still under way.
A lookup's connection counts as dead after `Upstream.probeReadIdleSeconds` on the same clock, so a test of a slow lookup lowers the client's budget (`Upstream.clientSilenceBudgetMillis`) and moves the clock within it.
A test of a wait the clock does not reach, such as a close that outlasts the proxy's stop, lowers the budget instead, so it keeps exercising real sockets without production's wait (`MitmProxy.stopBudgetMillis`, `ConfigWatcher.pollMillis`).
A close that is slow but within the stop's budget compares the time it is given with the time it would take (`MitmProxy.closeWait`).
The rest of a refused body is on the clock, and the test moves it only once the proxy has read what was sent (`Upstream.lingerReadAt`).
Incus's exec bounds stay in whole seconds, since Incus's `/wait` and the socket transport take seconds, so a test lowers the kill's grace and the probe's timeout no further than a whole second (`IncusApi.killGraceSeconds`).
`FakeIncusDaemon` may answer such a `/wait` sooner than it was asked to (`longPollsAtMost`), and the client asks again until its own limit, so a test of a command that never ends takes that limit and not a second.
A lowered budget must still leave a loaded runner room: a test that the budget must not cut paces its bytes well inside it.
A test of a Git process's stall gives a budget shorter than `config.yaml` can, and the stall watch then samples CPU time at that budget rather than each second (`GitProcess`).
Otherwise a quiet but busy process would be called stalled before its CPU time was read.
A guest script's own `timeout` or `sleep` is shortened in the script's text by the test that waits it out, and only where the wait must run out: a read that must succeed keeps the real bound.

## Site previews: built without secrets, deployed without PR code

Every PR the AI assistant opens comes from its fork (`Sanne-ai-bot/incus-spawn`), and a fork's `pull_request` run gets no secret, so a preview that built and deployed in one job never ran for any of them (#2180).
Running the build where the Cloudflare token is would give the PR's `site/build.sh` that token, so the two halves run apart.
`preview.yml` builds on `pull_request` with a read-only token and uploads `_site`, and `preview-deploy.yml` deploys it on `workflow_run`, from `main`'s copy, running nothing of the PR.
The artifact is data, and the run decides which PR it belongs to from GitHub's record of the run, never from the artifact, so a PR cannot point its upload at another PR's preview or comment thread.
It deploys only while the run's SHA is still the PR's head, so a slow old run cannot replace a newer preview.
It refuses a Pages Functions entry, so a preview is static files and never code that Cloudflare runs.
`upload-artifact` stores a symlink's target and the job checks nothing out, so its symlink and `./functions` checks are backstops.
The PR is checked again just before the deploy, which leaves a window of seconds in which a PR closed mid-deploy keeps its preview.
It deploys only for a PR whose author is `OWNER`, `MEMBER` or `COLLABORATOR`, from this repository or the author's own fork.
That gives up previews for outside contributors: their HTML would be served on the project's `pages.dev` address and linked from a comment on the repository, which is a phishing page under the project's name.
Such a PR can still be checked by building it locally (`site/build.sh`).
`preview-cleanup.yml` deletes a closed PR's deployments through Cloudflare's API rather than with `wrangler`, whose listing asks for the first page alone, so an older preview would stay public (#3615).
It also runs no npm package beside the token, and a listing that fails fails the job rather than passing with nothing deleted.
`PreviewWorkflowTest` holds these invariants.

## The Mac Mini runs the trusted macOS jobs

GitHub's hosted macOS arm64 runners often have no capacity, so `unit-tests-macos` and `launcher-macos` waited 15 to 20 minutes, failed as "not acquired" and were run again (#1954, #2298).
The project's Mac Mini, which is also the agents' Mac runner, now runs both for trusted code while it is up and free, and GitHub's `macos-15` runs them otherwise.
A same-repository or bot PR gets its macOS checks as soon as the Mini is free, and a fork PR sees no change.

**Trusted means the repository's own events and two head repositories.**
`mac-route` (`.github/scripts/runner-route.sh mac`) picks the Mini for a push, schedule or dispatch of this repository, and for a pull request whose head is in `.github/self-hosted/trusted-heads`, unless Dependabot opened it.
The list holds this repository and the bot's fork, where every worker branch lives ("Site previews" above); the fork's only collaborator is the bot, which can already push here, so the list trusts nobody new.
The route is a convenience, not the protection.
A pull request's own copy of the workflow decides its `runs-on`, so a fork could name the Mini's labels and drop the route.
The Mini's job-started hook refuses such a job before any step runs, from the run's event payload and its own copy of the list, never the PR's (isx-workflow, `MAC-SETUP.md`).
GitHub's part is a read-only token and no secret for a fork's run, and the repository's approval of every outside contributor's run.

**Up and free is read from a heartbeat, because a fork's run gets no secret.**
The runner's own status needs a token with administration rights, which the bot's PRs, coming from a fork, would not get.
`mac-heartbeat.yml` runs on the Mini about every 10 minutes, and the route reads its runs through the public API with the run's read-only token.
GitHub runs a schedule when it has room, and ran this one only every few hours, so the Mini got no routed job for a night (#3276).
So each run ends by dispatching the next on `main`, and that run first waits on GitHub's runner, leaving the Mini free; the schedule only restarts a chain that stopped.
A run that sees a newer run still going starts none, so two chains become one, and a run that cannot ask GitHub starts one anyway, since a spare chain ends at its next turn.
What this gives up is one of GitHub's hosted runners, held by the wait nearly all the time.
A heartbeat completed within 25 minutes, with none waiting more than 5 minutes for the runner, means up.
No job of another run queued for the Mini or running on it, read through the same API, means free: it has one runner, so a second PR's jobs would wait behind the first's where `macos-15` runs them at once.
The route lists runs only of the workflows with a job that can use the Mini (`test-integration.yml` and `mac-heartbeat.yml`, `MAC_WORKFLOWS`), each in progress and queued, and fetches the jobs of those runs alone.
A repository-wide listing read every workflow's runs, about eight per push, so the first 50 of a status held mostly runs that cannot use the Mini.
A workflow with more than 50 runs of one status still shows only the first 50, and `waiting` and `pending` runs are not listed.
`MacRunnerWorkflowTest` holds the list equal to the workflows whose jobs run on the Mini, so a newly routed workflow fails it until it is added.
Two routes at the same moment can both pick the Mini, and its single runner then runs the second run's jobs after the first's.
A Mini off or gone leaves a heartbeat waiting or none recent, and the jobs go to `macos-15`.
GitHub never falls back from a self-hosted label by itself: a job sent to an offline runner waits up to a day, which is why the route asks first.
That leaves one gap: a Mini that goes down in the minutes after the route chose it leaves that run's macOS jobs waiting until it is back, or until a push cancels the run.
The heartbeat runs only while the repository variable `MAC_RUNNER_ENABLED` is `true`, and it is titled otherwise when off, since a run whose only job was skipped can still conclude as a success.
Clearing the variable sends every new run's jobs to `macos-15` within 25 minutes, with no PR.
A rerun of failed jobs does not route again: it keeps the first attempt's `mac-route` output, so a routed job goes back to the Mini whatever the heartbeat or the variable say, and waits up to a day if the Mini is down.
"Re-run all jobs" runs `mac-route` again and puts it on `macos-15` when the Mini is not up and free.

**The Mini is shared with the agent runner, and the agent keeps its priority.**
Both take one lock before working; the Mini's job-started hook takes it for a job and records the job's turn, and its job-completed hook gives it back.
A routed job's first step reads that turn.
A job the agent runner holds the Mini against runs no other step, and its `-fallback` twin runs the same steps on `macos-15`.
An agent tick that finds a job holding the lock reserves the next turn, so the jobs after it fall back until the agent has had its turn.
That keeps benchmarks on the Mini in a quiet window without a mechanism of their own.
The twins cost a copy of each job's steps; `MacRunnerWorkflowTest` holds them word for word.
Only `upstream-verify` and `kernel-mac-verified` are required checks, so a routed job that gave itself up shows green with a notice naming its twin.

**The Mini keeps what a job leaves, so no job that changes the machine runs there.**
It is not thrown away after a job: the runner user's `~/.m2`, the Swift and Xcode caches and the hook's turn files in `~/.isx-ci/gate` stay between jobs.
`KeychainTrustMacTest` changes the System keychain's trust settings, which every user of the machine reads, so it runs only on GitHub's runners (#1467).
`unit-tests-macos` sets `ISX_TEST_MUTATE_SYSTEM_KEYCHAIN` only there, and `macos-keychain-trust.yml` runs the test as well, on GitHub's runner, weekly and on a change to the Keychain code or the test.
That gives up the test on every PR whose job ran on the Mini, which Sanne accepted.
The jobs run as a standard macOS user of their own, which cannot read the agents' or Sanne's logins, keychains or homes; the hook refuses to run while either home is readable to it.
Any local user can connect to loopback, so that user still reaches the agent runner's isx proxy.
There it gets the host-only, read-only `/health`, `/activity` and `/credential-proofs`, and no credential injection, which the proxy gives only a proven instance.
That is accepted for trusted code.
The Mini is to stay on macOS 15, the version of `macos-15`, so a routed job tests what the hosted one does; the gate step prints the version in every routed job's log, so a run on another one shows.
`release.yml` and `native-keychain-smoke` stay on GitHub's runners, so no shipped binary is built on a machine an agent also uses.

## A fresh isx instance runs unit-tests for trusted code

`unit-tests` took about 16 minutes on GitHub's runner, and the Linux jobs that wait for it were what a PR's checks waited for (#2519).
The project's Linux server, which also runs the agents' boxes, now runs it for trusted code while its runner is up and free, and GitHub's `ubuntu-26.04` runs it otherwise.
The setup is docs/dev/LINUX-CI-SETUP.md.

**Each job gets an isx instance of its own, destroyed after it.**
A host-side loop (`.github/linux-runner/isx-ci-runner.sh`, a systemd user unit) registers a just-in-time runner, branches `isx-ci-linux-<slot>` from `tpl-isx-ci-linux`, runs the runner in it for one job and destroys both.
A just-in-time runner takes one job and GitHub then removes it, so a bad PR cannot leave anything for the next job, and the server keeps nothing of it but the proxy's caches.
Its configuration is a credential for that one job, so it reaches the instance on the exec's standard input, never on the host's command line.
The token that registers runners (Administration and Actions write, on this repository alone) stays on the host and never enters an instance.
It gives up the Mac Mini's warm state: each job starts from the template's copy, so the template is rebuilt now and then to keep the checkout and `~/.m2` close to `main`.
The alternative, a long-lived `--ephemeral` runner re-registered by itself, still runs every job in one machine; it is what the Mini's "What this does not close" asks for.

**The template holds what the job would download.**
The server's connection is slow, so `tpl-isx-ci-linux` bakes in GraalVM, the packages the tests look for (zsh, sqlite, git-daemon), the runner, a clone of the repository at the job's workspace and a `~/.m2` primed by a build.
On it, `unit-tests` skips `setup-graalvm`, the apt installs and `actions/cache` (`runner.environment`), `actions/checkout` fetches into the existing clone, and Maven goes through the proxy's Maven cache.
Its parent is `tpl-minimal`, not `tpl-java`, whose parent `tpl-dev` installs `gh`.
The definitions live in `.github/linux-runner/` beside the hook, and the server reads them through `searchPaths`; the template's prime installs the hook and the trusted-heads list as root from its clone of `main`, never from a PR.
The upload of the build for the later jobs still crosses the server's link.

**The job holds no credential proof, so the proxy gives it none of the server's accounts.**
Every isx start gives an instance a proof for each credential namespace the host's proxy serves, whatever tools its template installed (`ProofToken.declaredWithConfig`).
They are in `/run/isx/proof-tokens`, readable by `agentuser`, beside the credential secret they derive from and the per-start instance secret, and a system Git helper presents the GitHub proof.
When the server's `openai` account is a ChatGPT sign-in, every branch also gets that session's look-alikes in `/run/isx/chatgpt-auth` (`ChatGptStart.stampBranchInto`), which a login profile copies to Codex's `~/.codex/auth.json`.
The proxy checks those against the host's stamps, not the guest's instance secret, so removing the secret does not revoke them.
With any of them, a job's code could have the proxy serve it the server's default GitHub, Claude or ChatGPT account, so the template's tool list keeps nothing out.
So the supervisor's exec first runs `drop-credentials.sh` as root, installed by the template's prime from `main`.
It removes the proofs, both secrets, the ChatGPT look-alikes with their profile and Codex's copy, and the GitHub helper.
It treats `/run/isx` as an allowlist: anything there but `proof-generation` and `proof-version`, which prove nothing, fails it, so a file a later isx delivers stops the runner rather than reaching the job.
Only then does it start the runner, in a login environment cleared of the exec's own variables (`env -i`).
A container's later `isx exec` or `ssh` reads the host's boot stamp rather than the guest's files (`giveSecretIfMissing`), so it delivers none of them again.
A VM's guest is asked instead, which is why the template is a container.
`isx account reset-proofs` on the running instance does deliver again: it writes the proofs and the Git helper back while the job runs, and the drop does not run a second time.
So a CI instance suspected of a leak is destroyed, never reset (docs/dev/LINUX-CI-SETUP.md).
Running the job as a user outside the guest's group 1000 and without sudo would make such a delivery unreadable to it; it is not done, since the template's clone, its `~/.m2` and the runner are `agentuser`'s.
Its requests then carry no proof, and the proxy passes them on with no credential added, as for any caller it cannot prove.
It gives up nothing a job needs: the job's own `GITHUB_TOKEN` comes from the runner.
A way to branch an instance that receives no proofs at all would be cleaner than removing them, and isx has none today.

**The routing is the Mini's, with one more runner.**
`linux-route` (`.github/scripts/runner-route.sh linux`) takes the same trusted code from the same list, `.github/self-hosted/trusted-heads`, and reads `linux-heartbeat.yml`'s runs and the jobs on the `isx-linux` label as `mac-route` reads the Mini's.
It answers a fork's PR without a request, and both routes now do.
`unit-tests` waits for it, which costs a fork's PR the start of one small job before unit-tests.
The route is `continue-on-error` and `unit-tests` runs on `!cancelled()`, so a route that fails sends unit-tests to `ubuntu-26.04` and does not make `cancel-on-unit-failure`, which follows unit-tests' ancestors, cancel the run.
Each heartbeat takes one instance, a branch the server makes in a few seconds.
Its heartbeat starts its own next run as the Mini's does, for the same reason.
`LinuxRunnerTest` holds the workflow side, the hook and the loop; `RunnerRouteScriptTest` the routing of both runners.

**The instance's job-started hook refuses untrusted code.**
A PR's own copy of the workflow decides its `runs-on`, so `job-started.sh`, which the runner's `.env` names, refuses a job before any step unless it is this repository's push, schedule or dispatch, or a PR into it from a trusted head that Dependabot did not open.
It reads the event GitHub wrote and its own root-owned list in `/opt/isx-ci`, never the PR's and never one a variable names.
Unlike the Mini's, it takes no lock and records no turn: nothing shares the instance, so no job gives itself up, and `unit-tests` has no `-fallback` twin.

**A quiet window pauses the runner rather than stopping its instance.**
`isx-ci-runner pause` lets a running job finish, destroys an idle runner, and queues a heartbeat that no runner takes, which the route reads as busy, so new jobs go to `ubuntu-26.04` at once.
Stopping the instance with `isx stop` would leave a job the route had just sent there waiting until the window closed.
The coordinator runs in a box and cannot reach the host's loop, so how it opens and closes the pause is a later step of #2519.

## CI runs the jobs a change can affect

Every PR used to run the whole of `test-integration.yml`, so a PR that changed only `release.yml` and one test still waited for the native builds, the appliance, the host-distro VMs and the Mac (#3245, PR 3244).
Now its first job, `changes`, reads the files the PR's merge into its base changes and gives two answers: whether the unit jobs are needed, and whether every job is.
`.github/scripts/ci-changes.sh` decides, from three lists: documentation, which needs no job; paths only the unit tests read, which need the unit jobs; and everything else, which needs every job.

**A list can only let a job be skipped.**
A path no list names runs every job, so a new directory, a renamed module or a script a job starts to run is tested in full until someone lists it.
The cost is that the unit-only list must be kept by hand: a script that a full job starts to run must leave it in the same change, or that change skips the job that would catch it.
A script name grepped from the workflow was considered instead and lost: scripts source each other and the workflow pushes some into guests, so a name match both missed real uses and matched unrelated text.

**The selection reads the whole PR on every run.**
It diffs the merge commit GitHub made against its first parent, the base, so a later push that touches only documentation still selects the jobs an earlier Java change needed.
Diffing the last push alone would let a skipped job show as passing over a failure on an earlier push, the hazard `kernel-pin-signed` guards against for its own check.
When the base already holds part of the change, the merge changes less, and a run then skips what no longer differs; that is what would land, so it is right.

**One check, `ci-result`, says whether the run passed.**
It needs every other job and runs whatever they did; it fails when `changes` failed or gave no selection it can read, when a job the selection needed did not pass, when any other job failed or was cancelled, and when it meets a job it does not know.
So a required `ci-result` means "every job of this workflow that the change can affect passed", whichever jobs were skipped, and a job left out of its lists fails it rather than passing unseen.
A skipped job's own check reads as skipped, which looks green to a script that counts conclusions, so a gate reads `ci-result` for this workflow's jobs and never infers their success from the job list.
Every PR runs the workflow, a documentation-only one included, so `ci-result` always reports.
`ci-result` stands in for this workflow's checks alone, never another workflow's.
On a documentation-only PR it passes with no test run, while `docs-gates.yml` runs the docs tests, so a gate still reads every other workflow's checks, `docs-gates` above all.
`docs-gates` cannot be a required check, since it runs only on documentation changes and a required check that never reports leaves a PR waiting.
A push to `main`, a fork's push and a dispatch run every job.

**What it gives up.**
A failure only a skipped job would catch, such as a test that fails on a Mac alone, is found by `main`'s run after the merge rather than on the PR (Sanne chose this for test-only changes on #3245).
`CiSelectionWorkflowTest` holds the selection, the summary and that every job is in one of its lists; `DocsGatesWorkflowTest` holds the documentation list to the paths a push ignores and docs-gates runs on.
