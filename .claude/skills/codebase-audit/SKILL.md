---
name: codebase-audit
description: Run a codebase-wide efficiency, reliability, concurrency, and GraalVM native-image audit across incus-spawn and its sibling repositories, then execute findings in phased PRs. Use when asked to audit performance, binary size, startup latency, memory/resource leaks, deadlocks, unsafe operations, or outdated benchmarks and performance notes.
---

# Codebase audit

A structured, repeatable procedure for auditing `incus-spawn`, its Swift `launcher/` included (and, where relevant, the sibling repositories `~/incus-spawn-images` and `~/incus-spawn-templates`), for efficiency, reliability, concurrency, and GraalVM native-image issues.

## 1. Separate hard invariants from revisitable decisions

Read both layers before raising findings so proposals neither weaken security nor accept stale benchmarks uncritically.

- **Hard invariants (never loosen without Sanne's decision):**
  - `docs/dev/CHARACTER.md`: isolation, credential handling, and fail-closed behaviour.
  - Every file in `.claude/rules/`: each holds what a contributor must do or must never do in its area, such as deny-by-default MCP scope, project-local confinement and declared secrets.
  - The binding rules of the root `CLAUDE.md`, such as the native-image initialization rules, checksums verified against the publisher, and the `-march` choice of each binary.
- **Historical performance rationale (read to understand *why*, then challenge where premises shifted):**
  - `design/*.md` (including "Considered and deferred" sections) and `docs/dev/PERFORMANCE-NOTES.md`.
  - Treat old benchmarks as dated evidence, not permanent truth.
  - Check whether newer changes invalidated an earlier trade-off or moved where the real bottleneck sits.
    Look both within our own codebase (new features, refactors, changed call frequencies, or earlier optimization passes that shifted the profile) and in dependencies or runtimes (JDK, GraalVM, Quarkus, Vert.x, Netty, Incus, or kernel upgrades).

## 2. Run parallel read-only reconnaissance across subsystems

Split the read-only sweep across parallel research passes so no single context window tries to skim the entire repository shallowly:

1. **Native image, startup & build-time initialization:**
   - Dead-code pruning, substitutions and build-time guards under `common/src/main/java/dev/incusspawn/graal/` and `proxy/src/main/java/dev/incusspawn/graal/`.
   - Build-time vs run-time initialization (the `--initialize-at-run-time` list in the `src/main/resources-filtered/application.properties` of `cli` and of `proxy`, `RuntimeConstants`, `RuntimeServices`, `Platform`), bundled resources, binary size (`--emit build-report`), GC/PGO/optimization flags, and short-lived CLI startup syscalls (`strace` on `--help`, `--version`, `list`, `shell`).
2. **Incus transport, lifecycle & interactive latency:**
   - Redundant REST round-trips on `branch`, `start`, `shell`, `run`, and `list`.
   - Exec/WebSocket framing, buffer copies, subprocess forks, and guest boot count.
3. **Template build pipeline & guest scripts:**
   - `BuildCommand`, `GuestProvisioning` (including the `isx-trust` helper it installs), `RepoCloner`, `SkillInstaller`, and `appliance/`.
   - The guest helpers of `~/incus-spawn-images` (watchdogs, boot scripts).
4. **MITM proxy hot path & memory:**
   - Vert.x event-loop blocking (`executeBlocking` ordering, synchronous disk I/O, locks), per-request allocations/crypto/parsing, and heap/buffer sizing against `proxy/pom.xml`'s current settings.
5. **TUI, MCP & shared `common` utilities:**
   - UI-thread stalls (`render()`, `TickEvent`), per-frame allocations, N+1 listings/probes, and `jjq`, regex, or redaction hotspots.
6. **Reliability, leaks, concurrency & unsafe operations (cross-cutting):**
   - **Leaks:** unclosed HTTP clients, channels, streams, or temp files; uncancelled Vert.x timers; unbounded maps or caches in long-lived `isx-proxy` and `Tui` sessions; leaked threads or orphaned child processes (`Subprocess` timeout and cancellation hygiene).
   - **Deadlocks & races:** lock-ordering cycles (`HostLock` nesting, `MitmProxy` `authLock` vs monitors, `SessionStore` multi-account locks), blocking I/O under locks, Vert.x event-loop/context races, and check-then-act TOCTOU races.
   - **Unsafe operations:** symlink/permission/ownership checks (`OwnDirectory`), guest shell-quoting, unbounded reads or allocations on untrusted inputs, silent catch or fail-open paths, and native-image guard blind spots.
7. **Stale-assumption & `PERFORMANCE-NOTES.md` hygiene sweep:**
   - Review `docs/dev/PERFORMANCE-NOTES.md` and `design/` "Considered and deferred" sections for decisions whose premises or numbers are now outdated.
   - Flag obsolete benchmark sections that should be re-measured and pruned once superseded.

## 3. Verify claims and build like a release

- Verify every finding directly against the current `main` source with exact file and line citations.
- Never assume a heap size, flag, or behaviour without reading the current `pom.xml` and source.
- **Reserve `-Dnative.optimization=-Ob` strictly for fast edit-loop checks** of static build-time guards and substitutions (both `graal/` packages, in `common` and `proxy`) and functional or `strace` checks, as the `build-native-cli` and `build-native-proxy` jobs of `.github/workflows/test-integration.yml` build.
- Never quote latency, throughput, RSS, or binary-size numbers from `-Ob` or instrumented builds.
- **Use full release-grade PGO builds for all benchmarking, binary-size audits, and `PERFORMANCE-NOTES.md` re-evaluations:**
  - Collect, merge and apply the profiles as `.github/workflows/release.yml` does, following `docs/dev/PGO.md` "Mechanics" and "Phase 3: collecting and applying profiles in the release run".
  - For a binary-size audit, add `--emit build-report` with `-Dquarkus.native.additional-build-args-append`.
    Never set `quarkus.native.additional-build-args` for it: that replaces the module's list and drops `--initialize-at-run-time`, `-march` and the PGO arguments, so the report describes another binary.
  - Check profile quality by saving the build's log and running `.github/scripts/check-pgo-quality.sh <log> [binaries]` on it, which reads the line the `pgo` profile's `-H:+PGOPrintProfileQuality` prints.
    The script expects two binaries by default, so a build of one module passes `1`.
- Use `validate-on-real-incus` when measuring or verifying changes to how `isx` drives Incus.

## 4. Classify findings and plan in two phases

Write the full audit report and phased plan to a GitHub issue before Phase 1 starts, since boxes are wiped and a local artifact is gone by Phase 2.
Present a prioritized Top-10 summary before editing code.

Group findings into four buckets, ranked by impact and severity:

1. **Correctness, leaks & safety fixes (Phase 1):** deadlocks, races, resource/memory leaks, unsafe operations, and fail-open bugs.
2. **Clear efficiency wins (Phase 1):** strictly better optimizations that need no benchmarking to justify (redundant round-trips, extra boots, event-loop or UI-thread blocking, unnecessary forks, dead-code or build-host heap leaks).
3. **Decisions worth challenging (Phase 2):** old benchmarks or deferred ideas whose premises have shifted: state the old premise, what changed since, and how to re-measure.
4. **Trade-offs needing benchmarks first (Phase 2):** tuning or structural trade-offs (buffer sizes, GC/PGO flags, platform-specific paths such as macOS).

### Why two phases

Implement and land **Phase 1 (Buckets 1 and 2) first**, before running heavier benchmarks or evaluating **Phase 2 (Buckets 3 and 4)**.
Straightforward correctness and structural wins do not need benchmarking to justify, and landing them first removes noise and shifts the profile so Phase 2 measurements evaluate the cleaned-up baseline.
Re-collect PGO profiles after Phase 1 lands so hot/cold code layout and inlining reflect the updated hot paths before running Phase 2 comparisons.

## 5. Ship clean PRs and prune stale performance notes

- Split implementation into small, single-concern PRs (and companion PRs in sibling repositories where a fix belongs there).
- Update the relevant `design/` page in the same PR and add behaviour tests rather than implementation-detail tests.
- Keep `docs/dev/PERFORMANCE-NOTES.md` current, not append-only: when a re-measurement confirms a new direction or a mechanism has been replaced, **replace or prune** the superseded measurements rather than stacking contradictory tables beside them.
- Keep historical performance notes only where they still justify an active decision cited by `design/`.
- Open GitHub issues for larger follow-ups or measurements requiring another host (such as bare-metal macOS benchmarks).
