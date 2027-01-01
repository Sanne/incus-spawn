# Benchmarking

Performance benchmarks for the native image build of the MITM proxy. Use these to catch regressions in binary size, memory usage, startup time, or request latency before and after changes.

## Host lock handoff

`HostLockHandoff.java` starts N processes at one instant, each taking one `HostLock` once and holding it, and reports the gap from each release to the next acquire and the burst from the first acquire to the last release (docs/dev/PERFORMANCE-NOTES.md "Waiting for a host lock another process holds"):

```sh
mvn -q -pl common compile dependency:build-classpath -Dmdep.outputFile=target/bench.classpath -Dmdep.includeScope=runtime
java --class-path common/target/classes:$(cat common/target/bench.classpath) bench/HostLockHandoff.java [procs] [rounds] [holdMs]
```

To compare with another `HostLock`, compile that version's file into a directory of its own and put it first on the class path.

## Durable host file writes

`HostFileSync.java` times a `durable()` replace of a small host file against a `remadeWhenLost()` one, with the disk quiet, under a writing thread, and under a btrfs snapshot loop that needs `sudo btrfs` (docs/dev/PERFORMANCE-NOTES.md "Durable host files on a branch's first start"):

```sh
java --class-path common/target/classes:$(cat common/target/bench.classpath) bench/HostFileSync.java [dir] [samples]
```

## Git preparation

`GitPreparationBench.java` exercises the production host preparation code three times with a fresh cache, reporting phase timings as JSON lines and removing its cache afterward:

```sh
mvn -q -pl common compile dependency:build-classpath -Dmdep.outputFile=target/bench.classpath -Dmdep.includeScope=runtime
java --class-path common/target/classes:$(cat common/target/bench.classpath) bench/GitPreparationBench.java <remote-url> <matching-checkout>
```

The dependencies are needed: without them the thread reading Git's output dies on its first progress line, and the measurement continues with nobody draining Git's stderr.

Omit the checkout to measure a first clone seeded entirely from the remote. The checkout is read only; its configured remote should match the URL so its remote-tracking refs can supply fetch negotiation hints. Use a local transport fixture to separate CPU and disk cost from WAN transfer. These figures exclude Incus mounts, guest checkout and priming; normal build diagnostics report the host phases, attach, guest and detach times.

Pass `--host-source <repository>` instead of the URL to measure a `repos[].host-source:` export, which is never cached, so every trial is a full export.

To measure changes to a disposable upstream fixture, pass `--cache /tmp/isx-measure-cache` before the URL and reuse that directory across invocations. The first invocation reports cold/warm preparation; advance the fixture's remote and invoke it again to measure incremental refresh and warm reuse. The explicit cache is retained until you remove it.

The [incremental measurements](data/git-incremental-snapshots-2026-10-13.json) use the same Quarkus fixture size with direct borrowing: initial preparation takes 21.52 s, two successive one-commit advances take 0.80 s, and unchanged reuse takes 0.22–0.27 s. These commits leave the tree unchanged; larger updates add transfer and validation cost. The dataset records source fingerprints, pack counts and phase timings; physical inventory and full-fsck audits run outside the measurement.

The [large-repository measurements](data/git-large-repositories-2026-10-19.json) use apache/camel (4.4 million objects, a 1.52 GiB pack, #1548). Its first snapshot takes 91.6 s, 59 s of it in `fsck --full`, and unchanged builds then take 0.95–0.99 s now that the default budget retains its 1.49 GiB snapshot. A host-source export takes 127–131 s with stored deltas reused, against 263–300 s without. The dataset also times the cheaper integrity checks considered in place of `fsck --full`, and records what each catches. Its `fsck_removal` part (#1557) measures the result on a newer camel clone: a first snapshot without a reference takes 33.6 s instead of 90 s, and a host-source export 40–53 s instead of 128–133 s.

The [very-large-repository measurements](data/git-very-large-repository-2026-11-12.json) use nixpkgs (8.4 million objects in `master`, #1991). A cold snapshot from a host checkout takes 302 s with a strict index of the exported pack, against 981 s with the repack and `fsck --full`; a strict clone from GitHub takes 652 s.

The [initial clean-snapshot measurements](data/git-clean-snapshots-2026-10-13.json) use a controlled Quarkus fixture with 1,097,673 objects; they predate removal of the preliminary host-pack copy, as identified by their recorded source revision. The [preparation design](../docs/dev/GIT-PREPARATION.md) describes selection, retention and platform limits. The certificate/bitmap alternative has its separate measurements in [PR #1400](https://github.com/Sanne/incus-spawn/pull/1400).

The [dissociation regression note](../docs/dev/GIT-DISSOCIATE-REVIEW.md) explains why preparation uses a bare clone and how to run `git-dissociate-regression.py` against older and fixed Git versions.

## Prerequisites

- **Linux**, or **macOS on Apple Silicon** with the differences under "On macOS" below
- **Oracle GraalVM** with `native-image` on `PATH` — release builds use Oracle GraalVM (not Community Edition), so benchmarks should too for comparable results. Use Oracle GraalVM 25.6, the line releases build with (`version: '25.6'` in `.github/workflows/release.yml`), not the 25.0 LTS: download it from https://www.graalvm.org/downloads/ or use sdkman (the latest `25.6.*-graal` candidate it lists). On Linux you can instead pass `--builder-image=<tag>`, which builds inside the same container image `install.sh` uses and so reproduces the release toolchain exactly.
- **No proxy already running** — stop the service first (`systemctl --user stop incus-spawn-proxy`), otherwise the freshly built proxy cannot bind the port. The script refuses to run in that state rather than measure the wrong process.
- **Running Incus daemon** with the default `incusbr0` bridge
- **Working isx setup** — run `isx init` first so `~/.config/incus-spawn/config.yaml` and the CA cert exist. The proxy needs an API key configured (it doesn't make real API calls during benchmarks, but validates the config)
- **Podman** — [Hyperfoil](https://hyperfoil.io/) runs inside a Podman container to work around a [CpuWatchdog bug](https://github.com/Hyperfoil/Hyperfoil/issues/833) on machines with non-contiguous CPU numbering in `/proc/stat`. The container virtualizes `/proc/stat` with contiguous numbering.
- **curl** and **python3** (used for Hyperfoil REST API interaction and stats parsing)

The script auto-pulls the Hyperfoil container image (`quay.io/hyperfoil/hyperfoil`) on first run.

## On macOS

`run.sh` runs on macOS too, with three differences:

- **Hyperfoil runs on the host, not in Podman.** Pass `--hyperfoil=DIR`, an unpacked
  [Hyperfoil release](https://github.com/Hyperfoil/Hyperfoil/releases); it runs with the
  `java` on `PATH`. A container there lives in Podman's VM, so the load would cross Podman's
  user-mode network and the run would measure that instead of the proxy. The script refuses
  to start without the flag.
- **The VM must be running and the proxy service stopped**: `isx vm start`, `isx proxy stop`.
  The proxy under test listens on the host's address on the VM-facing bridge, and its
  `/health` on loopback, as the installed one does.
- **RSS comes from `ps`** (there is no `/proc`), and `--graalvm=DIR` is the only way to pick a
  toolchain. Oracle GraalVM is what the release uses; Homebrew's `graalvm` formula is the
  Community Edition.

```shell
isx vm start && isx proxy stop
bench/run.sh --load=maven --graalvm=<oracle-graalvm>/Contents/Home --hyperfoil=<hyperfoil-dir>
isx proxy start
```

Figures from the two platforms are not comparable with each other: different hardware, and a
load generator inside a container on one and on the host on the other.

## Quick Start

```shell
# Full run: build native image + benchmark
bench/run.sh

# Skip the native build (reuse existing binary in target/)
bench/run.sh --skip-build

# Tag results for easy identification
bench/run.sh --label "before-proxy-refactor"
```

## Comparing Before/After a Change

```shell
# 1. Benchmark the current code
bench/run.sh --label "before"

# 2. Make your changes, then benchmark again
bench/run.sh --label "after"
```

## Load Profiles

Seven profiles, measuring genuinely different things. Picking the wrong one is how you get a
confident number that answers no question you actually had.

| Mode | Endpoint | What it tells you |
|---|---|---|
| `constant` (default) | `/health`, plain HTTP | Regression tripwire at 5,000 req/s |
| `saturate` | `/health`, plain HTTP | HTTP server ceiling — no TLS, no body, no cache |
| `maven` | intercepted HTTPS, cached artifact | **The workload containers actually generate** |
| `anthropic` | intercepted HTTPS, streamed model calls | API-key injection, from inside an instance |
| `vertex` | the same calls, translated for Vertex AI | The streaming body rewrite and the `gcloud` token |
| `npm` | intercepted HTTPS, npm packument and cached tarball | The npm path: packument relay, `dist.integrity` check, tarball cache |
| `websocket` | Codex's WebSocket to `api.openai.com`, from inside an instance | The WebSocket relay: handshake, key injection, streamed frames |

`constant` drives 5,000 req/s, roughly 3% of what `/health` can serve. Cheap, but structurally
blind to throughput: a faster and a slower proxy both report ~5,000 req/s at 100% success.

`saturate` runs a closed-loop concurrency ladder (16/64/128/256) until throughput plateaus
while latency grows linearly. That plateau is the ceiling of the Vert.x HTTP server — useful,
but **it is not "the proxy's throughput"**, because `/health` returns a couple of hundred
plaintext bytes and touches neither TLS nor the cache.

`maven` fetches a real cached artifact over the intercepted HTTPS path: TLS terminated with a
minted per-domain cert, SNI routing, domain classification, cache lookup, and a 642 KB body
streamed back. This is the profile to use when comparing builds or toolchains, and the only
one whose numbers describe the product.

```shell
bench/run.sh --load=maven --label=my-change
```

It needs no extra setup — the harness builds a truststore from your isx CA, points
`repo1.maven.org` at the gateway inside the Hyperfoil container, and warms the artifact cache
before measuring so that every recorded request is a cache hit. Results carry `mbPerSec`
alongside `meanReqPerSec`, computed from the artifact size actually fetched.

The proxy confirms cache hits with upstream (a `HEAD` for Maven Central), so the run
never talks to the real Central: that would send it the whole load and measure Central's
latency, not the proxy's. `UpstreamStub.java` stands in for it on loopback, serving a
642 KiB payload with Central's `X-Checksum-SHA1` header; the proxy is pointed at it through
`ISX_BENCH_UPSTREAM`/`ISX_BENCH_UPSTREAM_CERT` and verifies its self-signed certificate like
any upstream. The payload sits at a coordinate no repository has
(`dev/incusspawn/bench/payload`), and the harness removes it from the cache afterwards. The
proxy reads your `config.yaml`, so what a recorded hit measures depends on its `artifact-cache:`
tiers. With the defaults the warmed payload is freshly confirmed, so hits make no `HEAD` and
measure serving from disk. To measure confirmed hits, each with one loopback `HEAD`, set
`artifact-cache: {fresh: 0, max-stale: 0}`. `maven` results from runs with different tiers, or
from before the stub, are not comparable. The stub speaks only HTTP/1.1, so these `HEAD`s take the proxy's HTTP/1.1 fallback rather than the HTTP/2 it uses against Central. It needs `java` and `keytool` from JDK 21 or later (the stub uses virtual threads).

Results record `loadMode`, and the delta table only ever compares runs of the same mode.

### Model calls (`anthropic`, `vertex`)

The credential paths: header injection for an API key, and for Vertex the streaming translation
of the body into `:streamRawPredict` plus the token from `gcloud`. Each call is a streamed
Messages request of about 45 KiB written by `messages-body.py`, shaped like one of Claude Code's
(a cached system prompt, two dozen tool definitions with some `strict`, a conversation with tool
calls), and the reply is a stream of server-sent events. The ladder stops at 32 concurrent: model
calls are few and large.

The proxy injects a credential only for a caller it knows by address and proof, so the load
cannot come from the host. `run.sh` branches a throwaway instance from `tpl-isx-bench` with the
CLI under test (through the proxy under test, which delivers its proofs), copies Hyperfoil into
it and drives it there over `incus exec`. So these two modes are Linux only, and need the
template, built once from this directory:

```shell
(cd bench && isx build tpl-isx-bench --yes)   # bench/.incus-spawn/images/isx-bench.yaml
bench/run.sh --load=anthropic
bench/run.sh --load=vertex
```

Nothing real is called, and no account of yours is used. While the run's proxy serves, the
Claude calls of your other running instances reach the stub too, and get its canned reply. `UpstreamStub.java` answers for
`api.anthropic.com` and `us-east5-aiplatform.googleapis.com` and refuses (401) any call without
the credential the proxy should have injected, so a run whose injection broke shows as errors,
and one call is checked before the load starts. The proxy runs on a config of the run's own,
one Claude account (`ISX_BENCH_CONFIG`, read instead of `config.yaml`, which is never touched),
and a `gcloud` stand-in on its `PATH` hands it the token the stub expects.

### npm (`npm`)

Each iteration does what `npm install` does for one package: it fetches the packument, which the
proxy relays and whose ETag it keeps, then the tarball. The first tarball is fetched and
verified against the version document's `dist.integrity`; after the warmup every one is a cache
hit. The stub answers for `registry.npmjs.org` with a package no registry has
(`isx-bench-payload`), and the harness removes it from the cache afterwards. No MB/s column: half
the requests are packuments.

### WebSocket (`websocket`)

Codex keeps a WebSocket to `api.openai.com` and the proxy relays it, injecting the OpenAI key on
the handshake. Hyperfoil speaks no WebSocket, so `WsLoad.java` runs inside the instance, with its
JDK: each socket presents the instance's OpenAI proof, sends ten turns of about 2 KiB and opens
the next, every turn answered by the stub's streamed reply (twenty delta events and a
`response.completed`). The phases are in `proxy-websocket.yaml`. A request is one turn, timed
from sending it to the last event; a refused handshake counts as failed.

The stub runs a TLS WebSocket server on a port of its own and refuses a handshake without the
injected key. `ISX_BENCH_UPSTREAM` points `api.openai.com` there; a WebSocket dials it at the
stub's address, which the stub's certificate carries, since Vert.x does not reroute one.

## Measuring Binaries Built Elsewhere

`--proxy=BIN` and `--cli=BIN` (both scripts take `--cli`) measure those binaries and build
nothing, which is how two builds of one commit with different flags are compared: build each,
copy the runners aside, and alternate runs of the two.

```shell
bench/run.sh --load=anthropic --proxy=/tmp/a/isx-proxy --cli=/tmp/a/isx --label=a
bench/run.sh --load=anthropic --proxy=/tmp/b/isx-proxy --cli=/tmp/b/isx --label=b
```

## PGO Profile Collection (`pgo-collect.sh`)

The workloads [docs/dev/PGO.md](../docs/dev/PGO.md) collects profiles from, against
instrumented builds of both binaries. Linux only, with the proxy service stopped:

```shell
mvn package -Dnative -DskipTests -Dnative.pgo.instrument
cp cli/target/incus-spawn-*-runner /tmp/isx-instr
cp proxy/target/incus-spawn-proxy-*-runner /tmp/isx-proxy-instr
systemctl --user stop incus-spawn-proxy
bench/pgo-collect.sh --proxy=/tmp/isx-proxy-instr --cli=/tmp/isx-instr --out=/tmp/pgo
```

It builds `tpl-isx-bench` if it is missing, then runs `run.sh --collect` once per load (`maven`,
`saturate`, `npm`, `anthropic`, `vertex`, `websocket`) and `cli.sh --collect` with the instrumented proxy serving
it. Every process writes one profile, gzipped: `proxy/proxy-<load>.iprof.gz`,
`proxy/proxy-cli-flows.iprof.gz`, and `cli/cli-<flow>-<time>-<pid>.iprof.gz` (about a hundred). A load that would outweigh the others
collects from a shorter definition beside its own (`proxy-saturate.collect.hf.yaml`,
`proxy-npm.collect.hf.yaml`).
An optimized build takes them all, and their counts add up, so the mix of runs is the
weighting. About six minutes on an 8-core host.

`scripts/pgo-merge.sh` merges one binary's profiles into the single file a build applies, and
`-Dnative.pgo=DIR` (an absolute path) builds with `DIR/cli.iprof.gz` and `DIR/proxy.iprof.gz`:

```shell
scripts/pgo-merge.sh cli /tmp/pgo/cli /tmp/pgo-merged
scripts/pgo-merge.sh proxy /tmp/pgo/proxy /tmp/pgo-merged
mvn package -Dnative -DskipTests -Dnative.pgo=/tmp/pgo-merged
```

That is what a release does (`release.yml`'s `profiles` job). Its merged profiles are the
`pgo-profiles` artifact of the release's run, kept 90 days, so a local build can take a
release's own: `gh run download <run-id> -R Sanne/incus-spawn -n pgo-profiles -D /tmp/pgo-merged`.
Both need Oracle GraalVM; without `-Dnative.pgo` a build is unprofiled.

`pgo-coverage.py` says whether a path is in a profile at all: for a class and a name filter, the
methods it counted calls into, and the ones it never saw, which run as cold code.

```shell
python3 -I bench/pgo-coverage.py /tmp/pgo-merged/proxy.iprof.gz dev.incusspawn.proxy.MitmProxy WebSocket
```

`-Dnative.pgo.instrument` adds `--pgo-instrument` and `-H:+ParseRuntimeOptions`, the second because release builds turn runtime option parsing off,
and without it every process would write `default.iprof` in its working directory, over the
last one. `cli.sh --collect` puts a wrapper first on `PATH` that adds
`-XX:ProfilesDumpFile` for each process, so the `isx` git's `git-remote-isx` and ssh's
`ProxyCommand` start are profiled too, each under its flow. Its flows and their counts are at
the top of its collection code: branch to a prompt, shells, a shell into a stopped instance,
destroy (six cycles); `isx stop` and `isx start`, three `isx exec`, `isx overview` and one
shell completion; `isx list` in each format; thirty `ssh <instance> true` and three 256 MiB
`scp` each way through `isx ssh-proxy`; four rounds of clone, commit, push and fetch through
`git-remote-isx`; four scripted TUI sessions; `--help` and `templates list` once. Nothing an
instrumented binary does is timed or saved as a result: its numbers mean nothing.

## Comparing Two Toolchains

The same code built by two different GraalVM releases, on one host:

```shell
bench/run.sh --builder-image=bench-graalvm-builder:25i4-ol10 --label=25.4
bench/run.sh --builder-image=incus-spawn-graalvm-builder:25i6-ol10 --label=25.6
```

`install.sh --native` prepares the builder of the release's GraalVM; prepare another the same way, under a name of your own:

```shell
printf 'FROM container-registry.oracle.com/graalvm/native-image:25i4-ol10\nWORKDIR /project\n' \
    | podman build -t bench-graalvm-builder:25i4-ol10 -
```

Not as `incus-spawn-graalvm-builder:*`: when `install.sh` refreshes its builder it removes every other image of that name.

Use `--graalvm=DIR` instead to point at an unpacked GraalVM (the only option on macOS).
Either way the binaries self-report the toolchain that produced them (`org.graalvm.version`
is baked in), and that is what lands in `proxyBuiltWith` / `cliBuiltWith` — so a result can
never be mislabelled with a toolchain it wasn't built by.

## Reading the Comparison

The script automatically compares with the most recent previous result and prints a delta table:

```
=== Comparison with previous run ===
Previous: before (c633805-20260611-150712.json)

  Binary size              38210632 B  (+0.0%)
  Startup time                 1815 ms  (+16.6% !!!)
  Idle RSS                   152744 KB  (+39.5% !!!)
  Throughput                 5000.3 req/s  (+0.0%)
  Latency p50                  62.7 us  (-3.4% (better))
  Latency p99                 110.6 us  (-32.8% (better))
```

Regressions of 1% or more are flagged with `!!!`; improvements with `(better)`.

## What Gets Measured

| Metric | How | Why |
|---|---|---|
| Proxy binary size | `stat` on `proxy/target/…-runner` | Detects image bloat from dependency changes |
| CLI binary size | `stat` on `cli/target/…-runner` | The `-Os` vs `-O3` trade-off is a size question |
| CLI startup | Median of 20 `isx --help` runs | The CLI is short-lived, so launch cost is its cost |
| Startup time | Wall-clock to first healthy `/health` response | Native startup regression |
| Idle RSS | `/proc/<pid>/status` VmRSS after 2s settle (`ps -o rss` on macOS) | Memory footprint at rest |
| Peak RSS | The same reading after the load test | Memory under pressure |
| Throughput | Hyperfoil, per `--load` profile | Best rung is the headline; all rungs in `ladder` |
| MB/s | Throughput × artifact size (`maven` only) | The figure that describes cache serving |
| Latency p50/p99/max | Hyperfoil phase stats | Per-request overhead |

## How It Works

1. Validates the environment (GraalVM, Podman or `--hyperfoil`, isx config, Incus bridge, health port free)
2. Builds the native images (`mvnw package -Dnative -DskipTests`), skippable with `--skip-build`
3. Starts `proxy/target/…-runner` directly against the Incus bridge gateway IP
4. Measures startup time (polling `/health` at 250ms intervals)
5. Records idle RSS after a 2-second settle period
6. Starts a Hyperfoil controller in a Podman container (`--network=host`), or from `--hyperfoil=DIR` on the host
7. Uploads the selected profile's YAML via the Hyperfoil REST API (and, for `maven`, warms
   the artifact cache first so every measured request is a cache hit)
8. Runs a warmup phase (results discarded)
9. Runs the measured phase(s) — one steady phase for `constant`, a concurrency ladder for
   `saturate` and `maven`
10. Records peak RSS after load
11. Saves results as JSON to `bench/results/<git-sha>-<timestamp>.json`
12. Prints summary and comparison with the previous run

Step 3 runs the proxy binary itself rather than `isx proxy start`. Going through the CLI would
exec whatever `isx-proxy` sits next to the installed `isx` (`ProxyService.resolveProxyBinaryPath`
resolves it from `which isx`), so the run could silently measure a stale binary instead of the one
just built — and RSS would be sampled from the CLI wrapper process rather than the proxy.

## Result Format

Results are JSON files in `bench/results/`:

```json
{
  "label": "after-vertx-refactor",
  "timestamp": "2026-06-11T15:08:49Z",
  "gitSha": "831a617",
  "gitSubject": "Use Quarkus-managed Vert.x instance in MITM proxy",
  "graalvm": "native-image 25.0.3 2026-04-21",
  "proxyBuiltWith": "native (GraalVM 25.3.4.1)",
  "cliBuiltWith": "native (GraalVM 25.3.4.1)",
  "binarySizeBytes": 89919144,
  "cliBinarySizeBytes": 31525880,
  "cliStartupUs": 3800,
  "startupMs": 1815,
  "idleRssKb": 152744,
  "peakRssKb": 160108,
  "throughput": {
    "requestCount": 75655,
    "meanReqPerSec": 5043.7,
    "p50Us": 62.7,
    "p99Us": 110.6,
    "p999Us": 1810.4
  },
  "loadTool": "hyperfoil",
  "hyperfoilConfig": {
    "image": "quay.io/hyperfoil/hyperfoil:latest",
    "connections": 50,
    "warmupDuration": "5s",
    "steadyDuration": "15s",
    "targetRate": 5000
  }
}
```

Result files are git-ignored.

## Interpreting Results

**Binary size:** near-deterministic, but not byte-exact — the same commit and toolchain have produced binaries 65,536 bytes apart, because build metadata is baked into the image heap. Treat deltas under ~100 KB as noise and anything larger as real.

**Throughput:** at constant rate (5000 req/s) this only confirms the proxy kept up — it is ~3% of capacity, so it cannot detect a throughput change in either direction. Use `--load=saturate` for that. Success below 100% in either mode means the proxy could not keep up.

**Noisy metrics:** Startup time and RSS vary between runs due to OS scheduling, memory fragmentation, and background load. Run benchmarks on a quiet machine for reliable comparisons. Expect ~10% variance in startup time and ~5% in RSS.

**Latency tails:** p99 and max latency are the most sensitive to system noise. A single GC pause or context switch can spike max. Focus on p50 and p99 for trends; treat max as a ceiling indicator.

**Hyperfoil CpuWatchdog warnings:** The benchmark may report CPU usage warnings (e.g. "CPU 4 was used for 98%"). These are informational — Hyperfoil flags host CPUs exceeding 80% utilization during the test. They don't affect results but indicate the machine was under load, which may increase latency variance.

## CLI Latency (`cli.sh`)

`run.sh` benchmarks the proxy. `cli.sh` benchmarks the other binary: how long `isx` commands
take against a live Incus daemon, as a JVM and as a native image.

```shell
bench/cli.sh                          # build both, benchmark both
bench/cli.sh --skip-build             # reuse cli/target builds
bench/cli.sh --runtime=native --label=before-my-change
bench/cli.sh --allow-drift            # against a proxy from another build
```

It refuses to start unless the running proxy (its `/health` `version` and `gitSha`) is the
build of the CLI under test. A CLI from another commit sees version drift: the first
drifted command restarts the proxy, inside a timed sample, and every later one warns about
it. After a commit, `./install.sh --native` installs matching binaries and restarts the
proxy. `--allow-drift` runs anyway, for deliberate cross-build comparisons; each result
records the proxy's build as `proxyBuild`.

It branches a throwaway instance (`isx-bench-<pid>`, from `--from`, default `tpl-minimal`)
with `--no-start` and destroys it on exit, including on failure. No existing instance or
template is started, stopped or modified. Each operation gets two warmups and `--runs` timed
runs (default 20), reported as median, p90 and min:

| Operation | Command | What it covers |
|---|---|---|
| `startup` | `isx --help` | Process start alone; no daemon |
| `instances` | `isx list -q` | Connecting to Incus plus one listing at `recursion=1`. Before #1036 it ran `isx instances`, which made the same request but parsed less and filtered by name, so figures from earlier runs are not strictly comparable |
| `accountShow` | `isx account show <instance>` | A typical read-only instance query |
| `prepareRunning` | `isx run <instance> --action=<unknown>` | Everything `isx shell` does before attaching a terminal: instance checks, proxy health, IP/CA/resolv.conf repair |
| `shellToPrompt` | `isx shell <instance>` | What a user waits for: from launch until the shell inside the running instance runs a command |
| `branchToPrompt` | `isx branch <new> --from <template> --shell` | A full branch to a usable prompt: copy, start, runtime setup, CA/resolv.conf repair, identity reconcile, attach. `--branch-runs` samples (default 3), each destroyed afterwards |
| `sshTrue` | `ssh <instance> true`, `isx ssh-proxy` as ProxyCommand | A short SSH connection: the ProxyCommand's start and its exec into the instance |
| `scpUpload` | `scp` of 256 MiB, the same way | The relay's sustained throughput: every byte passes through the CLI. Three samples; also reported as `mibPerSec` |

The two relay operations need sshd in the instance, so they run only when `--from` has the
`sshd` tool (`tpl-isx-bench` does; `tpl-minimal` does not, and they are then skipped). They use
an instance of their own, branched so that it starts, since only such a branch gets the SSH key.

The two `ToPrompt` operations run on a pseudo-terminal and type
`echo ISXBENCH_$((6*7))_READY; exit` straight away. The line waits in the terminal's input
queue until the shell inside the instance reads it, so `ISXBENCH_42_READY` appears exactly
when the prompt is usable. The terminal's echo of the typed line shows `$((6*7))`, never 42,
so it cannot be mistaken for the shell's output. `--shell` keeps a template's default action
out of `branchToPrompt`; if the instance attaches tmux or zmx by itself, that time is
included, as it is for a user. `TMUX` is removed from the environment so the benchmark never
renames your own tmux window.

`prepareRunning` isolates the host-side part of `isx shell`: an unknown action
makes `isx run` do the same preparation and then exit 1 with "action ... not found". The
harness checks for exactly that message, so a run that fails for any other reason (proxy
down, say) aborts instead of being timed. Branch, cold start and destroy are timed once each
and recorded under `lifecycle` as indicative single samples; Incus dominates them.

Prerequisites: a working `isx init`, a running Incus daemon **and proxy**, a built template to
branch from, and `native-image` unless `--skip-build` or `--runtime=jvm`. On macOS that is the
VM running (`isx vm start`) and the proxy service started from the same build; the script
reads the proxy's `/health` on loopback there and needs no `incus` client.

Results go to `bench/results/cli/`, separate from the proxy results, and each runtime's
medians are compared with the most recent earlier result that measured it. A change is flagged
when it is at least 10% and at least 1 ms: below either, desktop run-to-run noise dominates.

This is for comparing before and after on one machine, not for gating PRs. The deterministic
check is `InstanceLifecycleRequestBudgetTest` in `mvn test`, which pins how many Incus round
trips a flow makes: an extra round trip is the usual cause of a CLI latency regression, and
counting requests needs neither timing nor a daemon.

## Interleaved A/B of Builds (`ab.py`)

`ab.py` runs `run.sh` or `cli.sh` over several builds of one commit, round after round, with
the order reversed every other round (A B, B A, ...), so drift over the session falls on every
build alike. The first build named is the baseline. It prints the median of the rounds per
metric with the delta against the baseline, and writes them with every run's result file to
`bench/results/ab/`.

```shell
systemctl --user stop incus-spawn-proxy
python3 -I bench/ab.py proxy --rounds=3 --cli=/tmp/isx o3=/tmp/proxy-o3 pgo=/tmp/proxy-pgo
systemctl --user start incus-spawn-proxy   # its build must match the CLIs'
python3 -I bench/ab.py cli --rounds=3 os=/tmp/isx-os o3pgo=/tmp/isx-o3pgo ospgo=/tmp/isx-ospgo
```

`proxy` runs every load in `--loads` (default `maven,saturate,anthropic,vertex`; `npm` and `websocket` too, when named) per build per
round; `cli` runs `cli.sh` from `--from` (default `tpl-isx-bench`, so the relays are measured).

The output's `provenance` says what was measured, so the file stands without the prose around
it: the checkout's commit and whether it was dirty, the `native-image` on `PATH`, and the host
(OS, kernel, CPU model, usable cores, memory, and the hypervisor or container it runs in). Per build it records
the binary's SHA-256 and size, the commit and GraalVM its `--version` reports, and the native
build flags (optimization level, `-march`, PGO, GC). A binary does not carry its flags, so they
come from the build's report: Quarkus writes it to
`target/<runner>-native-image-source-jar/<runner>-build-output-stats.json`. When you copy a
binary elsewhere, copy that file beside it as `<binary>-build-output-stats.json`; without it
`ab.py` warns and records the flags as `null`. It also warns when the builds report different
commits.

## Claude Code's First Screen (`claude-start.sh`)

`cli.sh` stops at a shell prompt and keeps a template's default action out. For a template
whose default action is Claude Code, what a user waits for is Claude's first screen, which
`claude-start.sh` measures and splits:

```shell
bench/claude-start.sh --from=tpl-agent                      # the installed isx
bench/claude-start.sh --from=tpl-agent --isx=cli/target/incus-spawn-0.0.0-SNAPSHOT-runner
bench/claude-start.sh --from=tpl-agent --sessions=1000 --restart-proxy
```

`--from` is required: a built template whose default action is Claude Code. The script builds
nothing and drives the `isx` on `PATH`, or `--isx`. It branches a throwaway instance
(`isx-claude-bench-<pid>`) and destroys it, and every other branch it makes, on exit.

| Operation | What it covers |
|---|---|
| `branchToClaude` | `isx branch <new> --from <template>`, to Claude's first screen. `--branch-runs` samples (default 3) |
| `branchToPrompt` | the same branch with `--shell`, to a usable prompt, for the split |
| `branchToPromptNonStockTerm` | `branchToPrompt` under `TERM=xterm-kitty`, which guest images do not ship, so isx reads its terminfo on the host and installs it in the guest. Only where the host has that entry |
| `runToClaude` | `isx run <instance>` on the running instance, to Claude's first screen |
| `shellToPrompt` | `isx shell <instance>`, to a usable prompt: the isx part of `runToClaude` |
| `shellToPromptNonStockTerm` | `shellToPrompt` under `TERM=xterm-kitty`, beside `branchToPromptNonStockTerm` |
| `preLaunchOwn` | the Claude action's `find`/`grep` over the instance's own session history, timed inside the instance |
| `preLaunchSynthetic` | the same over `--sessions` synthetic sessions (default 300), each with two subagent transcripts, in a scratch `HOME` |
| `claudeVersion` | `claude --version` inside the instance |
| `afterProxyRestart` | with `--restart-proxy`: `isx proxy restart`, then the first and the second `runToClaude` |

The first screen is the first output that matches `--wait-for` (a regex, default
`Claude Code ?v[0-9]`, Claude's banner) once terminal escapes are stripped. `isx run` prints
"Running default action: Claude Code" first, which the version number keeps from matching.
Two Ctrl-C then end Claude as a user would. The guest figures run in the instance's own login
shell, typed into an `isx shell`, and are timed on the instance's clock, so no exec or terminal is
in them. `--restart-proxy` restarts the proxy service, so it is opt-in.

The copy of the action's pre-launch command in the script is checked against
`ClaudeSetup.actionCommand(":", ":")` by `BenchClaudeStartScriptTest`. Results go to `bench/results/claude/`.
What the first measurement found is in docs/dev/PERFORMANCE-NOTES.md "Claude Code's first screen: where the wait
goes", with its data in [`data/claude-start-2026-10-23.json`](data/claude-start-2026-10-23.json).

## What One Incus Request Costs (`request-cost.sh`)

The request budgets count round trips; `request-cost.sh` says what one costs on this host. It
sends plain HTTP requests to the daemon's Unix socket (on macOS the appliance's, the one isx
uses), with no isx process involved, so what it times is the transport and the daemon alone:

```bash
bench/request-cost.sh                        # reads: /1.0, one instance, the listing, the bridge
bench/request-cost.sh --write=isx-scratch    # also a settings write on a throwaway instance
```

Reads are timed on one kept-alive connection and again with a new connection per request
(medians of 300 after 20 warmups). `--write` adds a `PATCH` that sets one `user.*` key (50
timed after 20 warmups), and removes the key afterwards. Multiply a count from `trace-branch.sh` or a budget
test by these figures to see what those requests cost; the macOS figures in docs/dev/PERFORMANCE-NOTES.md "CLI
latency on macOS" come from this script. Nothing is saved: it prints.

## Virtual-thread pollers (`poller-mode.sh`)

Runs `isx ssh-proxy x` under two native builds against `fake-incus-exec.py`, a fake Incus on
`/run/incus/unix.socket` that answers the exec and its websockets at once, so the whole exec
relay runs and nothing on the far side waits. It prints each build's latency, every run over
1 s, which is a wait only a timer ended, and how many runs exited non-zero, which a 30 s stall
on the GraalVM 25.6 line does. docs/dev/PERFORMANCE-NOTES.md "Virtual-thread pollers"
comes from it. It needs sudo and a host with no `/run/incus`, which it creates and removes.

```bash
bench/poller-mode.sh /tmp/isx-before /tmp/isx-after 10000
```

## Where a Branch Spends Its Time (`trace-branch.sh`)

`cli.sh` says how long `isx branch` takes; `trace-branch.sh` says where the time goes. It
records the Incus daemon's event stream (`incus monitor --format=json`) while one
`isx branch --shell` runs to a usable prompt and `isx destroy` then removes the running
instance, and prints for each (the destroy's window runs until `isx destroy` exits, so
host-side work after Incus has finished shows as a trailing gap):

- a timeline of every API request, operation, exec'd command and lifecycle event the daemon
  saw, with the time since the branch started and since the previous event;
- the longest gaps before the prompt, each marked as inside an operation (Incus or the
  instance doing the work) or outside any operation (isx itself computing, or waiting
  between polls);
- the longest operations, from each operation's creation to the event reporting its final
  status (Incus does not advance `updated_at` on task operations, so that field is not used).

```shell
bench/trace-branch.sh                                 # native build, tpl-minimal
bench/trace-branch.sh --runtime=jvm --from=tpl-java
```

It adds nothing to isx: it observes the daemon from outside, so the same release build that
users run is what gets traced. It needs the `incus` client with access to the same daemon,
and uses the build already in `cli/target`. On macOS the daemon is the appliance's: the
script adds the Unix socket isx itself uses (`~/.local/state/incus-spawn/vm.incus.sock`) as a
named remote in a throwaway client config and monitors that, so the only thing to install is
the client (the `bin.macos.incus.*` binary from an
[Incus release](https://github.com/lxc/incus/releases) on `PATH` is enough). There the daemon
stamps its events with the VM's clock, while the start, the prompt and the destroy are read
from the host's. The script measures the offset between the two before the branch, with a few
requests it times on the host and finds again in the event stream, prints it, and takes it
out of every event. The
timeline (`*.timeline.txt`) is saved under `bench/results/trace/` next to the raw events
(`*.events.json`), which carry each event's full detail for when a gap needs a closer look.
The daemon's events include everything else happening on it, so run it on a quiet host.

## Where a VM's Boot Goes (`vm-boot.sh`)

A VM answers exec seconds after it starts, and almost none of that is isx. `vm-boot.sh`
copies a stopped VM (copy-on-write, as a branch does), starts the copy with its serial console
attached, and stamps each console line with the host's clock, so the firmware and GRUB, which
the guest cannot see, are timed from outside. The guest then reports its kernel's start, when
`incus-agent` became active and its `systemd-analyze`, on its own clock, which can be a few
tenths of a second off the host's. On the host's clock again: when Incus's `GET /state` first
reports the agent connected, the gate isx's `waitForReady` waits for, and the first exec that
answers after it. One line per run; the copy is timed alone, every other phase from the start
request:

```shell
bench/vm-boot.sh tpl-isx-vm                                   # 3 runs
bench/vm-boot.sh tpl-isx-vm --runs=5 --set limits.cpu=8       # config on each copy only
bench/vm-boot.sh tpl-isx-vm --set security.secureboot=false
```

`--isx` times the same through isx: each run is an `isx branch --format plain` of the template,
so the copy, isx's own writes, its readiness wait and everything it does once the agent answers
count, until `isx branch` returns; then `isx destroy`. The console is isx's, so firmware, grub and
connected stay empty; the first column is the whole branch, and kernel and agent count from its
start. The branch minus the agent is what isx adds after the agent is up (#1238):

```shell
bench/vm-boot.sh tpl-minimal --isx --runs=5
```

`--set` is how to try a change on real hardware before deciding on it: it applies to the
copies, never to the VM they are copied from. It is plain `incus`, Linux only, and needs
`script(1)` (util-linux) for the console's terminal. A start that fails stops the run with its
output, and so does a copy that has not answered exec after 300 s. What it found under nested KVM is in
docs/dev/PERFORMANCE-NOTES.md "VM boot: where the wait goes".

## A VM Root Disk's Bus and Cache Mode (`vm-disk-bus.sh`)

`vm-disk-bus.sh` copies a stopped VM onto each pool asked for, sets the root disk's `io.bus` and
`io.cache` on the copy, and measures inside the guest: boot until exec answers, fio (4k random
at queue depth 1 and 32, 1M sequential), and a git clone, a tar unpack and their removal, each
ending in `sync`. The guest needs fio and git, a bare repository at `/srv/quarkus.git` and a
tarball at `/srv/tree.tar`, and a root found by label or UUID. To compare buses it has to boot
on all three: a stock Fedora image does, the isx base VM image's kernel has virtio-blk alone.

```shell
bench/vm-disk-bus.sh benchbase                                       # every bus on the cow pool
bench/vm-disk-bus.sh benchbase --pools=cow,default --caches=none,writeback
bench/vm-disk-bus.sh benchbase --plan="cow:virtio-blk:none cow:nvme:none"
```

Each configuration takes about 5 minutes under nested KVM. The caches compete with
whatever else the host runs, so run it with nothing else running. Every fio JSON and timing
is kept under `--out`. What it found is in docs/dev/PERFORMANCE-NOTES.md "VM root disk: bus
and host cache mode".

## A VM Disk's Cache Mode, Per Context (`vm-disk-cache.sh`)

`vm-disk-cache.sh` measures `io.cache` where #810 left it open, one context at a time:
`tmp` puts `/tmp` on a disk device of its own and compares it with `/tmp` on the root disk,
`branches` reads the same template blocks from several copies in turn and records the host's
page cache after each, `build` times a Maven build and the host memory the VM's disk then
holds, and `template` installs packages on `unsafe`, stops the VM, flushes the pool and boots
it again on `none`. Each workload starts with the guest's and the host's caches dropped, except
across the copies of `branches`, where the host's cache is what is measured. The script's
header lists what the guest needs: a stock Fedora VM with `tmp.mount` masked, as isx's images
have it, a populated Maven repository and a set of rpms to install offline.

```shell
bench/vm-disk-cache.sh benchbase all                                  # every context, every mode
bench/vm-disk-cache.sh benchbase branches --branches=4 --caches=none,writeback
```

The whole run takes about an hour under nested KVM, with nothing else running on the host.
Every timing is kept under `--out`.

## Template Builds on a Slow Disk (`slow-disk-build.sh`)

`slow-disk-build.sh` times a whole template chain built from scratch on emulated slow disks,
with the guest's flushes and without them (#2861). Since isx drops the flushes of a build's
package installs itself (#2892), the rows with them need an isx built with that step taken
out, as the script's header says, and it stops when a build drops them. The pool sits on a
dm-delay device whose flushes wait the profile's delay (`sata` or `poor`, whose values the
script's header lists), its throughput capped by cgroup io.max (Incus's root disk limits
for containers, io.max on `incus.service` for VMs, since Incus cannot apply its limits to
the virtio-blk root of an isx VM); `none` is the same stack with no delay and no cap. The
pool is either straight on the device (`block`) or a loop file in ext4 on it (`loopfile`),
as `isx init` makes it without a spare disk, and builds run as containers or VMs. Without
flushes, every command isx runs as root in the build has the host's libeatmydata preloaded
through the default profile (in a VM, every command started once the share is mounted). In
both modes the time includes the `sync -f` on the pool that a build without flushes would
need before it counts as built. With `--git-repo=<bare repository>` it also times clones
of that repository in a copy of the built template on the same pool, with Git's default
flushes and with `core.fsync=none`. With `--atime` it times an offline Maven build of a
Quarkus application in fresh branches on the same pool, with the branch's root mounted
`relatime` and `noatime`, and records the bytes the pool's device took and how many files
the build's first reads gave a new read time (#2860). A container's root is now remounted
`noatime` before its init runs, as a VM's fstab mounts it, so its boot's reads get no read
time either. The recorded rows ran while a container booted `relatime`, so they understate
a container's saving by what its boot read. `--modes=none` skips the build rows.

```shell
bench/slow-disk-build.sh tpl-java                                     # sata and poor, block pool, containers
bench/slow-disk-build.sh tpl-java --disks=none,sata,poor --layouts=block,loopfile --types=container,vm --runs=3
bench/slow-disk-build.sh tpl-java --git-repo=$HOME/quarkus.git          # adds the clone rows
bench/slow-disk-build.sh tpl-java --atime --modes=none --types=container,vm --runs=5   # the atime rows alone
```

It needs root on the block layer and the kernel's dm-delay target: a scratch Fedora VM or the
Linux CI server, never an isx container. An isx VM's kernel has no device-mapper either, so from
one it runs in a Fedora Cloud VM nested inside it. Its pool must be the only copy-on-write
pool, which it empties between disks. The script's header lists the setup. Every build's log and
timing is kept under `--out`.

## The Mac's VM Overloaded by Its Instances (`vm-overload.sh`)

Overloads the appliance VM's memory and times what a person needs to get out of it (#3564,
appliance/DESIGN.md "The daemons' memory"): Incus's instance listing and the control agent's `ping`,
at rest and overloaded, then `isx branch`, `isx exec` and `isx stop` during the overload, and
`isx stop --force` when the plain stop failed. Two containers hold about twice the VM's RAM, in a
few large processes and many small ones, and keep touching it. The guests need only bash and
coreutils, so any built container template works.

**It stalls the VM, and the kernel may kill a process of any instance in it.** Run it on a Mac whose
instances you can lose, once per appliance to compare:

```shell
bench/vm-overload.sh tpl-minimal
WRITERS=100 bench/vm-overload.sh tpl-minimal       # a busy disk too: isx stop may then fail on any appliance
SAMPLE_EVERY=0.5 bench/vm-overload.sh tpl-minimal  # more samples, but asking this often keeps Incus in memory
```

It deletes its two containers, `isx-overload-a` and `isx-overload-b`, when it ends. If it is killed
before it can, their load ends by itself about 45 minutes after it began (`LOAD_LIMIT` in the
script); the containers stay until you delete them.

## The Mac's VM Out of Memory (`vm-thrash.sh`)

Overloads the appliance VM's memory at several values of its thrash guard (`min_ttl_ms`, #3565,
appliance/DESIGN.md "When the VM runs out of memory"). Two containers hold more than the VM's RAM,
though less than its RAM and swap, and keep touching it. For each value it prints how long until the
kernel killed a process and how many it killed, the longest a third container stood still, the
slowest Incus request, and the share of the run in which every task waited for memory. It refuses an
`OVERCOMMIT` that does not fit in the VM's RAM and swap. Figures under emulation are in
docs/dev/PERFORMANCE-NOTES.md "The Mac's VM out of memory, under emulation", and a Mac's in the section before it.

**It stalls the VM, and the kernel may kill a process of any instance in it.** Run it on a Mac whose
instances you can lose. It changes the guard with plain `incus`, through a privileged container, and
puts it back at the end. If it is killed before it can, the guard keeps the value of that run and its
containers stay, but their load ends by itself about half an hour after the run would have
(`LOAD_LIMIT` in the script). The template it copies needs `awk`, which `tpl-minimal` lacks: build one
with `gawk` in its packages, here `tpl-gawk`:

```shell
export INCUS_CONF=$(mktemp -d)     # the Mac's incus client needs a named remote
incus remote add isx-vm unix://$HOME/.local/state/incus-spawn/vm.incus.sock
incus remote switch isx-vm
bench/vm-thrash.sh tpl-gawk 0 1000 10000 30000
SECONDS_PER_RUN=600 bench/vm-thrash.sh tpl-gawk 0     # how long the stall lasts with the guard off
```

## The Mac's VM Under vfkit and Under `isx-vm` (`vm-launcher-compare.sh`)

Compares the Mac's own VM under two isx builds: one that runs vfkit (the previous release) and one
that runs `isx-vm`, the launcher that replaced it (#2031). Each round restarts the VM under each
build in turn, in alternating order, and measures the start and the stop, idle memory and CPU of the
launcher and of Virtualization.framework's machine process, that process's descriptors, a branch to
its prompt (`trace-branch.sh`), exec, disk, share and network throughput in an instance, and the
tunnel under load (`appliance/measure-tunnel.sh` on the VM's sockets).

```shell
bench/vm-launcher-compare.sh --old=/opt/homebrew/bin/isx --new=$HOME/.local/bin/isx --rounds=5
bench/vm-launcher-compare.sh --old=... --new=... --sleep   # also a minute's sleep under each (sudo -n pmset)
```

It prints each metric's median, range and sample count for both builds, and flags the new build
where its median is a tenth worse and the ranges do not overlap. Raw values and logs stay in
`~/.cache/incus-spawn/launcher-compare/<time>/`. It changes the Mac's VM and leaves it under the new
build. Run it on an otherwise idle Mac, on mains power.

## The Guest Forwarder's Copy Loop (`forwarder-copy.sh`)

Measures `appliance/forwarder/isx-vsock-forwarder.c` and variants of it side by side (#3113), with
no VM: each source is compiled with `appliance/build.sh`'s flags against musl, as the appliance's
forwarder is, and run in its `--listen-unix` mode in front of `forwarder-load.c`'s server. musl's
malloc costs more than glibc's, so on a glibc host it needs `musl-gcc` (Fedora's `musl-gcc`,
Debian's `musl-tools`); `FWD_CC=gcc` measures a glibc build instead, which understates what fewer
allocations save. Each round runs every source in rotating order through
a 1 GiB download, a 1 GiB upload and 2000 short echo connections, one at a time and 32 at a time,
and records the client's wall time and the forwarder's CPU time.

```shell
bench/forwarder-copy.sh --rounds=5 appliance/forwarder/isx-vsock-forwarder.c /tmp/variant.c
```

Unix sockets on both sides leave vsock's own cost out, and splice from a vsock socket cannot be
tried this way. Run it on an idle machine; on a shared one the wall times vary by a factor of two.
A phase that runs past `--timeout` seconds (`TIMEOUT` in the script by default), as one through a
variant that lost an end of file would, fails the run and names the source.

## Transfers Through the Mac's Tunnel, a Part at a Time (`vz-transfer.py`)

Measures 1 GiB transfers through the Mac's tunnel to the VM (#3173, #3198), with the guest's
side and the Mac's side in one file, Python 3.9 and the standard library alone. `serve` runs in
an Incus container in the VM as a sink and source on a vsock port that `isx-vm --vsock
<port>=<path>` relays from a socket on the Mac, or on a Unix socket behind the appliance's
forwarder. `client` runs on the Mac and sends or reads through each target in rotating rounds:
`raw:<socket>` for the sink and source, `incus:<socket>:<instance>:<path>` for Incus's files API
through `vm.incus.sock`. Each cell drops the first transfer of a round and prints the median and
range of the rate and isx-vm's CPU per GiB (`--launcher-pid`); a `raw` target also gives the
guest's busiest CPU, the largest kernel share of any guest CPU (where vsock receives), their
sum, how many CPUs it read and the guest socket's vsock buffer. Each round uploads before it
downloads, so an `incus` target's download reads the file its upload wrote.

```shell
python3 bench/vz-transfer.py serve --vsock 9999 [--vsock-buffer 1048576]          # in the guest
python3 bench/vz-transfer.py client --rounds 5 --transfers 4 --sndbuf 65536 --launcher-pid "$(pgrep -x isx-vm)" \
    raw:/tmp/vz9999.sock incus:"$HOME/.local/state/incus-spawn/vm.incus.sock":bench:/root/f  # on the Mac
```

`--sndbuf` sets the client socket's `SO_SNDBUF`; keep it at 64 KiB, as isx's own client sets it, or the
client's 8 KiB default adds launcher CPU that is not the tunnel's. The guest's CPU comes from `/proc/stat`, which an
Incus container with lxcfs may show as its own view. Run it on an idle Mac, on mains power.

## Incus's File Transfer Routes (`incus-transfer.py`)

Times 1 GiB moved into and out of a running container through each of Incus's routes (#3199):
the files API as isx calls it, the same POST chunked, the raw `/sftp` endpoint with a chosen
number of requests in flight and packet size, and an exec stream when the `incus` client is on
`PATH`. It talks to the Incus socket you name, so it runs against a Linux host's Incus or, on a
Mac, against the VM's `vm.incus.sock` through the tunnel. It needs only Python 3.9's standard
library, as macOS ships it. `CPU_CMD` adds the CPU a command reports around each transfer; on a
Linux host, `--cpu-ms incusd` reads incusd's and its forkfile helper's.

```shell
python3 bench/incus-transfer.py /run/incus/unix.socket bench post get sftp-put:16:128
CPU_CMD="python3 bench/incus-transfer.py --cpu-ms incusd" python3 bench/incus-transfer.py /run/incus/unix.socket bench post
```

A route is `name[:in-flight[:packet KiB]]`; the script's docstring lists them, and the variables
for rounds, transfers, size, data and raw values. A write packet of 256 KiB ended the
connection on Incus 6.23, and the forkfile server answers a read with at most what it sends per
packet, so the script asks again for the rest.

## File Layout

```
bench/
  run.sh                  # Proxy benchmark
  cli.sh                  # CLI latency benchmark, JVM vs native
  claude-start.sh         # Time to Claude Code's first screen, and its split
  trace-branch.sh         # Daemon-side timeline of one isx branch
  request-cost.sh         # What one Incus request costs, outside isx
  vm-boot.sh              # Where a VM's boot goes, firmware to exec
  vm-overload.sh          # Incus, the agent and isx while instances overload the Mac's VM
  vm-thrash.sh            # The appliance VM out of memory, at several values of its thrash guard
  vm-disk-bus.sh          # A VM root disk's bus and cache mode, measured in the guest
  vm-disk-cache.sh        # A VM disk's io.cache per context: /tmp, branches, a build, a template
  slow-disk-build.sh      # Whole template builds on emulated slow disks, with and without guest flushes
  forwarder-copy.sh       # The guest forwarder's copy loop and variants of it, over Unix sockets
  forwarder-load.c        # Its load: the target server and the bulk and short-connection clients
  vz-transfer.py          # Transfers through the Mac's tunnel: guest sink and source, Mac client
  incus-transfer.py       # 1 GiB through each of Incus's file routes: files API, /sftp, exec
  isxbench.py             # Shared helper: run a command to a usable shell prompt or a screen
  proxy-health.hf.yaml    # Constant-rate profile (--load=constant, default)
  proxy-saturate.hf.yaml  # Closed-loop /health ladder (--load=saturate)
  proxy-maven.hf.yaml     # Cached-artifact ladder over TLS (--load=maven)
  proxy-messages.hf.yaml  # Streamed model calls, run inside an instance (--load=anthropic|vertex)
  messages-body.py        # Writes the model calls' request body
  proxy-npm.hf.yaml       # npm packument and cached tarball (--load=npm)
  proxy-websocket.yaml    # WsLoad.java's phases (--load=websocket)
  WsLoad.java             # The WebSocket load, run inside the instance
  pgo-coverage.py         # Which methods of a class a PGO profile counts
  UpstreamStub.java       # Loopback stand-in for Central, the Messages API and Vertex
  pgo-collect.sh          # PGO profile collection over run.sh and cli.sh
  ab.py                   # Interleaved A/B of builds over run.sh or cli.sh
  .incus-spawn/images/    # tpl-isx-bench, the template the model loads and collection branch
  README.md               # This file
  results/                # JSON result files (git-ignored)
    cli/                  # cli.sh results
    trace/                # trace-branch.sh events and timelines
```
