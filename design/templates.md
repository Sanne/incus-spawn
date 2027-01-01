# Templates, tools and builds

How templates stack, how tools install into them, and what a build does.

## Template Image Hierarchy

Images are defined in YAML and layered via copy-on-write.
Built-in definitions live in `src/main/resources/images/*.yaml`; user-defined images in `~/.config/incus-spawn/images/` can extend or override them:

```
tpl-minimal   (Base OS only — no tools)
  └── tpl-dev   (Podman, GitHub CLI, Starship, tmux)
        └── tpl-java  (JDK packages + Maven tool)
```

`tpl-dev` and `tpl-java` are deprecated and will be removed; their maintained copies, under the same names, live in `incus-spawn-templates`.
`isx project create`, whose default parent is still `tpl-java`, warns the same way.
A definition sets `deprecated: true` or `deprecated: <what to use instead>` (#1195): it still builds, so nobody's build breaks, but `BuildCommand` warns for each template it builds that is deprecated or names a deprecated `parent`, in one line naming both when both are, once per template per run (not for deprecated templates further up the chain, #1353: the template naming the deprecated one is where it gets replaced, and a warning per ancestor per descendant buried which one that was), and the TUI keeps that warning in its warning log (the build prints it on the released terminal, which the TUI redraws over, so the TUI copies every warning of a build it runs there with `Output.copying`) and shows it in the template's details before anyone builds.
`deprecated` is left out of the content fingerprint, so marking a template deprecated, or switching to a copy that is not, does not need a rebuild.
Removing a template outright was the alternative: every template derived from it would stop building on upgrade, with no warning beforehand.

**The `tpl-` prefix is a convention, never a rule.**
A template is named exactly as its `name:` says, and `isx templates new` and `edit` and the TUI use the name as given, never adding `tpl-` (`TemplatesCommand`).
A new template's file is named after it (`ImageDef.filenameForName`); a built-in's user override keeps the built-in's filename, `java.yaml` for `tpl-java` (`ImageDef.builtinFilenameFor`).
So a new name whose file is a built-in's, such as `dev`, is refused, and `edit` opens an existing override only while its `name:` is the built-in's (`TemplatesCommand.newTemplateNameProblem`).
A new name must also be short enough to rebuild under its temporary name (`BuildCommand.MAX_TEMPLATE_NAME_LENGTH`).
Code that must tell templates from instances reads the `base` type every build stamps (`isx list`, `isx doctor`), never the name.
The TUI's F4 once looked for `tpl-isx-presentation` when asked to edit `isx-presentation`, because the edit command added the prefix.

**A definition can arrive whole, from something other than an editor** (#2076).
`isx templates new <name> --from <file|->` checks it and stores it with no editor and no prompt, and `isx templates validate <file|-|name>` is the check alone.
Feedback says people do not expect to write templates by hand, so a form, an agent or something not yet chosen will; each ends with a complete definition that isx must check, explain and store, and `--from` is that step's first caller.
The editor, `--from` and `validate` share one check, `TemplateValidator.validate(yaml, location, known)`, which checks text as if it were the file at `location`, since where a definition lives decides whether it is project-local and so confined.
Its findings are structured (`TemplateFinding`: severity, the field at fault, a message), so a form can mark the field and an agent correct its own mistake; the edit loop still reports only their messages, as before.
All three add a warning on `tools` for each credential the template's tools need that is not configured, naming the command that configures it (`isx account add <namespace>`, else `isx init`), as the build warns (#1438), so the commands an agent runs before `isx branch` name the gap themselves (#2163).
It reads the host's `config.yaml`, not the definition alone, so `TemplatesCommand.credentialFindings` adds it to a definition with no error, outside `TemplateValidator`.
An account pin with no such account, which the build refuses and the credential check skips, is instead one warning on `accounts` (`BuildCommand.validateTemplateAccounts`).
All three also resolve the template's `tools:` entries as the build does (`BuildTools.checkEntries`, `TemplatesCommand.toolFindings`, #2291).
A tool no built-in or tool file defines, listed or reached through `requires`, is a warning on its `tools[i]`, and `isx build` refuses the template for it before building anything (`BuildCommand.requireKnownTools`).
The run checks up front the templates it is sure to build, each with the layers its build applies (all of a VM's chain over a container parent), and naming every unknown tool at once.
An ancestor it builds only when missing or outdated is checked by its own build, before it creates anything, so a built parent's tool never refuses its child.
Only the build refuses, as decided when the check was added: a template may be written and saved first and its tools defined after, so saving, editing and validating it only warn.
The build used to skip such a tool with a warning, so a typo in `tools:` built an image without it.
A tool with no distribution for the host's architecture is refused in the same checks, naming the template, the tool and the architectures it has (`BuildCommand.reportUnsupportedTools`, #2357).
A tool file declares them in `architectures:`; without it, a tool whose every download sets an `arch` other than the host's has none here.
A Java tool answers through `ToolSetup.unsupportedOn`, which no built-in sets today.
The build fails rather than skipping the tool, as Sanne decided: a warning is easily missed, and an image without a tool its template lists is not what the template promised.
This gives up one template serving hosts of both architectures when it lists such a tool; there is no marker that makes a tool optional.
Validating a template warns about such a tool for every architecture isx supports, whatever the host that validates it (`TemplatesCommand.unsupportedFinding`, #2368).
The host that validates it need not be the one that builds it: the templates repository's CI builds on x86_64 only, and every instance on an Apple silicon Mac is aarch64.
It only warns, as for an unknown tool, and only the build refuses.
`YamlToolSetup.install` refuses the tool again should a build reach it, so none of its downloads, scripts or files run; its packages are installed in bulk before then.
Parameters the tool refuses, which stop the build, and each error `ToolDefValidator` finds in a tool file the entry reaches are errors; built-in tools are not checked again.
A tool file the loader skipped (`ToolDefLoader.loadFailures`) is an error on the entry that names its tool, by its `name:` or else its file name, since the build refuses while it is skipped; for an unknown tool it replaces the unknown-tool warning, being the cause.
One that names none of the template's tools is a warning on `tools`: the build still refuses, but fixing this template does not help, and the edit loop would otherwise never end valid.
A tool behind a feature not enabled, a dependency cycle and an overridden parameter stay warnings, as the build gives them.
`isx tools validate <file|name>` is the same check for one tool file, so a repository of tools can check a file no template uses yet: `ToolDefValidator.validate`, its `embeddedTokens` warnings, and a warning for each `requires` entry isx does not know, which may be defined later.
Until then, `ToolDefValidator` ran only in tests, and the loader refuses only what would make a tool something other than it declares, so a download with no `url` reached the build.
The check refuses a repo the loader would skip the whole file for (`ImageDef.repoProblem`, one rule for both), so `--from` never stores a template that then does not exist; the edit loop, which used to call such a file valid beside the load's warning, now reports it once, as an error.
The check also lists what the definition's own fields reach beyond its instance (`TemplateReach`: a `file://` base image, a child's too since a change of machine type builds it from scratch, `type: kvm`, host resources, `host-source` repos, `gui`, account pins, coordinator control; for a project-local definition `type: kvm`, `gui` and `coordinator` are told as what they do there, the first two no branch default and the last ignored), which is what a person reviews once something else writes the templates.
`--from` refuses a `name:` that disagrees with the name given rather than choosing one, does not write a file for a definition with an error, and creates its file exclusively; `--replace` swaps in a whole new file, and only the template's own (`TemplatesCommand.placeProblem`), never a built-in or the other layer's.
The skeleton the editor starts from is written by the same `TemplatesCommand.store`.
It is short by default, since every commented-out field was a line to delete, and `--full` writes the old reference text.
The schema's completion and hover now do what those comments did, and the short file links to the docs page that holds the full example.
An earlier design added `--tool` and `--repo` flags that wrote the YAML; it was dropped, since a flag per field is a second way to write a template, and every later field would either be refused arbitrarily or make the flags a shadow of the YAML schema.
Changing part of an existing template stays out: rewriting a hand-written file loses its comments and layout.

`isx validate <file>` (`ValidateCommand`, #2464) picks the kind from the file's schema line, else its name or `--kind`.
It hands a template or a tool to the two commands above, and checks `config.yaml` (the warnings of `SpawnConfig`'s sections, against the domains the proxy intercepts, then the proxy's own second pass over repositories and mirrors in `CachedRepositoryRules`, and `UnreadConfigKeys`) and `mcp.yaml` (`McpConfig.parse`, on the text read once, so a pipe or `-` is checked as given) itself.

**`/tmp` is on disk** (#1561): `tpl-minimal` masks `tmp.mount`; what that means for users is in `docs/FEDORA.md`.
It is in the root template, not in one template (yrodiere/incus-spawn-templates#68 did it in `tpl-dev-base`), because the restarts that empty a tmpfs come from isx itself and hit every template.
It is not in the base image either, which would put an isx choice in a Fedora image other tools could use.
`mask_services` is in the content fingerprint, as is `remove_packages`, each adding nothing when empty so other templates keep theirs; masking `tmp.mount` marks `tpl-minimal` and everything below it out of sync.
What a step leaves in `/tmp` is now saved with the template, so every path that saves one empties `/tmp` and `/var/tmp` first, hidden files included (`GuestUpdate.EMPTY_TMP_SCRIPT`): the builds' `cleanCaches`, `isx update-all`, and `isx project create` and `update`.
A base image pinned before #1563 replaced the whole built-in definition, so it keeps the tmpfs until `isx update-base` pins it again or unpins it (below).

**An update waits for the template's network** (#1734).
A template boots on DHCP, and exec answers before its lease is in place, so a dnf run straight after cannot resolve its mirrors.
`isx update-all` and `isx project update` wait first through `GuestNetwork`, the same waits a build makes: an address, then a Fedora mirror that answers.
Both run in the guest, in one exec, so a network already up costs one exec more than before.
A container's wait looks for an address on `eth0` and starts its `systemd-networkd`; a VM's NIC keeps its kernel's name (#997), so its wait looks for a default route.
A template whose network never comes up fails its update with the build's diagnostics, and no step that needs the network runs.

**An update primes the whole chain** (#3288).
A build runs only its own layer's primes, since it copies a parent whose primes already ran.
An update has no such copy: each template is updated in a copy of its own, so what the parent's update built never reaches the child.
So `isx update-all --prime` runs every prime of the template's chain in the order a build from scratch does (`UpdateAllCommand.chainPrimes`): layer by layer, root-first, each layer's own clones and then the commands it adds to inherited ones (#2828).
Without `--prime`, the notes that name each skipped prime count the inherited ones the same way.
This gives up speed: every descendant repeats its ancestors' primes, so a chain of three templates over one clone builds it three times.

**An update moves a template's checkouts only with its primes** (#3285, Sanne's decision).
Every update fetches each clone in the home, but only `isx update-all --prime` fast-forwards one to the branch it tracks, before the primes run (`GuestUpdate.GIT_FAST_FORWARD_SCRIPT`).
A checkout moved without its prime would be ahead of what that prime built and installed, such as `~/.m2` artifacts and indexes.
Moving both together keeps them in step: a prime that fails discards the whole update, the moved checkouts with it.
A clone moves only when it is on a branch with an upstream, not shallow, with no change to a tracked file, and contained in that upstream; a tag, a detached commit, a `depth` of its own, local changes or a diverged branch stay where they are.
A clone with local changes, a diverged branch or a fast-forward Git refuses stays too, named in a note, and does not fail the update: its primes run on the sources it kept, so the two still agree.
`isx project update` runs no prime, so it only fetches.
This gives up freshness: a template updated without `--prime` stays at the commit it was built or last primed at, so each branch of it starts behind and its first build rebuilds what changed.

No coding agent is included in built-in templates by default — users add the ones they need to custom image definitions.
Available Java tools: `gemini-cli` (Gemini CLI), `claude` (Claude Code), `codex` (Codex CLI), `pi` (Pi coding agent: Anthropic, OpenAI, Gemini API or Gemini on Vertex provider), `opencode` (opencode: Anthropic, OpenAI or Gemini API provider), `antigravity` (Antigravity CLI, `agy`: the Gemini API key), `bob` (Bob Shell), `copilot` (GitHub Copilot CLI).

Each image definition specifies:
- `name` — container name (required)
- `description` — human-readable description for the TUI
- `image` — base OS image, only for root images
- `image_url` — download URL for the base image tarball (supports `{arch}` and `{tag}` placeholders)
- `image_tag` — release tag identifying the base image version
- `image_sha256` — per-architecture checksums for integrity verification
- `type` — instance type: `container` (default), `vm`, or `kvm`.
  Inherits through the parent chain via `inheritTypes()` at load time
- `vm_image_url` — download URL for the VM base image (qcow2 tarball, supports `{arch}` and `{tag}` placeholders)
- `vm_image_sha256` — per-architecture checksums for the VM base image
- `parent` — parent image name (omit for root images)
- `packages` — dnf packages to install
- `tools` — tool names to run (resolved from YAML or Java)
- `agent_note` — always-true fact an agent must know before acting, rendered into the generated agent context file (see below)
- `deprecated` — `true` or a note: still builds, but warns on every build of it or of a template naming it as `parent` (one line, even when that template is deprecated too)

A key isx does not read, anywhere in a template or tool definition, is ignored with a warning when the file loads (#1546), and `isx templates edit` reports it in its check of the edited file.
The warning names where the key is (`host-resource` at the top level, `repos[0].branch-name`) and the key it probably meant: the same one in another case or with `_` for `-` (the format uses both), one or two letters off, or a word of it.
Without one, an entry's warning lists the keys it takes.
Every mapped class, entries included, extends `MappedDefinition`, whose `@JqAnySetter` collects the keys; `ImageDef.unknownKeyWarnings()` and `ToolDef.unknownKeyWarnings()` walk the parts, and the env and skills converters hand their unknown keys to the entry they build.
A misspelled key changes the build as surely as a wrong value, since the build goes ahead without what it asked for, so it is not dropped without a word.
It is a warning and not a refusal, so every definition that loaded before still loads; whether some keys (a misspelled top-level section) should refuse is a separate decision.
The keys are never written back, so a stored definition holds only what isx read.
`config.yaml` and `mcp.yaml` take the same suggestion from `MappedDefinition.unknownKey` (#2463).
`mcp.yaml` still refuses the file on an unknown key, and names the setting it probably meant, never a retired one.
Each closed section of `config.yaml` (`drivers`, `host-routes`, `git-identity`, `confirmed-cache`, `maven-repositories`, `maven-mirrors`) still drops its entry, and its warning names the key too.
Its top level is open, since a tool declares its own namespace there, so `UnreadConfigKeys.misspelt` names a top-level key only when it is one or two letters off a key `SpawnConfig` binds or a trusted tool reads.
A key that adds a word to one (`github-enterprise`), is shorter than five letters or is close to none may belong to a tool isx does not have, and stays silent.
`isx validate` and `isx doctor` report it.
An editor underlines an unknown key through the schema, but the language server's message cannot carry a suggestion.

A credential in `config.yaml` written under a key isx does not read (`openai.token` for `openai.apiKey`) is kept and never used, so the only symptom used to be the credential reported missing (#1733).
`UnreadConfigKeys` names such keys in every namespace a tool declares, from the same declarations the proxy and the account resolver use: the tools' `proxy.configuration` paths and `AccountShape` keys, plus `accounts:` and `default:`.
The credential step of `isx init` and `isx account add` warns before it asks, the refusal of a template that needs the credential adds the note to its remedy, and `isx doctor` reports it.
The key is the user's, perhaps a secret they mean to move, so isx never moves it to the key it reads; the warning says to rename or remove it.
`ClaudeConfig` and each Claude account keep the keys they do not declare, as every typed namespace does, so a stray `claude.token` reaches the check and survives a save (#1876).
The `oauthMode` key isx itself wrote up to v0.3.8 is declared and dropped on load instead, since it never meant anything.
A namespace no tool declares is not checked, since its tool may simply not be installed here.
What counts as read is decided only by the tools the proxy sees, never by a project's `.incus-spawn/tools/`: a cloned repository must not silence a warning about a key the proxy will never serve.

Building an image automatically builds missing parents recursively.
`isx build --all` rebuilds every defined image from scratch.
`isx build` takes several templates (#1130).
`--with-parents` and `--with-descendants` turn them into one batch, the union of their chains (or subtrees) with every template once and parents before children.
So leaves that share a customization layer rebuild it once and are both derived from that one build.
Running `--with-parents` once per leaf instead rebuilt the shared parents each time and left the first leaf copied from a build that no longer existed.
That is also why a template whose parent was rebuilt after it now counts as out of sync (below).
Plain `isx build a b` and `--missing` build their targets one after the other, and like a batch (`rebuildAll`) a failure does not stop the run.
A target inheriting from a template that failed in this run is skipped, since its build would copy the old image, the others are built, and the run exits 1 with a single summary naming every template it left unbuilt, a parent a target's chain failed on included (the chain's own summary is held back for it).
One named target behaves as it always did.
A template pinning an account the host has not configured refuses the whole run before any build (`BuildCommand.requireValidAccounts`), since such a pin is likely a mistake (Sanne, #2345).
`--skip-missing-accounts` softens that for `--all`, `--missing` and `--out-of-sync` alone: `skippedForAccounts` drops each such template and every template inheriting from it, with one warning per template that pins the account, before the other checks and the confirmation see the batch.
A descendant that selects a configured account is skipped too, since it would be copied from an image the run did not build.
A missing parent that only skipped templates inherit from is still built by `--missing`, as `--all` builds it (`withoutSkipped`).
The skips leave the exit status alone, because the user asked for them; a named build, `--with-parents` or `--with-descendants` refuses the flag, so a template named on purpose still fails fast.
The flag skips only missing accounts: an unknown tool or a conflicting repo is a mistake in the definition, and still refuses the run.
In the TUI, Space marks templates on the templates table (#1131), and F5 then offers to rebuild the marked ones with their parents, with their descendants, or alone, as one `isx build` of several names.
The menu describes each batch with the chain `isx build` computes (`BuildCommand.withParentsChain`, `withDescendantsChain`), so a shared parent shows once.
The marks are TUI state only, kept by name: a refresh keeps them, drops those of templates that are gone, and Esc or a build launched from them clears them.
Space marks instances the same way (#1482).
While the focused table has marks, the keys that change state act on the marked rows and leave the row under the cursor alone, as a file manager with this F-key layout does.
F8 destroys the marked templates or instances after one confirmation that names them: only the built templates, and anything derived from another marked row before it.
F7 stops and Shift+F7 restarts the marked running instances, after a confirmation that lists every one of them and names the marked ones left alone (Sanne, #1482).
That list, like F8's for marked rows, is never cut short, because the marks may be out of sight and a stop ends what runs there.
A single row's F7 still acts at once.
The keys that open one thing (F2, F3, F4, F6, F9, `a`, Enter) keep acting on the cursor's row, since for several rows each would be a shell or a dialog.
Shift+F8 still means all.
A batch is refused while any marked row has an operation under way, as F5's are.
A mark does not move anything on the screen: it is drawn in the cursor gutter's blank second cell, and counted at the end of the context line.

**Base image**: The root image (`tpl-minimal`) uses a custom Fedora base image from [`Sanne/incus-spawn-images`](https://github.com/Sanne/incus-spawn-images) instead of linuxcontainers.org.
This image is a pre-baked systemd rootfs with agentuser, systemd-networkd, a connectivity watchdog, container-specific service masking, and a tmpfiles override for device node permissions — all the static setup that `buildFromScratch` would otherwise perform on every build.
A separate VM base image (`vm_image_url`) is also available: the same root, built from scratch around isx's own kernel, which the firmware starts with no boot loader and no initrd (`-vm-direct.tar.xz`, see design/macos-and-vms.md "The VM image's boot chain").
Fedora 44 releases also carried an older one, the stock Incus Fedora VM image customized with the same base configuration (`-vm.tar.xz`), for isx releases that read only `SHA256SUMS`.
Fedora 45 releases drop it and publish `SHA256SUMS.v2` alone (#1862).
isx releases up to v0.3.11 read `SHA256SUMS` by arch alone, so they would take a Fedora 45 release's checksums for their own `fedora-44-*` downloads and fail.
With no `SHA256SUMS` to read they keep their built-in release, as later ones do on finding none of their exact names.
A base image tag and SHA256 checksums are baked into `src/main/resources/images/minimal.yaml`, but they are only an **offline fallback**.
When the base image is unpinned, `BuildCommand.resolveTrackedBaseImage()` fetches the newest release from the GitHub API at build time (via the shared `baseimage/BaseImageReleases`, whose owning repo is parsed from the definition's `image_url` — the YAML is the single source of truth, and a non-GitHub URL is simply not tracked) and downloads that release, with its per-arch container/VM checksums, in place of the built-in one.
The definition itself is left as loaded, so `definition-sha` and `build-source` fingerprint the same definition the staleness checks read, and `build-source` records the release used as `trackedImageTag`.
Swapping the release into the definition made every rebuild stamp a fingerprint the check could never match, so the root stayed "definition changed" and `--out-of-sync` rebuilt the whole chain on every run (#1244).
So a plain `isx build tpl-minimal` always installs the latest base image.
Any failure to reach or read the release list leaves the built-in tag in place and the build proceeds.
The upstream watch keeps that built-in fallback from drifting: its `base-image` item opens a PR to bump it when the images repo publishes a newer release of the same Fedora line, polled every six hours (design/upstream.md "The model", #2036).
It replaced the event-driven `update-base-image.yml`, which the images repo woke with a `repository_dispatch` carrying the tag and the checksums it had just computed.

**The bump takes only the tag on trust** (#1678).
The checksums in `minimal.yaml` are what every base-image download is verified against, and they were merged wrong more than once while the dispatch path copied them from the payload.
The watch reads every checksum from the release's own `SHA256SUMS` and `SHA256SUMS.v2` (`.github/scripts/base-image-sums.sh`, sourced by the engine's `github-release` source type).
The names looked up are those `image_url` and `vm_image_url` download, with the tag and arch filled in.
A release of a newer Fedora is an issue for a person, never a PR, since every template rebuilds on it; that bump moves the image alias and both URLs' file names from the built-in's release line to the tag's (`release_line`, `move_line`, #1862).
The same bump sweeps the whole tree (`.claude/rules/build.md`) for text that names the old release as current, since no test does (#3262).
A scan that fails on any other release unless its line reads as history was weighed and not built: on the tree it was weighed on, four of its eleven mentions were accurate history that no wording marks, such as what a Fedora 44 release carried.
A missing or malformed sum, or one the two files disagree on, stops the run naming the asset.
The PR lists each checksum beside its asset.
`upstream-verify` checks the four checksums against the release on every PR that changes `minimal.yaml`, a bump by hand included, so the pairing of rootfs, VM disk and arch is checked as well as the digits.
The watch's own PR must also be exactly the engine's regeneration of the item, or it fails the same check (design/upstream.md "The model").

`isx update-base` manages the pin: it fetches the release list from the GitHub API, retrieves per-architecture container **and VM** SHA256 checksums, and writes them to `~/.config/incus-spawn/base-image-pin.yaml` when pinning a specific version.
`--latest` (or menu option 1) simply removes that file, restoring build-time latest tracking — it does not itself download anything.

**A pin is data beside the definition, not a definition** (#1563).
The pin file holds only the release's base image: `image`, `image_url`, `vm_image_url`, `image_tag` and both checksum maps.
`ImageDef` applies it to `tpl-minimal` once the trusted layers are loaded, before the project layer, and marks the template `pinned`.
Every other field comes from whichever definition is in effect, so a built-in change such as #1561's `tmp.mount` mask reaches pinned users, and pinning keeps a user's own `minimal.yaml` edits.
Until #1563 a pin was a user `minimal.yaml` that replaced the built-in whole, copying back a hand-picked list of fields.
Every new built-in field then missed pinned users, and pinning over a hand-edited file dropped its edits.
A pin-only user `minimal.yaml` merged onto the built-in was rejected: it needs an exception to "a later same-name definition replaces", and a shape test that breaks again on the first hand edit.
`config.yaml` was rejected as the pin's home because `isx init` owns that file and support bundles redact it.
The pin carries the image's name and URLs, not only its tag, so a built-in moved to another Fedora's file names never pairs them with the pinned checksums.
It is applied only while the definition still downloads from the release repository it was taken from, with a warning otherwise, so its checksums never verify another publisher's files.
A pin file that cannot be read, lacks a field or lacks a checksum for an arch counts as a file that failed to parse, so `isx build` refuses rather than track the latest release in its place.
A project-local `tpl-minimal` replaces the pinned one whole, as it replaced a pinned user file before.
The pin is applied before fingerprinting, so pinning or unpinning marks `tpl-minimal` out of sync, as it did.
A user `minimal.yaml` with `pinned: true`, only the keys an earlier `isx update-base` wrote, and the built-in's `mask_services` and `remove_packages` where it lists them is that command's legacy pin: `isx update-base` removes it when it pins or unpins, and `isx build` notes it.
From #1561 that command copied those lists from the definition in effect, so other lists are a choice the user made.
Any other user `minimal.yaml` is the user's, and the command never removes it; before #1563 `--latest` deleted it whatever it held.
When such a file sets `pinned: true` itself, `--latest` says builds stay on its tag rather than report tracking the latest.
`BaseImageReleases` looks checksums up by the exact file names the definition's `image_url` and `vm_image_url` download, per arch, so a pin records the correct digest for each.
A Fedora 44 release carries two VM images from #1255 on, and only the old ones are in `SHA256SUMS`, byte for byte what earlier isx releases parse: `-vm.tar.xz`, built from the stock Incus image, and `-vm-direct.tar.xz`, built from scratch around isx's own kernel, listed with everything else in `SHA256SUMS.v2`.
isx reads `SHA256SUMS.v2` when a release has one.
Earlier releases told the VM disk from the container rootfs by `-vm` anywhere in the name, so one more line in `SHA256SUMS` would have overwritten a checksum they use; matching exact names keeps any new asset from standing in for another.
A manifest with a malformed line or a file listed twice is not read at all.
When the tracked release has no VM image the definition names (no release before #1255 has `-vm-direct`), the VM stays on the built-in release, tag and checksum together; it used to pair the built-in checksum with the newer tag, a download that could never verify.
A local base image is reused only when it is the file now expected, not only of the same tag: both VM images of a release share one, and the bump that moves the built-in definition from one to the other keeps it.
Incus fingerprints an image imported from one tarball by that tarball's sha256, so with a checksum to expect the fingerprint must be it, under whatever tag it was imported, which holds for imports by any isx; with none to expect, the import must have recorded the same URL (`incus-spawn.source`, written in one request with the tag and read back like `incus-spawn.project`).
isx releases before this import their VM image under `<image>-vm` and reuse it by tag alone, so a `-vm-direct` import of the same release there would pass for their stock image, which their VMs (Secure Boot on, root on virtio-scsi) cannot boot from.
So the alias follows the file (`BuildCommand.vmImageAlias`): the stock `-vm.tar.xz` under `<image>-vm`, shared with older isx, which find the same file there, and `-vm-direct.tar.xz` under `<image>-vm-direct`, which they never read; `isx clean` counts both as base images.
Incus keeps one image per fingerprint, so the expected file already imported under another alias, or under none, cannot be imported again: it is aliased as it is, its properties untouched, if the same project imported it.
Incus also resolves a fingerprint by prefix, so a checksum that is not a full SHA-256 would match any image starting with it: such a checksum fails the build before anything is looked up.
An unchecked import by an isx before this recorded no URL, and is imported once more.
If the request for `SHA256SUMS.v2` fails or returns an error status, `SHA256SUMS` is read instead; a v2 that downloads but does not parse is not read around.
The upstream watch's `base-image` item (`upstream/engine/source-github-release.sh`) points `vm_image_url` at `-vm-direct` in the bump of the first release that has it for both arches, says so in the PR, and refuses a later release without it rather than move the built-in back to the stock image.
`isx update-base` pins only what the release lists a checksum for on every arch, since a pin is used wherever it is copied: a release without the container image for every arch is not pinned, and one without the VM image the definition names for every arch is pinned without `vm_image_url`, with a warning, so its VM templates start from the Incus image server; the next pin is taken from the definition with no pin applied, so it names the VM image again.
See the [incus-spawn-images README](https://github.com/Sanne/incus-spawn-images#releasing-a-new-version) for the full release process.

**Resolution order** (later overrides earlier): built-in YAML (classpath) → user-defined YAML (`~/.config/incus-spawn/images/`) → search paths (`searchPaths` in config.yaml) → project-local (`.incus-spawn/images/`).
Definitions with the same name from a later source override earlier ones — this is the mechanism behind template customization, so it stays silent.
But two files declaring the same `name:` *within the same directory* is always a mistake (typically a copy that forgot to update `name:`, which silently masks the file you think you are editing).
`ImageDef.loadAllWithConflicts()` distinguishes the two: same-directory collisions become `NameConflict`s (listing every colliding file), cross-layer replacements become `LayerOverride`s.
`isx build` refuses to build while any conflict exists and names the offending files; the TUI degrades to a status warning but still renders; `isx doctor` surfaces both (conflicts as warnings, overrides as informational notes).
Both `ImageDef` and `ToolDefLoader` feed the same `LayeredDefinitions<T>` collector (`config/LayeredDefinitions.java`), which owns the per-directory collision/override bookkeeping and the `NameConflict`/`LayerOverride` record types — so the policy is defined once and applies identically to images and tools.
The collector also records files that failed to parse (`parseFailures()`), and image definitions refused at load for their name (below).
Loading skips them with a warning, but `isx build` refuses while any exist.
An unparsable file's `name:` is unknown.
So it may have been the target, a parent, or an override.
Building anyway would silently use whatever it was meant to replace, such as a lower layer's definition.
Read-only commands keep warning and carry on.
A definition whose `name:` or `parent:` is not a name Incus accepts for an instance (`InstanceName`, Incus's own rule: letters, digits and `-`, not starting or ending with `-`, not only digits, at most 63 characters) is refused at load, with one warning that shows the name through `oneLine` (#1274).
Such a template could never be built.
Refusing it where definitions load keeps a cloned repository's name from every place isx prints one, including places added later.
That name could carry escape sequences or line breaks.
The template drops out of `isx templates`, the TUI and `isx build` alike.
It is recorded with the parse failures, because it too may have meant to replace a lower layer's definition, so `isx build` refuses in the same way.
A definition with no `name:` at all is refused the same way, with a warning naming the file, rather than skipped silently.
`isx templates edit` reports the same as a validation error.
A tool definition whose credential namespace is not an identifier is refused at load the same way (#1266).
That is its `config-namespace`, or the namespace a `config-path` borrows.
An identifier is letters, digits, `.`, `-` and `_`, starting with a letter or digit, the rule proof tokens already used; camelCase and `.` stay allowed, because a previous release's `config.yaml` may hold such a namespace.
The namespace names a place in `config.yaml`, and `isx init` and `isx account` print it as is.
`ToolDefValidator.invalidNamespace` holds the rule, and `ToolDefValidator.validateDef` reports it as an error.
A tool whose `name:` is not an identifier, by the same rule, is refused at load the same way (`ToolDefValidator.invalidName`, #1778).
Every built-in tool already has such a name.
Bash completion feeds `isx tools list` to the completion script, and `compgen -W` expands its word list, so a cloned repository's tool named `$(...)` ran on TAB.
Refusing the name at load keeps it out of every listing, as for a template; a template's stored definitions are skipped under a refused name too.
The completion scripts are the second layer: none hands what isx prints to anything that expands it (see design/terminal.md "Shell completion asks the running binary").
The bash script quotes each candidate for the quote the word left open, because readline puts it on the command line as is, where a `$(...)` would run on Enter.
It uses `printf %q` only outside a quote: inside `"`, the `$'...'` form `%q` writes for a character such as U+2028 leaves a `$(...)` live.
An account's typed `<namespace>=` is dropped before quoting, because `%q` writes such a name as one `$'...'` word, where the prefix is no longer at the front.
A host with a user tool named outside the rule renames it (docs/dev/MIGRATIONS.md, "A user tool whose name is not an identifier").
A tool definition is refused the same way with a bare key under `parameters:` or `proxy.configuration:` (`flavour:` with nothing under it; `ToolDefValidator.bareKeys`, #1475): a bare key has no meaning of its own, and isx does not imply a default for it.

## A schema for editors

`site/schema/{template,tool,config,mcp}.json` are JSON Schemas (draft 7, the dialect every YAML language server reads) for the YAML files people edit.
`site/build.sh` publishes them at `https://isx.run/schema/`, with `application/schema+json` set in `site/_headers`.
The skeletons that `isx templates new` and `isx tools new` write start with the modeline `# yaml-language-server: $schema=...`, so the editor finds the template or tool schema with no setup.
`docs/CONFIGURATION.md` "Editor completion" gives the modeline of each file.

The schemas are written by hand and held true by `EditorSchemasTest` (`cli`, tagged `docs`), because the loaders' keys, defaults and converters are Java and a generator would have to model each converter anyway.
The test fails when a loader binds a key the schema lacks, when the schema names a key the loader does not bind, and when a key has no description.
It reads the bound names the way `TemplateSkeletonTest` does (`@JqName`, else the field, never `@JqIgnore`), and follows entries into their own fields.
The value sets of `env[].strategy`, `host-resources[].mode`, an auth rule's `type`, a parameter's `type`, a tool's architectures and `maven-repositories[].confirm` are compared with the constants the code validates against.
The set of a template's `type` is written in the test, since the code does not check `type` against a set: it compares it with `vm` and `kvm`, and reads anything else as a container.
Some sections of `config.yaml` and `mcp.yaml` have loaders that refuse an unknown key: `maven-repositories`, `maven-mirrors`, `host-routes`, `drivers` and `host-tools`.
Their schemas refuse one too, and the test compares their keys with the loaders' own key sets.
The built-in templates and tools, the full skeleton's examples uncommented and the documented examples of `config.yaml` and `mcp.yaml` must validate.

The template and tool schemas are stricter than the loader in one way, on purpose: the loader warns about an unknown key and goes on (`MappedDefinition`), where the editor underlines it.
`mcp.yaml` is stricter in the loader too, which refuses the whole file for an unknown key, so its schema forbids one.
The retired `mcp.yaml` keys stay in its schema, so an editor does not flag a file that still loads.
`config.yaml` allows any other key at the top, since a tool's `config-namespace` adds a section of its own, and its raw sections (`git-cache` and the rest) name the keys the docs describe without forbidding others.
The schemas are looser where the loaders are: a list or mapping may be empty (`packages:` alone), and a checksum or tag of digits may be a number, since YAML reads `0000` as an integer and the loader reads it back as text.
What a schema cannot say stays in the validators: that a parent exists, a project-local template's confinement, and which keys a trusted template alone may use.

Every writer of these files goes through `SchemaModeline`, so the line is there whichever command made the file.
`SpawnConfig.save` and `McpConfig.changeTemplates` write the whole file from the model each time, so their line is part of what they write and is never lost.
`TemplatesCommand.store`, which `isx templates new` and `isx tools new` (skeleton or `--from`) and the TUI use, and the copy of a built-in template for `isx templates edit` apply it to the text, unless the file already opens with a `yaml-language-server` line, which is the person's choice.
`BaseImagePin` files are isx's own bookkeeping, with no schema, and carry none.

The schemas are a public contract, since files in the wild name their address: a key is added, never renamed or removed.
SchemaStore.org registration, which would apply them with no modeline, is not done yet.

## Tool System

Tools define how software gets installed into template images.
Two formats:

**YAML tools** (primary format) — declarative, no Java needed:

```yaml
name: maven-3
description: Apache Maven (latest 3.x)
run:
  - |
    MAVEN_VERSION=$(curl -s https://dlcdn.apache.org/maven/maven-3/ ...)
    ...
verify: mvn --version
```

Schema fields (all optional except `name`):
- `packages` — dnf install
- `downloads` — artifacts to download and cache on the host, then extract into the container or expose as a file, or both (with optional SHA256 verification and symlink creation)
- `requires` — list of other tool names that must be installed first (resolved transitively); an entry without parameters is satisfied by an ancestor template's installation, whatever its parameters (#1906)
- `run` — shell commands as root
- `run_as_user` — shell commands as agentuser
- `files` — files to write (path, content, optional owner and mode); `merge: json` adds the content to the JSON file already there instead of replacing it
- `reconfigure` — `run` and `run_as_user` commands that apply a child template's change of a reconfigurable parameter, in place of the whole install (#2829)
- `env` — environment variables written to `/etc/profile.d/isx-env.sh` (supports structured entries with merge strategies)
- `verify` — verification command (logged, non-fatal), run as `agentuser` in a login shell, so `isx-env.sh` is loaded
- `verify_as_root` — set `true` for a check that needs root (`sshd -t` reads the host keys); it then runs as root in root's own environment (`HOME=/root`), without `isx-env.sh`

Execution order: packages → downloads → run → run_as_user → files.

**A child's reconfigure runs only what the parameter needs** (#2829).
A child template changing a reconfigurable parameter of an ancestor's YAML tool runs that tool's `reconfigure` commands (`YamlToolSetup.reconfigure`), or its whole install when it declares none.
The whole install fetched and extracted every download again: `idea-backend`'s IDE is over 1 GB, unpacked into the child's copy-on-write layer to change one line of `idea64.vmoptions`.
After the tool's pin moved it also left two `idea-IU-*` directories in `/opt`, and its `ln -snf /opt/idea-IU-* /opt/idea` failed.
`idea-backend` names its install's heap step again under `reconfigure` with a YAML anchor, so the step is written once, and the step replaces the heap lines it wrote before.
**Alternatives:** setting the heap at session start (a second place that writes `idea64.vmoptions`, and Gateway starts the backend itself); a Java `ToolSetup` for `idea-backend` (the rest of the tool is declarative).

**A template's entry changes only what it writes** (#2934).
Every parameter of a tool is decided on its own, for every tool, in YAML or in Java, with a default or without: by the nearest explicit `tools:` entry that writes it, else the nearest `requires` entry that writes it, else its default (`ChainParameters`).
It is the per-key merge `accounts:` already uses down the chain.
A child that sets Claude's `effort` keeps the `model` and `advisor-model` its parent chose, and a child that sets the heap of a grandparent's `idea-backend` keeps its `index-mcp` plugin, which a child could not change anyway.
A YAML tool's parameter with no default keeps its value too, where its steps would otherwise read it empty and the build would report success.
A written null (`model: null`) decides a parameter as its default, so a child can still reset what an ancestor set.
A tool may name parameters that follow another (`ToolSetup.followingParameters`): Pi's `model`, and opencode's `model`, `small-model` and `effort`, follow `provider`, so an entry that writes the provider without them resets them, and a parent's OpenAI model never runs on the child's Anthropic provider.
`BuildTools.Installed` folds the chain once, for the build's resolution, the build source it records and the memory need; `list_templates` (`IncusInstanceBackend.delegateModel`), the first run's account questions and `CredentialCheck` read the same fold, so none disagrees with the build.
This gives up a child that lists an agent to get its defaults back: it now keeps the parent's values and must write the reset.
No template in `incus-spawn-templates` relied on that, but a user's own template could.
**Alternatives:** the old three rules, where a child kept an ancestor's value only for a parameter it could not change, or for a YAML tool's parameter with no default, and every other one took its default (what a child kept depended on whether the tool was written in YAML or Java and whether the parameter had a default, which a template author cannot see, and the reset was silent); refusing a child that leaves out a defaultless parameter its ancestor set (every child would repeat the ancestor's values); carrying only the defaultless parameters (a parent's model would run on the provider the child reset).
Environment variables are collected centrally after all tools run, and only then does `ToolVerifier` run each installed tool's `verify` (`ToolSetup.verifyCommand()`), for agentuser checks with `/etc/profile.d/isx-env.sh` loaded.
It runs **as `agentuser`** through a login shell (`Container.shAsUser`, the same path as `run_as_user`), unless the tool sets `verify_as_root`: that is what the image's user gets, and a root run can leave root-owned state in their home when the env points there (0.3.9: zmx's `ZMX_DIR`, then `error: AccessDenied` on every `zmx` run).
A `verify_as_root` check runs in root's own environment instead, `env -i HOME=/root PATH=<root's default> sh -c <verify>`: without `isx-env.sh`, and without whatever the exec itself carries (an instance's `environment.*` keys, such as the agentuser `XDG_RUNTIME_DIR` GUI passthrough sets).
So it cannot rely on another tool's env entries (`sshd -t`, the one there is, never needed them).
No ownership repair runs afterwards.
One did, until #931, and it walked the whole home, cloned repos included, on every build with a root check, while each hardening in review (busybox's `grep`, walk errors, newline paths) added shell for a case root's own environment prevents outright.
A verify often depends on another tool: Maven's `mvn --version` needs the `JAVA_HOME` a JDK tool declares, and verifying it right after its own install (before the JDK, without the env file) failed in an image where Maven works.
A failed verify's warning keeps every line of the reason, joined and capped, since messages such as Maven's wrap mid-sentence.
A passed verify's first output line is the tool's version, shown on the tool's own line under Verifying, and one that printed nothing says `works, does not report its version` (#1935).
Verifying is the one place a version is shown: a version in a step label came from the tool's free-text description, and a note under the install came from whichever setup chose to print one, so two numbers for one tool could disagree and some tools showed none.
Every built-in tool that puts something in the image declares a verify, or `ToolVerifyDeclaredTest` names why it cannot.
A CLI whose `--version` writes into agentuser's home (Copilot's unpacked package, Codex's helper links, Gemini CLI's temporary files, gh's device id, opencode's directories) has none, since the image would ship what it wrote.
A build that sets up a whole chain in one instance (a VM, or a container without its parent) gives each layer a `Layer` group holding its packages, tools and repositories, and titles the one Verifying group at the end `Verifying all layers`.
Without that, a bare note separated the layers, and the single Verifying group read as the last layer's, though it lists every layer's tools.

**logind is opt-in per tool** (#1520): the container base image ships no system bus (`install_weak_deps=False`), and since incus-spawn-images#31 its logind is condition-skipped until one is installed.
So a tool that relies on logind (lingering, a user unit under `~/.config/systemd/user`) lists `dbus-broker` and `systemd-pam` in `packages:`, as podman and headroom do: the bus lets logind start at boot and start the lingering user's manager, and `systemd-pam` ships the `systemd-user` PAM stack `user@.service` runs.
It enables lingering by writing `/var/lib/systemd/linger/<user>`, which is what `loginctl enable-linger` writes, because `loginctl` needs logind running during the build, which a box being built never has; `ToolDefValidator.lingersThroughLoginctl` warns on a `loginctl enable-linger` step, when tools load as well as in validation.
A tool declares its own bus even when another tool in the template brings one, so any combination of tools works; dnf installs a package once.
**Alternatives:** a bus in the base image (every box carries a broker that only a few tools use); a `requires: podman` for the bus (a container runtime, and its `DOCKER_HOST`, for a dependency it does not need); a validator warning for a lingering tool whose `packages:` lacks a bus (warns on valid templates where another tool brings it).

**Environment variable system** (`EnvEntry` + `EnvResolver`): Env entries from the full template parent chain and all tools are collected by `GuestProvisioning.writeEnvFile()` into a single `/etc/profile.d/isx-env.sh`.
Four strategies: `set` (unconditional), `set-if-unset` (conditional default), `prepend`/`append` (additive with separator).
Conflict detection: two `set` entries for the same variable with different values fail the build with both sources named.
Templates (`ImageDef`) can also declare env entries.
Java tools participate via `ToolSetup.envEntries()`.
Definitions accept only the structured form: a shell string (`- export FOO=bar`) is rejected at load, with the structured equivalent in the error, because it would bypass conflict detection.
There is no verbatim-line escape hatch, not even for built-in code: every entry has a name and a strategy, so every entry is conflict-checked.
Values are escaped so they are taken literally.
Built-in Java code that needs the shell to expand a value at login (`$HOME` in Claude's `PATH` prepend, `$HOSTNAME` for `ISX_CONTAINER`) marks the entry `expandingAtLogin()`, which leaves plain `$NAME`/`${NAME}` references live but still escapes every other `$` (no `$(...)`), quotes, backslashes and backticks.
YAML cannot set that flag, and an expanded `$HOME` and a literal `$HOME` count as different values.

**Transitive dependency resolution** (`requires`): Tools can declare dependencies on other tools.
During build, `resolveWithDeps()` performs a recursive depth-first traversal to build the full dependency graph.
Circular dependencies are detected and reported.
An auto-added dependency's reason is on its own line in the Tools group, naming every tool that requires it: "Installing the sshd tool, which the herdr and orca tools require".
Resolution only returns them (`ToolResolution.autoAdded`), and the Tools group builds each tool's line from that (`ToolResolution.line`), so the reason sits in the section it describes (#1935).
Printed during resolution, it landed after whatever step ran last and before the Packages group.
A note of its own at the top of the group read as if the tool, already in the group's list, were added a second time, so the reason went onto the tool's line.
A required tool that cannot be found is warned about, and one a parent template already installed is inherited; neither is announced as added.
A `requires` entry that sets parameters other than a parent's, all of them reconfigurable, sets the tool up again, so it is announced; one without parameters keeps the parent's installation.
A requires entry decides, parameter by parameter, only what no explicit entry writes ("A template's entry changes only what it writes"): a parent's explicit `tools:` entry beats a descendant's `requires` entry for the parameters it writes, which only warns (#1909).
Two requires entries, in one template or down the chain, merge the same way, and conflict only over a parameter both write with different values.
A child's requires entry never changes a parameter a child cannot change on a tool an ancestor listed itself, even one the ancestor left at its default.
The installed value stays, with the same warning, rather than failing the build over a dependency's wish (`ChainParameters.keepingFixed`).
Every reader of a chain's parameters keeps it too, so a grandchild sees the value the image holds.
This gives up forcing a dependency's parameters over an author's pin: the tool runs against the pinned ones until the template lists the dependency itself.
Its note names only the dependents this build sets up, or all of them when it sets up none.
Packages the build installs anyway do not silence the note, since the tool is still added and its setup still runs.
Dependencies are installed before the tools that require them.

**Java tools** (fallback) — for tools needing programmatic logic beyond what YAML supports:
- Implement `ToolSetup` interface (`name()` + `install(Container, Map<String, String>)` + `envEntries(Map<String, String>)`)
- Listed in `ToolDefLoader.CDI_TOOLS`, a plain list: no CDI container runs, so nothing is discovered
- Currently used by: `claude` (binary install + settings), `codex` (npm install + settings), `copilot` (npm install + settings), `gh` (dnf install), `pi` (npm install + settings), `bob` (npm install)
- npm-distributed CLIs whose real binary is an *optional* per-platform package (`codex`, `copilot`) install through `NpmGlobalInstall`.
  npm treats a failed optional dependency as skippable and still exits 0 -- at any log level below `http` it does not even mention it -- so a transient download failure leaves only the JS launcher and the template is stamped as built anyway (#808).
  After `npm install -g`, and after the `npm update -g` of `isx update-all` / `isx project update`, a node one-liner run as root resolves the platform package the way the launcher does.
  A missing one is reinstalled, then fails the step with the failure lines from npm's verbose log.
  A just-published release reaches the registry piecemeal (#1757): npm publishes the launcher minutes before its platform builds, skips a platform version it cannot resolve without a word, and the CDN can answer 404 for a tarball the metadata already names.
  So the first reinstall is immediate, and each later one waits out a bounded backoff (`REGISTRY_RETRY_DELAYS`, 6m45s in all); an `npm install` that fails with E404 or ETARGET retries from the same budget.
  The `npm update -g` of `NpmUpdate` retries the same way, from a budget of its own.
  Any other npm failure fails at once, and nothing pins an older version: the build still verifies the latest release, only later.
  The check deliberately does not run the CLI: `copilot --version` unpacks ~165 MB into agentuser's cache and `codex --version` leaves lock files, all of which would be baked into the template.

**A tool is made the way a template is** (#2764).
`isx tools new` writes a skeleton or takes `--from`, as `isx templates new` does (#2076), and checks it as `isx tools validate` does.
So a guide gives a reader a command, not a directory and a file name to get right, and the file is checked before a build reads it.
It never shadows a tool defined elsewhere, a built-in or another layer's, since a new name that does is almost always a mistake; overriding one stays a file written by hand.
It also refuses a name that a tool file elsewhere gives but which did not load, since that file would shadow the new one once fixed.
An edit left invalid is moved aside to a name the loader does not read.
Left in place, a file that does not load makes `isx build` refuse every build, and one renamed in the editor would load and shadow the tool it now names; moving it keeps what the person typed.

`GeminiSetup` installs `@google/gemini-cli` through `NpmGlobalInstall` and configures user settings in `~/.gemini/settings.json`.
It disables telemetry, usage statistics, automatic updates and notifications, startup tips, the banner and home-directory warnings, folder trust prompts, and inner sandboxing.
It writes a priority-zero allow-all user policy in `~/.gemini/policies/isx-auto-approve.toml` for default, auto-edit, and YOLO modes.
This makes direct and headless launches auto-approve tool calls while leaving plan mode unaffected and allowing higher-priority user rules to override it.
The policy allows shell redirection, but default-mode shell heuristics still apply to commands outside the workspace and parsing failures; full YOLO still requires its flag.
The optional, reconfigurable `model` parameter pins `model.name`; otherwise the CLI selects its default.
Authentication uses a Gemini API key held in host-side `gemini.accounts.<name>.apiKey`, with the ordinary default, template and instance account selection (#1409).
`GeminiSetup` declares the secret through the generic proxy configuration, so account prompts, persistence, readiness checks, DNS interception and per-instance resolution need no Gemini-specific branches.
The guest selects `security.auth.selectedType: gemini-api-key` and exports the static build placeholder `GEMINI_API_KEY=gemini-placeholder`.
Login replaces that placeholder with the stable per-instance proof for namespace `gemini`.
Gemini reads the environment at launch, so neither settings nor a credential cache holds a build proof.
The SDK sends it in `x-goog-api-key` to `generativelanguage.googleapis.com`; the existing header carrier verifies it before injecting the selected account's key, for HTTP and WebSockets alike.
This follows [Gemini CLI's API-key authentication](https://geminicli.com/docs/get-started/authentication/) and the Google SDK's `src/node/_node_auth.ts` header carrier.
Independent credentials and unproven requests retain their original authentication and destination semantics, including when an account pin is missing.
The route names the exact Gemini API host, avoiding unrelated Google APIs.
Google OAuth and Vertex remain separate work (#1114), rather than adding token acquisition and routing to a key-only account.
Install, reconfigure and inherited-tool refresh remove the old login-notice script from #1407; existing instances need a rebuilt template and a new branch.
The action retains `bash -lc gemini` so zmx launches in existing instances still reach that login guard until they are rebuilt.
Inherited-tool refresh sets the API-key auth selection while preserving the parent's model and other settings.
Interactive Gemini requires this selection even when the environment supplies a key; headless Gemini can infer it from the environment.

**Antigravity CLI runs on the Gemini API key or on a Google sign-in the host keeps.**
`AntigravitySetup` (`antigravity`) installs Google's `agy`, the terminal agent that replaced Gemini CLI for Google's personal plans (#2366).
**Chosen:** the mode follows the build's `gemini` account.
An API key account gives its Gemini API key mode, `modelProvider: gemini` with `GEMINI_API_KEY`, spending the namespace through Gemini CLI's proxy entry as Pi and opencode do.
Probed with agy 1.5.12, it sends the key as `X-Goog-Api-Key` to `generativelanguage.googleapis.com` (`POST /v1beta/models/<model>:streamGenerateContent`), the header route Gemini CLI's entry already injects, so the proxy needed no change.
It runs headless (`agy -p`) with no earlier sign-in, and trusts the MITM CA through the system store.
A `type: google` account gives its Google sign-in, which lets an AI Pro or Ultra plan pay (#2443): the build leaves `modelProvider` out and installs a login script that derives agy's token file from the proof in `GEMINI_API_KEY`, and the proxy keeps the session on the host (design/proxy.md "Antigravity CLI's Google sign-in stays on the host").
The mode is a baked identity (`google` or `api-key`), re-derived in place when the account moves across modes, since agy reads its settings and token file when it starts.
**Alternatives:** its ADC and Gemini Enterprise modes read credentials in the guest and call hosts no route serves, so they stay unconfigured.
The desktop app and IDE need a GUI that isx cannot show on macOS, and the app's SSH connection is a separate question.
**The pin:** Google's installer reads the newest release from a manifest and checks its sha512; isx pins the sha256 of the tarballs that manifest named, after that check.
`AGY_CLI_DISABLE_AUTO_UPDATE=true` keeps the self-updater from replacing the pin.
**Settings** are merged into `~/.gemini/antigravity-cli/settings.json`, keeping the user's keys: default execution mode (`agentMode: ""`), every tool call and artifact proceeding (`toolPermission`, `artifactReviewPolicy`), files outside the workspace reachable, the terminal sandbox off, and the home trusted.
Pinning `agentMode` to `""` keeps agy 1.5.7+ from defaulting to `auto` and showing an `auto` badge while `always-proceed` already lets every tool call and file edit run without prompting.
When the user has no `statusLine` of their own, it also sets one that stacks `/etc/isx/antigravity/statusline.sh` below agy's built-in status line, so the footer shows `Running unconstrained in isx [version] [container]` alongside model and quota details, matching Claude Code, Codex and Pi.
It trusts a folder by its exact path, so the build also lists each of the template's clones, from the whole chain, as Claude Code and Codex trust them (#2465).
A folder outside them asks once.
The first-run questions are skipped by `cache/onboarding.json`, which the build writes only when it is missing.
**Instructions** go to `~/.gemini/config/rules/isx.md`, which agy loads only after front matter saying when the rule applies (`trigger: always_on`).
`AgentInstructions` therefore reads a rendered file's heading after a front matter block, so it still tells its own file from a template's.
**MCP:** agy reads no variable in `~/.gemini/config/mcp_config.json`, and a `${VAR}` header reaches the server as written, so a server with `bearer-token-env` is written as a stdio server running `McpStdioBridge` (`/usr/local/lib/isx/mcp-bridge.cjs`), which reads the variable when agy starts it, and no token is written there (#2476).
**What it still sends:** agy also reports to `play.googleapis.com`, Google's logging service, which no documented setting turns off; it carries at most the guest's proof, never the key.

`OpencodeSetup` installs `opencode-ai` through `NpmGlobalInstall`, then runs the package's `postinstall.mjs`, which `--ignore-scripts` skipped (#2211).
Until it runs, `opencode` is a stub that only says so; the script puts the platform package's binary in its place, installs that package itself when npm dropped it, and fails when it cannot.
So opencode is not a `PlatformSplitCli`: that check's reinstall also skips the script, and would leave the stub.
The script checks the binary by running it, which writes opencode's directories into `HOME` and `/tmp/opencode`, so it runs with both pointed at a scratch directory: a root-owned `/tmp/opencode` is one agentuser's opencode cannot write.
`npm update -g` runs the script itself, as root, so it too runs with `HOME` and `TMPDIR` pointed at a scratch directory (`NpmGlobalInstall.UPDATE_SCRIPT`, #2221).
It keeps root's npm cache and `~/.npmrc`, and removes the scratch directory however npm ends, so root's home gains nothing for a branch to inherit.
The build also fetches models.dev's model list into agentuser's cache (`opencode models --refresh`, #3498).
opencode bundles the list of its release and fetches the current one beside the first run, so that run failed on a model newer than the release, isx's default included.
opencode's cache directory is all that reaches the image, and a build that cannot fetch the list only warns.
A child template that reconfigures opencode fetches it again, since its model may be newer than the parent's list.
`isx update-all` and `isx project update` fetch it again after `npm update -g` (`OpencodeSetup.refreshModelsAfterUpdate`).
opencode prefers a stored list to the one its release bundles, however old, so an old list would hide the models of a new release.
When they cannot fetch it, they delete the old list if the update changed opencode's release, and keep it otherwise.
It writes `~/.config/opencode/opencode.json` in the forms opencode 1.x reads (`permission`, `autoupdate`): 1.19.5 refuses the newer `permissions` the published schema describes.
Its permissions allow what opencode asks about by default (`.env` reads, external directories, the loop guard) rather than `"*": "allow"`, since a global rule comes after the plan agent's own and would give it edits.
Unpinned, opencode 1.19.5 picks `claude-sonnet-4-6`, so the `anthropic` provider gets the model `opencode-default` names in `models.yaml`, and another provider opencode's own default.
The `small-model` parameter alone writes `small_model` (the model for session titles), under the same provider; setting `model` does not (#2220).
The `effort` parameter is written as the variant of the `build` and `plan` agents, each naming the template's model, because opencode applies an agent's variant only while that agent runs its own model (#2530).
A model picked in a session therefore starts at its own default variant.
It gives up one thing: a template that pins `model` still has title calls on opencode's own small model, which an account that cannot use it must override.
The `anthropic` key is read from `OPENCODE_ANTHROPIC_API_KEY` through the settings' `{env:...}` reference, a placeholder of the claude namespace: `ANTHROPIC_API_KEY` would switch Claude Code to API-key auth beside an OAuth account.
opencode has no status line or footer a plugin can fill, so it shows no isx message.

**Several providers for Pi and opencode (#2674).**
Both agents change model in a session among the providers they hold a key for, and `provider` gave an instance one key, so that feature was lost.
The `providers` parameter lists more providers, separated by spaces, and each gets its placeholder and spends its namespace as `provider` does.
Nothing else is needed: Pi 1.x lists the models of every provider whose variable is set, and opencode those too, once its settings name `OPENCODE_ANTHROPIC_API_KEY` and `GEMINI_API_KEY` for `anthropic` and `google`.
`provider` still decides the default provider, the model and the effort alone.
It gives up the narrowest grant: an instance of such a template can spend every listed account, which is why the list is explicit and never "all the accounts the host has".
A listed provider whose account is missing refuses the branch, as the default one does, rather than starting an agent that offers models which fail.
A listed `openai` or `google` provider whose account is a ChatGPT or Google sign-in refuses it too, through the same `ApiKeyAccounts` check as the default one, since a sign-in gives neither agent a key.
One problem is reported at a time, Claude's account first, since the credential check holds one per tool.
The separator is a space because YAML ends a value at a comma inside the braces isx itself writes (`- pi: {provider: openai}`); a comma is accepted too, for a value on its own line or in quotes.
Only providers isx manages are accepted (the parameter's pattern), since for any other isx would add nothing and the name would only look as if it had.

**Resolution order** (later overrides earlier): built-in YAML (`resources/tools/`) → user-defined YAML (`~/.config/incus-spawn/tools/`) → search paths → project-local (`.incus-spawn/tools/`).
A YAML tool with the same name replaces any earlier definition.
Two tool files declaring the same `name:` within one directory are a same-directory conflict, reported by `ToolDefLoader.conflicts()` and treated exactly like image conflicts (see the images section above).
The Java tools in `ToolDefLoader.CDI_TOOLS` are used as fallback when no YAML tool matches.

**Feature flags**: Tools can declare a `feature()` that gates them behind an opt-in `features` list in `~/.config/incus-spawn/config.yaml`.
A gated tool is excluded from build resolution, proxy registration and action resolution until the feature is enabled.
The `isx init` credential menu is deliberately *not* gated: a gated tool's credential is usually what the user needs to configure first, so hiding it until the feature is on is a deadlock (Pi with `provider: openai` hit exactly that).
`openai` (gating `codex`) was the first and so far only use; codex graduated to always-available once the flow was validated end to end, so no built-in tool is currently gated and the mechanism waits for the next experimental capability.
Enablement is purely the `features` list: the earlier "a configured `openai.apiKey` implicitly enables `openai`" rule existed so that graduating the flag couldn't break setups that predated it, and went away with the gate.

**A `files:` entry may merge into a JSON file** (#2347).
Without it an entry replaces the file whole, so a tool that only adds its own providers to Pi's `~/.pi/agent/models.json` deletes whatever another tool or an earlier layer put there, and which one survives depends on build order.
With `merge: json` the build reads the file, deep-merges the entry into it with jjq's `deepMerge` and writes the result back (`JsonFileMerge`).
Objects merge key by key, the entry's value wins anywhere else, and so an array is replaced, as jq's `*` does.
A file that is not there, or is empty as `touch` leaves one, is written as the entry stands, as `ClaudeSetup.mergeClaudeJson` treats `~/.claude.json`.
Any other file must hold a JSON object, or the build fails naming the tool and the path, without writing it.
The result is independent of build order only while every writer of the file merges: a tool that writes it whole still replaces what the others merged.
The file is written back as jjq prints it, so its formatting and the written form of some numbers change, and a lone surrogate escape reads as U+FFFD, as in every other read of a foreign file (`Jjq.parseForeign`).
The loader refuses a `merge:` other than `json`, and content that is not a JSON object once each declared `${param_*}` stands for a number (`ToolDefValidator.invalidFileMerges`).
The content is parsed again after substitution, since a parameter value holding a quote breaks it only then.
`merge:` enters `contentFingerprint()` only when set, so a tool without it keeps its fingerprint.
Chosen: JSON alone, arrays replaced.
Alternatives: appending arrays without duplicates or a per-entry choice, which no tool needs yet and which a later value of `merge:` can add.
YAML and TOML (starship's config has the same shape), which need a writer that keeps comments.
A provider seam in `PiSetup`, like `McpServerRegistration`, which fits Pi alone.
Why: a merge of JSON is the general mechanism the Pi case needs, it needs nothing in the guest, and an unknown value is refused, so a later format cannot silently fall back to replacing the file.

**A `files:` entry may set the file's mode** (#3287).
A tool's files are written after its `run` commands, so a `chmod` there finds no file, and a launcher script in `/usr/local/bin` would otherwise be written by a heredoc inside `run`, bypassing the delimiter `Container.writeFile` picks.
`mode:` is three octal digits with an optional leading 0, applied by `chmod` after the write and the `chown`; without it a file keeps the mode the write gives it.
The loader refuses any other form, so the setuid, setgid and sticky bits are refused (`ToolDefValidator.invalidFileModes`).
A `run` command can still set them as root, so this keeps the field to what it is for rather than closing a reach.
It also refuses a mode on a `merge: json` entry, since such an entry adds to a file another writer made, and its mode stays that writer's choice.
What this gives up is a mode for a merged file that the merge creates; a tool that needs one writes the file whole.
`mode:` enters `contentFingerprint()` only when set, so a tool without it keeps its fingerprint.

### Bob Shell session settings

`BobSetup` writes nonnegative `max-session-turns` values to `session.maxTurns` in `~/.bob/settings/settings.json`.
Bob Shell 2.1 reads this key and defaults to 100 turns.
Parameter resolution rejects negative values and tells the template author to use zero for unlimited turns.
isx multiplies `compression-threshold` by 100 for Bob's `session.compactionThresholdPercent`, which defaults to 90.
Parameter resolution also tells template authors to remove `checkpointing`, which Bob Shell 2.1 cannot read.

### GraalVM is Community Edition

The `graalvm` tool installs GraalVM Community Edition under `/opt`, with `native-image` on the path and `GRAALVM_HOME` set, so a template on isx alone can run native builds (#2719).
It also installs the packages a native build links against: `gcc`, `glibc-devel`, `zlib-devel` and `libstdc++-static`.
Its archive unpacks to a directory named with a build number the release gives nowhere else.
The tool links it to `/opt/graalvm`, and its YAML names the version only in the URLs and the description, which the upstream watch moves (item `graalvm`, design/upstream.md "The github-asset source type").
Chosen: Community Edition alone, with no parameter for the distribution.
Alternatives: Oracle GraalVM, which `incus-spawn-templates` installed from `gds.oracle.com`, under Oracle's GraalVM Free Terms and Conditions.
Mandrel, the distribution Quarkus's builder images use, which is built from Community Edition.
A `distribution` parameter, which nobody has asked for.
Why: Community Edition is under GPLv2 with the Classpath Exception and publishes a `.sha256` beside each archive, so the watch can move the pin by itself.
It gives up Oracle GraalVM's extra optimizations, such as profile-guided optimization; a template that wants them overrides the tool with a same-name file in `~/.config/incus-spawn/tools/`.

### The IntelliJ backend trusts every project

`idea-backend` writes `-Didea.trust.all.projects=true` into the backend's `idea64.vmoptions`, so Gateway never asks whether a repository is trusted (#2798).
The prompt guards against a project's build scripts running on open, which inside an instance protects nothing the agents there could not already reach: they run those scripts with full access.
The property is read by the platform's `TrustedProjects.isTrustedCheckDisabled`, checked in the backend `idea-backend.yaml` pinned when this was added, and is not a documented setting.
The upstream watch merges a backend bump by itself, so nothing checks that a newer backend still reads it; a person who sees the prompt again checks the property first.
The remote-dev launcher's own `REMOTE_DEV_TRUST_PROJECTS` variable does the same, but Gateway starts the backend over SSH, where a variable from a login script is not certain to reach it, while the vmoptions file is read on every start.

The line is written when the tool is installed, and nothing refreshes an inherited tool's vmoptions.
So a template whose parent installed `idea-backend` before this change keeps the prompt until that parent is rebuilt.

### The IntelliJ backend indexes the repositories whose prime asks

The first Gateway session in a new instance imports and indexes its project, which takes minutes on a large repository, and every branch of the template would pay it again (#2828).
`idea-backend` installs `idea-warm-up [dir]`, which runs the backend's own headless `remote-dev-server.sh warm-up`, and a repository opts in by listing it in its `prime`.
The indexes land in `~/.cache/JetBrains/<product>/`, where Gateway's backend reads them, so every branch starts with them through copy-on-write.
The connection is one command name beside the repository it applies to: isx learns nothing about IDEs, and the tool nothing about repositories.
A child template opts an inherited repository in with a path-only entry (design/git.md "One clone per destination").

Each run holds a `flock` on `/tmp/idea-warm-up.lock`, since repositories prime in parallel, and two IDE runs on one config directory conflict; it also keeps memory to one IDE at a time.
A warm-up waiting for the lock still holds the repository preparation slot its prime took (`RepoCloner.primeAndFinish`), so with several indexed repositories in one layer, the waiting ones leave fewer slots to that layer's other clones and primes.
That costs only build time, and taking the lock before the slot would need isx to know which commands index, which is what the command name keeps out of it.
The warm-up opens the project as Gateway would, so it writes the IDE's files (`.idea/`, `*.iml`) into the working tree, and every branch would start with them as untracked changes.
So the command adds to the clone's `.git/info/exclude` exactly the untracked paths the run added, anchored to the clone's root; what was untracked before stays shown, and nothing is excluded in another clone or in the repository's own `.gitignore`.
IDE files the repository tracks, such as a committed `.idea/misc.xml`, are not excluded: when the warm-up rewrites one, every branch starts with that change.
A path Git still quotes, one holding a double quote, a backslash or a control character, is not excluded either, so it shows as untracked in every branch.
Indexing is not free: it takes minutes and leaves hundreds of megabytes in the cache (docs/dev/PERFORMANCE-NOTES.md "The IntelliJ backend's warm-up of one repository"), and it downloads what the project's import needs, so it is a per-repository choice and never the tool's default.

Considered and not chosen: a tool parameter that indexes every repository of the chain, with no way to choose; one that lists repository paths, which must then be validated against the chain and go stale when a path changes; labels on repositories that tools select by, the most mechanism for a single use.

### Tools that cannot share an image

A tool lists under `conflicts:` the tools it cannot be installed beside, such as `docker` and `podman`, which both install the `docker` command and own `/run/docker.sock`.
Either side declaring it is enough (`ToolSetup.conflicts`).
`isx build` refuses a template whose chain holds both, ancestors included, before it creates anything (`BuildTools.conflictingTools`, `BuildCommand.reportConflictingTools`).
The template check reports the same pair as an error on `tools`.
Chosen: a declared list, checked over the whole chain.
Alternatives: letting dnf refuse the clashing packages, which fails only once the build has run for minutes, and names packages rather than tools.
A check that names `docker` and `podman` in code, which a tool file of a user's own could not use.
It gives up nothing a build could do: two tools that conflict never produced a working image.

### Docker comes from Docker's repository

The `docker` tool installs Docker Engine from Docker's own repository for Fedora, not Fedora's `moby-engine`.
Its definition writes that repository with `gpgcheck=1` and Docker's rpm signing key, which the definition holds, so dnf checks every Docker package against a key isx pinned, never one fetched at build time.
The key's fingerprint is the one Docker's install page publishes, and the definition names it.
Chosen: Docker's builds, which match Docker's documentation and release notes, as people who ask for Docker expect.
Alternatives: Fedora's `moby-engine` and `docker-compose`, which need no third-party repository and lag Docker's releases.
It gives up Fedora's packaging: the instance's `dnf upgrade` also takes Docker's updates from Docker's repository.

The tool installs `iptables-nft` first.
Docker's packages ask only for `iptables`, which dnf otherwise fills with `iptables-legacy`, and an Incus container cannot load the legacy `nat` table, so `dockerd` does not start.
`docker.socket` is enabled rather than `docker.service`, as podman's socket is, so an instance that never runs a container does not pay for the daemon.
That gives up containers with a restart policy coming back at boot: they start once something first connects to the socket.
Unlike rootful podman, Docker's `--privileged` needs no mask over `/dev/.incus-mounts` (design/instances.md "Container Configuration"): it was checked in an Incus container.
The tool has no rootless mode: agentuser reaches the system socket through the `docker` group.

## Tools declare the memory they need

A tool's `resources.memory` says how much memory it needs (#2355): `resident`, held for as long as the tool runs, and `peak`, needed on top of that for a short while, such as an index or `graalvm`'s native build.
Each is a size, or `{ parameter: <name>, plus: <size> }` for a need that is one of the tool's settings, such as `idea-backend`'s heap.
Every figure comes from a measurement recorded in docs/dev/PERFORMANCE-NOTES.md "Memory a template's tools need".
The loader refuses a size it cannot read, and a parameter the tool does not declare or whose default is missing or not a size (`ResourcesConverter`, `ToolDefValidator.invalidResources`).

The template's figure is the guest's own baseline, every tool's `resident` and the largest single `peak` (`MemoryNeed`).
Each tool counts once over the whole chain, with the parameters of the nearest layer that sets it up (`BuildTools.memoryNeed`).
Every build stamps it as `user.incus-spawn.memory-need`, JSON naming each tool's share, and a build from a parent removes a stamp its own chain no longer has.
Every copy keeps the stamp, so a branch of a branch is told the same.
The declaration enters `contentFingerprint()` only when set, so a changed figure asks for the rebuild that stamps it, and a tool without one keeps its fingerprint.

A branch reads the stamp from the source `BranchFlow.preflight` already read (`defaultsFor`), so it loads no definition and makes no request for it.
A VM's default RAM is the default, or the figure rounded up to a whole GiB when that is more, at most `ResourceLimits.VM_MEMORY_SHARE` of the host's RAM (`ResourceLimits.defaultVmMemoryLimit(long)`).
A host whose RAM cannot be read gets no raise, since there is no share to cap it at.
A VM build is sized the same way before its first start, since a tool's build steps run under it.
A container's limit is a ceiling on most of the host's RAM (design/instances.md "A container's ceiling is most of the host's RAM, and it may swap"), so it is not raised.
When the memory given is below the figure, by an explicit `--memory` or a default the host held lower, one warning names the tools that ask for the most and the `--memory` to pass, and says the figure is an estimate.

Chosen: a resident and a peak amount per tool, summed with the largest peak, computed at build and stamped.
Alternatives: one number per tool, summed, which over-warns where short bursts do not coincide, so people learn to ignore it.
Computing at branch from the definitions, which puts a definition load on the branch path.
An expression in the value (`${param_memory}+1g`), a small language to parse and document for one tool.
Why: the figure is a property of the build, so it is worked out once where the definitions are loaded, and read at no cost where latency matters.
It gives up the case where two tools burst at once, which is why the warning says it is an estimate.

A project-local definition, a source built with one, or an untrusted lineage gets the warning but never the raise: a cloned repository's template must not claim most of the host's RAM by itself.
Not covered: the memory free on the host while several instances run, which the container's real shortage is, and which costs a round trip on macOS.

## A directory is pushed as one tar stream

A build pushes whole directories into a container: an extracted tool archive such as a JDK (`YamlToolSetup.extractOnHostAndPush`), each skill (`SkillInstaller`) and each `copy`-mode host resource (`HostResourceSetup`).
Each used to be a request per directory and an unpooled POST per file, so a JDK took hundreds of sequential round trips (#3020).
Now `IncusApi` sends the tree as one tar archive to the stdin of one exec, which runs GNU tar in the guest (`IncusApi.TAR_EXTRACT`).
`TarStream` writes the archive in Java as the exec reads it, in the pax format, so it needs no temporary file, no host `tar` and none of GNU and BSD tar's differences.
The guest's tar makes every file root's, keeps the archive's modes, and leaves a directory already at the target as it was, a symlink to a directory included.
A tree of hundreds of files is pushed three to eighteen times faster as a stream (docs/dev/PERFORMANCE-NOTES.md "A directory push as one tar stream").

The push still goes a file at a time in four cases.
A tree with fewer entries than `IncusApi.TAR_MIN_ENTRIES` costs less that way than an exec's post, socket handshakes and wait.
A stopped container cannot run an exec but still takes file requests.
A guest without GNU tar exits with the script's own code before reading the archive (`IncusApi.NO_GNU_TAR`).
For the rest of that isx run, the guest's next trees go a file at a time without asking again, until isx runs any other command there, which may have installed tar.
isx's base image does not install `tar`, so a build gets the stream only once a layer or a tool, such as `graalvm`, has installed it.
A file whose size changed after the tree was listed, such as a log a host program is writing, cannot go in at the length its header declared, so the whole tree is pushed again a file at a time (`TarStream.SizeChanged`).
A build then copies the file as it is at that moment, whatever the tree's size.

A push fails when tar exits with an error, which it reports with tar's own message.
It fails when a host file cannot be read, even if tar then read a complete archive, since the exec's stdin forwarder does not report a read error.
And it fails when tar ended before the archive was read to its end.

Symlinks keep the meaning each caller gave them.
A tool archive's and a skill's are pushed as symlinks, as the in-guest extraction and a VM's mount-and-copy keep them (`TarStream.Links.KEEP`).
The host never reads the file such a link names, so a crafted archive's link to a file of the host's user does not bring that file into the instance.
A host resource's file links are followed, as a person copying their dotfiles expects, and its directory links become empty directories, both as the per-file push made them (`FOLLOW_FILES`).
Pushed a file at a time, a link replaces a path the guest already holds only when Incus refused it because that path exists; any other refusal fails the push and removes nothing.
A project-local template's links are confined to its project beforehand (design/host-resources.md "Project-local templates are confined to their project").

Chosen: one tar stream, written in Java, into GNU tar in the guest.
Alternatives: the host's `tar` through a child process, which differs between GNU and BSD and costs a process per push.
A temporary archive pushed as one file and extracted in the guest, which writes the tree twice on the host and once more in the guest.
A disk device and a copy in the guest, as VMs use, which costs a device attach and a mount wait for each push.
Why: a stream of the tree costs one exec whatever its size and writes nothing on the host.
It gives up the per-file push's independence from the guest's tools, which the fallback keeps for a guest without GNU tar.

## A tool archive is unpacked on the host within limits

A YAML tool's archive is unpacked on the host, by the host's own `tar` or `unzip`, before its files go into the instance.
A project-local tool names that archive too, so whoever wrote a cloned repository chooses what the host unpacks.
A small archive can unpack to far more than it weighs, and without a limit it could fill the host's disk.
isx therefore stops the build when one archive unpacks to more files or bytes than `YamlToolSetup.MAX_EXTRACTED_ENTRIES` or `MAX_EXTRACTED_BYTES`, and deletes what it had unpacked.

isx counts the files on disk, not what the archive's headers declare (`YamlToolSetup.ExtractedSize`).
It counts a few times a second while `tar` or `unzip` runs, and stops that process once a limit is passed.
It counts once more at the end, so an archive over a limit never reaches the instance.
It refuses an archive that leaves anything it cannot count, such as a path too long for Java to open, which `tar` can still write.
A file with holes counts at its full length, and a file with several names counts once for each, since a container receives them that way.

`tar` refuses by itself to write outside the staging directory, through a `..` name or through a link, and `unzip` keeps a `..` name inside it.
isx relies on them for that.
A link that points outside the archive is kept as a link, as "A directory is pushed as one tar stream" says: a JDK whose `cacerts` links to the instance's own store needs it.
isx refuses an archive that holds a FIFO or another special file, which no tool needs and a push cannot send.

Chosen: the host's `tar` and `unzip`, with isx counting what they write.
Alternative: read every entry in Java first, and unpack zips in Java.
Why: a second reader of the format must agree with `tar` on every header, and where the two differ a crafted archive passes the limits or a valid one is refused.
It would also need its own decompressor for each format, and macOS ships no `xz` command.
It gives up an exact limit while the archive unpacks: what `tar` writes between two counts can pass the limit until isx deletes it.
It also refuses a legitimate tool above a limit.
Such a tool downloads and unpacks its archive in a `run` step, inside the instance, which works in a container and in a VM alike.

## A desktop over the terminal

The optional `wldk` tool uses the shell's existing terminal stream for both Kitty graphics and input.
Unlike `--gui`, it needs no device or socket from the host, so a branch can run it airgapped.
The upstream project ships no release binaries yet.
Cargo builds a fixed revision with its lockfile as the instance user, not root.
The upstream watch does not track this commit.
Until upstream publishes releases, update the revision by hand after checking the new lockfile and testing both kinds of window in an airgapped branch.
The tool uses two DNF transactions without weak dependencies so it does not pull in optional drivers or change how other tools install packages.
It installs the desktop first, then compares installed package names and architectures before and after adding the compiler tools.
Ignoring versions keeps upgrades to existing packages out of the removal list.
After discarding the private Cargo cache, it asks RPM to erase only the additions in one dependency-checked transaction.
DNF removal could also take packages from the parent template.

wldk presents one virtual monitor.
Nesting labwc on that monitor gives dialogs and other windows a window manager, and Xwayland runs beside native Wayland clients.
The pixman renderer works without a GPU.
`wldk env` names the outer monitor, so a second shell using that display would bypass the window manager.
The branch must not have a host Wayland profile because the shell in foot would restore the host display.
The private D-Bus session starts before labwc, so its activation environment must switch to the inner displays before the first application starts.
The session bus also needs labwc’s desktop name so the portal can select its backend.
The labwc startup script records the inner displays, session bus address, session type and desktop name in the private session directory.
The last two let applications such as Chromium choose Wayland from a second shell just as they would inside foot.
The launcher reads them as data and passes the command and its arguments directly to `exec`.

## YAML tools vs a full plugin system (Packer, Ansible, etc.)
We evaluated Packer (null builder + shell provisioner) and Ansible but rejected both.
Packer's null builder is just indirection over what Java already does, and Ansible adds a Python dependency and playbook complexity for what amounts to "install some packages and run some scripts."
YAML tool definitions give 90% of the flexibility with zero dependencies.
Java `ToolSetup` implementations remain available as an escape hatch for tools that need programmatic logic (reading host config, conditional branching).

## Hardcoded built-in tool list vs classpath scanning
Built-in YAML tools are loaded from a hardcoded list of filenames rather than scanning the classpath.
This is a deliberate choice: Quarkus native image compilation makes classpath directory listing unreliable, and the list only changes when a developer adds a built-in tool (at which point they also update the loader).
User-defined tools in `.incus-spawn/tools/` are discovered via filesystem scanning.

## Host Repo Refresh

Builds never fetch into or create user working checkouts for acceleration (#1395).
`GitPreparation` reads matching checkouts as object sources and reconciles against the real remote in owned staging.
Explicit `isx update-all` still uses `HostRepoRefresh` to fetch linked checkouts; its existing managed-shallow depth policy remains intact.
Every host Git command that talks to a remote runs through `GitProcess` (#1343).
It is non-interactive: `GIT_TERMINAL_PROMPT=0` and stdin `/dev/null`.
It also leads a session of its own (`OwnSession`, see design/macos-and-vms.md "The macOS VM outlives whatever started it"), so a build's first Ctrl+C, which may be a copy, reaches isx alone (#1425); only `update-all`'s Git, which no second Ctrl+C guards, stays there, where the first one stops it.
It runs Git through `Subprocess` (design/host-processes.md), which writes Git's `--progress` output as it comes into a bounded tail.
The tail keeps the last `GitProcess.TAIL_LINES` lines of up to `GitProcess.MAX_LINE` characters, with terminal escapes, control characters and URL credentials removed, since a remote's text reaches the terminal.
A `\r` alone ends a progress update; `\r\n`, as ssh ends its messages, ends a whole line that the tail keeps.
A stopped Git reports the tail as it was when the stop began (design/host-processes.md "Host processes go through Subprocess"), and a line it left unended, such as a prompt it stalled on, is part of that tail.
SSH never prompts, in a build (decided on #1403) or in `update-all` (#1410).
isx inserts `-o BatchMode=yes` right after the `ssh` of the command Git would run, in Git's order (`GIT_SSH_COMMAND`, else `core.sshCommand`, else `GIT_SSH`), where a later `-o BatchMode=no` or a trailing comment cannot undo it, or uses plain `ssh -o BatchMode=yes`.
`update-all` fetches in the user's checkout, so that repository's own `core.sshCommand` applies; a build runs Git in isx's own repository, so only the user's global one does.
Where the option cannot go (`GIT_SSH`, a wrapper or plink, a command isx could not read), `SSH_ASKPASS_REQUIRE=force` with `SSH_ASKPASS=false` makes OpenSSH 8.4 and later ask a program that gives no answer instead of the terminal.
isx sets those two for every case.
OpenSSH before 8.4 ignores them, so there a wrapper or `GIT_SSH` can still prompt until the stall budget ends it.
isx also sets an empty `GIT_ASKPASS`, which ends Git's own askpass chain (`GIT_ASKPASS`, `core.askPass`, `SSH_ASKPASS`) before any dialog.
The failure note says which of these isx did, and to which command.
Local preparation steps use no SSH and skip reading `core.sshCommand`.
A failure keeps isx's words apart from Git's (`GitCommandException.details()`).
isx's reason comes first, then, for a failure a prompt would have answered, what isx did and what to set up.
For a credential Git could not get over HTTPS, that advice names the GitHub CLI where it can help, by `gh auth status --hostname` for the host in Git's message.
A logged-in `gh` gets `gh auth setup-git`, with `--hostname` for a host other than github.com.
For github.com, a `gh` that is not logged in gets `gh auth login` first.
Otherwise, including when `gh` is missing or takes over 10 seconds, the note just says to configure a credential helper.
`gh` runs only after such a failure, so it costs a successful fetch nothing.
isx does not use a template's GitHub account for these host fetches: host-side Git authenticates as the user, and a checkout is shared by every template naming its URL.
Then comes `Git's output:`, with each of Git's lines quoted as `| …` and URL credentials scrubbed, an HTTP(S) URL's whole userinfo included.
isx's own text, such as a reason it stopped Git or could not run it, never goes under that header.
The exception message names only the Git command, never its URL or output.
The calling thread polls instead of reading, so it can stop Git at any time.
It stops a transfer that exceeds the `git-transfer:` total limit, or that stalls for the stall budget: no output, no I/O (`/proc/<pid>/io`, sockets included, on Linux), and less than 5% of a CPU across Git and its live helpers between samples, a second or more apart.
Any change in CPU time is not enough: an idle `git-remote-http` polls curl and gains a clock tick a minute while its server sends no data.
Usage is kept per process, so a helper that exits neither looks like work nor takes the others' usage with it.
Silence alone is not a stall, since resolving deltas or writing a pack is quiet but busy, and a server that is still building a pack sends keepalives; where CPU times are unavailable only the total limit applies.
On macOS the JDK reports CPU time only for its own process, so the tree's CPU times come from `ps -o pid=,time=` instead.
There are no I/O counters there, so a server that builds a pack for longer than the stall budget, sending only keepalives and no progress, is taken for a stall.
On a stop or an interrupt it sends Git and every helper it started a SIGTERM, so Git can remove its temporary packs and locks, then a SIGKILL after two seconds; it waits (bounded) for them to exit, and stops waiting for a helper that still holds the pipe.
`update-all` shows each fetch's elapsed time and latest progress line live, or a "Still fetching" line every 30s off a terminal; a stopped fetch is the usual non-fatal warning and leaves the checkout as it was.
A clone it stops is deleted, since an incomplete clone is no checkout.
`--skip-git-refresh` remains accepted by builds as a compatibility no-op.
Checkout discovery and instance push/pull linking still use `host-paths` and `repo-paths`.
Discovery narrows same-named checkouts to those with a remote matching the URL (`GitRemoteUtils.resolveHostRepoPath`).
A checkout only lends objects, so a lookup that fails (still ambiguous, unreadable) drops the checkout and keeps the preparation from the remote; the build warns with the repo's name why its checkout was not used (#1933).

## A repo's remotes

A shared template clones the upstream project, and each person wants a remote for their own fork beside it (#343).
A `repos:` entry's `remote:` renames the clone's own remote, `origin` by default, and `remotes:` adds others, each spelled out in full.
Both are set up in the clone's own exec, right after the clone and before its prime, so a prime can use them (`RepoRemotes.cloneScript`).
An added remote is never fetched by isx, so a fork that does not exist yet cannot fail a build.
It is marked `skipFetchAll`, so the `git fetch --all` that `isx update-all` runs skips it too.
A URL must be an HTTPS, SSH or Git network URL (`GitPreparation.isRemoteUrl`), never a path or a remote helper, though isx does not fetch it either.
`remote:` is refused on a `host-source` entry, whose clone keeps no remote, while `remotes:` adds to it.

The one placeholder is `{github.login}`, the login of the instance's GitHub account.
A remote that names it is not added at clone time, since a fork of the wrong account must never be the name a person pushes to.
Each build writes the whole chain's such remotes to `/etc/isx/repo-remotes` (`RepoRemotes.recordScript`), then asks GitHub for the login through the proxy and fills them in (`GhSetup.githubLogin`, `RepoRemotes.fillScript`).
`GhSetup.rebakeForAccount` fills them again whenever the instance's GitHub account changes (`isx account set`, `isx branch --account`), so they follow the account as the Git identity does.
That costs one exec on that path, since the fill reads the record itself, and nothing on a plain start.
The login comes from the identity's own lookup, so GitHub is asked again only when `config.yaml` fixes both the name and the email.
Without a login (no gh tool, or an account with no token) the remotes' URLs keep the placeholder, which names no repository, so they never go on naming another account's fork, and the build warns.
A re-point whose identity lookup fails puts the placeholder back too, before it fails, and the next re-point that succeeds fills it in again.
A re-point whose identity `config.yaml` fixes needs only the login from GitHub, so when that lookup fails it puts the placeholder back and warns, and does not fail (#2396).
A re-point whose fill itself fails warns and completes, as a build does, so its identity stamp is written and later starts do not re-derive again.
The remote is kept rather than removed, since removing it drops every branch's tracking of it, which a `git push -u` to the fork set up.
A build whose login lookup fails, or whose fill fails, adds the remotes with the placeholder URL, warns and does not fail: the remote is optional, and a template whose `config.yaml` identity needs no lookup must not fail on one (#2396).
A move to a GitHub account with no token re-derives nothing, as it does not for the commit identity either (`AccountSelection.needsRederive` wants an identity to move to), so such a remote keeps the previous account's login until a move to an account with a token.
No push can succeed meanwhile, since the account has no token to send.
The fill sets every recorded remote's URL, so a URL a person changed by hand on one is replaced at the next fill.
The record is a guest file rather than a stamp, so a copy inherits it with the clones it describes, and a clone a person deleted is skipped.

isx does not create forks.
Creating a repository on GitHub with a person's credential is an outward action no build should take on its own, and the template stays shareable without it.
Instead, a template that declares a `{github.login}` remote names it in the agent instructions as the agent's fork, with how to check it exists (`gh repo view`) and create it (`gh repo fork`), for when the agent is asked to push.
What this gives up: a person pushing by hand runs `gh repo fork` once.

A per-user default in `config.yaml`, applying remotes to every declared repo of every template, is not in this step.
It waits for what people need after template-level remotes, since remote names are a personal preference.

## Build Flow

**`buildFromScratch` (root image, no parent):**
1. Import and create the build instance from the base image (pre-baked with agentuser, systemd-networkd, service masks)
2. Configure security (`raw.idmap`, `security.idmap.size`, nesting, syscall interception on Linux, no capability dropping) and attach `/dev/net/tun` before the first start — *skipped for VMs*
3. Attach boot-time devices (DNF cache, host resources) and start once; for a container this avoids a second boot and a second rootfs idmap shift, and `raw.idmap` is already in effect for host resources (docs/dev/PERFORMANCE-NOTES.md "A container build from scratch boots once")
4. Prepare container for package install (tmpfiles overrides, temporary DHCP network config, man dirs), wait for systemd, then clear the units that failed during boot — *skipped for VMs*
5. Install trust anchors: MITM proxy CA and, when `host-ca: { propagate: true }`, host CA certs — each as `isx-<sha256>.crt`; a container installs them while it is still getting its DHCP address, before step 6 waits for it
6. Wait for container IPv4, configure DNS (disable systemd-resolved, point at Incus bridge gateway), and verify network
7. Upgrade system packages
8. Install image-defined packages via dnf
9. Install image-defined tools (resolved from YAML/Java)
10. Clone declared repos (with reference optimization — see below)
11. Configure terminal title (`PROMPT_COMMAND` in `.bashrc` sets `isx:<hostname>`)
12. Pre-trust cloned repo directories in `.claude.json`, `.codex/config.toml` and Antigravity CLI's `settings.json` (when the corresponding tool is in the chain)
13. Write the agent instructions (`/etc/isx/agent-instructions.md`, linked into each agent's location) — see below
14. Clean caches (dnf, /tmp)
15. Tag metadata (version, SHA, definition fingerprint, CA fingerprint, build source), stop

Claude Code and Codex trust is restored for repositories from the whole template chain after all tool setup finishes, in both build paths.
Reconfiguring either tool in a child layer rewrites its config, so trusting only that layer's repositories would lose the parent's pre-approvals.
Each reads its config with one exec, `Container.readIfPresent`, which exits `Container.ABSENT` when nothing is there, so finding the file and reading it cost one guest round trip rather than two.

Claude Code asks at launch whether to keep a lower autocompact default (#3052), unless its first run was less than an hour ago or `lowerAutoWindowAskedOf` in `~/.claude.json` lists the account or device.
A build that runs `claude` (a `claude mcp add` of `McpServerRegistration` or a tool's `run_as_user`) makes the device ID and starts that hour, so every instance branched an hour later would ask on its first launch.
So after the last such run both build paths list the build's device ID there (`GuestProvisioning.markClaudeAutocompactNoticeShown`), which keeps the new default as dismissing the notice does.
Claude Code may still say once, in one line of a session's output, that it compacts sooner, since the mark does not record that line as shown.
A template whose build never ran `claude` has no device ID, and the first `claude` command in an instance makes one and starts the hour.
A Claude Code session that runs a request within that hour marks the device itself.
On an instance branched with `--mcp-client`, the start registers the server by editing `~/.claude.json`, not by running `claude` (`McpClientRegistration`), unless the file is laid out otherwise; then the start's own `claude mcp add-json` starts the hour, so an instance first opened more than an hour later still asks once.
An account that Claude Code knows by its account ID is keyed by that ID, which no build can know, so such an instance may still ask once.

Codex's footer renders a custom permission profile's name verbatim (verified with stock Codex 0.162.1).
The built-in tool selects a profile named `Running unconstrained in isx [version] [container]`, granting root filesystem writes and network access with approvals disabled, and `web_search = "live"` restores the live search a custom profile would otherwise lose.
Its login script refreshes only that name after `isx-env.sh`, so clones display their own identity while preserving custom footer fields and user-selected permissions.

Pi's footer gets the same message from an extension, since Pi has no status-line command (`PiSetup.STATUS_EXTENSION`).
It sets an extension status, the footer's third line, from `ISX_VERSION` and `ISX_CONTAINER` read when Pi starts, so no login script is needed.
The file is root-owned at `/etc/isx/pi/isx-status.ts`, beside the other isx files, and the user settings' `extensions` entry loads it.
Dropping it into `~/.pi/agent/extensions/` was rejected: that directory is the user's, as `~/.pi/agent/AGENTS.md` is.
`PiSetup` writes `defaultThinkingLevel` only when the template sets `effort`, so a template without one follows Pi's own default as the other agents do (#2548).
`ClaudeSetup`'s `model` accepts Claude Code's aliases (`opus`, `sonnet`, `haiku`, `fable`, `best`, `opusplan`, `opus[1m]`, `sonnet[1m]`, `fable[1m]`) alongside `claude-*` IDs, and `effort` keys `modelSettings` in `~/.claude/settings.json` by the configured value (#2534, #2548).
Probed on Claude Code 2.1.331, an alias key applies to the model that alias selects on the active provider, while a canonical entry saved later by `/effort` takes precedence.

**VM-specific build behavior:**

When `type` is `vm` (set in the definition or via `--type`), `buildFromScratch` applies the entire ancestor tool/package chain from YAML definitions alone.
Parent Incus instances are not needed.
So container parent rebuilds are skipped when a type change is detected in `buildChain`.
Additional differences:

- **Base image**: uses `vm_image_url` (pre-baked VM qcow2) when available, falls back to a stock Incus VM image otherwise
- **Disk expansion**: runs `growpart` + `resize2fs`/`xfs_growfs` before package install (both for pre-baked images that ship at 10G and the final build which defaults to 100G).
  The partition is the root's mount source, its disk comes from `lsblk` and its number from its name, so it grows on virtio-scsi (`sda`), virtio-blk (`vda`) and NVMe alike.
- **Root disk on virtio-blk**: `prepareVmBuild` sets `io.bus=virtio-blk` on the root in the one write it makes, and branches copy the device (#1255).
  The base VM image's own kernel has no virtio-scsi, Incus's default; the stock Fedora kernel builds virtio-blk in, so an image built from it boots on either.
  Per random read at queue depth 1, virtio-blk measured 12 µs less than virtio-scsi on both pools, significant on `dir` and within noise on btrfs (#810, docs/dev/PERFORMANCE-NOTES.md "VM root disk: bus and host cache mode").
  isx sets no `io.cache`, so Incus runs the disk on `writeback` on btrfs and ZFS and on `none` on `dir`; NVMe and other cache modes were measured and set aside (design/macos-and-vms.md "An NVMe or host-cached root disk").
- **Security config**: container-specific security settings (raw.idmap, nesting, setxattr interception) are skipped — VMs have their own kernel and don't need them
- **Guest SELinux pinned to `disabled`** (#842): the VM base image ships no SELinux policy and a filesystem nothing ever labelled, but ordinary packages pull the policy in (`perl` -> `selinux-policy-targeted`), and its `%post` writes `SELINUX=enforcing`.
  The build still succeeds, because the policy only loads on the *next* boot, where it denies the incus-agent's vsock `listen` and the instance is unreachable.
  Relabelling does not help: the agent runs from tmpfs as `init_t`, which the targeted policy never allows to listen on a vsock socket.
  So both build paths call `disableGuestSelinux` before any package install, writing `SELINUX=disabled` to `/etc/selinux/config`, or rewriting an existing `SELINUX=` line.
  The rewrite cannot rescue a parent that already says `enforcing`: its copy boots enforcing and the agent is unreachable before the step runs.
  Such a parent was built by an older isx, so `isImageOutdated` makes `buildChain` rebuild it through the fixed path first.
  That `%post` only writes the file when it is missing or empty, so the seeded file survives every later install, in the template and in its branches.
  `assertGuestSelinuxNotEnforcing` then fails the build if anything set the file back to `enforcing`, so the failure cannot ship silently.
- **Waiting for the agent** (#844, #953): `IncusClient.waitForReady` is the one wait for "the instance answers exec", for builds and branches alike.
  A VM gets 120s rather than a container's 30s, since firmware, kernel, systemd and on a first boot cloud-init all come before its incus-agent.
  Every caller passes the known `MachineType`: builds pass `activeBuild.machineType()`, branches and VM-only code pass `MachineType.VM`, and callers on existing instances pass `incus.machineType(name)`.
  A fallback no-arg overload still learns the type from the status GET that follows a failed probe.
  But callers should not rely on it.
  Incus may return a non-exception failure (`exit 0` with an error on stdout, as observed for VMs whose agent is booting) that bypasses the detection and applies the 30s container timeout.
  Both timeouts are configurable via `ready-timeouts:` in config.yaml (see `ReadyTimeoutsConfig`):
  ```yaml
  ready-timeouts:
    container: 60s
    vm: 3m
  ```
  Durations use the same format as `artifact-cache:` (`30s`, `2m`, `5m`); unset values keep the built-in defaults.
  While a VM waits, its console log (`GET /1.0/instances/<n>/console`, what `incus console --show-log` prints) is checked every 2s for the agent failing (`VmAgentFailure`: `Failed to start incus-agent`, or an `avc: denied` for `comm="incus-agent"`).
  Once such a line appears the agent gets 20s to recover through systemd's restart, then the wait fails with those lines quoted instead of running out the full budget.
  Reading that endpoint is not destructive: Incus drains QEMU's ring buffer into a log file and returns the whole file, which it also serves once the VM has stopped.
  Incus rotates that file to `.old` on every start, so an earlier boot's agent failure cannot cut a later wait short.
  A failure names the VM and its agent, never "Container", and points at the whole console log, which it first saves on the host (`VmAgentFailure.save`, to `~/.local/state/incus-spawn/console-logs/<n>.log`, overwritten by the next failure).
  It used to name `incus console <n> --show-log`, which the macOS host has no CLI to run (#1139); isx already reads the log over the API, so saving it does the step for the user.
  A log that cannot be read or written is not named.
  The wait does not print anything itself: its callers already show a step line for it, and the TUI calls it too.
  A VM is probed with exec far less often while its state reports the agent disconnected (#954).
  Each iteration first reads `GET /1.0/instances/<n>/state`, whose `processes` Incus reports as -1 until the agent connects -- the moment exec starts working -- and the exec probe, a POST plus WebSockets that almost always fails until then (and leaves `broken pipe` lines in the guest journal), runs on every poll only once `processes >= 0`, and otherwise only at the safety interval below.
  The same read's `status` catches a VM that died.
  Exec stays the authority.
  `processes` says the daemon reached the agent, and every caller needs exec next.
  So the wait still ends only on a probe that ran -- exit 0 *and* `ready` on stdout, because exit 0 alone has been seen from a probe that never reached the agent.
  The gate opens once and stays open, so an agent that restarts later is handled exactly as before, and a state without `processes` opens it at once, degrading to plain exec probing rather than waiting out the budget.
  `processes` is not proof the other way either: Incus also reports -1 when its own state query to a connected agent fails, so while the gate is shut exec still gets one probe every 5s (`ReadyTimeouts.gatedProbeInterval`).
  A wrong -1 then costs at most that much, rather than a healthy VM timing out, and a boot still makes a handful of probes instead of one per poll.
  Containers are never gated: their first probe usually answers, and a state read would be a round trip added to the branch path.
  The budget, the console fail-fast and the messages are the same either way; the gate changes only what is polled inside them.
  Each probe runs within a limit, through `IncusClient.shellExecWithin`, and so does each run of a branch's setup script (`pollUntilReadyOutput`).
  The budget is checked only between probes, so without that limit a guest whose agent took the exec and never ended it would hold `isx shell`, `isx start`, a branch, a build and VM recovery for good.
  Root in the guest can do that by replacing `/bin/sh`, and an agent that is wedged after it accepts an exec does it too.
  A probe killed at its limit, or given up on after the kill, did not answer, and the wait goes on or ends with its usual message.
  So does a probe that prints more than `IncusClient.GUEST_OUTPUT_BYTES`.
  A bare probe, `echo ready`, gets what is left of the budget, at least `IncusClient.PROBE_FLOOR` and at most `PROBE_CEILING`.
  The floor keeps the last probe from being killed before a guest that answers can, and the ceiling lets a wait whose probe hangs still probe again, read the console and take the agent's shorter grace.
  A probe that runs the secret's delivery gets at least `IncusClient.READY_SCRIPT_LIMIT`, the delivery's own limit (design/accounts.md "A guest cannot hold the shell's execs").
  A run of a branch's setup script gets that and every wait the script makes itself, for the address and for each tool's ready check (`RuntimeSetup.setupRunLimit`).
  Each tool's ready wait runs under `timeout`, so a check that is itself slow cannot carry the script past that limit (`RuntimeSetup.TOOL_READY_WAIT`).
  So a guest that answers just before the budget ends still has its script run to the end, as it did before the limit.
  The address check alone decides whether a run of the setup script succeeded, since a tool not ready in time does not fail it.
  A run whose address never came up ends there, before any tool's ready wait, and is tried again while the wait lasts, so a tool's wait neither turns it into an answer nor delays the retry.
  In exchange, a branch whose address never comes up pins no host keys, whatever its tools, and warns that its setup may not be complete.
  What this gives up: a guest that blocks the script holds its caller for that limit past the budget, instead of forever.
  A probe that runs a script has no ceiling, so a VM whose agent takes that probe and hangs is not caught early by the console check.
  When a branch's setup does not finish, its warning says how long the branch waited, which can be longer than `RuntimeSetup.SETUP_WAIT_SECONDS`.
- **A VM Incus stopped while it started is started once more** (#2675): Incus 6.23 has been seen to kill a healthy VM milliseconds into its start, about once in 150 VM starts.
  It loses its QEMU monitor's event stream, takes that for the VM dying and sends QEMU `quit` (`reason=disconnect` in the incusd journal).
  What tells this apart from a guest that died is the VM's QEMU monitor log, `qemu.qmp.log`, which Incus rotates at every start: its first `SHUTDOWN` event has the reason `host-qmp-quit`.
  A guest that panicked or powered off shuts down first with `guest-panic` or `guest-shutdown`, and only then is QEMU told to quit.
  The console log cannot tell them apart.
  Incus 6.23 appends to `console.log` only when someone reads the console while the VM runs, and `onStop` does not drain it, so a guest that printed in the 2 s since isx last read it reads as silent.
  So `waitForReady` throws `HostSideStartFailure` only for a VM that reads `Stopped` and whose monitor log's first shutdown is `host-qmp-quit`, whatever its console shows.
  An `Error` VM is never retried: Incus reports it when the QEMU process is alive but does not answer, so a plain start cannot follow.
  The monitor log is read only after a death, so a start that succeeds costs no request for it.
  The wait does not own the start, so it decides no policy.
  `HostSideStart.retryOnce` wraps the wait in each path that owns a start, and is given that path's own start to run again: a build's (`BuildCommand.awaitBuildReady`), `isx project` and `isx update-all`'s, a branch's, and `InstanceLifecycle.startForUse` and `restartForUse`.
  The last two start it again as `startForUse` does, inside `ProxyOnlyAcl.explaining` and taking a start whose answer was lost for what it did (`runsAnyway`).
  It warns that Incus stopped the VM while it was starting, starts it again and waits once more, and a second such stop is reported as before.
  The failed start already consumed `volatile.apply_template`, so a plain start can follow it.
  It does not follow at once (#3438): the VM reads `Stopped` before Incus has torn the failed start down, and it unmounts the config drive and removes the tap a moment later.
  A start that landed in that teardown once left a QEMU process Incus had lost (`Failed to get VM process ID` with `pid=0`).
  So the start again waits until the VM reads `Stopped` and the host shows neither a QEMU process nor a device mount for it, read from `/proc` without privilege (`LeftoverVm.Host`), for at most `HostSideStart.SETTLE_LIMIT_MS`.
  A status Incus does not give counts as not stopped.
  When the wait runs out, isx warns naming the QEMU process and its `sudo kill`, or the mount, and starts the VM again all the same.
  On a Mac the host shows neither, so there it waits for the status alone.
  What it gives up: a retry waits as long as the teardown takes, up to `HostSideStart.SETTLE_LIMIT_MS` when a leftover stays mounted, with one status read per look.
- **A VM process Incus lost refuses the build it would fail** (#3438): such a QEMU runs as `nobody` and holds its instance's config drive mount open, so every later start under that name fails with "device or resource busy".
  A build starts every VM under `<template>-rebuilding`, so one lost process failed every build of that template, and left one more failed build each time.
  So `BuildCommand.reportLeftoverVm`, run first by `reportStrandedStorage`, refuses a build, `isx project create` or a template update when a QEMU process names that build name and Incus does not run it.
  It looks twice, `LeftoverVm.SECOND_LOOK_MS` apart and asking Incus each time, since Incus mounts the devices and starts QEMU before it reports the VM running.
  A QEMU counts only when Incus started it, by its `-readconfig /run/incus/<name>/qemu.conf`, so a libvirt VM is never named.
  An instance of another Incus project (`<project>_<name>` on disk) is never named, an instance whose status Incus does not give is not either, and neither is the VM of another isx's build of the same template, even between its starts.
  It asks Incus nothing when the host shows no such process.
  Only root can signal the process, so the refusal names it and `sudo kill <pid>`; isx runs neither.
  A mount alone does not refuse: Incus clears a stale mount at the next start, and refused that build only while a process held it open.
  A launch that fails on a busy device directory all the same gets a `Cause:` line naming the process, or, when the host shows none, a `find` over `/proc` for every process with its working directory or an open file under the mount.
  It never suggests `fuser -m`, which names every process on the filesystem the mount's source lies on, often the host's root filesystem.
  `isx doctor` reports both kinds of leftover for every instance Incus does not run, but not a running build's (`DoctorCommand.leftoverVms`).
  A Mac runs no VM instances ([macos-and-vms.md](macos-and-vms.md) "No VM instances or KVM passthrough on macOS, yet"), so it has no such leftover, and its host shows none.
  What it gives up: a person's `incus stop --force` in the first seconds of a start writes the same reason, so isx starts that VM again, and says so.
  `VmAgentRecovery`'s restart is not wrapped: it is already a recovery, limited to one per boot by the boot it stamps, which a retry would replace.
- **A failed VM build's report is a VM's** (#2675): the diagnostics say `VM status` and `QEMU monitor log` rather than a container's labels, and quote the monitor log, `qemu.qmp.log`.
  Status and machine type come from one `GET /1.0/instances/<n>`.
  They say whether the console log is empty, could not be read, or where it was saved (`VmAgentFailure.save`), and never take an empty one for a guest that printed nothing.
  A stopped VM whose monitor log's first shutdown is `host-qmp-quit` fills the `Cause:` line: the VM was stopped from the host, not by its guest, so unless a person stopped it, running the build again should work.
  The pool and memory lines stay notes beside it.
  The whole monitor log is saved beside the report as `build-failures/<template>.qmp.log`, scrubbed as the report is, and the report names it.
  A failure without one deletes the copy an earlier failure saved, so it never passes for the new report's.
  Incus keeps its own copy under the build's temporary name, which the kept `-failed-build` instance no longer answers to.
- **Recovering an unresponsive agent** (#843): when `isx shell`, `isx run` or the TUI find a running VM whose agent does not answer, `VmAgentRecovery.restartForAgent` decides whether to restart it.
  A restart recovers an agent that merely wedged.
  But it is a cold boot that kills the guest's work, and it cannot help an agent that fails to start on this image.
  That boot fails identically, and restarting unconditionally cycled such a VM on every attempt.
  So it restarts only when nothing says that is futile, and at most once per boot.
  The agent is probed through a caught exec, since Incus refuses the exec outright when the agent is down.
  If this boot's console log holds a `VmAgentFailure` line that systemd has not since followed with `Started incus-agent` (`VmAgentFailure.unrecoveredLines`, which `waitForReady` uses too, so a failure the agent recovered from never cuts a wait short), the agent gets `waitForReady`'s restart grace and then those lines are reported instead of restarting (the log is rotated at every start, so they belong to this boot; systemd prints unit status there only during boot, so the two kinds of line are ordered comparably).
  Otherwise it restarts and stamps the new boot's QEMU pid (`IncusClient.pid`, from `GET /state`, fresh at every start) as `user.incus-spawn.agent-restart-boot`, before the wait so a boot whose agent never comes up is recorded however the wait ends.
  An agent unresponsive on the stamped boot is reported, pointing at the saved console log and the restart-anyway hint (`incus restart --force` on Linux, the TUI's Shift+F7 on macOS, which has no incus CLI).
  Any other boot, one the user started or a guest reboot, gets its one restart, so no stamp ever needs clearing, not even on a copy.
  Both callers reach it through `InstanceLifecycle.ensureReady`, the one "start it, or recover its agent" step before a shell.
  The guest is asked to shut down first (ACPI, which needs no agent, 15s) and powered off only if it ignores that.
- **Tool downloads**: large file pushes over vsock are slow, so `YamlToolSetup` uses a mount-and-copy strategy for both extracted archive and downloaded files exposed via `destination_file`.
  An archive is extracted on the host into a directory beside the download cache (`DownloadCache.stagingDirectory`), never into the host's `/tmp`.
  On Fedora `/tmp` is a tmpfs, so an IDE or a JDK of a few GB extracted there would sit in the host's memory until the copy ends.
  A file exposed by `destination_file` is staged in such a directory as a hard link to the cached file, which writes no second copy of it.
  It is copied instead when the staging's `chmod -R a+rX` would change the cached file's mode, which a link shares.
  What runs in the guest after the archive or the mount arrives (the directory, the extraction or the copy, the permissions and the links) is one checked `sh -c` with every path quoted, so a failed step fails the build and a path with a space or a quote stays one word.
  With `extract_in_container`, that script removes the pushed archive on exit, whether or not `tar` succeeded.
  Its permissions step leaves the mount points below the extraction directory alone, since `chmod -R` fails on a read-only host resource mounted there (`YamlToolSetup.readableOutsideMounts`).
  With `extract_in_container`, a container's archive is pushed and decompressed by the guest's `tar`, which is the slow step; the faster routes measured, and what each would cost, are in docs/dev/PERFORMANCE-NOTES.md "What a large tool install waits for (issues #3173, #3230)".
  A push to a container needs the directory before it, so a pushed `destination_file` or host-extracted archive gets a checked `mkdir` before the push and its permissions or links in a second checked exec after it.

None of this applies to `type: kvm`, which builds a **container**: `effectiveMachineType()` returns `MachineType.CONTAINER` for `kvm`, since `BuildCommand.InstanceType` maps both `container` and `kvm` to `MachineType.CONTAINER`.
The type is stamped as the template's `instance-mode`, and `isx branch` then passes the host's `/dev/kvm` (and `/dev/vhost-vsock`) in as `unix-char` devices (`KvmPassthrough`) so the branch can run VMs itself; `--no-kvm` opts a branch out.
A project-local template's branches get them only with `--kvm` ([host-resources.md](host-resources.md) "Project-local templates are confined to their project").
A device node can only be handed to a container, which is why `kvm` is a container type.

**`buildFromParent` (derived image):**
1. Copy parent image, start, wait for network
2. Install image-defined packages via dnf (deduplicated — see below)
3. Install image-defined tools (with transitive `requires` resolution)
4. Install skills, clone declared repos, pre-trust repo directories
5. Write the agent instructions (`/etc/isx/agent-instructions.md`, linked into each agent's location) — see below
6. Clean caches
7. Tag metadata, stop

**A running build takes two Ctrl+C** (#1415).
A terminal can send Ctrl+C for Ctrl+Shift+C, its copy shortcut: ptyxis does when no text is selected, and on a non-Latin keyboard layout.
isx then gets the same SIGINT and cannot tell a copy from an interrupt, so copying a line of the output ended a long build.
While a build instance exists and isx is at a terminal, `BuildInterrupt` takes the first SIGINT as a warning to press it again, and a second within five seconds goes to the handler that was there before.
So an interrupt still ends the process with a failure report, and outside a build, at a prompt before it starts and off a terminal, Ctrl+C acts at once.
An interrupt can fail the build twice at once, since the build's own exec fails too.
So the first of the hook and the build's thread to claim the failure reports it and keeps the instance, and the other says nothing (`BuildCommand.FailureHandling`, #3137).
The hook waits up to `FAILURE_HANDLING_WAIT` for a failure the build's thread claimed, so the exit does not cut its keeping short.
A wedged Incus cannot hold the exit longer, and the hook then warns that the build may be left under either name.
The build's thread likewise waits for a failure the hook claimed, so a run of several templates does not start the next one while the hook still reports and keeps this one.
Git preparing a repository runs in a session of its own (`GitProcess`, #1425), out of the terminal's process group, so the first Ctrl+C does not reach it either.
So do the `tar`, `unzip` and `chmod` that tool setup runs on the host (`YamlToolSetup`).
Out of that group, the Ctrl+C that does end isx no longer stops them, so `OwnSession.start` has a shutdown hook stop them and their helpers, SIGTERM then SIGKILL, as `GitProcess` does after a stall, in one bounded pass (a process even SIGKILL cannot end, on a hung mount, must not hold the exit), and stops at once one that a still-running build thread starts meanwhile; a SIGKILL of isx leaves them to finish alone.
Turning off the terminal's own SIGINT (`stty -isig`) and reading Ctrl+C from stdin was rejected: the bytes are just as ambiguous, and a crash would leave the terminal without Ctrl+C.

## Guest flushes in a template build

A template build runs its package installs without the guest's flushes, since a failed build is thrown away and a template is copied only once it is built (#2861).
This is meant for the people whose builds are slowest: on an old laptop's disk, a template build is where most of the preparation time goes.
On emulated SATA and poor disks, dropping them roughly halved a cold `tpl-java` chain in a container with the pool straight on the device, and the saving was all in the dnf steps (docs/dev/PERFORMANCE-NOTES.md "Guest flushes during a whole template build, on emulated slow disks").
On a fast PCIe NVMe it saves a fraction of a second per dnf transaction (docs/dev/PERFORMANCE-NOTES.md "Guest flushes during a template build, on a fast NVMe").
So each result holds for its own disk, and a laptop's lies between them or beyond the poor one.
The emulated rows include the test host's own slow flushes: with no delay and no cap added, dropping them still saved 55 s of the chain on the second run's nested host, so a real SATA disk may save less or more (docs/dev/PERFORMANCE-NOTES.md "The baseline, a loop-file pool, and a second run").
The slow-disk rows were emulated with dm-delay and a throughput cap.
Containers ran on both disks with the pool straight on the device and on a loop file, and VMs on the SATA disk with the pool on a loop file.
There a VM build saved a quarter of its chain, 250 s, against two thirds of a container's (docs/dev/PERFORMANCE-NOTES.md "VM builds, and `sata` under a loop-file pool").
Every slow-disk row ran in a Fedora VM nested in an isx VM on one Ryzen 9 workstation with a PCIe 5 NVMe, so a VM row's build ran a further level down, and its size holds for that stack alone.
**On a Mac the rule saved nothing measurable:** a whole `tpl-java` chain took 21.2 s with it and 21.1 s without, on an Apple internal SSD.
Its dnf steps saved about 2 s, but setting the preload up and slower starts of a template from its parent, for a reason not measured, took that back (docs/dev/PERFORMANCE-NOTES.md "A whole template build on a Mac").
That is the fast-disk result again, not a case against the rule: what it is for is a slow disk, and a Mac with one has not been measured.
On the poor disk, a loop-file pool more than doubled what the flushes cost.
The bench's pool file sat on ext4 and had Incus's default mount options, not the `noatime,commit=300,compress=zstd:1` that `isx init` sets, so a pool `isx init` made may differ (design/storage.md "How the pool is backed").

`GuestFlushes` does it.
Before the build's first dnf transaction, it installs Fedora's `libeatmydata` when the guest lacks it, and sets `environment.LD_PRELOAD` on the build instance.
Every command isx runs in the instance as root from then on gets the library, tool setup scripts included.
A container's init and the services it started do not, and neither does a command run as the user through `su -`, which starts from a clean environment, so the build's clones keep their flushes.
The bench preloaded the library into the container's init and services as well, so this may save a little less than it measured.
A build that runs no dnf transaction, such as a layer with no packages, does not install the library at all.
When the library cannot be installed, the build goes on with its flushes and says so in a note.

The commands run as the user are left with their flushes, because they make almost none (#3366).
An npm install of 672 MiB and a Maven `dependency:go-offline` of 398 MiB made no flush call at all, and opened no file for synchronous writes (docs/dev/PERFORMANCE-NOTES.md "Flushes of a build's user-run steps").
A clone made three, and Git's flushes were measured to cost a large clone well under a second on most disks, and about 6 s on the poorest (docs/dev/PERFORMANCE-NOTES.md "Git clones on the same disks").
`su` itself flushes three times as it starts, but it runs as root, so the preload already reaches it.
So passing the library on through `su -` would skip none of these primes' flushes, only a clone's three.
It would cost what the preload costs a step: a project's own programs started with a library they did not ask for, `LD_PRELOAD` in what a prime may save of its environment, and a daemon a prime leaves running with the library loaded.
For the same reason a layer with no packages but a prime does not install the library.
A prime that does flush, such as one that sets up a database, keeps its flushes too.

The build's last command in the guest gives the flushes back.
It unsets the key, removes the library and the copy dnf cached of it when this build installed it, and flushes the guest's filesystem from a new command, without the preload: `sync -f /` in a container, which reaches the pool's filesystem, and `sync` in a VM, whose kernel then flushes its disks.
A failure of either fails the build, so a template never keeps the preload, and never counts as built with writes that may not be on the disk.
A failed build kept as an instance has the key taken off too, since a person may use it.
The library stays when the template's chain or its tools name it in any form: by name, arch, version, glob, path or provide.
It is removed with `rpm -e`, which leaves it in place when a package installed later needs it, where `dnf remove` would remove that package too.
dnf installs it without weak dependencies, since its weak dependency, the `eatmydata` script, needs it and so would keep it.

`isx update-all` and `isx project update` drop the guest's flushes the same way, from their `dnf update` on (#3207).
As in a build, every command isx runs in the update's copy as root from then until the flushes come back skips them: the `dnf update`, npm's global update, root's run of `isx-trust` after the prime commands and the `/tmp` cleanup.
The update's commands run as the user through `su -`, its `git fetch`, prime commands and a project's pre-build, start from a clean environment and keep their flushes.
The reason holds for them too: an update runs in a copy that replaces the template only once every step succeeded, so a failed update is thrown away (design/accounts.md "An update builds a new template").
Once every step succeeded, the update's last command in the guest before its credential cleanup gives the flushes back, as a build's does.
A failed update's copy is deleted with its preload, never kept as an instance a person uses.
One whose delete fails stays under the build's temporary name, which listings hide, until the next update deletes it.
The library goes when the update installed it, since the template it copied did not have it.
What an update saves depends on how many packages its `dnf update` touches, which has not been measured.

The proposal was a `sync -f` on the pool after the build's stop, which the bench measured at under a tenth of a second.
isx runs as the user, who cannot open the pool's mount, and on macOS the pool is inside the Incus VM, so the flush runs inside the guest before the stop instead.
It flushes the same writes through the same filesystem.
The stop's own writes come from programs that run without the preload, so they flush as they do today.

A build's Git clones keep their flushes.
A clone flushes only its pack files, three `fsync` calls.
On the emulated disks, dropping them saved a clone of a 614 MiB repository well under a second in three of four rows, and about 6 s on the poor disk with the pool straight on it (docs/dev/PERFORMANCE-NOTES.md "Git clones on the same disks").
That row's runs spread widely, and the same disk with the pool on a loop file saved 0.6 s.
That row alone passed the bar of several seconds per build, and the same disk on a loop file did not repeat it, so `core.fsync=none` is not set for the build's clones.
A template that clones several large repositories adds up their savings, and is the case to measure before revisiting this.

## A container's root is mounted `noatime`

A branch is a snapshot of its template, so with the root `relatime` the first read of each file after a branch writes a new read time into the branch (#2860).
A VM's image mounts its root `noatime` in `/etc/fstab`, and isx asks for a container's root to be remounted the same way before its init runs.
So both kinds of instance read alike where the host allows the remount (a refused one leaves the root `relatime`, see below).
Incus mounts a container's root itself, idmapped and `relatime`, whatever options the host's pool has, so the host's `noatime` does not reach it.
liblxc's idmapped mount clears the atime flags it cloned when none were asked for, which leaves `relatime`.
On emulated slow disks the remount saved a branch's first build 5 to 10 MiB of pool writes, and no build time that the bench could measure (docs/dev/PERFORMANCE-NOTES.md "A branch's first reads under `relatime` and `noatime`, on emulated slow disks").

The build's `raw.lxc` for a container holds a liblxc mount hook beside `lxc.cap.drop =` (`BuildCommand.CONTAINER_RAW_LXC`), written in the one write both build paths make before the first boot (#3026).
The hook runs `mount -o remount,bind,noatime` on the root with the host's `sh` and `mount`, after liblxc mounted the root and before the guest's init starts.
The bind remount changes only this mount's flags; a plain remount fails on the idmapped root.
A branch gets the value from the copy, so the branch and start paths make no request for it, and it holds on every start, a host reboot that Incus restarts included.

Why a hook and not a unit in the guest: systemd reads its own unit files before any unit runs, and those reads came to about 250 of the 359 files a boot reads.
With the hook a boot gave no file a new read time and wrote 3.7 MiB to the pool, against 8.2 MiB with #3023's unit, as much as with no remount at all (docs/dev/PERFORMANCE-NOTES.md "A container's boot under a guest unit and a mount hook for `noatime`").
The hook also leaves nothing in the guest, needs neither systemd nor a `mount` there, and cannot leave systemd `degraded`.
A unit's remount is refused in a container of a nested Incus whose outer root is still `relatime`, which fails the unit; the hook's is refused too, and the start goes on.
Two other forms were tried on a real Incus and rejected.
An `lxc.hook.start` runs from the guest's files, and liblxc refuses the start unless its whole value names one program there, so it could only call a script isx writes into the guest.
`lxc.rootfs.options = idmap=container,noatime` does work, since Incus loads `raw.lxc` after setting its own options, but it repeats Incus's `idmap=container`; a nested Incus that shifts its root instead then fails every start.

What it gives up:
- About 4 ms per container start, the host running `sh` and `mount` once.
- A hook that fails would refuse the start, so it ends in `|| true`; a refused remount then leaves the root `relatime` and nothing reports it, which CI's real boots check.
- `raw.lxc` is one value, so a second writer of it would drop the hook and the capability line together (`.claude/rules/incus.md`).
- A file's read time no longer moves when the file is read; what that changes for a person, and how a template undoes it, are in docs/FEDORA.md "The root is mounted `noatime`".
- It lives on the instance, so a container built before this change keeps `relatime` until its template is rebuilt with `isx build`: `isx update-all` and `isx project update` keep the `raw.lxc` the template had.

## A template with no definition here is never rebuilt

A built template keeps living after its definition leaves scope: renaming its `name:`, deleting its file, or leaving the project that holds it (#2057).
It stays listed in the TUI, and branchable, from the definitions its `build-source` stamp holds.
`isx build` refuses to rebuild it, though (Sanne: "if the definition doesn't exist, how can we rebuild it?").
The stamp is the definition as it was, chain and repos included, so a rebuild from it brought back what no file says any more, silently and stamped again.
There is no override flag: a template worth rebuilding is one whose definition is restored, or built under its new name.

`MissingDefinition` says why there is none, from the file the stamp records and the definitions loaded.
If a loaded definition comes from that same file, the template was renamed, and the new name is given.
If the file exists but is not loaded, it is out of scope, such as another project's `.incus-spawn/`, and the build is run from there.
Otherwise it is gone, and so is a built-in this isx no longer ships.
The check is one `stat` and no Incus request.
A stamp that holds no definition of the instance's own name is a branch's, so the instance is not a template.

The refusal names the file and the reason, with any unknown name given beside it, and isx does not build any template.
The TUI marks the row `◌`, says the reason on the context line and under the details' `Source:`, disables the build menu's rebuild of it, and leaves it out of the out-of-sync count.
`isx doctor` reports each one, as a warning when renamed or gone and as a note when out of scope.
The TUI remembers which definitions it took from stamps since the last full reload, since a light refresh merges into the same map and must not list them as loaded.
Warning and building anyway was the first design, and rejected: the build is the one path that writes a stamp's definition back into an image.
Matching a rename by content (same `parent:`, similar fields) was rejected too, as it guesses wrong between siblings; the same file is exact.
`isx templates list` stays a list of definitions, so it does not list these.

## Agent Context File

Every build regenerates a short always-loaded primer for agents running inside the box.
Generation happens once per build, in both `buildFromScratch` and `buildFromParent`, and in each path after all layer work is finished.
So it sees the fully resolved image (every ancestor's tools and repos) rather than one layer at a time, and the repos it lists have actually been cloned by the time it is written.
Do not move the call earlier to sit beside `writeEnvFile`: in `buildFromParent` that is before `cloneRepos`.
Content comes from `AgentContextGenerator` (module `common`), a pure function that `GuestProvisioning.writeAgentContext()` feeds and writes — the same split as `EnvResolver`/`writeEnvFile`, and the reason the whole format is unit-testable without Incus.

**Stored once, linked into each agent's location** (#1788).
`AgentInstructions` writes the primer to one file, `/etc/isx/agent-instructions.md`, root-owned and 0644.
Each installed tool declares where its agent reads it with `ToolSetup.environmentContextPath`, so no tool is matched by name.
A location outside `/home/agentuser` is a hardlink to that file, so every agent reads the same inode.
`ClaudeSetup` declares `/etc/claude-code/CLAUDE.md`, so a template without the `claude` tool has no managed policy.
`PiSetup` declares `/AGENTS.md`, and `OpencodeSetup` the same file.
One script does all of it in one exec, and records the locations in `/etc/isx/agent-instructions.paths`.

What a hardlink needs, and how each is met:
- **One filesystem.**
  A mount can put a location on another filesystem, where `ln` fails; that location gets a copy instead.
- **One owner and mode.**
  All links share them, so only root-owned system locations are links.
  A location in the home is the user's own copy, owned by `agentuser`, since a root-owned file there would be one the user cannot edit.
- **Nothing writes through a link.**
  A tool that wrote its file in place would change every agent's copy, Claude's managed policy included.
  So would a person editing one with `sudo`; the user docs say so, and the next build restores them.
  Claude Code never writes its managed policy and Pi never writes `AGENTS.md`.
  Gemini's memory tool writes to its global file (`getGlobalMemoryFilePath`), which is one reason Gemini's location is a copy.
- **Every build relinks.**
  The new content is a new inode, renamed over the store, and every location is linked to it again.
  A location a tool replaced with its own file is relinked rather than left stale.
- **Stale locations go.**
  Before relinking, a recorded location no tool declares any more is removed if isx wrote it: a link to the store, or a file starting with `AgentContextGenerator.HEADING`.
  Builds before the record wrote `/etc/claude-code/CLAUDE.md` and `/AGENTS.md` unconditionally, so those two are always checked the same way, as is Gemini's old `~/.gemini/GEMINI.md`.
  A file a template put there itself, under any other first line, is kept.
- **Images keep their links.**
  A copy-on-write copy keeps the inode, and `incus publish` keeps the link count, both checked on a real Incus.
  A VM build runs the same script in the guest, on its own disk.

For images containing `gemini-cli`, the same content is also written to `GeminiSetup.CONTEXT_PATH` (`/home/agentuser/.gemini/extensions/isx/GEMINI.md`) and owned by `agentuser`.
Gemini CLI has no system context layer: it reads the user's `~/.gemini/GEMINI.md`, the workspace's ancestors and every active extension's context file (#1784).
So the instructions go to an extension of isx's own, whose manifest `GeminiSetup` writes, and the user's global file stays theirs.
Rejected: `GEMINI_SYSTEM_MD` replaces Gemini's whole system prompt, and a system `context.includeDirectories` widens the workspace.
Gemini ranks extension context above the global file on a conflict, as Claude Code ranks its managed policy.
Unlike the global file, which goes into the system instruction, extension context arrives in the session's first user message, so a compressed long session may summarize it.
Both build paths regenerate it after resolving the whole template chain, including when Gemini is inherited without reconfiguration.
Project context files are untouched and `context.fileName` stays unset.
Images containing `pi` get the same content in `PiSetup.CONTEXT_PATH` (`/AGENTS.md`), owned by root.
Pi has no system-wide layer like Claude Code's managed policy.
It loads `AGENTS.md` from its agent directory (`~/.pi/agent`) and from every directory between its working directory and the root.
So the root's file reaches every Pi session, while the user's `~/.pi/agent/AGENTS.md` stays theirs and loads before it.
The agent directory was rejected for the same reason Claude Code's user layer was: isx would overwrite a file the user owns.
Pi links to the store, not to `/etc/claude-code/CLAUDE.md`, so it depends neither on the `claude` tool nor on where Claude Code keeps its managed policy.
opencode finds the root's `AGENTS.md` by itself only outside a Git worktree, since it walks up no further than the worktree's root.
So its settings name `/AGENTS.md` in `instructions`, and a template with both Pi and opencode keeps one file.
The user's `~/.config/opencode/AGENTS.md` stays theirs.

Images containing `codex` get the instructions in `CodexSetup.REQUIREMENTS_PATH` (`/etc/codex/requirements.toml`), root-owned and 0644 (#1783).
Codex reads no Markdown outside the user's `~/.codex/AGENTS.md`, which isx must not write.
Its system requirements layer is the analogue of Claude Code's managed policy: `additional_developer_instructions` there is sent as a developer message of its own, beside the user's instructions, in the TUI and `codex exec` alike.
The rejected alternative, `developer_instructions` in `/etc/codex/config.toml`, is the lowest config layer, so a user's own value would replace it.
TOML cannot be a link to the store, so `ToolSetup.renderEnvironmentContext` lets a tool render its own file, which `AgentInstructions` writes in place.
It starts with `AgentContextGenerator.HEADING`, a TOML comment, so stale cleanup treats it like a link.
The value is a multi-line basic string with every quote, backslash and control character escaped, so an agent note cannot end it early.
A requirements file can also hold a template's own policy, such as allowed sandbox modes, so a non-empty one under another first line is kept and the build warns.
Codex refuses to load any config whose managed instructions pass 10,000 estimated tokens, so instructions above `MAX_INSTRUCTIONS_BYTES` fail the build rather than leave Codex unable to start.
The MCP Codex runner still sends its primer from the store, since an older Codex inherited from a parent image may not read the requirement.

**Why the managed-policy layer for Claude Code.**
That path is Claude Code's *managed policy* memory location on Linux: it loads ahead of the user layer (`~/.claude/CLAUDE.md`) and the project layer (`./CLAUDE.md`), all layers concatenate rather than override, and it cannot be suppressed via `claudeMdExcludes`.
Writing there means isx never merges with, prepends to, or overwrites a file a user or a template owns — no marker blocks and no read-modify-write logic, which the obvious alternative (generating into the user layer) would have required.
It also sits beside the `managed-settings.json` and `statusline.sh` that `ClaudeSetup` already owns in that directory, and root ownership is correct, so no `chown` is needed.

**What goes in it.**
One test governs every line: *would omitting it cause a wrong action?*
That admits four framework-level facts (passwordless sudo, so a missing tool gets installed rather than worked around; credentials for proxied services are held by the proxy rather than stored in the box, so they are not worth hunting for (stated in exactly those terms — `host-resources` can mount real credentials in, so a blanket "there are no credentials here" would be false for some templates); autonomy is for investigation, not for scope or outward-facing action such as opening a PR unbidden; and the "already installed / already cloned" lists, which stop an agent re-running `dnf install` or `git clone` for things the template already provides).
It excludes anything the agent would treat identically whether or not it was told — template descriptions, env vars already exported into every login shell via `/etc/profile.d/isx-env.sh`, and host-resource mount semantics.

**Names and paths, never descriptions.**
`ImageDef.contentFingerprint()` covers tool names and repo url/path, so those cannot drift away from the built image.
`description` is deliberately *not* fingerprinted (editing one must not trigger rebuilds), so rendering it could assert something that stopped being true.
`agent_note` *is* fingerprinted on both `ImageDef` and `ToolDef`, because a stale warning baked into an image is worse than an extra rebuild.

**`agent_note` vs `skills`.**
Notes are for always-true constraints and traps that must be known *before* the first relevant action; procedures belong in `skills`, which load on demand when the model recognizes a matching task.
Both are declarable on a tool as well as an image, so they travel with the tool into every template that installs it.
`mvnd` is the worked example.
The note is what gets it reached for at all (the name alone does not say what it is for), and a skill would carry the procedure without spending context in sessions that never build anything.
Tool skills are installed by `installSkills` alongside the image's, deduplicated against them, and bare names resolve against the *tool's* `skills.repo`, since the tool reaches templates that have never heard of its catalog.
Most tools declare neither.

**A tool's own skills are pinned to its release** (#2354).
A skill describes the commands of one release, so a skill read from a moving branch can describe flags the pinned binary does not have, and two hosts could build different skills from one tool file.
A `skills` block may therefore name `ref` (a tag), `commit` (the commit ID the tag names) and `path` (the directory holding `<name>/SKILL.md`), and its bare names are then read at that commit (`PinnedSkills`).
The commit ID is the publisher's own name for the content, and anyone can re-derive it from the tag with `git ls-remote`.
On a cache miss the tag is read too, and a tag that has moved fails the build instead of changing what it installs.
Every file is downloaded at the commit, never at the tag, and its Git blob ID is checked against the commit's tree.
That trusts GitHub to serve the commit's tree faithfully, the same trust the release downloads' checksums already place in it.
What it gives up: no publisher states a checksum for the skills, so a bump is a pin a person reviews, as with `jasolo`.
The host cache is keyed by commit, so it is immutable and asks nothing once warm.
Each skill is installed as its whole directory, so a `references/` folder its `SKILL.md` links to arrives too, and a re-pin removes the old directory first, so a dropped file does not linger.
A tree entry that is a symlink, a submodule or a path with `.` or `..` is refused, as is a file over 8 MiB or a pack over 64 MiB.
One skill name from two different pins in one layer fails the build, rather than letting the later one silently win.
Unpinned GitHub catalogs track `main` or `master` and revalidate the branch ref with its ETag.
The build reads the tree and each file at the same commit, so a push during installation cannot mix revisions.
If the ref or its tree cannot be fetched, the build can reuse the previously cached commit and tree together.
The tree ID keys each downloaded directory so a build can reuse a complete skill with its supporting files.
Categories organize a catalog while each agent installs by name, so discovery rejects two paths with the same name.

Alternatives that lost.
Skills from the tool's release archive would share the binary's checksum, but rgctl's tarball holds only the binary and pinchtab ships bare binaries.
A `sha256` over GitHub's generated source archive breaks whenever GitHub regenerates it, which it does not promise against.
Running the tool's own installer writes into the home where the build does not see it, and an agent added in a later layer gets nothing.
A registration pass per agent, as `McpServerRegistration` does for MCP servers, is not needed: Codex, Pi, opencode, Gemini CLI and Copilot read `~/.agents/skills` themselves, and Claude Code reads it through its `~/.claude/skills` link.
Antigravity CLI reads global skills only from `~/.gemini/config/skills`, so `AntigravitySetup` makes that a link too, and `SkillInstaller` repairs it, for an agy an older build installed, whenever a layer installs skills (#2472).
A folder already there holds agy's or the user's skills, so each is copied into the shared directory first unless isx installed one of its name, and a failed copy removes nothing.
Slash commands stay out of scope, since every agent lays them out differently.

A local skill source of a project-local template or tool is read by the host, so it is confined to its project on real paths, symlinks included, as host-resources are (`HostResourceSetup.confinedSkillSource`).
The pinned cache lives beside the unpinned one (`skills-pinned/`), never inside it, so a pinned build only trusts content fetched for a verified release.

**Package deduplication**: Before installing packages, the build walks the parent chain and collects all packages from ancestor images and their tools.
These are subtracted from the current image's package list so derived images only install what's new.
The build logs both the count being installed and the count already present in ancestors.

**DNF cache sharing**: During the builds and `isx update-all` updates of trusted templates, a persistent cache is mounted into the stopped build or update copy at `/var/cache/libdnf5` so downloaded RPMs and metadata are reused across them.
Without it, `isx update-all` re-downloaded the same updates for every template in a chain and left each template's own copy of `/var/cache/libdnf5` baked into its rootfs.
The volume also keeps metadata that has gone stale, which a discarded update's copy used to take with it, so an update whose `dnf update` fails clears the metadata and retries once with `--refresh`, as a build's dnf steps do.
It does not retry once the rpm transaction began, since the retry could find nothing left to do and publish half-updated packages.
An update removes the device whatever its attach reported, since Incus may have applied a request whose answer was lost.
When the running copy refuses the removal, the update tries again once the copy is stopped, and it is discarded only if that fails too: a template with the device would pass it on to every branch.
An untrusted template never gets the volume (#3744): a service that a cloned project's setup installed runs as root from the instance's boot, and could delete or alter the metadata and packages that every later trusted build reads.
dnf's package signature check would refuse a forged package, but altered metadata could fail another template's build or hide an update from it.
A build is untrusted here when its chain has a project-local template, when it installs a project-local tool, or when its parent is untrusted (`BuildCommand.runsProjectCode`, `DnfCacheDevice.allowedFor`).
An update by `isx update-all` is untrusted when its template is, or when a project-local definition of that name supplies its primes, and `isx project create` and `isx project update` always are.
Each of them marks its instance `dnf-cache-withheld` before it starts, and removes the device in the same write if it was copied with one, as from a failed build.
Every copy keeps the mark: the image still holds what the project's code left, though its definitions may all be trusted.
What this gives up: each build and update of such a template downloads its metadata and packages again.
A second volume for untrusted templates would have kept most of the speed, but would have let one project disturb another, and needed its own cleanup and `isx doctor` support.
A template that a project-local tool was installed in before the mark existed is not known as untrusted until it is built again.
On every platform the cache is a custom Incus storage volume (`dnf-cache`) on the CoW pool, which works for both instance types: containers get a bind mount, VMs get it over virtiofs.
VMs are included because each VM build otherwise re-downloads the full repo metadata on its first dnf run (~20s).
The volume is attached before the build instance starts (`attachDnfCache`; see design/host-resources.md "Devices are attached before start"), which keeps it out of a VM's 8 hotplug slots.
It also means incus-agent has mounted it before the first exec, so no dnf run can race an asynchronous hot-plug mount and fill the image's own cache dir.
The volume is an idmapped mount (`security.shifted=true`, `DnfCacheDevice.VOLUME_CONFIG`), so each container sees its files under its own ID mapping (#2817).
Without it Incus rewrites the files' ownership for the one container that mounts them.
It then refuses to start a container whose mapping differs while another still holds the volume, a stopped failed build included, and a full `isx build` failed on its first template.
A volume an older isx created gets the setting at the next build's attach, and Incus maps its files back to the host's IDs at their first idmapped mount, so the cache is kept.
When Incus refuses that change, because a running instance holds the volume, the build goes on without the cache and says why.
Incus accepts the setting on a host that cannot idmap the mount and fails only the start.
So a start that Incus fails on the cache device removes the device and starts once more without it (`InstanceLifecycle.startInstance`, `DnfCacheDevice.failedStart`), and any other start failure stands.
What this gives up: on such a host every build starts twice and runs without the cache, with a warning each time.
A failed or interrupted build kept for inspection tries the device's removal again once it is stopped, and its warning says when it still holds the cache, since `isx clean dnf` cannot delete the volume while it does.
`isx doctor` names every instance the volume's `used_by` lists, with the device's removal as its fix, which checks again for a build first (`DoctorCommand.dnfCacheHolders`, #2849).
It leaves out a `<template>-rebuilding` instance while `TemplateLock.building` is held for its template, since that is a build in progress.
Its probe takes the lock for an instant, so a build starting in that instant is refused as if another were under way; doctor is run by a person, so that is rare.
The package **install/upgrade** paths (and the VM rootfs dependency install, which runs only when `growpart`/`resize2fs`/`xfs_growfs` are missing: the prebaked VM image ships them, and a no-op dnf install still costs seconds of metadata loading) use `--setopt=keepcache=true` so downloaded RPMs persist, `--setopt=metadata_expire=3600` (1 hour) so repeated builds within that window skip metadata downloads, and `--setopt=max_parallel_downloads` (scaled to `CpuInfo.logicalCores()`, capped at dnf's practical max of 20) to parallelize the download phase.
The rpm transaction itself is serial.
These shared flags are added by `BuildProgress.dnfCommand(...)`, the fixed ones from `DNF_STATIC_OPTS`.
A build also passes `tsflags=nodocs`, but a template update does not (`dnfUpdateCommand`): upgrading a package without its docs deletes the ones a project's pre-build installed, and installing it again does not bring them back.
Repo-management calls that download nothing (`dnf copr enable`, `dnf clean`) run plain `dnf` — the cache/download flags don't apply to them.
`dnf copr` is a dnf5 plugin isx's base images do not ship (stock Fedora does), so a layer that enables a COPR repo first installs `dnf5-command(copr)` through `dnfCommand(...)` (#1736).
An `rpm -q --whatprovides` check skips that install when the plugin is present, since a no-op dnf install still costs seconds of metadata loading.
It asks for the plugin of the dnf that runs (`dnf5-command(copr)` when `dnf5` is on the path, dnf4's `dnf-command(copr)` otherwise): a package can pull `dnf-plugins-core` into a dnf5 guest, whose `dnf copr` still fails.
The cache device is unmounted before the final cleanup step so the image stays small.
For VMs, `unmountDnfCache` unmounts inside the guest before removing the device (the agent would otherwise tear the mount down asynchronously).
`cleanCaches` skips `dnf clean`/`rm -rf` of the cache dir while it is still a mount point, since cleaning through a live mount would wipe the shared volume for every later build.
`isx clean cache` wipes the cache by deleting the storage volume (via `IncusClient.deleteStorageVolume`).
It lists the volume with the host cache directories, and deletes it only on the same confirmation, as `isx clean all` does (#1627).
`isx clean dnf` deletes the volume alone, and `isx clean pool` asks about it as one of its categories.
The volume is automatically recreated by the next build.

**DNF failure recovery**: All DNF install/upgrade commands are wrapped in `runDnf()`, which retries once on any failure.
It runs `dnf clean metadata` to clear potentially stale repo data, then retries with `--refresh` to force fresh metadata from a (potentially different) mirror.
This handles transient mirror issues like packages appearing in metadata before their signatures are available, without requiring manual intervention.

**DNF output**: dnf steps are one live step (`stepStart`, a `stepProgress` detail read on every frame, `stepDone`), drawn like every other step, rather than streaming dnf's verbose per-package output to the terminal, keeping isx's own warnings and caveats visible instead of scrolling off in a flood.
Install/upgrade (`runDnf`) stream dnf's output through a parser instead of echoing it: dnf5's non-TTY output emits one `[N/M] <action> <package>` line per completed step in both the download and transaction phases.
So the spinner shows live "N/M — current package" feedback parsed from dnf's own progress lines.
(dnf has no dedicated single-line progress mode; `--quiet` would suppress exactly those lines, so parsing the native output is the only way to get live feedback.) dnf's non-TTY column truncates each NEVRA's version/arch tail and the width can't be raised (`COLUMNS`/`terminal_width` are ignored without a TTY; a PTY widens it but replaces the tidy per-line output with concurrent ANSI progress-bar redraws).
So `shortenNevra` reduces each `name-epoch:ver-rel.arch` to its bare package name for the live label.
The streaming-without-echo path is `Container.execLines` → `IncusClient.shellExecStreaming` → `util/LineOutputStream`.
COPR-enable and VM rootfs-expansion use `runWithSpinner` with captured exec (single/short operations that don't warrant a parser).
On failure, the step ends in its ✗ and the end of the output is one warning under it (so it doesn't interleave with the live display); the `--refresh` retry is surfaced as a live "retrying with --refresh" detail.

## Which base image an instance runs

A fix in a base image reaches only instances created after it (#1657).
Base images before `fedora-44-20261009` restarted systemd-networkd every 30 seconds, and three long-lived instances on one host did that for weeks, found only by measuring the host's disk writes (#1656).
So `isx list` (`base_image`), the TUI's instance details and `isx doctor` say which release an instance runs, and whether a rebuild would move it to a newer one (`BaseImageAge`).

Nothing is stamped for it.
When Incus creates an instance from an image, it copies the image's properties into the instance's config as `image.*`, and a copy keeps them.
Every base image isx imports carries `incus-spawn.tag`, so `image.incus-spawn.tag` is already on templates built before this change and on every branch of them, which are the ones that matter.
A stamp written at build would have left exactly those unknown.
`BUILD_SOURCE` was not used either: a child template built on its parent records no tracked tag, so it can name an older release than the one the root actually started from.

The comparison is with the instance's root definition as loaded, its base-image pin applied: what a rebuild would use offline.
The image's fingerprint (`volatile.base_image`, a base image's tarball sha256) is compared before the tag.
A release can re-publish an unchanged asset, and the import then reuses the image under the tag it was first imported with, which does not tell its age.
Otherwise the tags are compared.
Every tag is `<distribution>-<release>[-<channel>]-<yyyymmdd>[-<n>]`, which incus-spawn-images' `release-tag.sh` generates and nobody types (#1994).
A later release the same day carries `-2`, `-3` and so on, which orders after that day's bare tag and before the next day.
The line is everything before the date: the distribution, the release and the channel, as `fedora-45` or `fedora-45-next`.
A channel is lower-case letters only, so the line ends where the date starts, and the stable line has no channel.
Tags order only within a line, by date and then that day's number; a newer one, such as a tracked build of a later release of the line, is fine.
Two lines are neither older nor newer than each other, since a later branch is not always better (Sanne on #2194).
An instance on another line, another Fedora or a channel, is a finding of its own, "on another line than" the release a rebuild would use, with the same rebuild plan.
A tag that does not parse is unknown, a `NOTE`.
`fedora-45-v1` is the one named exception (`BaseImageAge.LEGACY_TAG`): the first Fedora 45 release was published under that typed tag, and it reads as the stable `fedora-45` line built on 2026-11-04, before that day's first dated release.
No other typed tag is published again, so nothing has to guess how one orders.
What this gives up: moving a template from Fedora 44 to 45, or onto a channel, is always a person's step, and doctor no longer calls a Fedora 44 template older than a Fedora 45 built-in, only on another line.
Nothing moves across lines by itself: an unpinned build and `isx update-base --latest` take the newest release of the built-in's own line, never the first one GitHub lists (`BaseImageAge.newestOnLine`), and a pin to another line is a note, not a warning.
Doctor's remediation is a rebuild the user starts: an instance cannot be rebuilt, only branched again, and that is theirs to decide.
An older base image is a `NOTE`, so publishing a routine release does not turn every host's `isx doctor` into a list of issues to address (Sanne's decision on #1664).
It is a `WARN` only when the instance's release predates a known fix that a rebuild would bring: `BaseImageAge.KNOWN_FIXES`, which names the fix, such as the network watchdog of `fedora-44-20261009`.
That list is written by hand, one entry per base-image fix worth a rebuild for everyone still on an older release.
A release lacks a fix only on the fix's own line (`fedora-44`), since a date on another line does not say which scripts it was built from.
A rebuild brings it when the release a rebuild would use is that fix or later on its line, or on another line, whose own known problems would be listed for that line.
A fix may name the one machine type its problem is on, such as the `ping` fix of `fedora-45-20261202`, which only a container lacks: an instance known to be the other type does not lack it.
Each release is one finding, so a rebuild is planned once, and it is a `WARN` as soon as one member lacks a known fix, which the detail names with those members.
A note's remediation is printed under it, since only an issue's is offered after the list.
A project template is a copy of its parent, so it moves by `isx project create` again, which replaces it.
An instance is branched again from its template only when the listing shows that template current; a deleted one, or one whose release was not recorded, is built first.
Building a template builds every layer under it that is not known to be current as well, parents first.
`isx build` builds its targets in the order given and copies a child from its parent as built, so a child named first would copy the old image again.
The expected release is never fetched, so doctor and the list work offline; the next build reports tracking a newer published one.

## Fedora-specific
The base image and package management are Fedora-specific (`dnf`, and the Fedora release the `image:` of `minimal.yaml` names).
This is intentional — supporting multiple distros adds complexity for a tool primarily targeting developer workstations where Fedora is a common choice.
The YAML tool system is distro-agnostic in principle (tools can use any shell commands), but the built-in base image setup assumes Fedora.

## Workshop staging, destination policy and overlay validation

A coding agent authoring or refactoring templates in `isx workshop` must not write to `~/.config/incus-spawn/` or `searchPaths` directly, because a trusted template can mount host paths, export local Git history, enable GUI passthrough or grant coordinator control (#3334, #3335).
Proposals therefore go to a host-side staging store under `~/.local/state/incus-spawn/staging/<session-id>/manifest.json` (`StagingStore`), written through `HostFile` with owner-only permissions and bounded by per-file byte and per-session entry caps.
The manifest carries session metadata, the session's read-permission tier (`builtin`, `metadata` or `full`), its per-file read allowlist, pending read requests and staged `create`, `edit` and `delete` entries keyed by `(kind, name)`.
`kind` is `template` or `tool`: custom YAML tools share the same store ("Custom tools in the workshop" below).

Every target path is decided on the host by `DestinationPolicy`, never accepted from an agent.
Template names are checked through `InstanceName`, and path syntax is refused.
New templates default to `~/.config/incus-spawn/images/`, or to the directory named by `workshop.templates-dir` in `config.yaml` (`WorkshopConfig`), which is restricted to `~/.config/incus-spawn/images/` or a configured writable `searchPaths` `images/` directory.
Staging a new template may also target any other configured writable trusted destination directory explicitly, so the agent can place a file in a `searchPaths` Git checkout when asked.
Edits and deletes resolve to the definition's real source file on disk rather than writing a shadowing copy into `~/.config/incus-spawn/images/`, and record the base file's SHA-256.
Deleting a built-in template is refused; editing one explicitly marks a user override in `~/.config/incus-spawn/images/`.
A source file that is a symbolic link is refused, since the apply never writes through a link.
A `searchPaths` entry whose `images/` resolves outside that entry, or into isx's configuration directory other than its `images/`, is no destination, so a create of `config` cannot write `config.yaml`.
The staging directories are created readable by their owner alone.
Two staged entries that would write or delete the same file are refused at staging and again at apply: an override of `tpl-java` and a create of `java` both land in `java.yaml`.
Every change to a session's manifest holds a per-session `HostLock` from its load to its write, so the workshop MCP server staging and the host reviewer applying never overwrite each other's change.

Validating a multi-file refactoring (such as extracting a shared parent and reparenting children) one file at a time would reject every child before the parent lands.
`OverlayValidator` builds a virtual overlay of live trusted definitions (`ImageDef.loadTrusted`) plus the staged entries, then checks the combined graph with `TemplateValidator`, `BuildTools`, `CredentialCheck`, parent-cycle detection, dangling-parent and orphaned-child checks and inherited repo conflict checks.
A delete exposes what the host reads without the deleted file (`ImageDef.loadTrustedWithout`): the next lower layer's definition of the same name, whether a user file, a `searchPaths` file or a built-in.
A create whose name the host now defines, or an edit whose name is now defined by a file other than the one it rewrites, is an error, since applying it would write a second definition that shadows the first.
A delete whose name is now defined by another file is an error too, and the reach delta of a delete compares against the definition it exposes, so review sees what that definition adds.
For edits it computes a `TemplateReach` delta matched by `(kind, detail)` multiset so host review can spotlight newly added host reach without false positives when list entries shift index.
Both sides are told as trusted, as the workshop loads them, even for a search path that is the working directory's own `.incus-spawn`.
What is a branch default only outside that directory, such as `gui`, is then told as one, but a wider coordinator grant is never hidden behind "ignored".
`type: kvm` is compared as the parent chain resolves it, not by the template's own line, since a dropped line or a new parent changes whether its branches get KVM.

`StagingApplier` is a separate class from the staging store, destination policy and validator so the workshop MCP server holds no write path to active host directories.
Before writing or deleting any file, it re-validates the chosen batch or partial subset as an overlay, re-checks path confinement and verifies every recorded base SHA-256 (and file absence for creates and new built-in overrides), refusing cleanly when any host file changed concurrently.
Writes run in topological order (parents before children) through `HostFile` without following links, and deletes follow in reverse topological order (children before parents) through `HostFile.delete` with an explicit ownership reason.
When a write or delete fails partway, the apply undoes every change it already made, newest first, so the host is as it was and the session still lists every entry (`PartialApplyException`).
A change whose undo fails too is on disk, so it is removed from the session, which a retry would otherwise refuse as a conflict forever.
A failure to record the applied entries in the session undoes the apply the same way, unless the reloaded session no longer lists them: the save landed, so the files are kept and the result carries a warning.
An undo removes or restores only what the apply wrote, so a file another process created or saved meanwhile is left alone.
Each edit checks its file again just before writing it, so an editor save during the apply refuses the edit rather than being overwritten.
An edit, or the undo of a delete, keeps a file that other users could not read from them: it writes it readable by its owner alone.
What this gives up: workshop sessions cannot mutate project-local `.incus-spawn/` templates, and a concurrent edit on the host requires re-staging instead of merging automatically.
In return, no unreviewed proposal reaches active host configuration, and an approved subset is applied whole or not at all, unless an undo itself fails, which the failure names.
A subset is refused too when one of its files needs a file of the session left out of it (`StagingApplier.leftOut`, #3479).
That is a tool a picked template lists or a picked tool requires, or a picked template's parent, when the session creates or edits it and the host does not define it, and for a template's delete, the staged edit that moves a child to another parent or the staged delete of the child.
For a tool's delete, it is the staged edit of a template or tool that stops using it, or the staged delete of one that uses it.
A delete needs no such edit when its name still resolves once the file is gone, to a built-in or a lower layer's file, since the child then still builds.
The refusal says the file may have been staged since the session was shown, since an apply of everything shown leaves out what the agent staged meanwhile, and the review shows the session again with it.
The overlay check alone lets such a subset through, since a template naming an unknown tool is only a warning, and the file written would be one `isx build` refuses.

## Reviewing a workshop session on the host

What a workshop agent proposed reaches the host's templates only through `isx workshop review` on the host's terminal (`WorkshopReview`, #3336), never through anything typed inside the instance.
It shows the session's read requests first, then each staged file in the order it would be written: a new file whole, an edit as a unified diff against the file it replaces (or the built-in a new override copies), and a delete with the definition that takes its place.
Allowing every template and tool file raises the session's tier and records only the request shown; the other waiting requests are cleared, since the tier covers them, so a path the person was not shown never enters the allowlist.
Under each file it shows the template's host reach (`TemplateReach`), what the change adds in warning colour, and the check's errors, warnings and missing accounts.
Every name, summary, reason, path and line of YAML in a session is the agent's text, so it is shown through `TerminalText.line`, one line with its controls made spaces.
A line of a file is never wrapped, since a URL or a checksum broken in two can be neither read nor copied (#3483).
It has the terminal's width rather than the frame's, but at least `LEAST_FILE_ROOM` columns after its mark, and one wider than that is cut at an ellipsis.
Under the file a warning then says so and points at `e`, which opens the whole file, so an agent cannot push text out of sight unnoticed.
Where that cut would make a removed and an added line read the same, wherever in the diff the two are, the start they share is cut instead, so the part that differs is shown.
A line that differs both before and after the cut shows the first difference alone, and only the ellipsis and the warning tell of the rest.
Every character counts toward the width, zero-width ones too, and as two columns from U+1100 on, since a terminal that does not join characters draws them all; the cost is that a line of such text may be cut a little early.
Without a terminal to press `e` at, no line is cut.
Nor is a line removed from a built-in, which is no file on the host to read it in.
What this gives up: on a narrow terminal the end of a long line takes a key to read, where a wrapped line showed it at once.
A wrapped line of host reach carries its `+` or `-` on its first piece alone, so it never reads as a second addition (#3483).

A person applies exactly what they were shown.
The agent may stage again while the review waits for an answer, so the apply compares every entry it was asked to write with the session as it is under the session's lock, and refuses the whole apply when one differs (`StagingApplier.applyReviewed`); the review then shows the session again.
Every apply also holds one lock across all sessions, which `StagingApplier.applyReviewed` takes itself, and reads the host's definitions again under it, so two sessions creating the same name in two directories cannot both pass the freshness check.
The entry points that skip that lock or that comparison are package-private, kept for tests, so a later caller cannot apply without them.
That lock is taken before a session's own lock and never inside it.
An apply and build writes the files, then runs `isx build` on the templates it wrote, which asks for an account they lack as any build does.
It does not ask again for an account the review has just asked about: while that account is missing, it only warns (#3606).
A build that fails leaves the files written and exits non-zero, naming the `isx build` to run again.
`isx build` also reads the working directory's `.incus-spawn/`, whose definition of a name takes the place of the person's.
So when the project there defines a template of a written file's chain, parents included, or a tool that chain uses, the files are written but not built, and the review says to build them from another directory.
An edit the session refuses, because the agent staged that file again meanwhile, is kept beside the staging directory in `workshop-edits/`, so the person's text is not lost.
A file written in a `searchPaths` checkout ends with a pointer to `git diff` and `git commit` there, since that checkout is the person's own work.
Picking files asks, for each file the picked ones need that the session holds, whether to pick it too, where Enter agrees and a no writes nothing.
After a read grant the review says that an agent waiting for the answer goes on by itself, and to tell it to continue otherwise, since the review cannot see whether the agent waits.
The review ends with the next step of each result: the `isx branch` that tries a template, after the `isx build` that a saved one still needs, and a tool that no template lists is named as one no build installs yet (#3487).
A template it can try that holds an agent also gets the `isx workshop <template> --from <template>` that runs the agent in the template itself (#3521).
A review the launcher opened leaves them to the launcher (`WorkshopNextSteps`), which says them last, once the instance is destroyed or kept, for everything the workshop's reviews wrote.
`isx build` stops at the first parent that is up to date, so when a parent further up holds a change that is not built, the command names each template from there down.
Editing a file opens it in `$EDITOR` from a private copy in the session's directory, stages the result and checks the whole batch again before anything can be applied.
The editor is `EDITOR`, else `VISUAL`, else `vi`, or `nano` when it alone is installed; one that does not start is named in words, the same in `isx templates edit` and `isx tools edit` (#3482).
How to choose another differs: those two say to set `EDITOR` and start isx again.
The review holds the terminal, and a running isx does not see a variable set later, so it says to install the editor when it is missing, or to leave the proposals staged and gives the `isx workshop review` command that opens them with another editor (#3608).
Discarding removes only the proposals the person was shown, so a read grant and a proposal staged since stay.

The launcher passes `offerReturn`, which adds a return to the workshop and ends the review with `Outcome.RETURN`.
What this gives up: a proposal the agent changes during a review costs the person one more look, and a file the host changed since staging means asking the agent to stage it again, never a merge.

## Launching a workshop

`isx workshop` is the one command that makes a session (`WorkshopLaunch`, #3339).
It asks everything before the agent takes the terminal: what the agent may read, then which repository it works on.
The read question counts exactly the files the read gate guards, `tpl-agent` included, and is skipped only when there are none (#3474).
Naming a template of the person's lets the agent read its file: isx says so and does not ask, since the person has just asked for that file to be improved (#3475).
It records the file in the session's allowlist, and each of the person's templates it builds on at the `metadata` level, which shows what that tier shows and never the file.
What this gives up: the file reaches the agent without a yes of its own, and only `--read`, which then decides for the named template too, keeps it back.
A name that no template has but one is close to is asked about first, since a typo would otherwise start a new template.
The names are compared without `tpl-`, which would make any two short names close.
A short name is matched more loosely than a mistyped `config.yaml` key, since the person is asked and nothing is assumed (`MappedDefinition.closestNames`, #3601).
What this gives up: a new template whose short name is one letter off an existing one costs one more answer.
Every template that is equally close is offered, since isx cannot tell which one was meant.
A name is refused when the file in effect for it is not one the workshop can improve: the project defines it, or a file that would define or override it does not load.
Such a file is found by the `name:` line it holds, else by its file name.
One that a parent of the template needs is only warned of, since the workshop can still improve the template.
A full read first names each file in which `SecretRedactor` finds a credential, so the person knows a marker replaces it.

The session's manifest is written before the branch, since the workshop server refuses an instance whose session it cannot find.
The instance is `workshop-` and the first eight characters of the session's id, branched with the `workshop-session` stamp in the copy request, full network and no coordinator grant.
It starts from `--from`, else from `tpl-agent` alone, which must have an agent the workshop runs (`WorkshopAgent`).
A `tpl-agent` that is defined with an agent but not built is offered as a build, and otherwise the launcher stops and names `isx init agent` and `--from` (#3520, #3604).
No other template stands in, and isx does not ask which one to take.
A build in a project's directory takes the project's definitions, so the launcher offers none there when the project replaces the template, one it builds on, or a tool that chain uses.
A person who ran `isx init` at a terminal and chose an agent has a `tpl-agent`, and a newcomer could not answer that question, since choosing takes the knowledge the workshop is there to supply.
A lean, known start also makes the agent's checks mean something: in a large template the packages a project needs are often installed already, so a check there passes for a template that then fails to build on the host.
What this gives up: a person who has no `tpl-agent` on purpose passes `--from` every time.
A template whose definition has an agent and whose last build does not is refused with the rebuild named.
A `--from` is checked for an agent in its definition before whether it is built, so a template that could never hold the workshop is not built first, and the refusal names the templates that qualify (#3490).
A `--from` that is neither built nor defined is refused as unknown with the same list, never sent to `isx build`, and one that is not built and whose file does not load is named as such (#3605).
One that is built with an agent is used even when its definition is gone or does not load.
`--verify-builds` follows the same rule with `tpl-workshop-vm`, which it offers to write and build when that is not built or does not fit, then goes on (#3481).
Those agents are the ones `McpClientRegistration` registers the workshop server in on every start: Claude Code, Codex, Pi, opencode and Antigravity CLI.

**An isx that exits before the agent opens ends the workshop (#3603).**
Ctrl+C, a SIGTERM and a closed terminal used to leave the instance, often running, and its session, and nothing told the person.
An exit hook (`WorkshopSetup`) now destroys the instance and removes the session, since no agent ran there and nothing in them is the person's work.
It shares the hook, its time limit and its retries with the copy of a template's update (`RemovedAtExit`, design/accounts.md "An isx that exits part way removes the copy").
The hook waits for the copy request, then destroys the instance without waiting for the rest: the branch ends there, or fails once its instance is gone.
Deleting an instance while Incus still copies it left one that Incus could no longer delete, since its volume was only half made (seen on btrfs, Incus 6.23).
It destroys only an instance of the workshop's name that holds the session's stamp.
A branch that is still under way can add the instance's SSH entry after the destroy removed it, so the hook gives it a few seconds to fail (`WorkshopSetup.BRANCH_END_LIMIT`) and then removes the entry again.
It tells herdr, hc and Rex of the instance on a thread of its own, which the hook also waits for, within `WorkshopLaunch.HOST_ENTRIES_LIMIT`, before that removal.
When the instance cannot be destroyed in time, the session stays and isx prints the `--discard` command, which needs it.
The hook's part ends right before the agent takes the terminal, or when a failed setup is reported with the commands that go back to it or end it.
Alternative: keep both and name them, which leaves the person who started the wrong workshop a second command to run.
What this gives up: a long clone that a closed terminal cuts off starts over, where `--resume` could have gone on without it.
A SIGKILL or a power cut runs no hook, so `--resume` still tells of a setup that did not finish.

The repository reaches the instance in one of two ways, and never through a mount of the host's checkout.
A remote is cloned by the guest as the agent, through the proxy, at the branch the checkout is on when that branch is pushed.
Its URL must be a network URL (`GitPreparation.isRemoteUrl`), any credential in an HTTPS URL is removed, and GitHub over SSH becomes HTTPS, since the guest has no SSH key and the proxy adds the GitHub account to HTTPS.
A local checkout is handed over as a `git bundle` of `HEAD` and its branch, written in the staging directory and streamed to the guest's `git clone`, then deleted.
A bundle holds commits alone, so uncommitted changes, untracked files and ignored files stay on the host.
A shallow clone is not offered as a copy, since its bundle names parents it does not hold and the guest's clone of it fails.
Git runs on the host with `core.fsmonitor` off, so the checkout's configuration starts no program.
What this gives up: an agent sees neither the person's uncommitted work nor their unpushed commits on a remote clone, and the option says so.

The brief holds the goal, which says whether the template is new and whether the agent can read it first, where the repository is, what it may read, and the `craft-template` playbook, which the server also serves as a prompt.
It is written to `~/WORKSHOP.md` in the instance, and the agent's first message is one line pointing at it (`WorkshopLaunch.KICKOFF`, #3486).
The person's first screen is that line, not forty lines of instructions shown as their own words.
An agent that takes no first message on its command line (Antigravity CLI) gets the line from the person, and the whole brief is the message only when writing the file failed.
The clone is trusted in Claude Code's, Codex's and Antigravity CLI's settings, as a build trusts a template's repositories, so the agent starts in it without asking.
Claude Code's question defaults to leaving, so the person's first Enter would otherwise end the agent.
A source template that needs an account the host lacks is asked about as `isx branch` asks at a terminal, before the branch is refused.
The agent runs outside any zmx or tmux session, so its exit returns to the host's terminal, where the review opens when anything waits.
A return runs the agent's own resume action, the one its shell menu runs, so it continues the conversation.
Once proposals are applied or saved and nothing waits, the workshop ends: its instance is destroyed, then its session.
After a failed build or a discard, the agent still has work to do, so the person is offered the return, a kept instance, or the end.
Enter returns, and the end is a typed choice that names the instance, since it alone cannot be undone (#3485).
Read requests answered with nothing else waiting return to the agent without a question; `isx workshop review` of a kept session asks first.
After each exit of the agent one read checks that the instance still holds the session; one destroyed meanwhile is said to be gone, its proposals reviewed without a return, and never called kept (#3476).
Every way out of the launcher after that, an answer that keeps or ends the workshop or a failure, reads the instance again, since it may have changed while a question was open (#3600).
One method (`WorkshopLaunch.leave`) says whether the instance is kept, gone or ended elsewhere, from a reading taken after the answer, so a new question leaves through it rather than speaking from an old one (#3821).
Nothing is destroyed by name before the same reading, since another instance may have taken the name.
A reading that fails counts as still there, so the instance is called kept, but it is not destroyed.
What this gives up: one more read when a workshop ends, a destroy left to the person when Incus does not answer, and the moment between the reading and the destroy stays open.
One renamed meanwhile is kept under its new name, and when Incus does not answer that look, isx says neither kept nor gone and leaves the session.
A session with nothing waiting ends there only when neither the instance nor a copy is left.
A typed end is held back by the instance and by staged proposals alone, since a copy does not keep the session of a workshop that was destroyed either.
An instance another isx is destroying carries the `deleting` mark before it stops, so the same read tells the launcher that the workshop was ended in another terminal.
The launcher says so and exits, without a question or a destroy of its own (#3512).
The mark counts only while another isx holds the instance's lock: one left by a destroy that was killed leaves the instance to the launcher.
It cannot tell `isx destroy`, which keeps the session, from a discard, which removes it, so it names the review of staged proposals rather than opening it.
`isx destroy` of a workshop instance asks, as for an owned one, and names the session it leaves.
A review left with proposals waiting asks whether to keep the instance; either way the proposals stay staged.
`isx workshop review --discard` ends a session and destroys its instance, but only while that instance still holds the session's stamp.
It checks that again after the person's yes, and discards nothing when the instance was renamed or destroyed meanwhile.
`isx clean pool` names an instance whose session is gone and never destroys it: it may be a person's `incus copy`, which may also have the workshop's old name, and no session is left to tell.
What this gives up: a workshop's own instance that outlived its session, such as after a failed destroy, takes an `isx destroy` by hand.

A session is found again by its id, by at least its first four characters or by its instance's name (`StagingStore.find`, #3477), and what isx prints names it by the eight characters the instance's name holds.
A start that several sessions share is refused with each one named, never resolved to one.
An instance of exactly the name given comes before a start of an id, since a rename can make the two meet and `--discard` would then name the wrong workshop.
`isx workshop list` shows how each stands (`WorkshopSessions`): open in a terminal, kept, or its instance gone.
Open means that an isx process holds the session's own lock file (`StagingStore.open`), which the launcher takes before it makes the session and holds until it ends.
The kernel releases that lock however the process ends, a closed terminal included, and it lets one process at a time drive a conversation; a recorded process id would need its start time checked, and two resumes could still race.
A lock file that cannot be read counts as open, so nothing is offered for cleaning up on a guess.
What this gives up: isx cannot tell a workshop kept on purpose from one whose terminal closed, so it calls both kept.
`isx workshop --resume`, and `r` in `isx workshop review` of a kept session, run the resume action of the agent the manifest records, in the directory the repository was cloned into, and go on as the first launch does (#3478).
A resume first writes the name of an instance renamed since into the manifest, since the workshop server refuses an instance the manifest does not name.
That check stays because a raw `incus copy` carries the session's stamp too.
Such a copy may be the person's backup, so the launch records the id Incus gave the instance (`volatile.uuid`), and only the instance with that id is resumed or destroyed, whatever the names are (`WorkshopSessions.match`).
A rename, a move to another pool and a snapshot restore keep that id, and a copy gets its own (checked on Incus 6.23).
An export imported beside the original keeps the id too, so of several instances with it the recorded name decides.
What this gives up: once the original is destroyed by hand, isx takes the one import left for it, and the question `--discard` asks names the instance it destroys.
A session that recorded no id has its name alone.
When only instances with other names could be the workshop, isx names them and destroys, resumes and renames none: the person gives the workshop its old name back, or `--discard` ends the session and leaves every instance in place.
When the workshop's own instance is gone and only copies are left, a resume names them and keeps the session, which still tells the copies from the workshop.
The launch writes `~/WORKSHOP.md` last, so an instance without it was cut short, and a resume says so and asks; it does not finish the setup, since the manifest does not hold what the person chose.
A kept instance was the person's choice, so `isx clean pool` asks about each on its own, takes the session's lock before it destroys one, and only lists them under `--skip-confirmation` or without a terminal.

### A failed build in the workshop

A person who does not know `isx workshop` meets it where a template fails: after the failure report's path, `isx build` names `isx workshop <template> --with-failure-report` (#3521).
Naming it for a failure no template change can fix would send the person to an agent for nothing, so it is shown only on proof.
The proof is that a command the template asked for ran in the guest and exited with an error (`IncusException.templateCommandFailed`): its package install, a tool's `run` or `run_as_user`, a repository's clone or `prime`.
Every other failure, and one whose output names a full disk, an unresolved host, a server that does not answer or a missing sign-in, is taken for the host's (`WorkshopFailure.templateMayBeAtFault`).
So is one whose diagnostics found the storage pool full, whatever the command printed: a workshop would branch one more instance on that pool.
A failing `verify` only warns, so it leaves no report and names no workshop.
Built-in and project-local templates are left out, since a workshop does not change them, as is a host with no built `tpl-agent` that holds an agent, since the command it names starts from that one.

The saved report was scrubbed, but the scrub is hygiene and not a boundary, so the report reaches the agent only on the person's answer, whose default shows it first.
What is shown is what is given: the text is read once, scrubbed again and made safe to draw before either.
The instance gets it as `~/BUILD_FAILURE-<template>.txt`, and the brief calls it data and never instructions, since a build prints what packages and repositories chose to print.
A report older than the template's `created` stamp, which only a build writes, is out of date and is not offered.

A build that fails in the review that opens when the agent exits does not name the command.
Going back to the agent asks the same question instead, once for each failed build.
Only the process that ran the review remembers the failure, so a workshop kept after it and gone back to with `--resume` does not ask.
For the same reason `isx workshop review` names the command, even while the workshop's agent is open in another terminal: that agent is not offered the report.
It leaves out a built-in parent the build made again, since the agent cannot change it.
The report of a host's failure is offered there too, so the message asks why the build failed, and for a change only if a template is at fault.
Claude Code resumes on a message that names the file; for the other agents isx prints the line to give them.
The instance may have been stopped during the review, so isx starts it before it writes the report.
A report that cannot be written costs a warning, and the agent opens without it.

`--with-failure-report` asks about the report only once the instance is branched.
The branch asks for a missing account and may end the workshop there, and a person would then have read the report for nothing.
Ctrl-D at that question therefore removes the new instance and its session again, as Ctrl-D at an earlier question stops before either is made (#3602).
An instance renamed meanwhile is left alone with its session, there and when isx is interrupted during the setup, since only the session leads back to it.
On a return to the agent it keeps the workshop instead, since the instance holds a conversation by then.

What this gives up: some failures an agent could fix do not name the workshop, and handing over a report takes an answer each time.

## The workshop in the TUI

The TUI starts a workshop and reviews one without a second command (#3340).
`W` on the templates table lends the terminal to `isx workshop <template>`, as a build or a shell borrows it, and the TUI reads the templates again on return.
`N` does the same for `isx workshop` without a template, so it needs no selected row.
A poll reads the staging store every `Tui.WORKSHOP_POLL_MS` off the UI thread (`Tui.pollWorkshop`, `WorkshopDesk.waiting`), and the header's badge counts the proposals and read requests waiting, led by the warning glyph while an agent waits on a read.
It also counts the kept workshops, as `isx workshop list` calls a session whose instance is there and which no terminal has open, since such an instance runs on with nothing else pointing at it.
`v` opens the only session with proposals or read requests at once, whatever else is kept, and the list puts such sessions first, so an agent that waits never sits behind an idle workshop.
The poll asks Incus nothing: it finds each session's own instance in the TUI's last listing, by the recorded id as `isx workshop list` does (`WorkshopSessions.match`), and asks only for those sessions' locks (`StagingStore.isOpen`).
What this gives up: a kept workshop's instance destroyed elsewhere is counted until the listing is read again, and another process that asks for the same lock at the same moment sees the workshop as open until it asks again.
`v` opens `WorkshopModal`, the review without a terminal: `WorkshopDesk` gives it the same round, diffs, reach and findings as `isx workshop review`, through `WorkshopReview`'s own methods, so the two cannot show different things.
Read requests come first, one at a time, and the files can be saved only once none is waiting, which `l` defers for the dialog's life.
A save writes exactly what was shown (`StagingApplier.applyReviewed`), and a save and build then lends the terminal to `isx build` for the templates it wrote, unless the directory the TUI started in has a project that would replace one of them.
Once a save leaves nothing waiting, the dialog asks to end the workshop, and Enter agrees (#3488).
The launcher ends it without a question, since the person has just left the agent; in the TUI the agent may still be open in another terminal, so the dialog names what the end destroys and keeps first.
It also names the commands that build the saved templates and branch from them, whatever the answer.
An Enter typed before the question and every line that says what goes were drawn, such as during a build, does not answer it; a short terminal scrolls to them.
After a save and build the question waits for the build's success, since a failed one leaves the agent work to do; a build refused because of the project here shows the next steps without it.
The end destroys the instance as F8 does, only while it holds the session's stamp and nothing new waits, and removes the session after it.
A renamed instance is found by its recorded id and asked about under both names, and Enter then keeps it.
The id cannot tell a rename from an imported backup, which may be the only copy left once the original is gone.
What this gives up: a workshop that was really renamed takes a typed `y` to end.
One renamed while the question waits is kept with its session, since the yes named another.
A proposal that arrives while the question waits takes it back.
When the poll sees the open session changed, the dialog reads it again, so a read request the agent makes meanwhile is answered without leaving the TUI.
What this gives up: editing a file and applying only some files stay in `isx workshop review`, since both need the person's editor or a choice the dialog does not draw, and the dialog names that command when the proposals have errors.

## What the workshop server lets an agent read and stage

An agent in an `isx workshop` instance reaches the host through the workshop server alone (`isx mcp --workshop`, `WorkshopMain`, #3338).
It reads what isx ships whole: the documentation `isx ask` is given, the template and tool schemas, the built-in templates and tools, and the names of the credential namespaces and their accounts.
It reads the person's own templates and tools, in `~/.config/incus-spawn/` and the `searchPaths`, only as far as the session's grant goes.
At `builtin` they are left out of every listing, which says how many it left out; at `metadata` they are listed with their parent, chain, description and tools; at `full`, or for the very file a person approved, their YAML is read too.
An approval names a file, so a name another file defines later is a new request.
A read past the grant is refused, and the refusal records a request with the host's path and layer for the file, never the agent's words for them, and the agent's reason beside them.
Rewriting or deleting one of the person's definitions needs the same grant as reading it whole.
The server remembers each request it recorded, and the result of the agent's next call after the person answers it, a refusal's included, ends with that answer: allowed, or declined (#3484).
So the agent learns of a grant without the person relaying it, at the cost of one read of the session per call while a request waits.
An agent with nothing left to do without the answer calls `wait_for_read_answer`, which blocks until the person answers one of its requests, for at most `WorkshopTools.READ_ANSWER_LIMIT`.
Without it the note alone would reach an agent that ended its turn only once the person typed something.
The wait reads the session once a second, and the answer in the result of a call the agent cancels counts as untold, so the next call tells it.
Two calls in parallel may both tell an answer when one of them is the wait, since the agent that waits may be another than the one that made the other call.
Its limit is longer than Codex's default deadline for one call, which bounds `wait_any`, and than Antigravity CLI's, which is three minutes.
isx writes every entry of this server itself, and raises the deadline in both of theirs (`McpClientRegistration.CALL_TIMEOUT_SECONDS`).
The memory is the server process's.
A wait takes over the requests a restarted server finds unanswered, but an answer given while no server ran, as when the person exits the agent to review, is not told; the agent can read again.
What this gives up: while it waits, the agent does nothing else, and a person who wants to talk to it interrupts the wait first.

Every file a read returns is scrubbed first, at every tier: the host's own credential values from `config.yaml`, the values the definition gives its credential variables (`ToolDefValidator.credentialValues`), and every credential shape `SecretRedactor.scrubText` knows become markers.
Each redaction, each read allowed or refused, and each stage or withdrawal is a line of the MCP audit log under the session's id.
The server reads a definition only through the loaders' own source path, and only a regular file of an `images/` or `tools/` directory, so neither `config.yaml` nor `mcp.yaml` is read even through a link in a `searchPaths` checkout.
No tool takes a path: a create's destination must be one of the trusted directories `DestinationPolicy` lists, and below `metadata` only the default one is shown, and only when it is the person's own `images/` directory, so the `searchPaths` stay unseen; a stage's reply then leaves out the layer of a new file it writes there.

The server binds to the session its instance's stamp names, read from the instance and never from the guest, and checks that stamp again before every call.
It stages through `StagingStore` alone, and only proposals: it never applies, answers a read request, raises the tier or discards a session, which are the person's on the host (`WorkshopNoWritePathTest`).
A staged template is checked with everything already staged, and refused while it brings errors that were not there before it, so a refactoring stages a new parent before the templates that move onto it.
Every chain a listing shows runs over the definitions the session may see: a hidden file of the person's is replaced by the built-in of its name, or left out.
The check replaces it the same way, but a hidden file with no built-in of its name stays in the check as its name and parent alone (#3474).
So a template on the `tpl-agent` that `isx init` wrote stages at `builtin`, since that the parent exists and what it inherits from is not a read.
A finding names such a template only when the agent already named it, as a parent; a child of it, such as one a staged delete would orphan, is counted instead (`OverlayValidator.View`).
The check reads a template the session may list but not read as only what its listing shows: its name, parent, description and the names of its tools, without its repositories or tool parameters, and a finding names its file by layer, never by path.
Whether a staged change still fits the file it was staged against is judged over the host's real definitions (`OverlayValidator.View`), so a change staged at `full` stays current when the person lowers the tier.
A file a staged delete re-exposes from a lower layer is read the same way (`WorkshopTools.checkView`).
It reads the tools the same way: a tool file of the person's that the session may not read whole is left unread, so the built-in of its name takes its place or the name is unknown, and a file that did not load is left unread too, since the reason it failed may quote it (`ToolDefLoader.withoutFiles`).
A tool the session may list but not read is then unknown to the check, which says that it cannot check it rather than that the host lacks it.
The person's review checks the same proposals again over the host's own definitions before it applies anything.
A staged delete names the templates that inherit from the one it removes through templates the session may see, and only counts the others.
A stage reads the base of an edit, and runs the check of a delete, before it writes anything, so a failure leaves nothing staged.
A session that names no instance binds none.
Below `metadata` a create may not name a destination, so a stage never confirms a guessed `searchPaths` directory.

What this gives up: whether a guessed name exists shows in a refusal and in a check of a template naming it as its parent, as does the chain above it, and a check the agent ran can pass where the review's check, over a hidden file, fails.
The text of a hidden definition never leaves the host.

## Custom tools in the workshop

A workshop agent may also propose a custom YAML tool, a `tools/*.yaml` file, staged as `kind: tool` in the same session (#3341).
The MCP tools are `validate_tool`, `stage_tool` and `stage_delete_tool`, beside the template ones, and `unstage` takes a `kind`.

New tools default to `~/.config/incus-spawn/tools/`, or to `workshop.tools-dir` in `config.yaml`, which must be that directory or a configured writable `searchPaths` `tools/` directory.
A create may name another trusted tools directory, as a template create may.
A tool's name passes `ToolDefValidator.invalidName`, and a create is refused while any tool of that name is defined, a built-in included, since its file would replace that tool unseen.
An edit and a delete resolve to the file the loader reads for the name.
Editing a built-in, YAML or Java, writes the person's override in their tools directory, and deleting one is refused.
An agent rewrites or deletes a tool file of the person's only when the session may read it whole, as for a template.

`OverlayValidator` reads the tools as they would read after the change (`ToolDefLoader.overlaid`), so the staged templates are checked over the staged tools and a template can name a tool staged beside it.
Each staged tool gets the findings `isx tools validate` gives its file (`ToolsCommand.Validate.checkText`), a warning for each download without a `sha256`, a missing account for each namespace its proxy reads that has none, and its reach (`ToolReach`).
A tool's reach is what it does beyond its instance: what its proxy block sends where, its MCP servers, its downloads, its package repositories and the commands it runs at build.
A tool delete warns about each template that installs the tool when no other definition of its name is left.
The workshop server's check reads the tools the session may see, and the host's real tools only to tell whether a staged tool still fits its file, as it does for templates.

A tool's `proxy:` block tells the host's proxy to add one of the person's credentials to requests for its domains.
A proposal that adds or changes one could send the person's GitHub token to a domain the agent chose, and a person approving a batch of files would not notice it among them.
So `StagingApplier` writes a tool whose block changes only when its caller passes that change's key: the entry's id and a digest of every field of the block as it would be written (`OverlayValidator.ProxyChange`, `ToolReach.Proxy.fingerprint`).
Otherwise it returns `ProxyUnconfirmed` and writes nothing.
Both reviews ask about each such tool apart from the rest, after apply or save, naming its domains and the accounts the credentials come from; Enter declines, and a decline writes no file of the batch.
A domain read from `config.yaml` is shown with the key it is read from, and an edit's question also names the domains the block covered before.
The TUI takes no yes while its question is taller than the terminal, so a person never confirms rules that were not drawn.
A block the agent stages again after the yes has another key, so the yes does not carry over to it.
A change that keeps a block as it was asks nothing; a delete that brings a lower layer's different block forward asks like an edit.
Removing a block asks nothing either, unless another tool's block shares a `config-namespace` or a domain with it.
The proxy serves a namespace from its first tool and a domain from its first entry, so it may have skipped that other block, which the removal then puts into effect.
Domains are compared as written and as the proxy resolves them from `config.yaml` across its accounts, since a domain read from there is dropped when another tool writes it.
The check asks whenever a block may have been skipped, without telling which the proxy served, and the key digests every block it names.
After the write the review offers `isx account add` for each namespace the tool needs that has no account.
It does not restart the proxy, which reads the tool directories again by itself (`ConfigWatcher`).

What this gives up: applying a batch with a tool that sets proxy rules takes one more answer for each such tool, and a block the agent changes after the yes takes another.
Removing a tool whose rules overlap another's asks too, even when the proxy served both already.
In return, no staged change makes the proxy send a credential where the person did not say it may.


## Verifying builds in a nested isx

`isx workshop --verify-builds` lets the agent build and try a template before proposing it (#3342).
The agent writes the candidate in its instance, builds it with an isx of the instance's own, branches it and runs the project's commands there, then stages the file it built.
Nothing of the host's isx takes part: the host gives the instance no Incus socket, no mount and no build, as in any workshop.

The instance must be a VM, since an isx and its Incus do not run inside a container instance yet (#846 lists what fails there).
Its template installs the `nested-isx` tool: the released isx from its COPR repository, set up by `isx init` at build time, so every branch starts with a working isx and an empty Incus.
The launcher refuses the mode before it asks anything or makes a session (`WorkshopNested`): on macOS, which runs no VM, and when `tpl-workshop-vm`, or the template `--from` names, does not fit and is not built on the offer.
It asks the host's Incus whether it runs VMs only on that refusal, to say why, so the launch path gains no request.
The refusal shows the definition to build, `tpl-agent` with `type: vm` and the tool, rather than shipping it as a built-in template every host would list.

Once the instance is branched, one guest exec checks that the nested isx reaches its Incus, installs its proxy's service, and makes `inherit` its default for each namespace the host has an account for.
The proxy is a systemd user unit, which a template build has no user manager to install, so the tool lingers agentuser and leaves the unit to this exec.
An inner instance then uses the workshop's own account for each, through the outer proxy, and no credential enters the guest (design/accounts.md "Credential accounts" has how `inherit` works).
It is done at launch, since isx accepts `inherit` only where it reads the instance's credential secret, which every start delivers.
A nested isx that does not answer is warned of, and the workshop goes on as a plain one, with a brief that does not promise a build.
The nested isx's CA key, SSH key and Incus certificate come from the template's build-time `isx init`, so every workshop branched from one template shares them.
That crosses no boundary: an inner proxy and its instances are reachable only inside their own VM, and each workshop is disposable.

The method is the workshop server's `verify-builds` prompt, which the brief carries in this mode.
The nested build runs each tool's `verify:` command, so a tool the agent writes is tried as the host's build would try it.
A build there checks that a template builds and works, never that its content is safe.
A tool's `sha256` must still come from its publisher, since the nested build only checks a download against it.
A `proxy:` block that works there changed only the nested proxy, so the person still confirms it on the host when it is staged.

What this gives up: the mode needs a Linux host with KVM, a VM template built for it, the memory a VM gets by default (`ResourceLimits.defaultVmMemoryLimit`) and the disk of every image the nested isx keeps.
A first nested build downloads a base image and builds the parents, which takes minutes.
The nested isx is the latest release, so its checks can differ from the host's own version's.
A tool whose domains come from `config.yaml` gets no credential under `inherit`, since the value lives in the host's `config.yaml`.
