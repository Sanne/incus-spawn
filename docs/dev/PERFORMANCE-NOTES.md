# Performance Notes

Running notes on measured performance, kept as raw material for a future landing page.
Add to it whenever a benchmark produces a number worth quoting. Every figure here carries the
conditions it was measured under and names what measured it: a script in `bench/` where there
is one, or a harness kept outside the repository. A figure of the second kind cannot be
re-measured on demand, so it may justify a decision but is not one to publish.

## Which number describes what

The harness has three load profiles, and they measure genuinely different things. Quoting
one as if it were the other is the easiest way to publish something false.

| Profile | Path exercised | Result |
|---|---|---|
| `--load=constant` | `/health`, plain HTTP | 5,000 req/s tripwire; ~3% of that endpoint's capacity |
| `--load=saturate` | `/health`, plain HTTP | ~152,500 req/s — **HTTP server core only** |
| `--load=maven` | intercepted HTTPS, TLS + cached 642 KB artifact | **~1,685 req/s** |

The last two figures are the `heap256` build's in "The proxy's heap on Linux (PR #2981)", without a PGO profile, which releases have.

**`--load=maven` is the one that describes the product.** It terminates TLS with a minted
per-domain cert, routes by SNI, classifies the domain, hits the artifact cache and streams a
real body back — the work a container build actually causes. The `/health` figures describe
the Vert.x server underneath and must never be quoted as "the proxy's throughput".

## Headline figures (2026-08-28, historical)

Measured 2026-08-28, Linux x86_64, 32 logical cores, quiet host. Oracle GraalVM 25.3.4.1,
native image, `-O3` + G1 (the release configuration then).
These figures predate profile-guided release builds, the CLI's move from `-Os` to `-O3`, and Quarkus 4, so they describe the binaries of that date and not the current release.
The released binaries since are measured in "First release with profiles, v0.5.0-dev.1" and "The released binaries, v0.4.2 against v0.5.0-dev.1".

| What | Figure | Conditions |
|---|---|---|
| Cached artifact serving | **~960 MB/s** (1,530 req/s × 642 KB) | 8–64 concurrent, 100% 2xx |
| Cached artifact latency | **~2.8 ms** single client | 642 KB over TLS, cache hit (2.0 ms of it handshake) |
| Cold artifact (upstream) | **~177 ms** | first fetch, network-bound |
| HTTP server core | ~166,000 req/s, 90 µs p50 | `/health`, no TLS, no body |
| Proxy idle memory | **~82 MB RSS** | after 2s settle |
| Proxy startup | **~514 ms** | to first healthy `/health` |
| CLI startup | **~3.8 ms** | median of 20 `isx --help` |
| CLI binary | **30.1 MB** | `-Os`, serial GC |
| Proxy binary | **85.8 MB** | `-O3`, G1 |

The cache-hit story is the strongest honest claim available today: **a 642 KB dependency
served in ~2.8 ms from local cache instead of ~177 ms from Maven Central** — a ~60× latency
improvement on repeat builds, which is what agent containers do constantly. Note ~2.0 ms of
that 2.8 ms is the TLS handshake, so a client reusing its connection does better still.

The proxy is also deliberately confined to **2 Vert.x event loops**
(`quarkus.vertx.event-loops-pool-size=2`, `-R:ActiveProcessorCount=4`), so all of the above
is achieved on two cores of a 32-core box. Efficiency-per-core is the framing, not raw
throughput.

## Resolved: the ~70 MB/s ceiling was software AES

Earlier notes recorded cached artifact serving as capping at ~70 MB/s regardless of
concurrency, and guessed at `serveCachedFile`'s disk streaming. That was wrong. The native
image was built with GraalVM's default `-march=x86-64-v3`, which excludes AES and CLMUL, so
TLS bulk encryption ran as software AES. Building with `-march=haswell` took the same code
from 73 MB/s to 960 MB/s — see design/native-image.md "Native image CPU baseline".

A profile of the fixed build shows nothing left to chase on this path: the single event loop
is idle more than half the time while serving over 1 GB/s, and its working time is socket
writes plus TLS encryption, both irreducible. The blocking pool is idle during serving
entirely (its only samples are one-time keystore construction at startup).

## G1 on Apple Silicon (issue #1140)

Measured 2026-10-07 on an Apple Silicon Mac (Apple M6, 12 cores, 16 GB, macOS 27.0), quiet
host. Oracle GraalVM 25.4.4.1.1, native image, `-O3`, same commit for every build. Three
rounds per comparison, the builds interleaved and the order rotated each round. Load from
Hyperfoil 0.29.3 running on the host (`bench/run.sh --hyperfoil=DIR`), 100% 2xx throughout.

**Verdict: keep serial GC on macOS.** G1 gives no throughput on either path and costs binary
size and memory.

| | serial, `MaxRAM=256m` (shipped) | G1, `MaxRAM=256m` | G1, `MaxRAM=512m` |
|---|---|---|---|
| Proxy binary | 75,665,944 B | 84,657,624 B (**+11.9%**) | 85,780,552 B |
| Maximum heap | 80% = 205 MB | 25% = 64 MB | 25% = 128 MB |
| Startup | 297 to 315 ms | 300 to 311 ms | 303 to 304 ms |
| Idle RSS | 42.6 MB | 48.0 MB (**+13%**) | 47.9 MB |
| `--load=maven`, best rung, 3 rounds | 118 / 118 / 118 req/s | 118 / 118 / 117 req/s | not run |
| `--load=maven`, p50 / p99 at 8 concurrent | 59 / 120 ms | 60 / 119 ms | not run |
| RSS after `--load=maven` | 71.2 MB | 83.2 MB | not run |
| `--load=saturate`, best rung, 3 rounds | 53,765 / 53,684 / 54,286 | 53,644 / 53,436 / 53,934 | 53,864 / 53,803 / 53,666 |
| `--load=saturate`, mean | 53,911 req/s | 53,672 req/s (−0.4%) | 53,778 req/s (−0.2%) |
| `--load=saturate`, p50 / p99 / p99.9 | 275 / 560 / 661 µs | 275 / 564 / 676 µs | 274 / 562 / 668 µs |
| RSS after `--load=saturate` | 61.7 MB | 68.0 MB | 69.6 MB |

Reading it:

- **Throughput is the same.** The largest gap between collectors is 0.4%, well under the
  spread between rounds of one build (1.1% for serial on `saturate`).
- **A 64 MB G1 heap is not short of room here.** Doubling `MaxRAM` to 512m moved neither
  throughput nor tail latency, so these loads give no throughput case for raising it on any
  platform; what the Linux heap was set to since is in "The proxy's heap on Linux".
- **Startup is flat**, to the resolution this harness has for it (it polls `/health` every
  250 ms).
- **G1 on macOS needs Oracle GraalVM.** GraalVM CE 25.4 rejects `--gc=G1` there ("Accepted
  values are 'epsilon', 'serial'"), and Oracle GraalVM 25.0, the LTS line, rejects it as
  "only supported on Linux". Only the 25.1+ Oracle builds accept it.

Both `saturate` and `maven` are flat across the whole concurrency ladder on this machine
(`saturate`: 53,900 at 16 users and 53,700 at 256), so each sits at a ceiling that more
clients do not move. For `maven` that ceiling is known, and it is not the collector:

### The `maven` path on aarch64 is bound by software AES

118 req/s is 74 MB/s, the figure the x86_64 build had before `-march=haswell` (see "Resolved:
the ~70 MB/s ceiling was software AES"). The cause is the same. On aarch64 the proxy then passed
no `-march`, GraalVM's default there is `armv8-a` or `armv8.1-a`, and `native-image
-march=list` shows neither includes AES or PMULL. The same commit built with
`-march=armv8.1-a+aes`, three interleaved rounds again:

| | default `-march` | `-march=armv8.1-a+aes` |
|---|---|---|
| serial, `--load=maven` | 118 req/s, 74 MB/s | 998 / 1,000 / 1,002 req/s, **627 MB/s** |
| G1, `--load=maven` | 118 req/s, 74 MB/s | 1,000 / 1,000 / 1,004 req/s, 628 MB/s |
| p50 / p99 at 32 concurrent | 261 / 521 ms | 31 / 60 ms |
| Binary (serial) | 75,665,944 B | 75,682,472 B |

That is **8.5x**, and it applied to every aarch64 build then, Linux arm64 included (not measured
there). Both binaries have been built with `-march=armv8.1-a+aes` on aarch64 since, and
design/native-image.md "aarch64: `+aes`" says which CPUs that leaves out and why it costs none in
practice. With AES the two collectors are still level (1,000 against 1,001 req/s),
so the verdict above does not depend on it; RSS after load is 95 MB for serial and 106 to
124 MB for G1.

## Profile-guided optimization (issue #1637)

The plan is [PGO.md](PGO.md).
Outcomes are recorded here as it runs.
Instrumented builds append `-H:+ParseRuntimeOptions` so `-XX:ProfilesDumpFile` takes effect, while optimized release builds keep `-H:-ParseRuntimeOptions`.

### Phase 2, measurement (2026-10-25)

Measured on a Linux x86_64 VM (8 cores, AMD Ryzen 9 9950X3D2 host) with Oracle GraalVM 25.4.4.1.1, builds of commit `77c5f656`, and profiles from one `bench/pgo-collect.sh` run of that commit.
Interleaved with `bench/ab.py`, three rounds, the order reversed every other round; every figure is the median of the three. The raw runs are in
[pgo-ab-2026-10-25-proxy.json](../../bench/data/pgo-ab-2026-10-25-proxy.json) (25 minutes) and
[pgo-ab-2026-10-24-cli.json](../../bench/data/pgo-ab-2026-10-24-cli.json) (4 minutes).
The decision rules are the plan's, fixed before measuring.
Each file's `provenance` (builds' commit, GraalVM and flags, host) was added afterwards from this
page, since `ab.py` did not record it yet; it does now.

**Proxy, `-O3` against `-O3` + PGO.** Rule: adopt if any load gains about 5% with no size, RSS
or startup regression.

| | `-O3` | `-O3` + PGO |
|---|---|---|
| Binary | 99,290,400 B | 42,077,472 B (**−57.6%**) |
| Startup | 261 ms | 262 ms (+0.4%, 1 ms: within noise) |
| Idle RSS (`maven` run) | 60,164 KB | 36,520 KB (**−39.3%**) |
| Peak RSS, `maven` | 132,404 KB | 87,316 KB (−34.1%) |
| Peak RSS, `anthropic` | 106,576 KB | 77,580 KB (−27.2%) |
| `constant`, 5,000 req/s | p50 120 µs | p50 102 µs (−14.9%) |
| `saturate`, best rung | 16,241 req/s | 21,773 req/s (**+34.1%**) |
| `maven`, best rung | 287 req/s | 343 req/s (**+19.4%**) |
| `anthropic`, best rung | 3,007 req/s | 4,171 req/s (**+38.7%**) |
| `vertex`, best rung | 1,732 req/s | 3,172 req/s (**+83.1%**) |

Every load gains, every latency percentile measured falls, and nothing regresses. Verdict:
**adopt PGO for the proxy.** The Vertex path gains most, as the plan expected: its body
rewrite is Java per byte. On this VM `maven` is far below the 32-core headline for both builds
(180 and 215 MB/s, against 960), so its absolute figures describe this host only.

**CLI, `-Os` against `-O3` + PGO and `-Os` + PGO.** Rule: adopt only if startup is at or below
`-Os` and the size stays near it, or the relays gain clearly at a size the download justifies.

| | `-Os` | `-O3` + PGO | `-Os` + PGO |
|---|---|---|---|
| Binary | 37,948,488 B | 38,603,848 B (+1.7%) | 38,145,096 B (+0.5%) |
| `isx --help` | 3.5 ms | 2.9 ms (**−17.1%**) | 3.0 ms (−14.3%) |
| `isx list -q` | 6.7 ms | 6.0 ms (−10.4%) | 6.3 ms (−6.0%) |
| `isx account show` | 11.2 ms | 9.7 ms (−13.4%) | 9.9 ms (−11.6%) |
| `isx run` preparation | 77.9 ms | 74.0 ms (−5.0%) | 75.7 ms (−2.8%) |
| `isx shell` to a prompt | 270 ms | 276 ms (+2.2%) | 274 ms (+1.3%) |
| `isx branch --shell` to a prompt | 2,074 ms | 2,090 ms (+0.8%) | 1,936 ms (−6.7%) |
| `ssh <instance> true` | 155 ms | 153 ms (−1.7%) | 156 ms (+0.2%) |
| `scp` 256 MiB through `ssh-proxy`, setup included | 255 MiB/s | 330 MiB/s (**+29.5%**) | 302 MiB/s (+18.4%) |

The CLI A/B was run again, six rounds, to see whether `isx shell`'s +2.2% was real: in the three
rounds above, `-O3` + PGO sat at or above `-Os`'s median every time (275.8, 275.9, 278.5 ms against
276.6, 270.0, 268.0). Six more rounds, same binaries and host
([pgo-ab-2026-10-25-cli-rerun.json](../../bench/data/pgo-ab-2026-10-25-cli-rerun.json)):

| Six rounds | `-Os` | `-O3` + PGO | `-Os` + PGO |
|---|---|---|---|
| `isx --help` | 3.5 ms | 2.8 ms (**−20.0%**) | 3.0 ms (−14.3%) |
| `isx list -q` / `account show` | 6.9 / 10.9 ms | 6.2 / 9.6 ms | 6.4 / 10.4 ms |
| `isx run` preparation | 78.0 ms | 76.6 ms (−1.9%) | 76.3 ms (−2.2%) |
| `isx shell` to a prompt | 274.1 ms | 270.6 ms (−1.3%) | 277.0 ms (+1.1%) |
| `ssh <instance> true` | 157.7 ms | 156.3 ms (−0.9%) | 156.3 ms (−0.9%) |
| `scp` 256 MiB, setup included | 258 MiB/s | 270 MiB/s (+4.5%) | 282 MiB/s (+9.2%) |

`isx shell` does not regress: over six rounds `-O3` + PGO is below `-Os` (per round 265 to 275 ms
against 262 to 280), and the three-round pattern did not recur. The relay's gain is smaller than
the first run said. `scp` varies widely between runs (161 to 340 MiB/s within one build), and over
all nine rounds the medians are 258 (`-Os`), 293 (`-O3` + PGO, +14%) and 294 MiB/s (`-Os` + PGO,
+14%). `isx branch --shell` to a prompt is bimodal for every build (about 1.2 s or 2.1 s, with no
pattern by build), so it is not compared here.

Verdict: **adopt `-O3` + PGO for the CLI.** By the plan's first rule it starts faster than `-Os`
(by 17 to 20%) at a size near it (+0.66 MB), and nothing measured regresses. `-Os` + PGO saves
0.46 MB of that and relays as fast, but gives back a sixth to a quarter of the startup gain, the
gain every command has.

The proxy A/B's first result file records checkout `fe1d7c7c` and the other 29 `f7ec4070`: a
commit was made while it ran. It added `bench/ab.py` (already running) and `bench/README.md`, and
changed nothing `run.sh` or the binaries use.

Low applicability (20% of the proxy's methods, 15% of the CLI's, have a profile) is what shrinks
the proxy: the rest is compiled for size. A path no workload reaches therefore runs as cold
code. Phase 2 measured the paths the plan names; npm caching, the WebSocket relay, host routes
and the MCP bridge are not among them.

### Phase 3, release wiring (2026-10-25)

`release.yml` collects and applies the profiles (design/native-image.md "Profile-guided optimization").
Its `profiles` job and the Linux amd64 build were first reproduced on the host above, from templates not yet built.
Collection, merge and the two profiled builds took 10.5 minutes.

| Linux amd64, on the host above | v0.4.2 release | PGO build | Profile applicability / relevance |
|---|---|---|---|
| `isx` | 37,882,184 B | 38,603,848 B | 15.19% / 100.00% |
| `isx-proxy` | 99,093,024 B | 41,880,864 B | 20.02% / 100.00% |

Then a `workflow_dispatch` of `release.yml` built all four platforms: run 40186966586 on `Sanne-ai-bot/incus-spawn`, commit `f4fdb36e`, the commit before this note.
Its profiles job took 18 minutes, and each build 6 to 14.
The merged profiles are 1.7 MB (CLI) and 2.5 MB (proxy) gzipped.

| Platform | `isx` (v0.4.2 → PGO) | CLI applicability / relevance | `isx-proxy` (v0.4.2 → PGO) | Proxy applicability / relevance |
|---|---|---|---|---|
| Linux amd64 | 37,882,184 → 38,603,080 B | 15.21% / 100.00% | 99,093,024 → 42,207,776 B | 20.04% / 100.00% |
| Linux aarch64 | 39,389,296 → 40,044,656 B | 15.16% / 99.75% | 89,590,168 → 42,928,536 B | 20.00% / 99.96% |
| macOS aarch64 | 39,526,904 → 40,253,728 B | 15.05% / 98.49% | 79,463,872 → 39,493,272 B | 19.58% / 97.04% |
| macOS x86_64 (unprofiled) | 38,511,200 → 38,638,480 B | | 83,309,152 → 83,555,056 B | |

A profile is fully relevant on the platform that collected it.
Profiles collected on Linux x86_64 fit the other platforms almost as well: relevance is 97% at the lowest, macOS's proxy.
Every profiled platform's proxy is about half its released size; the unprofiled Intel macOS build is unchanged.
The release smoke test passed on every build, and the keychain smoke on both macOS builds.
The floors in `.github/scripts/check-pgo-quality.sh` were 10% applicability and 80% relevance for this dispatch and for v0.5.0-dev.1, and are 12% and 90% since.
That leaves 3 points of applicability and 7 of relevance under the lowest figures seen (15.04% and 97.04%): room for drift between releases, while a profile that did not apply or fit, which reads near zero, still fails.
Two earlier dispatches of this change (runs 40180623569 and 40183611322, before rebases) gave the same figures within 0.02 points.

### The npm and WebSocket paths (issue #1651)

The release profile left two proxy paths as cold code: the npm path (packument relay, version lookup, tarball cache) and the WebSocket relay Codex uses.
`bench/pgo-coverage.py` on that profile (run 40186966586) counted calls into 1 of `ArtifactCacheHandler`'s 29 npm methods and none of `MitmProxy`'s 17 WebSocket methods.
Two loads now drive them: `--load=npm` from the host, `--load=websocket` from `WsLoad.java` inside an instance.
Same host and toolchain as Phase 2.

**Weighting matters.**
A collection's profile is weighted by the mix of its runs.
With both loads at full length (35 s each, like the others), an interleaved A/B against the release profile, three rounds, measured:

| Full-length loads | Release profile | With npm and WebSocket |
|---|---|---|
| Proxy binary | 42,143,008 B | 44,436,768 B (+5.4%) |
| Idle RSS (`npm` run) | 35,020 KB | 37,648 KB (+7.5%) |
| `npm`, best rung | 332 req/s | 321 req/s (−3.5%) |
| `websocket`, best rung | 2,434 turns/s | 2,539 turns/s (+4.3%) |
| `maven`, best rung | 348 req/s | 344 req/s (−1.3%) |
| `vertex`, best rung | 3,097 req/s | 2,728 req/s (**−11.9%**) |

The Vertex loss was the same in every round, so the full-length loads outweighed the rest of the profile.
Collected at about a seventh of their length (`proxy-npm.collect.hf.yaml`, the WebSocket load's `collect-phases`), they profile the same methods and leave Vertex alone.
These two A/Bs' raw files were lost with a scratch worktree; their medians come from the runs' printed tables.

**The final change, as a release collects it.**
`workflow_dispatch` run 40215545458 of `release.yml`, commit `7b384046`:

| Platform | Proxy applicability / relevance, before → after | `isx-proxy`, before → after |
|---|---|---|
| Linux amd64 | 20.04% / 100.00% → 21.63% / 100.00% | 42,207,776 → 43,715,104 B |
| Linux aarch64 | 20.00% / 99.96% → 21.60% / 99.96% | 42,928,536 → 44,108,184 B |
| macOS aarch64 | 19.58% / 97.04% → 21.16% / 97.24% | 39,493,272 → 40,731,560 B |
| macOS x86_64 (unprofiled) | | 83,555,056 → 83,542,784 B |

"Before" is run 40186966586, the release profile on `main`.
The CLI's profile and sizes are unchanged: 15.21% / 99.14% at the merge.
In that run's profile, 18 of the 29 npm methods and 12 of the 17 WebSocket methods are counted; those not counted are error, retry and keepalive paths.
`ArtifactCacheHandler` as a whole goes from 31 to 62 of 152 methods, and `MitmProxy` from 104 to 121 of 208.

Interleaved A/B on this host, the two profiles built at that commit, three rounds ([pgo-ab-2026-10-25-npm-ws-final.json](../../bench/data/pgo-ab-2026-10-25-npm-ws-final.json)):

| | Release profile | With npm and WebSocket |
|---|---|---|
| Proxy binary | 41,946,400 B | 43,650,336 B (+4.1%) |
| Idle RSS, across the five loads | 35.4 to 37.2 MB | 36.9 to 39.1 MB |
| `npm`, best rung | 324 req/s | 325 req/s (+0.1%) |
| `websocket`, best rung | 2,574 turns/s | 2,560 turns/s (−0.5%) |
| `maven`, best rung | 343 req/s | 341 req/s (−0.5%) |
| `anthropic`, best rung | 4,082 req/s | 4,143 req/s (+1.5%) |
| `vertex`, best rung | 2,730 req/s | 3,094 req/s (+13.3%) |

The npm and WebSocket paths are now compiled from their profile, but neither got measurably faster on this host.
Like `maven`, they are bound by TLS, the network and the stub, not by the Java PGO compiles.
The cost is about 1.5 MB of proxy in the release build (3.6%), and 0.1 to 2 MB of idle RSS.
Vertex is noisy here (2,441 to 3,099 req/s across the release profile's rounds), but it gained 12% in the lighter-weighted A/B against a profile collected the same way without the two loads, too.

### First release with profiles, v0.5.0-dev.1 (2026-10-25)

Run 40229855170 on `Sanne/incus-spawn`, commit `c09f6dd9`, the first release built by the merged workflow.
The whole run took 37 minutes: the profiles job 19.5 (instrumented builds 7.3, collection 6.7, merge 4.5), each platform build 6.5 to 9.3 after it, and the release job 7.6.
The `pgo-profiles` artifact is 4.3 MB.

| Platform | `isx` (v0.4.2 → v0.5.0-dev.1) | CLI applicability / relevance | `isx-proxy` (v0.4.2 → v0.5.0-dev.1) | Proxy applicability / relevance |
|---|---|---|---|---|
| Linux amd64 | 37,882,184 → 38,668,616 B | 15.20% / 100.00% | 99,093,024 → 43,321,888 B | 21.24% / 100.00% |
| Linux aarch64 | 39,389,296 → 40,044,656 B | 15.15% / 99.75% | 89,590,168 → 43,911,576 B | 21.20% / 99.96% |
| macOS aarch64 | 39,526,904 → 40,220,800 B | 15.04% / 98.49% | 79,463,872 → 40,567,576 B | 20.77% / 97.23% |
| macOS x86_64 (unprofiled) | 38,511,200 → 38,659,056 B | | 83,309,152 → 84,559,552 B | |

The CLI's figures match every earlier dispatch within 0.05 points.
The proxy's are 1.2 points above the Phase 3 dispatch because the npm and WebSocket loads of #1651 joined the collection in between: against the dispatch that followed them (run 40215545458, 21.63% / 21.60% / 21.16%), the release is about 0.4 points lower per platform.
The lowest figures a floor has to stay below are unchanged: 15.04% applicability (the macOS aarch64 CLI, here and in dispatch run 40183611322; 15.05% in the Phase 3 dispatch) and 97.04% relevance (the macOS aarch64 proxy in the Phase 3 dispatch, run 40186966586); this release's 97.23% is above it.

### The released binaries, v0.4.2 against v0.5.0-dev.1 (2026-10-25)

The goal of the plan is measurably better release artifacts, so the shipped Linux amd64 binaries of both releases were measured against each other, downloaded from their GitHub releases.
Host: a nested isx instance (an LXC container, 32 usable cores of an AMD Ryzen 9 9950X3D2, 51 GB), with Incus brought up by `scripts/local-incus.sh`; the throughput figures are comparable only with each other.
Interleaved A/B with `bench/ab.py` for the proxy, and for the CLI a script of the same shape over `bench/cli.sh`'s operations, since the nested kernel refuses the stock CLI's branches: a measurement-only patched driver built from `main` did the one branch, and the released binaries were timed.
On a host that is not nested, `bench/ab.py cli` reproduces it.
The raw runs are in `bench/data/pgo-released-2026-10-25-*.json`.

**The credential paths cannot be driven on the v0.4.2 proxy** by today's harness: it predates `ISX_BENCH_CONFIG`, so it saw no bench account and answered 401.
Instead an unprofiled `-O3` proxy of the release commit `c09f6dd9` was built on this host with the same Oracle GraalVM 25.4.4.1.1 the release used, and compared with the shipped PGO proxy, three rounds, all five loads ([pgo-released-2026-10-25-proxy-o3-vs-pgo.json](../../bench/data/pgo-released-2026-10-25-proxy-o3-vs-pgo.json)):

| Same commit | `-O3`, no profile | Shipped PGO | Delta |
|---|---|---|---|
| Binary | 101.5 MB | 43.3 MB | −57% |
| Startup | 260 ms | 260 ms | 0 |
| Idle RSS | 62 to 65 MB | 36 to 39 MB | −39 to −44% |
| Peak RSS | 106 to 150 MB | 78 to 104 MB | −23 to −45% |
| `anthropic`, best rung | 7,621 req/s | 9,432 req/s | +24% |
| `vertex`, best rung | 2,511 req/s | 4,750 req/s | +89% |
| `websocket`, best rung | 3,709 turns/s | 4,123 turns/s | +11% (flat at 4 and 16 connections) |
| `maven`, best rung | 1,604 req/s | 1,714 req/s | +7% |
| `npm`, best rung | 1,498 req/s | 1,591 req/s | +6% |

Every round of every load went the same way, and the figures match phase 2's on another host.

**Shipped against shipped**, v0.4.2 against v0.5.0-dev.1, on the loads that need no credential: six rounds over two sessions ([v042-vs-pgo](../../bench/data/pgo-released-2026-10-25-proxy-v042-vs-pgo.json), [rerun](../../bench/data/pgo-released-2026-10-25-proxy-v042-vs-pgo-rerun.json)).
The first session's cache loads swung by 30% within a build and in both directions, so the second added three rounds; the six-round medians are what the table gives.

| Shipped | v0.4.2 | v0.5.0-dev.1 | Delta |
|---|---|---|---|
| Binary | 99.1 MB | 43.3 MB | −56% |
| Startup | 261 to 263 ms | 260 to 261 ms | 0 |
| Idle RSS | 60 MB | 36 MB | −40% |
| Peak RSS, `maven` | 142 to 146 MB | 85 to 113 MB | −23 to −40% |
| Peak RSS, `npm` | 141 to 143 MB | 83 to 135 MB | −6 to −41% |
| `maven`, best rung | 1,521 req/s | 1,609 req/s | +6%, within this host's noise |
| `npm`, best rung | 1,451 req/s | 1,387 req/s | −4%, within this host's noise |
| `saturate`, best rung (3 rounds) | 101,609 req/s | 116,819 req/s | +15% |

The cache paths are bound by TLS and the socket, as the AES note above says, so flat throughput there is the expected result; what changed on them is memory and size.

**The CLIs**, v0.4.2 against v0.5.0-dev.1, ten alternating rounds of sixty runs each ([pgo-released-2026-10-25-cli-v042-vs-pgo.json](../../bench/data/pgo-released-2026-10-25-cli-v042-vs-pgo.json)).
A first run of three rounds of twenty drifted by a factor of two between rounds for both builds and is not quoted; the ten-round run is steady.

| CLI | v0.4.2 | v0.5.0-dev.1 | Delta | Rounds won |
|---|---|---|---|---|
| Binary | 37,882,184 B | 38,668,616 B | +2.1% | |
| `isx --help` | 2.8 ms | 2.3 ms | −18 to −20% | 10 of 10 |
| `isx list -q` | 4.1 ms | 3.4 ms | −17% | 10 of 10 |
| `isx account show` | 6.1 ms | 4.8 ms | −21% | 10 of 10 |
| `ssh <instance> true` through `ssh-proxy` | 94.4 ms | 93.8 ms | −1%, flat | 7 of 10 |
| `scp` 256 MiB through `ssh-proxy` | 456 MiB/s | 677 MiB/s | +39 to +49% | 10 of 10 |

**Against the plan's goal**, on shipped artifacts: faster on every compiled-code path (model calls, CLI startup, the relay loop), with TLS-bound cache serving flat; leaner, with proxy idle RSS down 40% and peak RSS down on every load; and smaller, with the proxy at 44% of its size and the CLI 2% larger.
The short ssh connection is flat because it is dominated by the exec setup in Incus, not by the CLI.

## The `ssh-proxy` relay (issue #1643)

Measured 2026-10-25 on an 8-core Linux VM (AES-NI, AVX2), native `-Os` builds of one commit.
The guest was a Fedora 44 container with sshd, and each transfer copied 256 MiB from and to `/dev/shm`.
CPU is the relay process's and incusd's, sampled from `/proc`; figures are medians of four interleaved rounds.

| 256 MiB `scp` | upload | relay CPU | incusd CPU | download | relay CPU |
|---|---|---|---|---|---|
| Direct to the instance's IP, no relay | ~495 MiB/s | | | ~425 MiB/s | |
| `incus exec … nc localhost 22` (Go client) | 234 MiB/s | 0.30 s | 0.45 s | 342 MiB/s | 0.24 s |
| `isx ssh-proxy`, before | 242 MiB/s | 0.82 s | 0.62 s | 318 MiB/s | 0.34 s |
| `isx ssh-proxy`, after | 375 MiB/s (**+55%**) | 0.31 s | 0.30 s | 332 MiB/s | 0.29 s |

A rerun of the final commit, four more rounds, agreed.
Upload rose from 274 to 422 MiB/s (+54%), relay CPU fell from 0.76 to 0.27 s and incusd's from 0.59 to 0.26 s.
Download measured 351 against 341 MiB/s, within noise.

The upload was bound by isx's own framing, not by encryption.
The relay does no cryptography: ssh encrypts end to end, and the Incus socket is plain.
Stdin went in 4 KiB frames, each written as three unbuffered socket writes, with the payload masked a byte at a time.
That kept the relay near a full core, and the small frames doubled incusd's work too.
Frames of up to 64 KiB, written once and masked a word at a time, cut both by more than half.
Reading frames through a read-ahead, instead of a read per header byte, trims the download side a little.
Download was already at the Go client's rate, bounded by incusd and `nc` in the guest.

What was ruled out:
- The CLI's `-march`: it is `haswell`, like the proxy's, and nothing on this path uses AES.
- ssh's cipher: `aes128-gcm` with AES-NI measured no faster than the default `chacha20-poly1305` (about 240 against 265 MiB/s up).
- The JVM build, for this comparison: its half second of startup is a large share of a transfer of one to three seconds.

The Phase 2 A/B measured the relay before this change, while it was CPU-bound in isx.
Its relay gain (+14%) was likely that hot path's, so it may not carry over.
Release builds are now `-O3` + PGO (phase 3), and these figures are not theirs.
The change removes work rather than compiling it better, so a similar gain is expected there, but it was not measured.
`ssh <instance> true` is unchanged (113 against 117 ms, twenty runs each).

### Exec downloads streamed without a copy per frame (2026-12-07)

A microbenchmark read 8192 WebSocket frames of 32 KiB (256 MiB) from memory and wrote each payload to a null stream.
It ran on the JVM (OpenJDK 25.0.5) on a Ryzen 9 9950X3D2, through `SocketInput` with no socket, so it measures only the reading code.
Figures are medians of the last ten of thirty rounds, with allocation counted by the thread's `getThreadAllocatedBytes`.

| 256 MiB of 32 KiB frames | time | allocated |
|---|---|---|
| Whole frames (`wsReadFrame`, a `byte[]` per frame) | 17.8 ms | 256 MiB |
| Streamed (`wsStreamFrame`, out of the read-ahead) | 7.2 ms | 0.06 MiB |

An earlier run of the same benchmark measured 20.85 against 7.25 ms.
It was not measured end to end: an `scp` download was already bound by incusd and `nc` in the guest (the relay's table above, under "The `ssh-proxy` relay"), so the gain there is CPU and garbage, not throughput.

### `sshd -i` in place of `nc` in the guest (PR #2998, 2026-12-07)

Measured on a Fedora 45 host with OpenSSH 10.6p1, without Incus, copying 256 MiB to `/dev/shm`.
It isolates the guest's end of the connection: no exec relay was in the path.

| 256 MiB `scp` upload | rate | time |
|---|---|---|
| `ProxyCommand="nc localhost 22"` (Nmap `ncat` 7.92) | 519 MiB/s | 493 ms |
| `ProxyCommand="sudo /usr/sbin/sshd -i"` | 1,580 MiB/s | 162 ms |

A rerun in an isx box (Fedora 45, OpenSSH 10.6p1, no Incus) ran the guest script itself as the `ProxyCommand`, its `sshd -t` guard included, two interleaved rounds each.
There a 256 MiB upload took 339 to 356 ms against 438 to 446 ms through `nc`, and `ssh box true` 70 to 73 ms against 149 to 151 ms.
The gap between the two hosts' upload gains was not investigated.
The guard `sshd -t` cost 2.9 ms per run there, over 100 runs after 20 to warm up.

#### Through `isx ssh-proxy` against real instances

Measured 2026-12-07 on a Linux VM (Fedora 45, 8 CPUs, 16 GiB, KVM) with a real Incus, native builds of this PR's head against `main`'s `d3503c9f` under the same Host blocks.
The instances were a Fedora 45 container, a Fedora 45 VM with 6 vCPUs, and an Ubuntu 24.04 container with OpenSSH 9.6p1.
Each figure is the range of three rounds, in ms, `main` then the branch, for 256 MiB.

| | `scp` upload | `scp` download | `ssh true` |
|---|---|---|---|
| Fedora container | 616-669 → 436-511 | 836-899 → 485-572 | 177-191 → 137-140 |
| Ubuntu container | 530-548 → 445-489 | 585-633 → 557-626 | 143-190 → 93-105 |
| Fedora VM | 2284-3291 → 3275-3820 | 2269-3689 → 2179-2647 | 291-324 → 257-289 |

On the VM the upload is slower with `sshd -i`.
Six alternating rounds of `ssh fvm 'cat >/dev/null' < big`, no disk in the path, took 2976-3087 ms on `main` and 3593-4069 ms on the branch, about 25% slower; downloads to `/dev/null` were level (2300-2536 against 2468-2838).
The cause is in the guest, not isx's relay: with a plain `incus exec` as the `ProxyCommand`, an upload took 2552 and 3438 ms through `nc localhost 22`, 3810 and 3888 ms through `sshd -i`, and 2995 and 2581 ms through `sh -c 'cat | sshd -i'`.
On a VM, sshd reading straight from incus-agent's stdin pipe is slower than with a copying process in front of it; why was not investigated.

#### On a Mac, containers in the appliance

Measured 2026-12-07 on a Mac mini (Mac18,5, 12 cores, 16 GB, macOS 27.2.1) with Homebrew isx 0.6.1 and appliance 0.6.0 (2 vCPUs, 6.4 GB), in a Fedora 45 container (OpenSSH 10.6p1) from `tpl-minimal` with `sshd` added.
Native builds of `main`'s `d85707e5` and this PR's head at the time, `d5aa1ed4` (since rebased), served only as the `ProxyCommand`, against the same running appliance and proxy.
Each of ten rounds ran three variants in rotated order: `main` (`nc`), the branch (`sshd -i`), and the branch with a guest wrapper that runs `cat | sshd -i`.
Each variant sent 256 MiB up to `cat >/dev/null` and down from `head -c 268435456 /dev/zero`, so no disk was in the path.
"ctxt" is the change in `/proc/stat`'s `ctxt` read in the container, which counts the whole appliance's context switches.

| 256 MiB, median (range) | upload ms | download ms | upload ctxt | download ctxt |
|---|---|---|---|---|
| `nc` (`main`) | 770 (737-810) | 593 (485-717) | 180,765 | 52,464 |
| `sshd -i` (branch) | 650 (642-659) | 535 (461-661) | 187,900 | 49,590 |
| `cat \| sshd -i` | 650 (641-664) | 491 (449-573) | 212,317 | 50,757 |

On the Mac the branch is faster both ways: an upload took about a sixth less time and a download about a tenth less.
The upload slowdown seen on the nested Linux VM does not appear here, and putting `cat` in front of `sshd -i` changes nothing for uploads.
Context switches are within a few percent between `nc` and `sshd -i`, so wakeups do not explain a difference on this host.

### Frame and buffer sizes on a Mac (issue #3044, 2026-12-08)

Measured on a Mac mini (Mac18,5, 12 cores, 16 GB, macOS 27.2.1) with Homebrew isx 0.6.1 and appliance 0.6.0 (2 vCPUs), in a Fedora 45 container from `tpl-minimal` with `sshd` added.
Native CLI builds of `main` at `5bea7f9eb`, each with one size changed, served only as the `ProxyCommand`, against the Homebrew appliance and proxy.
Each round sent 256 MiB up to `cat >/dev/null` and down from `head -c 268435456 /dev/zero`, the sizes in rotated order, ten rounds per sweep.
Figures are ms, median (range); memory is the peak resident size of one `isx ssh-proxy` connection, from `/usr/bin/time -l`.

| Upload frame (`STDIN_CHUNK`) | upload ms | download ms | ssh-proxy RSS MB |
|---|---|---|---|
| 8 KiB | 691 (669-1165) | 637 (558-810) | 53.5 |
| 16 KiB | 695 (684-1107) | 593 (515-836) | 53.1 |
| 32 KiB | 698 (686-1113) | 589 (544-758) | 53.3 |
| 64 KiB | 725 (716-755) | 595 (544-861) | 52.9 |

The three uploads over 1.1 s were all in the first round, a warm-up; in the other nine, 64 KiB was the slowest upload every time.
Setting the download read-ahead (`READ_BUFFER`) to the same sizes as the frame, from 8 KiB to 1 MiB, moved downloads by no more than their spread from run to run.
With both at 8 KiB, uploads took 688 ms (656-699) against 723 ms (714-731) at 64 KiB.
`isx-vm`'s relay read (`Relay.chunk`) at 64 KiB, 256 KiB and 1 MiB, the appliance restarted with each, changed neither direction, and its peak RSS stayed between 24 and 26 MB.
Across the three sweeps, uploads of 32 KiB frames or smaller were faster than 64 KiB in 47 of 49 paired rounds, by 20 to 30 ms, about 3%.
`STDIN_CHUNK` is now 32 KiB, the fewest frames among the sizes that were equally fast; the other sizes stay as they were.
The full tables are in the handoff result on #3044.

On Linux, 32 KiB frames are not slower than 64 KiB, and uploads were faster.
Measured 2026-12-09 in a KVM guest (8 vCPUs of an AMD Ryzen 9 9950X3D2, kernel 7.3.8) with Incus 6.23, in a Fedora 45 container (OpenSSH 10.6p1) from `tpl-minimal` with `sshd` added.
Two native CLI builds of `main` at `a66ed5bb4` served only as the `ProxyCommand`: `main` as it is, and `main` with `STDIN_CHUNK` at 64 KiB.
Ten rounds alternated the order, with the same 256 MiB each way as on the Mac.

| Upload frame (`STDIN_CHUNK`) | upload ms | download ms |
|---|---|---|
| 32 KiB | 569 (540-593) | 683 (616-747) |
| 64 KiB | 610 (536-709) | 666 (598-809) |

32 KiB uploaded faster in 9 of 10 rounds, by 41 ms at the median, about 7%.
Downloads, which `STDIN_CHUNK` does not carry, were faster at 32 KiB in 5 of 10 rounds.

## Git preparation of a very large repository: nixpkgs (issue #1980)

Measured 2026-11-04 by hand, running the commands `GitPreparation` runs, on a 32-core isx instance with Git 2.56 and about 5 MiB/s to GitHub.
nixpkgs had 8,980,547 objects in a 3.4 GiB pack; the snapshot is 3.6 GiB.

| Step | Time |
| --- | --- |
| Strict network clone (`fetch.fsckObjects=true`), no reference | 12m39s wall, network-bound |
| `index-pack` of the pack, plain vs `--strict` | 83 s vs 218 s |
| Reference clone from a host checkout (`--reference --dissociate`) | 262 s, mostly the repack |
| `fsck --full --no-dangling` | 708 s, 5 GB resident |
| Guest-style `clone --no-hardlinks` plus SHA-256 of the packs | about 5 s |

Within 40 minutes `master`, `release-26.05`, a `backport-*` branch and a `gh-readonly-queue/*` branch moved.
Before #1980 that made the guest's selection differ from any cold snapshot, which was then discarded for a full network clone in the guest.
#1991 measured faster cold paths for such repositories, below.
Since #1990 a snapshot holds only the branch its template requests, so the other branches moving no longer discard it.

## Git preparation: the cold snapshot of a very large repository (issue #1991)

Measured 2026-11-12 with Git 2.56 on 32 cores, about 7 MiB/s from GitHub, through `bench/GitPreparationBench.java` and the commands it runs ([data](../../bench/data/git-very-large-repository-2026-11-12.json)).
The fixture is nixpkgs: a host checkout of 9.0 million objects, and a `master` snapshot of 8.4 million objects in 3.24 GB.
A first version indexed a copy of the export (`index-pack --stdin`), which took 314 s and needed twice the snapshot's size on disk.

| Cold `master` snapshot | Time | Peak RSS |
| --- | --- | --- |
| From the checkout, before: fetch, `repack -a -d`, `fsck --full` | 981 s (259 + 716 s) | 5.6 GB |
| From the checkout, after: fetch, `pack-objects --stdout`, `index-pack --strict` of that pack in place | 302 s (107 + 189 s) | 5.3 GB |
| No checkout, strict clone from GitHub | 652 s | 3.4 GB |
| No checkout, strict clone over a loopback `git daemon` | 384 s | 3.1 GB |

A warm build takes 6.6 s either way, 4.9 s of it GitHub's `ls-remote`.

The four options of the issue, decided:
- **The full fsck is replaced, but not by option (a) as written.**
  Indexing the repack's pack in place (`index-pack --verify --strict`) took 271 s and 6.8 GB on top of the repack.
  Streaming the ref's closure out of the borrowing repository and indexing it into an empty one does the repack's work and the check in one pass, as host-source exports already do.
  It catches the misnamed checkout object that the fsck caught.
- **The reference stays.**
  Before, a checkout made the cold snapshot slower than GitHub at 7 MiB/s.
  Now it is twice as fast, and faster than a loopback clone with no bandwidth limit, whose server-side pack and strict receive alone took 384 s.
- **The cache limit needs no change.**
  The default has been 16 GiB since #2097, and #1554's warnings name an eviction or an oversized snapshot.
  The `master` snapshot is 3.24 GB, barely smaller than every branch's 3.6 GiB.
- **No up-front warning.**
  The network path cannot know the size before it fetches.
  Instead the check now shows its elapsed time and Git's progress, as the fetch does.

On 4 cores (`taskset -c 0-3`) the export took 104 s and the strict index 209 s, about what they take on 32.
`fsck --full` took 718 s on 4 cores and 716 s on 32: it is effectively serial.
On a CPU with a quarter less single-thread speed it would pass the 15-minute limit of a local step, and the build would clone from the network instead.

## Git preparation: one ref instead of every branch (issue #1990)

Measured 2026-11-08 on the Quarkus checkout with Git 2.56 on 32 cores, counting objects with `rev-list --objects`.

| Selection | Objects | `rev-list` time |
| --- | --- | --- |
| `main` alone, what a snapshot now holds | 1,114,795 | 1.8 s |
| Every branch and tag (657 refs: the checkout's `origin/*` tracking refs, which mirror the remote's branches, and its tags), what it held before | 2,482,104 | 3.1 s |

So the snapshot of `main` holds 45% of the objects it used to, which every build copies into the guest and every rebuild packs and checks.
The guest's and the host's `ls-remote` now ask for one ref instead of every branch and tag, which on nixpkgs is thousands of refs.

## Git preparation: tags into the ref's history (issue #2051)

Measured 2026-11-10 with Git 2.56 on 32 cores, from a container box to GitHub, timing `GitPreparation.withTags` on a fresh snapshot of each default branch.

| Repository | Tags read | Tags added | `withTags` |
| --- | --- | --- | --- |
| `quarkusio/quarkus` | 533, all lightweight | 0 | 13 ms |
| `git/git` | 1,012, annotated | 1,010 | 3.0 s, one fetch of the tag objects included |

Quarkus tags its releases off `main`, so no tag lies in `main`'s history, and a network clone's `git describe` on `main` finds none either.
The guest's and the host's `ls-remote` cost the same with `refs/tags/*` as without: 0.69 s against 0.61 s for Quarkus, within run-to-run noise, since a pattern sends no ref prefix and the server advertises every ref anyway.

## Measurement caveats worth remembering

- **Native builds are not byte-reproducible here.** The same commit and toolchain produced
  proxy binaries 65,536 bytes apart (build metadata is baked into
  the image heap). Treat size deltas below ~100 KB as noise.
- **Startup drifts ~8% between sessions.** Cross-session startup comparisons are worthless;
  only interleaved A/B within one session is trustworthy.
- **Single-run RSS and tail latency are noise.** Anything under ~5% needs repetition with
  the run order counterbalanced.
- **Do not measure with a shell loop of `curl`.** One process spawn per request caps such a
  loop near 550 req/s. Against a slow server it agrees with a real load generator, which
  makes it look trustworthy; against a fast one it silently pins every build to the same
  number and hides the differences between them. Every figure on this page that was once
  wrong was wrong for this reason. Use `bench/run.sh`.
- **Do not quote RSS deltas between toolchains.** Comparing GraalVM 25.2 with 25.3, the
  proxy's RSS moved −5.2% in one round and +21% in the next: G1's adaptive sizing under a
  10-second burst is not a stable measurement.
- **Read `bench/run.sh`'s phases, not its headline.** It reports as its headline the phase
  with the most throughput, which differed between runs of the same binary, and its p50 then
  jumped by 7x between runs that measured the same latency per phase (found on #2169).
- **Closed-loop latency is a function of concurrency.** p50 at 64 concurrent and p50 at 8
  concurrent describe the same server at the same throughput. Quote the pair, never the
  flattering half.

## Open questions before a landing page

1. **Credential injection overhead**, partly answered.
   `--load=anthropic` and `--load=vertex` measure the throughput of the header rewrite and
   the Vertex translation, though not against an uninjected baseline; their figures are in
   "Phase 2, measurement (2026-10-25)" and "The released binaries, v0.4.2 against
   v0.5.0-dev.1".
2. **Cache effectiveness in aggregate** — the ~60× per-artifact figure is good; bandwidth and
   wall-clock saved across a realistic full build would be better.
3. **Container branch time**, partly answered.
   `isx branch --shell` to a usable prompt is measured in "CLI latency on macOS: the vsock
   tunnel is not where the time goes" and "Claude Code's first screen: where the wait goes",
   on a Mac and in nested Incus, and in "Phase 2, measurement (2026-10-25)" and "Branch
   setup: the static address (issue #801)" in a Linux VM; none was measured on a Linux host
   that is not virtualized.
4. **Comparison baseline** — every figure here is absolute. A landing page needs a reference
   point (a plain forward proxy? no proxy at all?) for any of it to land.

## CLI latency baseline: native vs JVM

Measured with `bench/cli.sh` at 7d3389b on an AMD Ryzen 9 9950X3D2 (16 cores), Fedora 44, kernel 7.2.6, Incus 6.23 over the local Unix socket on a btrfs pool, with the native CLI built by GraalVM 25.4.
Medians of 20 runs after 2 warmups:

| Operation | Native | JVM | JVM / native |
|---|---|---|---|
| `isx --help` (process start only) | 2.8 ms | 195 ms | 70x |
| `isx instances` (connect + one listing) | 6.4 ms | 268 ms | 42x |
| `isx account show` (two instance reads) | 4.5 ms | 258 ms | 57x |
| preparation before `isx shell` attaches | 53 ms | 773 ms | 15x |

Single samples, indicative only: branch 350 ms, first start 223 ms, destroy of a running instance 846 ms.

What it shows:

- **Native is what makes the CLI feel instant.**
  The JVM costs roughly 200 ms at startup and another ~580 ms running the shell preparation, all of it cold code that a short-lived process never gets to warm up.
  Native does the same preparation in ~50 ms.
- **Incus round trips are cheap locally**: `instances` costs ~3.6 ms above bare startup, and a single request well under a millisecond.
  The request budgets are still worth having -- round trips run in sequence before the user gets a prompt -- but a few extra reads do not show up as user-visible latency.
  The same holds over the macOS vsock tunnel (see "CLI latency on macOS" below).
- **The host-side preparation is not where users wait.**
  It takes ~50 ms, below the ~100 ms at which a delay becomes noticeable.

These figures stop short of what users actually wait through, and both commands feel slow in practice.
The `prepareRunning` figure ends before the terminal attaches: it leaves out the terminfo push, the exec session, and the login shell (or tmux, zmx or the default action) starting inside the instance.
The branch figure is `--no-start`, so it leaves out the start, runtime setup, CA and `resolv.conf` repair, the account-identity reconcile (which polls the instance until it answers) and the shell attach.
`bench/cli.sh` has since gained `shellToPrompt` and `branchToPrompt`, which measure to a usable prompt; this Linux baseline predates them.

## CLI latency on macOS: the vsock tunnel is not where the time goes

These figures are of the vfkit tunnel, which `isx-vm`'s relay has since replaced, and were not taken again.

On macOS every Incus request crosses the vsock tunnel into the appliance VM, and until
#803 nobody had measured what that costs. The worry was that a branch's ~40 requests, cheap
over a local socket, would dominate there.
They do not.

Measured with `bench/cli.sh --runtime=native` on 2026-10-10, with the build of the change that added this section, on an Apple M6 (12 cores, 16 GB), macOS 27.0.1, vfkit 0.6.4, appliance 0.3.11 (Incus 6.21, kernel 7.2.9, 2 vCPUs, btrfs pool), with the native CLI built by Oracle GraalVM 25.4.
Medians of 20 runs after 2 warmups (3 runs for the branch); the figure is the middle one of three passes, with the range the three covered.
Passes the day before, on an older appliance, were within a tenth of these, except that `isx shell` reached its prompt later (82-96 ms):

| Operation | macOS, native | Linux baseline, native |
|---|---|---|
| `isx --help` (process start only) | 5.3 ms (5.3-5.7) | 2.8 ms |
| `isx list -q` (connect + one listing) | 7.9 ms (7.8-8.1) | 6.4 ms |
| `isx account show` (instance reads only) | 10.2 ms (10.2-10.5) | 4.5 ms |
| preparation before `isx shell` attaches | 30 ms (30-31) | 53 ms |
| `isx shell` to a usable prompt | 79 ms (75-79) | not in the baseline |
| `isx branch --shell` to a usable prompt | 372 ms (372-402) | not in the baseline |

Single samples, indicative only: branch (`--no-start`) 58-75 ms, first start 122-170 ms, destroy of a running instance 653-668 ms.
The two columns are different machines, different Incus versions and different numbers of instances in the listing, and the Linux listing was `isx instances`, which `isx list -q` has since replaced.
They show the order of magnitude and nothing finer.

What it shows:

- **A request over the tunnel costs well under a millisecond, as on Linux.**
  `bench/request-cost.sh` times plain HTTP requests on the appliance's socket, with no isx involved.
  On one kept-alive connection: `GET /1.0` 0.13-0.14 ms, one instance 0.30-0.39 ms, the instance listing 0.43-0.47 ms, the bridge 0.70-0.82 ms (medians of 300, three sessions).
  Opening a new connection and reading one instance takes 0.46-0.52 ms.
  `GET /1.0` does almost nothing in the daemon, so the tunnel's own share of a round trip is about a tenth of a millisecond.
- **Request count does not dominate `isx branch` on macOS.**
  `bench/trace-branch.sh` counted 41-42 requests before the prompt.
  Their cost is an estimate, the count times the 0.3-0.8 ms above, not a figure the trace gives: 12-34 ms of a ~400 ms branch.
  The rest is the same work as on Linux.
  Over six traces: 160-200 ms inside the first exec (the setup script running in the new instance), 42-52 ms starting it, 21-51 ms creating it, and about 30 ms each for process start and connect, for the gap before the shell's exec, and for the shell reaching its prompt.
- **The preparation before `isx shell` stays below the ~100 ms at which a delay becomes noticeable**: 30 ms.
  The whole of `isx shell`, to a prompt that accepts a command, is under it too.
- **What costs on macOS is what costs on Linux: a write, not a read.**
  In the traces a branch's settings write takes 6-10 ms, from the daemon logging the `PATCH` to its `UpdateInstanceBackupFile finished` (the backup file itself is the last millisecond of that).
  Repeated on an idle, stopped instance (`bench/request-cost.sh --write`), the same kind of write takes 3.3-3.5 ms: an order of magnitude more than a read either way.
  So the argument for configuring a branch in one write (below) is the same on both platforms, and trimming reads would gain no more on a Mac than on Linux.
- **`isx account show` is slower than its reads explain, and the tunnel is not why.**
  It costs 5 ms above process start here, against 1.7 ms in the Linux baseline.
  With the daemon's request log beside it: the connect, `GET /1.0` and the first instance read are over 2.3 ms after start (`isx account show` on a name that does not exist, which stops there, takes 6.9 ms against 4.6 ms for `--help` in the same session).
  The other ~2.6 ms come after: isx loading `config.yaml` and working out the accounts, with two more instance reads at 0.3-0.4 ms each.
  The command made two reads when the Linux baseline was taken and makes three now, so the two columns do not measure the same code.
  Why the host-side part takes about 2 ms on this Mac was not looked into further.

The request budgets keep their purpose: a count is deterministic where a wall clock is not.
What changes is one of the reasons given for them.
"Far more expensive on macOS" was an assumption; measured, it is not so on this hardware and this vfkit.

### The post-exit drain under `isx-vm` (#3271)

After an exec's process exits, isx waits for its output sockets' close frames; where they do not come, `OutputDrain` reads on until output has been idle 200 ms, at most 5 s.
That wait was added for vfkit's relay, which dropped close frames.
`isx-vm`'s relay ends both sides of a connection at once, so the question was whether a Mac still reaches the wait.
It does not.

Measured on 2026-12-21 at 7fdd58c23 on the same Apple M6 (macOS 27.3), under `isx-vm` with appliance 0.6.6 (Incus 7.0.2), with the native CLI built by Oracle GraalVM 25.6 and a temporary line logging how each drain ended (not committed).
The run: 20 cycles of `isx branch` from `tpl-minimal`, an interactive `isx shell` left with `exit`, and `isx destroy`; then one more `isx branch` for an instance left running, 20 `isx exec <running> true` on it and 5 execs that print 20,000 lines each.
In all, 86 drains.

| How the drain ended | Drains | Its wait |
|---|---|---|
| Close frames already in: returned at once | 81 | 0 ms |
| Close frames in during the first pause | 5 | 20-30 ms |
| Output idle for 200 ms | 0 | |
| The 5 s ceiling | 0 | |

By command: `isx branch` 21, one each, all at once; `isx shell` 40, two for each shell, 4 of them after a pause; `isx exec` 25, one each, 1 after a pause; `isx destroy` none, since it runs no exec in the instance.
The interactive session itself logged no drain: only the two execs that set it up did.
All five large outputs arrived whole.

What it shows:

- **Under `isx-vm` the idle wait is never reached**, so on the healthy path it costs nothing.
  It stays as the guard for a relay that drops close frames.
- **The only wait left is one poll.**
  When the close frame lands just after the first check, the drain sleeps its 20 ms poll before it sees it: 5 drains in 86.
  That is too little to be worth a change.

## Claude Code's first screen: where the wait goes

For a template whose default action is Claude Code, the wait a user feels ends at Claude's first screen, not at a shell prompt, so `bench/cli.sh` (which keeps the default action out with `--shell`) did not measure it (#802).
`bench/claude-start.sh` does, and splits it.

Measured on 2026-10-23 with the native CLI from the change that added this section, on an AMD Ryzen 9 9950X3D2 (16 cores), Fedora 44, kernel 7.2.11, Incus 6.23.
That Incus ran nested inside an isx instance, with the `validate-on-real-incus` skill's measurement-only patches, and Claude's traffic crossed two isx proxies, the inner one a JVM build.
The template was `tpl-minimal` plus the `claude` tool (Claude Code 2.1.309).
The ranges are the medians of two passes: 10 runs each after a warmup, and 3 branches each with none, in [`bench/data/claude-start-2026-10-23.json`](../../bench/data/claude-start-2026-10-23.json) with the experiments below:

| What | Median |
|---|---|
| `isx branch` to Claude's first screen | 1259-1613 ms |
| `isx branch --shell` to a usable prompt | 700-730 ms |
| `isx run` on a running instance, to Claude's first screen | 391-405 ms |
| `isx shell` on the same instance, to a usable prompt | 147-163 ms |
| the action's pre-launch `find`/`grep`, the instance's own history | 1.4-1.7 ms |
| the same over 300 synthetic sessions (900 transcripts) | 5.2-5.6 ms |
| `claude --version` in the instance | 5.0-5.2 ms |

What it shows:

- **The pre-launch scan of the session history is not where users wait.**
  It costs 1-2 ms with an empty history, about 6 ms with 300 sessions and 12 ms with 1000, against a first screen of ~400 ms.
  Most of it is process start-up for the pipeline, and it was left as it is.
- **Node start-up is not it either.**
  `claude --version` takes 5 ms, so it answers without loading Claude's application, and cannot stand for Node's share.
  Claude's own start on a running instance is the difference between the two `isx` figures, about 245 ms.
- **Claude's first run in each instance waits on the network.**
  The first start in a fresh instance takes 675-810 ms against ~390 ms for the next ones, after the shell has been warmed (a first `isx shell` costs about 80 ms more than later ones).
  It is not the binary's page cache: reading the 280 MB binary first took 31 ms and changed nothing.
  The first run writes `policy-limits.json` and `remote-settings.json` under `~/.claude`.
  With `api.anthropic.com` made unreachable before that first run, every start waited about 5.4 s for the first screen; made unreachable after it, starts stayed at ~390 ms.
  So the fetch that writes them is on the first screen's path until it has succeeded once.
  Here it crosses two proxies; on a host it crosses one, so this share is smaller there.
- **A proxy restart costs little.**
  The first Claude start after one took 435 ms against ~390 ms for the later ones.
  The proxy pre-mints and stores the intercepted domains' certificates on disk (`InterceptedCertOptions`), so a restart does not mint them again; what is left is the proxy's own warm-up.

Claude's first-run fetch is made with the instance's credential, so its answer belongs to an account.
Caching it in a template is therefore not the obvious fix it looks like: a template outlives an account switch, and builds scrub temporary credential state, Claude's included, before publication.
It is recorded here rather than changed.

### The job-control shell around the action (issue #2333)

Since #2333 the action runs as the first job of an interactive bash, one more `exec` and an rcfile before Claude starts.
Measured on 2026-11-17 in a Fedora isx box (an isx VM), not in a guest: `su -l -P agentuser -c` with the old wrapper and with the new one, on a terminal from util-linux `script`, around a stand-in that exits 0.
Each pass ran 50 launches, and two passes each gave 77.5-77.7 ms for the old wrapper and 77.5-78.0 ms for the new, the `su -l` login being nearly all of it.
So the new shell adds 0.0-0.3 ms per launch, under the noise of the login, against a first screen of ~400 ms.
`~/.bashrc` is read only after the action, for the prompt, so it is not in that figure.

## VM boot: where the wait goes

A container answers exec in well under a second; a VM from `tpl-isx-agent-vm` took about 11 s on Sanne's host (#1238), on the stock-based image.
Almost none of that is isx: it is firmware, the guest's boot, and Incus noticing the agent.
`bench/vm-boot.sh` splits it, with the host's clock on the serial console and on Incus's answers, and the guest's own clock for what happens inside it.

The table and findings below were measured on the stock-based VM image (`-vm.tar.xz`), which boots through shim, GRUB and an initrd.
The VM image isx uses now (`-vm-direct.tar.xz`, design/macos-and-vms.md "The VM image's boot chain") has none of the three, and its kernel command line is built in.
The memory finding and isx's own polling still hold for it.
The Secure Boot finding is why Secure Boot is off for every VM isx starts (the decisions below).
The vCPU finding no longer applies: the extra firmware time was all SMM, which Secure Boot off removes.
The default cap of 8 vCPUs in the decisions below stays as Sanne's choice.
The console and initrd findings, and the GRUB row of the table, are kept as the record of why that image boots at `loglevel=5` with no initrd and no GRUB.
Its own figures are in "The direct-boot VM image", after the decisions below.

Measured on 2026-10-10 with `bench/vm-boot.sh` inside an isx VM, so **under nested KVM** (AMD Ryzen 9 9950X3D2, Incus 6.23, btrfs pool, 8 vCPUs and 4 GiB unless stated), copying a stopped VM of base image `fedora-44-20261009`.
Nesting inflates every exit to the hypervisor, so these figures rank the phases and the effect of each change; they are not what a VM on bare metal waits:

| Phase | Nested KVM | Clock |
|---|---|---|
| Firmware until shim (OVMF, Secure Boot) | 25 s; 37 s with 30 vCPUs; 5 s with Secure Boot off, at 8 or 30 | host |
| GRUB loading kernel and initrd | ~3-4 s | host, guest |
| Guest `systemd-analyze` (kernel, initrd, userspace), stock-based image as released | ~19 s | guest |
| Start request until Incus's `GET /state` reports the agent connected, stock-based image as released | 49.4 s | host |
| That, until an exec answers (probed every 50 ms) | 0.06-0.11 s | host |

The time between `incus-agent` becoming active and Incus reporting it connected is not in the table: the first is read from the guest's clock, which was a few tenths of a second off the host's, as much as that gap.

What it shows:

- **The Secure Boot firmware is the largest block, and its cost grows with the vCPU count.**
  With `security.secureboot` on, Incus boots `OVMF_CODE.secboot.fd`, which needs SMM; every SMM entry is expensive under nesting, and OVMF enters it per vCPU.
  With it off, the firmware takes ~5 s at 8 or 30 vCPUs.
  On Sanne's host, one level of virtualization, #1238 measured ~4.3 s from the request to the guest kernel starting, copy and QEMU start included, so there Secure Boot costs at most that.
- **The kernel's console output was the next largest, on the stock-based image.**
  It booted with `console=tty1 console=ttyS0` at the default log level, ~125 KB per boot through an emulated UART and framebuffer.
  Built locally with `loglevel=5`, it cut start-to-exec from 49.5 s to 41.3 s and `systemd-analyze` from 19.4 s to 12.1 s (three alternating runs each).
  The direct-boot image's built-in command line carries `loglevel=5` and one serial console, and no framebuffer console.
  `quiet` was not used: it also drops the kernel's warnings, and it turns off systemd's status lines until a unit fails or stalls.
  `VmAgentFailure` finds `Failed to start incus-agent.service` in those lines; measured against `loglevel=4`, turning them off was worth ~0.8 s.
  At `loglevel=5` the SELinux avc denials `VmAgentFailure` also matches (#842) are notices and do not reach the console, so a report would quote the failure but not that cause; the image pins SELinux off, which keeps that case from happening.
- **Trimming the initrd made no measurable change**, from 34 MB to 28 MB; the direct-boot image has no initrd.
- **Memory slows the kernel, vCPUs slow the firmware.** 12 GiB instead of 4 added ~1.7 s of kernel time (memory zone setup).
  30 vCPUs instead of 8 added ~12 s of firmware, all of it SMM, which turning Secure Boot off removes.
  The VM in #1238 had 32 vCPUs and 15 GiB (isx's default VM memory is a quarter of host RAM, up to 16 GiB).
- **isx's own polling can add at most a quarter of a second, by its code, and a shorter interval measured no gain.**
  Exec answered 0.06-0.11 s after Incus reported the agent connected, with the script probing every 50 ms.
  `waitForReady` reads the same report every 250 ms (`VM_POLL_INTERVAL_MS`) and probes with exec in the pass that sees it, so what it adds is the delay in noticing, up to that interval.
  Through isx it was measured in "Polling a VM's readiness more often", after the direct-boot image's figures.

Not measured: a VM on bare metal (one level of virtualization, as on Sanne's host) and VMs inside the macOS appliance (aarch64 firmware has no SMM, so the Secure Boot finding is x86-only).

What was decided (Sanne, 2026-10-10, on #1240):

- **Secure Boot is off for every VM.**
  It guards the guest's boot chain against tampering from inside the guest, which is not what an isx VM is for.
  The agent in it has root anyway, and the isolation isx stands for is the VM boundary and the proxy, which this leaves alone.
  VM builds set `security.secureboot=false` in the one write `InstanceLifecycle.prepareVmBuild` makes, `InstanceLifecycle.configureBranch` sets it on every VM branch in the write it already makes, and `startForUse` (`isx shell`, `isx run`, the TUI, MCP) on a VM that still has it on, in the write that rotates its secret.
  None of these adds a request.
  `isx project create` sets it on its copy of the parent with one write of its own, off the latency path.
  Other starts of an existing VM -- template updates, agent recovery -- leave it as it is: a template built before this keeps Secure Boot until it is rebuilt, though its branches never get it.
- **A VM's default vCPU count is capped at 8, and on a hybrid host at its top tier** (Sanne's choice "C" on #1240).
  `ResourceLimits.defaultVmCpus()` is `max(1, min(8, host CPUs - 2))` on a host with one tier of cores, and `max(1, min(8, host CPUs - 2, top-tier physical cores))` on a hybrid one (`CpuInfo.hybridTopTierCores()`, read once per process).
  A host whose tiers cannot be told apart follows the first rule.
  A 16-core, 32-thread desktop gets 8 instead of 30, a 4-core, 8-thread host 6 and a 4-core host without SMT 2, as before #1238, an i7-12700H (6 P-cores, 8 E-cores, 20 threads) 6 instead of 18, and an i9-13900K (8 P-cores, 32 threads) 8.
  It is a default, not a ceiling: `--cpu` still sets any count.
  A host is hybrid when its online CPUs fall into more than one tier; the top tier's cores are then counted with a core's SMT threads once.
  On Linux the tier comes from the first source that tells CPUs apart: the hybrid PMU's list of performance CPUs (`/sys/devices/cpu_core/cpus`), which Intel 12th-14th gen hybrids with Hyper-Threading need because intel_pstate leaves every `cpu_capacity` at 1024 there, and Arrow Lake, whose E-cores reach about 80% of its P-cores by every other measure; then `cpu_capacity` where it differs (ARM big.LITTLE, Intel hybrids without SMT); then `cpufreq/cpuinfo_max_freq` where it differs (AMD Zen 5 + Zen 5c hybrids, which have neither).
  With the last two, the top tier is every CPU within 80% of the highest: favoured cores and a dual-CCD X3D's slower CCD stay one tier (so such a host is not hybrid), and a three-tier ARM SoC's top tier is its prime cores.
  A physical core is the set of CPUs in its `topology/core_cpus_list` (`thread_siblings_list` before 5.3), not its package and core id.
  On device-tree Arm with Linux 6.x, `core_id` restarts in every cluster and the package is 0 throughout, so an RK3588's four A76 cores would count as two.
  Anything that leaves the tier in doubt makes it unknown, which choice C maps to the one-tier rule: an unreadable capacity, a capacity on some CPUs but not others, a top-tier CPU without a core list.
  CPU detection stops here for #1238: hardware nobody can test here degrades to the one-tier rule.
  The same scan feeds `performanceCores()`, so clone concurrency on such hybrids now counts only their top tier's threads (an i7-12700H: 12 of 20).
  On macOS a host is hybrid when `hw.nperflevels` is above 1, and its top tier is `hw.perflevel0.logicalcpu`, which equals the physical count on performance cores; both come from one `sysctl`, and a failed read is not kept.
- **Of the services #1238 listed, only `dnf-makecache.timer` is masked** (incus-spawn-images, `configure-base.sh`, container and VM alike).
  The LVM units have a user in a nested Incus with an LVM pool, and `upower` and `rtkit-daemon` come from templates, rtkit for GUI audio.
- **Resuming a VM from a stateful snapshot is deferred**; it would need its own design.

### The direct-boot VM image (issue #1255)

Measured under nested KVM in an isx VM (the same host as above, Incus 6.23, 8 vCPUs, 4 GiB), three runs each, from the start request until an exec answers: 21.8 s on the stock-based image, 11.9 s on the direct-boot one.
Through `isx branch` (`bench/vm-boot.sh --isx`), 22 s and 12.6 s.
In plain QEMU with the boot test (`appliance/test-vm-kernel.sh`), firmware to `basic.target` took 4.2 s under the same nesting (median of three, on the image incus-spawn-images#22 built, reported there).
At one level of virtualization #1255 measured 2.4 s, against 6.0 s for the stock-based image with Secure Boot off.
The firmware, about 1 s at one level of virtualization, is what remains.
A trimmed OVMF measured 0.26 s less under nested KVM, which suggests about 0.1 s at one level.

### Polling a VM's readiness more often (issue #3271)

The question was whether a shorter `VM_POLL_INTERVAL_MS` makes a VM branch ready sooner.
Measured on 2026-12-21 under nested KVM in an isx VM (AMD Ryzen 9 9950X3D2, Incus 6.23, 8 vCPUs), on `tpl-minimal` built as a VM on the direct-boot `fedora-45` image.
Three builds of isx differed only in the interval: 250, 100 and 50 ms.
Each ran 12 `bench/vm-boot.sh --isx` branches, the three builds alternating in a rotating order.
The readiness reads were counted from the daemon's debug log (`incus monitor --type=logging`).

| Interval | `isx branch`, mean | median | standard deviation | branch minus agent active, mean | `GET /state` per branch | exec requests per branch |
|---|---|---|---|---|---|---|
| 250 ms | 13.63 s | 13.58 s | 0.47 s | 2.20 s | 47 | 6 |
| 100 ms | 13.78 s | 13.67 s | 0.40 s | 2.24 s | 110 | 6 |
| 50 ms | 13.82 s | 13.63 s | 0.34 s | 2.32 s | 198 | 6 |

What it shows:

- **A shorter interval saved nothing measurable.**
  The most it could save is half the interval on average, 0.1 s from 250 to 50 ms, under a spread of about 0.4 s between runs.
  The means moved the other way by 0.2 s, which is within that spread.
- **It multiplied the daemon's reads.**
  The state reads went from 47 to 198 per branch, while the exec probes stayed at 6.
- **So the interval stays at 250 ms.**
  At one level of virtualization a VM boots in about 2.4 s, so the possible saving would be a larger share there; it was not measured on bare metal.

## VM root disk: bus and host cache mode (issue #810)

isx puts every VM's root disk on virtio-blk and leaves `io.cache` unset.
Incus then picks the mode by the pool: `writeback` on btrfs and ZFS, `none` on `dir` ("VM disk cache mode, per context" below).
The `none` rows on btrfs below set it explicitly, which isx never does.
Neither an NVMe root disk nor a host-cached one was faster on the work a VM does, so both stay as they are (design/macos-and-vms.md "An NVMe or host-cached root disk").

Measured on 2026-11-13 with `bench/vm-disk-bus.sh` inside an isx VM, so **under nested KVM**: the bench host is itself a VM on virtio-blk.
That host had 8 vCPUs (AMD Ryzen 9 9950X3D2), Fedora 45, kernel 7.3 and Incus 6.23, and nothing else ran on it during the run.
The guest was a stock Fedora 45 VM from `images:fedora/45` (4 vCPUs, 6 GiB, Secure Boot off): the isx base VM image's kernel has neither NVMe nor virtio-scsi.
Pools: btrfs on a loop file, as `isx init` makes it, and `dir` as the baseline; ZFS and aarch64 were not measured.
fio ran once per job on a 4 GiB file in the guest's root, O_DIRECT through libaio, so a difference under about 10% between rows is not significant.
Clone (`git clone --no-local` of a 315 MB quarkus mirror with its checkout), unpack (`tar xf` of the quarkus tree, 57,665 entries) and rm (both trees) each end in `sync` and are medians of 3 runs, with the guest's caches dropped first.
Boot is from the start request until an exec answers, median of 3.

| pool | bus | io.cache | boot s | 4k rand read QD1 IOPS (µs) | 4k rand write QD1 IOPS (µs) | read QD32 IOPS | write QD32 IOPS | seq read MB/s | seq write MB/s | clone s | unpack s | rm s |
|---|---|---|---|---|---|---|---|---|---|---|---|---|
| btrfs | virtio-scsi | none | 26.85 | 3855 (195) | 3741 (211) | 21796 | 21161 | 10115 | 4324 | 15.83 | 1.38 | 14.98 |
| btrfs | virtio-blk | none | 25.56 | 4143 (183) | 3731 (217) | 20603 | 23140 | 9256 | 5746 | 15.42 | 1.35 | 13.32 |
| btrfs | nvme | none | 25.52 | 4540 (161) | 3940 (193) | 27485 | 18325 | 7482 | 4215 | 15.92 | 1.87 | 13.58 |
| dir | virtio-scsi | none | 26.17 | 5720 (112) | 5285 (135) | 19497 | 18458 | 12393 | 5697 | 15.60 | 1.30 | 10.21 |
| dir | virtio-blk | none | 26.59 | 6371 (100) | 5814 (122) | 19574 | 19283 | 15566 | 3732 | 15.54 | 1.13 | 10.22 |
| dir | nvme | none | 25.63 | 5807 (113) | 6003 (105) | 10142 | 10364 | 4074 | 3746 | 15.74 | 1.57 | 11.68 |
| btrfs | virtio-blk | writeback | 26.55 | 6666 (91) | 5047 (146) | 54442 | 23966 | 16186 | 3276 | 16.45 | 1.38 | 9.84 |
| btrfs | virtio-blk | unsafe | 27.05 | 6700 (91) | 5087 (145) | 54911 | 26016 | 13928 | 3629 | 15.80 | 1.25 | 8.92 |
| dir | virtio-blk | writeback | 26.62 | 7252 (81) | 6521 (103) | 56906 | 38848 | 16580 | 3788 | 15.92 | 1.22 | 9.37 |
| dir | virtio-blk | unsafe | 25.46 | 6626 (93) | 7708 (81) | 54231 | 55053 | 16007 | 2888 | 15.11 | 1.05 | 8.84 |

- **The bus does not change boot time**: every row answered exec in 25.5-27 s, within run-to-run noise.
- **A git clone takes the same time on every bus and cache mode**, about 15.5 s.
- **nvme unpacks 30-40% slower than virtio-blk** on both pools (runs: 1.66-1.99 s against 1.34-1.40 s on btrfs), and on `dir` it halves the depth-32 random numbers and cuts sequential reads to a quarter (4074 against 15566 MB/s), while sequential writes are unchanged.
- **virtio-scsi takes about 12 µs more per random read than virtio-blk** at queue depth 1: 112 against 100 µs on `dir`, and on btrfs 195 against 183 µs, about 6% and within the noise of one fio run.
  Random writes differ by 13 µs on `dir` and are within noise on btrfs (211 against 217 µs).
- **`writeback` and `unsafe` sped up direct random reads** about 2.6 times at depth 32, and only removing the trees got faster on the workloads: 13.3 s down to 9.8 s or 8.9 s on btrfs.
  This run does not settle what they change.
  The `none` rows already read 1M direct sequential data at 4-15 GB/s (7.5 and 4 GB/s on NVMe, 9-15 GB/s on virtio-scsi and virtio-blk), which no disk under nested KVM delivers, so a cache below the guest (the btrfs loop file, the outer VM) is serving them.
  The clone, unpack and rm runs drop only the guest's caches, not those.
  The cache modes and the buses' read numbers need a run where nothing below the guest caches, which is part of #2198.
- The first clone after each boot took 27-30 s in every row; runs 2 and 3 took 13.7-16.5 s.

Where `writeback` or `unsafe` may still pay, on a `/tmp` scratch disk or for reads of a template's blocks shared by many branches, is #2198.

## VM disk cache mode, per context (issue #2198)

**On a btrfs pool, isx VMs already run with `io.cache=writeback`, and no other mode is worth taking in any of the four contexts measured.**
- **Incus's default is not `none` on btrfs.**
  With `io.cache` unset, Incus 6.23 opens a VM's disk file without `O_DIRECT` when it sits on btrfs or ZFS: `writeback` with `aio=threads` (`addDriveConfig` in `driver_qemu.go`, "We've seen ZFS lock up and BTRFS checksum issues when using direct I/O on image files").
  Measured on the qemu process: `/proc/<pid>/fdinfo` shows the root image's flags `02100002` when unset, `02140002` (`O_DIRECT`) only when `io.cache=none` is set.
  isx sets no `io.cache`, so on the `cow` pool that `isx init` makes, every VM disk goes through the host's page cache today, and #810's `writeback` rows are today's configuration there.
- **A `/tmp` of its own** helps only flush-heavy work, and not a build.
- **Branches do not share the host's cache of their template's blocks.**
  Each copy caches its own, and the cache outlives the VM.
- **A template build on `unsafe`** installs packages about 15% faster than today's `writeback`, about 2.4 s per 700 MiB installed.

Measured on 2026-11-13 with `bench/vm-disk-cache.sh benchbase all` inside an isx VM, so **under nested KVM**: 8 vCPUs (AMD Ryzen 9 9950X3D2), 16 GiB, Fedora 45, kernel 7.3, Incus 6.23, nothing else running.
The pool was btrfs on a loop file as `isx init` makes it (`compress=zstd:1`), the loop device with direct I/O on.
The guest was a stock Fedora 45 VM (4 vCPUs, 4 GiB, a 30 GiB ext4 root on virtio-blk) with `tmp.mount` masked, as isx's images have it.
Each workload ran after dropping the guest's caches and, except across the copies of the branches context, `sync` and dropping the host's.
Times are medians of 3 runs, in seconds; the first run after each boot was the slowest in most rows.
The Maven build is a cold offline `mvn -q package -DskipTests` of incus-spawn itself.

**`/tmp` on the root disk or on a block volume of its own**, all on btrfs:

| /tmp on | io.cache | offline rpm install s | git clone s | tar unpack s | rm of the three s | Maven build s |
|---|---|---|---|---|---|---|
| root disk | unset: writeback (today) | 4.73 | 17.77 | 2.31 | 11.59 | 24.41 |
| root disk | none | 3.63 | 16.80 | 2.02 | 16.82 | 26.71 |
| own disk | none | 6.87 | 18.14 | 1.67 | 12.02 | 26.25 |
| own disk | writeback | 4.94 | 16.45 | 2.05 | 8.61 | 24.82 |
| own disk | unsafe | 2.30 | 14.91 | 1.03 | 8.24 | 24.97 |

- The rpm install is 23 rpms (gcc-c++, clang, golang, 172 MiB) into an empty `rpm --root`; the clone, unpack and rm are #810's.
- Against today's `/tmp` on the root (`writeback`), a disk of its own on `unsafe` halves the rpm install and the unpack, saves 16% on the clone and 29% on the rm, and nothing on the build.
  Its own disk on `writeback` matches today's root except on the rm (8.61 s against 11.59 s), so the gains on the rpm install, the unpack and the clone come from `unsafe` dropping the flushes.
- The extra device costs two requests at branch time (creating the volume and attaching it, 0.07 s together) and a format on first boot; the boot itself does not change (26-27.5 s).
- The fresh filesystem makes the rm faster on `none` too (12.0 s against 16.8 s on the root), so part of the rm's gain is a new filesystem rather than the cache mode.
- The `unset` row was measured at the end of the same window, with `--tmp-roots=default --caches=`, after review found the table lacked today's configuration.

**Branches reading the same template blocks**, four copies started and measured one after the other, the host's caches dropped once before the first:

| io.cache | branch | read all of /usr s | root image in host cache after the read and the build MiB | Maven build s |
|---|---|---|---|---|
| none | 1 | 31.33 | 725 | 25.09 |
| none | 2 | 32.34 | 720 | 24.33 |
| none | 3 | 33.44 | 727 | 24.80 |
| none | 4 | 34.06 | 713 | 24.32 |
| writeback | 1 | 30.75 | 2559 | 25.05 |
| writeback | 2 | 32.85 | 2558 | 25.02 |
| writeback | 3 | 33.48 | 2557 | 24.49 |
| writeback | 4 | 34.05 | 2559 | 24.94 |

- **The second to fourth branch read no faster than the first**, and each holds its own 2.5 GiB of its root image in the host's page cache (`fincore` on each copy's `root.img`).
  On btrfs a copy's image is a separate file whose extents are shared, and the page cache is per file, so nothing a sibling read is reused.
- **The cache outlives the stop.**
  The host's `Cached` grew by about 2.5 GiB per `writeback` branch and did not fall when the branch stopped: 1.2 GiB before the first branch's read, 8.8 GiB before the fourth's.
- Even with `none` set, about 720 MiB of each image stayed cached after the read, likely the extents btrfs stored compressed, whose direct reads it serves through the page cache.
- The host's `Cached` column the script prints also counts the guest's own page cache, since Incus backs guest RAM with a memfd, which the kernel counts as shared memory; the image's own share is the `fincore` column.

**A Maven build on the root disk, and the host memory it leaves:**

| io.cache | Maven build s | root image in host cache MiB | after the host allocates 12.7 GiB MiB | that allocation s |
|---|---|---|---|---|
| none | 24.00 | 10 | 10 | 24.41 |
| writeback | 24.51 | 539 | 285 | 27.01 |
| unsafe | 25.33 | 530 | 231 | 27.67 |

- The build takes the same time in every mode.
- `writeback` leaves about 540 MiB of the image in the host's cache after a build, which the kernel reclaims only in part under pressure, and the host's allocation took 10% longer while it did.
- QEMU's resident memory did not change under pressure (1874 MiB on `none`, about 2100 MiB on the others): there is no swap, and guest RAM is not reclaimable cache.

**A template build on `unsafe`, made safe before use**: an offline `dnf install` of the same 23 rpms (707 MiB installed) on the root disk, a clean `incus stop`, `sync -f` on the pool, `io.cache` set to `none` and a boot that checks every package is installed:

| io.cache during the install | dnf install s | stop s | host sync s | together s | packages missing after the boot |
|---|---|---|---|---|---|
| none | 15.17 | 1.69 | 0.05 | 16.87 | 0 |
| writeback (today) | 16.26 | 1.66 | 0.04 | 18.02 | 0 |
| unsafe | 13.81 | 1.54 | 0.37 | 15.75 | 0 |

- `unsafe` saves about 2.4 s on the install against today's `writeback`, and the flush after the stop costs 0.37 s of it back.
- Every run found all packages after the switch, but a clean shutdown cannot show what a host crash during the build would do: that is what the sync after the stop exists for.
- The runs spread by under 0.2 s within each row.

What this does not cover: bare metal, ZFS (which Incus also runs on `writeback`) and aarch64.

## Guest flushes during a template build, on a fast NVMe (issue #2861)

**On a top-end NVMe, dropping the guest's own flushes saves about 0.3 s per dnf transaction and nothing on a clone; this does not say what a slow disk saves.**
- **dnf:** the flush that costs anything here is the `syncfs` rpm issues at the end of every transaction (`rpmtsRun`), about 0.26 s for 415 MiB, about 1.6 GB/s.
  The 20 `fdatasync` and 3 `fsync` calls of the same transaction took 6 ms together, 0.26 ms each.
  `eatmydata` drops them all, and the install took 0.31 s less (13%).
- **The flush count grows with the transaction:** about nine `fdatasync` calls, plus one per package, and one `syncfs`.
  A root layer's system upgrade of a few hundred packages issues a few hundred flushes, nothing on this disk.
- **git:** a full clone of Quarkus (313 MiB of packs) made 3 `fsync` calls, 2 ms in all, since Git's default `core.fsync` hardens only pack files and a clone writes one.
  `core.fsync=none` made no difference beyond the runs' spread.

Measured on 2026-12-01 in an isx container on a btrfs pool on the host's PCIe 5 NVMe disk: AMD Ryzen 9 9950X3D2 (32 threads), 51 GiB, Fedora 45, kernel 7.3.4, rpm 6.1.0, dnf5 5.4.8, git 2.56.1.
The install was an offline `dnf install` of 10 local rpms (clang, golang and their missing dependencies, 415 MiB installed), removed after each run, with `sync` before each; the clone was `git clone --no-local` of a local Quarkus checkout.
Flush calls were counted with `strace -f -c`; times are medians of 5 alternating runs for dnf and 3 for git, in seconds:

| step | today | without the guest's flushes | saved |
|---|---|---|---|
| `dnf install`, 415 MiB | 2.29 (2.23-2.34) | 1.98 with `eatmydata` (1.95-2.03) | 0.31 |
| `git clone`, 313 MiB of packs | 9.92 (9.90-10.19) | 10.08 with `core.fsync=none` (9.70-10.12) | none |

| packages in the dnf transaction | `fdatasync` | `fsync` | `syncfs` |
|---|---|---|---|
| 1 | 10 | 2 | 1 |
| 4 | 14 | 3 | 1 |
| 10 | 20 | 3 | 1 |

What this does not cover: a slower disk, a pool on a loop file (whose flushes also go through the host filesystem's journal), a VM build, a whole template build rather than one install, and a large clone on a slow disk.
#2198's VM figures were taken on fast hardware too, so they do not bound a VM build on an old laptop or Mac.
"Guest flushes during a whole template build, on emulated slow disks" below measures whole builds on emulated SATA and poor disks.
Its subsections "The baseline, a loop-file pool, and a second run" and "Git clones on the same disks" cover a loop-file pool and a large clone on a slow disk, and "VM builds, and `sata` under a loop-file pool" covers a VM build.

## Guest flushes during a whole template build, on emulated slow disks (issue #2861)

**On an emulated SATA SSD, dropping the guest's flushes takes a cold `tpl-java` chain from 149 s to 78 s; on an emulated poor disk, from 210 s to 89 s.**
**Git's flushes cost a large clone well under a second on most of these disks, and about 6 s in the one row where they cost the most** ("Git clones on the same disks" below).
- **The whole difference is in the dnf steps.**
  In the third run on the SATA profile, tpl-dev's package install took 37 s with flushes and 6.3 s with `eatmydata`, and tpl-java's took 82 s and 47 s.
  The other steps took the same time in both modes.
- **The flush a build without them would need costs nothing measurable:** `sync -f` on the pool after the build's stop took 0.05 to 0.08 s in every row, in both modes.
- **Flushes made the runs spread more:** 146 to 167 s and 204 to 243 s with them, against 78 to 82 s and 83 to 94 s without.

Measured on 2026-12-01 with `bench/slow-disk-build.sh tpl-java --disks=sata,poor --layouts=block --types=container --runs=3`, in its version before the clone rows were added (the build rows are unchanged since), in a quiet window.
The host was a Fedora 45 Cloud VM (7 vCPUs, 12 GiB, kernel 7.2.11, Incus 6.23, rpm 6.1.0, dnf5 5.4.6) nested in an isx VM on the AMD Ryzen 9 9950X3D2 workstation, whose disk is a PCIe 5 NVMe.
The isx VM's kernel has no device-mapper, so dm-delay ran in the nested VM, on a loop device over a file on its virtio disk.
The pool was btrfs straight on the dm-delay device: `sata` delays each flush 5 ms and caps reads and writes at 400 MB/s, `poor` 20 ms and 100 MB/s.
Each build was a cold `isx build tpl-java --with-parents` (tpl-minimal, tpl-dev, tpl-java) after a warm-up build that filled the DNF cache, so packages came from that cache.
Medians of 3 runs, in seconds; the total is the build plus `sync -f` on the pool:

| disk | with flushes | with `eatmydata` | saved |
|---|---|---|---|
| `sata`: 5 ms per flush, 400 MB/s | 149.37 | 78.37 | 71 |
| `poor`: 20 ms per flush, 100 MB/s | 210.40 | 88.88 | 122 |

### The baseline, a loop-file pool, and a second run

On 2026-12-02 the same script, with the clone rows, ran on a nested VM set up the same way: the same workstation, the same Fedora 45 Cloud image, 7 vCPUs and 12 GiB, kernel 7.2.11, Incus 6.23, git 2.56.1 and dnf5 5.4.6 on the nested host.
It ran `--disks=sata,poor --layouts=block`, then `--disks=none --layouts=block`, then `--disks=poor --layouts=loopfile`, each with `--types=container --runs=3 --git-repo=$HOME/quarkus.git`, a bare clone of quarkusio/quarkus (614 MiB).
Medians of 3 runs, in seconds, the build plus `sync -f` on the pool:

| disk | layout | with flushes | with `eatmydata` | saved |
|---|---|---|---|---|
| `none`: no delay, no cap | block | 124.08 | 69.13 | 55 |
| `sata` | block | 169.01 | 75.10 | 94 |
| `poor` | block | 195.51 | 86.94 | 109 |
| `poor` | loop file | 331.01 | 93.06 | 238 |

- **The `sata` and `poor` rows land near the first run's, but three of the four medians fall outside its spread.**
  `sata` took 169 s with flushes against 146 to 167 s, and 75 s without against 78 to 82 s; `poor` took 196 s with flushes against 204 to 243 s.
- **Even the `none` baseline saved 55 s.**
  That stack has no added delay, so its flushes were already slow: dm-delay over a direct-I/O loop device, on the nested VM's virtio disk, on a qcow2 file in the isx VM.
  The added delay and throughput cap account for the rest: about 40 s on `sata` and 55 s on `poor`.
  So these rows describe this nested stack with each delay added, and a real disk's own flushes may cost more or less.
- **A loop-file pool more than doubled the cost of the flushes.**
  On `poor`, builds with flushes took 306 to 334 s, against 90 to 96 s without.
  Every guest flush there also goes through the ext4 journal of the filesystem holding the pool's file.
  The `sync -f` after a build took 0.11 to 0.12 s there, and once 1.62 s.

### Git clones on the same disks

Each clone row is `git clone --no-local` of the quarkus bare repository as root in a copy of the built `tpl-java`, on the same pool, with Git's default flushes and with `core.fsync=none`, each followed by `sync -f` on the pool.
Medians of 3 runs, in seconds, the clone plus that `sync -f`:

| disk | layout | default flushes | `core.fsync=none` | saved |
|---|---|---|---|---|
| `none` | block | 32.64 | 32.47 | 0.2 |
| `sata` | block | 32.52 | 32.11 | 0.4 |
| `poor` | block | 39.16 | 32.87 | 6.3 |
| `poor` | loop file | 34.18 | 33.59 | 0.6 |

- **A clone of this size takes about 30 s with or without its flushes**, almost all of it Git's own work on the pack.
- **Only `poor` on a block pool passed several seconds**, and its runs spread widely: 34.9 to 41.5 s with the flushes, 32.4 to 33.0 s without.
  The same disk under a loop-file pool, which makes every flush costlier for builds, saved 0.6 s, and one of its runs without flushes took 45.2 s.
- **The `sync -f` after a clone took 0.4 to 3.3 s with Git's flushes and 2.3 to 3.5 s without**, since Git does not flush the files it checks out.

### VM builds, and `sata` under a loop-file pool (issue #3184)

**On `sata` under a loop-file pool, dropping the guest's flushes took a cold `tpl-java` chain from 179 s to 62 s in a container, and from 974 s to 724 s in a VM.**
- **A VM saved more seconds than a container, but a smaller share of its chain:** 250 of 974 s, against 117 of 179 s.
  Both savings were in the dnf steps.
  In the third run, the VM's two package installs took 3m16s and 9m18s with flushes, and 1m36s and 6m50s without; the container's took 53 s and 1m38s, and 4.3 s and 34 s.
  The other steps took about the same time in both modes.
- **The VM rows ran three levels deep:** the build's VM ran under nested KVM in the Fedora VM, which itself ran in an isx VM.
  Without flushes, the VM's chain took about twelve times the container's.
  These rows do not say how much of that is the nesting, so they show that a VM build saves time, not how much it saves on a host that runs its VMs directly.
- **The flush that a build without them needs again cost nothing measurable:** `sync -f` on the pool took 0.06 to 0.17 s in every row.
  A VM's own dirty pages are written by its closing stop, which the build's time includes.
- **The loop file made a container's flushes cost more on `sata` too:** they cost 117 s here, against 71 and 94 s with the pool straight on the device in the two runs above.
  Without flushes the chain took 62 s here, against 78 and 75 s there, so this nested host was not slower than theirs.
- **Git's flushes made no difference to a clone in either type.**
  In a VM the runs spread too widely to show one: the first clone took 110.7 s with the flushes and 70.1 s without, and every later one 38.8 to 44.9 s.

Measured on 2026-12-13 with `bench/slow-disk-build.sh tpl-java --disks=sata --layouts=loopfile --types=container,vm --runs=3 --git-repo=$HOME/quarkus.git`, on a nested host set up like the two runs above.
It was a Fedora 45 Cloud VM (7 vCPUs, 12 GiB, kernel 7.2.11, Incus 6.23, rpm 6.1.0, dnf5 5.4.6, git 2.56.1, QEMU 11.1.3) in an isx VM on the same workstation.
`main` drops the flushes of a build's package installs itself since #2892, so isx was a JVM build of `main` at 51e3eeff0 with that step taken out (`GuestFlushes.beforeTransaction` returning at once), and the bench's own preload alone decided each mode.
In a VM that preload reaches the commands the agent runs, as isx's own does.
The repository cloned was a bare clone of a quarkus checkout holding its `main` alone, 319 MiB, so these clones are smaller than the 614 MiB ones above.
Medians of 3 runs, in seconds, the build or clone plus `sync -f` on the pool; each range is the lowest and highest of the three:

| step | type | with flushes | with `eatmydata` | saved |
|---|---|---|---|---|
| build | container | 179.36 (178.58 to 218.50) | 62.26 (61.42 to 75.32) | 117 |
| build | VM | 974.04 (926.12 to 977.15) | 723.67 (705.79 to 742.91) | 250 |
| clone | container | 21.04 (20.39 to 21.22) | 20.49 (20.42 to 21.27) | 0.6 |
| clone | VM | 42.70 (40.15 to 110.66) | 44.87 (38.84 to 70.08) | -2.2 |

The clone columns are Git's default flushes and `core.fsync=none`.

What this does not cover: VM builds on a block pool or on `poor`, and a real slow disk rather than an emulated one; a Mac is in the next section.

### A whole template build on a Mac

**On a Mac, dropping the guest's flushes saved nothing measurable on a whole `tpl-java` chain: 21.2 s with the preload, 21.1 s without.**
The dnf steps were faster with it, but the step that sets it up and slower starts of a template from its parent took back what they saved, so on this Mac the rule buys nothing and costs nothing.
- **The dnf steps saved about 2 s of 13.4:** `tpl-dev`'s install took 1.67 s with the preload and 2.39 s without, and `tpl-java`'s 9.82 s and 11.04 s.
- **Setting the preload up cost 0.36 and 0.41 s** ("Preparing package installs", once per template that installs packages).
- **Starting a template from its parent took about 0.9 s longer in three of the six starts with the preload, and in none of the six without** (1.22 to 1.34 s against 0.29 to 0.43 s).
  Why is not measured here; the flush that replaces the dropped ones runs before the build stops and took 0.03 to 0.11 s.
- **The Mac's disk is fast:** an Apple internal SSD, with the pool a btrfs file on isx's data disk inside the VM, so this row is the fast-disk case, like "Guest flushes during a template build, on a fast NVMe", not the slow-disk one the rule is for.

Measured on 2026-12-13 on the Mac runner: a Mac18,5 (Apple M6, 12 cores, 16 GiB), macOS 27.2.1, its internal SSD, isx's VM at 2 vCPUs and 6553 MiB with appliance 0.6.4, nothing else running.
isx was two native builds of this branch, its CLI as at 857ebecd1: A as it is, B with `GuestFlushes.beforeTransaction` returning at once; B's logs had no "Preparing package installs" and A's had two per chain.
The VM and the proxy were A's in both; only the CLI differed.
Each run deleted `tpl-java`, `tpl-dev` and `tpl-minimal` and ran `isx build tpl-java --with-parents --yes`, after one warm-up build that filled the DNF cache, alternating A and B.
Totals are wall time over 8 runs each; the step times are from 3 runs each with every output line timestamped, since isx prints a step's time only from 2 s.
Medians in seconds; each range is the lowest and highest of the runs:

| | with flushes (B) | with the preload (A) |
|---|---|---|
| chain, 8 runs | 21.1 (20.4 to 22.4) | 21.2 (19.8 to 22.8) |
| `tpl-dev` package install | 2.39 (2.39 to 2.41) | 1.67 (1.62 to 1.69), plus 0.36 to set up |
| `tpl-java` package install | 11.04 (11.02 to 11.21) | 9.82 (9.74 to 9.88), plus 0.41 to set up |
| starting from the parent, both | 0.29 to 0.43 | 0.30 to 1.34 |

What this does not cover: a Mac with a slow disk, and VM builds, which isx on macOS does not make.

### Flushes of a build's user-run steps (issue #3366)

**An npm install and a Maven `dependency:go-offline`, the two kinds of prime the issue expected a gain on, made no flush call at all.**
- **npm 10.9.9 installed 672 MiB in 32,907 files with no `fsync`, `fdatasync`, `syncfs`, `sync`, `sync_file_range` or `msync`.**
  It opened 53,685 files and none with `O_SYNC` or `O_DSYNC`, the flags libeatmydata also strips.
- **Maven 3.10.3 resolved 398 MiB in 5,832 files with none either**, and none of its 18,353 opens asked for synchronous writes.
- **A `git clone --no-local` of the same Maven repository made 3 `fsync` calls**, which "Git clones on the same disks" above measured to cost a large clone well under a second on most disks, and about 6 s on `poor` with a block pool.
- **`su - agentuser` itself made 3 `fdatasync` calls**, but `su` runs as root, so a build's preload already reaches it.

So a preload passed on to the user-run steps has nothing in these primes to skip, only a clone's three flushes, so the slow-disk rows it was to be timed on could show only those and its overhead.

Measured on 2026-12-19 in a copy of a built template, with `strace -f -c -e trace=fsync,fdatasync,syncfs,sync,sync_file_range,msync` around each command run as `agentuser` through `su -`, and `strace -f -e trace=open,openat,openat2` for the opens, with `~/.m2`, `~/.npm` and `node_modules` deleted first.
The commands were `npm install` in the `deck` directory of Sanne/isx-presentations at cbcc08e (branch `deck-animations`), which is `tpl-isx-presentation`'s prime, and `mvn -B -q dependency:go-offline` in apache/commons-lang at 54dd09a3a.
The guest was Fedora 45 with Node 22.23.4, git 2.56.1 and strace 7.3, in an Incus 6.23 container on a Fedora 45 VM (8 vCPUs, kernel 7.3.8) in an isx VM on the AMD Ryzen 9 9950X3D2 workstation.
A count does not depend on the disk, so this holds for the slow disks as well.
What this does not cover: `idea-backend`'s `run_as_user` steps, which write a few small files and unzip a plugin, and primes of other tools, such as Gradle, pip or cargo.

## A branch's first reads under `relatime` and `noatime`, on emulated slow disks (issue #2860)

**Mounting a branch's root `noatime` saves its first build 5 to 10 MiB of pool writes, and no build time that this setup can measure.**
- **`relatime` gave about 2,100 files a new read time on every first build, and `noatime` none.**
  That is 2,123 and 2,120 files in a container, on `sata` and `poor`, and 2,152 in a VM, the same count in every run.
- **The writes those read times cost are small.**
  In a container the pool's device took a median of 13 MiB under `relatime` and 3 MiB under `noatime` on `sata`, and 12 against 7 MiB on `poor`.
  In a VM it took 64 or 65 MiB against 59 or 60 MiB, since the guest's own flushes and journal write more.
- **The time did not move.**
  In a container every median was between 9.9 and 10.4 s, and each mode's range overlapped the other's.
  The VM medians went opposite ways on the two disks: `noatime` was 4 s slower on `sata` and 13 s faster on `poor`, within runs that spread about 20 s.
- **`sync -f` on the pool after a container's build took 0.37 to 0.42 s under `relatime`, against 0.14 to 0.15 s under `noatime`.**
  That is the one time the read times cost, under half a second, and only when something flushes the pool.

`relatime` gives a file a new read time when its read time is older than its last change or more than a day old.
The prepare dated every file under `/root`, `/usr` and `/opt` as read three days ago with `touch -a`, which also set each file's last change to that moment.
So every file was due a new read time by its last change alone, and the three days decided nothing.
An installed package's files are the same: rpm dates them as the package's build, and their last change is the install.
A template's other files are due too once it is more than a day old, so a branch of such a template likely sees as many updates.
In a container, the files its boot read had their new read time before the build started, so neither mode counted them or their writes.
A container whose root is `noatime` from its first moment would save those as well, so its rows understate that saving.

Measured on 2026-12-03 and 04 with `bench/slow-disk-build.sh tpl-java --atime --modes=none --disks=sata,poor --types=container,vm --runs=5`.
The host was a Fedora 45 Cloud VM (7 vCPUs, 12 GiB, kernel 7.2.11, Incus 6.23) nested in an isx VM on the AMD Ryzen 9 9950X3D2 workstation.
It was set up as in the section above, with the pool btrfs straight on the dm-delay device.
Each row branched one prepared instance with 4 CPUs and 8 GB, and remounted the branch's root `relatime` or `noatime` with a bind remount from inside the guest.
It then dropped the caches and ran an offline `mvn package` of a Quarkus 4.0.1 application (REST Jackson, Hibernate ORM Panache, the PostgreSQL driver, OpenAPI).
A VM there is nested three levels deep, so its build took about 13 times a container's, and its rows say nothing about a VM's speed.
`tpl-java` installs gh, so `isx branch` needs a GitHub token, and the host's `config.yaml` held a placeholder token with a fixed name and email (the script's header).
The build's memory peak was 750 to 885 MiB in a container and about 1 GiB in a VM, in both modes.
Medians of 5 runs; the total is the build plus `sync -f` on the pool, in seconds, and written is what the pool's device took over both, in MiB:

| disk | type | `relatime` total | `noatime` total | `relatime` written | `noatime` written |
|---|---|---|---|---|---|
| `sata` | container | 10.35 (10.10-11.25) | 9.88 (9.43-10.95) | 13 | 3 |
| `poor` | container | 10.20 (10.01-10.95) | 10.40 (10.03-12.12) | 12 | 7 |
| `sata` | VM | 133.81 (124.32-140.70) | 137.82 (122.97-143.62) | 65 | 60 |
| `poor` | VM | 135.89 (126.77-142.10) | 123.05 (118.98-137.15) | 64 | 59 |

`noatime`'s writes split into two groups: 3 MiB in some runs and 7 to 9 MiB in others, in a container on both disks, which the median hides.

## A container's boot under a guest unit and a mount hook for `noatime` (issue #3026)

**A liblxc mount hook that remounts a container's root `noatime` before its init leaves none of the files its boot reads with a new read time, and halves the pool writes of that boot.**
- **The guest unit of #3023 left about 250 of the 359 files a boot read with a new read time.**
  187 of them were in `/usr/lib/systemd` and 9 in `/etc/systemd/system`: the unit files systemd loads before any unit runs, so no unit in the guest can avoid them.
- **With the unit, the boot wrote as much as with no remount at all.**
  The pool's device took a median of 7.7 MiB with no remount, 8.2 MiB with the unit and 3.7 MiB with the hook.
- **The hook cost about 4 ms per start.**
  From `incus start` to the first `incus exec true` that answered, the median was 193 ms without it and 197 ms with it (40 alternating runs each; p25 189 and 194, p75 198 and 204).
  That is the host running `sh` and `mount` once.

Medians of 7 runs in alternating order; the range is the lowest and highest run:

| root | files read anew | written during boot (MiB) |
|---|---|---|
| `relatime`, no remount | 359 (359-359) | 7.7 (7.4-8.2) |
| the unit of #3023 | 248 (244-256) | 8.2 (7.5-8.5) |
| the mount hook | 0 (0-0) | 3.7 (3.6-4.0) |

Each run copied a stopped instance of `tpl-minimal` whose files under `/root`, `/usr`, `/etc` and `/opt` were dated as read three days ago, with a mark set, as `bench/slow-disk-build.sh --atime` prepares them.
It started the copy, waited for `systemctl is-system-running` to say `running`, ran `sync -f` on the pool and read the pool device's written bytes from `/proc/diskstats`.
The files were counted from the host with the script's `find -anewer` over the mark.
Measured on 2026-12-11 on a Fedora 45 KVM guest (8 vCPUs, 15 GiB, kernel 7.3.8, Incus 6.23, liblxc 7.0.0), the pool btrfs on a loop file mounted `noatime` as `isx init` makes it.
The unit's template was built from #3023's head (90e233dff), the others from `main` (fe61976a7) with the hook set on the instance's `raw.lxc`.

## Branch setup: the static address (issue #801)

A branch's setup script used to wait for systemd-networkd to configure the static address isx had already written into `/etc/systemd/network/10-eth0.network`.
Measured on 2026-11-06 on `main` @ `7c01a242` with base image `fedora-45-v1` (systemd 262.1, iproute 7.0.0), Incus 6.23 on a btrfs pool, in a KVM guest with 8 vCPUs, `tpl-minimal`; medians, with the range in brackets:

| What | Waiting for networkd | Applying the file with `ip` |
|---|---|---|
| Guest uptime at the first exec / at the default route | 0.08 s / 0.235 s [0.22–0.29] | – |
| `incus start` return to address and default route (n=10) | 252 ms [239–276] | 56 ms [52–66] |
| Branch setup exec, `bench/trace-branch.sh` | 283 ms [229–297] (n=20) | 83.5 ms [75–89] (n=10) |
| `isx branch` to prompt, JVM | 1448 ms [1323–1543] | 1244 ms [1217–1317] |

- **The wait was boot ordering.**
  networkd is ordered after `systemd-udevd` and was active about 226 ms into boot.
  The script's `systemctl start systemd-networkd` failed at once in 10 of 10 runs, since D-Bus is not up at the first exec.
- **networkd adopts what `ip` set only when it is identical** (`ip -ts monitor address route`, five runs per variant).
  With plain `ip addr replace` and `ip route replace default`, it deleted and re-added the address (0.20 ms) and the route (0.35 ms).
  With `brd +` on the address and `proto static` on the route, it deleted neither, in 5 of 5.
- **`raw.lxc` with `lxc.net.0.ipv4.*` was as fast (50 ms) and was rejected.**
  With an extra NIC device the address landed on `eth1` as well, and with the NIC masked (airgap) the start failed.
- **VMs have nothing to gain.**
  DHCP gave the reserved address about 1.5 s before `incus-agent` was up, so their first exec already sees it.
- **A cold start won its race by little.**
  A native `isx shell` of a stopped container handed over at uptime 0.27–0.29 s, against the route at 0.22–0.29 s, so its probe now applies the address too.

## Branching after a bulk delete: the btrfs cleaner (issue #2061)

A branch made soon after many instances were deleted can take seconds where it took a fraction of one.
isx makes the same Incus requests either way, and the extra time is all in Incus's copy, the btrfs snapshot.
Measured on 2026-11-10 in a KVM guest (8 vCPUs, 15 GB, kernel 7.3.1, btrfs-progs 7.1, Incus 6.23), on the `cow` pool in a loop file.
The source was a running instance of `tpl-minimal` filled to 2.7 GiB (200,000 small files and one 1.5 GiB file).
Each series made 20 copies of it, deleted them with `incus delete -f`, then timed `incus copy` of the same source every 2 s.

| Pool | `incus copy` while the cleaner works | Cleaner time for 20 |
|---|---|---|
| qgroups off | 0.11–0.14 s, flat | under 6 s |
| Simple quotas (`btrfs quota enable --simple`) | 0.11–0.13 s, flat | about 10 s |
| Full qgroups, `commit=30` | 0.15 s, then **4.5–6.4 s** for each copy from t+11 s to t+147 s | about 140 s |
| Full qgroups, `commit=300`, first run | 0.15–0.33 s for 153 s; the cleaner had not started | not reached |
| Full qgroups, `commit=300`, second run, one copy every 10 s | 0.67–6.0 s from t+10 s to t+96 s | about 105 s |
| Full qgroups, `commit=30`, a 116 MiB source | 0.13–0.22 s, flat | about 2 s |

- **The cause is full qgroup accounting in `btrfs-cleaner`.**
  A delete returns at once, and the cleaner frees the subvolume's tree later.
  With full qgroups it accounts every extent the subvolume shared with its source, holding the transaction a new snapshot must commit.
  During the window `btrfs-cleaner` used 100% of one CPU and `commit_stats` showed commits of up to 11.8 s.
  With qgroups off or simple quotas the same series had no window at all.
- **It scales with the deleted data and with how many copies share it.**
  20 copies freed in about 7 s each; a backlog of 70 took 663 s to drain, about 9.5 s each, and an `incus copy` started meanwhile waited behind it for minutes.
  A copy of a small source costs little to free, which is why the window is easy to miss on `tpl-minimal`.
- **isx's root `size` is what turns full qgroups on.**
  The pool had no quotas until the first `isx branch`, whose 100GB root `size` makes Incus run `btrfs quota enable`, in full mode.
  A plain `incus copy` of an instance with the `size` re-enabled them after `btrfs quota disable`.
- **`commit=300` does not remove the window, and its start is unpredictable.**
  In one run the cleaner had not started 153 s after the deletes, with a copy every 2 s; in the next it started within 10 s.
  Every isx loop pool has these scratch options, so the window comes sooner or later all the same.
- **Simple quotas would avoid it but cost the referenced column.**
  Under simple quotas a subvolume's referenced bytes count only what it wrote since quotas were enabled.
  Every template read 0 and the source only its 236 KiB of later writes, so `BtrfsUsage` would report no template's weight.
  That was a pool switched to simple mode over existing data; on a scratch pool enabled in simple mode from the start, a template and a branch read 104 MB and 21 MB, what each wrote (2026-11-14).
- **What isx did first:** `isx doctor` reports a backlog as a note when the pool uses full qgroups, from the `qgroup show` read `BtrfsUsage` already makes.
  It counts the qgroups btrfs-progs paths as `<under deletion>`.
  A freed subvolume's qgroup stays until a later commit, up to 300 s with `commit=300`, with its referenced bytes unchanged and pathed `<stale>`, so a missing subvolume alone would report a backlog already gone.
  `sudo btrfs subvolume sync <pool>` waits for the backlog.

### Threshold 0 and a settle after each delete (2026-11-14 to 2026-11-16)

isx now sets the pool's `drop_subtree_threshold` to 0 before a delete and settles the pool after it (design/storage.md "isx has btrfs skip that accounting").
Same KVM guest and kernel, Incus 6.23, the `cow` loop pool with `commit=300`, the same 2.7 GiB source (here 200,000 files of 4 KB and one 1.5 GiB file).
Each series made N copies with `incus copy`, deleted them, forced a commit, then timed `incus copy` every 2 s.

| Series | `incus copy` while the cleaner works | Freed after |
|---|---|---|
| 20 deleted, threshold 3 | 0.24 s, then **5.0–9.2 s** for each copy until t+150 s | 154 s |
| 20 deleted, threshold 0 | 0.12–0.17 s, flat, for 150 s | at once |
| 70 deleted, threshold 3 | 0.43 s, then up to **23.7 s**; 6 copies in 120 s | 957 s |
| 70 deleted, threshold 0, rescan started at once | 0.12–0.16 s, flat; the rescan finished within the 60 s | at once |

- **Threshold 0 leaves the accounting inconsistent, and btrfs then enforces no qgroup limit.**
  On a scratch loop file, a subvolume limited to 120M took a 200 MB write while the flag was set.
  A rescan clears it; on this pool, one took 0.5 s, and branches made during one were not slowed.
- **Without a settle, the flag appears minutes later, when nobody looks.**
  Three copies deleted at threshold 0 stayed consistent, still waiting to be freed, until t+300 s, and were marked inconsistent at t+330 s, at the periodic commit.
- **The settle is cheap.**
  For one delete, forced commit, `subvolume sync`, `quota rescan -W`, a second commit and the rescan start took 0.06–0.07 s together, five sudo calls.
  For 20 and 70 deletes, the commit took 0.04 and 0.09 s and the cleaner 1.0 and 2.0 s, then the rescan 0.5 s.
- **A rescan that overlaps the cleaner is undone.**
  20 `isx destroy` in a row, each settling without waiting for the previous rescan, ended inconsistent: the kernel logged `qgroup scan completed (inconsistency flag cleared)` and, 16 ms later, `qgroup marked inconsistent, to be deleted qgroup 0/393 has non-zero numbers`.
  With the wait and the second commit, the same 20 took 0.61–0.67 s each, the accounting read consistent within a second of the last, and stayed so after another commit; copies then took 0.12–0.13 s.
- **The settle puts the threshold back.**
  With the old value written back once the cleaner is done, 20 `isx destroy` took 0.66–0.72 s each, the pool read threshold 3 and consistent after them, and copies took 0.12–0.13 s.
  Three plain `incus delete` after that were traced as before: still being freed, and consistent.
- **A delete must not cancel the previous delete's rescan (2026-11-20).**
  Another KVM guest, kernel 7.3.1, Incus 6.23, a 2.3 GiB source (200,000 files of 4 KB and one 1.5 GiB file), 20 started branches destroyed one `isx destroy` at a time.
  Each destroy's drop at threshold 0 marked the accounting inconsistent while the previous settle's rescan ran, which cancels it: the kernel logged `qgroup scan paused` 14 times.
  In one series the pool was then left reading `rescan operation running` with no rescan behind it, `inconsistent` 1, and every `btrfs quota rescan` refused with EINPROGRESS for over 7 minutes, until the pool was mounted again.
  `qgroup show` prints `rescan is running` rather than `inconsistent` then, so read the sysfs `inconsistent` flag and `btrfs quota rescan -s` instead.
  With the prepare step waiting for a running rescan, the same 20 logged 20 marks and 20 completed rescans, none paused, and ended consistent.
  The 20 took 58.5 s instead of 31.7 s, since each waits for the previous one's rescan, about 1.3 s on this pool.
  On this pool, deleting copies at threshold 3 (`incus delete`) made the next `isx branch` take 5.8–8.6 s for over 120 s; after the 20 `isx destroy`, 0.81–1.05 s from the first.

## Quarkus 4.0.0.CR1 against Beta3 (issue #2169)

Measured on 2026-11-12 in a nested isx instance (x86_64, 32 vCPUs), with Oracle GraalVM 25.0.4.1.1 and unprofiled native builds, base `main` at 8b8fd9b4 on Beta3 and head that commit with only the version bump.
Each figure is the median of alternated `bench/run.sh --skip-build` runs, per Hyperfoil phase: three pairs for `maven`, two for `npm` and five for `saturate`.
Superseded for size and startup by "Quarkus 4.0.0 against CR1" below, which did not measure throughput.
Its builds were unprofiled, so no figure here describes a release build; what is kept is what it found:

- **The intercepted HTTPS paths were unchanged.**
  `maven` and `npm` differed by less than run-to-run spread, in both directions (about 1,460 to 1,630 req/s at 8 and 64 connections on both).
- **The plain-HTTP ceiling was 1 to 4% lower on CR1** at 16 to 256 connections, in all five `saturate` pairs (about 92,000 against 93,000 to 96,000 req/s).
  Its p50 at 256 connections was 3% higher, in all five pairs.
  No proxy code changed and Vert.x and Netty were the same, so the likely cause is the unprofiled build's code layout; a profiled release build was not compared.
- **Memory and startup were unchanged.**
  Idle RSS was 66 MB on both, peak 110 MB under `maven` and 113 MB under `npm`; proxy startup was 260 ms, dominated by `bench/run.sh`'s 250 ms poll.
  The CLI's `--version` took a median 2.5 ms on CR1 and 2.6 ms on Beta3, over 300 runs each.
- **Size:** the proxy was 832 KiB smaller (104,664,400 bytes against 105,516,368), as Netty's DNS resolver left it; the CLI was the same size.

## Quarkus 4.0.0 against CR1 (issue #2377)

Measured on 2026-11-19 in a KVM isx instance (x86_64, 8 vCPUs), with Oracle GraalVM 25.0.5.0.3 and unprofiled native builds.
Base is `main` at 8b5d05c7 on CR1, head the same tree with only the version bump, which keeps every library version CR1 manages.
Both builds received the same `native-image` arguments, compared word by word from the build logs.

| Binary | CR1 bytes | 4.0.0 bytes | Reachable types / methods, CR1 | 4.0.0 |
|---|---|---|---|---|
| CLI | 40,832,120 | 40,897,656 | 14,156 / 71,991 | 14,158 / 71,992 |
| Proxy | 106,958,160 | 106,892,624 | 13,481 / 72,955 | 13,477 / 72,956 |

- **The sizes are unchanged, within the noise of a rebuild.**
  Each binary moved by 64 KiB, in opposite directions.
  Two builds of the proxy that reached the same 72,956 methods differed by 128 KiB in their `-O3` code area, so a 64 KiB delta tells nothing.
  Reachable types are as noisy: a second build of the final commit reached 14,156 types in the CLI and 13,480 in the proxy, with the same methods and sizes to the byte.
- **Dropping the event-bus substitution changes nothing measurable.**
  Built without it, the 4.0.0 proxy reached the same types and methods, since Vert.x 5's `SerializableCodec` reads through `SerializableUtils.fromBytes`, which the remaining substitution already cuts.
- **Startup is unchanged.**
  It was measured in a quiet window, with the binaries above and no other build, test or benchmark running on the host.
  The two versions ran alternately, and each comparison ran twice with the order swapped; each cell gives both runs.

| Startup | CR1 | 4.0.0 |
|---|---|---|
| CLI `--version`, median of 300 | 7.16 / 7.13 ms | 7.14 / 7.12 ms |
| CLI `--help`, median of 300 | 5.43 / 5.44 ms | 5.44 / 5.45 ms |
| Proxy, process start to `/health` 200, median of 20 | 22.9 / 22.7 ms | 22.7 / 22.7 ms |

- **The differences are smaller than the spread of one binary.**
  The CLI runs' p10 to p90 spread was about 0.4 ms, against at most 0.04 ms between any two medians of one row.
- **How the proxy was timed.**
  It was started directly (`isx-proxy --gateway-ip <bridge>`), as `bench/run.sh` does, but `/health` was polled every 2 ms rather than every 250 ms.
  So these figures are far below the 260 ms recorded for CR1 against Beta3, which the 250 ms poll dominated.
- **Why the CLI figures are above CR1's recorded 2.5 ms.**
  That 2.5 ms was measured on another box, so only the two columns of this table compare with each other.
  `--version` also asks the local Incus daemon for its version, which is why it costs more than `--help`.
  `--help` asks the daemon nothing, which is why `bench/run.sh` uses it.
- **Throughput was not measured.**
  The libraries it depends on did not change from CR1.

## Upstream responses off their connection's event loop (issue #2176)

Measured on 2026-11-12 in a Linux container box (x86_64), Vert.x 5.2.3, NIO transport.
The question was whether Vert.x's own stream queue can pause an HTTP/1.1 client connection and lose the tail on close, as a paused response did in #2088.

| Setup | Answer | Lost |
|---|---|---|
| Plain Vert.x, request on another loop than its pooled connection, handler idle | 20 chunks, then close | 1 of 50 |
| Same, handler busy 200 µs per chunk | 20 chunks, then close | 50 of 50 |
| Same, handler busy 20 µs per chunk | 2000 chunks, then close | 0 of 50 |
| The proxy, as built (one MITM listener) | 20 chunks, then close, on a reused connection | 0 of 600 |
| The proxy with a second listener instance on another loop | same | first loss at download 26 |

The 2000-chunk case loses nothing on NIO because Vert.x turns auto-read off once 8 messages are pending, so the close is read only after the queue drains.
Across the proxy's unit tests (965 tests, 433 HTTP/1.x responses held by `ResponseHold`) no response ran off its connection's loop.

## Native socket transport (issue #475)

Measured on 2026-11-13 in a Linux container box (nested Incus 6.23), x86_64, 32 CPUs, kernel 7.3.3, with no other work on the host.
Three native proxies were built with Oracle GraalVM 25.4, `-O3 -march=haswell`, G1, and no PGO.
`nio` is `main` at `da960615`, `epoll` adds `netty-transport-native-epoll` with `quarkus.vertx.native-transport=if-available`, and `uring` adds io_uring on top with `native-transport-type=io-uring`.
`bench/run.sh` ran them interleaved, `maven` three times each and `saturate` twice each, and every run had 100% 2xx.
The raw runs are in [bench/data/proxy-transport-2026-11-13.json](../../bench/data/proxy-transport-2026-11-13.json).

`maven`, median req/s, with p50 / p99 in ms:

| Users | nio | epoll | uring |
|---|---|---|---|
| 8 | 1653 (4.4 / 9.9) | 1797 (3.9 / 8.1), +9% | 2480 (3.2 / 5.6), +50% |
| 32 | 1744 (18.2 / 22.4) | 1802 (17.6 / 24.0), +3% | 2539 (12.4 / 15.8), +46% |
| 64 | 1577 (40.1 / 46.7) | 1813 (35.1 / 40.9), +15% | 2545 (24.9 / 28.3), +61% |

`saturate`, median req/s:

| Users | nio | epoll | uring |
|---|---|---|---|
| 16 | 96,735 | 98,961 (+2%) | 102,704 (+6%) |
| 64 | 97,536 | 100,462 (+3%) | 103,687 (+6%) |
| 128 | 96,649 | 100,443 (+4%) | 102,590 (+6%) |
| 256 | 95,735 | 99,750 (+4%) | 102,753 (+7%) |

- **Size:** 104,140,112 bytes for `nio`, 106,696,016 for `epoll` (+2.5%) and 107,744,592 for `uring` (+3.5%).
- **Memory on `maven`:** idle RSS 66, 68 and 70 MB, and peak RSS 110, 110 and 119 MB, for `nio`, `epoll` and `uring`.
- **Startup:** 260 to 274 ms for all three.
- **Spread:** runs of one binary agree within 1.5% for `uring` and within about 10% for `nio`.
- **Not measured:** kqueue on macOS (measured since, below), aarch64, and the release toolchain with its PGO profile.

The proxy took epoll, and the current direction is epoll for now, with io_uring not pursued (design/proxy.md "The socket transport: epoll on Linux").

### kqueue on macOS (issue #2215)

Measured on 2026-11-13 on the Mac runner: a Mac mini with Apple Silicon (Mac18,5), macOS 27.2, the isx VM under vfkit with 2 CPUs, and nothing else running.
Two native proxies were built with Oracle GraalVM 25.4 and no PGO, both from branch `issue-2215-kqueue-measured` at `3d0fec256` on the bot's fork (base `main` at `4d1ff50c`).
`kqueue` adds `netty-transport-native-kqueue` (`osx-aarch_64`) with `quarkus.vertx.native-transport=if-available`, and `nio` is the same tree with that profile switched off.
`nio2` is a byte-identical copy of `nio`, run as a noise control.
`bench/run.sh` ran them interleaved, `maven` three times each and `saturate` twice each, with Hyperfoil on the host.
Every run had 100% 2xx, and each proxy's startup line named the transport it ran on.
The raw runs are in [bench/data/proxy-transport-macos-2026-11-13.json](../../bench/data/proxy-transport-macos-2026-11-13.json).

`maven`, median req/s with the three runs, then p50 / p99 in ms:

| Users | nio | nio2 | kqueue |
|---|---|---|---|
| 8 | 1063 (1067, 1063, 1060), 7.4 / 13.8 | 1065 (1065, 1053, 1071), 7.3 / 13.8 | 1076 (1076, 1076, 1074), 7.3 / 13.6, +1.3% |
| 32 | 1076 (1081, 1076, 1067), 29.0 / 57.1 | 1078 (1078, 1062, 1082), 29.0 / 56.9 | 1082 (1081, 1082, 1084), 28.7 / 56.4, +0.6% |
| 64 | 1066 (1067, 1066, 1063), 59.0 / 95.4 | 1067 (1069, 1064, 1066), 59.0 / 100.1 | 1080 (1081, 1080, 1078), 58.2 / 111.7, +1.3% |

`saturate`, median req/s:

| Users | nio | nio2 | kqueue |
|---|---|---|---|
| 16 | 22,095 | 22,033 | 22,146 (+0.2%) |
| 64 | 22,041 | 22,031 | 22,104 (+0.3%) |
| 128 | 22,055 | 22,019 | 22,093 (+0.2%) |
| 256 | 22,089 | 21,995 | 22,119 (+0.1%) |

- **Throughput on `maven`:** kqueue is 0.6 to 1.3% ahead, and the gain is consistent.
  At 8 and at 64 users every kqueue run beats every `nio` and `nio2` run, while kqueue's own runs agree within 0.3%.
  At 32 users the ranges overlap.
- **Throughput on `saturate`:** 0.1 to 0.3% ahead, within the spread of the two NIO copies.
- **Latency:** p50 is the same or slightly lower on kqueue. p99 at 64 users is 111.7 ms against 95.4 ms, but the `nio` runs' p99 there range from 93.8 to 115.3 ms and those of `nio2` from 91.2 to 110.6 ms, so the tails overlap.
- **The load does not scale with users:** `maven` stays near 1,070 req/s from 8 to 64 users, at about 670 MB/s, and only the latency grows. What bounds it was not measured. Whatever it is, the socket transport is a small part of it on this Mac.
- **Size and memory:** 83,331,048 bytes for `nio` and 84,356,216 for `kqueue` (+1.2%). Idle RSS is 45,392 against 47,104 KiB, and peak RSS on `maven` 75,184 against 77,104 KiB (`ps` on macOS). Startup is 293 against 296 ms.

kqueue stays off on macOS, and the proxy there runs on NIO as before (design/proxy.md "The socket transport: epoll on Linux").
The gain is real but about 1%, and epoll's on Linux was 3 to 15%.
Against it stands what enabling kqueue takes in a native image, where Quarkus does nothing for kqueue as it does for epoll:
- The JNI library (`META-INF/native/libnetty_transport_native_kqueue_aarch_64.jnilib`) has to be listed in `quarkus.native.resources.includes`. Without it the library is not in the image, and the proxy logs that it fell back to NIO.
- With the library in but no JNI metadata, startup does not fall back: Vert.x's check for kqueue throws `NoClassDefFoundError: io/netty/channel/kqueue/KQueueStaticallyReferencedJniMethods`, and the proxy exits.
  The metadata measured here is kept in [bench/data/proxy-kqueue-reachability-metadata.json](../../bench/data/proxy-kqueue-reachability-metadata.json).
  It was recorded with the native-image agent over the bind and TLS tests, and is conditioned on `io.netty.channel.kqueue.Native`.
  It would go in `proxy/src/main/resources/META-INF/native-image/dev.incusspawn/incus-spawn-proxy/reachability-metadata.json`, which needs `git add -f`, because `.gitignore` excludes `META-INF/`.
- That metadata must keep up with Netty's native code. If a Netty upgrade made it stale, the proxy would exit at startup on every Mac instead of falling back to NIO.

## Java deserialization in the native images (issue #458)

Measured on 2026-11-12 on `main` at `8c671fb4` (Quarkus 4.0.0.CR1, Vert.x 5.2.3), Oracle GraalVM 25.4 (JDK 25.0.4), x86_64, the proxy at `-O3 -march=haswell`, built with `-H:+PrintAnalysisCallTree`.

| Proxy build | Binary bytes | Reachable methods | `ObjectInputStream.readObject0` reachable |
|---|---|---|---|
| `main` (JCEKS `engineLoad` and Vert.x substitutions) | 104,533,328 | 70,806 | yes, through `JceKeyStore.engineGetKey` |
| + JCEKS `engineGetKey` substitution | 104,140,112 | 70,440 | no |
| + JCEKS `engineGetKey`, without the Vert.x substitutions | 104,467,792 | 70,782 | yes, through `Checker.copySerializable` |

So the `engineGetKey` substitution saves 393,216 bytes (384 KiB) and 366 methods, and the Vert.x substitutions save 327,680 bytes (320 KiB) and 342 methods once it is in.
The CLI binary is 39,652,472 bytes with or without the new substitution, and `readObject0` was already unreachable there.
In the GraalVM 25.5 builder image (`25i5-ol10`), the proxy fails the `readObject0` gate on `main` through the same JCEKS path and passes it with the substitution; the CLI passes it either way.
A hello world with no metadata fails `-H:AbortOnTypeReachable=java.io.ObjectInputStream` on both 25.4 and 25.5, which is why the gate names a method.
A stock `quarkus-vertx-http` app on CR1 loses 327,680 bytes and 375 methods when both the JCEKS and the Vert.x paths are cut.
With the Vert.x substitutions alone its binary keeps the same size and loses one method, because JCEKS keeps the reader in (#529).

## Virtual-thread pollers (issue #2129)

Measured on 2026-11-13 in a Linux VM box (8 vCPUs, AMD Ryzen 9 9950X3D2, kernel 7.3.1, load 0.00 at the start), with nothing else running on the host.
Both binaries are native CLIs from Oracle GraalVM 25.4 (JDK 25.0.4) from the code of a9be9a8b (built at 4957a309, whose main code differs from it only in comments), `-Os`, unprofiled.
`isx-ctl` is that commit with `VirtualThreadPollers.usePlatformThreads()` disabled, so the JDK's Linux default (`VTHREAD_POLLERS`); `isx-fix` is the commit as it is (`jdk.pollerMode=1`).
Each ran `isx ssh-proxy x` against the fake Incus of `bench/poller-mode.sh`, which answers the exec and its websockets at once, under hyperfine with 20 warmups.

| Runs per build | Build | Min | Median | p99 | Mean of runs under 1 s | Runs over 1 s |
|---|---|---|---|---|---|---|
| 300 | `isx-ctl` | 4.9 ms | | | | 5025 ms |
| 300 | `isx-fix` | 5.1 ms | | | | none |
| 1000 | `isx-ctl` | 5.0 ms | 5.4 ms | 6.8 ms | 5.5 ms | none |
| 1000 | `isx-fix` | 5.0 ms | 5.6 ms | 7.5 ms | 5.7 ms | none |
| 3000 | `isx-ctl` | 4.8 ms | 5.4 ms | 6.7 ms | 5.5 ms | 5006, 5025 ms |
| 3000 | `isx-fix` | 5.1 ms | 5.5 ms | 6.5 ms | 5.6 ms | none |
| 10000 | `isx-ctl` | 4.8 ms | 5.4 ms | 7.2 ms | 5.5 ms | 2006, 2006, 5026 ms |
| 10000 | `isx-fix` | 5.0 ms | 5.5 ms | 7.2 ms | 5.6 ms | none |

The 300-run pass kept only hyperfine's summary, so its median and p99 are not recorded; its `isx-fix` maximum was 25.5 ms.
Its one `isx-ctl` stall is read from the mean: 22.3 ms over 300 runs leaves room for only one run of 5 s.
Both builds also had runs of 10 to 30 ms, 71 and 68 of the 10,000, so the mode does not change those.

- **Cost:** platform pollers add about 0.1 ms to a run, on a median of 5.4 ms.
- **Stalls:** the default mode stalled in 6 of 14,300 runs and platform pollers in none of 14,300.
  Were the mode irrelevant, all six falling in one build would happen with a chance of 1 in 32.
- **What ended them:** each stall lasted a timer's length.
  The 5 s ones are `OutputDrain`'s ceiling, which ends a drain only while a reader has not taken a close frame already in its socket.
  The 2 s ones are the stdin forwarder's `join(2000)` in `IncusApi.execWebSocket`.
  So in both a virtual thread waiting on a socket was not woken before a timer gave up on it, the same thing CI showed for 30 s (design/native-image.md "Socket wakeups come from platform threads").

### Stalls by CPU count

Measured on 2026-11-13 in a Linux box with 32 CPUs (AMD Ryzen 9 9950X3D2, kernel 7.3.3), native CLIs from Oracle GraalVM 25.0.5, unprofiled.
The build is 8d489502 with one addition, an environment variable that picks the poller mode, so one binary ran both modes.
Each run was `isx ssh-proxy x` against `bench/fake-incus-exec.py`, one after another, held to its CPUs with `taskset`; the fake Incus was not held.
A stall is a run over 1 s; every one lasted 2.0 s, the stdin forwarder's join.

| Poller mode | CPUs allowed | Runs | Stalls |
|---|---|---|---|
| default (`VTHREAD_POLLERS`) | 32 | 15,000 | 0 |
| default | 2 | 15,000 | 12 |
| default | 1 | 5,000 | 79 |
| default, a second pass | 1 | 5,000 | 42 |
| platform (`jdk.pollerMode=1`), by the variable | 1 | 15,000 | 0 |
| platform, 8d489502 unchanged | 1 | 15,000 | 0 |

- **Fewer free cores, more stalls:** the lost wakeup needs a sub-poller to wait for a CPU between two unparks, so the rate rises from none to about 1 in 80 as the cores go.
  Held to one CPU the native image still counted two processors, so it kept two carriers, which the stall needs.
- **JVM:** the JVM build with `-XX:ActiveProcessorCount=1 -Djdk.pollerMode=2` did not stall in 3,000 runs, six at a time.
- **At the stall:** the stdin forwarder is parked in `Poller.poll` reading its handshake reply, and its sub-poller is parked there too, with no permit and off the master poller's list.
  A build with tracing patched into `sun.nio.ch.Poller` and `java.lang.VirtualThread` (`-J--patch-module=java.base=<classes>` to the image builder) showed the order: the initializing thread's unpark, the master poller's unpark finding the permit set, one resume, then the park that never ends.

### On the Oracle GraalVM 25.6 line

Measured on 2026-12-21 in a Linux box with 32 CPUs (AMD Ryzen 9 9950X3D2, kernel 7.3.9), native CLIs from Oracle GraalVM 25.6.5.1 (JDK 25.0.5.1, taken from the `25i6-ol10` builder image), unprofiled, built from 5630f667a.
One build is that commit unchanged; the other adds an environment variable that picks the poller mode, which its threads confirmed: `MasterPoller` in the default mode, `Read-Poller` and `Write-Poller` in mode 1.
Each run was `isx ssh-proxy x` against `bench/fake-incus-exec.py`, one after another, held to its CPUs with `taskset`; the fake Incus was not held.
The platform-mode rows ran under hyperfine with 20 warmups, the default-mode rows under a loop that recorded each run's time and exit code, since a stalled run now fails.
The 1-CPU and 2-CPU default runs overlapped for part of their time, on separate CPUs.

| Poller mode | CPUs allowed | Runs | Stalls | Median of the other runs |
|---|---|---|---|---|
| default (`VTHREAD_POLLERS`), by the variable | 32 | 3,000 | 2 | 2.1 ms |
| default | 2 (CPUs 7 and 8) | 1,000 | 29 | 2.7 ms |
| default | 1 | 239 | 44 | 22.5 ms |
| platform (`jdk.pollerMode=1`), by the variable | 32 | 3,000 | 0 | 2.2 ms |
| platform, by the variable | 1 | 15,000 | 0 | 22.4 ms |
| platform, 5630f667a unchanged | 1 | 15,000 | 0 | 22.4 ms |

- **The default mode stalls more on 25.6 than on 25.0.5:** about 1 in 5 runs held to one CPU, 1 in 34 on two, and 2 of 3,000 on all 32, where 25.0.5 stalled in none of 15,000.
- **A stall now lasts 30 s and fails the command:** every one ended with `Error: Failed to open exec WebSocket`, the handshake of an exec socket never read before the transport's timeout, which is the symptom CI showed in #2129.
- **Platform pollers still stall in none:** 0 of 33,000 runs, and they cost nothing measurable here (2.2 against 2.1 ms on all CPUs, the same 22.4 ms on one).
- **Held to one CPU every run is about 20 ms slower in both modes,** so that cost is not the pollers'.
- **Decision:** `VirtualThreadPollers.usePlatformThreads()` stays; nothing in 25.6 fixed the lost wakeup.

## The launcher's machine stops at 248 held connections, on a Mac (issue #2031)

Measured on 2026-11-13 on the Mac runner (macOS 27.2, Mac18,5) by `appliance/launcher-on-mac.sh` with `isx-vm` of commit `695969b8`; the record is on PR #2197.
`appliance/measure-tunnel.sh` held event streams of the Incus API through the tunnel and sampled a request beside them.

| Connections asked for | Accepted | Still open at the end | Request on a new connection, median | On a kept connection, median |
|---|---|---|---|---|
| 0 | 0 | 0 | 0.288 ms | 0.116 ms |
| 200 | 200 | 200 | 0.310 ms | 0.119 ms |
| 400 | 248 | 0 | none answered | none answered |

After the 248th connection the framework stopped the machine: `isx-vm`'s last line is "the machine stopped: Internal Virtualization error. The virtual machine stopped unexpectedly."
`isx-vm` itself held 200 connections, which is 400 descriptors, so its own raised limit was not what ran out.
248 is 8 below 256, the number of descriptors macOS gives a process that launchd starts.
The framework runs the machine in such a process (`com.apple.Virtualization.VirtualMachine`), and that one holds a descriptor for each vsock connection.
So the reading is that it had 8 open anyway and no room for the 249th connection; its count was not read on the Mac that day.
Another project on the same framework reports that process limited to 256 descriptors, its machine stopping as leaked connections add up, and crash reports that name the descriptor limit (openai/tart issue 1410).
vfkit's row is empty: its tunnel stopped answering before the held connections were measured.

What follows is in design/macos-and-vms.md "The launcher's machine": the relays hold at most 192 connections to the guest at once.
What this does not show is how many descriptors the share of the home takes in that process; the next section has the first reading.

## The launcher's machine with 192 connections held, and after a sleep, on a Mac (issue #2031)

Two records on PR #2197, both by `appliance/launcher-on-mac.sh` on the Mac runner (Mac18,5).
The load was measured on 2026-11-14 with `isx-vm` of commit `69120c28` (macOS 27.2).
The sleep was measured on 2026-11-15 with `isx-vm` of commit `4012424c`, under isx 0.5.2 and its appliance (macOS 27.2.1).

**With the relays' limit the machine stays up.**
Asked to hold 400 connections, `isx-vm` held 192, kept them open, and the framework did not stop the machine.
vfkit has no rows here: its tunnel stopped answering before the held connections were measured.

| Connections asked for | Accepted | Still open at the end | Rows of `lsof` for the machine's process | Request on a new connection, median | On a kept connection, median |
|---|---|---|---|---|---|
| 0 | 0 | 0 | 17 | 0.287 ms | 0.115 ms |
| 150 | 150 | 150 | 167 | 0.298 ms | 0.122 ms |
| 400 | 192 | 192 | 209 | not measured | not measured |

Each held connection adds one row, so one descriptor in the machine's process.
The script counted every row of `lsof` that day, and those include the working directory, the program and each mapped file, which are not descriptors.
So 17 is an upper bound on what that process has open anyway, and the 8 inferred from the 248 is not disproved: 248 connections could not have been held beside 17 descriptors.
With 192 held, between 47 and 56 of the 256 are left.
Under isx, after an instance read one file of the home's share and with one connection held, the count was 26 rows for `isx-vm` and 42 for vfkit.
A day later, read after the sleep below, it was 26 and 49.
The script has counted descriptors only since (`open_descriptors`), under rows named "open descriptors", which no Mac has run yet.

**Under isx, a branch takes the same time with either program, within what three runs can show.**

| Under isx, median of three | vfkit | `isx-vm` |
|---|---|---|
| a branch to its prompt, 2026-11-14 | 387 ms | 455 ms |
| a branch to its prompt, 2026-11-15 | 349 ms | 342 ms |
| the destroy, 2026-11-14 | 696 ms | 720 ms |
| the destroy, 2026-11-15 | 737 ms | 686 ms |
| the API answers after `isx vm start`, 2026-11-14 | 3111 ms | 3128 ms |
| the API answers after `isx vm start`, 2026-11-15 | 12152 ms | 3118 ms |

The first record on that Mac had the branch at 442 ms under vfkit and 389 ms under `isx-vm`, so three runs give both orders.
Nobody looked into vfkit's 12 s start of 2026-11-15.

**After a minute of sleep the launcher ended the connections made before it, and the guest's clock stayed behind under both programs.**
Superseded where it says the launcher ends connections: since #2851 it keeps them ("The launcher's machine keeps its connections across a sleep, on a Mac").

| A sleep with 20 event streams held | vfkit | `isx-vm` |
|---|---|---|
| asleep for | 62 s | 62 s |
| of the 20, still open on the host after the wake | 20 | 0 |
| the API answers after the wake | 57 ms | 72 ms |
| the guest's clock less the host's, before the sleep | 0 s | -1 s |
| the guest's clock less the host's, 10 s after the wake | -59 s | -59 s |

`isx-vm` logged "woke after 59 s asleep, dropped 20 connections" and then "the guest's clock is not set: its agent on vsock port 1024 did not answer".
The cause was in the appliance and held for vfkit too: before #2293, `rcS` started `qemu-ga` on an address no guest has, so the agent exited at boot and nothing listened on that port (#2282).
That was confirmed on Linux, on the x86_64 appliance under QEMU with a vsock device: the host's dial to port 1024 is reset while the tunnel's port answers, and `qemu-ga` run by hand says "Failed to bind socket: Address not available".
The clock was read once, 10 s after the wake, so how long the guest stays behind before chrony steps it was not measured.

## The launcher's machine after a sleep, with the agent fixed, on a Mac (issue #2031)

Superseded where it says the launcher ends connections: since #2851 it keeps them ("The launcher's machine keeps its connections across a sleep, on a Mac").

One round of `bench/vm-launcher-compare.sh --sleep` on the Mac runner on 2026-11-18, recorded on the issue as stage 3's hop 4.
The new side was PR #2316 at `567336d9` built native (`0.5.3-dev.1+24`) with its appliance 0.5.3, whose `qemu-ga` listens since #2293; the old side was Homebrew's isx 0.5.2 under vfkit.

| A sleep with 20 event streams held | vfkit | `isx-vm` |
|---|---|---|
| asleep for | 63 s | 62 s |
| of the 20, still open on the host after the wake | 20 | 0 |
| the API answers after the wake | 37 ms | 40 ms |
| the guest's clock less the host's, before the sleep | -2 s | -2 s |
| the guest's clock less the host's, after the wake | -61 s | 0 s |

`isx-vm` logged "woke after 59 s asleep, dropped 20 connections" and then "set the guest's clock".
vfkit's tunnel had wedged earlier in the same round, and a vfkit VM outside a bench round set the clock within a second on #2282, so its -61 s is not a measure of `--timesync` alone.
One sample a side.

## The machine's idle memory under vfkit and under `isx-vm`, on one appliance, on a Mac (issue #2579)

Measured by the Mac runner on 2026-11-28 with `bench/vm-launcher-compare.sh --rounds=5`, twice, on an otherwise idle Mac on mains power (Mac18,5, 16 GiB, macOS 27.2.1).
Both sides were native development builds, so both booted the latest release's appliance, 0.6.0, and no start replaced the root disk.
The old side was `b0a562ab8`, the last commit before the launcher that builds, under vfkit 0.6.4; `1f41c9dcc` between it and `a41b5e10d` does not compile on its own.
The new side was PR #2721 at `711929319` under `isx-vm`.
The VM had 2 CPUs and 6.4 GB, and one instance of the Mac's own ran in it throughout.

**On one appliance, the machine process's idle memory is the same under both launchers, and `isx-vm`'s own process is 15 MB smaller.**

| Idle, five rounds a side, the second run | vfkit | `isx-vm` |
|---|---|---|
| The machine process's resident memory, median | 1156 MiB | 1168 MiB (+1%) |
| its range | 1134 to 1202 MiB | 1131 to 1239 MiB |
| The guest's memory in use (Incus's resources), median | 375 MiB | 370 MiB (−1%) |
| The launcher's own resident memory, median | 38 MiB | 23 MiB |
| The two processes together | 1194 MiB | 1191 MiB |

`footprint` charges the machine process about 810 MB, and guest RAM ("App-Specific Tag 1", 52 regions) is 97% of that on both sides.
Everything else it charges, malloc, page tables, stacks and the framework's own data, comes to about 23 MB, and agrees between the two sides to within a few hundred kB.
The resident figure above is about 330 MB more than the footprint, the same on both sides: `vmmap -summary` puts it in clean pages of shared code and data (`__TEXT` alone is 185 MB), which `ps` counts and `footprint` does not.
`vmmap` otherwise agrees: the same regions and the same sizes but for guest RAM.
So any difference is in which guest pages are resident on the host, not in what the launcher configures beside them.

Neither launcher gives the guest a memory balloon: vfkit adds one only for `--device virtio-balloon`, which isx never passed, and `isx-vm` has none.
Both attach the disks with the host's cache in front of them (`cachingMode: .cached`), and that cache is the host kernel's, not the machine process's, so it is not in these figures.
With no gap to explain, no launcher setting was changed.

**The first run's gap came from the bench, not the launchers.**
Its medians were 1180 MiB against 1322 MiB (+12%), with idle memory growing from 1.04 to 1.46 GiB across the run on both sides.
Three of vfkit's five rounds wedged its tunnel under the bursts, and those rounds could not destroy their probe instance.
Each probe left running started with the VM in every later round, three by the end, and the readings fit about 128 MB a probe, with `isx-vm` at +11 ± 15 MB once that is accounted for.
The second run, the one in the table, destroyed such a probe before the idle reading (`leftover_probes`) and recorded how many instances ran at it (`idle_instances`).

Memory a guest has touched stays resident on the host under both launchers until the VM stops.
The two `isx-vm` rounds of the second run that destroyed vfkit's leftover probe just before their reading are its two highest, 1229 and 1239 MiB against 1131 to 1168 MiB for the other three.
So the bench now also starts the VM again after it destroys a leftover probe, before the reading; that was not part of either run.
The framework's balloon offers no free page reporting, and a lower balloon target at first hands back only a small part of such memory; over cache the guest had freed, it hands back more once macOS runs short of memory ("What a balloon target gives back on a Mac").

The second run's `stop_ms` read 4964 ms for `isx-vm` against 4407 ms for vfkit, flagged as a regression, while the first run read 4978 against 4986 ms; it was not looked into.

## The vsock tunnel's relay under load, on Linux (issue #2031)

Measured on 2026-11-13 in a quiet window, in an isx VM under nested KVM (x86_64, 8 vCPUs, 16 GiB, QEMU 11.1.3), with the scripts as #2197 first proposed them.
The question was whether the launcher's relay holds up under the load that makes vfkit's fail, and what a request costs through it.
This says nothing of Virtualization.framework: that half is `appliance/launcher-on-mac.sh` on a Mac, and its record is on the PR.
The counts held were 0, 200 and 400, the script's defaults then; they are 0, 150 and 400 since the Mac's machine was found to hold fewer than 256.

The v0.5.0 appliance was booted under QEMU with `vhost-vsock-pci` (2 vCPUs, 2 GiB), anew for each bridge, and `appliance/measure-tunnel.sh` was run with its default counts through three bridges in turn:

- **vfkit's relay logic**: tcpproxy's `DialProxy` with the vsock side wrapped as vz wraps it, the stand-in of design/macos-and-vms.md "Where the vsock leak comes from".
  It is not vfkit itself.
- **`socat`**: `UNIX-LISTEN:…,fork,backlog=128 VSOCK-CONNECT:3:<port>`, CI's bridge before the relay.
- **the relay**: `isx-vsock-bridge`, a release build of this commit's `launcher/`.

| | vfkit's relay logic | `socat` | the relay |
|---|---|---|---|
| `test-tunnel.sh`, 24 runs: passed | 0 | 24 | 24 |
| Runs in which a forwarder child outlived its connection | 24 | 0 | 0 |
| The 24 runs took | 1750 s | 299 s | 299 s |
| Forwarder back to its listener after a run, median | 19985 ms | 12 ms | 11 ms |
| Bursts of 70, five of them: answered | 350 of 350 | 350 of 350 | 350 of 350 |
| Bursts of 120, five of them: answered | 600 of 600 | 600 of 600 | 600 of 600 |
| Forwarder back to its listener after a burst, median | 30250 ms | 12 ms | 12 ms |
| Nothing held: request on a new connection, median and 95th percentile | 2.005 and 3.375 ms | 1.856 and 2.420 ms | 1.619 and 2.146 ms |
| Nothing held: request on a kept connection | 1.144 and 1.411 ms | 0.969 and 1.088 ms | 1.039 and 1.531 ms |
| 200 held: request on a new connection | 3.291 and 4.681 ms | 2.465 and 3.314 ms | 2.171 and 2.974 ms |
| 200 held: request on a kept connection | 1.335 and 1.831 ms | 1.057 and 1.677 ms | 1.066 and 1.634 ms |
| 400 held: request on a new connection | 2.412 and 3.846 ms | 2.509 and 3.281 ms | 1.931 and 2.628 ms |
| 400 held: request on a kept connection | 1.198 and 2.157 ms | 1.153 and 1.650 ms | 1.101 and 1.716 ms |
| Forwarder back to its listener after the 200 were closed | 30407 ms | 20 ms | 32 ms |
| Forwarder back to its listener after the 400 were closed | 30353 ms | 564 ms | 557 ms |
| Forwarder count at the end (1 with nothing connected) | 2 | 1 | 1 |
| The whole measurement took | 2186 s | 343 s | 342 s |

A request is `GET /1.0` on the Incus socket, 200 of them for each latency.
Every held connection was accepted and was still open when its sampling ended, with all three bridges.
No request of a burst or of a latency sample failed, timed out or got an empty reply with any bridge.

What it shows:

- The relay ends every connection in the guest when the host ends it, under this load as well as in the unit tests.
  Through vfkit's logic every run leaves forwarder children behind, and the forwarder is back to its listener only 20 to 30 s after the load ends.
  The 24 runs then take 1750 s instead of 299 s.
- The relay costs no more than `socat` for a request.
  On a new connection its median is below `socat`'s in all three rows, and on a kept one the two are within 0.1 ms of each other.
  Each figure is one sample of 200 requests, so a difference of a tenth of a millisecond is not a finding.
- With 200 or 400 connections held, a request through the relay costs 0.3 to 0.6 ms more on a new connection than with none held, and under 0.1 ms more on a kept one.
- After the load the relay's process held 10 descriptors and 6 threads, and its peak resident memory was 19 MB.

What it does not show: the failures a Mac sees beyond the leaked children, missed requests, `Empty reply from server` and a socket that stops answering (P2).
Linux reproduces none of them with vfkit's logic, so only the Mac's record compares the two programs on those.

## Requests a new instance's build makes, and what a warm cache sends Maven Central (issue #2305)

The table below counts the requests a build with an empty local repository makes, by kind; it does not count confirmations, which the last paragraph derives from the code.
Measured 2026-11-17 in a Linux box, Maven 3.9.16, Quarkus at `main` of 2026-11-14.
The build was `mvn -pl core/deployment -am install -DskipTests -Dquickly` with an empty local repository (`-Dmaven.repo.local`), which is what a newly branched instance asks the proxy for.

| Kind | Requests | Share |
|---|---|---|
| Artifacts found (`.pom`, `.jar`) | 1,713 | 99.5% |
| Not found at Central (404) | 4 | 0.2% |
| Found at the second repository (`repo.gradle.org`) | 4 | 0.2% |
| `maven-metadata.xml` | 0 | 0 |
| Checksum sidecars (`.sha1`) | 0 | 0 |

No sidecar was asked for, since the proxy sends Central's `X-Checksum-SHA1` with every artifact and Maven Resolver then skips its own `.sha1` request.
The four 404s are the `.pom` and `.jar` of the two `gradle-tooling-api` versions, which live in Gradle's repository.
Maven asks its repositories in order and stops at the first that has the artifact, so a repository listed before another is asked about two requests for each artifact that only the later one has.
It does not ask every repository for every artifact.
So remembering Central's 404s would save four requests in this build, and the idea was dropped.

What a warm cache sends Central is one confirmation per artifact, derived from the code rather than measured through the proxy.
Within `fresh` an artifact costs no request.
Past it, one `HEAD`, in the background within `max-stale` and before the serve after it, and that `HEAD` renews the shared copy for every instance.
So the count does not grow with the number of instances: it is one burst of about 1,700 `HEAD`s for this build, once per `fresh` window.
`max-stale` only moves those requests between the background and the foreground, and does not change their number.
That is why Central's longer default lengthens `fresh`, from 2 hours to 12, which brings a working day's bursts from about five down to one or two.

## Memory a template's tools need (issue #2355)

Measured 2026-11-20 on a Linux box (Fedora 45, x86_64), to size the figures tools declare in `resources.memory` and the guest baseline `MemoryNeed.GUEST_BASELINE`.

| What | Measured | Declared |
|---|---|---|
| An idle container of the base image, `memory.current` of its cgroup after 45 s | 133 MiB (anon 10, file 114, kernel 8) | 160 MiB baseline |
| `idea-backend` 2026.3, `remote-dev-server run` on a Gradle project, `-Xmx2048m`, after 150 s, no client attached | RSS 1,387 MiB, heap committed 490 MiB, metaspace committed 151 MiB | `-Xmx` plus 1 GiB |
| An idle VM of the base image (KVM host, 15 GiB RAM, measured 2026-11-21), 4 GiB given | guest `free -m` used 122 MiB; Incus `memory` current 166 MiB; QEMU RSS on the host 393 MiB | same 160 MiB baseline |

The backend held about 900 MiB beside its heap: metaspace, code cache, threads and mapped index files.
Its heap may grow to `-Xmx` while a project is indexed, so the declared need is the heap's ceiling plus that, rounded up to 1 GiB.
No Gateway client was attached and the Gradle import was not trusted, so a working session holds more beside the heap; the figure is a floor.
A VM's guest uses less than the container's figure, 122 MiB, so the one baseline covers both and `MemoryNeed` has no VM baseline.
Incus reported 166 MiB for the same VM, and its QEMU process held 393 MiB of the host's RAM; neither figure was broken down.
On that host, a VM template installing `idea-backend` with `memory: 8g` has a figure of 9.2 GiB, rounded up to 10 GiB, and its build and template got `limits.memory` 9605MiB, the 60% cap of the host.
Its branch got the same 9605MiB without a warning, since that is above the figure, and a branch with `--memory 4GiB` warned, naming idea-backend and suggesting `--memory 10GiB`.

### A GraalVM native build (issue #2731)

Measured 2026-11-28 on a Linux box (Fedora 45, x86_64, 32 threads, 51 GiB RAM) with Oracle GraalVM 25.5.5.0.3 for JDK 25, the box's own, not the built-in tool's Community Edition.
The project was a Quarkus 4.0.1 application created with `rest-jackson`, `hibernate-orm-panache`, `jdbc-postgresql`, `hibernate-validator`, `smallrye-health` and `smallrye-openapi`, with 24,958 types and 122,177 methods reachable.
Each run was `./mvnw package -Dnative -DskipTests`, the builder's heap set with `-Dquarkus.native.native-image-xmx`.

| Builder heap | Result | native-image peak RSS | Image generation |
|---|---|---|---|
| unset (it took 30 GiB) | built | 7.35 GiB | 50.5 s |
| 4g | built | 5.55 to 5.60 GiB; every Java process together, Maven's included, 6,548 MiB | 51.4 s |
| 3g | built | 4.59 GiB | 1 min 51 s, 58% of it in GC |
| 2560m | `GC overhead limit exceeded` | | |
| 2g | `Java heap space` | | |

Left unbounded, the builder grows into the memory it is given, so its RSS then is not what the build needs.
At 3 GiB it builds, but spends most of its time collecting garbage.
At 4 GiB it is as fast as unbounded, and Maven and the builder together held 6.4 GiB, so the `graalvm` tool declares a `peak` of 6656 MiB (6.5 GiB).
With the guest baseline the figure rounds up to a 7 GiB VM.
A build with fewer threads probably needs somewhat less, which was not measured, and a larger project needs more.

The runs above capped the builder's heap, which a user's build does not.
Without a cap, native-image's driver sizes the heap itself: 85% of the machine's memory in a container, under `CI=true`, or when less than 8 GiB is available, and otherwise the memory available, at most 30 GiB.
So in a VM of 8 GiB or less it takes 85% of the VM's RAM.
The same build with the built-in tool's GraalVM Community Edition 25.6.5.1, no heap set, in a cgroup limited to 7 GiB without swap, took 5.95 GiB of heap (85%), peaked at 5.02 GiB RSS and generated the image in 46.3 s, with nothing killed.
In a 4 GiB VM the same rule gives the builder 3.4 GiB of heap, close to the 3 GiB floor above.
That leaves too little room for its own memory beside the heap and for Maven's.

## Reading the event log with task runs booked (issue #2428)

Measured 2026-11-20 on a Linux x86_64 box, JVM, `EventLogReader.read` on a synthetic full log: 80 MiB in one file, 295,825 lines, 40 instances, one task start line per 500 model calls.
Five reads in one JVM, the last three after warm-up:

| Build | Warm read |
| --- | --- |
| `main` | 378-383 ms |
| with `TaskRuns` | 439-447 ms |

Reading a line has become cheaper since ("Reading the event log"), so the difference is what still holds here, not the totals.

Booking calls to runs keeps every model call of the read in memory until the end, and costs about 65 ms, 17%, on the largest log the proxy keeps.
It is paid only by the overview's on-demand read, never by `isx list`.
Not done: adding a name's calls to its unbooked total before its first task line, which would depend on the files' order across a rollover.

## Reading a sign-in session with and without the decoded copy

Measured 2026-12-08 on a Linux x86_64 box (Ryzen 9 9950X3D2, btrfs on NVMe), JVM 25, `SessionStore.read` of one ChatGPT `session.json` of 3,826 bytes.
Each figure is the mean of 200,000 reads in a round, rounds three to five of five, in two runs of each build.
A hit is one store reading again; a miss is a new store, with nothing decoded yet, reading.

| Build | Hit | Miss |
| --- | --- | --- |
| `main`, no decoded copy | 19.1-19.3 µs | 19.0-19.3 µs |
| decoded copy kept | 11.9-13.7 µs | 18.3-19.5 µs |

A hit saves about 7 µs, the open, read and parse; the directory and file checks it still makes cost about 12 µs.
The proxy reads the session once per Codex or Antigravity CLI model call, which takes seconds upstream.
A miss costs what `main` does within the measured spread, though it looks at the file once more after decoding it, to keep the copy only when the file did not change meanwhile.
A file changed within `SessionStore.SETTLED` is always a miss, so a session is decoded again for a moment after each refresh.

### The checks and the worker hop under a burst (issue #3828)

Measured 2026-12-28 on a Linux x86_64 instance with 6 processors, JVM 25, Vert.x's default worker pool of 20 threads, every read a hit.
The serial figures are the means of rounds three to five of five, 200,000 reads each; the burst figures are the medians of at least 20,000 jobs, started from one event loop with `executeBlocking` and timed to their completion there.
Both builds ran twice, alternating, and the `statx` calls were counted with `strace`.
"One look" is `OwnDirectory.require` judging a directory on one `statx`, where `main` made four.

| | `main` | One look per directory check | An empty job |
| --- | --- | --- | --- |
| `statx` calls per read | 14 | 8 | 0 |
| Read, serial | 7.6 µs | 4.9 µs | |
| Burst of 20 | 100-106 µs | 81 µs | 17-25 µs |
| Burst of 100 | 337-348 µs | 232-273 µs | 26-28 µs |
| Burst of 500 | 1.55-1.60 ms | 1.16-1.20 ms | 42-67 µs |

A single read, hop included, takes about 40 µs.
Even a burst of 500 adds little more than a millisecond at the median to calls that take seconds upstream, which is why the proxy still checks the file on every request (design/proxy.md "The session").
Not measured: the native image, macOS, and a real proxy under load.

## The appliance's data disk when it fills, on Linux (issue #2555)

Measured 2026-11-24 on a Linux box (Fedora 45, x86_64), booting this branch's appliance in QEMU/KVM with a fresh 8 GiB sparse raw `data.img` as `/dev/vdc` and the plain `incus` client over the vsock tunnel.

| What | Measured |
|---|---|
| Host blocks of `data.img` before the first boot, and after it with the 1 GiB reserve made, VM stopped cleanly | 0 KiB, then 15,060 KiB |
| Freed space showing in `disk-free` after `incus delete` of a container holding 6.4 GiB, on a pool with quotas off, nothing else asked | none after 840 s |
| The same space after the agent's `btrfs-settle cow`, asked at 840 s | within 3 s |
| Freed space after isx's own sequence (`btrfs-skip-drop-accounting`, the delete, `btrfs-settle`), 2.9 GiB on a pool with quotas on | within 1 s |
| Boot to `ISX READY` on a full disk, the reserve released before `incusd` | 4.9 s |
| An agent `shutdown` after a boot Incus could not survive, to QEMU's exit | 3 s |

The 15 MiB covers a first boot that also made the filesystem, so the reserve's own share was not isolated; `fallocate` writes no data, so it is expected to be near nothing.
isx settles a delete only on a pool with quotas on (`PoolAccounting.HOST`), so a plain `incus delete` on a pool with quotas off waits for btrfs to free it on its own.
Here it had not after 14 minutes, well past two of the data disk's 300 s commits, and why was not found.
Incus turns quotas on once an instance on the pool has a root `size`, which a VM build and a `--disk` give; a pool of containers with no size was not checked here, and there isx's deletes would wait as `incus delete` did.

## The overview's reads against the connection cap, on Linux (issue #2527)

Measured 2026-11-25 on a Linux box (Fedora, x86_64, 32 cores), JVM, nested Incus 6.23, with 40 running `tpl-minimal` branches.
Each guest held one clone with a change not committed, and its `git` was wrapped to sleep 0.25 s per call, so each read took about 1.5 s, like a cold read.
The two CLIs differ only in the Linux cap; `isx overview --format=json`, three runs each, alternated:

| Linux cap | Execs at once | Wall time | Reads lost |
|---|---|---|---|
| 48 | 8 | 8.5-8.9 s | 0 of 40 |
| 256 | 50 | 2.4-2.6 s | 0 of 40 |

The native CLI at the cap of 256 took 1.7 s, three runs, reading all 40.
Without the sleep each read is about 0.1 s, and both took 0.9 s, so the cap only shows once reads are slow.
Forty execs at once lost nothing and left incusd answering: no warning, no `unknown`.
The nested box could not show a read slowed by the host's own load rather than a sleep.

## The overview's reads against the connection cap, on a Mac (issue #2527)

Measured 2026-11-25 on the Mac runner (Apple silicon, the isx-vm launcher with 2 CPUs and 6.5 GB) at `88084cb2`, the JVM CLI, with 31 running `tpl-minimal` branches.
Each held a clone with an uncommitted change and a `/usr/local/bin/git` that sleeps 0.25 s before running `/usr/bin/git`, so one read took about 1.5 s.
The cap was read from an environment variable for the measurement only; the native image fixes it at build time, so the series ran on the JVM.
This was before #2626, when an exec held five connections, so the slots were the cap less four, divided by five.
The relay's counts are the guest port 8443 line of `vm.control.sock`'s `counts`, sampled every 0.2 s; `isx overview --format=json`, three runs each:

| Cap | Execs at once | Wall time | `unknown` reads | Peak guest connections held | Refused |
|---|---|---|---|---|---|
| 48 | 8 | 7.1 s, 7.1 s, 7.1 s | 0 of 31 | 32 | 0 |
| 96 | 18 | 3.9 s, 3.9 s, 3.9 s | 0 of 31 | 72 | 0 |
| 128 | 24 | 3.9 s, 3.9 s, 3.9 s | 0 of 31 | 96 | 0 |

No run printed a lost-operation warning.
Each admitted exec held four of the relay's connections at its peak, and 31 reads took two waves at 18 or 24 slots, so 128 gained nothing over 96 below 37 instances.
An `isx list` started 1.5 s into an overview answered in 0.07-0.08 s at 96 and at 128, against 0.06-0.11 s alone.
Two overviews at once, as two processes, took 4 s each and lost nothing: at 96 they held 144 of the 192 at their peak, at 128 all 192 with one connection waiting.
The cap chosen is 150, which with four connections an exec since #2626 gives 36 execs at once.
It was measured on 2026-11-26 on the same Mac runner, with the same 31 instances, on a native build of the change itself, which carries 150:

| Processes at once | Wall time of each, three runs | `unknown` reads | Peak guest connections held | Waiting | Refused |
|---|---|---|---|---|---|
| 1 | 1.2 s, 1.2 s, 1.2 s | 0 of 31 | 99, 96, 96 | 0 | 0 |
| 2 | 1.4 s and 1.4 s in each run | 0 of 31 in each | 191, 191, 190 | 0 | 0 |

No process printed a lost-operation warning.
Two processes together came within one or two connections of the relay's 192 and lost nothing, each 0.2 s slower than alone.
An `isx list` started 1.5 s or 0.5 s into the two answered in 0.06-0.09 s, against 0.06-0.08 s alone.

## Probe batches on one operation subscription, on Linux (issue #2626)

Measured 2026-11-26 on a Linux box (Fedora, x86_64, 32 cores), JVM, nested Incus 6.23, with 30 running Alpine containers.
A harness ran one `IncusClient.execProbe` in each at once (`echo ok`, a line on stderr, exit 3), ten rounds per run, two runs each, alternated.
Every probe in every mode read its exit code and its output.

| Build | Mode | Median of each run |
|---|---|---|
| `main` | one `/wait` per exec, sockets opened in turn | 92 ms, 93 ms |
| this change | no batch: `/wait`, sockets opened at once | 92 ms, 152 ms |
| this change | in a probe batch: one subscription | 92 ms, 234 ms |

The second runs were noisy in every mode, up to 370 ms for a round, so the medians differ by the box's load, not by the mode.
On Linux all 30 fit in one wave either way, and a handshake on incusd's own socket takes well under a millisecond, so the change has nothing to save here.
What it saves is on macOS: three vsock connects that no longer follow one another, one connection and one request less per exec, and ten execs at once instead of eight.
The next section measures it on a Mac.
A batch of twelve probes of `sleep 30` with a 2 s limit were all killed and reported at 2.0 s, their ends asked of `/wait` once killed.

## Probe batches on one operation subscription, on a Mac (issue #2626)

Measured 2026-11-26 on the Mac runner (Apple silicon, the isx-vm launcher with 2 CPUs and 6.5 GB), native builds, appliance 0.6.0 with Incus 7.0.2, and 31 running containers.
Thirty of them each held a repository with an uncommitted change and a `/usr/local/bin/git` that sleeps 0.25 s before running `/usr/bin/git`, so one guest read takes about 1.5 s.
`isx overview --format=json` ran three times with each build, alternated: the change's merge base (`97f02806`) and the change (`af8aaff5`).
The relay's counts are the guest port 8443 line of `vm.control.sock`'s `counts`, sampled every 0.2 s.

| Build | Execs at once | Wall time of each run | Peak guest connections held | `unknown` reads |
|---|---|---|---|---|
| merge base | 8 | 6.7 s, 6.7 s, 6.6 s | 33, 33, 32 | 0 of 31 |
| this change | 10 | 5.1 s, 5.1 s, 5.1 s | 36, 35, 35 | 0 of 31 |

The change is 24% faster here.
Neither build printed a warning that an exec's exit code was unknown, and neither lost an operation.
During a read with the change, `isx vm status` showed 35 vsock forwarder connections in each of 13 samples, within the 41 its ten execs may hold (four each, plus one).

## The overview's guest read, on Linux (issue #2627)

Measured 2026-11-26 in an isx instance on a Linux host (Fedora 45, x86_64, 32 cores, btrfs), branched from a template that cloned eight repositories, quarkus among them.
`GuestRead.SCRIPT` ran under `sh` as agentuser, the build before the change (`origin/main` at `200456d6`) and the change, alternated, three runs each.
Both printed the same answer every time.

In the instance as it was branched, 23,532 of quarkus's files share its index's whole-second mtime, and the index records device 85 where the files are on 5242925.
One `git status --porcelain` there takes 476 ms with or without `core.checkStat=minimal`: 298 ms of it refreshes the index, since Git hashes every entry the racy check cannot vouch for.

The same eight clones, copied with their mtimes, their indexes refreshed after a second (as the build now does), then copied again for new inodes, as a branch gets a new device:

| Read | Wall time, 32 CPUs | Wall time, 2 CPUs (`taskset`) | CPU time |
|---|---|---|---|
| before the change | 1.03 s | 1.05 to 1.08 s | 1.1 s |
| this change | 0.21 s | 0.28 s | 0.37 s |

Quarkus alone: 657 ms by default, 184 ms with `core.checkStat=minimal`, of which the index refresh is 9 ms.
In the instance as branched, with no settled index, the change takes the read from 0.82 s to 0.52 s on 32 CPUs and to 0.78 s on two, by its overlap alone, at the same CPU time.

## The IntelliJ backend's warm-up of one repository (issue #2828)

The backend's `remote-dev-server.sh warm-up` on tamboui, a Gradle project, with `idea-backend` 2026.3, exited 0 after 152 s and indexed 200,299 files, the JDK's included (as reported on the issue; host not recorded).
It left 560 MB in `~/.cache/JetBrains`, which every branch of the template then shares through copy-on-write.

## A host resource's filesystem type and owner, on Linux (issue #595)

Measured 2026-11-27 in an isx instance (tpl-isx-agent-vm, a KVM VM, kernel 7.3.5, x86_64) with 25 entries in `/proc/self/mounts`, on the JVM (Java 25), of a directory on ext4.
Each figure is the mean of 1,000 calls after 2,000 warm-up calls, over three rounds.

| Read | Per call |
|---|---|
| `Files.getFileStore(path).type()` | 30 to 35 µs |
| `Files.getAttribute(path, "unix:uid")` | 1.1 to 1.3 µs |

The type read parses the mount table on every call, so it grows with the number of mounts.
A container's `readonly` or `overlay` host resource pays both once, when its device is added at build or branch.
The first call in a process cost about 0.6 ms, most of it class initialization.

## An `isx shell` that ends, against a real Incus, on Linux (issue #2851)

Measured 2026-12-01 in an isx instance (tpl-isx-agent, LXC, Fedora 45, x86_64, 32 cores) with Incus 6.23 and a privileged Alpine container, on the JVM (Java 25).
`IncusApi.execPty` ran `sh -c "exit 0"` six times with stdin at `/dev/null`, timed from the call to its return.

| Build | Per session, ms |
|---|---|
| before the change (`origin/main` at `35ece5d7`) | 83, 46, 39, 37, 47, 41 |
| this change, with its `/wait` after control ends | 73, 46, 41, 39, 37, 35 |

Neither read a lost connection.
A session of `sleep 30` through a `socat` relay whose connections were killed after about 8 s ended in 4.8 s, and Incus logged "Failed getting exec control websocket reader, killing command".
Its operation ended `Success` with return 137, so the change read it as an exit, as designed.

## Transparent huge pages: the kernel, and JVM builds on Linux (issue #2858)

Measured 2026-12-01 in an isx instance (tpl-isx-agent, LXC, Fedora 45, x86_64, 32 threads, 51 GiB RAM) on a host kernel 7.3.4 in `madvise` mode, with `defrag` at `madvise`.
The JVM was OpenJDK 25.0.5, and native-image Oracle GraalVM 25.0.5.0.3.
Each build was of this repository at `35ece5d7`, offline with a warm Maven repository, the two modes alternating.
Without the flag `thp_fault_alloc` did not move, so no process of the build got a huge page.

`mvn clean package -DskipTests`, the flag in `JAVA_TOOL_OPTIONS`, four runs each:

| Flag | Wall, s | User CPU, s | Peak RSS of one process |
|---|---|---|---|
| off | 16.1, 16.9, 14.6, 14.6 | 80.5, 83.8, 79.2, 78.2 | 1.84 to 2.09 GiB |
| on | 16.1, 14.4, 14.1, 15.3 | 80.3, 78.4, 78.3, 78.1 | 1.91 to 2.17 GiB |

The JVM got about 1.8 GiB of huge pages a run, and the build spent about 2% less user CPU, within the noise of its wall time.

`mvn package -Dnative -DskipTests -pl proxy -am`, the flag given to the builder as `NATIVE_IMAGE_OPTIONS=-J-XX:+UseTransparentHugePages`, three runs each:

| Flag | Wall, s | System CPU, s | Builder peak RSS | GC share |
|---|---|---|---|---|
| off | 61.7, 64.1, 63.1 | 16.5, 16.8, 17.8 | 7.54 to 7.89 GiB | 9.7 to 9.9% |
| on | 66.6, 84.0, 61.6 | 114.9, 75.0, 82.8 | 8.92 to 9.31 GiB | 12.5 to 16.4% |

`JAVA_TOOL_OPTIONS` does not reach the builder: native-image starts it with an environment of its own, and its system CPU did not change.
With the flag the builder was no faster, spent four to seven times the system CPU and peaked 1.4 GiB higher.
One more run with the flag counted 9,598 direct compaction stalls, 9,418 of which failed, 3,379 huge pages allocated and 7,951 faults that fell back to small pages.
The host's free memory was fragmented, most of it in single pages, so each fault in a marked region tried to compact first and mostly failed.
This is the compaction stall the `madvise` mode keeps to the processes that ask; a freshly booted VM with less fragmented memory may fare differently, which these runs do not show.

The kernel side was measured under QEMU on both arches.
A 64 MB region marked `MADV_HUGEPAGE` was backed whole by huge pages, and an unmarked one of the same size got none.
Transparent huge pages cost the kernel image about 49 KB on x86_64 and about 45 KB of the xz-compressed aarch64 image.

## Transparent huge pages: JVM and native builds on a Mac (issue #2858)

Measured 2026-12-03 on the Mac runner (Apple silicon, macOS 27.2), in the appliance VM isx starts (2 vCPUs, 6.4 GB), booted on this branch's aarch64 kernel (7.3.7, `enabled` and `defrag` both at `madvise`).
The instance was an LXC container from a template with the `graalvm` and `maven-3` tools: GraalVM CE 25.0.5.1 (its `java` and `native-image`) and Maven 3.10.2.
The app was a `code.quarkus.io` Quarkus 4.0.1 app with `rest-jackson`, `hibernate-orm-panache` and `jdbc-postgresql`, built offline with a warm Maven repository.
The instance was restarted before every build and the two modes alternated; the counters are deltas of the VM's `/proc/vmstat` over one build.

`mvn -o clean package -DskipTests`, the flag in `MAVEN_OPTS`, three runs each:

| Flag | Wall, s | User CPU, s | System CPU, s | `thp_fault_alloc` |
|---|---|---|---|---|
| off | 3.96, 3.97, 3.86 | 7.51, 7.60, 7.37 | 0.21, 0.16, 0.17 | 45, 47, 46 |
| on | 3.89, 3.73, 3.78 | 7.43, 7.14, 7.24 | 0.15, 0.14, 0.16 | 219, 222, 238 |

`mvn -o clean package -Dnative -DskipTests`, the flag given to the builder as `NATIVE_IMAGE_OPTIONS=-J-XX:+UseTransparentHugePages`, three runs each:

| Flag | Wall, s | User CPU, s | System CPU, s | Builder peak RSS | `thp_fault_alloc` |
|---|---|---|---|---|---|
| off | 125.5, 129.0, 127.5 | 240.5, 247.5, 244.0 | 1.82, 1.96, 1.95 | 4.27, 4.14, 4.28 GiB | 391, 378, 385 |
| on | 122.6, 122.6, 122.1 | 235.7, 236.1, 234.8 | 1.41, 1.20, 1.28 | 4.30, 4.21, 4.25 GiB | 2508, 2525, 2472 |

`thp_fault_fallback` and `compact_stall` stayed at 0 in every run, in both modes: in a freshly started VM each marked region got its huge pages without compacting, which is the difference from the Linux host above.
With the flag the native build was about 4% faster (122.4 s against 127.4 s on average), with 3.5% less user CPU, a third less system CPU and the same peak RSS; every run with the flag was faster than every run without it.
The JVM build of this small app was about 3% faster, which at four seconds is close to its noise.
The memory in use in the instance after each build was 20 to 27 MB in both modes.
The JVM build's `quarkus-run.jar` was byte-identical in all six runs; the native executable differed between every two runs, with or without the flag, so its output is not reproducible here either way.

## The launcher's machine keeps its connections across a sleep, on a Mac (issue #2851)

Measured 2026-12-01 on the Mac runner (Apple silicon, macOS 27.2, the isx-vm launcher with 2 CPUs and 6.5 GB) on a native build of `75fba954`, appliance 0.6.0, with one running `tpl-minimal` branch.
Logging out of a fresh `isx shell` in a pseudo-terminal, ten times, timed from `exit` to the end of `isx shell`: 14 or 15 ms each, 97 to 188 ms from the start of `isx shell` to its end.
None printed "The connection to the instance dropped. Reconnecting.", so the `/wait` after a clean end of control never read a logout as a cut.
An `isx shell` in a pseudo-terminal ran `sleep 900; echo survived` while the Mac slept for 153 s (`pmset relative wake 150`, `pmset sleepnow`).
The same shell printed `survived` 150 s after the 900 s it was due, the time the guest was stopped, with no reconnect line.
The launcher's log said `woke after 149 s asleep` and `set the guest's clock`, and nothing was dropped.
`bench/vm-launcher-compare.sh --rounds=1 --sleep`, against an isx 0.5.2 built from its tag, which runs vfkit, on the same appliance:

| Asleep | Side | `wake_still_open` | `wake_streams_delivered` | `wake_shell_survived` | `wake_api_ms` | `wake_clock_off_s` |
|---|---|---|---|---|---|---|
| 63 s, 62 s | vfkit | 20 | 20 | 1 | 21 | -1 |
| | isx-vm | 20 | 20 | 1 | 23 | -1 |
| 603 s, 602 s | vfkit | 20 | 20 | 1 | 24 | -1 |
| | isx-vm | 20 | 20 | 1 | 42 | -1 |

The launcher now keeps every connection held across a sleep, as vfkit did, and every stream still delivers.
A clock 1 s off is the reading's own rounding: it was -1 before the sleep too.
The API answers within tens of milliseconds of the wake on both sides; one sample each does not separate 24 ms from 42 ms.
In the 600 s run's load phase vfkit's tunnel wedged after the third burst of 70 connections, so its held and burst rows are missing; isx-vm refused none.

## The proxy's hot path: `/health`, cached artifacts and the body scanners (PR #2975)

Measured 2026-12-06 in an isx instance (Incus container, AMD Ryzen 9 9950X3D2, 32 threads, 51 GB, Fedora 45, kernel 7.3.6), during a quiet window with nothing else running on the host.
Native builds of `c88101f77` (`main`) and of the PR's code at `6671c2e32` ("proxy: bound the map of manifest public checks", the last code commit as first pushed), both on GraalVM 25.0.5 with the shipped flags: G1, `-R:MaxRAM=256m`, so a 64 MiB heap, and no PGO profile.
`python3 -I bench/ab.py proxy --rounds=3 --loads=maven,saturate`, the builds interleaved and the order turned each round, Hyperfoil in Podman, 100% 2xx throughout.

| | `main` | PR |
|---|---|---|
| `--load=maven`, best rung, 3 rounds | 1,662 / 1,677 / 1,673 req/s | 1,677 / 1,682 / 1,690 req/s |
| `--load=maven`, p50 at 32 concurrent | 19.1 ms | 19.0 ms |
| `--load=maven`, peak RSS | 131.5 MB | 130.8 MB |
| `--load=saturate`, best rung, 3 rounds | 91,985 / 92,189 / 91,140 req/s | 135,821 / 134,507 / 135,445 req/s |
| `--load=saturate`, p50 at 64 concurrent | 692 µs | 432 µs |
| `--load=saturate`, peak RSS | 117.6 MB | 119.9 MB |
| Idle RSS | 90.8 to 91.0 MB | 91.6 MB |
| Startup | 261 ms | 261 to 262 ms |

Reading it:

- **The cached Maven artifact path does not move.** The PR's median is 0.5% higher, inside the spread between one build's rounds (0.9% for `main`).
  That path is bound by TLS and the file it serves, not by the allocations the PR removes.
- **`saturate` measures `/health` alone, and it gains 47%.** Every round of each build is within 1.2% of its others, so the gap is real.
  It describes the health endpoint, not the proxy's request path: `saturate` sends no TLS, no body and no credential.
  Two of the PR's changes reach that handler: it asks once rather than four times whether the caller is the host, now from the address's literal, and it reads `config.yaml`'s fingerprint on a worker rather than on the event loop.
  Which of them carries the gain was not measured commit by commit.
  After this measurement, `/health` was made to keep at most one drift check running and one waiting behind it, which every request arriving meanwhile joins; that change was not measured.
- **Memory does not move.** Idle and peak RSS stay within 2% on both loads, so neither the heap nor the spool budget gives a reason for a smaller default: the PR keeps `SpoolBudget.DEFAULT_LIMIT` and `HostPortRelay`'s buffer as they were.

The body scanners were not measured through the proxy: `--load=vertex` needs `tpl-isx-bench`, which a nested container cannot build (Incus refuses the `tun` device's `mode` there).
They were measured in process instead, on the JVM (Java 25, G1, `-Xmx64m`), by a harness kept outside the repository that feeds one body in 16 KiB chunks to `VertexBodyRewriter` or `GeminiBodyCheck` for 3 s per sample, after a 3 s warm-up.
Each build ran in a fresh JVM three times, in the order main, PR, PR, main, main, PR; the figures are the median of those rounds.
The Messages body is `bench/messages-body.py`'s, 46,230 B; the Gemini body is shaped like Pi's, 33,422 B, with two dozen function declarations and some non-ASCII text.

| | `main` | PR | |
|---|---|---|---|
| Vertex translation, heap chunks | 245 MB/s, 203,136 B allocated per body | 725 MB/s, 89,168 B | 2.95x |
| Vertex translation, direct chunks | 245 MB/s, 203,136 B | 562 MB/s, 89,192 B | 2.29x |
| Gemini check, heap chunks | 370 MB/s, 17,112 B | 1,200 MB/s, 664 B | 3.24x |
| Gemini check, direct chunks | 339 MB/s, 17,112 B | 827 MB/s, 736 B | 2.44x |

A JIT-compiled JVM is not the native image the proxy ships, so these say how much less work the scanners do, not what a model call through the proxy gains.
Against a model call that lasts seconds, a scan that took about 0.2 ms of a 45 KiB body now takes about 0.07 ms.

## The proxy's heap on Linux (PR #2981)

Measured 2026-12-06 in an isx instance (Incus container, AMD Ryzen 9 9950X3D2, 32 threads, 51 GB, Fedora 45, kernel 7.3.6), during a quiet window with nothing else running on the host.
Three native builds of the proxy at `bfd84ad2c`, on Oracle GraalVM 25.5.5 with the shipped Linux flags (G1, `-O3`, `-march=haswell`, `-R:MaxRAM=256m`) and no PGO profile, differing only in their heap:

- `heap64`: `-R:MaxHeapSize=64m`, the heap G1's 25% share of `MaxRAM` gave the proxy before it was set explicitly.
- `heap256`: `-R:MaxHeapSize=256m`, the build that ships.
- `heap256d64`: `-R:MaxHeapSize=256m,-R:MaxDirectMemorySize=64m`, the larger heap with the direct-memory limit pinned.

`python3 -I bench/ab.py proxy --rounds=3 --loads=maven,npm,saturate`, the builds interleaved and the order turned each round, Hyperfoil in Podman, 26.6 minutes in all.
Each figure is the median of three rounds; the brackets give the three rounds' best rungs.
"Peak RSS" is `run.sh`'s RSS after the load; a watcher reading `VmHWM` from `/proc` showed it equal to the high-water mark in every run, since the proxy keeps what it took.

| | `heap64` | `heap256` | `heap256d64` |
|---|---|---|---|
| `--load=maven`, best rung | 1,672 req/s (1,663 to 1,678) | 1,685 req/s (1,682 to 1,686) | 1,674 req/s (1,671 to 1,686) |
| `--load=maven`, p50 at 32 concurrent | 19.0 ms | 19.0 ms | 19.3 ms |
| `--load=maven`, peak RSS | 131.7 MB | 132.2 MB | 130.7 MB |
| `--load=npm`, best rung | 1,489 req/s (1,454 to 1,516) | 1,501 req/s (1,486 to 1,520) | 1,486 req/s (1,473 to 1,493) |
| `--load=npm`, p50 at 32 concurrent | 21.6 ms | 21.6 ms | 21.0 ms |
| `--load=npm`, peak RSS | 134.7 MB | 136.0 MB | 133.1 MB |
| `--load=saturate`, best rung | 151,676 req/s (151,028 to 152,237) | 152,500 req/s (149,481 to 152,675) | 150,481 req/s (149,841 to 152,908) |
| `--load=saturate`, p50 at 128 concurrent | 827 µs | 807 µs | 823 µs |
| `--load=saturate`, peak RSS | 118.3 MB | 120.2 MB | 116.4 MB |
| Idle RSS | 90.9 to 91.6 MB | 92.8 to 93.3 MB | 90.6 to 91.7 MB |
| Startup | 260 to 262 ms | 260 to 262 ms | 261 ms |

Reading it:

- **The 64 MiB heap is not short of room.** The larger heap's medians are 0.5 to 0.8% higher, inside the spread between one build's rounds (0.9% for `heap64` on `maven`, 4.2% on `npm`).
  This repeats on x86_64 what "G1 on Apple Silicon" found with `MaxRAM=512m`.
- **Memory does not move either.** The larger heap holds 1.5 to 2.0 MB more idle and 0.5 to 1.9 MB more at peak; with the direct limit pinned it holds about as much as `heap64`.
  These loads never fill a 64 MiB heap, so G1 commits no more pages with a higher ceiling.
- **The direct-memory limit changes nothing here.** `heap256d64` measures as `heap256` does, so no load in the harness reaches 64 MiB of direct buffers.
  A burst of large TLS relays, the case docs/dev/QUARKUS-4.md D-3 describes, was not measured.

The Linux proxy ships the larger heap, set explicitly by `proxy.native.max.heap`, for room in bursts these loads do not reach at the cost measured above, and sets no separate direct-memory limit (design/native-image.md "Proxy garbage collector per platform").

## Definitions the shell status bar's menu loads (PR #2976)

Measured 2026-12-06 on a Linux x86_64 box (AMD Ryzen 9 9950X3D2), a native `isx` built from the PR's branch without a PGO profile.
A temporary timing in a command that reaches no Incus ran what the menu adds to `isx shell` before it connects: `ImageDef.loadAll`, then the template's tools, repos and actions through `ActionResolver`.
It ran three times per process, against the built-in definitions plus `incus-spawn-templates` as a search path, 26 definitions in all:

| Template | Tools, actions | `loadAll`, first | Tools and actions, first | Later runs, both |
| --- | --- | --- | --- | --- |
| `tpl-isx-claude` | 9, 1 | 1.2-1.3 ms | 2.0-2.1 ms | 0.9-1.0 ms |
| `tpl-quarkus-ide` | 12, 3 | 1.2-1.4 ms | 2.1-2.3 ms | 0.9-1.0 ms |

A shell is one process and pays the first column pair once: about 3.5 ms, of which most of the second is loading the tool definitions the first time.
With only the built-in definitions, `loadAll` takes 0.4-0.5 ms.
When this was measured, every `isx shell` and TUI shell paid it, since the bar is always on; it adds no Incus request.
Since PR #3713, `isx shell` skips the `loadAll` column when the instance's build record is complete, and still pays for the tools and actions.
That saving is the column's own figure; the flow was not measured again.
Not done: deferring it to the first F12, since the bar decides up front whether F12 is its own or the program's from whether the menu has any action.

## The shell status bar's repaint per output frame (PR #2976)

Measured 2026-12-06 on the same Linux x86_64 box, JVM, with no terminal and no Incus: a harness wrote 256 MiB of log lines through `ShellStatusBar.writeOutput` into a stream that only counts bytes, against the same frames written and flushed without the bar.
It counts what isx itself adds to a large `cat` in a shell, not what the terminal takes to draw it.

| Frame | Without the bar | With the bar | Bytes the bar adds |
| --- | --- | --- | --- |
| 4 KiB | 1-2 ms | 222-246 ms | 11% |
| 32 KiB | 2-3 ms | 159-165 ms | 1.4% |

The bar's own time is under 1 ms per MiB, mostly scanning the output for where an escape sequence ends, so isx passes on well over 1 GB/s.
The bytes it adds are its region and two rows after every frame, which the terminal parses as well; smaller frames pay more of them.
Not measured: a real `cat` in `isx shell` against a real Incus and terminal, where the terminal's drawing is the likely limit.

## isx-trust scans (PR #3003)

Measured 2026-12-07 on a live `tpl-java` container with `java-25-openjdk-src` installed: one `find -H` scan of `/opt`, `/usr/local` and `/usr/lib/jvm`, as `isx-trust` runs it.
`isx-trust --settle` repeats that scan once before its settle pauses and once after each of them.

| Scan | Files walked | Time per scan |
| --- | --- | --- |
| Without pruning | about 89,400 | 160 ms |
| Pruning the first head's list: `full_sources`, `generated_sources`, `.git`, `node_modules`, `jmods`, `legal`, `man`, `doc`, `include`, `__pycache__` | about 1,500 | 2.3 ms |

The JDK's two source trees hold 87,906 of the files walked, 98.3%, and the pruned scan found the same trust stores.
Not measured: the shipped list, which drops `node_modules`, `man`, `doc` and `include` from it and keeps the two JDK source trees.

## The CLI without Quarkus' container, and its documentation packed (PR #3000)

Measured 2026-12-07 by the change's author on a Linux box (x86_64), native builds with Oracle GraalVM 25.0.5, before the change and after it.
`isx --help`, 50 runs with a warm page cache: median 4.28 ms before (min 3.66, p90 4.71), 2.64 ms after (min 2.39, p90 3.30).
The CLI binary went from 43,846,776 to 40,832,120 bytes, and the proxy's from 108,989,776 to 100,732,240.
The CLI's part comes from the CDI container it no longer carries, Aesh's Windows DLL, and the documentation `isx ask` reads.
That documentation was 50 Markdown resources of 1.89 MB together, and is one gzipped resource of 636 KB (`scripts/pack-help-docs.sh`), about 1.25 MB less in the image.
The proxy's part comes from folding `Platform`'s checks, which drops the macOS-only classes from a Linux build.

In the merged proxy profile before the change, the `saturate` load's plaintext `/health` requests outnumbered those of the TLS, model and cache loads 20 to 50 times.
So a collection runs `bench/proxy-saturate.collect.hf.yaml`, a short burst, in place of the full ladder.

## The guest's Incus forwarder: one process against socat's fork per connection, on a Mac (issue #3002)

Measured 2026-12-07 by the Mac runner (Mac18,5, 16 GiB, macOS 27.2.1), on mains power and otherwise idle, in the VM isx starts (2 vCPUs, 6.4 GiB).
One `isx` built natively from `main` at `4fb4ecf5`, with its `isx-vm` beside it, ran both sides; only the appliance differed.
socat: the `appliance-aarch64` of `main` at `95ad3be7`.
The new forwarder: the PR's `appliance-aarch64`, built from `39a74ae8`, which is `95ad3be7` merged with the PR at `2b40867f`.
In the two root filesystems only `isx-agent`, `isx-start-vsock-forwarder` and the new `isx-vsock-forwarder` differ.
Each side was booted with `ISX_APPLIANCE_DIR` and a freshly extracted root disk on the same data disk, and the booted root disk was checked to hold that side's agent.
N=10 running instances branched from `tpl-minimal`; five rounds, the order of the two sides alternating each round.
Per side and round: `isx overview` five times (the round's median), then 50 concurrent `isx exec <instance> -- true` spread over the ten instances, then `appliance/measure-tunnel.sh` with `RUNS=0 HELD="0 150" ROOM=192`.
Each cell is the median of the five rounds, then the range over the rounds.

| | socat | new forwarder |
|---|---|---|
| `isx overview`, ms | 78 (76-96) | 72 (71-73) |
| 50 concurrent `isx exec`, wall of the burst, ms | 731 (717-755) | 706 (692-722) |
| 50 concurrent `isx exec`, median of each, ms | 475 (464-488) | 457 (446-477) |
| `GET /1.0`, a new connection per request, 0 held, ms | 0.282 (0.279-0.284) | 0.247 (0.235-0.266) |
| the same with 150 connections held, ms | 0.291 (0.287-0.300) | 0.257 (0.254-0.291) |
| `GET /1.0`, one connection for all, 0 held, ms | 0.117 (0.109-0.128) | 0.116 (0.115-0.141) |
| the same with 150 connections held, ms | 0.122 (0.113-0.128) | 0.118 (0.115-0.143) |

Nothing failed on either side: every `isx exec` and `isx overview` exited 0, every burst of 70 and 120 `GET /1.0` was answered in full, and the forwarder was back to its listener within 14 ms after each burst.
**The new forwarder is faster where a connection is opened, and by little.**
A new connection costs about 35 µs less (0.247 against 0.282 ms), outside the rounds' spread; on a connection already open the two are the same.
That shows as about 6 ms (8%) on `isx overview`, whose ranges do not overlap, and about 25 ms (3%) on a burst of 50 `isx exec`, whose ranges overlap slightly.
An `isx exec` is dominated by work in the instance, not by the tunnel.

## A directory push as one tar stream (issue #3020)

Measured 2026-12-07 in an isx instance (32 logical CPUs, Fedora 45, Linux 7.3), against the nested Incus 6.23 that `scripts/local-incus.sh` sets up, into a running `images:fedora/43` container with GNU tar 1.35.
Both sides ran in one JVM from the PR's build: the tar stream through `IncusApi.filePushRecursive`, and the per-file push through `IncusApi.pushEach`, which makes the requests the push made before it.
Each tree was pushed twice, into an empty directory each time.
After each push both trees in the guest were listed with mode, size, owner and link target, and the two listings were the same.

| Tree | Entries | Size | Tar stream, ms | Per file, ms |
| --- | --- | --- | --- | --- |
| Maven 3.10.2 | 99 | 11 MB | 47, 30 | 256, 114 |
| OpenJDK 25 without its sources (208 symlinks) | 468 | 301 MB | 237, 191 | 805, 876 |
| OpenJDK 25's `generated_sources` | 1326 | 28 MB | 94, 78 | 1491, 1381 |

**A tree of hundreds of files goes three to eighteen times faster.**
The per-file push grows with the number of entries, the tar stream mostly with the bytes.

Small trees of one-line files, the mean of nine pushes after one discarded:

| Entries | Tar stream, ms | Per file, ms |
| --- | --- | --- |
| 8 | 13.7 | 10.6 |
| 16 | 16.5 to 17.8 | 17.2 to 20.2 |

**Below about 16 entries the per-file push is as fast or faster**: this crossover is what `IncusApi.TAR_MIN_ENTRIES` was chosen from.

With GNU tar removed from the guest, the Maven tree went a file at a time after the extraction script's own exit, in 139 ms against about 114 to 256 ms per file alone.

On the same Incus, with GNU tar removed, the OpenJDK tree went a file at a time in 1126 ms, and again over the first copy in 995 ms, every one of its 208 symlinks replaced.

## A container build from scratch boots once (PR #3014)

**Booting a from-scratch container build once instead of twice took about 1.3 s (19%) off `isx build tpl-minimal`.**
The old flow started the build with Incus's default ID mapping, wrote the container security settings, stopped it, attached `/dev/net/tun` and started it again.
That made Incus shift the root filesystem's IDs twice and boot systemd twice.
Now the settings and the device are in place before the only start.

Measured for the PR, opened on 2026-12-07, against Incus 6.23 on a btrfs pool set up by `scripts/local-incus.sh` inside a container.
The base was `main` at `1fc6bc232` (two boots) and the head was this PR's branch (one boot), each in its own worktree.
Both sides carried the same measurement-only patch that drops the `tun` device, which Incus refuses in a nested container.
Three warm rounds of `isx build tpl-minimal --yes`, alternating the two sides, in seconds:

| side | rounds | median |
|---|---|---|
| base, two boots | 6.964, 6.290, 6.570 | 6.570 |
| head, one boot | 5.042, 5.572, 5.307 | 5.307 |

The head's three rounds are all below the base's lowest.
`incus config show --expanded` of the two built templates matched in every key and device that Incus does not regenerate.

What this does not cover: a VM build, which was not changed; the `tun` device and shifted host-resource mounts, which the nested kernel refused; and the host's hardware, which was not recorded.
The head measured predates the `systemctl reset-failed` exec the build later gained after its wait for systemd.
That exec is one more command in the guest.

## The exposed host ports' relay buffers (issue #3021)

Measured 2026-12-08 in an isx instance (Incus container, AMD Ryzen 9 9950X3D2, 32 threads, Fedora 45, kernel 7.3.6), on the JVM (OpenJDK 25.0.5).
A throwaway JUnit harness, kept outside the repository, sent 4 GiB through `HostPortRelay` on loopback, once from the guest side to the service (`up`) and once back (`down`), four rounds each, in 256 KiB writes.
`main` (`d3503c9f6`) reads each direction into a fixed 64 KiB buffer.
The change reads into 4 KiB, moves to 64 KiB on a full read while more waits, and drops back to 4 KiB whenever a read leaves nothing waiting.
A first version of it doubled the buffer on each such read, through 8, 16 and 32 KiB, rather than moving straight to 64 KiB; it is measured beside the final one.
Each version ran on its own JVM, interleaved with runs of `main`: four runs of `main` and of the doubling version, then two of the final version and two more of `main`.

| | `main`, 6 runs | doubling, 4 runs | final, 2 runs |
|---|---|---|---|
| `up`, 4 rounds a run | 4,768 to 6,964 MB/s | 5,122 to 6,827 MB/s | 5,300 to 6,636 MB/s |
| `down`, 4 rounds a run | 5,350 to 6,938 MB/s | 5,451 to 6,596 MB/s | 5,861 to 6,616 MB/s |

Reading it:

- **Bulk throughput does not move.** The ranges overlap almost entirely, and the spread between one build's rounds is larger than any gap between the builds.
- **Only a sender faster than the relay was measured.** It never empties the socket mid-transfer, so the buffer never drops back to 4 KiB there; a slower sender, which allocates the 64 KiB buffer again for each burst, was not measured.
- **An idle connection holds 8 KiB instead of 128 KiB.** That follows from the code, not a measurement: each of its two directions waits in a read with a 4 KiB buffer, whatever it carried before.
  A hundred idle connections hold 0.78 MiB of heap rather than 12.5 MiB.
- The native binary was not measured; its copy loop is the same blocking read and write.

## hc reconnecting to a lost machine (PR #3105)

hc 0.1.23 reconnects to a machine whose core went away by itself, which is why `HcIntegration` never targets the start alias (design/mcp.md "herdr's core, hc").
After `hc server stop` on a machine that stays reachable, hc had started the core again within about 1 s, twice in a row (2026-12-09, on Linux, a machine reached through `--via` with its own `HOME`).
For a machine that could not be reached, the PR's own testing saw hc retry with backoff and reconnect about 30 s after the machine was back; this note did not reproduce that figure.

## The usage tap's JSON body (PR #3091, issue #3530)

`ApiActivity.UsageTap` holds a plain JSON answer in an array that grows as chunks arrive, so the array is usually longer than the body.
It parses the body where it is, by its offset and length (`Jjq.parseForeign(byte[], int, int, String)`), which jjq offers since 0.3.
Before, it copied out every body that did not fill its array.

Measured 2026-12-23 in an isx instance (AMD Ryzen 9 9950X3D2, Fedora 45, kernel 7.3.9), on the JVM (OpenJDK 25.0.5.1, G1), with jjq 0.3.1.
A harness outside the repository parsed bodies shaped like a Messages answer, whose text is one string, and read the usage at each end.
Each cell is the CPU time of its thread, the median of 15 samples, in two runs, and what it allocated.

| Body, in an array of | Copied out | In place |
|---|---|---|
| 200 B, 1 KiB | 0.33 to 0.63 µs, 1.2 KB | 0.29 to 0.52 µs, 1.0 KB |
| 3 KiB, 4 KiB | 1.8 to 2.9 µs, 4.0 KB | 1.7 to 2.8 µs, 1.0 KB |
| 96 KiB, 128 KiB | 53 to 87 µs, 99 KB | 49 to 75 µs, 1.0 KB |
| 1 MiB and a byte, 2 MiB | 572 to 892 µs, 1.0 MB | 526 to 865 µs, 1.0 KB |
| 3 MiB, 4 MiB | 1.71 to 1.73 ms, 3.1 MB | 1.58 to 1.59 ms, 1.0 KB |

- **In place was faster at every size, by 3 to 17%**, and it saves an allocation as large as the body.
  A body with more strings and objects allocates its tree on top, either way.
- **The array's unused tail costs nothing now**, since jjq validates and parses the given range alone.
  A first version of PR #3091, on jjq 0.2.4, had to blank the tail and parse the whole array, which measured slower than the copy: 2 MiB and one byte in 4 MiB took 1,050 µs against 776 µs.
- The host was shared and busy, with a load average of 50 to 80 on its 32 threads, so compare the two columns of a run, not the two runs.
- **In a native image**, built with the box's GraalVM at `-O3 -march=haswell` without a profile, in place was faster at every size too, in two runs of wall time; the load made them too noisy to give a figure.
- Not measured: the released proxy, which is built with a profile, and a whole call through it.
  A streamed answer, the usual kind, holds one short line at a time and gains nothing anyone would notice.

## The Mac relay's Unix-socket buffers (issue #3113)

Measured 2026-12-11 by the Mac runner (Mac18,5, 16 GiB, macOS 27.2.1), on mains power, load average about 2, in the VM isx starts (2 vCPUs, 6.4 GiB, appliance 0.6.3).
`isx` was Homebrew's 0.6.3 (`3b65b464c`); beside it ran an `isx-vm` built with `launcher/build-isx-vm.sh` from PR #3147 before it set the buffers, in three builds that differ in one place: each socket the relay accepts on the Mac's side gets `SO_SNDBUF` and `SO_RCVBUF` left unset (macOS's `net.local.stream.sendspace` and `recvspace`, 8 KiB), or set to 64 KiB, or to 256 KiB.
None of the three was committed as measured; the relay now sets `SO_SNDBUF` alone, to 64 KiB (design/macos-and-vms.md "The launcher's relay").
Five rounds, the order of the three builds rotating each round; each build restarts the VM, and the launcher the VM runs was checked to be that build.
Per build and round: four 1 GiB transfers each way through `vm.incus.sock` with `curl`, a `GET` and a `POST` of `/1.0/instances/<i>/files` on one Incus container (Fedora 45) branched from `tpl-minimal`, the first transfer of each round dropped as a warm-up; then `appliance/measure-tunnel.sh` with `RUNS=0 BURSTS="" HELD=192 ROOM=192`.
The relay's CPU is the launcher process's CPU time across each transfer (`ps -o cputime`, 10 ms resolution).
Its system calls were not counted: `dtruss` needs root, which the runner does not have.
Each cell is the median of 15 transfers, then their range; the memory rows are the median of 5 rounds.

| | 8 KiB (default) | 64 KiB | 256 KiB |
|---|---|---|---|
| download, MiB/s | 603 (564-627) | 621 (522-645) | 619 (571-649) |
| upload, MiB/s | 467 (458-484) | 474 (454-493) | 468 (457-495) |
| launcher CPU per GiB downloaded, ms | 480 (470-500) | 420 (410-430) | 420 (420-430) |
| launcher CPU per GiB uploaded, ms | 730 (720-740) | 720 (710-730) | 730 (710-740) |
| launcher resident memory, idle after the transfers, MB | 24.2 | 24.2 | 24.2 |
| added by 192 connections held, MB | 0.21 | 0.21 | 0.16 |

Every round accepted all 192 connections, and the tunnel never wedged.
On 2026-12-12 the same held-connections check ran five times more on a native build of the committed relay (PR #3147, with the same launcher sources as at `92a1fd10c`): each time all 192 were accepted and still open at the end, and the tunnel answered afterwards.
Reading it:

- **Throughput does not move.** The ranges overlap: the relay's socket buffers do not set the pace.
  Incus does, for a download ("What caps a transfer through the Mac's tunnel (issue #3173)").
- **A larger buffer saves the launcher about 60 ms of CPU per GiB downloaded (12%), and nothing uploaded.** Downloading, the relay writes to the Mac's socket, and 8 KiB of room means a write for every 8 KiB of each 64 KiB chunk it reads; uploading, its reads are bounded by the same 8 KiB, and that costs nothing measurable beside the framework's side.
  64 KiB gets all of it; 256 KiB adds nothing.
  The upload could not have shown a gain, since the relay's buffers do not bound one; the client's set how much the relay reads at a time (`curl` here, `isx` in use; design/macos-and-vms.md "The launcher's relay"), which saves launcher CPU but did not speed an upload through Incus (#3173).
  That the relay's buffers do not bound an upload comes from reading XNU's source, `uipc_send` and `uipc_rcvd` in `bsd/kern/uipc_usrreq.c`, not from a measurement; the client's side is measured in the upload rows of "What caps a transfer through the Mac's tunnel (issue #3173)".
- **The backpressure buffer needs no change.** The relay allocates a direction's pending buffer only when a write would block and frees it when it drains; the launcher's memory is the same at every buffer size, and 192 held connections add 0.2 MB.
  A larger socket buffer moves memory into the kernel instead: up to its size per connection when downloads are stalled, which the launcher's resident memory does not show and which was not measured.

## The guest forwarder's copy loop: a kept pending buffer, edge-triggered epoll, splice (issue #3113)

Measured 2026-12-11 by the Mac runner, inside the VM isx starts on it (2 vCPUs of a Mac18,5, guest kernel 7.3.8, appliance 0.6.3), in an Incus container (Fedora 45) branched from `tpl-minimal`; the guest's load average was 0.3.
`bench/forwarder-copy.sh --rounds=5` from PR #3147, on `main`'s forwarder and three variants of it, each built against musl with `musl-gcc` 1.2.6, as the appliance's forwarder is, and each passing `appliance/forwarder/test-forwarder.c` in full built that way:

- **pending**: a direction keeps its 64 KiB pending buffer from the first time a write would block until the connection ends, rather than allocating and freeing one each time.
- **et**: each connection's two sockets are added to epoll once, edge-triggered, and never modified.
  A read goes on to `EAGAIN` or end of file, since a short read no longer means the next readiness is reported: stopping there lost the end of file of a target that closed while its last data waited.
- **splice**: each direction moves data socket to pipe to socket with `splice`, and the pipe's contents are the direction's pending data.
  Two pipes per connection, made on first use.

The harness uses Unix sockets on both sides: vsock's own cost is left out, and splice from vsock is not exercised.
`/proc/<pid>/schedstat` does not exist on the appliance's kernel, so the forwarder's CPU was read from `/proc/<pid>/task/*/sched` (`se.sum_exec_runtime`); the harness reads either.
Each cell is the median of five rounds, then their range.

| | `main` | pending | et | splice |
|---|---|---|---|---|
| 1 GiB download, wall ms | 117 (112-127) | 117 (104-118) | 123 (118-128) | 74 (70-101) |
| forwarder CPU, ms | 80.6 (73.7-90.5) | 82.7 (76.9-87.6) | 87.4 (79.5-98.8) | 28.2 (27.5-30.3) |
| 1 GiB upload, wall ms | 123 (108-124) | 112 (102-117) | 118 (107-125) | 68 (64-118) |
| forwarder CPU, ms | 87.0 (67.9-89.6) | 75.9 (73.0-87.2) | 92.5 (67.6-97.2) | 28.9 (27.3-31.9) |
| 2000 short connections one at a time, wall ms | 62 (53-73) | 61 (54-62) | 61 (45-74) | 66 (49-73) |
| forwarder CPU, ms | 16.5 (16.5-23.4) | 16.8 (16.3-23.3) | 16.7 (12.8-23.8) | 21.4 (16.3-23.0) |
| 2000 short connections, 32 at a time, wall ms | 16 (15-18) | 20 (16-20) | 19 (15-22) | 23 (21-25) |
| forwarder CPU, ms | 11.0 (10.0-11.7) | 10.9 (10.0-12.7) | 12.3 (10.0-13.1) | 15.5 (13.7-16.3) |

The same comparison built against glibc (gcc 16.2.1) the same day gave the same picture: pending and et within `main`'s ranges, splice at 31 against 79 ms of CPU for a GiB downloaded and 24 against 16 ms for 2000 short connections one at a time.
Reading it:

- **The kept pending buffer and edge-triggered epoll change nothing measurable.** Every range overlaps `main`'s, against musl's malloc as against glibc's.
- **splice saves about 52 ms of the forwarder's CPU per GiB, and costs about 2.5 µs more per short connection.** The bulk saving is the copy into and out of the scratch buffer.
  The short-connection cost is the two pipes each connection makes and closes: 21.4 against 16.5 ms over 2000 connections one at a time, with overlapping ranges, and 15.5 against 11.0 ms 32 at a time, without; either is nothing beside an Incus API call of milliseconds.
  Its bulk wall time also falls here, from about 120 to 70 ms, though the ranges reach 100 and 118 ms: the load generator shares the guest's two CPUs.
- **The forwarder is a small part of a transfer's cost.** Through `vm.incus.sock` a GiB takes about 1.7 s down and 2.2 s up ("The Mac relay's Unix-socket buffers"), and the forwarder's 80 ms of CPU in this harness is about 5% of that, so splice can save little of it if the real path costs the forwarder the same; the launcher's relay, at about 30% of one core, is not CPU-bound.
  A hybrid that moves a connection to splice only after it has carried some data was not tried; it would pay no pipe cost on a short call, but through the real path splice saved nothing for it to keep ("What caps a transfer through the Mac's tunnel (issue #3173)").
- **On the appliance's real path splice saved nothing.** There one side is vsock, which these sockets do not stand in for.
  It was measured in "What caps a transfer through the Mac's tunnel (issue #3173)".

## What caps a transfer through the Mac's tunnel (issue #3173)

Measured 2026-12-12 by the Mac runner (Mac18,5, 16 GiB, macOS 27.2.1), on mains power, load average 2 to 4, in the VM isx starts (2 vCPUs, 6.4 GiB, appliance 0.6.4, Incus 7.0.2, guest kernel 7.3.8).
Its `isx-vm` was a native build of PR #3177 at `d31513e1a`, whose relay sets `SO_SNDBUF` alone, to 64 KiB.
The VM ran with the arguments isx starts it with, plus two vsock ports, 9999 and 9998, each relayed from a socket on the Mac by `--vsock`.
In an Incus container (Fedora 45) branched from `tpl-minimal`, a sink and source that reads or writes a given number of bytes listened on vsock 9999 itself, and on a Unix socket behind the appliance's forwarder (`appliance/forwarder/isx-vsock-forwarder.c`, built with `musl-gcc`) on vsock 9998.
So each path adds one part to the one before it: the relay and the framework's vsock, then the forwarder, then Incus (`GET` and `POST` of `/1.0/instances/<i>/files` with a 1 GiB file, through `vm.incus.sock`).
The clients ran on the Mac in Python 3.9.6, sending or reading 64 KiB at a time from memory, with the client's `SO_SNDBUF` left at macOS's 8 KiB unless a row says otherwise.
Five rounds, the paths' order rotating each round; four 1 GiB transfers per cell and round, the first dropped; each cell is the median of 15 transfers, then their range.
The launcher's CPU is read as in "The Mac relay's Unix-socket buffers (issue #3113)", the forwarder's from `/proc/<pid>/task/*/sched`.

| 1 GiB, each way | relay and vsock | and the forwarder | and Incus |
|---|---|---|---|
| download, MiB/s | 1471 (1385-1492) | 1359 (1311-1393) | 820 (780-846) |
| upload, MiB/s | 709 (689-729) | 699 (617-711) | 491 (464-518) |
| launcher CPU per GiB downloaded, ms | 390 (390-420) | 410 (390-430) | 380 (370-400) |
| launcher CPU per GiB uploaded, ms | 730 (690-750) | 720 (710-750) | 700 (700-720) |

Uploads with the client's `SO_SNDBUF` set, in separate runs of the same shape:

| client `SO_SNDBUF` | through Incus, MiB/s | launcher CPU per GiB, ms | relay and vsock only, MiB/s | launcher CPU per GiB, ms |
|---|---|---|---|---|
| 8 KiB (default) | 498 (484-507) | 710 (690-720) | 711 (702-739) | 720 (680-730) |
| 64 KiB | 498 (473-540) | 510 (500-520) | 761 (753-812) | 520 (510-530) |
| 256 KiB | 507 (475-525) | 510 (500-520) | not run | not run |

`curl -T` uploading the same GiB from a file through Incus took 420 MiB/s (404-426, five transfers) and 720 ms of launcher CPU per GiB.

The forwarder's copy loop on the real path: `main`'s forwarder and the splice variant of "The guest forwarder's copy loop" took turns on vsock 9998, five rounds:

| | `main` | splice |
|---|---|---|
| 1 GiB download, MiB/s | 1364 (1329-1459) | 1378 (1344-1409) |
| forwarder CPU per GiB, ms | 129 (115-243) | 124 (77-145) |
| 1 GiB upload, MiB/s | 703 (693-711) | 703 (643-709) |
| forwarder CPU per GiB, ms | 438 (433-504) | 447 (440-1004) |
| 2000 short connections one at a time, s | 0.257 (0.247-0.271) | 0.259 (0.242-0.277) |
| forwarder CPU, ms | 36.9 (36.7-37.8) | 44.5 (37.7-47.3) |

Reading it:

- **Incus sets the pace of a download.** The relay and the framework's vsock carry about 1470 MiB/s and the forwarder takes 8% of that; serving a file from Incus brings it to 820.
  #3113's 610 MiB/s was `curl`'s; this client reads the same path at 820, so the client accounts for part of that gap.
- **An upload runs at half a download's rate before the forwarder or Incus.** The relay and vsock carry about 710 MiB/s toward the guest; the forwarder costs nothing measurable there, and Incus writing the file brings it to about 490.
  Which part of the 710 is the framework's and which the guest kernel's was not split: every path here goes through the relay, and a harness that reads the framework's vsock connection without it was not built.
  The relay is not bound by its CPU there: 730 ms per GiB over about 1.4 s is about half a core.
- **The client's send buffer saves the launcher CPU on an upload, not time through Incus.** At 64 KiB the launcher took 28% less CPU per GiB uploaded on both paths, and the relay and vsock alone ran 7% faster; through Incus the rate did not move.
  That matches what the relay's own send buffer does for a download, and isx now sets that size on its own sockets to Incus (#3181, design/macos-and-vms.md "macOS vsock robustness").
  Through isx itself (`IncusApi.filePush` of a 1 GiB file, the JVM build of PR #3183 against its parent, five rounds alternating, 15 pushes each, on 2026-12-12 with the load average at 4 to 5), the launcher took 510 ms of CPU per GiB (500-530) against 610 (600-620), 16% less, at 433 MiB/s on both sides (423-443 against 417-446).
  isx streams a file with less launcher CPU than the Python client at the default size to begin with, so it gains less than that client's 28%; the channel reads back 65536 bytes on macOS, against 8192 by default.
- **splice saves nothing through the real path.** With vsock on one side, the forwarder spends about 130 ms of CPU per GiB downloaded and 440 uploaded, against 80 ms in the Unix-socket harness, and splice saves none of it; a short connection costs it about 20% more CPU.
  A hybrid that moves a connection to splice only after it has carried some data was not built: with no saving on bulk transfers, there is nothing for it to keep.

## How `isx-vm` uses Virtualization.framework on the transfer path (issue #3198)

Read on 2026-12-13 from isx's source at `51e3eeff0`, from Linux 7.3.8's source (the appliance kernel's pin in `appliance/kernel/build-kernel.sh`) and from the appliance's kernel fragments.
Each finding says what a measurement on the Mac had to settle; "Measured on the Mac" at the end of this section settles it.
In short: the framework's descriptor was the upload's cap, and the relay now gives it a chunk of send buffer (item 1); nothing else measured moved a transfer.
The measurements use `bench/vz-transfer.py`, which runs the #3173 method (five rounds, four 1 GiB transfers per cell and round, the first dropped, median and range) on the relay-and-vsock path and through Incus.
Through its own sink and source, not through Incus, it also reports the guest's per-CPU load during each transfer and the guest socket's vsock buffer.

**1. The vsock device and how the relay uses it.**

- **isx at `51e3eeff0`.** One `VZVirtioSocketDeviceConfiguration`, which has no properties to set (`launcher/Sources/isx-vm/Launcher.swift`).
  Each host connection gets its own guest connection from `connect(toPort:)`.
  The relay reads and writes at most 64 KiB at a time (`Relay.chunk`).
  It sets `SO_SNDBUF` to 64 KiB on the Mac's client socket alone (`Relay.hostBuffers`), never on the descriptor of the `VZVirtioSocketConnection`.
- **The framework's descriptor on an upload.** An upload's writes go to that descriptor.
  If it is a Unix stream socket with macOS's default send buffer of 8 KiB, each 64 KiB chunk takes eight writes.
  A download paid exactly that cost before the relay raised the client socket's buffer in #3113.
  The comparison has to keep the client's own buffer out of it: the launcher's 730 ms of CPU per GiB uploaded in "What caps a transfer through the Mac's tunnel (issue #3173)" was measured with the client's 8 KiB send buffer, which that section showed costs about 210 ms of it.
  With the client at 64 KiB the launcher took about 520 ms per GiB uploaded against 390 ms per GiB downloaded, so at most the remaining 130 ms or so can be the descriptor's.
  The Mac has to show the descriptor's kind and its `SO_SNDBUF`, and whether raising it to 64 KiB saves launcher CPU or time, with the client's send buffer at 64 KiB on both sides of the comparison.
- **The guest's credit window.** Each guest vsock socket has a buffer of 256 KiB by default, and 256 KiB at most (`VSOCK_DEFAULT_BUFFER_SIZE` and `VSOCK_DEFAULT_BUFFER_MAX_SIZE`, `net/vmw_vsock/af_vsock.c`).
  The guest advertises that size as its credit (`buf_alloc`), so at most 256 KiB toward a guest socket is in flight.
  A sender is also capped at its own buffer (`virtio_transport_tx_buf_size`, `net/vmw_vsock/virtio_transport_common.c`), so a download from the guest is bounded at 256 KiB in flight whatever the framework advertises.
  The receiver sends a credit update when its reader has consumed all but 64 KiB of the window since its last update, or has emptied the socket's queue (`virtio_transport_stream_do_dequeue`).
  No sysctl or kernel option sets it: only `SO_VM_SOCKETS_BUFFER_MAX_SIZE` and `SO_VM_SOCKETS_BUFFER_SIZE` on a socket do, and an accepted socket takes its listener's sizes.
  Neither the appliance's forwarder (`appliance/forwarder/isx-vsock-forwarder.c`) nor Incus sets them.
  `vz-transfer.py serve --vsock-buffer` measures what a larger window gives; a gain would be one `setsockopt` pair on the forwarder's listener.
- **The guest's receive buffers.** The driver fills its receive queue with buffers of 4 KiB less the socket buffer's overhead each (`VIRTIO_VSOCK_DEFAULT_RX_BUF_SIZE`, `include/linux/virtio_vsock.h`), and each holds a 44-byte header too.
  So every packet toward the guest carries less than 4 KiB: about 290,000 packets per GiB uploaded, each a used descriptor for the device and a buffer for the guest to refill.
  The guest sends packets of up to 64 KiB toward the Mac (`VIRTIO_VSOCK_MAX_PKT_BUF_SIZE`), about 16,000 per GiB downloaded.
  The receive side runs as one work item under one mutex (`virtio_transport_rx_work`, `net/vmw_vsock/virtio_transport.c`), so the whole device's receiving is serialized on one guest CPU at a time.
  The size is a constant of the source, not a configuration option, so changing it is a kernel patch, not a fragment.
  This asymmetry was a candidate for why an upload runs at half a download's rate.
  A busy guest CPU alone would not have settled it, since the reader's copy in the container runs in the guest too, so `vz-transfer.py` reports the largest kernel share (system, irq and softirq) of any guest CPU apart from the busiest CPU's total.

**2. The other virtio devices on the path.**

- **Block.** Each disk is a `VZDiskImageStorageDeviceAttachment` with `cachingMode: .cached`; the root and data disks use `synchronizationMode: .fsync` and the swap disk `.none` (design/macos-and-vms.md "The launcher's machine").
  An upload through Incus ends in a write to the data disk, so the cache mode can matter there; a write that Incus does not flush never reaches `fsync()`.
  `.uncached` and `.automatic` are the other cache modes, and `.full` is the only stronger synchronization.
  `.none` on a durable disk would give up the guest's flushes reaching the Mac's disk, so it is not a candidate.
  The Mac can measure `.cached` against `.automatic` on the upload through Incus.
- **NVMe.** `VZNVMExpressControllerDeviceConfiguration` (macOS 14) needs NVMe in the guest kernel, and the appliance's fragments do not build it (`appliance/kernel/isx.config`).
  Trying it means a kernel built with `CONFIG_BLK_DEV_NVME` and a launcher built with the controller, both for a measurement only.
- **Other attachments.** `VZDiskBlockDeviceStorageDeviceAttachment` attaches a host block device such as `/dev/disk4`, not a file, so it does not apply to `disk.img`.
  `VZNetworkBlockDeviceStorageDeviceAttachment` serves a disk over NBD, which isx has no server for.
- **The NAT network device.** A transfer isx makes goes over vsock, never the network device, so the device is not on this path.

**3. CPUs and memory.**

- isx gives the VM the Mac's performance cores (`VmManager.detectCpus`, from `CpuInfo.performanceCores`), unless `ISX_VM_CPUS` sets the count.
  The VM measured in #3173 had 2 vCPUs.
- The guest receives on one CPU at a time (item 1), and the reader in the container takes another.
  With 2 vCPUs the two compete with Incus, the forwarder and the guest's own interrupts.
  `vz-transfer.py` reports the busiest guest CPU and the sum over all of them, at 2 vCPUs and at 4 (`ISX_VM_CPUS=4`).
- Memory does not bound a transfer that the guest streams; the page cache bounds an upload that Incus writes only when the file exceeds it.

**4. Framework options isx does not use.**
The launcher is built for macOS 15 (`launcher/Package.swift`).

- **Memory balloon** (`VZVirtioTraditionalMemoryBalloonDeviceConfiguration`): absent on purpose (design/macos-and-vms.md "The launcher's machine"), and not on the transfer path.
- **Rosetta** (`VZLinuxRosettaDirectoryShare`): runs x86_64 binaries in the guest; not on the transfer path.
- **NVMe**: see item 2.
- **`VZVirtioFileSystemDeviceConfiguration`**: isx shares the home read-only with it already.
  A file staged in a read-only share and read by the guest would carry an upload without vsock.
  That is a different route around the tunnel, so it belongs with the bypass decision after both audits; its read rate in the guest is cheap to measure (a 1 GiB file in a shared folder, read with `dd` after dropping the guest's page cache).
- **Newer properties** of `VZVirtualMachineConfiguration` and the vsock classes in macOS 26 and 27: to be listed from the Mac's SDK headers, since no SDK is on Linux.

**5. The guest kernel.**
The appliance kernel builds full preemption (`CONFIG_PREEMPT`), `CONFIG_HZ_1000`, `CONFIG_NO_HZ_IDLE`, and virtio vsock, PCI and MMIO built in (`appliance/kernel/isx.config`).
No kernel option sizes vsock's buffers or its receive buffers: both are the constants of item 1.
Full preemption and a 1000 Hz tick cost some throughput for latency; whether that shows on a transfer is what a measurement at `CONFIG_PREEMPT_VOLUNTARY` would say, and it would need a kernel build and a Mac boot.

**Measured on the Mac.**
On the Mac runner (Mac18,5, Apple M6, 16 GiB), macOS 27.2.1, appliance 0.6.3, on mains power with nothing else running, load about 2 before the runs.
The VM had 6553 MiB and 2 vCPUs unless a row says 4, and `isx-vm` was started by hand with isx's arguments plus `--vsock 9999=/tmp/vz9999.sock --vsock 9998=/tmp/vz9998.sock`.
`vz-transfer.py serve` ran as root in a privileged Fedora container branched from `tpl-minimal`, with lxcfs's `/proc/stat` unmounted so the CPU columns are the guest kernel's, softirq included; port 9998 had a 1 MiB vsock window.
Every cell is 5 rounds of 4 transfers of 1 GiB, the first of each round dropped: median, range in brackets.
The client's send buffer was not recorded; the handoff's command set no `--sndbuf`, which leaves macOS's 8 KiB, and every row used the same client, so each comparison holds while the launcher's CPU per GiB uploaded includes the client's share.
Throughput in MiB/s, launcher CPU in ms per GiB, guest CPU as a share of one CPU (busiest one, then all summed).

| `isx-vm` | path | up | launcher up | guest up | down | launcher down |
|---|---|---|---|---|---|---|
| Homebrew 0.6.3, 2 vCPUs | relay + vsock | 692 (680-704) | 770 | 0.25 / 0.47 | 1355 (1336-1405) | 460 |
| Homebrew 0.6.3, 4 vCPUs | relay + vsock | 699 (685-709) | 760 | 0.24 / 0.46 | 1402 (1345-1423) | 450 |
| `main` | relay + vsock | 712 (685-722) | 700 | 0.51 / 0.52 | 1536 (1446-1545) | 390 |
| `main` | Incus files API | 584 (570-612) | 700 | | 826 (777-850) | 380 |
| descriptor's buffer set (2fc34648f) | relay + vsock | 1036 (996-1057) | 460 | 0.42 / 0.63 | 1521 (1442-1548) | 390 |
| descriptor's buffer set (2fc34648f) | Incus files API | 792 (739-873) | 440 | | 814 (774-828) | 380 |

- **Item 1, the framework's descriptor: the cap on an upload.**
  `lsof` on `isx-vm` during an upload shows it as a Unix socket (`unix ->0x…`).
  Giving it the same 64 KiB send buffer as the client socket (`Relay.hostBuffers(guest)`) made an upload about 45% faster on the relay and vsock alone (712 to 1036 MiB/s) and about 36% faster through Incus (584 to 792); downloads did not move.
  It cut the launcher's CPU per GiB uploaded by a third, from 700 to 460 ms, with the client's send buffer at macOS's 8 KiB; with isx's 64 KiB client the descriptor's share is at most about 130 ms (item 1's reading), so isx saves less.
  The experiment build and commit 2fc34648f, which makes the change, measured the same (1061 and 1036 MiB/s up).
  `testAGuestThatIsSlowToReadHasRoomQueuedForIt` holds it: a client gets 81,920 bytes out to a guest that has stopped reading, where it got 24,576 at 8 KiB (measured with the test's loop in a probe executable, since the Mac runner has no XCTest).
- **Item 1, the guest's credit window: no gain.**
  Port 9998's 1 MiB window measured the same as 9999's 256 KiB in every run: 706 against 692 MiB/s up and 1422 against 1355 down before the change, 1060 against 1036 up after it, all inside each other's ranges.
  So 4 MiB was not tried, and the forwarder keeps the kernel's default.
- **Item 1, the guest's 4 KiB receive buffers: not the cap.**
  No guest CPU was saturated on an upload: the busiest one's median was at most 0.51 of a CPU in any cell, and 0.79 in its worst round.
  So the kernel patch that would enlarge them was not built.
- **Item 2, the data disk's cache mode: no gain.**
  `cachingMode: .automatic` on the data disk measured 767 (701-817) MiB/s uploaded through Incus against 787 (716-857) with `.cached`, on the experiment build; the launcher's CPU was 440 ms per GiB both ways.
- **Item 3, CPUs: no gain.** 4 vCPUs measured as 2 did, in both directions.
- **Item 4, newer framework APIs.**
  The SDK (Command Line Tools for macOS 27.2) marks 60 declarations in 38 headers `macos(15`, `26` or `27`, and none is new for vsock.
  macOS 15 added USB controllers and mass storage, `VZStorageDevice`, and nested virtualization; none is on the transfer path.
  macOS 26 added `VZVmnetNetworkDeviceAttachment` (the network device, which a transfer does not use) and `VZVirtualMachine.queue`.
  macOS 27 added custom virtio devices (`VZCustomVirtioDeviceConfiguration`, `VZCustomVirtioDevice`, `VZVirtioQueue`), with direct access to the guest's memory (`VZGuestMemoryMapping`) and shared memory regions (`VZVirtioSharedMemoryRegionConfiguration`), plus USB passthrough, EFI secure boot, guest provisioning and a configuration `label`.
  Custom virtio devices are the only ones on a transfer's path: a device of isx's own could carry a transfer without vsock and without a socket on the Mac's side, so they belong with the bypass decision, and they need macOS 27 where isx builds for 15.
- **Item 4, virtio-fs.**
  A 1 GiB file of random bytes in the home share read in the guest at 5.5 to 6.6 GB/s with `dd bs=1M`, the guest's page cache dropped before each of six reads; the file had just been written, so the Mac's page cache held it.
  That is about four times a download through vsock, for the read-only route around the tunnel that item 4 names.

## How isx uses Incus on the transfer path (issue #3199)

Before anything bypasses Incus, this audit checks whether isx, or the appliance's configuration of Incus, is what costs a transfer through Incus its rate ("What caps a transfer through the Mac's tunnel (issue #3173)").
The Linux rounds were measured 2026-12-14 in an isx container (32 cores, 51 GiB, Fedora 45, kernel 7.3.8), on a nested Incus whose `default` pool is btrfs on the host's disk, mounted `compress=zstd:1,discard=async,commit=300` as the appliance mounts its data disk.
The host was shared, with a load average of 2 to 6, so a range's low end is another tenant's work.
The incusd was Fedora's 6.23 package, then 7.0.2 built from source with the appliance's patches `appliance/incus/0001` to `0027`, the incusd the Mac runs.
The container was a plain Fedora 45 one, and every transfer moved 1 GiB of random bytes, which btrfs does not compress.
`bench/incus-transfer.py` drives every route but isx's own: five rounds, the routes' order rotating, four transfers a route and round with the first dropped, so a cell is the median of 15 and their range.
With `CPU_CMD`, it also reads the CPU of every `incusd` process, the `forkfile` helper included, around each transfer.
Where two incusd builds are compared, they took turns in five rounds, incusd and the container restarted at each turn.
The Mac rounds, through the tunnel with and without `0028`, are at the end of this section ("On the Mac").

Every route, on Fedora's incusd 6.23, MiB/s:

| route | upload | download |
|---|---|---|
| files API, `Content-Length` (isx's request) | 1248 (671-1312) | 1318 (972-1353) |
| files API, chunked | 1228 (641-1275) | |
| `/sftp`, one 32 KiB request at a time | 897 (565-957) | 1239 (1155-1329) |
| `/sftp`, 16 requests of 32 KiB in flight | 2375 (939-2652) | 4585 (3792-4902) |
| `/sftp`, 64 requests of 32 KiB in flight | 2538 (967-2741) | |
| `/sftp`, 16 requests of 128 KiB in flight | 2911 (1091-3541) | |
| exec stdin or stdout, `incus exec ... cat` | 1058 (660-1109) | 4473 (4123-4778) |

The appliance's incusd 7.0.2, against the same build with `0028`, which sets the file API's SFTP packet to 128 KiB:

| 1 GiB | 7.0.2 | 7.0.2 and `0028` |
|---|---|---|
| files API upload, MiB/s | 1252 (705-1307) | 2049 (1503-2482) |
| incusd CPU per GiB uploaded, ms | 1490 (1430-1570) | 730 (700-810) |
| files API download, MiB/s | 1284 (513-1376) | 1241 (706-1379) |
| incusd CPU per GiB downloaded, ms | 1860 (1780-2160) | 1880 (1790-2130) |
| `/sftp` upload, 16 of 128 KiB in flight, incusd CPU per GiB, ms | 600 (580-670) | 630 (590-710) |
| isx's `IncusApi.filePush`, MiB/s | 1066 (468-1243) | 2140 (1139-2434) |
| isx's `IncusApi.filePushDirectory`, 256 files of 4 MiB, MiB/s | 1342 (1073-1574) | 1426 (655-1542) |

The download and the isx rows are separate runs of the same shape.
The isx rows ran the JVM build of `main` at `04628e8e5` from a test class, 15 transfers each.

Reading it, item by item:

- **1. isx's requests on the transfer path are not what costs the rate.**
  `IncusApi.filePush` sends one `POST /1.0/instances/<i>/files` with a `Content-Length` and the ownership and mode headers, and streams the file with `transferTo`, which is `sendfile` on Linux (`UnixSocketTransport.writeRequestFromFile`).
  A chunked body measured the same, and `filePush` ran at the files API's rate, so neither the request shape nor isx's write size moves it.
  isx has no pull: it never reads a file back through the files API.
  A directory push of at least `IncusApi.TAR_MIN_ENTRIES` entries is one exec of `tar` (`IncusApi.pushedAsTar`, "A directory push as one tar stream"); a smaller one is a `mkdir` and then one request per entry.
  The exec's stdin goes in frames of `STDIN_CHUNK`, chosen on the Mac in #3044.
- **2. The files API is the slowest way into a container but one, and the cost is inside incusd.**
  Incus serves a file request through an SFTP client of its own, connected to the container's `forkfile` server (`fileSFTPPost` and `fileSFTPGet` in `cmd/incusd/instance_file.go`).
  That client is left at pkg/sftp's 32 KiB packet and writes one packet at a time.
  A profile of the upload showed incusd's time in system call entry, wakeups and socket copies, not in btrfs.
  The raw `/sftp` endpoint, with several requests in flight, ran about twice as fast as the files API for an upload and three and a half times for a download.
  The exec stream was slower than the files API for an upload and as fast as `/sftp` for a download.
  A custom storage volume import (`incus storage volume import default <file> <name> --type=iso`) took 1 GiB at 2313 to 2566 MiB/s in four runs, but it makes a volume to attach, not a file in the container, so it is no route for a push.
  The packet size is what costs the files API, not the wait for each reply.
  pkg/sftp's concurrent writes (`UseConcurrentWrites`) in incusd's client measured no change on 6.23: 1264 MiB/s (574-1316) against 1203 (382-1293).
  128 KiB packets, the size the `forkfile` server already sends and the `incus` client already uses, doubled the upload and halved incusd's CPU per GiB: 2414 MiB/s (1767-2585) against 1202, 700 ms against 1480; concurrent writes on top added nothing (2277 MiB/s).
  The appliance's incusd now carries that as `appliance/incus/0028` (appliance/DESIGN.md "Incus backports").
  It changes nothing for a download, whose copy reads 32 KiB at a time through `http.ServeContent`, and nothing for the tar route, which writes through exec.
- **3. Incus does no `fsync`, temporary file or rename per push, and the pool's options cost nothing measurable here.**
  `fileSFTPPost` opens the path with `O_TRUNC`, copies, and sets the mode and owner only when the file did not exist; the `forkfile` server writes in place.
  The appliance mounts its data disk `noatime,commit=300,compress=zstd:1,discard=async` (`appliance/root/etc/init.d/rcS`), as this host's pool is mounted.
  Zeros, which btrfs compresses, pushed at 2589 and 2167 MiB/s in two runs against 2064 and 2133 for random bytes, at the same incusd CPU, with `0028`: writeback compresses after the push returns.
  In the Mac's VM, whose vCPUs `VmManager.detectCpus` sets (the Mac's performance cores, or `ISX_VM_CPUS`), that writeback competes with the next transfer, which this host's 32 cores cannot show; the Mac rounds measured it ("On the Mac").
- **4. The appliance's incusd has no setting that changes the file path.**
  Incus has no server option for the file API's packet size or concurrency.
  `rcS` starts `incusd` without `--verbose` or `--debug`, so a file request logs nothing, and its lifecycle event goes only to event listeners.
  Go sizes `GOMAXPROCS` to the VM's vCPUs by itself, whose count `VmManager.detectCpus` sets.
- **5. No newer Incus changes the file path.**
  From 7.0.2 to 7.7.0, `instance_file.go` only gained bounds on a directory listing and a symlink target, pkg/sftp moved from 1.13.11 to 1.13.13, and `main` on 2026-12-13 still makes the client with the default packet.
  The `forkfile` server of `appliance/incus/0024` already sends 128 KiB, so `0028` applies to it as it stands.

**On the Mac.**
Measured 2026-12-14 on the Mac runner: a Mac18,5 (Apple M6, 16 GiB), macOS 27.2.1, the VM at 2 vCPUs, the Mac's performance cores as `VmManager.detectCpus` counts them with `ISX_VM_CPUS` unset, and 6553 MiB, started by isx from this branch's native build at `d29877ffa`, load average about 3 to 4.
The appliances were two `appliance-aarch64` artifacts of `build-appliance.yml`: `main`'s at `57c050a9c`, whose appliance inputs are those of this branch's base, with `0001` to `0027`, and this branch's at `d29877ffa`, with `0028`; each boot's `/etc/isx-incus` was read to confirm which.
Every transfer went through the tunnel, `vm.incus.sock`, to a Fedora 45 container branched from `tpl-minimal`, with the same method as the Linux rounds.
incusd's CPU was read from the appliance's `/proc` through a privileged container that mounts it, with `bench/incus-transfer.py --cpu-ms incusd`; each read is an `incus exec`, which costs incusd about 25 ms, so every CPU cell below includes about 25 ms of that.

Every route on `main`'s appliance, MiB/s, and incusd's CPU per GiB:

| route | MiB/s | incusd CPU per GiB, ms |
|---|---|---|
| files API upload, `Content-Length` (isx's request) | 613 (574-651) | 1010 (930-1100) |
| files API upload, zeros | 799 (741-909) | 1100 (920-1220) |
| files API download | 788 (748-854) | 1270 (1160-1350) |
| `/sftp` upload, one 32 KiB request at a time | 242 (233-261) | 1590 (1450-1760) |
| `/sftp` upload, 16 requests of 128 KiB in flight | 627 (577-714) | 720 (630-750) |
| `/sftp` download, 16 requests of 128 KiB in flight | 1284 (1259-1308) | 440 (370-500) |

The zeros row is a separate run of the same shape, with `DATA=zero`.

The two appliances taking turns over five rounds, the VM restarted on its own data disk at each turn:

| 1 GiB | `main` | `main` and `0028` |
|---|---|---|
| files API upload, MiB/s | 616 (561-680) | 727 (556-817) |
| incusd CPU per GiB uploaded, ms | 1000 (910-1110) | 590 (540-640) |
| files API download, MiB/s | 807 (763-845) | 813 (772-884) |
| incusd CPU per GiB downloaded, ms | 1230 (1150-1350) | 1200 (1100-1290) |
| isx's `IncusApi.filePush`, MiB/s | 608 (549-680) | 728 (670-836) |
| incusd CPU per GiB pushed by isx, ms | 1030 (880-1180) | 560 (520-640) |

The isx rows ran a test class against the JVM build of this branch, in the same five alternating rounds.

- **`0028` holds on the Mac, much smaller in rate than on Linux and nearly as large in CPU.**
  An upload went 18% faster through the files API and 20% through isx's `filePush`, against 64% and 101% on Linux, and incusd's CPU per GiB fell by 41 to 46%, against 51% on Linux; a download did not change.
  The patched appliance served every push; the `forkfile` server on aarch64 takes 128 KiB writes.
- **Through the tunnel incusd is not the only cap on an upload.**
  The launcher was this branch's, whose base carries #3198's send buffer on the framework's descriptor (#3202); with it, the relay and vsock alone carried an upload at about 1040 MiB/s in that audit's rounds ("How `isx-vm` uses Virtualization.framework on the transfer path (issue #3198)").
  The `/sftp` route with 16 requests of 128 KiB in flight, the upload that cost incusd the least on `main`'s appliance, uploaded at 627 MiB/s, no faster than the files API's 613 in the same run, while it downloaded at 1284 MiB/s.
  So after `0028` the files API takes about 70% of what the tunnel carried up in those rounds; this run did not measure the tunnel alone, and what holds the rest back on two vCPUs was not measured here.
- **Compression does not cost an upload on two vCPUs here:** zeros pushed faster than random bytes, 799 against 613 MiB/s, at about the same incusd CPU, on `main`'s appliance; btrfs compresses in kernel threads, whose CPU that cell does not count.

## What a large tool install waits for (issues #3173, #3230)

Measured 2026-12-15 on Linux only, in an isx container (AMD Ryzen 9 9950X3D2, 32 threads, 51 GiB, Fedora 45, kernel 7.3.8), on a nested Incus (Fedora's 6.23 package) whose `default` pool is btrfs on the host's disk.
The download cache is on the same btrfs filesystem as the pool, and the host was shared, with a load average of 2 to 5.
The instance was a plain unprivileged Fedora 45 container (gzip 1.14, tar 1.35) with `tmp.mount` masked, so its `/tmp` is on disk as in every isx template.
The archives are the two large ones the built-in tools extract in the instance: GraalVM (302 MiB, 567 MiB unpacked, 741 entries) and IDEA (1664 MiB, 4794 MiB unpacked, 5839 entries), both `.tar.gz`, already in the cache.
In short: decompressing on one core is what such an install waits for, not the transfer, and no route measured here was taken.

Each step alone on the IDEA archive, one to three runs each:

| step | s |
|---|---|
| read the archive in the container, from a read-only mount of the cache | 0.20 |
| `gzip -dc` to `/dev/null`, gzip 1.14 (Fedora 45) | 11.5 |
| the same, gzip 1.13 (Fedora 43) | 20.8 |
| `pigz -dc` | 6.7 |
| `igzip -dc` (`isa-l-tools` 2.32.1) | 5.0 |
| Java's `GZIPInputStream` in a native image built with the CLI's flags | 6.0 |
| the same on GraalVM's JVM | 5.8 |
| the same on Fedora's OpenJDK 25 | 10.7 |
| `zstd -dc` of the same tar recompressed with `zstd -3` (1554 MiB, 12 s to make) | 2.9 |
| `tar xf` of the tar already decompressed, to btrfs | 2.75 |
| `chmod -R a+rX` of the unpacked tree | 0.02 |
| `sync` after the extraction | 0.8 to 1.1 |

Five routes for one extraction into the container, driven by a measurement harness through isx's own Incus client on GraalVM's JVM.
Five rounds, the routes' order rotating, one extraction a cell and round, the directory removed and the guest synced before each; a cell is the median of five, then their range, in seconds.

| route | GraalVM | IDEA |
|---|---|---|
| push the archive, the guest's `tar xf` decompresses, delete it (`main`) | 1.87 (1.86-2.22) | 13.5 (13.4-13.6) |
| mount the cached archive read-only, the guest's `tar xf` decompresses | 1.74 (1.72-1.81) | 12.4 (12.4-13.2) |
| isx decompresses, the tar goes to the guest's `tar xB` over exec stdin | 1.08 (1.07-1.22) | 7.5 (7.0-7.6) |
| isx decompresses into a FIFO in a mounted directory, the guest's `tar xBf` reads it | 1.17 (1.13-1.27) | 8.0 (7.7-8.5) |
| mount a tar decompressed earlier, the guest's `tar xf` only unpacks | 0.47 (0.46-0.54) | 3.1 (2.8-4.0) |
| making that tar once, isx decompressing to a file (three runs) | 1.15 | 8.8 |

Reading it:

- **Decompressing sets an archive's time.**
  gzip runs on one core at about 415 MiB/s of output: 11.5 of IDEA's 13.5 seconds.
  The push is about 1.1 s of it and the write, the permissions and the rest under a second.
  A second host, Sanne's, measured the same 11.5 s and 5.0 s for `gzip` and `igzip`.
- **isx's own decoder is as fast as the host's `libz`.**
  A native image does not carry zlib: it loads the host's `libz.so.1`, which on Fedora is zlib-ng, and that is the 6.0 s.
  Fedora's OpenJDK bundles its own zlib and took 10.7 s, so a host whose `libz` is classic zlib is expected near that; Ubuntu's and macOS's were not measured.
- **The mount alone saves the push and nothing else:** 6 to 8% of an archive's install, and half of a 302 MiB `destination_file` copy (0.31 s to 0.16).
  It adds a second route for containers beside the push, which stays for small files and for a mount that cannot be made (PR #3231, closed unmerged).
- **Streaming from isx nearly halves an install on Linux, and sends three times the bytes through Incus.**
  On a Mac that is 4.7 GiB through the tunnel where the archive is 1.6, at the rates of "How isx uses Incus on the transfer path (issue #3199)"; it was not measured there.
  The guest's `tar` needs `-B`: without it a pipe's short reads fail it with "Unaligned block".
- **The FIFO is no faster than the stream**, and a pipe does not cross from macOS into the VM, nor into an Incus VM.
- **A tar decompressed once is the fastest route per build and the only one that is the same for containers, VMs and the Mac.**
  It costs the cache about four times the archive: 6.5 GB for IDEA against 1.7, for every version the cache holds, since the cache evicts nothing.
- **`igzip` reads the same archives unchanged**, gave byte-identical output for IDEA, and exits 1 on a flipped byte or a truncated file.
  Using it means a package in the instance and a second extraction command beside `tar xf`.
- **Time in the templates' Fedora.**
  The first rounds ran in a Fedora 43 container and showed 3.1 s and 24 s for the two archives, twice what a template build sees (#3246).

Nothing here was taken: each route costs a second path, cache space or a dependency, for a few seconds once per template build.

## What free page reporting gives back, and what it leaves, on Linux (issue #2741)

Measured 2026-11-28 in an isx box with no KVM, so under QEMU's TCG (QEMU 11.1.3, x86_64, 4 vCPUs, 4 GiB).
The guest was Fedora 45 Cloud (kernel 7.2.11) with Incus's balloon device as isx sets it, `virtio-balloon-pci` with `free-page-reporting` on, and again with it off.
The host figure is the QEMU process's `VmRSS`, read 20 s after each step; the guest's are `/proc/meminfo`'s.
The guest's columns are the run with reporting on; the other run's page cache matched them within 2 MiB.
TCG's code cache adds about 1 GiB to every host figure, so only the differences between rows count, not the levels.
Timings under TCG say nothing of KVM, so the one ratio below is all that is given of them.

| Step, in order | Host RSS, reporting on | Host RSS, reporting off | Guest page cache, reporting on | Guest free memory, reporting on |
|---|---|---|---|---|
| idle after boot | 1287 MiB | 1350 MiB | 277 MiB | 3411 MiB |
| 2.5 GiB file written, then `drop_caches=3` | 1312 MiB | 3870 MiB | 178 MiB | 3523 MiB |
| the file read back, cached | 3846 MiB | 3918 MiB | 2742 MiB | 953 MiB |
| 1.5 GiB touched and freed by a process | 3193 MiB | 4683 MiB | 2021 MiB | 1682 MiB |
| `echo 1G > /sys/fs/cgroup/memory.reclaim` | 2186 MiB | 4688 MiB | 1008 MiB | 2695 MiB |
| `echo 1 > /proc/sys/vm/drop_caches` | 1374 MiB | 4696 MiB | 177 MiB | 3536 MiB |
| the file read again, from disk | 3891 MiB | 4710 MiB | 2740 MiB | 970 MiB |
| balloon target 1.5 GiB (QMP `balloon`) | 2153 MiB | 2176 MiB | 1038 MiB | 100 MiB |
| balloon target back to 4 GiB | 2115 MiB | 2184 MiB | 1039 MiB | 2655 MiB |

**With reporting on, the host holds what the guest uses, and clean page cache is the only part reclaim can still return.**
Memory a process freed came back at once, and so did every page the guest's own reclaim took from its page cache.
`memory.reclaim` on the root cgroup gave back about the 1 GiB asked for, and `drop_caches` the rest of the clean cache.
With reporting off, none of the three gave anything back, and the host kept every page the guest had touched.

**A balloon target returns memory either way, and lowers what the guest can use until it is raised.**
Inflating to 1.5 GiB took the host down by about 1.7 GiB with reporting on and 2.5 GiB with it off, to about 2.1 GiB in both runs, and the guest was left with 100 MiB free.
Raising the target again made no host memory resident: the guest touches the pages it gets back only as it uses them.

**Losing the page cache costs a read from disk.**
The re-read after `drop_caches` took about a hundred times as long as a cached one under TCG, through the host's cache of the disk image; the ratio on KVM was not measured.

## What a balloon target gives back on a Mac (issue #2741)

Measured by the Mac runner on 2026-11-28 (Mac18,5, 16 GiB, macOS 27.2.1), on appliance 0.6.0 (incusd 7.0.2, kernel 7.3.6) with 2 CPUs and 6.4 GiB.
The launcher was a scratch build of `isx-vm` from `main` with a `VZVirtioTraditionalMemoryBalloonDeviceConfiguration` attached and a control-socket verb that sets the device's `targetVirtualMachineMemorySize`; that build is not part of any branch.
The host figures are `footprint` of the framework's machine process, in total and for its guest RAM region ("App-Specific Tag 1"), and that region's dirty size in `vmmap -summary`.
The guest's are the appliance's own `/proc/meminfo`, read through a privileged instance.
Each row from `drop_caches` on was read 60 or 180 s after its step, as the table gives; the first two rows' delays were not recorded.

The device the framework attaches offers deflate on OOM (feature bit 2) and the tell-host bit (0), and neither free page hinting (3) nor free page reporting (5).

| Step, in order | Footprint | Guest RAM, footprint | Guest RAM, `vmmap` dirty | Guest free | Guest page cache |
|---|---|---|---|---|---|
| idle after boot, one instance running | 1214 MB | 1191 MB | not read | 5462 MiB | 710 MiB |
| 2 GiB written and read back in the instance | 3203 MB | 3179 MB | not read | 3415 MiB | 2761 MiB |
| `drop_caches=3` in the appliance, 60 s later | 3264 MB | 3239 MB | not read | 6020 MiB | 197 MiB |
| balloon target 3276 MiB (half), 60 s later | 3021 MB | 2996 MB | 585 MB | 2746 MiB | 198 MiB |
| the same, 180 s later | 3005 MB | 2980 MB | 588 MB | 2747 MiB | 202 MiB |
| balloon target back to 6553 MiB, 60 s later | 3005 MB | 2980 MB | 2.7 GB | 6024 MiB | 203 MiB |

**Without free page reporting, the guest freeing memory gives the Mac nothing back.**
`drop_caches` freed 2.5 GiB in the guest, and the machine process's footprint rose 61 MB (3203 to 3264 MB).

**A lower target takes memory from the guest, but not from the machine process's footprint.**
Inflating by 3.2 GiB left the guest 2.7 GiB free instead of 5.9 GiB, and the footprint fell by 260 MB in three minutes.
`vmmap` shows the framework does mark the ballooned pages: after the inflate the region's dirty size was 585 MB while its resident size was 2.9 GB, and `footprint` still charged them; neither was read before the inflate.
Under memory pressure macOS takes part of these pages back, and only then ("Over cache the guest had freed", below).
Raising the target again made them dirty again (2.7 GB) without the guest using them.

**A guest that needs more than the target still gets it, slowly.**
One process holding 4000 MiB took 46 s at the half target and 2 s at the full one, with no OOM kill: the guest deflated the balloon as it ran out (bit 2).
The footprint rose to 4173 MB and, after the same at the full target, to 5374 MB.

**Attaching the device costs no boot time.**
Five alternating rounds each, from `isx vm start` to `isx list` answering: a median of 2326 ms with the balloon (2307 to 2335) and 2327 ms without (2308 to 2339).

**Under memory pressure, a balloon over guest memory the Mac never held gives nothing more back.**
Measured by the Mac runner on 2026-12-03, on the same Mac with appliance 0.6.0 and the same scratch launcher, rebuilt from `f9c24ae5`.
The page cache was filled with 2 GiB written and read back in an instance, and the appliance's own `/proc/meminfo` was read through a privileged instance.
The pressure was macOS's `memory_pressure -l warn`, which allocates until the system's warning level is reached and holds there; it reached it within 30 s each time, and was held 2 min.
"Region" is the guest RAM region ("App-Specific Tag 1") in `vmmap -summary` of the framework's machine process; its swapped size counts compressed and swapped-out pages together.

| Step, in order | Mac free | Mac compressor holds | Region resident | Region dirty | Region compressed or swapped | Footprint | Guest free | Guest balloon |
|---|---|---|---|---|---|---|---|---|
| baseline, cache filled, balloon at 6553 MiB | 1141 MB | 6.2 GB | 3.7 GB | 3.2 GB | 0.5 GB | 3776 MB | 3029 MiB | 0 |
| pressure, at the start and after 2 min | 203, 182 MB | 14.2, 14.0 GB | 3.7, 3.7 GB | 2.5, 2.5 GB | 1.2, 1.1 GB | 3772 MB | 3041 MiB | 0 |
| pressure released, 30 s later | 4418 MB | 6.8 GB | 3.7 GB | 2.5 GB | 1.1 GB | 3772 MB | 3033 MiB | 0 |
| balloon target 3276 MiB, 60 s later | 4387 MB | 6.3 GB | 3.5 GB | 2.4 GB | 0.8 GB | 3579 MB | 46 MiB | 3277 MiB |
| pressure, at the start and after 2 min | 181, 173 MB | 14.3, 14.1 GB | 3.5, 3.5 GB | 2.2, 2.2 GB | 1.1, 1.2 GB | 3576 MB | 46, 39 MiB | 3277 MiB |
| pressure released, 30 s later | 4742 MB | 6.4 GB | 3.5 GB | 2.2 GB | 1.2 GB | 3576 MB | 37 MiB | 3277 MiB |

Swap stayed at 272 MB used and the swap-out count did not move in either run.
Under pressure the region reached the same 1.1 to 1.2 GB compressed or swapped with the balloon inflated as without it, but from 0.8 GB instead of 0.5 GB.
So pressure made macOS compress about half as much of the region with the balloon inflated as without it (0.3 to 0.4 GB against 0.6 to 0.7 GB).
The region's resident size did not fall, and the footprint stayed where the inflate had left it, about 200 MB below the full-size run.
The 3.2 GiB the balloon took were mostly memory the guest had free, and the region's resident size before the inflate (3.7 GB) was close to what the guest was using (about 3.4 GiB).
Free guest memory was largely not resident on the Mac to begin with, so a balloon over it has little to hand back, under pressure or not.
Raising the target back to 6553 MiB gave the guest its memory back at once, and a package install and a compile in the instance then ran with no OOM kill or hung task in the appliance's log.

**Over cache the guest had freed, a balloon lets macOS take back part of the memory under pressure, and keep it.**
Measured by the Mac runner on 2026-12-06, on the same Mac with appliance 0.6.0, the scratch launcher rebuilt from `main` at `4feab448`, and the method above.
This is the case of the first table: 2 GiB written and read back in an instance, then `drop_caches=3` in the appliance, so the Mac holds pages the guest no longer uses.
Each pair was filled and dropped afresh; the Mac had less free memory before the first pair (293 MB) than before the second (3536 MB), and `memory_pressure` held both at the same warning level.

| Step, in order | Mac free | Mac compressor holds | Region resident | Region dirty | Region compressed or swapped | Footprint | Guest free | Guest balloon |
|---|---|---|---|---|---|---|---|---|
| cache filled, balloon at 6553 MiB | 173 MB | 5.1 GB | 2.5 GB | 1.5 GB | 1.1 GB | 2614 MB | 3959 MiB | 0 |
| `drop_caches=3`, 60 s later | 293 MB | 5.2 GB | 2.6 GB | 1.4 GB | 1.2 GB | 2689 MB | 6015 MiB | 0 |
| pressure, at the start and after 2 min | 179, 175 MB | 13.3, 13.0 GB | 2.6, 2.6 GB | 1.0, 1.0 GB | 1.6, 1.6 GB | 2689 MB | 6019, 6016 MiB | 0 |
| pressure released, 30 s later | 4663 MB | 6.1 GB | 2.6 GB | 1.0 GB | 1.6 GB | 2689 MB | 6020 MiB | 0 |
| filled again, `drop_caches=3`, 60 s later | 3536 MB | 4.7 GB | 2.7 GB | 2.4 GB | 0.2 GB | 2758 MB | 6029 MiB | 0 |
| balloon target 3276 MiB, 60 s later | 3525 MB | 4.6 GB | 2.6 GB | 0.8 GB | 0.1 GB | 2678 MB | 2747 MiB | 3277 MiB |
| pressure, at the start and after 2 min | 180, 219 MB | 14.1, 13.6 GB | 1.7, 1.7 GB | 0.6, 0.5 GB | 0.5, 0.5 GB | 1744 MB | 2747, 2740 MiB | 3277 MiB |
| pressure released, 30 s later | 6495 MB | 4.7 GB | 1.7 GB | 0.5 GB | 0.5 GB | 1744 MB | 2741 MiB | 3277 MiB |
| balloon target back to 6553 MiB, 30 s later | 7451 MB | 4.7 GB | 1.7 GB | 1.2 GB | 0.5 GB | 1744 MB | 6018 MiB | 0 |

Without the balloon, the pressure left the region's resident size and the footprint where they were (2.6 GB, 2689 MB), and macOS only compressed 0.4 GB more of the region.
With the balloon inflated over the freed cache, the same pressure took the region's resident size from 2.6 to 1.7 GB and the footprint from 2678 to 1744 MB within 30 s, and compressed about as much more (0.4 GB): macOS gave back 0.9 GB, about a quarter of the 3.2 GiB the balloon took.
The memory stayed given back after the pressure ended, and raising the target again returned the guest its memory without the footprint rising until the guest used it; a compile in the instance then ran with no OOM kill or hung task.
The inflate alone, before the pressure, lowered the footprint by 80 MB, as in the first table.

## Reading the event log

Measured 2026-12-15 in an isx instance (Incus container, AMD Ryzen 9 9950X3D2, Fedora 45, kernel 7.3.8), on the JVM (OpenJDK 25.0.5).
The file is one full `events.jsonl` in the shape `EventLog` writes: 60,233 lines in 16 MiB, 94% of them model calls, a line 277 bytes on average.
Harnesses kept outside the repository timed `EventLogReader.read` of that file, and the parts of reading one line.
Each figure is the median of at least 15 samples after at least 10 warm-up ones.

What one line cost before the change, about 1,040 ns, the parse timed with jjq 0.3.0:

| Part | Per line |
|---|---|
| `Instant.parse` of its time | 334 ns |
| `JqValues.parseStrict` of its bytes | 365 ns |
| Reading its fields and the rest | about 340 ns |

`EventLogReader.time` now reads the shape `Instant.toString` writes and leaves any other text to `Instant.parse`.
The per-line figures above were taken before the model line's four counts were read once each instead of twice, a change that reached `main` on its own, first.
So the read below times reading the time directly alone: `main` at `e2b9f199` against the same commit with it, measured 2026-12-16 on the same machine (OpenJDK 25.0.5.1).
The file was generated in the same shape: 56,357 lines in 16 MiB, 94% of them model calls, a line 298 bytes on average.
Each figure is the median of 30 reads after 20 warm-up ones, one JVM per run, the two builds alternating.

| `EventLogReader.read` of the 16 MiB file | `main` | With the change |
|---|---|---|
| Three runs | 81.4, 78.9 and 79.2 ms | 49.2, 52.6 and 48.2 ms |

A log with its four older files full is five such files, so by these figures a first read of it goes from about 400 ms to about 250 ms; that read was not timed.

Other ways to read a line were timed with jjq 0.3.0, which isx did not use at the time.
The 0.2.4 it used has the first two rows and the cursor, and no compiled keys, no query over bytes and no `JqDocument`.
The times include the `Instant.parse` of before, so the differences are what a line would gain.

| Way of reading one line | Per line |
|---|---|
| A string, parsed to a tree, as today | 1,039 ns |
| Its bytes, parsed to a tree | 970 ns |
| Its bytes, parsed to a tree with the model line's keys compiled (`CompiledKeys`) | 784 ns |
| A projection query, `applyStrict`, repeated keys refused | 1,192 ns |
| A projection query, `applyStrict`, keys trusted to be unique | 1,013 ns |
| A projection query, `apply`, the rest of the line not validated | 837 ns |
| A `JqDocument` and eight field queries | 1,014 ns |
| A `JqCursor` over the model line's keys, falling back to the tree | 866 ns |

Reading it:

- **A compiled query does not help here.** A line is small and the reader uses most of its fields, so there is no subtree to skip, and a strict query that refuses repeated keys parses the whole line first.
- **Compiled keys do.** They halve the parse alone, from 365 to 191 ns, and keep every check of the strict parse.
  isx's jjq has them since 0.3.1, and `EventLogReader` does not use them yet (#3530).
- A JIT-compiled JVM is not the native image isx ships, so these say how much less work a read does, not the time a person waits.

The same was tried on the lines `JsonlSessions` reads, with the six closing candidates of one Claude Code transcript, 2.4 KiB on average.
A line costs 3.6 to 3.8 µs today, 2.6 µs parsed from its bytes, 2.2 µs as a `JqDocument` with four queries, and 5.4 to 8.1 µs as four queries over its bytes.
An instance's read parses at most a few dozen such lines after an exec in the guest that takes milliseconds, so nothing was changed there.

## The TUI at rest and with a spinner (issue #3273)

Measured 2026-12-17 in an isx instance (Incus container, AMD Ryzen 9 9950X3D2, Fedora 45), on the JVM (OpenJDK 25.0.5.1).
`scripts/tui-demo.sh` ran in a 200 by 50 tmux pane, and after 20 s of warm-up the process's CPU time and its threads' context switches were read from `/proc` over 60 s.

| Screen | Build | CPU in 60 s | Context switches a second |
|---|---|---|---|
| No instance, nothing moves | `main` | 120 to 180 ms | 74 to 75 |
| No instance, the tick at 1 s instead of 100 ms | `main`, changed for the run | 90 ms | 62 |
| A restarting row at 16 colours: a spinner alone | `main` | 1,010 ms | 119 |
| The same | with the change | 790 ms | 78 |

At rest, most wakeups are tamboui's own: its input reader and its event loop each wait at most 40 ms (`TuiConfig.DEFAULT_POLL_TIMEOUT`), so each wakes about 25 times a second.
The reader's wait also bounds how soon the TUI hands the terminal to a shell, so it was left as it is.
The TUI's tick wakes 10 times a second; at 1 s it saved about 30 to 90 ms of CPU a minute, which did not pay for routing every result from another thread through a wakeup of its own.
With the change a spinner alone is drawn only when its glyph changes: `strace` counted 125 writes to the terminal in 10 s, one for each of its steps.

A frame of the main screen with 60 instances, rendered headless into a 200 by 50 buffer, took 130 to 160 µs at the median, by colour depth, and allocated 510 to 590 KB; with 8 instances, about 100 µs and 430 KB.
So drawing is not what an idle or a moving TUI spends its time on.

## The Work tab's watch against a working agent (issue #3273)

Measured 2026-12-18 in an isx instance (Incus container, AMD Ryzen 9 9950X3D2, 32 CPUs, Fedora 45) that cloned eight repositories, quarkus among them, all clean.
`GuestRead.SCRIPT` ran under `sh` as agentuser, six runs, then three on two CPUs (`taskset`).

| Read | Wall time | CPU time (user and system) |
|---|---|---|
| 32 CPUs | 0.22 to 0.23 s | 0.39 to 0.41 s |
| 2 CPUs | 0.29 to 0.33 s | 0.35 to 0.38 s |

An agent at work calls the model every few seconds, so before the gap the watch read its guest at every look, every 5 s.
That is about 8% of one CPU of the guest per working agent, spent beside the agent's own build, plus one exec and one rewrite of the kept reading on the host.
With ten agents at work it was most of a CPU, for as long as the Work tab stayed on screen.
A gap of 20 s between reads of one guest takes that to about 2% per agent: three reads a minute in place of twelve.
The WORK and DONE columns then lag by at most about 25 s (the gap and the watch's interval), against about 5 s before; the merged summary already lags by up to `Tui.OVERVIEW_FRESH`.

## A light refresh of an unchanged listing (issue #3273)

Measured 2026-12-18 in the same isx instance, on the JVM (OpenJDK 25.0.5.1), headless against `FakeIncusDaemon`.
`ListingLoader.applyLiveInstances` ran on the same listing 3,000 times after 3,000 warm-up runs, over three rounds; this is the UI thread's share of a light refresh, after the listing was read off it.

| Instances | Per refresh | Allocated per refresh |
|---|---|---|
| 8 | 21 to 24 µs | 73 to 76 KB |
| 60 | 85 to 102 µs | 468 KB |
| 200 | 280 µs | 1,540 KB |

A light refresh runs at most once a second, so even at 200 instances that is under 0.03% of one CPU.
A frame drawn after it took 115 to 145 µs at 200 by 50, as before.
So checking whether the listing changed, to skip the rebuild, would save too little to be worth the state it adds.

## Waiting for a host lock another process holds (issue #3271)

`HostLock` waited for a lock another isx process held by polling `tryLock`, every 10 ms at first and then every 50 ms.
It now blocks in `fcntl(F_SETLKW)` on a platform thread of its own, ended at the deadline or on an interrupt by closing the channel (design/instances.md "Lifecycle locking").
`bench/HostLockHandoff.java` starts N JVMs at one instant, each takes one lock once and holds it, and measures the gap from each release to the next acquire on the shared monotonic clock.
That is the shape of a fan-out of branches meeting the static IP claim, which holds the lock for a listing and one settings write, about 12 ms.
The gap is the time the lock stays free while a process waits for it.
Measured on 2026-12-19 in an isx container on a 32-thread x86_64 host, Linux 7.3, btrfs on NVMe, OpenJDK 25.0.5, JVM; the "poll" column is `main`'s `HostLock` at 1d19ba47e on the same classpath.

| processes x hold | poll: median gap | poll: burst | blocking: median gap | blocking: burst | ideal burst |
|---|---|---|---|---|---|
| 4 x 12 ms, 20 rounds | 28.1 ms | 133 ms | 0.18 ms | 48.7 ms | 48 ms |
| 8 x 12 ms, 20 rounds | 38.1 ms | 334 ms | 0.28 ms | 98.6 ms | 96 ms |
| 8 x 2 ms, 20 rounds | 18.2 ms (p90 48.5) | 176 ms | 0.18 ms | 17.9 ms | 16 ms |
| 16 x 12 ms, 8 rounds | 38.1 ms | 687 ms | 0.26 ms | 197 ms | 192 ms |

The burst is the first acquire to the last release, the median of the rounds.
- **Polling cost the most to the last in line.** Every waiter backs off to the 50 ms cap within its first 120 ms, so a queue of claims handed over at about one per 50 ms, whatever the hold.
  With eight branches the eighth claimed its address about 240 ms late.
- **Blocking hands over within a fraction of a millisecond.** The kernel wakes the waiters at the release, so the bursts are within 3% of the holds alone.
- **Uncontended, nothing changed.** A free lock is still taken by the first `tryLock`, and a thread is started only for a wait.
- **A virtual thread cannot block in `F_SETLKW` itself.** The first version blocked on the caller's thread, and at a virtual-thread waiter's deadline `close()` waited forever in `NativeThreadSet.signalAndWait` for a lock call that was never woken (OpenJDK 25.0.5).

Reproduce with:

```shell
mvn -q -pl common compile dependency:build-classpath -Dmdep.outputFile=target/bench.classpath -Dmdep.includeScope=runtime
java --class-path common/target/classes:$(cat common/target/bench.classpath) bench/HostLockHandoff.java 8 20 12
```

`FlockInstanceLockManager` also stopped syncing the operation it writes into an instance's lock file, which nothing reads and which goes with the lock.
On the same disk a lock file's create, write and delete took 3.0-3.4 ms with the `fdatasync` and 0.02-0.11 ms without, 200 iterations each; the sync ran under the global lock that every isx process takes to start, stop or destroy an instance.

## Durable host files on a branch's first start (issue #3271)

A branch's start writes two host files after the guest answers: the `known_hosts` pin and the managed SSH config's Host block.
Both are `durable()` (design/host-files.md, "The SSH key, its config and the CA are made again only on proof"), so each waits for two syncs.
`bench/HostFileSync.java` times one replace of a 4 KiB file both ways, with the disk quiet, under a thread writing and syncing 64 MiB in a loop, and under a btrfs snapshot loop.
Measured on 2026-12-21 in an isx container on a 32-thread x86_64 host, Linux 7.3, btrfs on NVMe, OpenJDK 25.0.5, JVM, 200 samples each:

| load | `durable()` median | p90 | `remadeWhenLost()` median |
|---|---|---|---|
| quiet | 4.79 ms | 5.04 ms | 0.06 ms |
| writes | 5.92 ms | 7.55 ms | 0.04 ms |
| snapshots | 4.69 ms | 7.82 ms | 0.04 ms |

In a real `isx branch` of a template with `sshd`, on a nested Incus in the same container, `strace` counted four syncs taking 10 to 18 ms in all.
They ran in sequence between the guest's answer and the branch being ready.
Nothing before the shell reads either file, so the branch now writes them on a virtual thread beside its boot stamp and the rest of its start, and waits for them before its host integrations.
The files stay durable: a lost Host block or pin is only mended by the instance's next start.

Twelve alternating branches each, builds of `main` and of the change, from "Waiting for the instance to start" done to "ready":

| build | JVM median | JVM range | native median | native range |
|---|---|---|---|---|
| `main` | 58 ms | 40 to 153 ms | 35 ms | 26 to 44 ms |
| writes beside the start | 36 ms | 33 to 44 ms | 24 ms | 18 to 27 ms |

The saving is more than the syncs' own time, since they also slowed the boot stamp's settings write that came after them.
Whole branches were 1397 against 1394 ms at the median on the JVM, twenty runs each, and 815 against 788 ms natively, within their noise.

```shell
java --class-path common/target/classes:$(cat common/target/bench.classpath) bench/HostFileSync.java [dir] [samples]
```

## Sweeping a killed write's copies at each HostFile write (issue #3650)

`HostFile` lists a file's directory before it writes the file.
`HostFile.removeStaleLeftovers`, measured on 2026-12-30 on a 32-thread x86_64 host, btrfs on NVMe, JVM, warm, the best mean of nine rounds of 500:

| Entries in the directory | Per write |
|---|---|
| 10 | 8 µs |
| 100 | 24 µs |
| 1000 | 178 µs |

A branch writes its SSH config and `known_hosts` beside its start, not before the shell, so neither listing is waited for in sequence.

## A branch's boot record and SSH entry beside its shell (issue #3750)

After its setup answered, a branch still waited for the read and settings write that record its boot, and for the end of its SSH entry's syncs.
Nothing in the shell or the agent reads either, so both now finish beside the shell (design/instances.md "The interactive path ends where a person can type").

Measured on 2026-12-26 with JVM builds of `main` and of the change, on a nested Incus in an isx container with 6 CPUs, whose host was busy with other work (load 12 to 18).
Seven alternating `isx branch --shell` of a template with `sshd` each, on a pseudo-terminal, from "Waiting for the instance to start" done:

| build | to "ready", median | range | to a prompt that runs a typed line, median | range |
|---|---|---|---|---|
| `main` | 52 ms | 25 to 77 ms | 195 ms | 116 to 344 ms |
| beside the shell | 11 ms | 6 to 49 ms | 166 ms | 99 to 543 ms |

The gain to "ready" is clear, while the difference at the prompt is within the noise of that host.
After every one of these branches the boot was recorded and the Host block written.
Not measured there: a native build and a quiet host.

**On a Mac, native builds.**
Measured on 2026-12-30 on an Apple M6 with 16 GB of RAM and an idle desktop, under `isx-vm`, with the 0.6.7 appliance.
"Before" is d418a88ef and "after" the change itself, ecabcb223, its next commit.
Thirty `bench/trace-branch.sh` runs of each, in blocks of three, from a template with `sshd`.
Times are from the end of the instance's setup command, as the daemon's events show it, medians with the range:

| build | shell requested | shell's process started | a prompt that runs a typed line |
|---|---|---|---|
| before | 22 ms (17 to 30) | 36.5 ms (27 to 47) | 76.5 ms (60 to 93) |
| beside the shell | 5 ms (3 to 9) | 25.5 ms (18 to 37) | 71.5 ms (56 to 84) |

- isx asks for the shell 17 ms sooner, its process starts 11 ms sooner, and the prompt comes 5 ms sooner.
  The prompt's ranges overlap widely, so its gain is small at best.
- In every run before the change the boot's settings write ended before the shell was requested, and in none after it.
- After the change the shell's request and that write run at the same time in Incus, and the process started at about the moment the write ended.
  Whether one waits for the other was not looked into.
- The whole branch cannot show this: it took about 0.5 s or about 1.4 s on both builds, and the difference lies in the setup command, before the part measured here.
- isx restarts the proxy when a different build of it runs, so a run right after a switch of builds took longer still; the times above start after that.
- On `main` (a54491b94) `ssh` connected right after a `--shell` branch was left and right after a `--format=json` one.

## Parallel ssh-proxy connections to a stopped instance (issue #3271)

An IDE opens several SSH connections at once, each through `isx ssh-proxy --start`.
One starts the instance under its lock, and each other one waits for the lock.
Each then prepared the instance again, one after another, though the first start had left it ready.
Each now reads the instance once more after its wait, and uses it as it is when this boot holds its secret (design/mcp.md "External orchestrators: owners, start, stop and destroy").
A connection that took the lock at once reads nothing more.

Measured on 2026-12-21 on the nested Incus above, JVM builds, a container with `sshd` stopped before each round, four `ssh true` started at once, six alternating rounds each.
Times are from the start of the round to each connection's end:

| build | first connection | last connection | first to last |
|---|---|---|---|
| `main` | 761 to 830 ms | 1015 to 1083 ms, median 1036 | about 260 ms |
| re-read after the wait | 751 to 879 ms | 798 to 946 ms, median 865 | 60 to 90 ms |

Native builds, six alternating rounds each, show no difference: the last connection ended at 575 to 623 ms on `main` and 603 to 617 ms with the change, 50 to 90 ms after the first on both.
A native preparation of a ready instance is cheap enough that only the JVM, which JBang and `./install.sh` without `--native` run, gains.

## A process that leaves its pipe open (issue #3271)

`Subprocess` reads a process's output for up to `Subprocess.DRAIN` after it exits, for a descendant that still holds a pipe (design/host-processes.md).
The case named for it is an SSH `ControlPersist` master that a Git fetch over SSH starts.
On OpenSSH 10.6, against a local sshd, a master holds no pipe: `ssh` points its standard streams at `/dev/null` when the master detaches.
It keeps stderr only when started with `-v`, as through `core.sshCommand` or `GIT_SSH_COMMAND`.
Then the first `git ls-remote` through `Subprocess` took 2130 ms against 128 ms without `-v`, and later ones, which reuse the master, about 20 ms.
With the drain at 500 ms it took 630 ms, and at 200 ms 330 ms.
The drain stays at two seconds, since only a master a person started verbose meets it, once per master.

## AI Help models and effort on the ~2.1 MB bundle

Measured 2026-12-19 on the bundled `HelpContext.documentation()` prompt (2.10 to 2.14 MB as docs grew across two rebases; ~497k OpenAI tokens, ~752k Claude tokens) across 12 questions (8 from #1675 plus 4 covering macOS NAT proofs, Gemini/Google account refusals, project-local restrictions and `isx ask` configuration).

### OpenAI (`gpt-6-luna` vs `gpt-6-sol`, one-shot vs fixed two-step)

Called directly through `AiHelpClient` with an OpenAI API key, warm prefix cache on 11 of 12 one-shot runs, blind-graded (1 to 5) against the repository docs and code.

| Variant | Model | Effort | Med TTFT | Med total | Med input tokens | Blind corr / compl | Perfect (5/5) |
|---|---|---|---|---|---|---|---|
| One-shot (previous default) | `gpt-6-luna` | default | 7.0 s | 8.6 s | 496.6k | 4.92 / 4.58 | 7 / 12 |
| One-shot | `gpt-6-sol` | `medium` | 4.2 s | 5.8 s | 496.6k | 5.00 / 4.67 | 8 / 12 |
| Fixed two-step (v1) | `gpt-6-luna` | `low` | 3.8 s | 5.3 s | 34.7k | 4.92 / 4.25 | 5 / 12 |
| Fixed two-step (v1) | `gpt-6-sol` | `high` | 5.6 s | 6.6 s | 31.8k | 5.00 / 4.75 | 10 / 12 |

Cold one-shot took 9.9 s TTFT on `gpt-6-sol` (`q01`) and 15.9 s on `gpt-6-luna` (`q21`).
Fixed two-step cut input tokens about 16x, and after tightening section narrowing still missed a section on 1 to 2 of 12 questions in a second run (for example `README.md`'s JBang install line on `q10`), causing the answerer to report documented facts as absent.

### Claude Sonnet 5.5 (`low` vs `medium` at `max_tokens: 4096`)

Measured through Claude Code 2.1.353 (`--system-prompt-file`, `--tools ''`, `--setting-sources ''`, `--strict-mcp-config`, `CLAUDE_CODE_MAX_OUTPUT_TOKENS=4096`), matching #1675's method, on the same 12 questions (752.1k input tokens; one cold warm-up run at `medium` took 16.2 s TTFT and 21.5 s total, `end_turn`, 946 output tokens, 0 thinking).

| Warm cache (`n = 12` each, 751.7k cached) | `low` | `medium` |
|---|---|---|
| Time to first answer text, median / p90 | 2.95 s / 7.72 s | 3.25 s / 8.34 s |
| Total API time, median | 9.25 s | 9.95 s |
| Output tokens (thinking included), median / max | 968 / 2,514 | 1,110 / 1,975 |
| Runs that used thinking | 3 / 12 | 5 / 12 |
| Stopped at `max_tokens` (4096) | 0 / 12 | 0 / 12 |

At `medium`, Sonnet 5.5 thought only on the five trap or multi-page design questions (`q18`, `q19`, `q21`, `q22`, `q23`) and stayed near 2.9 s TTFT on the rest.
No answer reached half of the 4,096-token cap, so `messagesBody` kept `max_tokens` at 4096.

## AI Help multi-turn tool loop

Measured 2026-12-21 on the 2.11 MB bundled documentation (~511k OpenAI tokens one-shot vs ~36.9 KB system prompt with `BundledDocs.toc()`) across the same 12 questions, called directly through `AiHelpClient` against OpenAI (`/v1/responses` for tool calls, `/v1/chat/completions` for one-shot) and blind-graded (1 to 5) against repository docs and code.

| Variant | Med rounds | Med read | Med TTFT | Med total | Med in tokens (cached) | Blind corr / compl | Perfect (5/5) | Bad URLs / design cites |
|---|---:|---:|---:|---:|---:|---:|---:|---:|
| One-shot `gpt-6-sol` (`medium`) | 1.0 | 2,115 KB | 4.8 s | 6.8 s | 511.4k (511.4k) | 5.00 / 4.58 | 7 / 12 | 0 / 0 |
| Tool loop `gpt-6-sol` (`medium`) | 3.0 | 18.8 KB | 3.9 s | 5.8 s | 41.1k (32.4k) | 5.00 / 4.50 | 7 / 12 | 0 / 0 |
| Tool loop `gpt-6-sol` (`high`) | 3.5 | 35.9 KB | 5.6 s | 7.8 s | 49.1k (34.8k) | 5.00 / 4.42 | 6 / 12 | 0 / 0 |
| Tool loop `gpt-6-luna` (`medium`) | 4.0 | 12.1 KB | 4.3 s | 5.4 s | 44.5k (39.5k) | 4.75 / 3.33 | 0 / 12 | 3 / 0 |

Cold one-shot on `gpt-6-sol` took 11.4 s TTFT and 14.1 s total.
At `medium` effort on `gpt-6-sol`, the tool loop matched one-shot's 5.00 correctness, 7/12 perfect 5/5 scores, and zero fabricated URLs or design citations while cutting median total input tokens by 12.4x (and cold uncached input by ~59x) and lowering median TTFT from 4.8 s to 3.9 s.
These TTFT figures predate `AiHelpToolLoop.HELD_CHARS`: the loop now holds back the start of a turn that may still call a tool, so its first text shows later than measured here.
`gpt-6-luna` stayed noticeably weaker even with tools (3.33 completeness, 0/12 perfect, 3 bad URLs), confirming that keeping `gpt-6-sol` at `medium` is needed.

## The cache sweep for names kept case apart (issue #3225)

Measured 2026-12-20 on a Linux box (NVMe, btrfs, warm page cache), with a synthetic Maven cache of 160,000 files in 40,000 version directories, 15,000 of them `*.Final`.
The walk the proxy makes once it holds its ports took 0.47 s.
Deleting the 15,000 directories (75,000 entries) took 0.94 s, which is why the sweep only renames them and deletes them afterwards.
The proxy relays a root's requests uncached until its sweep is done, and the sweep ends before the proxy's ready step, so neither figure delays `isx proxy start`'s health wait.
On a disk that folds case, a Mac's, the sweep does not walk: it renames each top-level entry of the root, a handful.
On a 16 GiB Apple silicon Mac (APFS, warm cache, native proxy), with 160,000 files in 40,000 version directories, the sweep moved the Maven root's one entry and npm's three and wrote both markers within 20 ms, and the proxy was listening 60 ms after its first log line.
Deleting the 160,000 files afterwards took 9 s, while it served requests.
A stop in those seconds waits for the deletion: 8.4 s, against 0.1 s otherwise.
Not measured: a cold page cache.


## The MCP bridge's messages (issue #3530)

Measured 2026-12-23 in an isx instance (AMD Ryzen 9 9950X3D2, Fedora 45, kernel 7.3.9), on the JVM (OpenJDK 25.0.5.1), with jjq 0.3.1.
`McpBridge` replaces the id of each message it passes on.
Before, it parsed the message, copied it with the new id and wrote it as a `String`; a request was also written once before that, for nothing.
Now it validates the message as strictly, replaces the id over the message's own bytes (`Jjq.parseForeignLazily`, `with`) and writes bytes (`Jjq.toJsonLine`).
A harness outside the repository imitated both, on a tool answer whose text has two escaped quotes, one `é` and one `\n` in every 41 characters.
Each cell is the CPU time of its thread, the median of 15 samples, in two runs one after the other, and what it allocated.

| Message | Answer, before | Answer, now | Request, before | Request, now |
|---|---|---|---|---|
| 398 B | 1.6 to 3.0 µs, 5.6 KB | 0.8 µs, 3.1 KB | 1.9 to 2.1 µs, 3.9 KB | 0.8 µs, 2.5 KB |
| 4 KiB | 15 µs, 47 KB | 6.2 µs, 17 KB | 18 µs, 30 KB | 6.2 µs, 12 KB |
| 66 KiB | 358 µs, 900 KB | 83 to 84 µs, 231 KB | 372 to 375 µs, 641 KB | 81 µs, 166 KB |
| 1 MiB | 5.5 ms, 16.0 MB | 1.3 ms, 3.6 MB | 5.7 ms, 13.0 MB | 1.3 ms, 2.6 MB |

- **What it is worth**: a request is handled on the event loop, with a body of up to 4 MiB, so other connections wait that much less.
  Typical messages are a few KB, where nobody would notice.
- CPU time, because the host is shared: under a load average of about 80 on its 32 threads, an earlier run's wall time varied by half.
- **Raw control characters cost more**, since each is escaped: a message of 4,000,000 raw newlines takes 23 ms of wall time, and one of as many letters 2.7 ms.
- **In a native image**, the same harness built with the box's GraalVM at `-O3 -march=haswell`, without a profile, in wall time over two runs: a 4 KiB answer took 8.6 µs instead of 17 µs, a 1 MiB answer 2.2 ms instead of 8.4 to 8.5 ms, and a 1 MiB request 2.0 ms instead of 8.8 to 8.9 ms.
- Not measured: the released proxy, which is built with a profile, and a whole call through it.


## jasolo fetching a missing sources jar (issue #2373)

Measured 2026-12-23 in an isx instance, through the isx proxy, with jasolo 0.3.0 driven over stdio.
Each run asked once for the classes of `org.jboss.logging:jboss-logging:3.6.3.Final`, with an empty Maven repository of its own, and the time includes jasolo's start.

| Where jasolo's Maven starts | Time |
|---|---|
| `~/quarkus`, first run | no answer within 55 s, when it was stopped |
| `~/quarkus` with `mvn -N`, first run, beside the one above | no answer within 55 s, when it was stopped |
| `~/quarkus`, later run | 8 s |
| `/`, beside that later run | 3 s |

- In a project, Maven first loads the project and downloads its build extensions, which `-N` does not avoid.
- One run each.
- Not measured: a first run from `/`, before the proxy had served these downloads, and a large sources jar.

## The appliance's daemons and an overload (issue #3564)

Measured 2026-12-24 in an isx instance (aarch64, kernel 7.3.9), without a VM.
The daemons are the v0.6.6 appliance's own files, started by `rcS`'s lines in namespaces of their own, on Incus 7.0.2.
`lxcfs`, `chronyd`, the control agent and the vsock forwarder could not run there, so their memory is not counted.
The containers run one busybox process each.

| `isx-system` with | `memory.current` | of it, anonymous |
|---|---|---|
| no instance | 87 MiB | 26 MiB |
| 10 running containers | 248 MiB | 181 MiB |
| 10 running containers, an `incus exec` open in each, after 40 listings | 323 MiB | 254 MiB |

- `incusd` itself holds 49 MiB of anonymous memory, and each open session about 6 MiB.
- `rcS` sets `memory.min` to 512 MiB, about 60% above the last row.

The overload: the whole group of daemons and containers was limited to 700 MiB of RAM, and three processes in one container kept touching about 800 MB.
A client asked for `GET /1.0/instances?recursion=2` with four containers running, for 22 s, one run each.

| `rcS` | At rest, mean and slowest | Overloaded, mean and slowest | `incusd` in RAM and in swap |
|---|---|---|---|
| before | 11 ms, 20 ms | 152 ms, 1990 ms | 22 MiB, 32 MiB |
| with `isx-system` | 15 ms, 20 ms | 16 ms, 40 ms | 80 MiB, 0 MiB |

**On a Mac's VM.**
Measured 2026-12-30 with isx 0.6.7+221 (native) under `isx-vm`: an M-series Mac with 16 GB of RAM, a VM with 9.4 GiB, 2 CPUs and 12 GiB of swap.
"Before" is the v0.6.6 appliance and "after" v0.6.7, which also has a newer kernel (7.4, before it 7.3).
Three overloads, each in two containers of `tpl-minimal` with `gawk` added, which it lacks (#3898):

- **Script**: `bench/vm-overload.sh` as it was then, 6 `awk` processes that hold 130% of the VM's RAM.
  Since #3898 its default is modelled on the next overload, with `bash` processes in place of `awk`.
- **Many processes**: `HOLD_MB=7800`, and 300 more processes of 38 MB each, about twice the VM's RAM in all.
- **Many processes and writes**: the same, and 200 processes that write and `fsync` 64 MB files.

| Overload, runs before and after | Listing, median and slowest, before | after | `isx branch`, before | after |
|---|---|---|---|---|
| Script, 1 and 1 | 48 ms, 0.9 s | 19 ms, 1.0 s | 2.4 s | 0.3 s |
| Many processes, 3 and 3 | 399 to 2326 ms, 11.6 to 14.6 s | 122 to 200 ms, 2.4 to 6.8 s | 9.5 to 60 s | 1.1 to 2.0 s |
| Many processes and writes, 2 and 2 | 397 and 1151 ms, 38 and 20 s | 96 and 103 ms, 48 and 13 s | 101 s, and one failed | 42 and 24 s |

- One listing of all runs failed, before the change, with many processes.
- The control agent's median stayed at 14 to 20 ms in every run, and its slowest answer was 4.0 s before and 3.5 s after.
- The kernel killed no process in any run.
- **`isx stop` of an overloading instance got worse**: with many processes it worked in 3 of 3 runs before (8 to 26 s) and in none of 4 after: the 3 runs of the table, and one more in which only the stop was timed.
  The guest does not shut down cleanly within the 30 s isx gives it; a forced stop took 1.2 s (#3902).
- **`isx shell` into an overloading instance works, slowly**: with many processes it gave a prompt in 6 of 6 tries before (7 to 25 s) and in 9 of 9 after (7 to 15 s), against about 1 s at rest.
  These were separate overloads, 2 before and 3 after, with three shells in each.
- With writes, `isx stop` failed before and after, and `isx shell` gave no prompt within 2 minutes in either: the guest itself is swapped out, which `isx-system` does not change.

**The script's own load, since #3898.**
Measured 2026-12-31 with isx 0.6.7+235 (native) on the same Mac, its VM and the same two appliances, with `tpl-minimal` as isx builds it.
Each of the two containers held 3 processes of 1280 MB and 151 of 38 MB.
The 60 s of timing began once all of them held their memory, 91 to 183 s after the start without writers and 166 to 245 s with them.
`SAMPLE_EVERY` is the pause between two listings:

| Load, `SAMPLE_EVERY`, runs before and after | Listing, median and slowest, before | after | `isx branch`, before | after |
|---|---|---|---|---|
| Default, 10 s, 4 and 3 | 1461 to 9305 ms, 4.0 to 16.4 s | 387 to 487 ms, 0.5 to 0.7 s | 5.3 to 19.4 s | 1.1 to 1.3 s |
| Default, 0.5 s, 2 and 2 | 317 and 565 ms, 4.9 and 17.9 s | 373 and 278 ms, 0.9 and 0.7 s | 6.4 and 11.2 s | 2.2 and 1.1 s |
| `WRITERS=100`, 10 s, 1 and 1 | 32.4 s, 46.8 s | 1087 ms, 3.3 s | 70 s | 48 s |

- At rest the median listing was 28 to 31 ms in every run.
- **Asking twice a second hides most of the difference between the medians**, probably because it keeps `incusd` in RAM, so the script asks every 10 s by default.
  That leaves 3 to 6 listings in a run, and 2 in the run with writers before the change: compare several runs, the slowest listing and `isx branch`.
- `isx exec` took 6 to 14 s before and 8 to 31 s after, without writers: it waits on the guest, which `isx-system` does not change.
- `isx stop` worked in 6 of 6 runs before (9 to 28 s) and in none of 5 after, without writers (#3902).
- No listing or ping failed, and the kernel killed no process.

**With the thrash guard, and a forced stop.**
Measured 2027-01-01 with isx 0.6.7+260 (native) on the same Mac, VM and load, three runs each.
"v0.6.7" has the memory protection only; "main" is the appliance built from a6aa3bb05, which also has the thrash guard (#3583) and `incusd`'s OOM score of -1000 (#3565).
The guard kills processes on purpose, so main's overload is somewhat lighter.
`isx stop --force` was timed only after a plain stop that failed:

| | v0.6.7 | main | v0.6.7, `WRITERS=100` | main, `WRITERS=100` |
|---|---|---|---|---|
| Listing, median of each run | 455 to 528 ms | 136 to 171 ms | 458 to 1456 ms | 59 to 286 ms |
| Listing, slowest | 1.0 s | 0.3 s | 3.0 s | 0.7 s |
| `isx branch` | 1.5, 2.1, 2.8 s | 1.1, 1.2, 1.9 s | 44, 49, 95 s | 75 s, 105 s, one failed |
| `isx exec` | 4 to 27 s | 4 to 6 s | 67 to 140 s | 80 to 142 s |
| `isx stop` | failed 3 of 3 | 2.2, 3.9, 4.1 s | failed 3 of 3 | 30 s, two failed |
| `isx stop --force` | 1.7, 1.8, 2.0 s | not needed | 13, 14, 23 s | 64 s; in the other run the guest had just stopped |
| Processes killed | 0 | 1, 2 and 14 of 308 | 0 | 1, 3 and 3 of 508 |

- **On main a plain `isx stop` works again** in this overload without writers, and the forced stop never failed on either appliance.
- Every process killed was one of the overload's `bash` processes, never `incusd`. No listing or ping failed.
- **With constant disk writes, all that touches the disk stays slow on both appliances**: neither change is about the disk.
  The `isx branch` that failed gave up after 31 s, when Incus had not answered its request to create the instance.
  Three runs with such a spread do not tell the two appliances apart there.

The memory of `isx-system` on the same VM, on v0.6.7:

| State | `memory.current` | of it, anonymous | of it, file cache |
|---|---|---|---|
| after `isx build tpl-minimal`, nothing running | 510 MiB | 62 MiB | 434 MiB |
| after two overloads | 505 MiB | 76 MiB | 419 MiB |
| 10 running instances, an `incus exec` open in each | 722 MiB | 290 MiB | 416 MiB |

- The daemons' own memory stays well under the 512 MiB.
- File cache left by a build fills the rest of it, and up to the 512 MiB is then kept from the instances too.
- A container's `memory.swap.max` is `max`, so it may still swap.

## The Mac's VM out of memory, on a Mac (issue #3565)

Measured 2026-12-30 with this change's appliance (kernel 7.4) and a native isx, under `isx-vm`: an M-series Mac with 16 GB of RAM, a VM with 9.4 GiB, 2 CPUs and 12 GiB of swap.
`bench/vm-thrash.sh` ran on `tpl-minimal` with `gawk` added, which it lacks: six processes in two containers that keep rewriting random parts of what they hold.
The runs lasted 25 to 120 s.

| Held, of the RAM | `min_ttl_ms` | Runs that killed | First kill, s | Killed a run | All tasks waiting for memory |
|---|---|---|---|---|---|
| 130% | 0, the guard off | 0 of 2 | none | 0 | 34% |
| 130% | 50, 100, 250 | 0 of 3 | none | 0 | 26% to 33% |
| 130% | 500 | 1 of 1 | 2 | 2 | 10% |
| 130% | 1000 | 2 of 4 | 1 to 2 | 2 | 0% to 1%, and 28% to 32% without a kill |
| 130% | 2000 | 2 of 3 | 1 to 2 | 2 | 0% to 1%, and 25% without a kill |
| 130% | **5000** | 7 of 7 | 1 to 4 | 1 to 2 | 0% to 9% |
| 130% | 10000 | 4 of 4 | 2 | 2 | 0% to 1% |
| 130% | 30000, 60000, 120000 | 3 of 3 | 2 | 2 | 0% |
| 110% | 0 and 100 | 0 of 2 | none | 0 | 16% and 19% |
| 110% | 1000 and 10000 | 2 of 2 | 2 | 1 | 0% to 1% |
| 100% | 0 | 0 of 1 | none | 0 | 4% |
| 100% | 100, 1000, 5000 and 10000 | 5 of 5 | 1 to 3 | 1 | 0% |
| 85% | 5000 | 0 of 2 | none | 0 | 0% |

- Every process killed was one of the six, never `incusd`.
- **This Mac did not stall with the guard off.** Another container never went more than 1 s without running, and Incus's listing took 1 s at most in every run.
- So on it the guard ends a process of such a load earlier than anyone would notice a stall.
- `isx doctor` said `Incus reachable` three times while the guard was off and the VM swapped, and offered no restart.

200 processes of 86 MB in two containers, 180% of the RAM, for 60 s, one run each:

| `min_ttl_ms` | First kill, s | Killed | All tasks waiting for memory | Listing, median and slowest |
|---|---|---|---|---|
| 0 | none | 0 | 5% | 102 ms, 2.1 s |
| 5000 | 1 | 15 | 10% | 94 ms, 1.9 s |
| 10000 | 1 | 40 | 11% | 66 ms, 1.6 s |

Native-image builds of isx's CLI with Maven, each in its own container, at once (one alone took 93 s, and `native-image` peaked at about 2.9 GiB):

| Builds | `min_ttl_ms` | Swapped out | Slowest build | Killed |
|---|---|---|---|---|
| 2 | 0, 1000, 10000 | nothing | 199, 199, 200 s | 0 |
| 3 | 0 | 3.9 GiB | 356 s | 0 |
| 3 | 1000 | 3.9 GiB | 361 s | 0 |
| 3 | 10000 | 4.3 GiB | 360 s | 0 |
| 4 | 5000 | 39.7 GiB | 871 s | 0 |

One build alone, three runs each, on this appliance at 5000 ms and on `main`'s, which has neither the multi-gen LRU nor PSI:

| Build | `main` | This change |
|---|---|---|
| Maven, JVM | 13.6, 14.1, 14.2 s | 13.5, 13.6, 14.0 s |
| Maven, native | 95.8, 96.6, 96.6 s | 96.1, 96.6, 97.9 s |

- In an instance, `systemctl is-system-running` said `running` and `systemd-oomd` was `active`, now that `/proc/pressure` exists.
- In a VM with 6.3 GiB on the same Mac, one run each at 130%: nothing was killed with the guard off, and two processes at 5000 ms, the first after 1 s.
- Not measured: a Mac with a slower disk, builds in a smaller VM, and four builds with the guard off.

## The Mac's VM out of memory, under emulation (issue #3565)

Measured 2026-12-24 with `bench/vm-thrash.sh` against the aarch64 appliance built from this change (kernel 7.4) with the daemons' `memory.min` of #3564, under QEMU without hardware acceleration: 3 vCPUs, 1992 MB of usable RAM, and 2 GiB of swap held to 30 MB/s and 3000 IOPS.
Six processes in two containers kept rewriting random parts of the memory they held, for 40 s a run.
Emulated CPUs are many times slower than a Mac's, so these figures show how the guard behaves, not which value a Mac needs.

| Held, of the RAM | `min_ttl_ms` | First kill, s | Killed | Longest gap in another container, s | Slowest instance listing, s | All tasks waiting for memory |
|---|---|---|---|---|---|---|
| 130% | 0, the guard off | none | 0 | 2 | 8 | 26% |
| 130% | 1000 | none, none | 0, 0 | 1, 1 | 8, 4 | 13%, 30% |
| 130% | 10000 | 19, 18 | 2, 2 | 1, 1 | 3, 3 | 8%, 9% |
| 85% | 1000 | none | 0 | 1 | 4 | 10% |
| 85% | 10000 | none, none | 0, 0 | 2, 1 | 6, 4 | 12%, 10% |

- Every process killed was one of the six, and more than 90% of the swap was free each time.
- **`incusd` was killed once**, with 988 MB of RAM at 1000 ms, in one of two runs.
  It held 124 MiB and each of the six about 100 MiB at that moment, so it was the largest process, and Incus stayed down.
  At 10000 ms the same VM killed three of the six, the first after 9 s.
  `incusd` had the usual OOM score then; the patch measured below takes it off the killer's list.
- Without #3564's `memory.min`, the same 988 MB VM killed nothing at 1000 ms in its one run, and at 10000 ms one process, after 14 s.
  The guard does not count protected memory, so the daemons' older pages no longer hold it back, which can make it fire sooner.
- Writing a 2.9 GB file and reading it twice at 10000 ms, before that change too, did not kill anything, though the kernel scanned about 8 GB of pages for it.
- The two options cost little kernel size: the aarch64 image grew by 2 KB, 30 KB gzipped, and the x86_64 one by 32 KB.

### `incusd` and the OOM killer

Measured 2026-12-30 on the x86_64 appliance under QEMU without hardware acceleration, with 986 MB of usable RAM.
Swap was turned off, so that the kernel had to kill, and 20 processes in one container each filled up to about 64 MB.
`incusd` held about 120 MB, so it was the largest process.

| `incusd` | Runs | `incusd` afterwards |
|---|---|---|
| OOM score 0, without `incus/0029` | 2 | killed in both, and Incus did not answer again |
| OOM score -1000, with `incus/0029` | 2 | running in both, and Incus answered; only processes of the container were killed |

- With swap and `bench/vm-thrash.sh`, with three and with six processes in each container, neither `incusd` was killed in its four runs of 40 s, two at 1000 ms and two at 10000 ms.
  So those runs do not show the difference.

## AES key schedules on GraalVM 25.5 and 25.6 (issue #3720)

Measured 2026-12-26 in an isx instance (aarch64, 6 CPUs, kernel 7.3.9), each run in a fresh JVM without the `AESCrypt.makeSessionKey` exclude.
It counts the JVMs in which at least one AES-256 result was wrong.
Why isx carries the exclude, and when it can go, is design/testing.md "Testing".

| Reproducer | Architecture | Edition | 25.5.5.0.3, JVMs with a wrong result | 25.6.5.1 |
|---|---|---|---|---|
| `StressAes` | aarch64 | Community | 17 of 20 | 0 of 300 |
| `StressAes` | aarch64 | Oracle | 14 of 20 | 0 of 300 |
| key schedule loop | aarch64 | Community | 4 of 120 | 0 of 1,020 |
| key schedule loop | aarch64 | Oracle | 6 of 120 | 0 of 1,020 |
| `StressAes` | x86_64, emulated | Community | 6 of 9 | 0 of 60 |
| `StressAes` | x86_64, emulated | Oracle | 6 of 9 | 0 of 60 |

- `StressAes` is the reproducer of oracle/graal#15090, at 200,000 round trips a JVM, which fails as often as its default 2,000,000.
- The key schedule loop is the reproducer of oracle/graal#14599, one JVM pinned to each CPU.
- The x86_64 rows ran the x86_64 builds under QEMU's user emulation on the aarch64 machine, where excluding the method also cleared 25.5.5.0.3 (0 of 9).
- Not measured: a real x86_64 machine, and the key schedule loop on x86_64.

## Terminal setup on a JVM (PR #3715)

Measured 2026-12-26 on Linux: two size reads, one settings read and raw mode, in a fresh JVM, 20 runs each, medians.
The harness was a small standalone program kept outside the repository.

| | native calls | `stty` through `Subprocess` |
|---|---|---|
| isx has already started a process | 35 ms | 4 ms |
| first process isx starts | 47 ms | 81 ms |

The native calls' cost is linking them, once per process; the `stty` column's second row includes what starting a first process costs a JVM.
A whole `isx shell` on a JVM on Linux aarch64, to a usable prompt, 30 interleaved runs each: 362 ms median (p90 398) with `stty`, 374 ms (p90 448) with the native calls, which is within the noise.
So a JVM install keeps `stty` (design/terminal.md "Interactive shell resize and status bar rendering").

## The resolv.conf check and its repair in one exec (issue #3748)

Measured 2026-12-26 in an isx instance (LXC, Fedora 45, aarch64, 6 cores) with Incus 6.23 and a Fedora 45 container, on the JVM (Java 25).
`ProxyConfig.fixResolvConfIfNeeded` was timed after a warm-up, 20 calls a round in a fresh JVM, eight rounds of each build, alternating.
The machine was loaded by others, so the fastest round's median is given beside the median of the eight.

| File in the guest | Before (`de4b2dee0`), ms: fastest, median | One exec, ms: fastest, median |
|---|---|---|
| names the bridge's gateway | 16.2, 25.0 | 16.3, 30.5 |
| names another address, so is repaired | 34.7, 53.6 | 19.9, 31.5 |

A repair now costs about what a check does.
The healthy medians differ by less than the rounds do among themselves (16 to 40 ms before, 16 to 59 ms after).
So the script's own cost was timed inside the guest, 500 runs of each command, four times:

| Command | Per run, µs |
|---|---|
| `head`, the check before | 329 to 511 |
| the bounded read, `grep` and repair alone | 1,379 to 1,593 |
| the same behind the shell's own test of isx's one line | 513 to 775 |

The check is not skipped or run beside the shell: design/network.md "DNS: static resolv.conf + bridge dnsmasq" says why.

## A cold cache fill, with a commit's flushes outside the store's lock (issue #3827)

Measured 2026-12-28 in an isx instance (6 CPUs, 10 GB, btrfs), on the JVM (Java 25), not the native image.
A harness kept outside the repository ran the whole proxy in one process with a loopback upstream and 64 clients at once, each asking for the next of 2,000 artifacts of 20 kB that were not cached.
A Maven client asked for the jar and then its `.sha1`, which waits for the jar's commit; an npm client asked for the tarball.
"Before" is `5e67c19b5`, "after" is the same code with the sidecars written and flushed before the lock.
The slow disk is emulated: a preloaded library adds 5 ms to every `fsync` and `fdatasync`.
Each figure is the median of four interleaved rounds, with the range in brackets.

| disk | client | until all were committed, before | after | p50 of a client, before | after | p99, before | after |
|---|---|---|---|---|---|---|---|
| this one | Maven | 2.10 s (1.42-2.56) | 1.41 s (0.99-1.59) | 56 ms | 38 ms | 170 ms | 77 ms |
| this one | npm | 2.02 s (1.51-2.14) | 1.54 s (1.43-2.43) | 53 ms | 41 ms | 147 ms | 151 ms |
| 5 ms per flush | Maven | 4.47 s (4.27-5.02) | 1.95 s (1.79-2.24) | 155 ms | 53 ms | 275 ms | 152 ms |
| 5 ms per flush | npm | 4.91 s (4.55-5.74) | 1.87 s (1.63-2.31) | 129 ms | 49 ms | 323 ms | 142 ms |

- **Where a flush is slow, a cold fill finishes in less than half the time.**
  The commits make as many flushes as before, but no longer queue behind those of other artifacts on the same lock stripe.
- **On this disk the ranges overlap**, so its rows show no regression rather than a gain.
- The upstream answers at once, so a fill over a real network gains less.
- These npm requests stored a `.shasum` alone; a tarball whose packument was fetched through the proxy also stores an `.etag`, one more flush that was under the lock.

## What `isx list` asks Incus for (issue #3749)

Measured 2026-12-26 in an isx instance (aarch64, 6 CPUs, kernel 7.3.9) on a nested Incus 6.23 with a btrfs pool.
The containers run Alpine and are idle.
Each cell is the median and the 95th percentile of 200 requests on one kept-alive connection to the daemon's socket, the three kinds taking turns.

| Running containers | `instances?recursion=1` | `instances?recursion=2` | one instance's `/state` |
|---|---|---|---|
| 1 | 1.1 ms, 2.0 ms | 4.9 ms, 7.1 ms | 3.7 ms, 5.9 ms |
| 4 | 1.3 ms, 3.2 ms | 8.7 ms, 17.2 ms | 3.3 ms, 8.0 ms |
| 10 | 2.1 ms, 5.3 ms | 24.8 ms, 36.4 ms | 4.2 ms, 7.0 ms |

- The whole `isx list --format=json` on the JVM went from a median of 172 ms to 158 ms, over 25 runs of each build in turn.
- That was with eight containers running, one frozen and one stopped, and one of the running ones had no address stamp, so the new build made two requests.
- Not measured: the native binary.

**With VMs**, measured 2026-12-30 on `main` at acc160f1a, on a nested Incus 6.23 with three Fedora 45 VMs of 2 GiB each.
The machine is itself a VM (x86_64, 8 vCPUs of an AMD Ryzen 9 9950X3D2, kernel 7.3.10).
Each run lasted 20 s, with the kinds of request taking turns on one kept-alive connection, and made about 450 requests of each kind.
The restart runs began right after `incus restart --force` of all three VMs.
Each cell is the median, the 95th percentile and the maximum.

| Run | `instances?recursion=1` | `instances?recursion=2` | one VM's `/state` |
|---|---|---|---|
| three VMs running | 2.8 ms, 3.7 ms, 5.9 ms | 27.8 ms, 34.0 ms, 48.9 ms | 13.0 ms, 16.7 ms, 26.3 ms |
| forced restart 1 | 3.4 ms, 9.4 ms, 29.1 ms | 35.4 ms, 69.9 ms, 142.0 ms | not measured |
| forced restart 2 | 3.4 ms, 8.4 ms, 34.2 ms | 33.2 ms, 70.2 ms, 126.8 ms | not measured |
| forced restart 3 | 3.4 ms, 10.2 ms, 31.3 ms | 36.0 ms, 73.9 ms, 141.7 ms | not measured |

- **With three VMs running, `recursion=1` takes a tenth of the time of `recursion=2`**, about 25 ms less.
- **A booting VM did not make `recursion=2` wait for seconds**: its slowest request took 142 ms.
- `recursion=1` is slower during a boot too: its median rose by 0.6 ms and its slowest request took 34 ms.
  The cause was not looked for; three VMs booting on the same 8 vCPUs is a likely one.
- The first VM's agent answered 12.4 to 13.4 s after each restart, so each restart run also holds about 7 s with that VM booted.

## Waiting for a task in the guest, against the two-second poll (issue #3745)

Measured 2026-12-26 in an isx instance (aarch64, 6 CPUs, kernel 7.3.9), Incus 6.23 nested in it, Fedora 45 containers with util-linux 2.42.4, JVM.
A harness called `Tasks.await` and `Tasks.awaitAny` against real tasks that slept 2.3 to 3.7 s and then wrote the time.
"Late" is from that moment to the call's return, the final status read of `task_status` included.
`main` is at 1762d0c2a.

| Wait | Late, `main` | Late, blocking | Execs, `main` | Execs, blocking |
|---|---|---|---|---|
| `task_status`, five tasks | 543 to 1857 ms | 59 to 122 ms | 4 | 2 |
| `wait_any` over three instances, three runs | 869 to 1683 ms | 27 to 35 ms | 9 | 3 |

- `main`'s execs grow with the wait, one per instance every two seconds; the blocking wait's do not.
- With three execs blocked the process held 12 to 13 more sockets than before the wait, some of its requests on connections it already had open.
- A cancelled wait returned at once and left no `waitpid` in the guests, and neither did a `kill -9` of the waiting process.
- Not measured: a Mac, where each connection crosses the VM's tunnel.

## The pause between two checks for a started VM, on a Mac (issue #3747)

Measured 2026-12-30 on an Apple M6 with 16 GB of RAM, macOS 27.3, under `isx-vm`, with the 0.6.7 appliance and native builds of `main` at a54491b94 that differ only in `READY_POLL_INTERVAL_MS`.
Each round ran `isx vm stop` and then `isx vm start`, ten rounds a set, the two builds of a set alternating.
In sets 1 and 2 an observer asked Incus every 10 ms whether it answers; in set 3 nothing ran beside isx; in set 4 the observer only read the VM's console log for `ISX READY`.
"The VM is ready" is the moment Incus first answered the observer in sets 1 and 2, and the console's `ISX READY` line in set 4; set 3 did not measure it.
The guest starts the forwarder to Incus before it prints that line, so Incus may answer earlier than set 4's times, and what is left after them may be longer than set 4 shows.
Medians in ms, with the range:

| Set | Pause | `isx vm start` | The VM is ready | `isx vm start` ran on after that |
|---|---|---|---|---|
| 1, asking Incus | 1000 ms | 2296 (2292 to 2353) | 1876 (1859 to 1926) | 425 (386 to 475) |
| 1, asking Incus | 100 ms | 1923 (1892 to 2020) | 1892 (1861 to 1929) | 36 (-12 to 91) |
| 2, asking Incus | 100 ms | 2004 (1978 to 2080) | 1960 (1921 to 2066) | 42 (6 to 71) |
| 2, asking Incus | 50 ms | 2012 (1950 to 2062) | 1985 (1940 to 2052) | 12 (-1 to 56) |
| 3, no observer | 1000 ms | 2299 (2292 to 2347) | | |
| 3, no observer | 100 ms | 2134 (2052 to 2231) | | |
| 4, console log | 1000 ms | 2294 (2285 to 2447) | 2148 (2091 to 2344) | 144 (68 to 197) |
| 4, console log | 100 ms | 2233 (2146 to 2255) | 2176 (2106 to 2212) | 49 (29 to 93) |

- **With 100 ms, a start ends within 0.1 s of Incus answering**, by sets 1 and 2.
  With 1 s it ended at about 2.3 s in nearly every run, which fits the same check finding the VM ready each time.
- **The gain was 374, 165 and 61 ms** in sets 1, 3 and 4.
  A start can gain what was left of the old pause, so a VM that is ready later, but before the same check, gains less.
  That is the likely reason for the smaller gains, not a measured one: set 4's VM printed `ISX READY` later than set 1's answered, which are two different events, and set 3 shows only that its starts with 100 ms took longer than set 1's.
  By the same reasoning, a VM that is ready just after a check would gain nearly 1 s.
- **Many starts in a row make the VM boot more slowly**: `ISX READY` came 1.5 s after the guest's kernel started at first, and rose to as much as 1.9 s in later starts.
  After 100 s with the VM stopped it was back at 1.5 s, and the starts at 1.9 s with 100 ms against 2.3 s with 1 s (two rounds).
  Set 1 is therefore the nearest to a person's start; the cause of the slowdown was not looked for.
- The observer that asked Incus did not cause it: four more rounds with it, after set 4, gave the times of set 4.
- 50 ms leaves less after the VM is ready, but the whole start was no shorter, so 100 ms stands.
- **A refused request is cheap**: a median of 0.4 to 0.6 ms, and 22 ms at most, over 65 to 72 refused requests a start.
  These are the observer's requests, not isx's own checks, which were not timed.
- A negative value means isx saw Incus answer before the observer did.
