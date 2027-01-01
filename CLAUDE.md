# CLAUDE.md

This file provides guidance to Claude Code (claude.ai/code) when working with code in this repository.

Full Git clone acceleration is specified in [Git preparation](docs/dev/GIT-PREPARATION.md): remote-authoritative selection, bare reference/dissociation, immutable bounded clean snapshots and reader leases.
A snapshot holds only the ref a template requests, its branch or tag or else the remote's default branch, with its history; the guest fetches other branches itself, lazily (#1990).
The build's own copy of it also gets the tags into that history which the guest's and the host's readings both show at one ID, never the published snapshot (#2051).
Borrow host objects directly, without a preliminary pack copy; a failed reference attempt retries once from the remote before publication.
A new ref's first snapshot borrows the same way from a verified snapshot of another ref of the same URL (#2050).
Refresh verified snapshots incrementally when their old history remains selected, sharing owned packs and validating new objects; removed history and pack compaction use a clean rebuild.
Never run build-time fetch or maintenance in a user checkout, or mount its full object store for a full clone.
Network-source preparation accepts only HTTPS, SSH and Git network URLs; file transport and remote helpers are blocked even after URL rewrites.
Check the guest's template-account access before fetching, cloning or publishing (only the host's `ls-remote` runs beside it) and mount a snapshot, warm hits included, only when the guest's own reading shows its ref at the same ID.
Complete all access checks before priming; only raw shallow references gate other repos' primes once preparation begins.
A guest re-read after the remote moved may follow another repo's prime; a refresh fetches the ref by name and keeps it only at the ID the guest read, never fetching an ID a reading names.
The shallow transport/fixup path remains separate.
Explicit `repos[].host-source` uses a separate offline export of local branches/tags and their reachable objects, including unpushed history.
It never copies the source object store wholesale, fetches its remote, mounts its checkout or falls back to the network.
Only a leased independent prepared repository enters the guest; checksum verification and detachment precede prime.
Host sources require full history and trusted templates; project-local definitions remain unable to prepare host repositories.
Resolved source associations are stamped at build for automatic remotes, with host-owned cleanup records that survive instance or template deletion.
A `repos:` entry's `remote:` renames the clone's `origin` and `remotes:` adds others, never fetched and skipped by `git fetch --all` (#343).
A remote URL's one placeholder, `{github.login}`, is filled from the instance's GitHub account at build and on every move to an account with a token, and left holding the placeholder without one (`RepoRemotes`, design/templates.md "A repo's remotes"); isx creates no forks.


## Project Overview

incus-spawn (`isx`) is a CLI tool for managing isolated Incus-based development environments.
It creates full Linux system containers (not application containers) with copy-on-write branching, a MITM TLS proxy for credential isolation, and an interactive TUI.
See README.md and the pages in `docs/` (published on isx.run beside it; maintainer notes are in `docs/dev/`) for user-facing docs, DESIGN.md and the `design/` pages it indexes for architecture rationale, and [docs/dev/CHARACTER.md](docs/dev/CHARACTER.md) for the project's mission and design philosophy.

**`AGENTS.md` is the short entry for agents that do not read `CLAUDE.md`** (#2477): Antigravity CLI finds `AGENTS.md`, `.agents/rules/` and `.agents/skills/`, not `.claude/`.
It summarizes the build and the rules every change follows, and points at `CLAUDE.md` and each `.claude/rules/` file as on-demand references, since those hold far more than Antigravity's 24 KB per-file cap.
Each skill under `.claude/skills/`, which stays canonical, must be linked from `.agents/skills/` by a symlink.
Keep it a summary: a rule that changes here changes in `AGENTS.md` too when it lists it.

**Keep notes in the repository**: the machines this is developed on are wiped regularly, so anything worth remembering between sessions goes in a committed file (this one, `.claude/rules/`, a `design/` page), never only in local agent memory.
Changes an existing host needs by hand, such as moving the CoW pool off a loop file, go in [docs/dev/MIGRATIONS.md](docs/dev/MIGRATIONS.md).

**List every divergence from stock Fedora in [docs/FEDORA.md](docs/FEDORA.md)** (published as isx.run/docs/fedora), in the same change that makes it.
That covers a masked unit, a changed default or a replaced file, whether it comes from isx, a built-in template or the base images.

**The project spans several repositories, and the technical work is delegated.**
`isx` is only part of it: the base images live in [`incus-spawn-images`](https://github.com/Sanne/incus-spawn-images), the template definitions in [`incus-spawn-templates`](https://github.com/Sanne/incus-spawn-templates), and the install channels in [`homebrew-tap`](https://github.com/Sanne/homebrew-tap) and [`isx-apt-releases`](https://github.com/Sanne/isx-apt-releases).
When a fix belongs in one of them, open the companion PR *there* and cross-link it with the issue here.
A change that only lands in this repo will not reach users whose breakage came from an image or a template (#842 / incus-spawn-images#15 is the worked example: the symptom was `isx shell` timing out, the fix was one line in a base image).
The investigation and the code belong to an agent running in an isx instance, not to the session holding the conversation.
Branch one (`isx branch --from tpl-isx <name>`) and drive it headless with `incus exec <name> -- su - agentuser -c 'claude -p "<brief>" --permission-mode bypassPermissions'`, then keep only its conclusion.
Probing instances, running package managers and reading build output by hand fills the conversation with detail that belongs inside the instance.

**Base-image checksums are verified against the release, never trusted.**
The `image_sha256` and `vm_image_sha256` values in `common/src/main/resources/images/minimal.yaml` are what makes a base-image download safe, so a wrong one is either a broken install or a silently unverified image.
They have been wrong on `main` more than once -- most recently `fedora-44-20261001`, merged wrong in `99d8d9dc` and repaired in `cf7be662`.
The cause was structural: the `repository_dispatch` path of the retired `update-base-image.yml` copied the sums from the payload the images repo sent.
The upstream watch (`upstream-watch.yml`, item `base-image` of `upstream/manifest.yaml`) now derives them from the release's own sums files, and `upstream-verify` checks all four against the release on every PR that changes `minimal.yaml`, a bump by hand included (#1678, #2036).
**Never merge a base-image bump whose `upstream-verify` job did not run or did not pass.**
Mind that the pairing is as easy to get wrong as the digits (`-vm` is the VM disk, the bare name is the container rootfs, and each has an x86_64 and an aarch64); the check holds it, its log and the bump's PR list each checksum beside its asset, and this command repeats the check:

```shell
gh release download <tag> -R Sanne/incus-spawn-images -p SHA256SUMS -O -
```

Four lines, four fields, and every one has to match the asset it names.
When the bump moves `vm_image_url` to `-vm-direct.tar.xz` (its PR says `VM image: direct`), the two VM sums come from `SHA256SUMS.v2` instead (`-p SHA256SUMS.v2`), which lists those as well as the four.
Fedora 45 releases publish `SHA256SUMS.v2` alone (#1862), so for them every sum comes from it.
The Maven, mvnd, Incus (`INCUS_SHA512`) and Alpine (`ALPINE_SHA256`) pins, and the Arch and Ubuntu cloud images of `scripts/distro-images.env`, now move through the upstream watch's `signed-file` items, which hash a file only after its OpenPGP signature checks against a key committed in `upstream/keys/` with its fingerprint pinned in the manifest (#2210); the Maven wrapper checks Central's zip against its signed sum.
The same applies to a tool download added to `ToolDef` or a tool YAML, to the appliance kernel's `KERNEL_SHA256` in `appliance/kernel/build-kernel.sh` (from kernel.org's signed `sha256sums.asc`, which `appliance/kernel/update-kernel-pin.sh` verifies against the committed autosigner key: `bump` writes the pin, and `kernel-pin-signed.yml` fails a wrong one with `main`'s copy of the script and key, never the PR's), to `INCUS_SHA512` in `appliance/build.sh` (from the Incus release's tarball on linuxcontainers.org, its `.asc` checked against Stéphane Graber's key), and to its `ALPINE_SHA256` per arch (from the release's `.sha256` file, its `.asc` signature checked, #2045): take the checksum from the publisher, never from a build log or another PR.
The `idea-backend` pin (`common/src/main/resources/tools/idea-backend.yaml`) is bumped by the watch the same way, from JetBrains' products API and the `.sha256` beside each tarball.
The `graalvm` pin (`common/src/main/resources/tools/graalvm.yaml`, GraalVM Community Edition, #2719) is bumped by the watch from the `.sha256` asset beside each tarball of the `graal-` releases.
The `jasolo` pin (`common/src/main/resources/tools/jasolo.yaml`) is proposed by the watch from the release asset's GitHub digest, re-hashed; jasolo ships no sums, so it is a `review` item that Sanne merges (design/upstream.md).
The `agy` pin (`AntigravitySetup.java`) is proposed by the watch's `antigravity` item from Google's stable Linux manifests, the tarballs checked against their sha512 and re-hashed; it is a `review` item, since isx parses what agy prints (design/upstream.md "The antigravity source type").
The `rex` pin (`common/src/main/resources/tools/rex.yaml`) is proposed by the watch's `rex` item from Superlogical's preview rpm repository, each sha256 from the primary metadata that a `repomd.xml` signed by the pinned key hashes; it is a `review` item (design/upstream.md "The rpm-repo source type").
The Incus CI installs on its Ubuntu runners is the exact Zabbly build `scripts/zabbly-incus.env` pins, installed by `.github/scripts/install-incus.sh` with the committed `upstream/keys/zabbly.asc` (#2733).
The watch's `zabbly-incus` item proposes each new build from the repository's signed `Release` file; it is a `review` item, and a person runs `release.yml` on the bump before merging it (design/upstream.md "The apt-repo source type").

**The upstream watch is the one place a pin moves by itself** (#2036).
`upstream/manifest.yaml` declares each watched item, `upstream/engine` proposes a bump PR as the `isx-upstream[bot]` app for a `mechanical` or `review` item and an issue for a `judgement` one, `upstream-verify` re-derives every PR's pins from the publisher and requires an app PR to be exactly the engine's regeneration, and only such a PR of a `mechanical` item may the bot merge.
A `review` item's PR is proven the same way and merged by Sanne alone (#2210).
The poms' Maven Central pins (the build plugins as one family, aesh, jjq and json-schema-validator) are `review` items of the `maven-central` source type.
Its verifier, `central-exists`, proves Central published the version, not a signature, so `validate` refuses it on a `mechanical` item (design/upstream.md "The maven-central source type").
The watch also serves sibling repositories, today `incus-spawn-images`: each holds its own `upstream/manifest.yaml` and `upstream/engine.ref`, the incus-spawn commit whose engine plans and verifies it (`UPSTREAM_REPO_ROOT`), and its issues are opened here (design/upstream.md "Sibling repositories").
Its `ISX_REF` and that engine pin are `git-main-paths` items, moved to the newest commit on incus-spawn's `main` that changed what the sibling reads, under `main-commit`, which `validate` lets the bot merge only for a first-party repository.
Every GitHub Action is pinned to a commit with its release tag beside it (`owner/repo@<sha> # vX.Y.Z`, `WorkflowActionsPinnedTest`); the `github-actions` item is `judgement`, since the app has no `workflows` permission, so the watch opens an issue and a box writes the bump with `upstream.sh apply`.
Every AI model ID isx sends or suggests is declared in `common/src/main/resources/models.yaml` and read through `ModelIds`, never written in a source file (`ModelIdsGateTest`); the `models` item reads it and opens an issue for a deprecated, retired or superseded ID (#2227).
The mechanics and the threat model are in design/upstream.md, the CI jobs in `.claude/rules/ci.md`, and what Sanne sets up by hand in [docs/dev/UPSTREAM-SETUP.md](docs/dev/UPSTREAM-SETUP.md).

**The project's Mac Mini runs the macOS jobs of trusted code** (#2298).
`mac-route` sends `unit-tests-macos` and `launcher-macos` to it for this repository's own events and for PRs from this repository or the bot's fork (`.github/self-hosted/trusted-heads`), while `mac-heartbeat.yml` shows it up and free; everything else runs on `macos-15`.
The Mini's job-started hook, not the route, keeps other code off it, since a PR's workflow names its own `runs-on`.
It is shared with the agent runner through one lock: a job the agent holds it against gives itself up to its `-fallback` twin on `macos-15`.
It is not thrown away after a job: `~/.m2`, the Swift and Xcode caches and the hook's turn files stay there between jobs.
So `unit-tests-macos` runs there but skips `KeychainTrustMacTest`, which changes the System keychain, and `macos-keychain-trust.yml` runs that test on GitHub's runner.
The setup is [docs/dev/MAC-CI-SETUP.md](docs/dev/MAC-CI-SETUP.md); the rationale is design/testing.md "The Mac Mini runs the trusted macOS jobs".

**The project's Linux server runs `unit-tests` of trusted code, one fresh isx instance per job** (#2519).
`linux-route` (`runner-route.sh linux`, the same trusted heads as the Mini) sends it there while `linux-heartbeat.yml` shows the runner up and free, and to `ubuntu-26.04` otherwise.
The host's loop (`.github/linux-runner/isx-ci-runner.sh`) registers a just-in-time runner, branches `tpl-isx-ci-linux` for it, and destroys both after the job; the instance's root-owned job-started hook refuses untrusted code.
Every isx start gives an instance a proof for each namespace the host's proxy serves, whatever its tools, so the tool list does not keep accounts out.
Before the runner starts, the exec runs the template's root-owned `drop-credentials.sh`, which removes `/run/isx`'s proofs, secrets and ChatGPT look-alikes, Codex's copy of them and the GitHub Git helper, and fails when `/run/isx` holds anything but `proof-generation` and `proof-version`.
The runner starts only after it, in a clean login environment, so a job's requests carry no proof and the proxy adds no credential to them.
`isx account reset-proofs` on a running CI instance would deliver them again mid-job, so such an instance is destroyed, never reset.
The setup is [docs/dev/LINUX-CI-SETUP.md](docs/dev/LINUX-CI-SETUP.md); the rationale is design/testing.md "A fresh isx instance runs unit-tests for trusted code".

**The wait from `isx branch` to typing in the agent is the interactive path, and latency on it is never noise.**
A person branches when they have an idea, and waits until they can type about it.
The path covers `isx branch`, `isx start`, `isx shell`, `isx run` and the TUI's actions for them.
It ends when the instance's default action accepts input, which for an agent template is the agent's first screen, never at the copy or at a shell prompt.
A container starts in well under a second, so a few milliseconds or a handful of redundant Incus round trips are a real share of the wait.
A read costs well under a millisecond, on Linux and over the macOS vsock tunnel alike (docs/dev/PERFORMANCE-NOTES.md "CLI latency on macOS"); a settings write costs about 10 ms: 6-10 ms on macOS, 11-13 ms on Linux btrfs.
Work that the start or the first screen does not need runs beside the start or after the person can type, never in sequence before it (design/instances.md "The interactive path ends where a person can type").
A change that adds a request, a guest exec, a host process or a config load to the path must say so in its PR, with what the person gets for it.
When a flow repeats a read, fix it rather than weighing whether it is worth it.
Pin the result in a request-budget test (such as `InstanceLifecycleRequestBudgetTest`), and trace it against a real Incus with `bench/trace-branch.sh`, since `FakeIncusDaemon` does not see what the proxy health check and refresh ask for.

**Each fact has one home, and a change edits that home alone.**
The code holds what isx does.
A `design/` page holds why, and what the decision gives up; DESIGN.md indexes those pages and lists each page's sections.
A `.claude/rules/` file holds what a contributor to that area must do or must never do.
This file holds only what binds every change, and points at the rest.
A new mechanism writes its rationale in the area's `design/` page in the same PR, and adds a rule only when a contributor could break something by not knowing it.
A new page or a new top-level section is added to DESIGN.md's index in the same change.
Measurements go to `docs/dev/PERFORMANCE-NOTES.md`, and a design page cites them.
Never restate in a second file what one already says: link to its section.
When a change would edit the same fact in two prose files, it deletes one of them in that change.
Prose names where a version, a default or a count is set, never its value (`.claude/rules/writing.md` "Accuracy").
A test is owed for behaviour, not for how the code is arranged today, and a value written in several places is given one definition before a test guards its copies (design/testing.md "What earns a test").
A bug fixed a second time gets an issue for its kind (design/testing.md "What earns a test").

**Markdown source: one sentence per line, and short sentences** (#1243).
This applies to README.md, `docs/*.md`, DESIGN.md, `design/*.md`, this file and `.claude/rules/`, so that a diff shows exactly which sentence changed.
A sentence never wraps, and a line never holds two sentences.
In a list item, each sentence after the first goes on its own line, indented to the item's text; in a block quote, each line starts with `> `.
Headings, tables (a row stays on one line), code, HTML and front matter are exempt.
`DocsOneSentencePerLineTest` enforces this in `mvn test`.
**A guide is one task per page**, `docs/guides/<slug>.md` at `isx.run/guides/<slug>` (#2682): a landing page for a search, from an installed isx to the working result.
It links to the reference for every option and mechanism and never restates it, and states its search description in front matter; `.claude/rules/writing.md` "Documents" has the rest, and `GuidesTest` holds the description, `llms.txt` and the deploy paths.
A docs-only PR runs these docs tests in `docs-gates.yml`, since `test-integration.yml` runs no test for it (design/testing.md "CI runs the jobs a change can affect"); a test reading the repository's docs is tagged `@Tag("docs")` (`DocsGatesWorkflowTest`).
README.md, `docs/*.md` and the guides in `docs/guides/` also keep to the budgets in `.claude/rules/writing.md` (a paragraph of at most four sentences and 60 words, a sentence of at most 40, no dashes, no issue numbers), enforced by `DocsShapeTest`.
Their lists mirror the code's: every top-level command in the README's CLI table and `docs/CLI.md`, every built-in tool in the Tools page's table, every tool with a proxy credential in the README's credential table (`DocsListsTest`).
A new command or tool fails that test until its page names it.
What the reader needs comes before the mechanism, and clarity outranks brevity, in every text a person reads, PR descriptions and review comments included: `.claude/rules/writing.md` "What the reader needs comes first".
State the point in the reader's terms before the mechanism, say what a design decision gives up, and tell a scenario in order through to its outcome.
Never fix anything by going vague.
State as fact only what isx enforces; what holds because a person follows a rule, such as a project's AI policy, is written as that rule ("is supposed to", "must"), never as a promise (`.claude/rules/writing.md` "Say who keeps a rule").
In a sentence, negate the verb ("does not filter the connections", never "filters nothing"), name what a verb acts on and where, use literal words, and state the consequence.
Split a sentence of more than about 40 words where it splits cleanly; `.claude/rules/writing.md` "Splitting a sentence" lists the only word changes a split may make.
The text isx prints for a person (prompts, command output, warnings, errors, the TUI, `--help`, the proxy's 403 bodies) also follows `.claude/rules/interface-text.md`, which loads on the sources that word it (#2542).
`TranscriptGate` holds the transcripts of the first run, of `isx init` outside it and of `isx account add` to its mechanical rules: the frame's width, each flow's vocabulary, a step number shown once, and a negated noun only in a listed label.

The `gemini-cli` tool installs and configures Google Gemini CLI through `GeminiSetup`.
Its optional `model` parameter leaves the upstream default unpinned, and a user policy auto-approves tools within isx isolation.
The policy applies to direct launches as well as the action, excludes plan mode, and allows higher-priority user overrides.
Each build writes the resolved template environment instructions to `~/.gemini/extensions/isx/GEMINI.md` when Gemini is installed, the context file of an `isx` extension, so the user's `~/.gemini/GEMINI.md` stays theirs (#1784).
With `pi` they go to `/AGENTS.md`, which Pi reads from every working directory, so the user's `~/.pi/agent/AGENTS.md` stays theirs.
They are stored once in `/etc/isx/agent-instructions.md`; Claude's `/etc/claude-code/CLAUDE.md` (only with the `claude` tool) and Pi's `/AGENTS.md` are hardlinks to it, a location in the home is a copy (`ToolSetup.environmentContextPath`, `AgentInstructions`).
`opencode` names the same `/AGENTS.md` in the `instructions` of the `~/.config/opencode/opencode.json` it writes, and reads Claude's proof from its own `OPENCODE_ANTHROPIC_API_KEY`, so Claude Code's auth is left alone (`OpencodeSetup`, #2211).
Codex gets them rendered as `additional_developer_instructions` in `/etc/codex/requirements.toml` (`ToolSetup.renderEnvironmentContext`), never `~/.codex/AGENTS.md`.
Gemini API keys stay in host-side `gemini` accounts; the guest's `GEMINI_API_KEY` carries that namespace's proof, verified before the proxy injects `x-goog-api-key` at `generativelanguage.googleapis.com`.
Google OAuth is outside this integration; see `.claude/rules/tools-env.md`.
The `antigravity` tool (`AntigravitySetup`, #2366) runs Google's `agy` on the same `gemini` account and placeholder, in the mode the build's account gives: an API key account is its Gemini API key mode (`X-Goog-Api-Key` to `generativelanguage.googleapis.com` like Gemini CLI); a `type: google` account is its Google sign-in, whose session stays on the host (#2443).
That sign-in happens in the instance: agy exchanges the pasted code with its own client id and secret, `GoogleAuthRoute` relays the exchange for an instance on a Google account and keeps Google's answer in `~/.config/incus-spawn/gemini/<account>/session.json` (`GoogleSessionStore`, on `SessionStore`, shared with ChatGPT's), and the guest's token file holds look-alikes carrying the instance's `gemini` proof (`ya29.isx_<digest>`, `1//isx_<digest>`, `GooglePlaceholders`), which `/etc/profile.d/isx-zz-antigravity.sh` derives from `GEMINI_API_KEY` at each login.
The route serves them at `oauth2.googleapis.com`, `www.googleapis.com` (userinfo) and the two Code Assist hosts (`/v1internal...` only), refreshing through the guest's own request with the real refresh token swapped in, and isx holds no Google client credential (design/proxy.md "Antigravity CLI's Google sign-in stays on the host").
Any other Google sign-in from an instance on a Google account is refused at each token host it intercepts, `sts.googleapis.com` included (#2715).
The mode is a baked identity re-derived on a move, declared by `GeminiSetup`, the namespace's owner, since agy declares no proxy entry and account selection would never ask it.
A proven key request on any sign-in account, Google or ChatGPT, is answered with a 403 that says why and is never sent, while some account of that namespace holds a key, since the proxy intercepts the key domain only then (design/proxy.md "A key request on a sign-in account is answered, never sent").
A re-derive returns what a person must restart inside (`ToolSetup.rebakeForAccount`, `InstanceLifecycle.AccountChange.restarts`), so `isx account set` names a running agy rather than promising nothing restarts.
Its ADC mode would keep a credential in the guest and is not configured; its pinned binary's self-updater is off (`AGY_CLI_DISABLE_AUTO_UPDATE`).
Its instructions are an always-on rule, `~/.gemini/config/rules/isx.md`, whose front matter comes before the heading `AgentInstructions` reads.
Pi's `google` provider spends the same `gemini` account, and its `google-vertex` provider (isx also takes `vertex`) the Claude Vertex AI account (#1114).
Its `GOOGLE_CLOUD_API_KEY` carries the claude proof to `aiplatform.googleapis.com`, a built-in intercepted domain.
There the proxy serves only Gemini model calls in Vertex's express form (`GeminiOnVertex`), moved into the account's project and region and signed with the host's gcloud token.
Their body is held and sent only when it holds nothing but the fields Pi sends (`GeminiBodyCheck`, #1925).
A top-level field outside Pi's five, a tool field other than `functionDeclarations` or a part's `fileData` is a 403, and nothing is sent upstream.
A proven call already in Vertex's form at `api.anthropic.com` is likewise served only as a Claude model call, moved into the account's own project and region (`ClaudeOnVertex`, #1921), else a 403.
A proven call to be translated is signed only as `POST /v1/messages` or `/v1/messages/count_tokens` with a JSON object for its body, else a 403, so the guest's own path never is.

**Editors get a JSON Schema for each YAML file people edit** (`site/schema/{template,tool,config,mcp}.json`, published at `isx.run/schema/`).
The skeleton `isx templates new` writes names the template one in a `yaml-language-server` modeline, and so does every built-in template and tool on its first line.
`EditorSchemasTest` fails when a schema lacks a key that `ImageDef`, `ToolDef`, `McpConfig` or `SpawnConfig` binds, or one that a closed section of `config.yaml` or `mcp.yaml` accepts (`MavenRepositories.KEYS` and the like).
It also fails when a key has no description or a value set drifts from the code's (design/templates.md "A schema for editors").

## Build and Test Commands

```shell
mvn package                    # Build both modules (CLI: cli/target/, proxy: proxy/target/)
mvn test                       # Unit tests only (no Incus required)
mvn verify -DskipITs=false     # Unit + integration tests (requires running Incus)
mvn test -Dtest=ToolDefTest    # Run a single test class
mvn test -Dtest=ToolDefTest#testAllFields  # Run a single test method

mvn package -Dnative -DskipTests           # GraalVM native binaries (isx + isx-proxy)

./install.sh                   # Build and install JVM version to ~/.local/bin/isx
./install.sh --native          # Build and install native binaries
```

The JVM install runs straight from this checkout: its launchers `java -jar` `cli/target/quarkus-app/quarkus-run.jar` and `proxy/target/quarkus-app/quarkus-run.jar`, so rebuilding or `mvn clean` here changes or breaks the installed `isx` and a running proxy.
Install from the main checkout, never from a worktree you will delete; `--native` copies the binaries instead.

To check a change against a real Incus on a disposable Linux host, `scripts/local-incus.sh` sets one up the way CI's `isx-integration-tests-native` job does, and the `validate-on-real-incus` skill (`.claude/skills/`) covers what to exercise and inspect.

Git preparation tests require `git daemon` (`git-daemon` on Fedora) and serve disposable loopback remotes.
The directory push tests (`TarStreamTest`, `DirectoryPushTest`) read their archive back with the host's `tar`: `tpl-isx-base` installs it, and any other box needs `sudo dnf install tar` before `mvn test`.
Tests that run `git credential` or log in over HTTPS configure Git with `HermeticGit` (common test-jar), so no developer credential helper, such as macOS's osxkeychain, receives a test proof (#1505).

## Tech Stack

- **Java 25**, **Quarkus 4.x** with aesh for CLI commands (the proxy runs on Vert.x 5 and Netty 4.2; see [docs/dev/QUARKUS-4.md](docs/dev/QUARKUS-4.md))
- **Tamboui** for the interactive TUI (terminal UI framework)
- **jjq** (`io.hyperfoil.tools:jjq-*`) for YAML and JSON: definitions and `config.yaml` bind through generated `@JqMapped` mappings (`Jjq`), and JSON is read with `JqValues.parseStrict` when isx or Incus wrote it, and with `Jjq.parseForeign` (a lone surrogate escape reads as U+FFFD, nothing else is let through) when another program did
- **No CDI in the CLI**: `IncusSpawn.main` runs without a CDI container, and the Java tools are a plain list (`ToolDefLoader.CDI_TOOLS`), so an `@Inject` in `cli` or `common` is never honoured

## Module Structure

Three Maven modules under a parent POM:

- **`common`** (`incus-spawn-common`): shared code -- Incus client, proxy config, image/tool definitions, configuration loading.
  Not a Quarkus app; uses the Jandex Maven plugin to produce a `META-INF/jandex.idx` so Quarkus indexes its classes from dependent modules, including the `@RegisterForReflection` on `SpawnConfig.ClaudeAccountType`: without the index the native image binds every Claude account `type:` to null while every JVM test passes.
  Its test classes are also published as a test-jar, which `cli` and `proxy` depend on in test scope, so `cli` tests drive commands against `FakeIncusDaemon` and `proxy` tests run Git through `HermeticGit`.
- **`cli`** (`incus-spawn`): the main CLI/TUI binary (`isx`).
  Depends on common.
  Native image: serial GC, `-Os` (size-optimized), `-H:-AllowVMInternalThreads`, on x86_64 `-march=haswell` and on aarch64 `-march=armv8.1-a+aes` (arch-gated in `cli/pom.xml`, same as the proxy).
  Release builds take a PGO profile and are then `-O3` (see "PGO" below).
  It downloads tool tarballs and VM images over HTTPS.
  On x86_64 the default `x86-64-v3` omits AES/CLMUL: 79 MB/s vs ~3100 MB/s for AES-256-GCM, with byte-identical binary size and ~11% faster startup, so it costs nothing here (x86_64 measurements; the CLI was not measured on aarch64).
- **`proxy`** (`incus-spawn-proxy`): the standalone MITM proxy binary (`isx-proxy`).
  Depends on common.
  Native image: G1 GC on Linux and serial GC on macOS (measured: G1 buys nothing on Apple Silicon, see `docs/dev/PERFORMANCE-NOTES.md`), `-O3` (throughput-optimized), on x86_64 `-march=haswell`, on aarch64 `-march=armv8.1-a+aes`.
  Without a profile `-O3` uses ML-inferred profiles; release builds take a real one (see "PGO" below).
  On Linux it runs on Netty's native epoll transport (`proxy/pom.xml` profiles add epoll per arch and set `quarkus.vertx.native-transport=if-available`, #475), falling back to NIO when the library cannot load; on macOS it stays on NIO, since kqueue measured only about 1% faster there and needs JNI metadata that could break startup (#2215); on epoll, socket errors arrive as Netty's `NativeIoException` (`.claude/rules/proxy.md`).
  The `-march` value is set by arch-gated Maven profiles in `proxy/pom.xml` (one per arch: an x86 `-march` fails an aarch64 build and vice versa).
  x86_64: GraalVM's default `-march=x86-64-v3` omits AES and CLMUL, so the image cannot use AES-NI/GHASH intrinsics and TLS falls back to software AES -- measured 73 MB/s vs 960 MB/s serving a cached Maven artifact (~13x).
  `haswell` costs no hardware support: AES-NI predates the v3 baseline by three years.
  `skylake` (+ADX) measures indistinguishably, so its narrowing is not worth taking.
  Do not "upgrade" this to `x86-64-v4`: the numbered levels never include AES, so v4 measures identically to v3 while dropping non-AVX-512 hardware.
  aarch64, measured separately: GraalVM's default `armv8.1-a` has no AES/PMULL either (proxy, cached Maven artifact on Apple Silicon: 74 vs 627 MB/s, #1144).
  `+aes` enables AES and PMULL, and GraalVM has no runtime CPU dispatch on aarch64, so it is a build-time choice.
  It drops no hardware the default ran on in practice: ARMv8.0 cores (Raspberry Pi 3/4) already fail `armv8.1-a`'s LSE check.

**`launcher/` is a Swift package, outside the Maven build** (#2031, design/macos-and-vms.md "The launcher's relay").
It holds the relay between a host Unix socket and a guest vsock port (`IsxRelay`), `isx-vsock-bridge`, that relay in front of `AF_VSOCK` on Linux, and `isx-vm`, the launcher that runs the VM on macOS in place of vfkit.
The relay ends a connection as soon as either side ends and closes both sides, which vfkit's did not, and it gives up half-close, so no tunnel client may send one.
`swift test --package-path launcher` runs its tests (Swift 6); CI runs them on Linux and macOS and bridges the appliance's vsock ports with the bridge in `integration-tests`.
`isx-vm` starts the VM on Virtualization.framework with that relay, on arguments of its own (`VmManager.launcherCommand`, `VmSpec`); each of its settings is a decision of design/macos-and-vms.md "The launcher's machine".
Its control socket (`vm.control.sock`, `VmControl`) answers `state`, `counts` and `stop`, in place of vfkit's REST endpoint and the `lsof` count.
Its relays have at most 192 guest connections open at once, all together, and the next one waits (`GuestRoom`): the framework's own machine process has room for 256 descriptors, and the connection that does not fit stops the machine.
`release.yml`'s macOS build signs it ad hoc with `com.apple.security.virtualization` alone (`launcher/build-isx-vm.sh`) and the release ships it as `isx-vm-macos-aarch64`; the Homebrew formula installs it beside `isx` (`update-homebrew-formula.sh`), `install.sh` builds it on a Mac, and isx finds it beside itself.
An `isx-vm` whose `vm.pid` was lost is still recognised as running by its disk argument, so isx never starts a second one on its disks (`VmManager.adoptHypervisorOnDisks`).
`bench/vm-launcher-compare.sh` compares the Mac's VM under an isx that runs vfkit and one that runs `isx-vm`.

**PGO**: release binaries are built with profiles collected in the same release run (#1637, design/native-image.md "Profile-guided optimization").
`release.yml`'s `profiles` job builds both binaries instrumented (`-Dnative.pgo.instrument`), runs `bench/pgo-collect.sh` against a real Incus, and merges each binary's dumps into one profile (`scripts/pgo-merge.sh`).
The build jobs apply them with `-Dnative.pgo=<dir>`, and `.github/scripts/check-pgo-quality.sh` fails a build whose binaries did not both take their profile above a floor.
Intel Macs are not shipped since Quarkus 4 (#1693): it needs GraalVM 25.0.4, and Oracle GraalVM has no macOS x64 build after 25.0.1 (design/native-image.md "Intel Macs are not shipped", `IntelMacNotShippedTest`).
The arguments join the one list through the `native.pgo.args` placeholder; without `-Dnative.pgo` a build is unprofiled, so Community Edition still builds.
A change to build flags, the GraalVM version or the collection flows is verified with a `workflow_dispatch` run of `release.yml` before merging; that run publishes nothing.

Both `cli` and `proxy` are independent Quarkus applications that produce separate native binaries.
The CLI has no Vert.x dependency, so it **cannot** run the proxy in-process.
Every install channel must ship both binaries, and on macOS `isx-vm` beside them (a JBang user on a Mac downloads it from the release).
`isx proxy start` exits `EXIT_CONFIG` (78) with install instructions when `isx-proxy` is missing -- before touching the service, since restarting a service whose binary is absent cannot help.
On macOS that exit code is not enough (launchd has no `RestartPreventExitStatus`), so `haltUnusableMacOsService()` boots the job out and removes the plist unless the proxy is still answering.
The unit and macOS plist exec `isx-proxy` directly; for units written by older builds, which exec `isx proxy start`, `ProxyService.isSupervisedInvocation()` matches systemd's `INVOCATION_ID` against the proxy unit's own so the command never manages the service it is itself running under.
Both exist because a unit exec'ing `isx proxy start` restarts itself forever (issue #701).
JBang installs each alias separately, so `jbang-catalog.json` publishes `isx` **and** `isx-proxy`; `JbangCatalogTest` fails if an alias names an asset `gh release create` does not upload.
`release.yml` publishes a `SHA256SUMS` over the one list of assets it uploads, each binary's sum the one its build job recorded (`.github/scripts/release-sha256sums.sh`), and `get-isx.sh` installs nothing unless every download matches it (#2080, `GetIsxScriptTest`, design/native-image.md "The install script verifies its downloads").

**Credential accounts are per config namespace, not per tool.**
A namespace (`claude`, `github`, ... -- whatever a tool declares as `config-namespace`) holds `accounts:` and `default:`.
Which account an instance uses is decided in three layers, lowest first: that `default`, the template's `accounts:` map (merged per key down the chain), then `isx branch --account <ns>=<account>` / `isx account set`, stamped as `user.incus-spawn.account.<ns>`.
The generic seam is `ProxyDef.accountConfigSegments()` + `ToolProxyResolver`, so adding accounts to a new credential needs **no new mechanism** -- only config and init UX.
Selection is always `<ns>=<account>`; never accept a bare account name, which would silently fan out across namespaces added later.
Resolution **fails closed**: a pin to a missing account errors rather than serving the default.
Every namespace, Claude included, follows one model (#773): a flat, pre-accounts credential *presents as the account `default`*, and writes always produce the accounts layout.
What differs between namespaces is declared as an `AccountShape` (`ToolSetup.accountShape()`), never branched on by name.
The proxy holds no configuration of its own (#935): what it routes and injects is derived from host config and these stamps, so a restart or reload rebuilds it, and a new per-instance capability is a no-inherit stamp `isx` writes, never proxy memory (design/proxy.md "The proxy holds no configuration of its own").
The proxy identifies the caller by source address (static IP + `security.ipv4_filtering`, which is load-bearing, not optional hardening).
A per-start secret (`InstanceSecret`, #934) adds a second check for host-side services: `InstanceRegistry.identify()` wants address *and* secret.
On macOS, behind the same gate as a proof, a non-host caller at an unknown address is the running instance whose secret it presents (#1583).
Its consumers are `isx mcp` for a coordinator in an instance and the host routes of `config.yaml` (`host-routes:`, #936), which forward a name to a loopback controller with the caller's identity stamped by the proxy and a per-route secret the controller checks, which no guest ever holds (`HostRouteSecret`, design/proxy.md "Host routes").
Only its hash is recorded on the host, and every isx start rotates it, for one PATCH on a stopped start and none on a branch (`InstanceLifecycle.startForUse`).
Rotating and delivering it are serialized per instance across isx processes by a `HostLock` (`InstanceLifecycle.secretLock`, #1065), and one that waited re-checks rather than rotating again.
A container start, a branch's included, then records its boot (`last_used_at`, read once the guest answers; a start hands that read on to the CA check, and a branch records it beside its shell, #3750), so `ensureReady` replaces a secret lost to a reboot isx did not do at no cost on the shell path.
A VM's agent probe asks the guest instead (#1024).
`isx mcp` does the same before it runs anything in a running box (`McpSession.requireRunning`, `InstanceBackend.giveSecretIfMissing`), and so does a plain `ssh <name>` (`isx ssh-proxy` without `--start`), so a box Incus restored after a host reboot gets its proofs back (#1975); both go through `InstanceLifecycle.giveSecretIfMissing`.
Each start fills credential placeholders with stable per-instance namespace proofs (`CredentialProof`, `ProofToken`).
A protected host key and a public random generation derive the credential seed; ordinary starts keep it, while branches and `isx account reset-proofs` replace it.
The seed is separate from the rotating MCP secret and is delivered to `/run/isx/credential-secret`.
Which variables carry them is declared on the tool's `proxy:` entry (`placeholders:`).
Missing declarations warn on proxy configuration load and during tool validation, since they block injection for that namespace's entries.
Single-tool validation checks its own namespace; the proxy checks borrowed namespaces against all loaded tools.
The proxy checks address and namespace proof before account resolution, HTTP or WebSocket injection, Vertex translation or `inherit` substitution (#1107).
Missing or incorrect proofs preserve the incoming authentication and destination; unknown addresses get no defaults.
On macOS, where the VM NATs every container to its own address, a non-host caller at an unknown address is the instance its proofs name (#1582); Linux keeps the address check.
Verifier hashes change on creation, explicit reset or declaration changes; credentialed builds receive and revoke their own temporary proofs.
Project create and update also use temporary proofs, preserving inherited account pins, baked-identity checks and untrusted host-route lineage, with cleanup on success or failure.
`isx update-all` grants a template the same temporary proofs for its own accounts and revokes them however the update ends (#1743); host routes never trust a template itself as a caller.
Both updates run in a copy under the build's temporary name, swapped in only when every step succeeded and the template is still the one copied (`TemplateUpdate`, #1760).
A build, project create or update of one template refuses while another holds `TemplateLock.building`, since they share that name.
Reset invalidates old prefetched generations before its metadata write, and guest proof delivery holds the same lock through its boot stamp.
Normal starts derive the seed once; TUI restarts reuse the listing without another pre-restart metadata read.
Every copy clears inherited proof state, and a symlinked config directory is accepted after checking its resolved target.
Unrecognized proofs wait asynchronously for a bounded shared registry refresh; reset waits for host-only acknowledgement before reporting revocation complete.
Existing instances refresh verifier delivery on their next isx shell or start; old API-key Claude images may require rebuilding.
They are written beside the secret in `/run/isx` by the same exec, and the raw secret never enters the environment.
Plain Git presents the GitHub proof through the URL-scoped system helper `GitHubGitCredential` (#1420), installed during proof delivery and GitHub tool setup.
The helper reads the current proof file per request, including outside login shells and after resets; it never persists a token.
`isx doctor` inside an instance checks the exported ones against the secret file (`DoctorCommand.instanceCredentialFindings`, #1109); the proofs file's format is read back only by `ProofToken.delivered`, beside `profile`, so the two change together.
A placeholder token in the guest is read when the tool runs, never fixed by a build (#1108): where a tool reads a file instead of its variable, a login script in `/etc/profile.d/isx-zz-*` rewrites the file from the variable.
An isx running inside an instance shares that instance's grant for a namespace only when its account there is the reserved `inherit` (#1110): its proxy swaps the instance's proofs for the parent's, derived from `/run/isx/credential-secret` (`InheritedProof`).
An `openai` account may be `type: chatgpt` (#1332, experimental): the ChatGPT session stays on the host, and `ChatGptRoute` serves an explicit allowlist of Codex operations.
It is chosen only past a notice of what it is, whose `(y/N)` Enter and end of input decline, after the API key in the menu (`CredentialSetup.confirmChatGpt`, #2651).
It is signed in by the browser flow Codex's own login uses (the device-code flow beside it, for a host whose browser is elsewhere) and delivered as proof-bearing look-alikes on every start.
See `.claude/rules/proxy.md`, design/proxy.md and design/accounts.md.

**A Git identity no account supplies** (#2410): `git-identity:` in `config.yaml` (`GitIdentity`) names the author agents commit as when no GitHub account gives one.
isx writes it only after a person's yes: init's question, where Enter is No, or `--git-identity-from-host` (`AgentGitIdentityStep`).
A build writes it to the guest's `/etc/gitconfig`, marked as isx's, which gh's `~/.gitconfig` overrides, so the account-identity stamps and reconcile never see it (`AgentGitIdentity`, design/accounts.md "A Git identity no account supplies").

**The event log** (#2241): the proxy appends one JSON line per ended model call, push and pull request opened to `~/.local/state/incus-spawn/events/events.jsonl` (`EventLog`), holding no content and never read back to decide routing; the file rolls at 16 MiB keeping four (design/proxy.md "The event log").
A `kind: instance` line precedes an incarnation's first logged call with its template, purpose and `isx mcp` session (#2427), written by the proxy from the registry's listing; its text is the instance's stamps, so untrusted, and a later line for the same incarnation replaces it (`EventLogReader.Log.described`).
`EventLogReader` (`common`) reads it back by incarnation, only on demand: for `isx overview` and for the TUI's Work tab and `o`, never for `isx list` (design/terminal.md "The overview of what each instance did").
The TUI keeps its read for the session and parses only what the current file gained (`EventLogReader.Incremental`), and shows each row as its guest answers, keeping the last read's values until they are read again (#2625).
The same reads run a read-only script in each running guest for what its clones hold (`WorkState`, `unknown` whenever the read is not exact) and ask GitHub whether each pull request was merged, with the instance's own GitHub account or not at all (`PullRequestStates`).
The same exec reads the newest sessions' first ask and closing message of Claude Code, Codex, Pi, Antigravity CLI, Gemini CLI, Copilot, opencode and Bob (`GuestRead`, one `AgentSessions.GuestReader` each, #2363), scrubbed and bounded, for `isx overview`'s DONE column and the Work tab's preview; `untouched` only when nothing says otherwise (`AgentSessions.Summary`).
Sessions in a layout no reader knows are only found, and their agent named as not read (`UnreadSessions`, #2290): Gemini CLI's chats saved whole as `.json`, a file directly in Copilot's `session-state`, and an Antigravity CLI conversation with no transcript (#2478).
Several sessions are merged by one model call on the instance's own Claude account, never another, and cached on the host against a fingerprint of what the model is given (`SessionMerge`); the TUI asks only for the instance its preview shows, one call at a time (`Tui.mergePreviewed`).
`isx mcp` appends a `kind: task` line to the same file when a task's run starts and when it first sees the run end (`TaskRunLog`, through `EventLogAppender`, since the proxy's health server never takes a write), with the `activity` tag `delegate` or `send_message` gave that run alone (#2428).
`EventLogReader.Log.runs` books each model call to the run enclosing it in time (`TaskRuns`): an agent's before a command's, two of a rank `shared`, none the instance's alone, a folded day's sum crossing a run's edge `folded` (design/mcp.md "Task runs in the event log, with an activity").

**Exposed host ports** (#2117): `exposed-host-ports:` in `config.yaml` lists loopback ports of the host that every instance with network reaches at `host.isx.internal:<port>`, relayed raw by the proxy (`HostPortRelay`) on the address it already listens on.
Off by default and host-config only; there is no caller identity, since on macOS the relay cannot tell containers apart, but a source outside the bridge's subnet (macOS: not the VM's address) is refused (`RelayCallers`), and isx's own ports are refused, so the proxy-only ACL never admits one.
The name is in bridge DNS only while a port is listed and is never intercepted (design/proxy.md "Exposed host ports").

**Cached Maven repositories** (#2312): the proxy caches the built-in four (`CachedRepository.BUILT_IN`: Central's two names, the Plugin Portal, Gradle distributions) and those `maven-repositories:` in `config.yaml` declares (`MavenRepositories`), one shape for both.
Well-known public repositories are cached as if declared, unless an entry names their host (`MavenRepositories.WELL_KNOWN`, #3152).
Each says what the proxy cannot find out: its URL prefix, `public` or `private` with the credential namespace isx injects there, `checksum-header`, `etag-sha1` (Nexus 3) or `sidecar` confirmation, whether it replaces releases, and its own tiers (0 by default).
An unsound or clashing entry is dropped with a warning, never failing config.yaml; one that replaces releases, or is private, is confirmed before every serve and never served offline.
A private one is cached per injected credential and reached only through a proven request, every hit confirmed with that credential (design/proxy.md "Private repositories").
`maven-mirrors:` in `config.yaml` (`MavenMirrors`, #2304) names a mirror of a cached public Maven repository that does not replace releases: a miss asks it first (its `.sha1`, then the artifact, with no header of the client's) and the repository when it does not serve it, within half of the client's time, and its copy is committed unconfirmed so the repository confirms it at its first hit (design/proxy.md "A mirror for a repository").
Never ask the mirror after the repository answered for the artifact, or a withdrawn release comes straight back.

**Host trust** (#1437): isx's own HTTPS, CLI and proxy upstream alike, trusts the host's system CA bundle through `SystemTrust`.
On macOS it adds what an administrator trusts for SSL in the Keychain's admin domain and drops what one denied, from every source, refusing a chain that holds it (`MacKeychainTrust`, #1467; `DeniedChainTrustManager`, #1552); the user's own domain counts for its denies alone.
See design/proxy.md "Host trust on macOS: the admin domain only".

**Host CA propagation** is opt-in via `host-ca: { propagate: true }` in `config.yaml`: the host's own CAs and its p11-kit blocklist reach every instance beside the isx CA, and one stamped, locked reconcile keeps each instance in step.
What a contributor must keep is in `.claude/rules/proxy.md`; how and why is design/proxy.md "Host CA propagation".

**`isx init` prompts read from `Prompts`, never a `Console`.**
`java.io.Console` is final, so code taking one cannot be driven by a test, and CI's `isx init </dev/null` skips every credential prompt (#772).
Each credential step has a thin entry that gets `InitCommand.prompts()` (`Prompts.terminal()`: never a console whose stdin is piped, #2075) and a package-private `(SpawnConfig, Prompts)` overload holding the logic; network and host calls (token verification, `gh`, the browser, env vars) are overridable methods on `CredentialSetup`.
Flow tests drive them with `ScriptedPrompts` under `@ExtendWith(IsolatedHome.class)` and assert on the `config.yaml` written to disk.
Secrets go through `askSecret()` and are shown only via `maskSecret()`, which never reveals more than a third of one.
The question is shown by the same `Prompts` (`ask`, `say`; `BaseCommand.askYesNo` for yes or no), at the step indent, so `ScriptedPrompts.conversation()` sees what a flow asks; what it reports between questions goes through `BuildOutput` (#1703).
A new prompt follows the same shape and gets a flow test.
See `.claude/rules/commands.md` and design/testing.md "Testing".

**Never print straight to stdout/stderr: all output goes through one seam (#1703).**
While the TUI renders it owns the terminal, so a raw `System.out`/`System.err` line is drawn over and lost, and scrambles the screen.
`BuildOutput`'s static methods hand every message to the bound `Output` (`common/util`), a `TerminalOutput` unless the owner of the terminal bound another (the TUI, `PreTuiOutput`, `isx mcp`, the proxy).
Say what kind a message is: a `step`, a `warn` with its advice as details (never a `Warning:`-prefixed line), why a command failed as an `error`, a query's answer on `BuildOutput.results()`.
Indent with `group`, never with leading spaces.
Under a header, work done is a live step, work skipped a `note`, the answer a `step`, and `success` closes the block; labels are bare (`"Launching x"`, never `"Launching x..."`), which `StepLabelGateTest` holds (#1791).
Shared code the TUI runs while it draws (`lifecycle/`, `incus/`) takes an `Output` from its caller, never a `Consumer<String>`; code with no caller to ask, such as a definition loader, reports through `Warnings.warn()`.
On the build path a line inside a section goes through that section's `Output.Group`, and a tool setup writes its own lines through the Tools group it is handed (`SectionOutputGateTest`, `BuildTranscriptsTest`, #1935).
`RawOutputGateTest` (`cli`) enforces it: only its gate classes (`EXEMPT` and the build-time `graal/*Feature` classes) touch the raw streams, the console or `printStackTrace()`, and no print literal is indented by hand.
It counts a logger, `Thread.dumpStack()` and reflection on `System` as raw stream use, and lets only named files hand a child process the terminal or open `/dev/tty`.
Code that hands the terminal over or draws on it whole takes the streams from `TerminalStreams`, and only the files the test names may.
Tests assert on `RecordingOutput`'s typed events (common test-jar), never on a swapped stream; `StreamSwapGateTest` names the few that may swap, each with why.
Text built at run time reaches the seam as `TerminalText` (#3163), which `TerminalTextGateTest` enforces in all of cli and common.
The bindings and every kind of message are in `.claude/rules/terminal-output.md`; the rationale is design/terminal.md "One output seam".

**Output a script reads is a contract.**
`--format=plain|json` (on `isx list` and every other query command, and `isx branch`) goes through `OutputFormat` (`common/util`): one ordered map per record feeds both formats.
Every format, `table` included, is printed to `BuildOutput.results()`, the bound output's stream for a command's answer: stdout on a terminal, nothing while the TUI draws.
Fields are added, never renamed, removed or reordered.
Stdout holds only results, never colour, glyphs, progress or prose.
No value writes a control character raw (`plain` spaces them through `OutputFormat.oneLine`, `json` escapes them, #1118).
`table` is for people and may change.
It is laid out with `Report` (`common/util`), like every report, never with a padded format string (`ReportTableGateTest`, design/terminal.md "Reports").
`isx list` from the CLI loads no definitions, and design/terminal.md "Output for scripts" says what it asks Incus for.
Commands that act need only clean stdout: `BuildOutput.ansi()` is the one gate for colour and hyperlinks (nothing off an ANSI terminal or under `NO_COLOR`; it follows stdout, not stderr), and its warnings and notes go to stderr.
A status report goes to stdout in every state, its exit code saying which (#1037).
See `.claude/rules/commands.md` and design/terminal.md "Output for scripts".

**A cache that confirms every serve** (#2518): `confirmed-cache:` in `config.yaml` (`ConfirmedCache`) lists HTTPS domains, exact or `*.` wildcards, whose downloads the proxy keeps on the host (`ConfirmedCacheHandler`, `ConfirmedCacheStore`).
Each GET goes upstream as the client sent it plus `If-None-Match` for the stored `ETag` (keyed by host, path and the query less its signing parameters), and only a `304` serves the copy, whole or one range.
Anything else is relayed, a whole `200` with a strong `ETag` replacing the copy, and nothing is served while upstream cannot be asked.
Off by default and host config only, since every instance's traffic to a listed domain is intercepted; the first use is GitHub Actions caches on Azure blob storage (design/proxy.md "A cache that confirms every serve").

**Container image manifests are cached, and every hit is confirmed with the caller's own token** (#2306).
The proxy stores manifests by digest and serves a copy only after a `HEAD` with the client's own headers answers 200, which Docker Hub does not count as a pull.
Without that answer it serves only a digest an anonymous check found public in that repository (design/proxy.md "Container image manifests").

**YAML tool downloads:** `ToolDef` download entries may set `extract`, `destination_file`, or both.
Downloads are cached on the host, then either extracted into the target, copied to the exact destination path, or processed both ways.
VM builds use mount-and-copy rather than slow incus-agent file pushes over vsock.
A tool that fetches a pinned file declares it in `ToolSetup.pinnedDownloads`, so `BuildDownloads.plan` lists it and `BackgroundDownloads` can fetch it ahead of the build, silently (#2411, design/host-resources.md "A build's downloads can start ahead of it").

**A tool's auth domains may come from `config.yaml`** (#1419): a `${configKey}` in `domains:` resolves like a credential field, a comma separated value naming several domains when the entry is the reference alone.
Every consumer, the proof check included, reads the resolved names, and a name that is not a plain host name (an IP address included), that isx or another tool already serves or configured first, a wildcard (even one the definition writes) or a `secret: true` value is dropped with a warning (design/proxy.md "A tool's domains can come from config.yaml").
A tool that gives each server its own key declares a `proxy.configuration` list with `for-each:` fields (`ToolDef.ListField`), a map from label to fields in `config.yaml`, and an auth or `mcp:` entry with `for-each:` repeats per item, reading `${<list>.label}` and `${<list>.<field>}`.
Each item's entry carries only its own values, a host another item took is dropped, and the build registers a repeated MCP server only for an item the proxy serves (`ToolProxyResolver.servedItems`), so a key and a proof reach only that item's host (design/proxy.md "One entry per server: `for-each` lists").

**Tools declare MCP servers once, and every agent in the image gets them (#2206).**
A tool's `mcp:` entries are a stdio `command` or an HTTPS `url`, with nothing specific to one agent; an agent takes them by implementing `ToolSetup.mcpClient()` (`McpClients`: Claude Code, Codex, Pi, opencode, and Gemini CLI, Antigravity CLI, Copilot and Bob by a merge into their JSON config; Antigravity CLI takes a bearer-token server as a stdio bridge, `McpStdioBridge`, that reads the variable as agy started it).
`McpServerRegistration` registers the whole chain's servers with every such agent once per build, after every tool and every layer's clones, so tool order and the layer that installed an agent decide nothing; a new tool declares its server there rather than calling an agent's CLI from `run_as_user`, which only the Claude-only `headroom` and `idea-backend`'s loopback server still do.
A credential reaches a server only as `bearer-token-env`, a variable each agent reads when it connects, and the loader requires it to be one of the tool's own `proxy.placeholders`, sent to one of its `proxy.auth` domains, or for a `for-each` server, to the host a `for-each` auth entry over the same list serves.
`${isx_repo_paths}` names the template's clones (design/mcp.md "Tools declare MCP servers for every agent", `.claude/rules/tools-env.md`).

Bob Shell's turn limit and compaction threshold go under `session` in its user settings (design/templates.md "Bob Shell session settings").
Parameter resolution rejects negative turn limits and legacy `checkpointing` with migration guidance.

**Tools declare the memory they need (#2355).**
A tool's `resources.memory` gives `resident` and `peak`, a size or a parameter's size plus one, from a measurement in `docs/dev/PERFORMANCE-NOTES.md`.
The build stamps the chain's sum of `resident` plus the largest `peak` as `Metadata.MEMORY_NEED`; a branch reads it from the source it already read, so it adds no request.
A trusted VM's default RAM is raised to it, up to 60% of the host, and a branch or VM build given less is warned with the `--memory` to pass (design/templates.md "Tools declare the memory they need").

**Secrets are declared, not listed.**
`SecretRegistry` (`common/config/`) answers "where do secrets live in `config.yaml`" by collecting every tool's `ToolDef.ConfigEntry` that sets `secret: true` with a `config-path`.
So a new credential becomes known to every secret-aware consumer by being declared on the tool (`ToolSetup.proxy()` or tool YAML), never by editing a list.
A declared leaf also holds anywhere under its namespace, which is what covers `claude.accounts.<name>.apiKey`.
`SecretRedactor` owns the other half -- what a credential *looks like*: the whole-word key-name backstop for undeclared keys (`SpawnConfig.getExtras()`, a typed namespace's and its accounts'), the token-shape patterns, and the `<isx:redacted:<path>>` marker.
`isx doctor --bundle` (`SupportBundle`) is the first consumer: the config is redacted structurally, every other file is scrubbed, and `SupportBundle.add()` is the only way into the archive so a new collector cannot leak by forgetting.
`isx doctor --explain` (`DoctorExplain`, #1677) sends the same scrubbed files to the AI Help account, after the cached documentation blocks, so nothing reaches the model that could not reach an issue.
See design/doctor.md "Support bundles: redaction by construction" and `.claude/rules/config.md`.

**Project-local definitions are untrusted.**
`.incus-spawn/` is whatever a cloned repository ships, so project-local templates get only what stays inside their project (#765).
Their host-resources and `file://` base images are confined to the project on real paths (`HostResourceSetup.collectEffective()`, re-checked at build, branch and start).
Their local skill sources, a project-local tool's included, are confined the same way at build (`HostResourceSetup.confinedSkillSource`, #2354).
Their `image_url` may only replace an image their own project imported (the `incus-spawn.project` image stamp, which fails closed).
Their repos never get host checkout mounts or host-side clones.
Their builds and updates never mount the shared DNF cache, nor do those of a template their code ran in (design/templates.md "DNF cache sharing").
Their `gui: true` is never a branch default (GUI hands over the host's GPU and its Wayland and audio sockets; `--gui` still can).
Nor is their `type: kvm`, since KVM comes with the host's `/dev/vhost-vsock` (`--kvm` still can, #3859).
For every definition, `DownloadCache.download()` is `http(s)`-only and refuses loopback and link-local hosts on every redirect hop, and no `prime` runs while any host checkout is mounted.
A new capability that reaches host state outside the project needs the same gate.
See design/host-resources.md "Project-local templates are confined to their project" and `.claude/rules/config.md`.

**`isx mcp` gives a local agent a narrow slice of isx.**
It serves MCP over stdio (hand-rolled JSON-RPC in `cli/.../mcp/`: the Quarkus MCP extension cost every isx command ~1.7 ms at startup).
An agent may branch only templates listed in `~/.config/incus-spawn/mcp.yaml` (read per call, refused whole when invalid, never written by the package -- `McpNoWritePathTest`; an `mcp:` section in `config.yaml` is not read, #1331), never project-local ones, always with template defaults via `BranchFlow` -- or fork a stopped instance it holds (`create_instance(from_instance)`, #1013), which is `isx branch --from <instance>` with that instance's lineage re-checked.
Approving is a person's step: `isx init`, or `isx mcp setup` alone, which needs a terminal and names no template (#2077).
It approves whichever client the person uses (#2078); `isx mcp register claude|codex|opencode` registers the server through that client's CLI, and `isx mcp config` prints the stdio entry for any other.
Both give `McpLaunch`'s command, under `sg incus-admin` on Linux when the user is in it and `sg` exists, plain otherwise (#2189).
An `idempotency_key` on `create_instance`, `delegate` and `exec(background)` (#1011) makes repeating a call safe.
It is stamped on the instance by the copy request (`mcp-idempotency-key`) and written to the task's directory, so it lives as long as what it made, with no host ledger.
Instances belong to the host user and are held by one session (`<pid>-<start>`), stamped by the copy request itself and checked on every tool call.
A session ending releases them as orphans, which a later session can `adopt_instance` (tasks included) and which are destroyed only after `orphan-grace-hours` in `mcp.yaml` with nobody in them (#898).
One kept only for a delegate that shows no activity is stopped instead, and destroyed after `dormant-grace-hours` in `mcp.yaml` unless adopted (#1028).
A person sees the same: `isx list` (`mcp_state`, `mcp_purpose`, `mcp_holder`) and the TUI's instance details say which instances a session made, what for, who holds or last held them, and whether they are held, orphaned or kept (`McpStanding`, from the listing alone, #1053).
`exec` has no default time limit (cancel kills the process tree).
Background commands and `delegate` (Claude Code, Codex, Pi, opencode or Antigravity CLI inside the instance) run as systemd units in the guest.
A task a person's agent holds stays `attached` until that agent exits or `reclaim_task` (`isx shell --task --take` for a person) ends it with SIGHUP, never because time passed (#1995).
A client that lists `isx/task_changed` under `capabilities.experimental` is notified of every task state change (`TaskWatcher`, #1014), and only then are tasks polled.
`instance_activity` reads what the proxy counted of an instance's model calls and, by domain, of all its traffic (its host-only, read-only `/activity`, #935; `isx proxy activity` for a person), so a coordinator tells working from stuck without touching the instance.
Every tool declares an `outputSchema` and returns matching `structuredContent` for programs, while the text stays for the model; a refusal carries no `structuredContent`, only a code in `_meta["dev.incusspawn/error"]` (#1010).
Stdout is the protocol: `StdioGuard` redirects `System.out` to stderr and `Headless` disables prompts.
An agent may also run in an instance branched with `--mcp-client` (#915), or from a trusted template that makes coordinators by default (#1812: `coordinator.isx-control-capability`, true by default when `coordinator.control-over` lists templates; `--no-mcp-client` opts out).
Such a coordinator may use only the templates in both `mcp.yaml`'s `templates:` and its template's `coordinator.control-over`, and none when that lists none or is missing (`McpScope`, deny by default).
The proxy serves it `https://mcp.isx.internal/mcp` (`McpBridge`, Streamable HTTP) after checking address, per-start secret and the `mcp-caller` stamp, bridged to a host `isx mcp --caller-instance <name>` whose session is the instance itself.
No copy inherits the stamp and the MCP path refuses it.
Every start registers the server in that instance's Claude Code, Codex, Pi, opencode and Antigravity CLI (Codex and Antigravity CLI through a stdio bridge that reads the secret's file per request and initializes again when the server ended its session, #2476), or removes it from one without the stamp, inside the exec that delivers the secret (`McpClientRegistration`, #1182), so a copy loses it on its first start.
See `.claude/rules/mcp.md` and design/mcp.md "MCP server".
Managed delegation selects `claude`, `codex`, `pi`, `opencode` or `antigravity`, exposes installed agents through `list_templates.delegate_agents`, and persists the selected agent with each task.
See [MCP delegation to Codex workers](docs/dev/MCP-CODEX-DELEGATION.md) for recovery, policy differences, and validation, and [MCP delegation to Pi workers](docs/dev/MCP-PI-DELEGATION.md), [to opencode workers](docs/dev/MCP-OPENCODE-DELEGATION.md) and [to Antigravity CLI workers](docs/dev/MCP-ANTIGRAVITY-DELEGATION.md) for what differs for each.
Every worker runs with full access inside its instance and no turn limit (Claude `bypassPermissions`, Codex `danger-full-access`, Pi every tool, opencode `--auto`, agy `--dangerously-skip-permissions`; `DelegateAgent.permissionMode`, #1857): the instance is the boundary, so no agent is refused for policy.
The `mcp.yaml` keys that once narrowed them still load, have no effect and are named (`McpConfig.RETIRED`).

**External orchestrators drive isx through ordinary commands (#1720).**
`isx branch --owner <name> [--owner-id <id>]` stamps who controls an instance; like `isx mcp`'s stamps these are ownership keys (`Metadata.isOwnershipKey`) that no copy inherits.
`isx branch --format=json` adds the SSH target and `project_root`, while `plain` stays the new name alone for `name=$(...)`.
`isx start` and `isx stop` reuse `isx shell`'s preparation and the marked stop, and `isx ssh-proxy --start` lets an orchestrator's reconnect start a stopped instance; the Host block a plain `ssh` reads never starts one.
`isx exec <name> -- <command>` runs one command in a running instance and passes on its output and exit code (125 when isx itself fails first, a stopped instance included); it never starts or stops one.
`isx destroy --owner <tool>` deletes only for a tool `drivers:` in `config.yaml` lets destroy, and only while the instance still carries that owner; a plain destroy of an owned instance asks.
A person's own note on an instance is `Metadata.PURPOSE` (`isx branch --purpose`, `isx purpose <name> [text]`, #2239): a key apart from `mcp-purpose`, an ownership key no copy inherits, never set by a template, untrusted text shown through `oneLine` (design/mcp.md).
`isx list`'s `OWNER` column folds in `isx mcp`'s standing, and its formats append `owner` and `owner_id`.
An orchestrator with hooks (Orca) needs no isx code: `integrations/orca/isx-orca-recipe` speaks its recipe contract over those commands, with `jq` (`OrcaRecipeScriptTest`, `docs/INTEGRATIONS.md`).
An orchestrator with no hooks (herdr) is served by a tool's host half instead: a built-in `HostIntegration` keyed on the tool being in the instance's build, which registers the instance on its first start and removes it on destroy, never for a project-local or untrusted build (`.claude/rules/tools-env.md`).
herdr's machine targets the instance's `<name>.start.isx` alias, whose Host block runs `isx ssh-proxy --start`, so herdr reconnecting starts a stopped instance while `ssh <name>` still never does (#2038).
Every stop isx makes disables that machine first (`HostIntegration.stoppingAll`), so an open herdr does not start the instance again, and the next start enables it (#2041).
herdr's core, `hc`, which the herdr desktop app runs on, gets the instance too, at its own Host block: hc reconnects by itself and cannot be told to leave a stopped instance alone, so it never starts one (design/mcp.md "Orchestrators with no hooks").
The `rex` tool's host half (`RexIntegration`, #2647) adds the instance to the host's Rex hosts at `ssh://<name>`, its own Host block, never the start alias: Rex has no way to leave a host alone, so a stopped instance stays stopped.
See `.claude/rules/commands.md` and design/mcp.md "External orchestrators: owners, start, stop and destroy".

**Native image: host paths belong in the run-time-initialized classes.**
Quarkus initializes application classes at image-build time unless they are listed in `--initialize-at-run-time`, and Linux native builds run as **root inside the GraalVM builder container**.
So a field holding an `Environment` path bakes the builder's `/root/...` into the binary (that regression shipped: see design/native-image.md "Build-time initialization must not capture host paths").
Eagerly resolved host state goes in `RuntimeConstants` (`common`) or `RuntimeServices` (`cli`), both on the flag; everywhere else call the `Environment` method instead of storing its result.
The flag is declared once per module, in its `resources-filtered/application.properties`.
Pom profiles add platform arguments through placeholders the list includes and never redefine the list itself (#489).
`macos.min.args` is how every macOS build gets its minimum macOS (design/native-image.md "The minimum macOS is set by the build").
`NativeImageInitializationTest` fails if a list stops deferring a class or registering a guard, or a pom redefines it, and `graal/BakedHostStateFeature` fails the native build if such a path reaches the image heap.

**Java deserialization is not compiled into either binary** (#458).
Both native builds pass `-H:AbortOnMethodReachable=java.io.ObjectInputStream.readObject0`, so a new path fails the build; cut it with a substitution in `graal/`, never by dropping the gate (design/native-image.md "Java deserialization is not compiled in").

**A regular expression is a `static final Pattern`** (#1929).
`Pattern.compile`, and with it every `String.matches`, `replaceAll`, `replaceFirst` and regex `split`, costs a compile per call; a constant compiles once, at build time in the native image.
`PatternConstantGateTest` enforces it; a pattern only known at run time says why with a `// regex at run time:` comment (design/native-image.md "Regular expressions are compiled once").

**A host process starts through `Subprocess`** (#2796).
Its staged builder makes the time limit, the input and the output each a choice, its sealed `Outcome` has an exit code only when the process exited, and it stops the whole tree whenever the process does not exit by itself, through `OwnSession.stop`.
`SubprocessGateTest` fails a `ProcessBuilder` or `Runtime.exec` anywhere else; a file that cannot use it goes in its `EXEMPT` with why (design/host-processes.md).

**A guest command runs through `GuestExec`** (#3193).
Its first stage is `within(limit)` or `unbounded(why)`, with no default, since root in an instance can make any command isx runs there never end.
`GuestExecGateTest` fails a call of `IncusClient`'s older exec entry points anywhere else (design/host-processes.md "Guest commands take a time limit too").

**An HTTP request of isx's own goes through `BoundedHttp`** (#3642).
`HttpRequest.timeout` ends once the headers arrive, so a server silent after them held the command for good.
`BoundedHttpGateTest` fails a `BodyHandler`, a `BodySubscriber` or `sendAsync` anywhere else; a file that cannot use it goes in its `EXEMPT` with why (design/host-processes.md "isx's own HTTP requests limit the wait for the body").

**isx writes and reads its own host files through `HostFile`** (#3114).
Its staged builder makes durability, links, mode and replace-or-create each a choice, and every failure names the file and the command that fixes it.
A read answers empty only when the file is absent, and code that makes again a file others rely on must hold that proof first.
`HostFileGateTest` fails a write through `Files.write*`, `Files.copy`, an output stream or writer, a channel opened to write, `createLink` or `ATOMIC_MOVE` anywhere else.
A file that cannot move yet is in its `EXEMPT` with why (design/host-files.md).
A delete goes through `HostFile.delete(path)`, whose first stage says why the path is isx's: `insideOwnDirectory()`, `under(root)`, `madeHere()` or `because(why, seen)` (#3194).
`HostFileDeleteGateTest` fails a `Files.delete*` or `FileTrees` delete anywhere else, and exempts no file (design/host-files.md "A delete says why the path is isx's").

**A test waits for an event through `Eventually` or moves a clock, and never sleeps** (#2686, #3788).
Nor does it assert that a bounded wait timed out, and no comment excuses either.
`TestSleepGateTest` enforces it in the test sources of every module (design/testing.md "Waiting for another thread or process").

**Virtual threads are woken by platform pollers** (#2129).
`IncusSpawn.main` and `ProxyMain.main` first call `VirtualThreadPollers.usePlatformThreads()`, which sets `jdk.pollerMode=1` before any virtual thread waits on a socket.
The JDK's Linux default delivers a socket's readiness through virtual sub-pollers, and in a native image one can lose its wakeup for good while `sun.nio.ch.Poller` is still being initialized.
GraalVM's class-initialization wait spends the virtual thread's park permit, so the poller's unpark is lost and that sub-poller's sockets stay unread until closed: 30 s in CI for `isx ssh-proxy`, likelier the fewer free cores.
Mode 1's platform `Read-Poller` and `Write-Poller` take the sub-pollers out of the wakeup path.
A new entry point calls it first too (design/native-image.md "Socket wakeups come from platform threads").

**The platform role is the OS's, and no released binary can be switched (#1800).**
On macOS the proxy identifies a caller by its credential proof without the Linux address check, so a Linux isx in macOS's role would drop that check.
`Platform` takes macOS's role from `os.name` (which a JVM's `-Dos.name` or `JAVA_TOOL_OPTIONS` sets) only on a host with macOS's `SystemVersion.plist` and no Linux kernel (elsewhere it refuses to start), and native images fold it at build time, where `graal/PlatformRoleFeature` fails a build whose role is not its target OS's.
CI tests the macOS roles on Linux with a test-only build instead: `scripts/macos-role-build.sh` swaps the uber-jars' `Platform.class` for one pinned to macOS, and `appliance/test-macos-role.sh` runs it against the appliance in the `macos-role` job.
Never add a runtime switch, flag or variable for the role.
`Platform.wordedAs` is not one: it changes only the word `Platform.thisComputer` says, for one scoped call, so a transcript test shows a Mac's text on Linux (#2588); `isMacOS()` stays the OS's.
`release.yml` and `uber-jar-smoke` run `scripts/check-platform-role.sh` on the uber-jars, and `PlatformRoleBuildGuardTest` keeps the test build out of every other job and every install channel.

Detailed architecture docs are in `.claude/rules/` and load automatically when you work on related files.
Each rule file declares `paths:` globs that trigger it.
When adding new source packages, renaming files, or restructuring modules, check whether `.claude/rules/` path globs need updating -- stale paths silently stop loading context.
Prefer package-level globs (`incus/**`) over specific files; use specific files only for cross-cutting triggers (e.g. `BuildCommand.java` in `incus.md` to ensure pool-awareness context loads during build work).
