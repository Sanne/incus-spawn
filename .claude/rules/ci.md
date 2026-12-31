---
paths:
  - ".github/**"
  - "bench/**"
  # The upstream watch's manifest, engine and fixture tests, run by upstream-watch.yml, upstream-verify.yml
  # and the upstream-engine-steps job (#2036).
  - "upstream/**"
  # Mirrors the isx-integration-tests-native setup for local runs; keep the two in sync.
  - "scripts/local-incus.sh"
  # Run by release.yml on every shipped macOS binary.
  - "scripts/check-macos-minos.py"
  # The macOS-role test build and the release check that keeps it out (#1800).
  - "scripts/macos-role-build.sh"
  - "scripts/check-platform-role.sh"
  # host-distro's guest harness (#1972, #2148).
  - "scripts/distro-vm*.sh"
  # host-wsl's image pins.
  - "scripts/wsl-images.env"
  - "appliance/test-macos-role.sh"
  # The macOS launcher's Swift package: launcher-linux builds its relay into the bridge that
  # integration-tests and macos-role reach the appliance through (#2031).
  - "launcher/**"
  # Verifies its downloads against the SHA256SUMS release.yml publishes (#2080).
  - "get-isx.sh"
  # Cross-cutting trigger: VmManager holds the CLI half of the release-asset
  # name contract below, so editing it must load this file too.
  - "common/src/main/java/dev/incusspawn/vm/VmManager.java"
---

# CI Integration Tests

`.github/workflows/test-integration.yml` runs on every push and PR targeting `main`.
On a push, `changes` and `ci-result` are gated so feature-branch pushes only run on forks (not upstream, where the PR trigger covers them), and every other job follows `changes`.
Key jobs:

- **`changes`**: decides which jobs the run needs (#3245, design/testing.md "CI runs the jobs a change can affect").
  On a PR it diffs the merge commit against its base (`fetch-depth: 2`, `HEAD^1`), so every run reads the whole PR, never the last push alone, and `.github/scripts/ci-changes.sh` prints `unit` and `full`.
  A push, a fork's push and a dispatch need every job.
  Each root job's `if:` names the output it runs on, and the other jobs follow the jobs they need.
- **`ci-result`**: needs every other job and runs `always()`; `.github/scripts/ci-result.sh` fails unless `changes` passed with `unit` and `full` each `true` or `false` (`full` only with `unit`), every job the selection needed passed (a fallback twin when its job fell back), and no other job failed or was cancelled.
  It is the check to require and to read for `test-integration.yml`'s own jobs, since a skipped job's own check looks green.
  It says nothing of other workflows: `docs-gates` above all, which alone tests a documentation-only change, keeps its own check.
  `CiSelectionWorkflowTest` fails when a job is missing from its `needs` or from exactly one of its step's lists, or runs on another output than its list says.

- **`unit-tests`**: `mvn package` (no Incus required), with zsh and sqlite3 installed so `ZshCompletionTest` and `AgentReadersTest`'s opencode read run rather than skip.
  It runs on the project's Linux server, in a fresh isx instance made for the job and destroyed after it, or on `ubuntu-26.04`, as `linux-route` picks (#2519, design/testing.md "A fresh isx instance runs unit-tests for trusted code").
  There it skips `setup-graalvm`, the apt installs and the Maven cache (`runner.environment == 'github-hosted'`), since `tpl-isx-ci-linux` bakes them in, and its Maven goes through the proxy's cache; it fails at once when the template's GraalVM is not the 25.6 line.
- **`linux-route`**: picks where `unit-tests` runs, with `.github/scripts/runner-route.sh linux`: the same trusted code as `mac-route`, while `linux-heartbeat.yml` shows the runner up and no job of another run is on the `isx-linux` label (`LINUX_WORKFLOWS`).
  It is `continue-on-error`, and `unit-tests` runs on `!cancelled()` and falls back to `ubuntu-26.04` without its output, so a failed route neither holds unit-tests up nor makes `cancel-on-unit-failure` cancel the run.
  The instance's own job-started hook (`.github/linux-runner/job-started.sh`, installed root-owned by the template's prime from its clone of `main`) refuses untrusted code; `.github/linux-runner/isx-ci-runner.sh` is the host's loop, one just-in-time runner and one instance per job (docs/dev/LINUX-CI-SETUP.md).
  `LinuxRunnerTest` holds it: only unit-tests and the heartbeat reach the runner, the skipped steps, the hook's refusals, and that the loop destroys the instance and its runner and never puts the runner's configuration on the host's command line
- **`linux-heartbeat.yml`**: the Linux runner's heartbeat, as `mac-heartbeat.yml` is the Mini's and chained the same way, while `LINUX_RUNNER_ENABLED` is `true`; each run takes one instance
- **`mac-route`**: picks where the two macOS jobs run, the project's Mac Mini or `macos-15` (#2298, design/testing.md "The Mac Mini runs the trusted macOS jobs").
  `.github/scripts/runner-route.sh mac` picks the Mini only for trusted code (a push, schedule or dispatch, or a pull request whose head is in `.github/self-hosted/trusted-heads`, not opened by Dependabot) while `mac-heartbeat.yml` shows the Mini up and no job of another run is queued for it or running on it (listing only the runs of `MAC_WORKFLOWS`, the workflows with a job for the Mini), both read through the public API with the run's read-only token.
  The Mini's own job-started hook refuses untrusted code, since a PR's copy of the workflow decides its `runs-on`; the route is not the protection.
  Each routed job's first step, `gate`, reads the turn that hook recorded, and every later step runs only when it passed.
  A job the agent runner held the Mini against gives itself up, and its `-fallback` twin runs the same steps on `macos-15`.
  A rerun of failed jobs keeps the first attempt's route, the Mini included, whatever the heartbeat says; "Re-run all jobs" routes again (docs/dev/MAC-CI-SETUP.md).
  `RunnerRouteScriptTest` holds the routing and `MacRunnerWorkflowTest` the rest: only routed jobs and the heartbeat reach the Mini, each routed job has a twin with its steps word for word, the gate guards every step, and only GitHub's runners change the System keychain.
- **`mac-heartbeat.yml`**: a run on the Mini about every 10 minutes while the repository variable `MAC_RUNNER_ENABLED` is `true`, titled `Mac runner heartbeat` only then; clearing the variable sends every macOS job to `macos-15`.
  Its Mini job checks nothing out and runs no action, on `schedule` and `workflow_dispatch` alone.
  Each run starts the next itself (`.github/scripts/heartbeat-next.sh`, `HeartbeatNextScriptTest`), which waits on GitHub's runner before it asks the Mini, since GitHub runs the schedule hours late (#3276); only the Mini job may name the Mini's labels.
- **`unit-tests-macos`**: `mvn test` on the Mac Mini or `macos-15` (a standard arm64 runner), as `mac-route` picks, so a test that assumes Linux tools or kernel behaviour fails the PR instead of every Mac (#970).
  It is arm64 only, by decision (#974); the reasoning is in design/testing.md "Testing".
  Its Git tests are paced by process starts there: `GitPreparationTest` runs its tests concurrently and `releasesFixture` is built once per JVM, which shortened the job.
  Its timeout and its fallback's are 45 minutes, since green runs on `macos-15` took 16 to 19 minutes, a 20-minute limit cancelled passing runs (#1839), and a retried checkout can take about 15 more (#3417).
  On GitHub's runners alone it sets `ISX_TEST_MUTATE_SYSTEM_KEYCHAIN=1`, which enables `KeychainTrustMacTest`: it adds CAs to the runner's System keychain, which only a discarded runner may do (#1467), so the Mini never runs it and `macos-keychain-trust.yml` runs it too (#2298).
  Test failures are counted from the surefire reports after the run, so a failure in `common` does not skip `cli` and `proxy` (`-fae` would: they depend on it), and the reports are uploaded when it fails, since few contributors have a Mac to reproduce on
- **GraalVM version**: every `setup-graalvm` step, `release.yml`'s matrix, `install.sh`'s `GRAALVM_BASE` and its macOS `GRAALVM_LINE`, and both modules' `quarkus.native.builder-image` name one Oracle GraalVM line (`InstallScriptGraalVmTest`, design/native-image.md "One GraalVM line").
  The `graalvm` tool in `incus-spawn-templates` moves in a companion PR, and a version change needs a `workflow_dispatch` run of `release.yml` before merging.
  The Linux runner's "Use the instance's GraalVM" step names the line too, and its template takes isx's built-in `graalvm` (Community Edition), so a move of the line waits for that tool to be on it and the template to be rebuilt (#2730, design/native-image.md "One GraalVM line").
- **Test JVM flags**: the root pom's `argLine` property keeps `com.sun.crypto.provider.AESCrypt::makeSessionKey` out of the JIT, a GraalVM 25 JIT bug that made the proxy tests flake with `bad_record_mac` (#940, upstream: [oracle/graal#15090](https://github.com/oracle/graal/issues/15090), after the fix of [oracle/graal#14599](https://github.com/oracle/graal/issues/14599) was not enough).
  The option stays until a run on an x86_64 machine is clean (#3720, design/testing.md "Testing").
  Add to that property and never set surefire's `<argLine>`, which would drop both the flag and the arguments the Quarkus plugin adds; `-DargLine=` on the command line replaces it too.
  The JVM launchers carry the same options (`install.sh`'s `jvm_options()` on a Graal-JIT JDK, `java-options` on the JBang aliases); `LauncherJitWorkaroundTest` keeps them equal to the `argLine`'s `-XX:CompileCommand` options, so change those in all three together.
  `JitWorkaroundTest` checks it in the proxy module, where the TLS tests are.
  That the excluded method still exists is checked only on a Graal-JIT JVM (`UseJVMCICompiler`), since other JDKs need no exclude and JDK 27 has no `AESCrypt` at all (#1050)
- **`docs-gates.yml`** (**`docs-gates`**): `test-integration.yml` runs no test for a change to root Markdown, `docs/`, `site/`, `design/` or `.claude/` alone (its push ignores them, and `ci-changes.sh` needs no job for them), so this one runs on exactly those paths, `mvn -pl common,cli -am test -Dgroups=docs` (#1960).
  A test that reads the repository's docs carries `@Tag("docs")`; `DocsGatesWorkflowTest` fails on one that does not, on one outside `common` and `cli`, and when the push paths-ignore, `ci-changes.sh --docs` and docs-gates' paths differ.
- **`preview.yml`**: builds the PR's `site/build.sh`, whose `render.js` fails on a rendered page title that breaks the rule in `.claude/rules/writing.md` "Documents", so it is the gate for what only the rendered pages show
- **`uber-jar-smoke`**: builds `-Prelease` and runs both uber-jars on a JVM -- what JBang users get.
  Nothing else in CI executes them, which is how the JBang channel broke unnoticed (issue #701); it also asserts that `proxy start` without an `isx-proxy` sibling exits 78 with install instructions rather than looping.
  It runs `scripts/check-platform-role.sh` on them, as `release.yml` does on the jars it uploads, and uploads them for `macos-role`
- **`macos-role`**: `isx` and `isx-proxy` in their macOS roles, on Linux (#1800).
  It makes the macOS-role test build from `uber-jar-smoke`'s jars (`scripts/macos-role-build.sh`) and runs `appliance/test-macos-role.sh` with the x86_64 appliance under KVM -- see below.
  It uploads only its logs, on failure; `PlatformRoleBuildGuardTest` keeps it the only job that makes the test build
- **`macos-keychain-trust.yml`** (`native-keychain-smoke`, `macos-15`): builds the native CLI and proxy on macOS weekly, by hand and on a PR touching `MacKeychainTrust`, `SystemTrust`, `DeniedChainTrustManager`, the proxy's `Upstream` or what the smoke goes through, and runs `.github/scripts/macos-keychain-smoke.sh`, which `release.yml` also runs on each macOS CLI: a CA trusted in the System keychain must appear in `isx doctor --format=json`, and one denied there must not (#1467).
  It then runs `KeychainTrustMacTest`, which the Mini never runs (#2298), and a change to that test triggers it too.
  Given the proxy too, it points `api.github.com` at a local server in `/etc/hosts` and fakes the VM's lease, and both native binaries must accept a chain through a root's copy cross-signed by a trusted root, then refuse it once that root's self-signed certificate is denied, in a handshake the server sees aborted (#1631)
- **`build-native-cli`**: builds the CLI native image, runs `scripts/native-log-check/native-log-check.sh` on its jars (design/native-image.md "Log records never look up the host name") and `scripts/check-native-binary.sh` on the binary in a foreign `HOME`/`USER`/`PWD` under `strace`, and uploads the artifact
- **`build-native-proxy`**: builds the proxy native image, uploads artifact
- **`integration-tests (x86_64)`, `integration-tests (aarch64)`**: a matrix.
  Each boots its arch's appliance VM image under QEMU with a `vhost-vsock-pci` device, checks it reaches `ISX READY` and passes the in-guest Incus smoke test, then bridges the guest's vsock ports to Unix sockets with the launcher's relay (`isx-vsock-bridge` from `launcher-linux`, standing in for the macOS launcher) and runs `appliance/test-tunnel.sh` and the real native `isx` through them -- see below.
  A second boot runs `appliance/test-proxy-remote.sh`: the macOS proxy data path (#1585)
- **`launcher-linux (x86_64)`, `launcher-linux (aarch64)`**: a matrix on `ubuntu-24.04` and `ubuntu-24.04-arm`, with the Swift that `.github/scripts/install-swift.sh` downloads from swift.org (#2031, #3543).
  Each runs `swift test` on the launcher's package (`launcher/`), whose tests drive the relay over socket pairs, then builds `isx-vsock-bridge` with the Swift runtime linked in and uploads it for its arch's `integration-tests` leg and, on x86_64, the `macos-role` job.
  The bridge is the relay in front of `AF_VSOCK`: it needs only the C and C++ runtime libraries a runner already has.
  The script pins the version and each arch's SHA-256, checked on every run before anything is unpacked, and the upstream watch does not track them, so a newer Swift is a bump by hand.
  A bump takes both sums from archives whose signature it checked, with the commands in the script's header.
  The archive is cached under the key `install-swift.sh cache-key` prints, saved only by `main`; cache the archive, never the unpacked toolchain, or a hit would skip the SHA-256 check (design/testing.md, same section).
  Never use the runner's own Swift, which changes with the runner image, nor a container from a public registry (design/testing.md "Swift comes from its publisher, not from a registry").
- **`launcher-macos`** (the Mac Mini or `macos-15`, as `mac-route` picks): the same package's tests with the runner's Xcode toolchain, so the relay's Darwin half (its `kqueue` event loop and `EVFILT_USER` wakeup, `SO_NOSIGPIPE`, how a closed listener ends `accept`) is compiled and tested on every PR.
  It then builds `isx-vm`, the launcher, with `launcher/build-isx-vm.sh`, which signs it ad hoc and fails unless the signature carries `com.apple.security.virtualization` and nothing else, and checks that the binary starts and refuses an option it does not know.
  It also runs `appliance/test-agent-call.sh`, as each `integration-tests` leg does before its tunnel checks: the agent client of `test-tunnel.sh` and `measure-tunnel.sh` (`appliance/agent-call.pl`) must not shut its write side down before the agent answered, which the relay would not carry.
  The test needs no appliance (its agent is a stand-in on a Unix socket), and on macOS it runs under the bash and perl those scripts get on a Mac.
  It uploads the binary as `isx-vm-macos-aarch64` (14 days), for a Mac run by hand; the release builds and signs its own in the macOS leg of its `build` matrix.
  It boots no VM: a hosted macOS runner has no Virtualization.framework guest to relay to.
  It builds the tests and runs the bundle with `xcrun xctest`, never through `swift test`, which holds the output until the run ends, so a run that hung printed nothing (#2265).
  Apple's xctest writes each line as it goes, so the last `started` line names a test that hangs.
  Each of the relay's tests runs under a watchdog that names it and ends the run after 60 s; the step's 10-minute limit ends a hang outside any test.
  The tests of the launcher's own parts (`IsxVmCoreTests`) have no watchdog, so a hang there waits for that limit too, named by its `started` line.
- **`isx-integration-tests-native`**: installs Incus on Ubuntu 24.04, uses native binaries from the build-native jobs, runs `isx init`, starts the MITM proxy (and fails unless its log says it runs on the epoll transport, #475), builds templates (`tpl-minimal`, `tpl-test-podman`, `tpl-test-podman-rootless`, `tpl-test-docker`, `tpl-test-vm`, `tpl-test-codex`, `tpl-test-mcp`, `tpl-test-ssh`), then runs test scripts inside branched instances.
  `release.yml`'s native smoke step fails a Linux proxy binary that does not contain `EpollTransport`, since one without it still runs, on NIO.
  `test-proxy-only.sh` is the only real check of the proxy-only boundary (#1137): branches of `tpl-minimal` (no iptables) and `tpl-test-vm` must reach the proxy and nothing else after `isx branch`, after `incus restart`, and on a `--no-start` branch first started by `incus start`.
  It needs Incus's nftables firewall driver on the runner
- **`host-distro (arch)`, `host-distro (arch-ufw)`, `host-distro (ubuntu-ufw)`**: isx on hosts as users install them (#1972).
  Each boots its distribution's own cloud image as a KVM guest on the hosted runner (`scripts/distro-vm.sh`: a copy-on-write overlay, a cloud-init NoCloud seed for the user `tester`, ssh over QEMU's user-mode network) and runs `.github/scripts/test-host-distro.sh` in it, one phase per ssh login, with the native binaries from `build-native-*`.
  The phases: packages and a reboot, then ufw enabled on the `-ufw` shapes; `isx init </dev/null` installing Incus from the distribution's repository (on Arch, without `sg`, it stops for a new login and the next ssh session finishes it, exit 75 between them); the host after init (ufw still loads and stays enabled, or firewalld runs; a loopback listener answers; an HTTPS reply comes back; a second init changes nothing); `isx proxy install` as a user service with `isx doctor` clean; `isx build tpl-minimal`; a branch with NAT, a GitHub clone and `test-instance.sh --core` (its Maven checks throttled by Maven Central pass with a warning when the host is throttled too, #2278); `isx shell` to the prompt (`bench/isxbench.py`'s `run_to_prompt`); `test-proxy-only.sh` without the VM; and `isx stop`, `isx start`, `isx destroy` with `isx doctor` again.
  Stock Arch has no firewall, so init installs firewalld through pacman; the runner's own shape, ufw off and firewalld installed by init, is `isx-integration-tests-native`'s.
  Ubuntu 24.04's Incus 6.0 lacks `network_bridge_acl_devices`, so there the proxy-only phase only checks that a `--proxy-only` branch is refused and leaves nothing running (#1979).
  Images are pinned in the matrix by dated URL and the publisher's SHA-256 and cached by that checksum; `HostDistroWorkflowTest` checks the pins, the cache key and the artifacts.
  To bump one, take the new URL and its sum from the publisher, never a log: Arch's dated directory under `https://geo.mirror.pkgbuild.com/images/` with its `.SHA256` file, and Ubuntu's `https://cloud-images.ubuntu.com/releases/noble/release-<date>/` with its `SHA256SUMS`.
  Arch's `pacman -Syu` brings the image current, so its pin ages well until the mirror drops the dated directory.
  `test-instance.sh --core` skips GitHub's interception (no credential there) and stops after section 6b; sourcing `test-host-distro.sh` defines its functions without running a phase, which `TestHostDistroScriptTest` uses; `test-proxy-only.sh` takes `PROXY_ONLY_VM_TEMPLATE` (empty skips the VM) and `PROXY_ONLY_PROBE_URL`.
  Run inside an isx instance, `DISTRO_VM_TRUST=<its CA>` adds that instance's proxy CA to the guest's trust store.
- **`host-wsl (fedora)`, `host-wsl (ubuntu)`**: isx inside WSL2, as a person on Windows installs it (design/testing.md "Hosts as users install them").
  Each runs on `windows-2025`, a free runner whose WSL2 and kernel are the image's own, and installs its distribution's WSL image with `wsl --install --from-file`, left as published.
  It runs the phases of `test-host-distro.sh` as host-distro does, one per `wsl.exe` session, with the native binaries from `build-native-*`.
  It has no reboot, and no ufw shape.
  WSL's kernel has no nftables bridge family, so there the proxy-only phase only checks that a `--proxy-only` branch fails with Incus's error about the NIC and leaves nothing behind (`lacks_bridge_nftables`).
  On any other kernel a missing bridge family fails the phase (`on_wsl_kernel`).
  `test-host-wsl.sh` holds what only WSL needs: `setup` adds the user `tester`, every script of `.github/scripts/` and isx, and `before-stop` and `after-restart` stand on either side of a `wsl --terminate` under a running instance.
  After it the instance and the proxy service must be back by themselves, and `isx start`, `isx shell`, NAT and `isx doctor` must work.
  WSL stops a distribution once its last `wsl.exe` session ends, so a hidden `sleep infinity` session holds it between the steps, as a person's open terminal does.
  Images are pinned in `scripts/wsl-images.env` by URL and the publisher's SHA-256, downloaded with `fetch_pinned` and cached by that checksum; `HostWslWorkflowTest` checks the pins, the cache and the artifacts.
  No upstream watch item moves these pins, so a bump is by hand, each sum from the publisher's signed sums file, which the env file's header names.
  Ubuntu moves a point release's directory to `old-releases.ubuntu.com` once it is superseded, and the pin then fails to download once the cache entry is gone.
  The isx base image is downloaded on every run: a cache entry a Linux job saved does not restore on Windows.
  It starts no VM and opens no window, so `--kvm`, `--gui` and the VS Code setup are not covered.
- **`fresh-daemon-init`**: verifies `isx init` on a daemon that has never been initialized

**Site previews** (#2180): `preview.yml` builds a PR's site on `pull_request`, a fork's included, with no secret, and uploads `_site` as `site-preview`.
`preview-deploy.yml` deploys it on `workflow_run` with the Cloudflare token, from `main`'s copy, and never checks out, runs or sources anything of the PR; the artifact is data.
It takes the PR from the run's head repository, branch and SHA through the API, never from the artifact.
It deploys only while that SHA is the PR's open head and its author is `OWNER`, `MEMBER` or `COLLABORATOR`.
The head must be in this repository or the author's own fork, and the artifact may hold no Pages Functions entry.
`PreviewWorkflowTest` holds these invariants: never add a checkout, a local action or a `${{ }}` in a `run:` or `script:` to the two credentialed workflows.
`preview-cleanup.yml` runs on `pull_request_target` and only deletes the `pr-<N>` deployments; docs/dev/WEBSITE.md has the rest.
It takes no `paths:`, since a PR whose last push dropped its only site change still has a preview.

**`upstream-verify`** (`.github/workflows/upstream-verify.yml`, #2036) runs on every PR under `pull_request_target`, with `main`'s engine and manifest, a read-only token and no secret, and the PR's trees read as data: for each item of `upstream/manifest.yaml` whose files the PR changes, the pinned fields must be what the publisher gives the pinned version, re-hashing the downloads (design/upstream.md "The model").
For `minimal.yaml` that is the four checksums, the release's own for the assets `image_url` and `vm_image_url` download (`.github/scripts/verify-base-image-sums.sh`, as the retired `verify-base-image-checksums.yml` ran it, #1678); for `idea-backend.yaml` the `.sha256` beside each tarball, and for the index plugin's entry in it GitHub's digest of the zip (`github-asset`, design/upstream.md); for `jasolo.yaml` GitHub's digest of the runner jar; for `AntigravitySetup.java` Google's sha512 of each agy tarball, from the build's own `manifest.json`; for `starship.yaml` and `graalvm.yaml` the `.sha256` assets of the release; for `rex.yaml` the sha256 the primary metadata gives each rpm, that metadata hashed by a `repomd.xml` signed by Superlogical's pinned key (`rpm-repo`, design/upstream.md); for `zabbly-incus.env` that the signed `Release` of Zabbly's `noble` suite hashes a `Packages.gz` listing the pinned version with its epoch (`apt-repo`, design/upstream.md); for `build-kernel.sh` the sum in kernel.org's signed file; for the Maven, mvnd, Incus, Alpine and cloud-image pins the hash of a file whose OpenPGP signature is by a pinned key, or of a file a signed sums file lists (`signed-file`, design/upstream.md); for a pom's Maven Central pins, that Central lists every artifact at the pinned version and its pom hashes to the `.sha1` beside it (`maven-central`, `central-exists`); for a workflow's or `.github/actions/`'s `uses:` lines, that each commit is the one its tag comment names on GitHub (`github-action`, `tag-commit`).
A PR from a person counts an item as touched only when a field it declares differs from the merge base, so an edit of `appliance/build.sh` that leaves the Incus and Alpine pins alone asks no publisher.
A PR by the `isx-upstream[bot]` app from this repository must be, whole, `main`'s engine's regeneration of one `mechanical` or `review` item at the version its fields name, from the merge base, else it fails; it passes at once when no watched file changed, so it can be a required check.
It reads the real publisher, so it runs on a fork's PR too; never add a step that runs, builds or sources anything from the PR.
`.github/workflows/upstream-watch.yml` (**`upstream-watch`**: jobs `plan` and `publish`) runs every six hours and on `workflow_dispatch` (an optional `item`, checked against the keys of the manifest of `repo`, by default this repository's), in `Sanne/incus-spawn` from `main` only, with `persist-credentials: false`, `contents: read` and `issues: write`, and no `${{ }}` in any `run:`.
Both jobs run once per repository of `TARGETS` (this one and `incus-spawn-images`, #2210): a sibling's leg checks out the sibling and, once it is an ancestor of `main`, the engine at the commit its `upstream/engine.ref` names, and its token is limited to it (design/upstream.md "Sibling repositories"); `UpstreamWorkflowTest` holds the matrices to `TARGETS`.
In `plan`, in no environment, `upstream/engine/upstream.sh plan` downloads and verifies every item with the run's own token and prepares one commit per bump as the app (bundled under `refs/upstream-prepared/<item>`); `issues` opens the issues it wrote (a judgement item's new version, a new series, a pin the publisher no longer confirms, the kernel series' EOL; it closes an EOL issue of a series no longer pinned or ended) with that token too; the plan goes to `publish` as one artifact per watched repository, `upstream-plan-<name>`.
`publish` is the one job in the `upstream-watch` environment, whose branch policy admits `main` alone, on a runner of its own: its one credentialed step holds those two secrets alone and runs `main`'s `upstream/engine/app-token.sh` and nothing else, minting a one-hour installation token from the environment's `UPSTREAM_APP_ID` and `UPSTREAM_APP_PRIVATE_KEY`, limited to the leg's repository and to contents and pull requests write.
It masks the token and hands it on through `$GITHUB_ENV`, and the next step runs `publish` with the token alone, one PR per item on `upstream/<item>`: a sibling's engine never runs where the key was.
A final `track` job, after both and whatever they did, opens `[upstream] watch failing` when either failed and closes it on the next run where both passed; the engine needs bash 4.4 (`inherit_errexit`) and refuses an older one, so a Mac runs it with Homebrew's bash on PATH.
It replaced `update-kernel.yml`, `update-base-image.yml` (and the images repo's `repository_dispatch` to it, so its `INCUS_SPAWN_DISPATCH_TOKEN` is no longer needed) and `verify-base-image-checksums.yml`, with their `update-kernel-steps` and `update-base-image-steps` jobs and test scripts; `.github/scripts/base-image-sums.sh` and `verify-base-image-sums.sh` stay as what the `github-release` source type sources and runs.
The **`upstream-engine-steps`** job in `test-integration.yml` runs `upstream/test/run.sh`: the engine's `fetch` with `curl` and `sleep` faked (`test-fetch.sh`: a download that fails twice kept, `FETCH_ATTEMPTS` attempts waiting a second doubling, a `Retry-After` waited or past `FETCH_WAIT_BUDGET` refused at once, and a 4xx other than a 403, 408 or 429 not tried again, #2461), fixture tests of the engine's source types with fake `curl` and `gh` (a bad signature, a sum the publisher does not confirm, a URL off the allowlist, a downgrade and a version outside `within`, which must become an issue and not a PR, each refused), of the PR mechanics against a local remote (one PR per item, the pending marker before the push, the declined marker, a foreign commit on the branch, a fork's branch of the same name, a PR `main` caught up with), of the `github-action` type (`test-github-action.sh`: class judgement only, a tag ref, a missing tag comment, a non-member and one member at two commits refused, an annotated tag followed, a moved tag a pin-mismatch issue, one issue per family under one title, and a person's PR whose commit its tag does not name failed), of the `git-main-paths` type and a sibling's watch (`test-git-main-paths.sh`: the engine apart from the watched repository, a repository of another owner, a pathspec with magic and a pin found twice refused, the bump to the newest commit that changed a watched path and never to a later one that changed none, a pin off `main` a pin-mismatch issue naming the sibling, and a token of another repository refused by `publish`), of the `maven-central` type (`test-maven-central.sh`: a mechanical item, an undeclared artifact on a pinned property and a pin found the wrong number of times refused, a qualifier and a version one of a member's artifacts lacks never proposed, a member's new major an issue beside the other members' PR, and an app PR moving two items failed), of the `github-asset` type (`test-github-asset.sh`: an item per sums kind, two items on one file, a draft, a prerelease, a release missing an asset, a new major, a wrong sum, a digest the asset does not have and a link off the release), of the `rpm-repo` type (`test-rpm-repo.sh`: a version every arch lists, a pre-release before its release and the highest release of a version, a `repomd.xml` its signature does not cover or signed by an unpinned key, primary metadata it does not hash and a package off its location each refused, and a pinned version the repository dropped a pin-mismatch issue), of the `apt-repo` type (`test-apt-repo.sh`: 7.10 after 7.9 and a rebuild after the build it rebuilds, another arch's and another package's versions never read, a build missing a `with` package no candidate, the one that sorts last included, a `Release` caught mid-republish downloaded again, a `Release` its signature does not cover, signed by an unpinned key or of another suite and a `Packages.gz` it does not hash each refused, a tampered epoch failed, and a pinned build the repository dropped, or its `with` package, a pin-mismatch issue), of the `antigravity` type (`test-antigravity.sh`: a pin the stable manifests no longer name checked from its build's `manifest.json`, that file gone a failed read, a stable release rolled back below the pin, during a split rollout too, a pin-mismatch issue, a release still cooling, a tarball its sha512 does not match, a build manifest at odds with the stable one, Linux manifests naming two builds proposing nothing, a URL off the bucket, an app PR for a version no longer stable or made during a split, a stable manifest that cannot be read a failed read and a Java file whose pin lines changed shape no fields) and of `app-token.sh` against a fake GitHub (`test-app-token.sh`: the JWT verifies with the key's public half and carries the app id, the installation is looked up for the one repository, the token is limited to it and to contents and pull requests write, a missing id or key fails before any request, and a missing installation, a refused key and a refused token each say why on stderr, the installation naming the repository, #2330), and `test-slow-pipe.sh` runs `validate` on the committed manifest with SIGPIPE ignored, under a yq that delays its second line, so no engine reader, a process substitution's included, may stop yq early (#2576).
`UpstreamManifestTest` (`mvn test`) holds the manifest's shape statically and runs `upstream.sh validate`, so the two cannot drift apart unnoticed.
`.github/workflows/test-vm-kernel.yml` (**`boot (x86_64)`**, **`boot (aarch64)`**) runs when `appliance/kernel/**`, `appliance/test-vm-kernel.sh` or `minimal.yaml` change (#1255).
It builds the VM base image's kernel with `build-kernel.sh vm` and boots it with `appliance/test-vm-kernel.sh` on the VM image `minimal.yaml` pins, cached or downloaded, and checked against `vm_image_sha256`.
x86_64 boots under KVM, aarch64 under TCG; the console logs and `systemd-analyze plot`s are uploaded.
It shares the kernel-source cache key with `build-appliance.yml`, and depends on no image release.

**`signed kernel pin`** (`.github/workflows/kernel-pin-signed.yml`, #1355) runs on a change under `appliance/kernel/`: `main`'s `appliance/kernel/update-kernel-pin.sh check <file>`, with `main`'s key and `AUTOSIGNER_FPR`, on the PR head's `build-kernel.sh`, and fails unless its `KERNEL_SHA256` is the sum in kernel.org's `sha256sums.asc`, and unless the file sets `KERNEL_VERSION` and `KERNEL_SHA256` once each, as `NAME="value"` lines (a second assignment would be the one the build uses).
That catches the plain forms only: a PR that changes how `build-kernel.sh` uses its pin still needs a person to read it.
It runs on `pull_request_target` and checks out the default branch whatever the PR's base, because a PR that changed the key, the fingerprint or the script along with the pin would pass its own copy; the PR's file is read as data, and nothing of the PR runs.
The head, not the merge: a clean merge carries the head's pin when the PR changed it and `main`'s otherwise, and a conflicting one cannot merge until it is rebased and checked again.
Every edit re-runs it, a change of base included: a run whose job was skipped would show as passing over a failed one on the same head.
A PR that rotates the key therefore fails it until merged, which is the deliberate review the three-source check asks for.

The kernel pin moves through the upstream watch's `kernel` item (**`upstream-watch`** above, #2036; design/upstream.md "The model"): `upstream/engine/source-kernel-org.sh` takes every version and sum from `update-kernel-pin.sh releases` and `sum`, so the signed file is the only source, moves only forward within the pinned series as soon as a release is seen, and keeps one PR on `upstream/kernel`, opened as the app so CI runs on it.
Its PR mechanics are `update-kernel.yml`'s (#1355), kept in `upstream/engine/pr.sh` for every item: a newer release, or a `main` whose pin moved under the branch, rebuilds the PR in three steps (marked pending with a pending marker in its body, pushed with a lease on the branch as the run read it, then told the old Mac boot no longer applies and given the release's marker), so a failure at any step leaves a PR that claims nothing its branch lacks, and the next run finishes the refresh.
A branch that already carries the release, on a base whose pin is `main`'s, keeps its commit, whatever else was merged into it; a release whose PR was closed unmerged is skipped (by the marker in the PR body, not its title, stripped when the engine closes a PR itself); a PR `main` has caught up with is closed, and one proposing a newer release than the signed sums now list is neither closed nor pushed back to an older one.
A non-merge commit on the branch the app did not make stops any push or close (the run fails instead), while a merge from `main` ("Update branch") does not, and only this repository's own `upstream/kernel` counts, never a fork's branch of that name.
A release of another series opens `[upstream] kernel: series <s> available`, and kernel.org ending the pinned one (`update-kernel-pin.sh eol`) opens `[upstream] kernel: series <s> is EOL`, since the fragments, both boot paths and the Mac boot need a person; a run that fails (a signature that does not verify fails closed) opens `[upstream] watch failing`, closed by the next good run.
The PR is no longer labelled `env:macos`: the Mac runner picks kernel boots from the failing `kernel-mac-verified` check, and boots an app PR only once `upstream-verify` is green at its head (isx-workflow's `bin/mac-pick.sh`); `appliance/test-kernel-on-mac.sh` checks that itself for the head it boots, through the check run by GitHub Actions, and refuses otherwise (`test-kernel-mac-gate.sh` holds it).
`KernelPinUpdateTest` covers the script itself offline, with a throwaway signing key.

`scripts/local-incus.sh` reproduces the `isx-integration-tests-native` setup (packages, `sg incus-admin -c "isx init </dev/null"`, the default profile on the `cow` pool) on a local host, for the `validate-on-real-incus` skill.
A change to how that job prepares Incus belongs in the script too.
The script also installs `virtiofsd`, which Fedora's `incus` package does not pull in: without it Incus shares VM disks over 9p, which cannot be hot-plugged (#853).
Nested inside an isx instance it also works around what a user namespace refuses (Incus's bridge firewall rules, the unmapped subordinate-ID range, the iptables redirect); the skill says what it cannot fix there.

**A path may skip a job only by a list of `ci-changes.sh`** (#3245).
A path no list names runs every job, so a new file needs nothing.
A file on the unit-only list that a job of `test-integration.yml` or `build-appliance.yml` starts to read, run, source or push into a guest leaves that list in the same change, or that change skips the job that tests it.
A new job goes in `ci-result`'s `needs` and in one of its lists.
A gate that decides whether CI passed reads `ci-result` in place of `test-integration.yml`'s own job checks, never a count of them.
It still reads every other workflow's checks, `docs-gates` above all: on a documentation-only PR `ci-result` passes with no test run, and only `docs-gates` fails a broken docs test.

Each job runs on its own freshly-provisioned runner, so jobs never inherit each other's Incus state.
A routed unit-tests job on the Linux server runs in an isx instance destroyed after it (#2519), so it keeps that.
The exception is a routed macOS job on the Mac Mini, which is not thrown away (#2298): the runner user's `~/.m2`, the Swift and Xcode caches and the hook's turn files in `~/.isx-ci/gate` stay between jobs.
So `unit-tests-macos` restores the Maven cache only on GitHub's runner: an archive saved there restores outside the Mini's home, where the runner user cannot write (`MacRunnerWorkflowTest`).
A job that changes state other jobs or the agent runner read, such as the System keychain (`KeychainTrustMacTest`), is not run there.

**Every GitHub Action is pinned to a commit, with its release tag beside it** (#2210, design/upstream.md "The github-action source type").
A `uses:` of a repository's action is `owner/repo[/path]@<40 hex> # vX.Y.Z`, never a tag, which can be moved to other code.
`WorkflowActionsPinnedTest` fails a tag, a missing tag comment, a file with a use that the manifest's `github-actions` item does not list, and an action that is not one of its members.
The watch opens one issue when a member has a newer release; a box writes the bump with `upstream/engine/upstream.sh apply github-actions <version>`, and `upstream-verify` re-reads each tag.
A `wrangler-action` step also sets an exact `wranglerVersion` and an `npm_config_before` date, moved together by hand with a bump of that action (#3804).
A new action is added as a member, its file to the item's `files`, and its commit taken from `git ls-remote --tags`, never from a log.
`upstream-verify` reads the item's `files` from `main`'s manifest, so a new file that will hold a member's only uses is listed in a PR merged before the one that moves them there (#2873).

**A step that holds a secret runs no package installed at a floating version** (#2210).
`release.yml` publishes to COPR with `.github/scripts/publish-copr.sh`, `curl` and `jq`, in a job that holds no other publishing secret, and installs no COPR client (#3808, design/upstream.md "COPR is published without its client").
Only a release tag runs it, so `PublishCoprScriptTest` holds the script against a stand-in for COPR's API.

**An artifact a later job or the release needs is uploaded through `.github/actions/upload-artifact-retry`**, which tries once more when the first attempt fails (#1672, design/testing.md "Testing").
Diagnostic uploads (`if: always()` or `failure()`) call `actions/upload-artifact` directly.
`WorkflowArtifactUploadRetryTest` fails when a deliverable upload bypasses the action, or the action stops retrying.

**Every `actions/checkout` step is followed by a pause and a retry** (#3417, design/testing.md "Testing"): the first attempt has an `id` and `continue-on-error: true`, and a `sleep` step and a second `actions/checkout` with the same `uses` and `with` run only when `steps.<id>.outcome == 'failure'`, after the step's own `if:` when it has one.
A local action cannot hold them, since it is not on the runner before the checkout.
`release.yml`'s git checkouts fetch in a retry loop that pauses between tries.
A job that checks out gets a `timeout-minutes` both attempts fit in, which the test sets.
`WorkflowCheckoutRetryTest` fails a checkout without its retry or a job limit too short for it, and a test counting a job's checkouts counts first attempts (`WorkflowCheckout.isFirstAttempt`).

**A workflow sets up GraalVM through `.github/actions/setup-graalvm-retry`, never `graalvm/setup-graalvm` directly**, which restores the install from a cache and tries once more, after a pause, when Oracle's download fails, from an earlier month's cache entry when this month has none (#2873, #3013, design/testing.md "Testing").
In `release.yml` it is given `cache: 'false'`, so a release never builds with a cached GraalVM.
`WorkflowGraalVmSetupRetryTest` fails when a workflow bypasses the action, the action stops retrying or passing its inputs through unchanged, its cache key misses an input, a branch other than `main` saves, an earlier month's entry is saved as this month's, or a release uses the cache.

**A script or step that runs with `pipefail` never pipes into `grep -q`** (#3536): grep exits at its match, SIGPIPE fails the writer still writing, and the match reads as a miss.
Write `grep -q … <<<"$text"` or `<<<"$(command)"`, and assign a command's output to a variable first when its failure matters.
`PipefailGrepGateTest` holds it for every shell script and workflow step of the repository, but not for what `sh -c` runs, which does not inherit the option.

**A runner installs Ubuntu packages with `sudo .github/scripts/apt-install.sh <package>...`, never `apt-get` directly** (#1993, design/testing.md "Testing").
It bounds the update and the download, moves past a stalled mirror, and runs dpkg only on what it downloaded, so a crawling Azure mirror fails or recovers in minutes instead of eating the job.
Before the first attempt it lists a mirror outside `ubuntu.com` last and drops mirrors whose host does not resolve (#2146).
Its last attempt keeps only that fallback, so the fallback still gets its turn when every `ubuntu.com` mirror times out (#2388).
Of `sources.list.d`, its apt reads only `ubuntu.sources` and the files `APT_KEEP_SOURCES` names, never the runner image's own third-party sources there (#2699); `/etc/apt/sources.list` is still read in full.
A script that adds an apt source writes it before calling the script, which runs its own `apt-get update`, and names its file in `APT_KEEP_SOURCES`, or apt never reads it: `install-incus.sh` writes Zabbly's.
The name is set inside the script that runs as root, as `install-incus.sh` sets it, since `sudo` drops `APT_KEEP_SOURCES` from a step's `env:`.
Incus comes from `sudo .github/scripts/install-incus.sh [<package>...]`, never from a step that names Zabbly's repository: it writes that source with the committed key and installs the version `scripts/zabbly-incus.env` pins through the same script, for `incus`, `incus-base` and `incus-client` alike, since each depends on the next at its exact version and apt would take a dependency's newest build; it reads Zabbly's index alone first (`APT::Update::Error-Mode=any`, since noble's apt exits 0 on a failed fetch) and fails, naming the pin, only when that index lists a pinned package at other versions alone, leaving an index it could not read to `apt-install.sh`'s retries (#2733, design/upstream.md "The apt-repo source type").
`WorkflowIncusPinTest` fails on a workflow that names `pkgs.zabbly.com` or installs Incus before the checkout.
`WorkflowAptInstallTest` fails on a workflow that runs `apt-get update` or `install` itself, or calls the script before the checkout.
Scripts pushed into a guest (`test-host-distro.sh`) are not runner installs and keep their own apt calls.
Their guest's apt still gets the fallback: `distro-vm.sh boot` runs `scripts/distro-vm-apt-fallback.sh` there, which points each `ubuntu.com` archive host that does not resolve at kernel.org's mirror (#2148).

**A download in CI rides out its service's outage, never skips its check** (#2042, #3795, design/testing.md "Testing").
A file pinned by its SHA-256 is downloaded with `.github/scripts/net-retry.sh fetch_pinned <url> <sha256> <file>`, as the gitleaks install and `test-vm-kernel.yml` do, between a cache restore and a save of that file.
Key the entry on the SHA-256, cache the file as published, never unpacked, and let only `main` save it (design/testing.md "A pinned download is cached as published").
A job that builds a template restores the base image `.github/scripts/base-image.sh container|vm` names, so isx finds it in its own download cache.
A template build runs as `.github/scripts/net-retry.sh retry_download_outage isx build ...` (sourced in `test-host-distro.sh`, `test-token-rotation.sh` and `appliance/test-macos-role.sh`), and so does any new command that downloads from an outside service.
It runs the command again only when the error that ended it is in the script's `NET_RETRY_OUTAGES`; a new outage message goes in that list, never in a loop of its own.
host-distro's HTTPS check passes on a reply from github.com or one of two hosts on other networks (`https_reply_from_any`), so a GitHub outage no longer reads as the host blocking HTTPS.
`NetRetryScriptTest` holds the helpers and their callers, so a new template build in `test-integration.yml` or those scripts must go through the retry.
A `dnf install` a CI script runs in a guest goes through it as well (#3652).
`test-host-distro.sh` needs `net-retry.sh` pushed beside it, and so does `test-instance.sh` without `--core`.

**An exec Incus could not attach is tried again, never a command's own failure** (#2084, design/testing.md "Testing").
Moments after a start, incusd has ended an exec with exit 255 because its forkexec helper could not attach to the guest, so nothing ran there; `GUEST_EXEC_NO_ATTACH` in the helper holds both messages Incus gives for it.
`test-proxy-only.sh` and `test-host-distro.sh` exec only through `.github/scripts/guest-exec.sh`'s `guest_exec`, which tries such an exec again after 1, 2 and 4 seconds and returns any other result at once.
`test-proxy-only.sh`'s no-egress checks pass only on curl's own codes for a connection not made (`curl_fails_in_guest`), never on an exec Incus could not run (exit 1 or 255) or a missing curl.
`GuestExecScriptTest` holds the helper and its callers, and host-distro pushes `guest-exec.sh` beside them.

**No CI job boots the appliance under the launcher.**
Both arches boot under QEMU; this is worth stating precisely, because the runner list makes it look like more:

| where | what it does with the appliance |
|---|---|
| `test-integration.yml` → `integration-tests (x86_64)` (`ubuntu-26.04`) | boots it under `qemu-system-x86_64` with KVM and vsock; full tunnel checks, backstop, native `isx`; then again in `remote` proxy mode on a tap network for the DNAT data path |
| `test-integration.yml` → `integration-tests (aarch64)` (`ubuntu-24.04-arm`) | boots it under `qemu-system-aarch64` with **TCG** (the arm64 runners expose no `/dev/kvm`) and vsock; smoke test, tunnel checks and the `remote` proxy data path, but not the backstop (a fixed 3-minute wait that is arch-independent) or native `isx` (CI builds no arm64 CLI). vhost-vsock works under TCG, and the appliance reaches `ISX READY` in about 20s |
| `build-appliance.yml` → `build_x86_64`, `build_aarch64` (`ubuntu-26.04`, `ubuntu-24.04-arm`) | builds, checks size and embedded version, caches, uploads. Never boots it |
| `test-integration.yml` → `unit-tests-macos` (the Mac Mini or `macos-15`) | nothing: runs `mvn test` on the host, the macOS half of the Java code only |
| `test-integration.yml` → `launcher-macos` (the Mac Mini or `macos-15`) | nothing: runs the launcher relay's tests over socket pairs, the Darwin half of the Swift code only, and builds and signs `isx-vm` without starting a machine |
| `release.yml` native matrix (`macos-15`) | builds the native CLI/proxy for macOS 15 on Apple Silicon (Intel Macs are not shipped since Quarkus 4, #1693; `IntelMacNotShippedTest`) and builds and signs `isx-vm` (`launcher/build-isx-vm.sh`), and smoke-tests the *binaries* -- `--version`, `--help`, completions, `templates list`, `isx-vm`'s signature and its refusal of an unknown option; the release job then checks each one's recorded minimum macOS. Never starts a VM, and runs on `v*` tags and `workflow_dispatch` |

**Runner labels are pinned, and retired ones are caught by a test.**
Workflows name a versioned label (`ubuntu-26.04`, `ubuntu-24.04-arm`, `macos-15`), never `ubuntu-latest` or `macos-latest`.
That holds for API-only jobs too: GitHub annotates every run of a job on a floating label before it migrates, and a migration should be a change someone makes (#1679).
The binaries' minimum macOS no longer follows the runner.
It is the root pom's `macos.deployment.target` (15.0, Sequoia, #1086), linked in by a macOS-activated profile.
The release job's "Check macOS binaries' minimum macOS" step (`scripts/check-macos-minos.py`) fails unless every macOS artifact the release uploads records exactly that `minos` (see design/native-image.md "The minimum macOS is set by the build").
The Homebrew formulas declare it as `depends_on macos: :sequoia`, which `release.yml`'s tap step writes from `MACOS_MIN` on every release (`.github/scripts/update-homebrew-formula.sh`, which also moves the `isx-vm` resource and removes the caveats' vfkit upgrade note, `HomebrewFormulaUpdateTest`); README and `docs/dev/HOMEBREW.md` state it.
GitHub retires old images (`macos-14` with its `-large`/`-xlarge` variants, #1000), and a job on a removed label waits for a runner that never comes.
Because `release.yml` runs only on `v*` tags, nothing but the next release would notice, so `WorkflowRunnerLabelsTest` fails on `macos-14` or older and on `ubuntu-latest` or `macos-latest` in any workflow.
It also fails when `MACOS_MIN` is not Homebrew's name for the deployment target, when a release runner is older than the target, and when the release job no longer runs the check over `artifacts/native-macos-*/*-macos-*` (every macOS binary, not the build's `SHA256SUMS` beside them).
When GitHub announces the next retirement, raise its bound and move the labels together; a newer runner does not move the minimum.

**No machine can start on GitHub-hosted macOS runners, and this is structural.**
Every hosted macOS runner, the paid `-large`/`-xlarge` ones included, is itself a macOS VM, and Virtualization.framework offers nested virtualization only to *Linux* guests.
A probe on `macos-14`, `macos-15`, `macos-26` and `macos-15-intel` failed with `VZErrorDomain` "Virtualization is not available on this hardware" (Intel: "failed to start") before the guest ran any code, and third-party per-minute macOS runners are VMs too (#774).
Testing the launcher with a machine needs a **bare-metal** Mac, as a self-hosted runner that gates releases (tags / `workflow_dispatch` behind a protected environment, never PRs).
The Mac Mini that runs `unit-tests-macos` and `launcher-macos` for trusted PRs (#2298) starts no machine in them, so it does not change this.
Until one exists, the manual pre-release run of `appliance/test-boot.sh` and `appliance/test-with-isx.sh` on a Mac is the gate. #791 is the Mac verification plan and the brief for that runner.

**What the vsock-bridged boot covers.**
The topology is `Unix socket → [tunnel] → AF_VSOCK → in-guest forwarder → incusd`, and only `[tunnel]` differs between a Mac and CI.
`integration-tests` puts the launcher's own relay there: `isx-vsock-bridge 3 <socket>=<port> ...` (`launcher/Sources/isx-vsock-bridge`) listens on the paths isx looks for (`vm.incus.sock`, `vm.agent.sock`) and dials the guest over `AF_VSOCK` where the macOS launcher asks Virtualization.framework for a connection (#2031).
So the code that decides when a connection ends is the code a Mac runs, and a relay that held a closed connection open, as vfkit's did, would fail the two forwarder checks here.
The remote proxy boot and the `macos-role` job bridge with the same binary (`VSOCK_BRIDGE`, which both scripts take; without it they use `socat`, for a run by hand), so the `incus` client's and isx's own requests cross the relay too.
After the tunnel checks the job sends the bridge `SIGUSR1` and requires `waiting 0 held 0` for every socket: the relay itself must hold no connection the checks closed.
`appliance/test-tunnel.sh` (shared with `test-boot.sh`'s launcher path on a Mac) then checks: the Incus API through the forwarder; every `isx-agent` verb and its argument validation; that 16 and 32 concurrent connections are all accepted and every forwarder child exits afterwards (the baseline `isx doctor`'s leak count assumes); that requests are served past connections that sent nothing or 7 bytes, which incusd then closes near its 3s initial-read deadline (#1313); that the `socat -T 180` backstop reaps a silent connection no earlier than the floor; and no-reboot `forwarder-restart`.
The backstop is timed against a test-only silent endpoint, since incusd no longer holds a silent connection: `isx.test_silent_vsock=8444` on the kernel cmdline makes `incus-spawn-vm-init` put the production forwarder in front of a guest socket that never answers, and the job bridges it like the other two.
The smoke test checks the same STARTTLS behaviour in the guest, on the local socket, on both arches.
The native `isx` then connects through the same socket: the runner has no native Incus, so `IncusApi.tryConnect` falls through to the vsock candidate exactly as on macOS.
It does **not** prove Virtualization.framework's side of a connection: whether a close the relay makes on the framework's descriptor reaches the guest is checked on a Mac, by `test-boot.sh` under `isx-vm` (`kernel-mac-verified`, below).
The job runs in parallel with `isx-integration-tests-native`, which is longer, so the ~3 minutes of backstop wait adds no wall-clock to the workflow.

**What the remote proxy boot covers** (#1585).
On macOS `isx-proxy` runs outside the VM, which boots with `isx.proxy=remote`: `incus-spawn-vm-init` DNATs the bridge gateway's `:443` to the VM's default gateway, and the bridge's `ipv4.nat` masquerades it.
The Linux jobs never take that path, which is how #1582 shipped.
`appliance/test-proxy-remote.sh` boots the appliance that way, after the tunnel checks, on a tap device standing in for the Mac's NAT: the host holds `192.168.177.1` and serves the VM a DHCP lease (`dnsmasq`), so the guest's default route is the host.
A `socat` listener on the host's MITM port stands in for `isx-proxy` and answers each connection with the peer address and first line it saw.
Two containers from a busybox image built on the runner (not images.linuxcontainers.org, #1558), at static addresses with `security.ipv4_filtering`, connect to the gateway's `:443`.
Both must reach the host and arrive from the VM's leased address, never their own: the premise of identifying macOS callers by proof (`MitmProxy.proofMayIdentify`).
It boots the disk with `snapshot=on`, uses its own vsock CID, and takes about 10 s under KVM.
Its gateway, MITM port and `isx.proxy=remote` are copied from `VmManager.kernelCmdline()`, and `RemoteProxyTestCmdlineTest` fails when the two part.
It does **not** run `isx-proxy` or `isx`; the `macos-role` job does.

**What the macOS-role job covers** (#1800).
Released binaries take their platform role from the OS they run on, and nothing at run time changes it, so the job runs a test-only build: the uber-jars with `Platform.class` replaced by one pinned to macOS (`scripts/macos-role-build.sh`).
`appliance/test-macos-role.sh` boots the appliance with `VmManager.kernelCmdline()`'s command line and the VM's MAC (`RemoteProxyTestCmdlineTest` fails when they part), on a tap network with DHCP, DNS and NAT, and bridges its vsock ports onto isx's sockets with the launcher's relay (#2031).
Stand-ins replace what only macOS has: QEMU named in `vm.pid`, the lease in `/var/db/dhcpd_leases`, a `/usr/bin/security` whose admin domain trusts one CA, and `echo-server.py` as GitHub's API, trusted only through it.
It runs `isx init`, builds `tpl-minimal` and a template that runs `gh` on its own account, branches it plain, pinned and `--mcp-client`, and checks who was served what, that no known proof was refused, and that a forged proof and the host's own request get no credential.
It lists a port in `exposed-host-ports:` and checks the relay's macOS caller rule (#2135): a branch reaches it at `host.isx.internal`, the host and a peer in a network namespace are refused, and an unlisted port and a `--proxy-only` branch reach nothing.
It checks a branch's `limits.memory` is the default share as a percentage, that its `memory.max` is that share of the VM's RAM, and that a process allocating past it is killed at the ceiling (#3569).
About a minute under KVM; it needs internet access for the builds.
It does not run the native macOS binaries, the launcher or the real Keychain.
Keeping the test build out of a release is `check-platform-role.sh` in `release.yml`, `PlatformRoleFeature` and `PlatformRoleBuildGuardTest` (design/testing.md "The macOS roles, tested on Linux").

Findings this surfaced, each fixed or documented where it lives: the forwarder's socat listen backlog (default 5) refused concurrent connects (3/16, 12/32), and one exec opens about five; incusd's local listener stalled every new connection behind one that had sent nothing (see `incus.md`; fixed by a backport in #1313); incusd closes idle keep-alive connections after 30s.

The host half is covered in `unit-tests`.
The Java compensations for the tunnel's behaviour under vfkit (exec completion via `/wait`, the adaptive drain, per-fd keepalive pings, the watchdogs, stale-connection recycling, the fast `tryConnect` probe) run against `LossyIncusServer`, a fake daemon on a Unix socket that misbehaves the way vfkit's tunnel did -- see `incus.md`.
Still uncovered: the launcher's machine itself, and boots under its hvc0 console and devices.
So anything touching the kernel config, the console, or the boot path still needs a boot on a Mac before it ships (#791).
For the appliance kernel this is a check, not a habit: **`kernel-mac-verified`** (`.github/workflows/kernel-mac-verified.yml`, #1355) fails a PR whose merge changes the kernel's inputs until a Mac boot of a build with exactly those inputs is recorded.
The inputs are what `appliance/kernel/kernel-fingerprint.sh` hashes, by their git blobs: `appliance/build.sh`, and in `appliance/kernel/` `build-kernel.sh` and `isx*.config`.
Every other file in `appliance/kernel/` is listed there as not an input, and an unlisted one fails the fingerprint, so a new file is classified before it can change the kernel unseen.
The compiler is not covered (design/macos-and-vms.md "The Mac boot is recorded against what it booted").
`build-appliance.yml` puts the fingerprint in the appliance's cache key, so the image always covers its kernel's inputs, and writes `kernel-inputs` beside it: the commit it built (on a PR, the merge `actions/checkout` made), the fingerprint and `KERNEL_VERSION`.
On the bare-metal Mac, `appliance/test-kernel-on-mac.sh <pr>`, run from a clean checkout of `origin/main`, takes the `appliance-aarch64` artifact of the newest successful `pull_request` run of `build-appliance.yml` on the PR's head, refuses it unless its `kernel-inputs` names the PR's merge as GitHub has it now (a build from before the base moved is not what would be merged; a push rebuilds), fingerprints that merge with its own `main` copy of the script, as the check does, checks the kernel's `Linux version` banner against the merge's `KERNEL_VERSION` (`X.Y` reports `X.Y.0`), runs `test-boot.sh` and `test-with-isx.sh` on it, posts a `### Mac kernel verification` record (head, build, fingerprint, run, artifact sums, machine, each result) and sets the status `isx/mac-kernel-boot` on the head (`success` only if all passed, description `fingerprint <fp>`), then re-runs the check.
`test-boot.sh` boots under `isx-vm`, built from the same `main` checkout by `launcher/build-isx-vm.sh` (it needs the Xcode command line tools' Swift), so the Mac boots `main`'s launcher with `main`'s scripts; `ISX_VM=<program>` names another.
Every tunnel check is strict there, as in `integration-tests`: the `KNOWN` exception for vfkit's leak (#785) went with vfkit (#2031).
For a failed step the record adds the `FAIL:`, `ERROR:` and tally lines its log printed, which carry the checks' counts, before the log's last 40 lines (#2033), and takes none of them from the guest console `test-boot.sh` quotes after its tally.
The full logs, the guest's serial console included (`test-boot.sh` keeps it in `SERIAL_LOG` when that is set), stay on the Mac: in the run's work directory, which a run with a failed step or check keeps with only `kernel-inputs` of the artifact, and in `~/.cache/incus-spawn/kernel-mac/pr-<n>/`, which the PR's next failed run replaces.
The record is public, so what it takes from a log has the work directory, the home, the host name and the user name replaced (`<work>`, `~`, `<host>`, `<user>`).
Before it fetches anything of the PR it refuses, with no override, a PR whose author or head repository is not Sanne, the bot or the `isx-upstream[bot]` app (its `TRUSTED` list, #1385, #2036): that PR's own `build-appliance.yml` built its image, and the boot shares the Mac user's whole home, `gh` token included, with the guest (`VmManager`'s virtio-fs share).
An app PR is picked for a boot only once `upstream-verify` is green at its head, so a stolen app key cannot get arbitrary appliance code booted with the verifier's credentials (design/upstream.md "Threat model").
Sanne re-pushes an external kernel change as her own branch to have it booted.
It also refuses unless its checkout is `origin/main` with nothing changed or untracked, since everything it runs holds the verifier's credentials, and unless `strings` is installed and `gh` is logged in as one of the check's `VERIFIERS`, so a boot never posts a failure or a record that cannot count.
It fetches the PR's merge without `--depth`, which would turn the Mac's full clone shallow.
A re-run of the check repeats the workflow of the run it repeats, so after `main` changes the gate or its input lists the check stays red until a push to the PR; the script says so.
The check passes on a `success` for the fingerprint of the PR merged into its base, set by a login in its `VERIFIERS` (Sanne, Sanne-ai-bot), on the head or on a commit one of their records names, so a rebase that leaves the kernel alone keeps the boot, and a base that changed the kernel under the PR does not; on each commit the newest status a verifier set is the one that counts, and it passes only as a success for that fingerprint; a verifier's failure of the same fingerprint on any of those commits, newer than that success, withdraws it.
A PR that touches neither `appliance/build.sh` nor `appliance/kernel/` passes from its file list alone; for one that does, it waits up to two minutes for GitHub to merge the new head and fails if `refs/pull/<n>/merge` still merges another, and an API error fails it rather than reading as "no boot".
Nothing re-runs it when the base branch moves, so a base that changes the kernel under a green PR is caught only if branch protection requires branches to be up to date before merging.
Both the check and the Mac fingerprint with `main`'s `kernel-fingerprint.sh`, so a change to what it counts as an input, or a new file in `appliance/kernel/`, goes in a PR of its own first.
It runs on `pull_request_target` and checks out the default branch, so it is `main`'s copy that runs, whatever the PR's base: a PR cannot change its own gate, and the check reads the PR only as git trees and through the API, with a read-only token; never add a step there that runs anything from the PR.
It takes the PR's head from the API rather than `github.event.pull_request.head.sha`: a `pull_request_target` workflow that names it matches leaktk's "vulnerable workflow" rule and fails `scan-leaktk`, and that rule is worth keeping for the day a step does check the head out.
The **`kernel-mac-gate-steps`** job in `test-integration.yml` runs both scripts on a fixture repository with `gh` and the Mac faked (`.github/scripts/test-kernel-mac-gate.sh`).
A green CI is not evidence that the launcher's machine behaves.

**The launcher is compared with vfkit on the same Mac, and no check waits for it** (#2031).
`bench/vm-launcher-compare.sh --old=<isx> --new=<isx>` runs on a Mac, against its own VM, with an isx that runs vfkit (a development build of the base commit, so both boot one appliance; the previous release boots its own) and one that runs `isx-vm`, in alternating rounds (design/macos-and-vms.md "Comparing the shipped launcher with vfkit").
It measures start, stop, idle memory and CPU, the machine process's descriptors, a branch to its prompt, exec, disk, share and network throughput in an instance, and `appliance/measure-tunnel.sh` on the VM's sockets; `--sleep` adds a minute of sleep under each, and needs `sudo -n pmset`.
It prints a table of medians, ranges and counts, flags a new median a tenth worse, and keeps the raw values in `~/.cache/incus-spawn/launcher-compare/`.
It is a measurement, so it counts only from a Mac that was otherwise idle; it posts nothing.

The appliance cache key hashes `appliance/**` except `appliance/test-*.sh`, the tunnel scripts' agent client (`agent-call.pl`), the tunnel's measurement scripts (`measure-tunnel.sh`, `tunnel-hold.pl`), `appliance/*.md` and `appliance/kernel/vm*.config`, which never enter the image, and appends the kernel's fingerprint, so editing a test script, a measurement script or a VM kernel fragment does not force an appliance rebuild.
Anything `build.sh` copies into the image (`root/`, `config.sh`, the kernel) must stay inside the hash.

Each Maven job keeps a cache of its own, `maven-<job>-<hash of the poms>` (`macos-maven-<job>-` on macOS), and builds through `.github/scripts/mvn-ci.sh` (#2307).
`macos-keychain-trust.yml` lets only `main` save its entry, since pull requests' copies crowded the quota (#3795).
`actions/cache` saves a key once and never updates it, so one key shared by jobs that resolve different modules held only what the first job to finish needed, and the others downloaded the rest from Maven Central on every run.
After an exact hit the script builds offline, so a Maven Central 429 cannot fail the job; without one it builds online, and the job saves what it downloaded.
If an offline build fails for a missing artifact it warns that the cache was incomplete and builds again online, and any other failure (a test) is returned as it is.
Online, the resolver retries 429 as well as 503, up to 8 times with pauses of up to 60 s (the defaults retry 503 alone, 3 times).
A `-fallback` twin of a routed macOS job uses its job's key, since it runs the same steps when the Mac Mini gave them up (#2298).
A job restores only its own caches, never another job's, so its cache holds what it needs and no copy of the others' (each would be a superset of them all, against the repository's cache quota).
`MavenCiScriptTest` holds the script and that every Maven cache step is its job's own and its build goes through the script.
`release.yml` keeps no Maven cache, and every one of its Maven calls goes through the script with `false`, so it builds online and retries a 429 (#3243); `MavenCiScriptTest` holds that too.

The kernel-source cache (`/tmp/kernel-cache/`) is keyed `kernel-source-<version>-<sha256>`, both read from `appliance/kernel/build-kernel.sh`.
That script downloads only from kernel.org and checks `KERNEL_SHA256` on every run, a cache hit included (#1128).
The save step runs only on `main` and after a verified build, but `actions/cache` never overwrites a key.
With a version-only key, an entry saved before the check existed (possibly the GitHub `.tar.gz`) or under a since-corrected pin would be restored, and fail or be re-downloaded, on every build at that version.

**A release publishes `SHA256SUMS` for every asset, and `get-isx.sh` installs nothing that does not match it** (#2080).
Each `build` job records its binaries' sums in its artifact ("Record checksums"); the release step lists its assets once, and `.github/scripts/release-sha256sums.sh` writes the sums from that list, refusing an artifact that no longer matches its build's sum.
A `workflow_dispatch` runs the dispatch-only `checksums` job instead, which uploads the file as an artifact and publishes nothing.
`GetIsxScriptTest` runs `get-isx.sh` against a stand-in `curl` and fails when it fetches an asset the release step does not list; `check-macos-minos.py` is given `*-macos-*`, so the sums beside the binaries are not mistaken for one.

**Release asset names are a contract with the CLI.**
`release.yml` publishes the appliance kernel as `vmlinuz-<arch>.gz` (gzipped there, not by `build-kernel.sh`, which still emits a plain `vmlinuz` for local QEMU and launcher runs) and `VmManager.downloadKernel` gunzips it on the way into `~/.isx`.
Renaming an asset on one side breaks the other, with the twist that a dev build resolves its appliance version to the *latest* release rather than its own.
This is why the download falls back to the pre-`.gz` name instead of failing.
Change both sides together, and keep the fallback until no reachable release predates the rename.

`fresh-daemon-init` exists because `isx-integration-tests` runs `incus admin init --minimal` *before* `isx init`, which populates the default profile -- so it cannot catch `isx init` failing to populate it itself.
It installs Incus and creates only the storage pool, with no `admin init`, reproducing the state where a pool exists but the default profile is empty (every instance creation then fails with "Failed getting root disk: No root device could be found").
It asserts the profile has a root disk and a NIC, then launches a real instance and runs a command in it -- a profile that merely looks right can still name a bad pool or a missing network.
The instance's image is a static busybox the job builds and imports itself, not one from images.linuxcontainers.org, whose outages otherwise read as isx regressions (#1558).

Note that `isx init` is not run against the QEMU appliance VM: on Linux it provisions a *native* Incus, and the appliance has its own provisioning.
The vsock-bridged boot in `integration-tests` exercises the client path to the appliance instead (`isx` over `vm.incus.sock`), which needs no `init`.
`appliance/test-with-isx.sh` stays macOS-only because it has isx *boot* the VM, and isx boots it only under the launcher (Linux users run native Incus; design/macos-and-vms.md "A Linux appliance mode").
The appliance also provisions Incus with its own shell script and never calls `isx init` -- the "ensure default profile has a root disk and NIC" invariant is implemented twice, in `incus-spawn-vm-init` (shell, in-VM) and `IncusClient.ensureDefaultProfileDevices` (Java, host).
Keep the two in sync.

The `isx-integration-tests` job exercises six environments: a container (from `tpl-minimal`), a podman container with the default rootful socket (from `tpl-test-podman`), one with every non-default `podman` parameter (from `tpl-test-podman-rootless`), a Docker container with Compose (from `tpl-test-docker`), a codex container (from `tpl-test-codex`), and a VM (from `tpl-test-vm`).
The accounts scripts below branch two further instances of their own.
Test scripts live in `.github/scripts/`; a script pushed into a guest cannot use awk (the base image has none; grep, sed and bash do the job):

- **`test-instance.sh`**: pushed into containers and VMs, tests proxy interception (Maven/GitHub HTTPS), git clone, passwordless sudo, systemd lifecycle, `/tmp` on disk (#1561), a root mounted `noatime` with no unit of isx's in the guest for it (#2860, #3026), DNS interception (A to the gateway, no `::` or real AAAA answer, #814), login shell env vars, the stored agent instructions, with each location in `EXPECT_AGENT_LINKS` a hardlink to them and the others absent (#1788), TLS certificate quality, and tool-contributed proxy credential injection (section 9 verifies bearer token injection via a test fixture tool `.github/test-fixtures/tools/test-proxy-tool.yaml` and a local HTTPS echo server at `echo.incus-spawn.test`).
  Uses `assert()` / `assert_eq()` shell helpers.
  Its Maven downloads go through `fetch_matching`, which reports an non-200 answer (Maven Central sometimes refuses a runner with a 403) with the status and `Server` header, and its TLS checks pass on any HTTP answer, so a refusal fails section 1 alone (#1810).
  It first retries such an answer, six attempts in all, waiting its `Retry-After` or 5 s doubling each time, at most 60 s, about two minutes in all without a `Retry-After` (#2063).
  Maven Central's rate limit (429) and its passing refusals clear, but Cloudflare's 429 has outlasted 30 s without a `Retry-After` (#2268).
  A 429 has also outlasted all six attempts, Maven Central throttling the runner itself (#2278).
  When every failed check was such a 429, the script exits 75 instead of 1, and `assert_fetch` counts those checks.
  The host-distro jobs then ask Maven Central from the host without the proxy (`instance_checks_pass` in `test-host-distro.sh`).
  A 429 there too passes the check with a `::warning::` in the run's summary; any other answer fails it as the proxy's fault, and no answer fails it too.
  The other jobs that run the script still fail on 75, except the native job's container run, which asks Maven Central from the host as well (`maven_throttle_tiebreak` in `maven-ci.sh`).
  A 404 with a positive `Retry-After` counts as throttling there and in `fetch_matching` (#2422).
  A `Retry-After` longer than the wait left of `FETCH_WAIT_BUDGET` ends the fetching at once, since Central names hours for a blocked runner (#2447).
  CI's `config.yaml` names Google's mirror of Maven Central in `maven-mirrors:` (the native job and the host-distro legs; `maven_ci_mirrors_yaml`), so a cold download never asks Central.
  Section 1 fetches the junit jar, the jar again and its `.sha1`, and the other checks use the cached jar.
  The jar's second fetch is the one request Central gets, because the proxy confirms a mirrored copy at its next use.
  The `.sha1` comes last, since the mirrored copy is committed unconfirmed and a `.sha1` asked before the confirmation goes to Central too.
  The host grades the proxy log from where it was before the checks (`grade_maven_proxy_log`): `from its mirror` and a cache summary with `confirmed first` pass, `unconfirmed` (Central throttled) passes with a `::warning::`, anything else fails.
  Only the first run in a proxy sees both, so the native job grades its container run alone.
  `maven-central-watch.yml` downloads one artifact from Central daily without the mirror, and opens an issue only after three days in a row of refusals.
  Sourcing the script defines its helpers without running checks, which `TestInstanceScriptTest` uses.
  Before it, the "Test container" step checks the branch's `memory.max` is `ResourceLimits.CONTAINER_MEMORY_SHARE` of the runner's RAM to the MiB and its `memory.swap.max` the runner's RAM (#3372), on Ubuntu's Incus.
  After it, the "Test container" step writes a file to `/tmp`, runs `incus restart` and checks the file is still there, waiting at most 60 s for `local-fs.target`.
- **`test-airgap.sh`**: runs on the host.
  Branches `tpl-minimal` with `--airgap` and asserts on the *expanded* devices (no `nic` at all), the `network-mode` stamp, and from inside that the started branch has no interface but loopback and cannot reach the internet.
  A `proxy` device bound in the instance, from a profile of the test's own on a copy of `tpl-minimal` (not the default profile: Incus refuses a non-NAT proxy for the VMs using it), must be masked too and unreachable from inside; a second one added after the branch must be masked by the next `isx run` (#1518).
  Then branches it again without `--airgap` and asserts the NIC, the proxy and an address come back, and that `curl` through the proxy now succeeds: the positive control for the checks that it cannot.
  The positive control may try three times, since the device's connection out to 1.1.1.1 can hang (#3045); a no-egress check never retries and passes only on curl's "connection refused", since a timeout means something listened.
  It needs a real Incus because the bug it guards (#813) was Incus semantics.
  Removing an instance device that overrides a profile device only drops the override, so the NIC must be masked with `type: none` instead.
  A fake that drops removed devices from `expanded_devices` passes either way.
- **`test-ssh-host-keys.sh`**: runs on the host.
  Branches `tpl-test-ssh` (`tpl-minimal` with the `sshd` tool) and connects with herdr's own ssh options, `StrictHostKeyChecking=yes` among them (#1863).
  Only the start alias's check keeps herdr's 10 s `ConnectTimeout`, which is what it claims to meet; the key checks wait up to 60 s (#2119).
  A branch's files are copies with a cold page cache, so its first connection reads `sshd-session` from disk, and a disk the previous step left busy stretched that past 10 s.
  That did not explain a first connection closed after 35 s with no reason given (#2129), so a connection that should work and fails now prints what each side saw.
  That is ssh's `-vvv` log with a UTC time on each line, Incus's events for the instance's execs from an `incus monitor` the script runs throughout, the guest's sshd journal and the host's kernel log.
  The Incus events say whether the command ran, when it stopped and with what status, and whether the operation itself failed.
  It checks the keys are pinned under the name and the stamped address, and that strict ssh connects by name and, with `HostKeyAlias` dropped from a copy of the block, by address.
  Then it regenerates the guest's keys, checks strict ssh is refused, and checks `isx stop` and `isx start` pin the new ones.
  After `isx destroy` no `known_hosts` line or Host block names the instance.
  Only a real Incus runs the probe's guest script against a real sshd, so only this proves the probe carries the keys.
- **`test-exec-stdin.sh`** (host-side): an exec must keep running after its stdin ends and return its output (#2734), the path Incus 7.7 broke with SIGPIPE (#2720).
  It branches `tpl-minimal` and pushes random blobs, a larger pack than the push that failed in #2720, to `isx://` through `git-remote-isx`, which "Install isx" puts beside the binaries.
  It clones, pushes back and fetches, checking each commit ID.
  Then it runs `isx exec -i` on a command that reads its stdin, sleeps a second and prints how many bytes it read.
  Only the git checks catch #2720: `isx exec` runs its command under `su`, which survives the SIGPIPE, so keep a check that must fail on that bug on a direct exec, as `git-remote-isx`'s is.
  It is the only PR job that pushes to an instance or forwards stdin; `IncusApiLiveTest#execBidirectionalCommandOutlivesItsStdin` has the same shape but skips without Incus.
- **`test-podman.sh`**: pushed into the podman container, tests rootless podman (pull, run, build).
- **`test-project-proofs.sh`**: creates a project from an authenticated Git fixture served by `echo-server.py`, checks its selected account during pre-build and update, and checks revocation, shutdown and address release after success and failure.
  The fixture rejects clones without the synthetic selected credential, so a public repository cannot hide missing proof delivery.
- **`test-podman-rootless.sh`**: pushed into the `tpl-test-podman-rootless` container (`mode: rootless`, `short-names: permissive`, `compose: true`), tests that `/run/docker.sock` and `/var/run/docker.sock` point at agentuser's socket with the system `podman.socket` left disabled, that an unqualified name pulls from docker.io without a prompt, that `podman-compose` is installed, and a PostgreSQL container run as agentuser.
  The short-name check pulls `testcontainers/ryuk`, which has no alias in Fedora's `shortnames.conf`; `alpine` and `postgres` do, so pulling them would pass under `enforcing` too.
- **`test-docker.sh`**: pushed into the `tpl-test-docker` container (`compose: true`), tests that Docker comes from Docker's repository with its key pinned and imported, that `iptables` is `iptables-nft`, that `docker.socket` is enabled and agentuser reaches it through the `docker` group, a plain and a privileged container, and a Compose service on a published port.
- **`test-codex.sh`**: pushed into the codex container, tests the built-in `codex` tool end to end -- that `CodexSetup` installed the CLI and wrote the template's `model`/`effort` parameters and the unattended settings into `~/.codex/config.toml` (including the selected permission profile's full filesystem and network tables).
  It checks that `codex exec` reports `danger-full-access`, that the login environment and `auth.json` hold the current proof, and that a request presenting that proof receives the real key for `api.openai.com`.
  An anonymous request must not expect injection under proof enforcement.
  Asserting against what the tool actually wrote is the point: the hand-rolled `config.toml` fixture this replaced would have kept passing after `CodexSetup` changed underneath it.
  `tpl-test-codex` deliberately sets non-default `model`/`effort` so the test can tell template parameters from built-in defaults.
- **`test-mcp-client.sh`** (host-side): `isx branch --mcp-client` registers `isx mcp` in the instance's Claude Code and Pi, and a copy loses both on its first start (#1182).
  `tpl-test-mcp` carries the fixture tool `test-claude-stub.yaml`, a `claude` on the system PATH that records its calls, so no Claude Code install is needed and the test can show none was made.
  It also carries `test-pi-stub.yaml`, a `pi` in `/usr/local/bin` (where the `pi` tool's npm install puts it) that records its calls and keeps its entry in `~/.pi/agent/mcp.json`.
  Asserts the branch reached the endpoint through the real proxy bridge and host `isx mcp` (`McpClientCheck`), that the agent's own edit put the entry in `~/.claude.json` with no `claude` call (#3380) and `pi mcp add` ran once as the agent (Pi's entry with its secret header command and `--exposure direct`), root's markers, that the next start (`isx run --action=no-such-action`, no terminal) runs neither agent, and that `isx branch --from` the stopped coordinator removes entries and markers while an ordinary branch calls nothing.
- **`test-mcp-delegate.sh`** (host-side): the native host `isx mcp` runs `create_instance` and two `delegate`s on `tpl-test-delegate`, built by the script with the fixture tool `test-claude-worker.yaml`, a stub named `claude` that records its calls and exits 0 (#3030).
  The fixture overrides the built-in `claude` tool, its proxy entries and its credential check, so it is in `~/.config/incus-spawn/tools/` only while the script runs, which also restores `mcp.yaml` on exit.
- **`test-accounts.sh`** + **`test-account-switching.sh`**: per-instance credential accounts.
  Two instances are branched from one template differing only in `--account`, so the assertion is the claim: one shared proxy, different real credentials, decided by who asked.
  The first runs inside each instance (its token names its own account, and no real token is anywhere in the container).
  The second runs on the host and drives `isx account set` against running instances.
  A re-point takes effect on the next request with nothing restarted, and an instance pinned to a deleted account is refused rather than served the default, and `isx account unset` returns an instance to the default live.
  Step [5] moves the Claude default to a Pro/Max account and asserts the proxy refuses the API-key-built instances' Claude requests (with the `isx account set` fix in the body) while their other credentials keep working, then restores the config.
  Both lean on the fixture tool `.github/test-fixtures/tools/test-account-tool.yaml` (namespace `testAccountTool`, domain `echo-accounts.incus-spawn.test`), kept separate from `test-proxy-tool.yaml` because that one pins the flat pre-accounts layout and both shapes must keep working.
  **No real credential is involved**: `echo-server.py` answers GitHub's `/user` and `/user/emails` as whichever account a `ghp-acct-<name>` token names, so it can play two identities at once -- which one real token never could.
  **`test-git-identity.sh`** uses that: an instance pinned to `github=agent` must *commit* as that account, not merely push with its token.
  It runs twice against `acct-gh` -- once before `isx account set ... github=agent` (asserting the template's baked `ci-user` identity) and once after -- so a pass means the re-point actually changed the identity rather than finding one that was already right.
  Its argument is the *login* the echo server answers as, not the account name, which is why the pre-swap call passes `ci-user` rather than `ci`; the script's title-casing mirrors Python's `str.title()` so a hyphenated login matches.
  The step drives `isx account set` rather than `isx branch --account` because a branch that starts also attaches a shell, which CI has no terminal for (without one, `isx branch` skips the shell and exits 0, #1027).
  The branch-time reconcile is the same call, from `BranchCommand`.
  **`test-token-rotation.sh`** (host-side, after it) covers #281: with `agent` made the default -- build containers are served the default -- it builds `tpl-test-rotation-base` (gh) while `agent` holds `ghp-acct-agent`, gives `agent` `ghp-acct-rotated`, builds the child `tpl-test-rotation-leaf`, and asserts a `--no-start` branch of each commits as `agent` and `rotated` respectively (no branch-time reconcile runs, so the identity is the template's own); then that the base's branch, still `agent`, commits as `rotated` after `isx run <it> --action=no-such-action` drives the next-use reconcile without a terminal; and that a child of `tpl-minimal` adding gh, whose inherited stamp is by then out of date, still gets gh's git defaults (`push.default`).
  The identity refresh runs after tool setup so it cannot create the `.gitconfig` gh's setup checks for.
  It backs up config.yaml and restores it on exit.
  The real CI token stays the `ci` account and remains the default, so the authenticated `git clone` and the existing github assertions are untouched.
  `test-vm` is branched with an account too, so the VM path -- metadata and file pushes over the incus-agent -- is covered rather than only containers.
  The `isx init` account menu is **not** exercised here.
  CI runs `isx init </dev/null`, so every credential prompt hits EOF and is skipped.
  Its decisions are unit-tested in `AccountMenuTest`, and the credential flows around it in `GitHubAuthFlowTest` / `ClaudeAuthFlowTest` / `CredentialPromptsTest`, which is possible because they read from `Prompts` rather than a `Console` (see `commands.md`).
- **`test-previous-release-config.sh <release>`**: runs on the host after the VM step, once per release users are on (currently v0.3.7, v0.3.8, v0.3.12 and v0.4.0; v0.3.7 differs only in also writing the old `host-path` key, v0.3.12 and v0.4.0 only in formatting, without the empty strings and stray keys).
  It swaps in the committed `common/src/test/resources/config-compat/<release>-full.yaml` -- generated by that release's own serializer, so every namespace is flat, with `""` values and a stray `oauthMode` up to v0.3.8 -- substituting only CI's gateway and echo-reportable placeholder credentials (line edits, not a YAML round trip, which would normalise away the shape under test).
  It checks that `isx account list` shows each configured namespace as `default  (default)` (on the release before #773 only `claude` was listed), that an unpinned instance and one pinned `<ns>=default` in every namespace are both served each flat credential, and that pinning a name the flat credential does not have is still refused.
  It restores the original config and SIGHUPs the proxy on exit, whatever happens.
  The write side -- the first save moving credentials into `accounts.default` -- cannot be driven here (CI's `isx init` never saves a credential) and is covered by `PreviousReleaseConfigCompatTest`, which runs in `unit-tests` with no Incus.
  It is deliberately not an `*IT`, which would only run under `-DskipITs=false`.

When adding a new end-to-end test, add an `assert` call in the appropriate script under a new numbered section.
The test runs as root inside the container; use `su -l agentuser -c "..."` to test user-level behavior.
The `tpl-minimal` base image is Fedora with only git, curl, which, procps-ng, and findutils -- install extra packages with `dnf install` inside the test if needed.

# Secret Scanning

`.github/workflows/gitleaks.yml` runs on every push and on PRs targeting `main` in three independent jobs: two scans with `gitleaks/gitleaks-action@v3`, and a test of the allowlists themselves.
It scans **the commits in that push or PR**, not the repository's full history -- the `fetch-depth: 0` checkout is there so the action can resolve the range, not so it re-scans everything.
The difference matters: a credential committed before this workflow existed, or in any range it did not scan, is not caught by it.
The stock ruleset's `generic-api-key` captures the type name after a Java `PrivateKey` parameter (`PrivateKey key, X509Certificate cert` in `CertificateAuthority.java`) as if it were a secret, so the root `.gitleaks.toml` allowlists the exact captured value `^X509Certificate$`.
It is anchored to the whole captured secret, so a value that merely starts with it (`apiKey = "X509Certificate…"`) is still flagged.
It applies to every rule in that config, not only `generic-api-key`; a secret exactly equal to `X509Certificate` is not a credential, so nothing real is hidden.
Without it a full-history scan reports three hits in that file.
(Do not paste such a signature into a file to illustrate the point: quoting one verbatim failed `scan-stock` on the commit that first documented it.)
Nothing re-scans history on a schedule.

- **`scan-stock`**: reads the root `.gitleaks.toml`, which sets `[extend] useDefault = true` to pull in gitleaks' own built-in rules.
- **`scan-leaktk`**: reads `.gitleaks-leaktk.toml` via `GITLEAKS_CONFIG`, which extends the vendored `.gitleaks/leaktk-gitleaks-8.27.0.toml` (unmodified copy of [leaktk/patterns](https://github.com/leaktk/patterns)' generated gitleaks config -- see the header comment in that file for the source commit and refresh instructions).
- **`allowlist-test`**: runs `.github/scripts/test-gitleaks-allowlist.sh` with the pinned `GITLEAKS_VERSION`, checksum-checked, and only `contents: read`, since it runs a script from the PR itself.

All three run one gitleaks version, `8.27.0` (the one leaktk generated its ruleset for), set once as `GITLEAKS_VERSION` in the workflow's top-level `env` beside its tarball's `GITLEAKS_SHA256`.
The scans read it and `allowlist-test` downloads it; a bump changes both lines.
It is not left to the action's default (8.24.3 in `gitleaks-action@v3`), because versions flag different fixture values (#1495).
8.24.3 reports the alphabet-run `ghp_` token of `SecretRedactorTest` and `SupportBundleTest` as `github-pat`, 8.27.0 does not, so the allowlist test vouched for nothing `scan-stock` ran, and a default bump in the action would have changed the scan with no change here.
The `github-pat` rule is the same in both: 8.27.0 hides the token through the default config's global stopword `abcdefghijklmnopqrstuvwxyz`, matched in any case, and 8.24.3 drops that default allowlist once a config extends the defaults with `useDefault`.
The test fails unless the workflow sets the version there and nowhere else, to the version the test runs.
Since it also scans the whole tracked tree, a bump to a version that flags another fixture fails it at once, in the PR making the bump.

gitleaks' `[extend]` table is mutually exclusive between `path` and `useDefault` (one config file can only pick one base ruleset to extend), which is why these are two separate config files and two separate scan passes rather than one merged ruleset.
They must be two **jobs**, not two steps in one job.
`gitleaks-action` installs the gitleaks binary to a fixed `/tmp` path, so a second invocation in the same job fails with "Destination file path /tmp/gitleaks.tmp already exists".
This shipped once and failed on the very first PR.

Each config carries its own `[allowlist]`, not shared via a common file.
The root `.gitleaks.toml` also repeats the leaktk config's fixture values, which the stock rules never flag.
The internal `rh-gitleaks` scanner runs a leaktk-style ruleset but reads only that default-named config, so without them it reported the config-compat fixtures' `sk-ant-oat01-fixture` as a Generic Secret.
A fixture value added to `.gitleaks-leaktk.toml` goes in both, and `test-gitleaks-allowlist.sh` fails when the root config lacks one.
Test fixtures are allowlisted by **value**, never by path (#1484): a path entry hides every secret in that file from every rule, a real key pasted into a fixture included.
The only path entry is `^\.gitleaks/leaktk-gitleaks-[0-9.]+\.toml$` in both, the vendored ruleset file alone, so a new file under `.gitleaks/` is still scanned: the vendored leaktk ruleset's own rule definitions and example regex fragments look like credentials to a scanner.
The root config holds the union of both value lists, and the leaktk config holds only the fixture values its own rules flag (leaktk's Generic Secret rule captures the short `sk-ant-api03-xyz`-style keys of the credential tests and the `config-compat/` YAMLs; the stock rules flag a fake PEM block and a short `ghp_` token in the redaction tests).
Entries are exact values, or a shape no service issues (the `isx_` proof tokens); never a prefix net such as `sk-ant-api03-` plus a few characters, which would hide a short real secret in any file.
A new test fixture with a fake credential needs its exact captured value (the report's `Secret`) added to the root config, and to the leaktk config too when its scan flags it (run both scans locally; the leaktk config takes no value its scan does not need), or it (rightly) fails the PR check the first time.
`.github/scripts/test-gitleaks-allowlist.sh` (job **`allowlist-test`**) holds both configs to this, on a copy of the tracked tree.
It plants one real-shaped key per credential shape the allowlists name exact values under: `sk-ant-api03-` and `sk-ant-oat01-` keys, 36-character `ghp_` and `gho_` tokens, an RSA private key block, and a Basic auth header carrying a `ghp_` token, each at real length with a mixed-case body.
The header is required of leaktk only: its Authorization Header rule is what captures the value, and gitleaks' defaults have no such rule.
They go at the top of every tracked `*/src/test/*` text file, and each config must report each key its rules capture, in each file, and nothing else.
The one allowance is a file the vendored ruleset itself skips for the rule that reports the key (leaktk's Private Key rule skips `tests?/.*\.txt`, so the TUI snapshots); the script prints how many, and a key reported in no file gets none.
It also fails on anything that suppresses outside the exact-value list: a path other than the vendored ruleset file, `stopwords`, `commits` or `regexTarget` in an allowlist, an inline allow comment in a tracked file, or a `.gitleaksignore`.
So does anything that hides a whole rule: an `[extend]` other than `useDefault = true` or the vendored `.gitleaks/` file alone (no `disabledRules`, no wrapper file), or a `[[rules]]` id other than the two Anthropic rules below, which would replace a base rule.
Keys are compared in any case, since gitleaks ignores the case of config keys.
And every allowlist regex (global, `[[allowlists]]` or per rule) must be anchored as a whole: no top-level `|`, no escaped final `\$`, no `(?m)` or `(?s)` flag.
Nor may it repeat without bound (`*`, `+` or `{n,}` outside a character class): such a regex is a net for real lengths whatever its anchors, as an indented PEM header followed by `(?:.*\n)*` would be.
Run it locally with the pinned gitleaks binary (8.27.0) as its argument; another version fails the pin check.
It reads configs and fixtures from the index, so stage your change first.
A net that widens a value entry to real lengths fails it; a bounded one that stays below them (`sk-ant-api03-[a-z]{1,30}`) does not, so keeping short prefix nets out is left to review.
A fixture value under a new credential prefix needs a planted key of that shape added to the script.
The vendored `.gitleaks/` ruleset's own allowlists are upstream data and not checked; review a refresh of it like any other allowlist change.
Allowlist `regexes` carry both anchors, `^…$`, around the whole captured secret.
Neither config sets `regexTarget`, so gitleaks tests them against the secret, not the line: a regex with surrounding context (a trailing quote) matches nothing.
A regex missing either anchor suppresses every longer secret that contains its match, a real key included.

Both configs also carry two custom `[[rules]]` (`anthropic-api-key`, `anthropic-oauth-token`) for `sk-ant-api03-`/`sk-ant-oat01-` keys -- neither gitleaks' defaults nor leaktk/patterns have an Anthropic-specific rule.
They're gated on a 40+ char suffix rather than matching the prefix alone.
Real keys run 90+ chars past the prefix, while every fake fixture in this repo tops out at 28, so the length gate catches a real leak without re-flagging the test placeholders above -- no allowlist entry needed for these two rules specifically.

This is a separate GitHub Action from a Red Hat-internal tool called rh-gitleaks (a wrapper around gitleaks with patterns from an internal Pattern Server) that may also flag this repo out-of-band -- rh-gitleaks can't run from a public-repo GitHub Actions runner, so it isn't wired into CI here.
leaktk/patterns is the closest public equivalent.
Its README states it backs an (unreleased) internal pattern server, so its ruleset is the nearest available proxy for what that tool would flag.

# Benchmarking

`bench/run.sh` measures native image performance: binary size, startup time, memory (idle and peak RSS), throughput, and latency.
See `bench/README.md` for full documentation.

```shell
bench/run.sh                              # Build native image + benchmark
bench/run.sh --skip-build                 # Reuse existing binary
bench/run.sh --label "before-my-change"   # Tag results for comparison
```

Requires Oracle GraalVM with `native-image`, a running Incus daemon, and a working `isx init` setup.
Results are saved as JSON to `bench/results/` and automatically compared with the previous run.
Use this before and after changes to the proxy, Vert.x configuration, or native image settings to catch regressions.
`--load=anthropic` and `--load=vertex` drive streamed model calls from Hyperfoil inside an instance branched from `tpl-isx-bench` (`bench/.incus-spawn/images/`), since the proxy injects only for a caller it knows by address and proof.
They answer from `UpstreamStub.java`, on a config of the run's own (`ISX_BENCH_CONFIG`), never the user's.
`--load=npm` drives the npm path (packument relay, cached tarball) from the host, and `--load=websocket` Codex-shaped WebSockets from `bench/WsLoad.java` inside the instance, Hyperfoil having no WebSocket support.
`--proxy=BIN`/`--cli=BIN` measure binaries built elsewhere, for an A/B of build flags.
`bench/pgo-collect.sh` collects the PGO profiles of docs/dev/PGO.md from instrumented builds: `run.sh --collect` once per load, then `cli.sh --collect`'s weighted flows, one gzipped `.iprof` per process.
`release.yml`'s `profiles` job runs it on every release, on Linux amd64 with Incus prepared as `isx-integration-tests-native` does, merges the dumps (`scripts/pgo-merge.sh`) and uploads `pgo-profiles`.
It runs the collection under `sudo -u "$USER"`, not `sg incus-admin`: rootless podman's `newuidmap` refuses a process whose primary group `sg` changed, so Hyperfoil cannot be extracted.
The three `build` jobs need it, and each builds with `-Dnative.pgo=$GITHUB_WORKSPACE/pgo` (an absolute path) and checks `.github/scripts/check-pgo-quality.sh`.
A `workflow_dispatch` of `release.yml` runs `profiles` and `build` alone, on a branch; `appliance`, `channel` and `release` need a pushed tag (`ReleasePgoWorkflowTest`).
`bench/ab.py` runs an interleaved A/B of builds of one commit over `run.sh` or `cli.sh`.

`bench/cli.sh` times `isx` commands against live Incus, JVM and native (`--runtime=both|jvm|native`), on a throwaway instance it branches and destroys itself.
It also covers the preparation `isx shell` does before attaching a terminal, via `isx run <instance> --action=<unknown>`, and time to a usable prompt for `isx shell` and a full `isx branch --shell`, run on a pseudo-terminal that types a marker command.
Results go to `bench/results/cli/` so `run.sh` never compares against them.
`bench/trace-branch.sh` records the daemon's events (`incus monitor`) during one `isx branch --shell` and prints a timeline with the longest gaps and operations, to find where a branch spends its time without adding any instrumentation to isx.
`bench/claude-start.sh` times a Claude Code template to Claude's first screen after `isx branch` and `isx run`, beside the shell prompt, the action's pre-launch history scan and `claude --version` timed in the instance (docs/dev/PERFORMANCE-NOTES.md "Claude Code's first screen: where the wait goes").
`bench/request-cost.sh` times plain requests on the daemon's socket, with no isx involved: what one read or one settings write costs on a host, the number to multiply a request count by.
`bench/vm-boot.sh` times a VM copy's boot phase by phase (firmware, GRUB, kernel, `incus-agent`, Incus seeing it, exec) with `incus` alone, Linux only, and `--set` tries an instance setting on the copies (docs/dev/PERFORMANCE-NOTES.md "VM boot: where the wait goes").
`bench/vm-thrash.sh` overloads the appliance VM's memory at several values of `min_ttl_ms` (#3565); it stalls the VM and kills processes in it, so never run it on a VM whose instances matter, and an isx box on a Mac shares one with every other instance.
`bench/vm-disk-bus.sh` sets a VM copy's root disk bus and `io.cache` and measures fio, a clone, an unpack and boot in the guest (docs/dev/PERFORMANCE-NOTES.md "VM root disk: bus and host cache mode").
`bench/vm-disk-cache.sh` measures `io.cache` per context instead (#2198): `/tmp` on a disk of its own, template blocks read by several branches, a build's host memory, and a template build on `unsafe` made safe before use.
`bench/slow-disk-build.sh` times whole template builds on emulated slow disks (dm-delay flushes, throughput capped by cgroup io.max), with and without the guest's flushes (#2861, docs/dev/PERFORMANCE-NOTES.md "Guest flushes during a whole template build, on emulated slow disks"); it needs root on the block layer and dm-delay, so never an isx container, and an isx VM's kernel has no device-mapper either.
`cli.sh`, `trace-branch.sh` and `request-cost.sh` run on macOS against the appliance too: `cli.sh` needs no `incus` client there, and `trace-branch.sh` points the client at the appliance's socket by itself.
All of them are developer-run and too noisy for CI; the PR-time guard for CLI latency is the request-count budget in `InstanceLifecycleRequestBudgetTest` (see `incus.md`).
