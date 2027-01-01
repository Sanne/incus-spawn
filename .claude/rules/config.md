---
paths:
  - "common/src/main/java/dev/incusspawn/config/**"
  - "common/src/main/java/dev/incusspawn/util/HostFile.java"
  - "common/src/main/java/dev/incusspawn/lifecycle/**"
  - "common/src/main/resources/images/**"
---

# Configuration Loading

- `SpawnConfig` is the global config, read from `~/.config/incus-spawn/config.yaml`.
  `load()` reads a file that does not parse as empty, and that empty config refuses `save()`, which would drop every account in the file (#2523).
  `load()` itself warns of such a file through `Warnings`, once per output, so a caller never adds a warning of its own (#2848).
  A search path with neither `images/` nor `tools/`, or one that does not exist, is warned of by `SearchPaths.problems` whenever templates load, and `isx doctor` lists it.
  Code that changes and saves the file reads it with `SpawnConfig.loadToChange(again)`, which stops with `YamlErrors.friendly` before anything is asked and leaves the file as it is.
  `save()` applies only what was changed since the load to the file as it is now, under a lock (#3618), so change the object that was loaded, and never write the file around `save()` or save a `new SpawnConfig()`, which replaces it whole (design/host-files.md "Saving config.yaml keeps what changed meanwhile").
- A file holding secrets (`config.yaml`, `mcp.yaml`, the CA's `ca.key`) is written through `HostFile.at(file).durable().followingLinks().ownerOnly().replace(...)`, never in place.
  Only a file its reader makes again when it is lost may take `remadeWhenLost()` instead of `durable()` (design/host-files.md).
  The proxy's leaf certificates and keys under `certs/` are such files, and take `remadeWhenLost().notFollowingLinks().ownerOnly()`: `CertStore` refuses a link in `certs/` instead of writing through it.
  `base-image-pin.yaml` holds no secret but is written the same way, since a truncated pin does not parse.
- Before making again a file others rely on (the CA, the SSH key, a host route secret, `config.yaml`), hold proof it is gone: `HostFile.isAbsent` or `readIfPresent` answering empty, or a read that succeeded and showed it broken; never `!Files.exists`, which also answers false when it cannot tell.
  Throw or warn with the `HostFile.Failure` as it is, never with advice worded by hand (design/host-files.md).
- A temporary file made without `HostFile` is listed in `HostFileGateTest.TEMPORARIES` with what deletes it after isx was killed (design/host-files.md "Host files go through HostFile").
- A host file is deleted through `HostFile.delete(path)`, never `Files.delete*` or `FileTrees` (`HostFileDeleteGateTest`).
  A file isx cannot make again, such as the SSH key, takes `because(why, HostFile.look(path))` with the look taken where isx decided, even inside isx's own directories, so one put in its place since stays.
  `insideOwnDirectory()` is for the rest of isx's configuration, cache, state and data directories, `under(root)` for an entry of a directory the class keeps, such as a cache's or a store's root, and `madeHere()` only for a file the same code made (design/host-files.md "A delete says why the path is isx's").
  A file isx wrote outside its own directories, such as a systemd unit or a launch agent, is deleted with `because` only once its text shows it is still isx's (`ProxyService.deleteWritten`).
- `ImageDef.loadAll()`: discovers all image definitions across resolution layers
- `ToolDefLoader`: discovers tools across resolution layers
- A key added to `ImageDef`, `ToolDef`, `McpConfig`, `SpawnConfig`, one of their entries or the `KEYS` of a raw `config.yaml` or `mcp.yaml` section needs a property, with a description, in its schema under `site/schema/` (`template.json`, `tool.json`, `mcp.json`, `config.json`), which editors read: `EditorSchemasTest` fails without it (design/templates.md "A schema for editors").
- `ProjectConfig`: per-project config from `incus-spawn.yaml`

Resolution order for both images and tools (later overrides earlier): built-in -> user (`~/.config/incus-spawn/`) -> search paths -> project-local (`.incus-spawn/`).

**Project-local is untrusted**: it is whatever a cloned repo ships.
Project-local templates' host-resources are confined to the project directory (`ImageDef.projectRoot` stamped at load, never from YAML; enforced in `HostResourceSetup.collectEffective()`, re-checked via `verifyConfined()` at build, branch, and start; recorded in `BuildSource.projectRoots`).
A `file://` base image URL in a project-local template gets the same check (`HostResourceSetup.requireConfinedBaseImages`), at build and in the template check `validate` and `templates new --from` share (`TemplateValidator`, #2095).
A definition file (`images/`, `tools/`, `incus-spawn.yaml`), in any layer, is read only through `DefinitionFiles`, never with `Files.newInputStream` or `Files.read*`: a planted FIFO would hang isx, and a planted symlink would show a host file.
Use `readBytes` with the project root for a file isx found, `readLoaded` to read again a file a loader found, and `readNamed` for a path a person gave.
Project-local templates get no host repo references and are skipped by `HostRepoRefresh.collectAllRepos()`.
Their `image_url` may only replace an image their own project imported (`incus-spawn.project` image stamp; trusted builds refuse or re-import project-stamped images, `BuildCommand.requireImageTrustedFor`).
Project-local tools cannot declare `proxy:`: wherever served tools are read (`ToolProxyResolver.proxyToolSetups()`), a project-local tool counts as the trusted definition of its name, or as absent, and only its warning is said (`warnProjectLocalProxy`).
A local skill source (`./dir`, `/dir`) of a project-local template or tool is resolved against the project and confined to it on real paths, symlinks included, at build (`HostResourceSetup.confinedSkillSource`, `SkillInstaller.ProjectTools`, #2354).
Any new capability that reaches host state outside the project, such as host paths, host-only sources, or credentials, needs the same gate.
A device states it: `deviceAdd` and `replaceDevice` take a `HostShare`, `withTrusted(untrusted, why)` for what an untrusted instance must not have, and `withAny(why)` only with a reason that is true of a cloned project's instance (#3811, design/host-resources.md "A device says who may have it").
Host routes (#936) are one: only `config.yaml`'s `host-routes:` declares them, and a project-local instance never passes one.
`coordinator:` (#1812) is another: a project-local definition's is ignored with a warning at load and in `TemplateValidator`, makes no coordinator by default, and gives a coordinator no scope (`McpScope`).
See design/host-resources.md "Project-local templates are confined to their project".

**Drivers** (`drivers:`, `Drivers`, #1720): a raw section like `host-routes:`; a tool name (`Metadata.ownerNameProblem`, never `mcp`) mapped to `destroy:` (a boolean, default false).
An unknown key, a wrong type or a bad name drops the entry with a warning, and a dropped entry grants nothing.
Only `isx destroy --owner` reads it, and only config.yaml declares it: never a template, never the tool.
**Git identity** (`git-identity:`, `GitIdentity`, #2410): a raw section of `name:` and `email:`, the author agents commit as when no GitHub account gives one.
Only a person's yes writes it (`AgentGitIdentityStep`: init's question, Enter is No, or `--git-identity-from-host`); a wrong section is ignored with a warning and sets no identity.
A build writes it to the guest's `/etc/gitconfig` (`AgentGitIdentity`), which gh's `~/.gitconfig` overrides, so the account-identity stamps and reconcile never see it (design/accounts.md "A Git identity no account supplies").
**Host routes** (`host-routes:`, `HostRoutes`): a raw section like `artifact-cache:`, so any shape loads and is written back as it was; a name under `.internal` mapped to `target:` (`host:port` on loopback) and a required, non-empty `templates:` list (no route admits every instance; decided on #936).
`HostRoutes.routes` checks each entry against the intercepted domains and drops a wrong one with a warning naming it; an unknown key drops the entry, so a misspelt `templates:` drops it too, never widens it.
Keep the entry keyed by name with its filter as a field: #935's per-instance grants go beside `templates:`.
**Maven repositories** (`maven-repositories:`, `MavenRepositories`, #2312): a raw list, read only from `config.yaml`, never a template or tool, of repositories the proxy caches beside its built-in four.
Each entry requires `url`, `access` (`public`, or `private` with `credentials: <namespace>`), `confirm` (`checksum-header`, `etag-sha1` or `sidecar`) and `replaces-releases`; `fresh` and `max-stale` default to 0.
An entry that is unknown-keyed, unsound (sidecar with replaced releases, private by sidecar, tiers on one confirmed before every serve) or on a domain isx intercepts for something else is dropped with a warning naming it, never failing the file.
Every consumer reads `MavenRepositories.cached` against `ToolProxyResolver.repositoryDomainsTaken(SpawnConfig, Collection)`, never `entries` alone, so the proxy, `isx validate` and `isx doctor` see the same list, the well-known defaults included (design/proxy.md "Well-known repositories are declared by isx").
Its domain is intercepted through `ToolProxyResolver.handlerDomains(SpawnConfig, Collection)`; the proxy also drops a public entry on a domain a tool injects at, and a private one no tool of its namespace injects at (`CachedRepositoryRules.repositoryRefusal` in `common`, which `CachedRepository.withConfigured` and `isx validate` both call).
**Maven mirrors** (`maven-mirrors:`, `MavenMirrors`, #2304): a raw list, read only from `config.yaml`, of `repository:` and `mirror:` URLs, `repository:` checked by `MavenRepositories.repositoryUrl` (https, port 443, a domain name outside `.internal`, plain path segments), `mirror:` by `MavenRepositories.mirrorUrl`, which also takes any port, a host name of one label (#2681) and plain `http` (#3188, `Url.tls`), never an address.
An unknown key, a mirror on its repository's host or a second mirror for one repository drops the entry with a warning.
Which repositories take one is decided by `CachedRepositoryRules.mirrorRefusal` (a cached public Maven repository that does not replace releases), which the proxy's `CachedRepository.withMirrors` and `isx validate` both call; `CachedRepositoryRules.BUILT_IN` is the proxy's built-in list as a mirror sees it, held equal by `MavenMirrorProxyTest`, and the mirror's host is never intercepted.
`isx doctor` asks each mirror the proxy attaches (`CachedRepositoryRules.usedMirrors`) for one known artifact over the network (`MavenMirrorProbe`, its `.sha1` then the artifact, 5 s for the whole check, bodies and redirects included, before the Incus gate) and warns when it cannot serve it; `isx validate` stays offline.
**Confirmed cache** (`confirmed-cache:`, `ConfirmedCache`, #2518): a raw section, read only from `config.yaml`, of `domains:` (host names or `*.` wildcards) and `max-size:` (20GiB by default).
An unknown key or a section that is not a mapping caches nothing; a malformed domain, or one overlapping a domain isx serves otherwise, is dropped with a warning naming it.
The proxy also drops one overlapping a domain a tool injects a credential at (`ToolProxyResolver.servedConfirmedCacheDomains`, which `isx validate` and `isx doctor` call too).
**Exposed host ports** (`exposed-host-ports:`, `ExposedHostPorts`, #2117): a raw key, read only from `config.yaml`, never a template or tool.
Anything but a plain list of integers drops the whole key; within one, a port outside 1 to 65535 or one isx serves (443, 18443, 18080, 53) is dropped with a warning, and a duplicate kept once.
Every instance with network reaches them, project-local ones included, since the relay cannot identify callers; see `proxy.md`.

**Secrets**: `SecretRegistry` is the single source of truth for *where secrets live* in `config.yaml`.
It holds no list -- it collects every tool's `ToolDef.ConfigEntry` that declares `secret: true` with a `config-path`, resolved through `ProxyDef.fullConfigPath()`.
So a new credential is made known to every secret-aware consumer by declaring it on the tool (Java `ToolSetup.proxy()` or tool YAML), never by editing a list here.
The same declaration that makes the proxy inject it makes the redactor remove it.
`SecretRedactor` is the first consumer (`isx doctor --bundle`: structural redaction of the config, then value/pattern scrubbing of logs, marker `<isx:redacted:<path>>`); a pluggable secrets backend would be the second.
The split is deliberate: `SecretRegistry` knows *where declared secrets live*, `SecretRedactor` knows *what a credential looks like* -- its `looksSecret()` whole-word name heuristic (a backstop for undeclared keys landing in `SpawnConfig.getExtras()`, a typed namespace's `NamespaceConfig` extras or any key of its accounts; keep it whole-word, since substring matching blanks out unrelated diagnostics like `monkey` and `keyboardLayout`; and the nearest key name governs — a secret-named *list* is redacted whole, a secret-named *object* is not, since its fields have their own names and an `auth: {endpoint, timeoutMs}` block is ordinary config) and its token-shape patterns.
Its first pattern is `ProofToken.ANY_PROOF`, the marker and digest of every proof isx mints, so a proof is scrubbed even where its prefix borrows no known token shape (`gho_isx_`, `ya29.isx_`).
Every pattern stays linear on any input, since a guest's output reaches the scrub through a build's log: no open-ended run before a literal that another attempt can start inside (a private-key header's words may run on, since they end at the next `-` at the latest and every header starts with one), no lazy match that can run to the end from each of many starts (`SecretRedactorTest.manyKeyHeadersWithNoEndAreScrubbedInLinearTime`).
See design/doctor.md "Support bundles: redaction by construction".

**Credential accounts**: each credential namespace may hold `accounts:` (a named map) and `default:`.
`AccountResolver` resolves them off the serialized config tree, so any namespace gets named accounts without a Java change -- including a tool defined only in YAML, whose namespace lands in `SpawnConfig.getExtras()`.
**One model for every namespace, Claude included (#773)**: a namespace with no `accounts:` block but a flat credential (`github.token`, as every pre-accounts file has) *presents as the account `default`* -- listed, pinnable as `<ns>=default`, served -- with nothing synthesized into the file (`value()` falls back from the account's key to the flat one).
What the resolver knows about a namespace is its `AccountShape`, from `ToolSetup.accountShape()`: derived from the proxy definition by default (`secret: true` entries are the credential, so `apiKey: ""` or a lone `github.email` is not an account; user-supplied entries are per account; `confirm` entries stay shared at the namespace level), overridden by `GhSetup` (email and name are per account), `ClaudeConfig.ACCOUNT_SHAPE` (flat `useVertex`, type-dependent completeness) and `GeminiSetup.ACCOUNT_SHAPE` (`type: google`, an account with no key whose credential is a session the host keeps, #2443: its `credentialOutsideConfig` is what keeps `ToolProxyResolver.missingSecrets` and `findUnresolved` from calling it incomplete, and `ToolSetup.hostedSignIn` is how `isx init` offers it).
Its `problem()` hook is the only per-namespace judgement: unusable accounts are skipped for the default and a pin to one fails as "configured but incomplete" (#742).
Tree-taking resolver methods take the shape explicitly (the proxy passes the setups it holds -- never scan tool YAMLs on the event loop); `SpawnConfig`-taking ones look it up, built-in Java tools first.
**Do not add `if (namespace is claude)` branches** -- a namespace that needs different rules needs a different shape.
Namespaces that *do* have a class (`ClaudeConfig`, `GitHubConfig`, `BobConfig`, `OpenaiConfig`) extend `SpawnConfig.NamespaceConfig` to preserve undeclared keys; without that an `accounts:` block deserializes to nothing and the next `save()` **deletes it**.
The map lives in the package-private superclass `UndeclaredKeys`, which `SpawnConfig` and `ClaudeAccount` extend as well.
It is `transient`: the generated mapping counts any other field with a public accessor as a known key, an inherited or `@JqIgnore` one too, and would drop a key named `extras` from the file.
The same holds for any field a class with a `@JqAnySetter` does not bind (#1889), such as `ImageDef`'s `source` and `projectRoot`: mark it `transient`, never `@JqIgnore`, which `JjqGeneratedMappingTest` refuses in such a class and its superclasses.
Any new nested config class holding credentials must extend it for the same reason, and its "is this configured" accessors must go through `NamespaceConfig.defaultValue()` -- the typed field is empty once the credential lives in an account.
`ClaudeConfig` overrides `defaultValue()` to apply the account type (a field of another type, such as an OAuth account's stale `apiKey`, reads as `""`), and refuses a key that is not a Claude credential field.
`ClaudeConfig` keeps a typed API (`accountNamed`, `accountFor`) only to *interpret* accounts (`effectiveType`, `servesDirectApi`).
Secrets under `<ns>.accounts.<name>.<path>` are already covered by `SecretRedactor`'s deep pass under a declared namespace, so no separate registration is needed.
`NamespaceAccounts` is the write side, and **always writes the accounts layout** (a single credential is `accounts.default` + `default: default`): `put`/`replaceAll`/`setDefault`/`remove`/`clear`.
`put` and `remove` first call `materialize` (`replaceAll` and `clear` discard the flat credential outright), which moves a flat credential into `accounts.default` -- only on a write with something to save, so an abandoned `isx init` leaves the file untouched (#740).
`isx init` drives it from the namespace name alone with one vocabulary for every namespace, `AccountTarget(name, replaceOthers)`, applied only once a credential is collected (`CredentialSetup.saveAccount`).
GitHub, Bob, OpenAI and YAML tools share `chooseAccountTarget`, Claude keeps its own menu for its typed listing.
`ImageDef.resolveAccounts()` merges a template chain's `accounts:` per key, and the selection is part of `contentFingerprint()` -- re-pointing an account changes what gets baked (Claude's auth mode, the git identity), so it must rebuild.
Files written by releases users are on (v0.3.7, v0.3.8, v0.3.12, v0.4.0) are pinned by `PreviousReleaseConfigCompatTest` against fixtures generated by each release's own serializer (`scripts/config-compat/generate-fixtures.sh <tag>`).
Add the tag to its `RELEASES` and to the CI loop whenever a release changes the format or users stay on it.
What only some releases write (the `accounts:` layout since v0.3.9, the `mcp:` section of v0.3.10 to v0.3.12, v0.4.0's hand-written sections) is a fixture of its own, from a `Generate*.java` beside the generator that the script runs only against a release with the API it calls, listed in the test's `RELEASE_FIXTURES`; `everyCommittedFixtureIsDeclaredForAListedRelease` fails for a committed fixture not declared there.
v0.3.7 still writes the old `host-path` key, beside `host-paths` naming the same path, which must load as one.

**The full new-template skeleton is the format's reference** (#1386): `TemplatesCommand.FULL_SKELETON`, which `isx templates new --full` writes, shows every field `ImageDef` reads, each with a one-line note.
Plain `isx templates new` and the TUI write the short `SKELETON` instead (name, description, parent and a link), since the commented lines were deleted every time.
`docs/TEMPLATE-EXAMPLE.md` (isx.run/docs/template-example) holds the full text, and `TemplateSkeletonTest` fails when the two differ, so a changed line goes in both.
A new `ImageDef` field, or a new key in one of its entries, gets a line there; `TemplateSkeletonTest` takes the field names the mappings bind (`@JqName`, else the field's own) and the env and skills converters' keys, and fails without it.
It also goes in `ImageDefTest`'s `FINGERPRINTED`, with a value that must change `contentFingerprint()` (added only when set, so no existing template rebuilds: the test pins the fingerprint of a definition without it), or in `NOT_FINGERPRINTED` with the reason it never reaches the image; `everyDefinitionKeyIsFingerprintedOrDeliberatelyLeftOut` fails without either (#1571).
The skeleton's examples, uncommented, must stay a valid template.

**Unknown keys warn, wherever they are** (#1546): every class a template or tool definition maps to, entries included, extends `MappedDefinition`, so a key isx does not read is collected and `ImageDef.unknownKeyWarnings()` / `ToolDef.unknownKeyWarnings()` name it with its place (`repos[0].branch-name`) and the key it probably meant.
A new mapped class in a definition extends it, and a new list, map or nested entry gets a line in that walk; a converter that reads the tree itself hands its unknown keys to the entry it builds (`EnvEntryListConverter`, `SkillsDefConverter`).
They are warnings, never refusals, reported at load (`ImageDef.validate`, `ToolDefLoader`) and by `TemplateValidator`.
`config.yaml`'s closed sections and `mcp.yaml` word an unknown key with `MappedDefinition.unknownKey`, which adds the key it probably meant (#2463).
A top-level `config.yaml` key one or two letters off one `SpawnConfig.KEYS` or a trusted tool's namespace names is reported by `UnreadConfigKeys.misspelt` (`isx validate`, `isx doctor`); `EditorSchemasTest` holds `SpawnConfig.KEYS` and `McpConfig.KEYS` to the schemas.
In `config.yaml`, a key in a tool's credential namespace that no tool reads (`openai.token`) is named by `UnreadConfigKeys` (#1733).
What a namespace reads is declared: its tools' `proxy.configuration` paths and `AccountShape` keys (`accountKeys()` for what an account holds), plus `accounts:` and `default:`.
The credential steps of `isx init` and `isx account add` warn before asking, `CredentialCheck` adds it to a missing credential's notes, and `isx doctor` reports it; isx never moves the key to where it reads one.
`ClaudeConfig` extends `NamespaceConfig` and `ClaudeAccount` keeps its own undeclared keys, so one under `claude` reaches the check (#1876); the phantom `oauthMode` older releases wrote is a declared write-only field, dropped on load.
Only trusted tools decide what is read: `UnreadConfigKeys.trustedTools` (no project `.incus-spawn/tools/`, no tool whose feature is off) for init, doctor and `CredentialCheck`, never the caller's tool map, which may hold a project's tools.

**Name conflicts vs. overrides**: Overriding a definition from a *later* layer is intentional and supported.
Two files declaring the same `name:` *within a single directory* (usually a copy-paste that forgot to update `name:`) is always a mistake and is reported as a conflict.
`ImageDef.loadAllWithConflicts()` / `ToolDefLoader.conflicts()` return these same-directory collisions (all colliding files, so 3+ are listed together) plus the intentional cross-layer overrides.
`isx build` aborts with a message naming the colliding files and refuses to build until you disambiguate.
The TUI stays resilient (surfaces the conflict as a status warning but still lists templates).
`isx doctor` reports both conflicts (warnings) and cross-layer overrides (informational -- this explains the "built image doesn't match the file I'm editing" confusion).
Plain `ImageDef.loadAll()` still returns the resolved map (last-writer-wins) and emits a one-line conflict warning via its warnings consumer, so existing callers are unaffected.
Files that fail to parse are recorded too, with the reason (`LayeredDefinitions.parseFailures()` and `loadFailures()`, the same on `ToolDefLoader`).
A loader that refuses a file records it with `parseFailed` or `refuse`, since `isx build` and both `validate` commands learn of it only there (`LayeredDefinitions.refusals`, #3832).
So are image definitions refused at load because their `name:` or `parent:` is not a valid Incus instance name (`InstanceName`).
So are image definitions on a parent cycle (#1443), found once every layer is loaded since an override can close one: one warning names the cycle and its files, and every template on it is dropped (`LayeredDefinitions.refuse`), so no chain walk (`ImageDef.ancestors`, `inheritTypes`) can loop.
So are tool definitions refused at load because a credential namespace they name is not an identifier (`ToolDefValidator.invalidNamespace`).
So are tool files with no `name:`, or a blank one, as a template without one is.
`isx build` refuses while any exist.
The skipped file's name is unknown or unusable, so building would silently fall back to a lower layer.
A build-source snapshot the TUI's `ListingLoader` merges in after load can still close one, so `ImageDef.ancestors` (and `chain`) also stops before a layer it has already seen, warning through `Warnings` once per cycle (named from its least template, so every walk into it gives the same line).
`isx build` merges no snapshot: it refuses a template with no loaded definition (`MissingDefinition`, design/templates.md "A template with no definition here is never rebuilt").
Walk a parent chain through `ancestors` or `chain` so that guard covers it; a hand-written `getParent()` loop or recursion needs its own visited set (`BuildCommand.definitionChain`, `ActionResolver`, `DiskUsageModel`).
`YamlErrors.friendly()` names the offending field for shape mismatches (list vs. single value vs. mapping), with the line jjq reports on the binding failure.

Definitions and `config.yaml` bind through jjq (`Jjq`), not Jackson (design/native-image.md "jjq rather than Jackson"):
- A private field `x` with neither a public `getX` nor a public `setX` is bound only when it carries `@JqName`; without one its key is an unknown key.
- A new DTO is `@JqMapped`; `jjq-mapper-processor` generates its mapping and `Jjq` registers it, so the native image needs no registration for it.
  That holds only while `Jjq` and the generated `*_JqMapping` classes are initialized at build time: their static initializers look up private `Field`s, which the image heap keeps; keep them off the `--initialize-at-run-time` lists in both `application.properties`.
  An enum a DTO binds is the exception: jjq reads its `@JqEnum`/`@JqName` by reflection, so it carries `@RegisterForReflection` (`ClaudeAccountType`), or the native image binds every value to null.
  `JjqGeneratedMappingTest` fails for a reachable DTO without a registered mapping, and for a reachable enum without the annotation (#1316).
- A converter that reads scalars from the tree uses `Jjq.text`, so `0022` stays `0022`; `asText()` gives the resolved `18`.
- An object is never iterated with `asList()` (empty for an object); use `JqObject.values()`/`forEach`.
- An `Integer` field takes `@JqConverter(IntegerConverter.class)`: jjq bound `.inf` and `.nan` as 0 before 0.2.4 (and `Jjq.exactInt` still refuses them, now non-finite) where a bad value must fail the file, refuses a blank string Jackson left unset, and names the field as a `$` path rather than as written.
- isx's own JSON (its stamps, its proxy's endpoints, `isx mcp`'s output, Incus's answers) is read with `JqValues.parseStrict`, and a parse failure is shown with `Jjq.brief`.
  JSON another program wrote (a tool's file, an agent's events, an MCP client's message, an API's answer) is read with `Jjq.parseForeign(json, source)`: a lone surrogate escape reads as U+FFFD, everything else malformed fails as `<source> is not valid JSON: <why> at line L, column C` (design/native-image.md "jjq rather than Jackson").
  `Jjq.parseForeignLazily` is for a document passed on with a field or two changed, as `McpBridge` does; every value taken from it keeps the whole document in memory.
  Pass the bytes received (`BodyHandlers.ofByteArray()`, `ByteLines` for a line stream), never a decoded `String`: decoding turns invalid UTF-8 into U+FFFD, which jjq then accepts.
  The exceptions are readers handed a `String` that exec output already decoded, such as the Claude Code, Codex, Pi and opencode event tails, `ModelCheck.refusal`, `HerdrIntegration`, `GeminiSetup.selectApiKeyAuth` and `ClaudeSetup.parseClaudeJson`.
  `~/.claude.json` is read with `ClaudeSetup.parseClaudeJson`, which first drops the approval line the login script appends (a repeated key).
