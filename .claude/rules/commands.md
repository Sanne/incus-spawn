---
paths:
  - "cli/src/main/java/dev/incusspawn/IncusSpawn*.java"
  - "cli/src/main/java/dev/incusspawn/command/**"
  - "cli/src/main/java/dev/incusspawn/tui/**"
  - "common/src/main/java/dev/incusspawn/util/OutputFormat.java"
  - "common/src/main/java/dev/incusspawn/util/OutputSchema.java"
  - "common/src/main/java/dev/incusspawn/ssh/**"
  - "integrations/**"
---

# Entry Point and Command Structure

`IncusSpawn.java` is the aesh `@CommandDefinition` top command.
With no subcommand, it launches the TUI (`Tui`).
Each subcommand in `command/` is an aesh `@CommandDefinition` with Quarkus DI.

**Platform-specific command tree**: aesh bakes `groupCommands` into the annotation at compile time, so macOS-only commands can't exist on one platform without a second top command.
`IncusSpawn` defines two variants -- `IncusSpawnCommand` (macOS, includes the `vm` group) and `IncusSpawnLinuxCommand` (identical minus `vm`) -- and picks one at runtime via `Platform.isMacOS()`.
The result: on Linux `isx vm` is an unknown command and never appears in `isx --help` (Incus runs natively there, so there is no appliance VM to manage).
The completion scripts ask the running binary, so they follow the tree with no edit of their own.
When adding a *shared* command, add it to **both** command lists -- `IncusSpawnCommandTreeTest` fails if they drift (the two lists must be identical except for `vm`).
When adding another macOS-only command, add it to `IncusSpawnCommand` only.

**Dynamic completion** (#1744, #1842): `isx --aesh-complete -- <words>` answers a TAB from the running binary's command tree, which `IncusSpawn.run` hands to `Completers.answer` before aesh sees it.
Every script `isx completion` prints (`CompletionCommand.script`) asks it and lists no command, option or value of its own, so a new command or option needs no script change.
The request's words and candidates are plain values: each script sends a word's value, its quoting removed by something that expands nothing, and quotes what it inserts by its shell's rules.
`answer` drops a candidate holding a control character, and path options complete through `Completers.HostPath`, never aesh's file completer, which escapes a lone candidate for its own readline.
A value comes from a completer on the argument or option itself (`completer = Completers.Instance.class` and its siblings), so a new instance, template, tool or account argument names one.
A completer offers names only, never starts a VM, costs at most one Incus request, and offers nothing when its source fails.
`answer` writes each candidate as the whole word (`--format=json`) and, after a TAB, a command's or option's description or the one its completer gave with `Names.describe` (`default` beside the default account); `CompletersTest` pins both.
`answer` drops the commands in `IncusSpawn.NOT_COMPLETED` (the hidden plumbing and `completion`), which stay runnable.

Account values: `Completers.Account` and `InstanceThenAccounts` offer `AccountCommand.completionNames`: every namespace for `account unset`, and for `--account` and `account set` `ns=` / `ns=account` for the usable accounts, the bare `ns=` dropped once a namespace is typed.
`account add`'s positional completes from `AccountCommand.addCompletionLines` instead (`CredentialCheck.acceptedNames`): each credential step's namespace and its tool's name, as `credentialTool` resolves them for `addCredential`, so `gh` is offered beside `github`.
It offers only names `NamespaceName.isValid` accepts, though the loader already refuses a tool whose name is not one (#1778).
`isx account list --completion` and `isx account add --completion` print the same names for scripts saved by releases before #1842; no script isx prints calls them (docs/dev/MIGRATIONS.md).

Never hand what isx prints to anything that expands it: bash's `compgen -W` expanded its word list, so a cloned repository's tool named `$(...)` ran on TAB after `isx tools show`, and aesh's generated bash script still does that.
The bash script reads the words from `COMP_LINE` with its own `_isx_words` (bash-completion's dequoting calls `eval`, and its `COMP_WORDS` split at `@` and the other word breaks), and never uses `compgen` or `eval` (`CompletionCommandTest.bashNeverExpandsWhatIsxPrints`).
Readline inserts a candidate as is, after the quote the word left open, so `_isx_quote_for` quotes it for that quote: `printf %q` outside one, `'\''` for a `'` inside `'`, a backslash before `$`, backtick, `"` and `\` inside `"`.
Never `%q` inside a quote: it writes a name the locale cannot print (U+2028, any non-ASCII under `LC_ALL=C`) as `$'...'`, which inside `"` leaves a `$(...)` live; `aCandidateIsQuotedForTheQuoteLeftOpen` presses Enter after each quote.
The script runs on macOS's stock bash 3.2, which `unit-tests-macos` runs it under: no negative subscripts, `compopt` (bash 4) only behind `2>/dev/null`, and a `!` is written outside `$'...'` too, since bash 3.2 expands history there.
Readline replaces only what follows the word's last unquoted `COMP_WORDBREAKS` character or its open quote, so the script drops the part before (`_isx_kept`) from each whole-word candidate before quoting; a candidate that does not start with it is not offered.
A closing quote is no break (bash's `char_is_quoted` covers it), so `_isx_kept` returns to what it was before that quote opened; otherwise a second TAB into `"./a b/"` replaced the word with `sub/` (`aSecondTabIntoAQuotedDirectoryKeepsThePath`).
Readline adds no closing quote to a line that already ends in that character, so a quoted candidate ending in one (a trailing `'` inside `'`, `\"` inside `"`, or a `!` written outside the quote) gets its quote closed by `_isx` when it is the lone match, as readline closes only a lone match's quote (`aCandidateEndingInItsQuoteLeavesItClosed`, `onlyALoneMatchHasItsQuoteClosed`).
Readline's `insert_match` does not double an opening quote: inserted text starting with the open quote's character replaces it, which flipped the quoting of a candidate starting with `!` after `"` (`"\!"...`) or `$'`, or with `'` after `'`, so Enter ran what followed; `_isx_quote_for` puts one more of that character in front (`aCandidateStartingWithTheQuotesCharacterKeepsTheQuoteOpen`).
A redirection's target (`> ou`, `2>ou`) asks isx nothing: the script leaves `COMPREPLY` empty under `compopt -o default`, so readline completes file names (`aRedirectionTargetFallsBackToFileNames`); bash 3.2 has no `compopt`, so there the script is registered with `-o default`, and any empty answer falls back to file names.
zsh removes quoting with `(Q)` and inserts through `_describe -U`, whose `compadd` quotes; fish reads `commandline -opc` and `string unescape`, and quotes and never evaluates what `__isx_complete` prints.
A directory or a bare `ns=` gets no trailing space.
isx answers a typed `~/` (or `--opt=~/`) with the home directory; fish, which matches candidates against the word, gets it back as typed, and so does bash where the `~/` is in `_isx_kept`.
The hostile-name tests (`noCandidateIsExpanded*` in the three shells' completion tests) feed a command substitution to every kind of place that offers a value.
`BashAccountCompletionTest`, `FishAccountCompletionTest` and `ZshCompletionTest` run the script in a real shell against a `FakeIsx`, which records each request's words and answers with `Completers.answer` for them, or with a given answer; each skips without its shell.
`ZshCompletionTest` types each line into a real interactive zsh through `zpty` and pins the buffer TAB leaves behind.
Its driver (`zsh-completion-driver.zsh`) waits on markers only the sourced setup or the widget can print, with blocking `zpty -r -m` reads that drain the pty, never on timed polling: on macOS the timed loop hung (#1738).
It runs `compinit -D`, so no test writes the developer's `~/.zcompdump`.

`isx account add [<ns>|<tool>]` is `InitCommand.addCredential`: init's step for that one credential, or with no argument its Credential Setup menu, under the same `[n/N]` headers (#1469).
Init's credential and host steps read their answers from `InitCommand.prompts()`, which tests override.
Its steps' headers and hints (`InitCommand.credentialSetup`, `credentialStep`, `credentialHint`) are the ones init's walk and a build's question show; the first run runs the same work under its own headers.
`AccountAddTranscriptsTest` writes a transcript of each of its paths to `cli/target/account-add-transcripts/` and fails a line wider than the frame or a word those screens do not use (`container`, `box`, `host`, `MITM`, `placeholder`, `PAT`); a new path adds one (#2542).
Every message naming a missing credential's remedy takes it from `CredentialCheck.Missing.command()`, so it names `isx account add <ns>` only when a step owns that namespace.
`InitCommand.askForMissing` (#2405) runs the same step for each missing credential a build or branch reports, after a yes or no, resolved by `CredentialCheck.stepTool` from tools no project defines (`InitCommand.trustedToolLoader`, `ToolDefLoader.withoutProjectTools`; `MissingAccountsAskTest.aProjectsOwnToolIsNeverAskedFor` writes a real `.incus-spawn/tools/`), so a cloned repository's tool never becomes a question for a secret.
It reads `Prompts.terminal()` through `prompts()`, never a piped stdin, and asks each step once, naming every template that needs it.
A generic tool step's own "configure later" line uses `CredentialCheck.stepCommand`, the same rule seen from the tool.
AI Help asks for its account the same way, where it is first used (#2541): `isx ask`, `?` in the TUI and `isx doctor --explain` go through `AiHelpAccount.ask` when `AiHelpClient.targets` is empty, which adds a key beside the namespace's accounts and leaves its `default:` alone, saves an OpenAI or Gemini key only once a short question answers, or unverified when that question could not reach the provider (#2606), and off a terminal names `isx account add <ns>` (design/accounts.md "The help assistant").
When the account asked fails before it answered (a 401, 403 or 429, `ApiError.accountFailed`), the error names it, and at a terminal `AiHelpRecovery` asks before the next account is asked, or offers the same menu (`AiHelpAccount.offer`) when there is no other, never with `--account` (#2605, design/accounts.md "The help assistant").
Which account answers is `AiHelpChoice` (#2607): `--account <ns>=<account>` on `isx ask` and `isx doctor --explain`, refused rather than replaced when it cannot answer, else the account that last answered, recorded in the state directory after every answer (TUI included), else the first of `targets`.
Claude's and GitHub's steps name their own namespace (`SpawnConfig.ClaudeConfig.NAMESPACE`, `GhSetup.NAMESPACE`) directly: those built-in tools always own it, so the rule would only load every tool definition to print the same command.

**`isx mcp`** is a normal (visible) command, but it is started by an agent, not typed: it serves MCP on stdin/stdout until end of input.
See `.claude/rules/mcp.md`.

**Hidden (internal) commands**: Some commands are plumbing not meant for direct user invocation: `git-remote-helper` (invoked by git), `ssh-proxy` (SSH ProxyCommand).
These remain in `groupCommands` (so they're still executable) but are hidden from `isx --help` and shell tab-completion.
`IncusSpawn.HIDDEN_COMMANDS` is the single source of truth for the help filter; `IncusSpawn.filterHiddenCommands()` intercepts `isx --help`/`-h` before aesh and strips matching lines from the rendered help via `Aesh.help()`.
Completion drops them through `IncusSpawn.NOT_COMPLETED`, which every script reaches through `Completers.answer`.
`IncusSpawnCommandTreeTest.hiddenCommandsAreStillRegistered` asserts they stay in `groupCommands`; `CompletersTest.neverOffersTheHiddenCommandsOrCompletionItself` asserts that completion offers neither them nor `completion`.
`completion` is listed in `isx --help`, the one place a user finds it before completion is installed, but the completion scripts do not offer it: nobody tab-completes the command that sets up tab completion (#1802).
When hiding a new command: add it to `HIDDEN_COMMANDS` (which `NOT_COMPLETED` is built from) and run both tests.

**`isx start`, `isx stop` and owners are for programs that drive isx (#1720).**
`isx start` is `isx shell`'s preparation without the shell (`InstanceStart`, shared with `isx ssh-proxy --start`): `InstancePrep.prepare` under the `starting` lock, waiting up to two minutes for another holder, never a bare Incus start.
`isx stop` stops under the lock and the `stopping` mark (`InstanceDestroyer.stopMarkedIf`, shared with `isx mcp`'s held stop), and a stopped instance is success.
`--force` is the one forced stop of an instance a person keeps: never force one by itself, name the option instead (design/instances.md "Stopping at once: `isx stop --force`").
Every other stop a person or an agent asks for reads the guest first through `KeptReads.beforeStop`, after its tools are told and before the stop request, so the overview shows the instance's work while it is stopped (#2752); a new such stop path calls it too, and a restart never does.
`isx exec <instance> -- <command> [args...]` (`ExecCommand`) runs the command in a running instance through `ExecScript` (`common` `incus/`) as `agentuser` in a login shell, in the template's workdir, with no terminal and stdin only under `-i`.
It never starts or stops the instance: one read refuses a missing or stopped one, and a running one lacking its boot's secret gets it (`InstanceLifecycle.giveSecretIfMissing`) only when isx made it (a `parent` stamp), as `isx ssh-proxy` does; a failed delivery is a warning.
It exits with the command's code (128+n for a signal, since `ExecScript`'s inner bash waits for it), or `ExecCommand.ISX_FAILED` (125) when isx fails instead: before the command runs, when the exec fails under it, or when Incus gives no exit code.
Each word after `--` is shell-quoted, so the guest's `bash -c` gets it as one word.
Whenever isx stops waiting it kills the command's session in the guest: a shutdown hook on interrupt, and isx itself on a failed exec, a missing exit code or a closed stdout (`ClosedOutputGuard`, exit 141; a closed stderr is only discarded) (design/instances.md "Running one command: `isx exec`").
`isx ssh-proxy --start` uses a running container no isx process holds as it is only when its boot holds its secret (`InstanceLifecycle.readyForThisBoot`, one read per connection), and prepares any other.
Without `--start` (a plain `ssh <name>`) it never starts anything, but a running box whose boot lacks its secret is given it from the same read (`InstanceLifecycle.giveSecretIfMissing`, reporting to stderr only), as `isx mcp` does (#1975).
An instance without `Metadata.PARENT`, which `InstancePrep.prepare` refuses, is connected to but never given a secret.
`isx branch --owner <name> [--owner-id <id>]` stamps `Metadata.OWNER`/`OWNER_ID`, ownership keys no copy inherits (`Metadata.isOwnershipKey`, used where copies drop `mcp-*`); `BranchCommand.ownerProblem` validates both before anything is made.
Only the ProxyCommand `isx branch --format=json` hands out has `--start` (`SshKeyManager.proxyCommand`); the Host block never does.
The Host block keeps `StrictHostKeyChecking no` and names isx's managed `known_hosts` with `HostKeyAlias <name>` (#1863), so a client that forces strict checking (herdr) finds the key.
The readiness probe prints the guest's host keys (`HostKeys.GUEST_SCRIPT`), `waitForReady`/`pollUntilReadyOutput` return them, and `SshKeyManager.pinHostKeys` writes `<name>,<address>` lines only when they changed: no request is added to the branch or start path.
`HostKeys.parse` trusts nothing from the guest but a checked type and blob; isx writes the host field (design/instances.md "Host keys pinned by the instance's name").
`isx ssh-proxy --start` installs `StdioGuard` and relays the guard's stdin and stdout, since a start prints progress and stdout is the SSH stream; without `--start` it relays `TerminalStreams` as before.
`isx branch --format=plain` stays the name alone; its new fields are in `json` only (`BranchCommand.record(name, owner, ownerId, reach)`).
`isx destroy --owner` (`DestroyCommand.destroyOwned`) fails closed on `drivers:` (`Drivers`, config.yaml only), then deletes through `deleteHeldIf` on the owner stamps; a missing instance is success.
A plain destroy of an owned instance goes through `confirmDestructive`.
`isx list`'s `OWNER` column (`ListCommand.ownerCell`) folds in `isx mcp`'s standing, the holder first and never its grant (#3895); `owner`/`owner_id` are appended to its formats.
The TUI's instance table shows the same column only when some instance is owned and the panel is at least `MainScreen.OWNER_COLUMN_MIN_WIDTH` wide (`TuiOwnerColumnTest`); the instance details always show the owner (`InstanceDetailView.ownerDetailRows`).
`integrations/orca/isx-orca-recipe` is Orca's recipe contract over these commands, in bash and `jq`; `OrcaRecipeScriptTest` runs it against a stand-in `isx` and pins the exact `isx` command lines it runs and the result it prints from a recorded `isx branch --format=json` output.
The stand-in does not check that isx accepts those flags or still prints those fields, so a change to either must update the script and the recorded output together.

**Output for scripts goes through `OutputFormat`.**
A query command offers `--format=table|plain|json` (#1036) by parsing `--format` with `OutputFormat.parse` (`OutputFormat.resolve` where there is also a `--plain`), building each result once as an ordered `Map<String, Object>` (a `LinkedHashMap`; maps need no native reflection registration) in a package-private `record(s)` method, and handing it to `format.print`/`printOne`.
`table` stays the command's own human output.
A listing, one row per thing with a column per field, declares its fields once in an `OutputSchema` instead (`AgentCommand.SCHEMA`), which prints all three formats and gives the command `--fields` (#3938).
Call `SCHEMA.select(format, fields)` before gathering anything, and skip a source that `selection.includes(...)` says no printed field needs.
`OutputSchemaGateTest` lists the commands not on it yet, and the two that stay off it.
`plain`/`json` are a contract: fields are added at the end, never renamed, removed or reordered, so a field change needs a golden test update that says so (`ListCommandOutputTest`).
They carry no header, padding, colour, glyph or prose, no results is empty output (or `[]`), and diagnostics go to stderr.
Such a command warns with `BuildOutput.warnAside`, never `warn`, which ends with a blank line on stdout (design/terminal.md "One output seam").
Times are ISO-8601 with offset (`Metadata.createdIso` for a `created` stamp: a legacy date-only stamp stays a date, an unreadable one is `null`), an unreadable Incus listing is an `IncusException` (exit 1), never an empty list, a command line aesh cannot parse exits 2 (the exit-code table in `docs/CLI.md`, "Scripting isx"; `ExitCodeTest`), sizes bytes, absent values `null`/`-`.
No value reaches the terminal with a control character raw (#1118): `plain` turns each into a space, bidi embeddings, overrides and isolates too (`OutputFormat.oneLine`, lossy), `json` escapes the same set, `OutputFormat.isControl` (exact: `\t` `\n` `\r` `\b` `\f` for tab, line feed, carriage return, backspace and form feed, `\uXXXX` for every other one), and the `isx list` table and TUI show an instance stamp through the same `oneLine`, as the `isx templates` and `isx tools` tables and `isx templates edit`'s validation findings and `isx init`'s credential prompts (#1222) and `HostResourceSetup`'s build and start notes (#1235) show definition text (#1133: project-local definitions are untrusted).
`isx overview` (`OverviewCommand`, #2241) is the one command that reads the proxy's event log, on demand; its fields are pinned by `OverviewCommandTest`.
It also runs `WorkState`'s read-only script in each running guest (fails closed: `unknown`, never `clean`) and asks GitHub about the pull requests with each instance's own account (`PullRequestStates`, no request without one), both on demand only.
The same exec reads the newest sessions of Claude Code, Codex, Pi, Antigravity CLI, Gemini CLI and Copilot (`JsonlSessions`: `ClaudeSessions`, `CodexSessions`, `PiSessions`, `AntigravitySessions`, `GeminiSessions`, `CopilotSessions`) and of opencode and Bob (`SqliteSessions`: `OpencodeSessions`, `BobSessions`, each database through `sqlite3 -readonly`), one `GuestRead` section each.
Sessions in a layout no reader knows are only found (`UnreadSessions`, first among the sections), and their agent named as not read: Gemini CLI's chats saved whole as `.json`, a file directly in Copilot's `session-state`, and an Antigravity CLI conversation with no transcript; a new coding agent gets a reader or such a check.
A reader is written from session files the agent itself wrote; with no account at hand, the agent is run against a local stand-in model (Copilot's `COPILOT_PROVIDER_BASE_URL` with `COPILOT_OFFLINE`, Gemini CLI's `GOOGLE_GEMINI_BASE_URL`, Bob's `BOB_GATEWAY_URL`), as the fixtures in `cli/src/test/resources/agent-sessions/` were.
So `untouched` (`AgentSessions.Summary`) needs every read to have succeeded and nothing to say the instance was used; a reader that failed names its agent as not read and leaves the others' sessions shown (`AgentSessions.merge`).
Two or more closing messages are merged by one model call on the instance's own Claude account (`SessionMerge.target`, no call without one), cached per incarnation against a hash of the whole question (`SessionMerge.Cache`).
`isx list` outside the TUI (`ListCommand.printListing`) reads the instance listing once, at `recursion=1`, and never loads definitions.
A column that needs live state (`recursion=2`) would make every listing wait for each running instance; design/terminal.md "Output for scripts" says which instances are still asked for their own state.
Templates are excluded by the `base` type, never by the `tpl-` prefix (which is why `BranchFlow` stamps `clone` in the copy request: a half-made branch must not pass for a template).
The prefix is only a convention: `isx doctor` reads the type too, and `isx templates new`/`edit` use a name as given (design/templates.md).
Its request count is pinned.
Its fields are `name`, `status`, `ipv4`, `parent`, `runtime`, `created`, `mcp_state`, `mcp_purpose` (#1053: `McpStanding`, `null` for an instance no `isx mcp` session made), `base_image` (#1657: `BaseImageAge.tag`, the `image.incus-spawn.tag` Incus copied from the image) and those added since; `docs/CLI.md`'s "Scripting isx" lists them.
Every query command has it, plus `isx branch` (the new name alone).
`isx templates` adds build state and staleness from `TemplateStaleness`, the same judgement as the TUI's `! △ ↑` marks and `isx build --out-of-sync` (`Staleness.outOfSync()` says which count), so a change to what counts as stale goes there, never into one caller.
`isx templates new --from` and `isx templates validate` share the edit loop's check, `TemplateValidator.validate(yaml, location, known)`, whose `TemplateFinding`s carry the field at fault and whose `TemplateReach` lists what the definition reaches beyond its instance (#2076); a new template check goes there, so all three report it, and a new way a definition reaches the host goes in `TemplateReach`.
A finding that reads host state rather than the definition, such as a missing credential (`TemplatesCommand.credentialFindings`, #2163) or a tool the build would skip (`TemplatesCommand.toolFindings`, #2291), is added by all three callers instead, through `TemplatesCommand.hostFindings`.
An unknown tool is only a warning there, so a template can be saved before its tools exist; `isx build` refuses it before building anything, up front for the templates a run is sure to build and again in `buildSingleImage` (`BuildCommand.requireKnownTools`, #2291).
In the same checks it refuses a tool with no distribution for the host's architecture (`ToolSetup.unsupportedOn`: a tool file's `architectures:`, else its downloads' `arch`; `BuildCommand.reportUnsupportedTools`, #2357), never skipping it; the template check warns about it for every architecture in `BaseImagePin.ARCHES`, whatever the host's (`TemplatesCommand.unsupportedFinding`, #2368).
`isx tools validate <file|name>` (`ToolsCommand.Validate`, #2291) is the check of one tool file: `ToolDefValidator.validate`, the loader's `embeddedTokens` warnings, and a warning per `requires` entry isx does not know, over a fresh `ToolDefLoader` rather than `RuntimeServices.toolDefLoader()`, so a file just written counts; its JSON (`name`, `path`, `valid`, `findings`) is pinned in `QueryCommandFormatTest`.
Both `validate` commands add, as errors, why the load refused the file they check (`LayeredDefinitions.refusals`, #3832); the edit loop and `--from` do not.
`isx validate <file>` (`ValidateCommand`, #2464) takes the kind from the schema line, else the name or `--kind`, hands a template or tool to the two validators above, and checks `config.yaml` (section accessors' warnings against the proxy's own domain sets, `UnreadConfigKeys`) and `mcp.yaml` (`McpConfig.parse`, on the text read once, so a pipe or `-` is checked as given) itself; its JSON is `kind`, `path`, `valid`, `findings`.
A template pinning an unconfigured account refuses the whole build up front; only `--all`, `--missing` and `--out-of-sync` with `--skip-missing-accounts` skip it and its descendants instead, warning once per pinning template (`BuildCommand.skippedForAccounts`, #2345, design/templates.md).
`--out-of-sync` calls `assess` on the same one listing; a named build's parents go through `BuildCommand.isImageOutdated`, which calls its `versionOutdated`, `definitionChanged` and `parentRebuilt`.
`isx build` of a built template with no loaded definition refuses, never rebuilding from its `build-source` stamp; `MissingDefinition` says why (renamed, out of scope or gone), and the TUI's `◌` and `isx doctor` read the same (design/templates.md "A template with no definition here is never rebuilt").
`QueryCommandFormatTest` pins each JSON shape and `ExitCodeTest` the shared rejection.
Work that prints progress runs under `BaseCommand.withStdoutOnStderr` (its swap is the gate class `StdoutOnStderr`), the machine formats never prompt, and the exit code is the table's.
See design/terminal.md "Output for scripts".

**Confirmations that delete data fail closed.**
`BaseCommand.confirm()` proceeds when there is no terminal (and never reads stdin), so `echo n | isx ...` answers yes.
`confirm` and `confirmDestructive` ask through `Prompts.terminal()`, null unless stdin and stdout are a terminal (#1703).
On JDK 25 `System.console()` is already null when either is redirected; `terminal()` also guards against a console that exists with stdin redirected (JDK 22 to 24, or `-Djdk.console=jdk.internal.le`).
Anything that deletes data -- `destroy --all-*`, `clean`, `reset`, `vm reset` -- uses `confirmDestructive(prompt, skip, skipFlag)` instead.
Without a terminal (`System.console()` null or `!isTerminal()`) it throws `NoTerminalException`, which `BaseCommand.execute` reports as an error with exit status 1, naming the flag that skips the question.
Declining at the prompt is still a successful exit.
A clean that also deletes the DNF cache volume lists it with what it deletes and deletes it only on that same answer (`CleanCommand.DnfCacheVolume`, #1627).
`isx clean dnf`, whose whole job is that volume, exits 1 when it could not ask Incus whether the volume exists or could not delete it, rather than reporting nothing to clean or success.
`confirm()` stays for disruptive but recoverable actions (`vm restart`, `vm resize`); `BuildCommand` keeps its own proceed-without-a-terminal confirm, which CI relies on.

**Tidying state never takes the instances (#1155).**
On macOS `Environment.vmDataImage()` sits in the state directory but is the whole Incus pool and database.
`isx clean state`/`all` and `uninstall.sh` delete the rest of the directory and keep it unless `--delete-instances` is given (`CleanCommand.cleanDirs`), and say so.
A new command that deletes `vmStateDir()` does the same; `isx reset` and `isx vm reset` are the commands that wipe it on purpose.
A kept disk is only as intact as the VM's stop.
`VmManager.stop()` returns a `StopResult`, and `isx vm stop --require-clean` exits 4 when the VM was `SIGNALLED` rather than shut down (every stop of an appliance from before #881), which `uninstall.sh` turns into its warning.
A caller about to delete the disks stops with `stopToDelete()`, which does not warn and does not ask the guest.
`stopLocked` asks the guest first, through the agent's `shutdown` verb (`VmAgentClient.shutdown()`), and waits up to 30 s for the launcher to exit by itself: the launcher's own stop cuts the disks off, so without the verb every stop is a hard power-off that loses up to five minutes of btrfs changes (`commit=300`; appliance/DESIGN.md "Stop sequence").
A stop that failed exits 1 with or without the flag; exit 4 is opt-in so `isx vm stop && ...` keeps working.

**Emptying the cache keeps the lock files and refuses while it is in use (#3616).**
A command that deletes one of isx's directories keeps `LockFiles.in` and deletes with `LockFiles.deleteAround`, never with `HostFile.delete` itself (#3702).
One that deletes `Environment.cacheDir()` also calls `CacheUse.refuseWhileInUse` before its question and again after the answer.
A new `HostLock` in the cache directory lives under `Environment.lockDir()` or is added to `LockFiles.in`; in the state and config directories its name is enough (design/instances.md "Lock files outside the cache").
Directly in `Environment.lockDir()` its name starts with a dot, or an instance of that name would share the lock; `HostLock` refuses any other (design/derived-names.md "Names isx fixes and names a person gives").

**Removing isx's directories never takes what a person wrote (#2666).**
`isx init` offers `~/.config/incus-spawn/incus-spawn-templates` for the templates checkout, so deleting the config directory whole deleted uncommitted work.
`isx reset`, `isx clean config` and `isx clean all` keep a configured search path inside any directory they remove and a Git checkout inside the config directory (`KeptPaths`), and say which.
The Git rule stops at the config directory, since isx prepares Git repositories of its own in the cache.
Before they delete anything they archive what they will delete from the config directory to the current directory (`ConfigBackup`), read it back, and delete nothing when that fails.
With `--no-backup` they do not write the archive, and `--skip-confirmation` alone still writes it.
`uninstall.sh --purge` keeps the Git checkouts, since a script cannot read the search paths, and does not write an archive.
Its plan names each checkout it keeps before it asks (#2685).
A `config.yaml` that cannot be read leaves the search paths unknown, which the plan says in a warning.
A new command that deletes `configDir()` goes through `KeptPaths`, `ConfigBackup` and `FileTrees.delete(root, keep)`.
The rationale is design/init.md "A reset keeps what a person wrote".

**Remediations act through isx, never name an `incus` command (#986).**
Doctor and build say what is done and do it through `IncusClient` (REST, so the same on Linux and over the macOS vsock tunnel, whose host has no `incus` CLI).
A destructive step on a trust gate still asks, at a terminal, via `Prompts`.
`NoIncusCliHintTest` fails on any `"... incus storage|profile|move|image|network|remote|console|config ..."` literal in `cli`, `common` or `proxy` outside its allowlist (Linux-only `isx init` setup hints, the Linux arms of `unknownRemoteMsg` and `gatewayUnavailableHint`, and the proxy's Linux `--gateway-ip` check, #1139).
See design/doctor.md "Doctor and build remediations act through isx".

**A shell without a terminal is skipped or refused, never retried.**
`isx branch` with no terminal (`IncusClient.hasTerminal()` false: stdin or stdout redirected) reports the branch, says how to connect, and exits 0 without a shell.
`isx shell` refuses with `NoTerminalForShellException` before starting the instance.
`isx run`'s shell paths get the same exception from `interactiveShell()`.
Either way exit status 1 comes from `BaseCommand.execute` (#1027).

# Init and Versioned Completion

`InitCommand` runs first-time setup (dependencies, Incus, firewall, CA, proxy service, etc.).
On Linux it also installs a tightly-scoped NOPASSWD sudoers rule (`configureBtrfsUsageAccess` -> `/etc/sudoers.d/incus-spawn-btrfs`) permitting only read-only `btrfs qgroup show`/`subvolume list` plus `btrfs quota rescan` (rebuilds accounting counters, never touches data — the auto-repair for inconsistent qgroups, see `BtrfsUsage`) against the CoW pool mount, so the non-root TUI/build can read referenced sizes for per-template disk accounting and repair them when btrfs flags them stale (checked by `visudo -cf` as root, as the copy beside the target, before the rename).
Commands that need a working environment call `InitCommand.requireInit()`, which auto-launches init if it hasn't completed.
Completion is tracked by a sentinel file `~/.config/incus-spawn/.init-complete` containing `INIT_VERSION` -- a version integer defined in `Environment` (in `common`, so `isx-proxy` reads it too).
Every init step is idempotent, so re-running is safe.
**The sentinel is written before the last step installs, upgrades or restarts the proxy service** (`completeWithMacOsServices` / `completeWithProxyService`: ask, mark, then act), never after it.
`isx-proxy` exits `EXIT_CONFIG` without the sentinel, so a service installed first fails its first start, and init reports a proxy that is not responding (#938; launchd retries only after its 10 s `ThrottleInterval`, systemd not at all).
A step added to init goes above that one.
`InitServiceStepTest` pins the order.

**Interactive prompts read from `Prompts`, never a `Console`, and show their questions through it.**
`java.io.Console` is final, so a method that takes one is reachable only by a human at a keyboard -- which is how the credential flows shipped bugs no test could catch (#740, #772).
Each interactive step is split in two: a thin entry (`setupGitHubAuth()`, `setupClaudeAuth()`, `setupGenericToolCredentials(name, tool)`, `selectCredentials(tools)`, `setupPathList(...)`) that prints the step header, loads the config and gets `InitCommand.prompts()`, and a package-private overload on `CredentialSetup` taking `(SpawnConfig, Prompts)` that holds all the logic.
`InitCommand.prompts()` is `Prompts.terminal()`, so a console whose stdin is piped (a JVM under `-Djdk.console=jdk.internal.le`) never answers a credential or an approval (#2075).
Effects outside the process are package-private overridable seams on `CredentialSetup` -- `verifyGitHubToken`, `verifyAnthropicApiKey`/`verifyOauthToken`/`verifyVertexConfig`, `ghCliLoggedIn`/`readGhAuthToken`, `openUrl`, `env`, `hostHasCommand`, `runClaudeSetupToken` -- and on `InitCommand` -- `hostHasCommand`, `proxyServiceActive`, `macOsServicesInstalled`, `upgradeProxyService`, `installProxyService` -- which the flow tests override.
Flow tests: `GitHubAuthFlowTest` (incl. the commit-email choice, `chooseEmail`), `ClaudeAuthFlowTest` (incl. credentials detected in the environment), `CredentialPromptsTest`, `PathListPromptsTest`, `AccountMenuTest`, `InitServiceStepTest`.
Tests drive flows with `ScriptedPrompts`, which fails if a value scripted as a secret is read through an echoing `readLine()` (or vice versa) and answers `null` (EOF) once exhausted, like `isx init </dev/null`.
`@ExtendWith(IsolatedHome.class)` is required for anything that can reach `config.save()`, which otherwise writes `target/test-home/.config/incus-spawn/config.yaml`, shared by the module's tests: surefire points every test JVM's `user.home` there so the developer's real one is never touched (#2426).
It also gives `CredentialSetup` an empty `FakeIncusDaemon` (`CredentialSetup.replaceIncus`, `IsolatedHome.incus()`), so an account flow never reads the developer's instances, which made it ask questions no test scripted (#1965).
Secrets are read with `askSecret(prompts)`, never a bare `readPassword()`.
Nothing is echoed, so every pasted secret gets a receipt, `Received N characters (<masked>)` (`CredentialSetup.received`, #2565): a plain line with no tick, printed before the check and before any question that comes ahead of the outcome line.
The step's one outcome line then says the credential was saved, verified or `not checked` (#2528); `GitHubAuthFlowTest` asserts the raw token never reaches stdout.
A new secret prompt goes through `CredentialSetup.askSecret`, or calls `received` itself once it has ruled out the answers that are no secret (`SecretReceiptTest`).
New prompts in init follow the same shape: take `Prompts`, route any network or host call through an overridable method, and add a flow test asserting what reaches the file on disk.
A question with several alternatives goes through `Prompts.choose` (#2492): a blank line, the question as its lead-in with no "Choose one" after it (#2528), the options indented as a group, one shared note after the list, and a prompt that says what Enter does in one of two forms: `Choice [1]:` where Enter takes a choice (`Prompts.chooseDefault`), `Choice, or Enter to skip:` where it does something no choice does, and `Choice:` where it does nothing.
A question that takes several answers, such as Credential Setup's, goes through `Prompts.chooseSeveral`, the same layout, whose lead-in ends "Choose one or more:" since taking several is not what a list suggests.
A step never indents its own menu lines.
The host-setup confirmations (Incus install, subid, CoW pool) ask through the same `Prompts` (`askYesNo`).

**Init output** (#906).
Init keeps its own frame -- the boxed, numbered step headers and the `┃` hint bar -- but the lines under a header follow these rules.
Which kind each line is (live step, note, step, step detail, success) and that its label is bare are the rules of `.claude/rules/terminal-output.md`, "Five kinds, and bare labels".
*The step counter is derived, never written down*: `runSteps(setup, finish)` counts its lists, Credential Setup and the credentials chosen there, so `[n/N]` adds up on every path (credentials or none, Linux or macOS) and the last step reads `[N/N]`.
Until Credential Setup's choice the total reads `[n/N+]`, so a total that grows at the choice was never shown as final.
Each step is an `InitStep` (id, title, hint, work, planner) in one of the lists `runSteps` takes, and `begin` shows its header, so a step shows exactly one and never calls `startStep` itself.
A step that asks nothing joins one "Installing what isx needs on this computer" block instead (`InitCommand.PLUMBING`: Incus, user namespace mappings, storage and network, the firewall, the proxy, its CA, the SSH key and DNS).
`begin` shows only the lines the step prints itself, with no header, hint or number, and `runSteps` leaves it out of `[n/N]` (#2406).
A plumbing step that throws prints its hint with its error, since the block no longer shows it on the way.
`--plan` keeps every hint.
The steps only an established user can answer (`InitCommand.DEFERRED`: `credentials`, `search-paths`, `code-directories`, `mcp`, `podman`) each run alone as `isx init <step>` (`runOne`, #2407).
`agent` is in `DEFERRED` too: the first run's agent and account questions and its `tpl-agent.yaml`, for a host that completed init without one (`setUpAgentTemplate`, #3604).
A re-run at a terminal (`rerun`: init completed here before, by its marker of any version, `table` format, no answer flags) leaves them and Credential Setup out of the walk, and ends with a menu of them read from their planners (`offerMenu`).
The walk, `--plan` and the menu take `podman` only where `HostSetup.podmanStepApplies` (design/init.md "Nothing is taken from experienced users").
Without a terminal, in a machine format, or when `requireInit` starts init for another command (`automatic`), there is no menu, and the walk is as before except that an automatic re-run at a terminal skips them too.
`isx doctor` notes each of them but `agent` that is not set up (`DoctorCommand.notSetUp`), never as a problem.
`isx agent [<agent>|none]` (`AgentCommand`, #2409) shows or sets `preferred-agent` in `config.yaml`, one of the tools with `codingAgent()`, and lists each with what `HostAgentProbe` found of it.
`ExampleTemplate` gives the text of `tpl-agent.yaml` for an agent (the schema modeline, `parent: tpl-minimal`, the agent in `tools:` and, when it has an action, as `default-action`) and writes it to the user's images directory only when no file is there.
It lists `gh` after the agent when `config.yaml` holds a usable GitHub account, since that tool gives the machine the account's access and Git identity (#2535).
`ExampleTemplateTest` validates it for every agent, so a new agent is covered or fails it.
The two service steps ask whether to install in that walk, so they keep their header there.
**The first run** (#2412, design/init.md): at a terminal, in `table`, with no init-complete marker or with `--all` (`isFirstRun`), `runFirstRun` asks its questions first (the agent, its account found through `agentGaps`, a GitHub account, then the Git identity after a skip, then on a Linux host whose AppArmor restricts user namespaces whether to lift that, carried to the setup as `liftUserNamespaces`, and on a Mac set up for the first time how much memory the VM gets, `VmMemoryStep`, before the VM first starts), then runs `firstRunPlumbing` as one block (`allPlumbing`: every step joins it, DNS and the services included), writes and builds the example template and offers to open it.
A run with no terminal or in a machine format keeps the walk above, and a host with the marker gets the menu.
The continuation under `sg` asks nothing: the answers that store nothing travel in `ANSWERS_ENV` (`FirstRunAnswers`).
`--all`, or `a` at the welcome, is the full walk (design/init.md "The full walk"): a step it adds asks with the other questions, never in the setup, and what it decides goes in `walkWords` and comes back in `takeWalk`, or the continuation loses it.
A new step goes in the first run or in `DEFERRED`; `InitFirstRunTest#everyStepIsInTheFirstRunOrInTheMenu` fails a step in `planSteps` that is in neither.
Its closing message (`firstRunNextSteps`, #2528) numbers what is left in the order it is done, one command to a line, and no line may be wider than the box (`InitFirstRunTest#noLineOfTheClosingMessageIsWiderThanItsBox`, and `#everyLineOfTheClosingBoxEndsAtItsBorderAsTheTerminalDrawsIt` with escapes on).
The first run's text follows the nine rules of the review on #2528 (design/init.md "The first run's words"): "instance" and "this Mac"/"this computer" (`Platform.thisComputer`), the words of every other flow, and a line never wider than the frame (`Lines.wrap`).
`InitTranscriptsTest` writes a transcript of every branch to `cli/target/init-transcripts/` and fails a line wider than the frame; a new branch of the first run adds one.
A new way to run init outside the first run, such as another step that runs alone, adds a flow to `InitAgainTranscriptsTest` the same way.
It words each branch for its own platform through `Platform.wordedAs` (#2588), so text says the computer through `Platform.thisComputer`, never as a literal.
Its whole runs that run the setup's own steps also run the real build over `FakeIncusDaemon`, through `InitCommand.newBuild` and `BuildCommand`'s seams (`incusClient`, `requireInit`, `requireProxy`, `newDownloadCache`, `baseImageReleases`), with `OfflineDownloads` answering the base image and Claude Code's installer (#2588); a built-in tool that downloads on the host gets a case in `OfflineDownloads.over` before a whole run builds it, since a YAML tool's downloads are not answered there.
A header of the first run's questions recaps the answers so far above its title (`InitCommand.Answered`, filled in `askFirstRunQuestions`); a new question of the first run adds its line there.
An account a credential step saved without a passing check gets the `⚠` mark and "not checked" there, never a tick: the step records it with `CredentialSetup.savedChecked` at each save (#2587).
A new agent that needs something of the person at its first start returns it from `ToolSetup.firstStartNote`, and `InitFirstRunAccountsTest` runs the account step of the agents that spend another tool's account.
A local sign-in `HostAgentProbe` found for the chosen agent is acknowledged in its account step (`InitCommand.localAgentSignIn`), and `InitCommand.buildTemplate` runs with `BuildCommand.warnMissingAccounts = false` so the closing box is the one place that names each account the template lacks, every one of them, in order.
*Report outcomes, not attempts*: a success line ("Configured X") prints only once every command of that step succeeded.
When a file is in place but applying it failed, say it applies after a reboot, as the sysctl, NetworkManager and KSM steps do.
A step that runs several commands runs each through `ran()`, which names the one that failed, and combines the results (`ok &= ran(...)`, never short-circuiting, so the remaining rules are still applied) before choosing between its success line and a warning (#1102: the firewall and PREROUTING steps).
*Host commands are captured*: `runHostQuiet` shows a command's output only when it fails (as `Container.runQuiet()` does in build), so firewall-cmd's `NOT_ENABLED`/`ALREADY_ENABLED` chatter on success never reaches the step.
*Each host change is a live step* (`BuildOutput.liveStep`, #1791): a ✓ once its commands succeeded, and a ✗ when one failed, below the output and warning that command's failure printed.
`runHost` captures a command's output too, into the client log, and shows a failed command's last lines under its step.
A `sudo` through either releases the terminal only when sudo asks (`SudoPrompt.run`, #2595), since a password prompt on the tty bypasses the stream guard.
The subid write is a `RootFile` write like the others below, so its one sudo asks through `SudoPrompt.run` as well.
A root-owned file the run writes goes through `RootFile`: `stage` the content, then run its `replace` (a file of isx's own, given its mode), `replaceKeepingMode` (a file of the system's) or `replaceSudoers` (a sudoers rule, checked by `visudo` as the copy that lands) through the step's runner, never `sudo cp`, `sudo install` or `sudo tee` onto the target, which leave it half written on a power loss (design/host-files.md "Root-owned host files are renamed into place by root").
`InitStepOutputTest` pins all three; `InitFirewallOutputTest` pins the firewall steps.
A `--no-sudo` script line that writes a root-owned file calls `RootFile.FUNCTION` with the same arguments, its content on stdin, never `install`, `cp`, `tee` or a redirect onto the target; `InitPlan.script` defines the function in the header, and the plan's `sudo_script` puts the definition before a step's lines that call it (`InitPlan.runnableAlone`), never into a change's own lines, so its record key stays the same.

**`isx init --plan`** (#2073) lists the same `InitStep`s (`planSteps`, in the run's order, with the unnumbered dependencies or VM, and the git remote helper), each assessed by its planner.
A planner only reads: no sudo in any form (`query` refuses it; Sanne on #2091), no prompt, Incus GETs alone, and on macOS no VM start.
What only root can read is `InitPlan.Assessment.notChecked`: a note saying what was skipped and why, the change the run may make, and the sudo commands a person runs to check it (`check_commands`).
firewalld is read without sudo only where `pkcheck` grants its read actions without interaction (or polkit is absent), so no agent shows a password dialog; the btrfs sudoers rule is read only when its file is readable.
It never runs a command that starts something: the MCP step reads Claude Code's `~/.claude.json` (`claudeMcpEntries`), since `claude mcp get` starts `isx mcp`, whose orphan sweep stops and destroys instances.
It shares its commands and checks with the step's run, as constants or helpers both call, so the two cannot drift; `InitPlanTest` runs both on the same fake host and compares the commands.
A step is `done`, `pending`, `optional` (it only offers) or `unknown` (unreadable without sudo), and names who must act: `none`, `sudo`, `secret` or `approval`.
A new step gets a planner and a test of it; its JSON fields (`InitPlan.record`) are a contract.
Credential Setup's planner adds `HostAgentProbe.note` to its `note`: the coding agents found on the host, read by `HostAgentProbe.probe()` (#2408), which `isx doctor` also lists as `NOTE` findings (`DoctorCommand.hostAgentFindings`).
The probe reads files and the environment only, never runs an agent or opens the Keychain, and returns no credential (`HostAgentProbeTest` puts one in every fixture); an agent whose files do not read or parse is not found.

**`isx init --no-sudo`** (#2074) runs nothing as root: `Privilege.forbid()` makes every guarded runner refuse a command that elevates (`Privilege.check`, called by `InitCommand`'s runners, `CowPoolBacking.runCapturingStderr`, `ProxyService.runQuiet`, `UfwCheck.readBeforeRules` and the rest; `PrivilegeGateTest` holds every file naming `"sudo"` to it).
`privilegedStepsLeft` plans, collects every sudo change of a step not done (`InitPlan.privileged`), writes their root lines (`InitPlan.Change.script`, the plan's `sudo_script` without the function's definition) as one script to `Environment.privilegedInitScript()`, and exits `EXIT_WAITING_ON_PERSON` (75).
A change with no lines (no package manager) is the person's and stops the run with exit 1.
On apt, an install's lines start with `HostSetup.APT_REFRESH` (`installChange`), which runs `apt-get update` once per script and only warns when it fails, so a fresh Debian or Ubuntu host's lists are there before its first install.
The run with sudo does the same through `HostSetup.install`: `sudo apt-get update` once before its first apt install (dependencies, Incus, firewalld), a failure only warned about (`InitAptRefreshTest`).
On UFW, whose `before.rules` only root reads, the script edits the file as it runs (`UfwScript`): an `awk` program places isx's marked blocks as `UfwCheck.insertNatBlock`/`insertFilterRules` do, a copy is kept and put back if `ufw reload` refuses the result, and a FORWARD block an older isx wrote into another line (#1932) stops the script for a run with sudo to move.
Marked blocks the step replaces that are not whole (an END first, or a BEGIN never closed) stop it with the file untouched, and only the first of each is replaced, as the Java does.
A restore UFW refuses too is reported as rules that may not be loaded, with a non-zero exit.
`UfwScriptTest` runs the lines with every `awk` the host has (gawk, mawk, busybox, macOS's) and holds the result to the Java's.
The script appends each change's key (`InitPlan.key`, a hash of its lines) to `/var/lib/isx/init-applied`; a not-checked change whose key is there, or whose lines all are as single-line keys (`InitPlan.made`), counts as made, and a checked one still pending after the script ran is warned about, not scripted again, unless its step has a change the record lacks: then the whole step is scripted, its restart or reload included.
Once nothing is left, the steps run with their root parts reduced to a note of what the script did (`HostSetup.doneByScript`): no `sudo -v`, no dependency install, Incus, subids, firewall, redirect, sysctl, KSM, btrfs rule or linger.
The redirect's lines read the gateway from the bridge as the script runs, so a fresh host needs one script.
The script detaches its stdin first (`exec </dev/null`): `incus storage create` and `incus network create` read a YAML config from any stdin that is not a terminal, so run from an agent's shell the script would wait forever (found on a real Fedora VM); its files come from here-documents, which bring their own.
The run's own pool create, `CowPoolBacking.runCapturingStderr`, detaches it the same way, for `isx init` and doctor alike, and keeps its stdout in the client log.
The btrfs rule names btrfs as `HostSetup.btrfsPath()` finds it, a fixed search (the root-owned system directories first, /usr/local last, never the shell's `PATH`) that the script's lines repeat as they run, after it installed btrfs-progs: the rule is right in one round, and its lines and key are the same before and after the package exists, from any shell.
`planEntries()` passes the plan through `InitPlan.withRecord`, so `--plan` and the summary report what the script recorded as done, its check commands kept; once nothing is left for root, `privilegedStepsLeft` removes the script.
A step that finds root work as it runs hands it over too, by throwing `InitCommand.WaitingOnPerson`, which `runInit` turns into `handOver`'s script and exit 75: the MITM step does when this run moved the bridge off a host route (the redirect moves from the old gateway), or when firewalld shows the redirect missing and the record lacks it (`HostSetup.redirectLeftUnderNoSudo`).
The old gateway is kept in `Environment.initBridgeMovedFile()` until the record shows the move made: the plan's MITM step names the move (`HostSetup.movedRedirect`, read only), so the script stays the plan's `sudo_script`, and a `--no-sudo` run that sees it made forgets it (`forgetMadeBridgeMove`), as does a run with sudo that moves the redirect itself.
A redirect the record shows run but still missing is warned about and the step ends incomplete (`warnIncomplete`), never as done.
Storage & Network has a `--no-sudo` branch: no pool stops the run naming `sudo incus admin init --minimal`, and no CoW pool (the script tolerates a failed create) is warned about with its create command, never created.
`Privilege.elevates` reads every argument of a wrapper (`env`, `timeout`, `nice`, `nohup`, `stdbuf`, `setsid`, `ionice`, `chrt`) and of a `sh`, `bash`, `dash`, `zsh` or `ksh` script for an elevating command word.
`InitNoSudoTest` pins the fresh host's script, that it is the plan's `sudo_script` with the function defined once, the record, and the guard.

**`isx init` without a terminal** (#2075): `--search-path`, `--code-dir`, `--fork-templates`, `--service`/`--no-service` and `--git-identity-from-host` answer the questions that are not secrets, terminal or not; `checkAnswers` refuses a missing directory or a contradiction before anything runs.
No option, variable or stdin path takes a secret (`InitAnswersTest.noOptionOfInitTakesASecret` names every option): Credential Setup without a terminal chooses nothing, and the credential is the person's `isx account add`.
A question no flag answers is skipped without a terminal and its step id recorded in `skipped`.
With `--format=plain|json` the run goes through `withStdoutOnStderr` and ends with `printSummary`: the plan's records read after the run, plus `skipped` and `declined` (the answer was no, typed or given by a flag such as `--no-service`), and exit `EXIT_STEPS_LEFT` (76) when a secret, an approval or an unrecorded root change is left (`leftForThePerson`).
Without `--format`, the exit codes are as before, so `isx init </dev/null` in CI still exits 0.

**The group init adds** (#1436).
A process gets its groups at login, so the `incus-admin` membership Incus Installation adds is not this run's.
When the socket refuses this process and the user is in the group, `continueInGroup()` runs the same command line under `sg incus-admin` (an inner `sg <primary>` keeps the user's primary group), and this process exits with its code.
The probe (`incusConnectivity`, `IncusClient.diagnoseSocket`) connects afresh, since `IncusClient` keeps a failed connect and step 3 must probe for itself.
The continuation sees `ISX_INIT_CONTINUED`, skips the banner, and `runLinuxSteps` starts it after Incus Installation; it closes with `GROUP_PENDING`.
`InitGroupContinuationTest` pins it, through `runLinuxSteps` with a fake `host()`, and with `hasSg`, `incusConnectivity`, `ownCommandLine`, `runContinuation` and `exit` as its seams.
Every other command that may reach Incus, `isx mcp` and the TUI included, continues through `GroupContinuation` (#2167), which `IncusSpawn.run` asks before aesh sees the command.
It reads only the socket's permission (`IncusClient.socketDenied`, a `stat` and an `access(2)` per socket path) unless that refuses this process, and marks its child `ISX_GROUP_CONTINUED`.
`GroupContinuation.SKIP_CONTINUATION` lists what is excluded: `init`, since its own continuation starts after Incus Installation, and `completion`, `setup`, `tools` and `validate`, which never reach Incus.
Never add a subcommand that needs Incus under one of those: in a session older than the user's `incus-admin` membership it would fail with permission denied, where `sg` helps every other command.
Take the command off the list in the same change instead.
`--version` is not excluded, since it asks Incus for the server's version.
`GroupContinuationTest` pins the continuation and the exclusions.
Surefire sets `ISX_GROUP_CONTINUED` for every test JVM, since an in-process `IncusSpawn.run` there would otherwise re-run the surefire fork under `sg` (#2201).
The permission-denied message names `sg incus-admin -c 'isx ...'` beside `newgrp` and a new login, for a session that can do neither.

**When to bump `INIT_VERSION`**: increment it when adding a new infrastructure step to init that existing installations need (new dependency, firewall rule, systemd service, config field).
A sentinel *older* than `INIT_VERSION` causes `hasBeenInitialized()` to return false, triggering a re-run on the next command.
Do NOT bump it for changes that don't affect host configuration (new template features, TUI changes, proxy logic changes).

The comparison is `>=`, not equality: the sentinel is a monotonic floor, so a binary that finds a *newer* sentinel treats itself as initialized rather than concluding init never ran.
This matters when two isx builds are installed at once (e.g. `/usr/bin/isx` and `~/.local/bin/isx`) -- under equality the older one both hard-failed the proxy service and re-ran init to write the sentinel back down, ping-ponging with the newer binary.
Never renumber `INIT_VERSION` downward.
