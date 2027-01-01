# Terminal output and the TUI

How isx writes to the terminal, for people and for scripts, and how the TUI keeps the screen.

## Terminal Output Visual Language

All multi-step command output follows a consistent visual language, centralized in `BuildOutput` (`common/.../util/BuildOutput.java`).
All output helpers live there; individual commands should not define their own ANSI constants or formatting patterns.
Beyond build/branch, this governs the other lifecycle commands too — `vm` (start/stop/resize), `destroy`, `update-all`, `update-base`, and `project` — plus the shared `VmManager`.
(`isx init`'s large interactive first-run flow is the one deliberate exception, kept in its own style for now: its boxed, numbered headers stay for a step that asks the person something (the steps that ask nothing show as one block, #2406), but the lines under them report outcomes rather than attempts, its `[n/N]` counter is counted from the list of steps rather than written down, and host commands show their output only when they fail (#906; the rules are in `.claude/rules/commands.md`, "Init output").)

**Every line under a header is one of five kinds, picked without judgement** (#1791):

1. Work that was done is a **live step** (`stepStart`/`stepDone`, or `ok(label)` when it was already complete when reported).
2. Work that was skipped is a **note** (dim): `Base image 'fedora-<release>-base' is up to date (fedora-<release>-<date>)`.
3. The command's own answer is a plain **step**.
4. Detail about the step above is a **step detail** (`stepNote`, `stepWarn`).
5. The block's closing line is the **success** line, drawn at the header's column.

**Labels are bare, and the terminal decorates them.**
A label in source is a bare phrase with no `...` and no period: `stepStart("Masking unnecessary services")`.
`TerminalOutput` adds the ellipsis on a plain terminal (`Masking unnecessary services... done.`) and the spinner and the `✓` on an ANSI one.
A decorated label (`"Launching x..."`) is right for neither: the ✓ line would have to undecorate it again, and the label reads as a pending action when it is not.
`StepLabelGateTest` holds it: the last string literal of a `step`, `stepStart`, `liveStep` (in its first argument, before the work), `ok`, `success`, `note` or `stepFail` call may not end in `...` or `…`, nor in a period for `stepStart`, `liveStep`, `ok` and `success`, whose text is a label while a step, a note or a failure can be a sentence of advice.

**Structure:**

- **Section** (column 0): `Refreshing 8 host repos:` or `Updating 6 template(s).` via `section(msg)`.
  Introduces a block of work at the left margin, preceded by a blank line.
  Use for top-level groupings; individual operations within a section get `header()`.
- **Header** (bold bullet): `  ● Building tpl-dev  [1/3]`, `  ● my-branch  ← tpl-dev`, or the generic `  ● Resizing VM data disk` via `header(msg)`.
  Identifies the top-level operation.
  Preceded by a blank line.
- **Group** (`▸` title, children one level deeper): `    ▸ Tools  maven-3, mx` via `try (var g = group(title, detail))`.
  Frames a batch of steps that belong together (packages, tools, skills, repositories); closing it leaves a blank line so the next top-level step does not read as part of it.
  `list(items)` prints a wrapping comma-separated list at the current indent (the packages being installed).
  `header()` resets the nesting, so a group an exception left open cannot skew the next operation.
  The group handed back is also where its lines go (#1935): `g.stepStart`, `g.note` and the rest write to the output that opened it, so a line about the section is written by the code that holds it.
  A line printed with the static calls lands wherever the cursor is, and the build's note about an auto-added tool once landed after the DNS check and before the Packages group, outside the Tools group it was about.
- **Step** (4-space indent, deeper inside a group): `    All templates are up to date` — a complete line, for the command's own answer.
  `ok(msg)` prints work that was already complete when reported as `✓ msg`, without a live step.
- **Live step** (`stepStart` / `stepDone`): on an ANSI terminal the line animates a braille spinner, with an optional dim detail set by `stepProgress()` (`verifying: mx version`), and turns into `✓ label` when done, with the elapsed time once it passes two seconds (`✓ Installing packages and dependencies  41s`).
  `stepDone(detail)` adds a result — `✓ Extracting root disk (4.0G)`.
  `stepProgress` takes a `Supplier<String>` that is read again on every frame, so a value that keeps changing, such as a download's rate and time left, needs no call per change.
  `stepBreak()` ends it as `✗ label` before an error; `stepFail(msg)` is `stepBreak()` and then `msg` as a `stepWarn` under the cross.
  `BuildOutput.liveStep(label, work)` wraps work that starts no step of its own: a ✓ when it returns true, a ✗ when it returns false or throws, with what the work printed meanwhile below the frozen line.
  Without a terminal the same calls print `Starting container... done.` for logs, `done in 41s.` once it passes two seconds.
  The step is not done until *all* its work is: each tool's `verify` is its own step under `▸ Verifying`, because a line saying "done" while a first `mx version` takes seconds reads as a hang.
  Never print a `Doing X...` line whose result lands on a separate line.
- **Step detail** (`stepNote`, `stepWarn`): dim or yellow lines one level under the step they describe — a tool's verified version, or why its verify failed.
  A warning (`stepWarn`, `warn`) is followed by a blank line, separating it from the regular flow; a group closing right after it does not add a second one.
- **Note** (dim, 4-space indent, stderr): work that was skipped, and other messages that should be visible but not alarming — e.g. `    Parent 'tpl-dev' already up-to-date, skipping`, in ANSI dim (`\e[2m`).
- **Warning banner** (yellow borders, stderr): `warnBanner(title, lines...)` for diagnostic warnings that need to stand out — subnet conflicts, CA mismatches, firewall issues.
  Title is bold yellow, body lines are plain.
  Distinct from `warn()` which is a single inline yellow line within step output.
- **Success** (green checkmark, bold, at the header's column): `  ✓ tpl-dev built` — the line that closes the block, preceded by a blank line.
  The header opens a block at column 2 with `●`, so its close belongs at column 2 with `✓`, worded like every ✓ line: no period, no "successfully".
  `header`, `buildHeader`, `branchHeader` and `section` return an `Output.Block` (`AutoCloseable`), and `success` lives only on `Block`: a command cannot emit a column-2 closing line without first opening a block, and calling `success` twice or after `close` throws.
  Closing a block abandons any live step left open; a command wrapping a shared helper that opens the same header standalone passes `Output.underHeader` so the header is not printed twice.
  A command with a single instant result and no steps (such as `isx purpose`, or `isx destroy --owner` on an instance already gone) prints `ok()` instead of opening a block.

`isx init`'s host changes follow the same kinds: each is a live step (`BuildOutput.liveStep`), whose ✗ follows the output and warning of a command that failed, and `InitCommand.runHost` and `runHostQuiet` capture a command's output and release the terminal only when its `sudo` asks, as `ProxyService.runQuiet` does.

**Headers live in commands, steps in shared helpers.**
A shared operation that runs both standalone and nested (e.g. `VmManager.start()`/`stop()`, called both by `isx vm start` and as sub-steps of `isx vm resize`) emits only steps/notes and never its own header.
The command class prints the one `● Header`; the shared method's steps then indent correctly under whichever header the caller printed, so no duplicate or nested headers appear.
Where a shared step would otherwise repeat the header verbatim, reword it (the stop step reads `Shutting down VM...` under a `● Stopping VM` header).

**Output during a live step.**
While a step animates, `System.out` and `System.err` are wrapped: the first write from anyone else freezes the step line (`… label`) and moves below it, and the spinner stops drawing, so a warning printed mid-step is never drawn over.
Its `stepDone` then prints `✓ label` on a fresh line.
The wrap is restored when the step ends; `BaseCommand` calls `abandonStep()` after every command so a step an exception cut short shows `✗` and stops guarding the streams (the TUI resumes in the same process after a build).
A child process that writes to the terminal directly — inherited IO, or a `sudo` that may prompt for a password on the tty — bypasses the Java streams, so its caller calls `releaseTerminal()` first (`ProxyService.runQuiet("sudo", …)`).
A frozen line stays as it was and the step's mark comes on a new line, so a `sudo` whose output isx captures freezes it only when sudo asks (`SudoPrompt.run`, #2595).
It runs the command under `sudo -n` first, in the C locale, and freezes the line and runs it again only when sudo says a password is required.
Asking the command itself, not `sudo -n true`, leaves no case where the two disagree, such as a sudoers rule for one command or a credential that expires in between.
`SudoPrompt.read` keeps stderr apart, for a file isx reads and writes back, so a sudo warning never becomes part of it.
A read larger than `SudoPrompt.READ_OUTPUT` fails rather than come back cut, since its content is written back.
Each caller chooses the command's time limit and input, as `Subprocess` asks (design/host-processes.md "Host processes go through Subprocess").
A short command under sudo gets `SudoPrompt.ANSWERED`, longer than all the tries sudo gives by default (`passwd_tries` times `passwd_timeout`), since the limit covers the whole run that asks.
So with sudo's defaults, a person who mistypes a password and steps away is not cut off mid-prompt; a sudoers that raises either one can be.
`InitCommand.runHost` and the CoW pool's create (`CowPoolBacking.runCapturingStderr`) capture their output too, in every run, so `Starting Incus` and `Creating a copy-on-write storage pool` show one line when sudo does not ask.
Their output goes to the client log, and a failed command's last lines are shown under its step.
This gives up the package manager's progress on the screen outside the first run, as the first run already did.
It also gives up answering a package manager's question that `-y` does not answer, such as zypper's about a new repository key.
The command's input is empty, so the question fails the step, its last lines shown, rather than wait unseen behind the spinner.
A child whose output is inherited, such as `sudo -v` asking for the password, still freezes it every time, since the spinner would draw over what it prints.
Host commands run under a step capture their output instead of inheriting it (`YamlToolSetup.runProcess`).

**Warnings and errors** go to stderr.
Notes (dim) are for expected conditions the user may want to know about (skipped steps, cache hits).
Warnings (`warn`, on stderr) are for conditions that may need action.
The distinction: a note is "this is fine, FYI"; a warning is "you should look at this."

**Container commands during build:** tool `run:` and `run_as_user:` scripts use `Container.runQuiet()`/`runAsUserQuiet()`, which capture output and only show it on failure.
This prevents leaked output (e.g. systemd's "Created symlink" lines) from breaking alignment.
`runInteractive` is reserved for commands that genuinely need live terminal output (e.g. interactive shells).

**Adding new output:** use `BuildOutput.section()` to introduce a block of work, `header()` to frame a named multi-step operation within it (try-with-resources on the returned `Output.Block`), `group()` for a batch of related steps, `step()`/`ok()` for quick actions, `stepStart()`/`stepDone()`/ `stepDone(detail)` for slow ones (with `stepProgress()` when a phase can take a while), `stepNote()`/`stepWarn()` for detail about the step above, `note()` for informational dim messages, `warnBanner()` for bordered stderr warnings, and `block.success()` for the final confirmation.
Never print to the raw streams or indent a line with leading spaces (a `group` indents its children), and write labels bare: a `Doing X` that did work is a live step, never a `Doing X...` step left dangling.
A report or a table is not a step sequence: it is laid out with `Report`, by the rules of "Reports" below.
Interactive prompts and the TUI have their own rules.

## Reports

A report is a command's answer when that answer is a list of things: the `table` format of a query command, or the accounts of `isx account`.
Its reader looks for one row, so the rows are the loudest thing in it, as in the TUI ([The TUI's visual language](visual-language.md)).
Every report is laid out by `Report` (`common/.../util/Report.java`), so these rules hold in one place and a change to them reaches every command.

Each command once laid out its own table.
`isx list` drew a rule of dashes under its header and indented its rows, `isx templates` did neither, and `isx proxy activity` gave the instance a fixed 30 columns, which a longer name pushed out of line.
None of them read the terminal's width, and `isx account` printed every instance following a default on one line, once per credential.

**The rules:**

- **A header is upper case on a modest band, with no rule under it.**
  The band is a grey one step from the terminal's background, as wide as the widest row (`Report.band`).
  It sets the header apart from the rows without a row of dashes, which is a line of ink that says nothing.
  A dim header was tried first and read as weak, since some terminals draw dim text very faintly.
  The TUI fills no header, because it has a cursor row to keep loudest; a command's table has none.
  The band's grey follows the terminal's theme, which isx asks the terminal for (OSC 11, through aesh's `TerminalCapabilities.detectBounded`).
  It asks once a process, and only when a header is drawn on an ANSI terminal, so a pipe and `plain` or `json` never ask.
  A terminal that answers costs under 10 ms.
  One that does not answer costs about half a second whatever deadline aesh is given, so its silence is remembered for a day under the cache directory (`TerminalThemeDetector.probeDark`).
  It is remembered per kind of terminal: `TERM`, `TERM_PROGRAM`, `VTE_VERSION`, `TERMINAL_EMULATOR` and whether the session is over SSH.
  What this gives up: two terminals of one kind share that memory, so a silent one keeps the other on the fallback until the day is over.
  `ISX_THEME` decides without asking, and a silent terminal is read from `COLORFGBG`, then taken for dark.
  The band sets the text's colour with its own, so a wrong guess gives a louder band that is still read.
  `common` has no terminal library, so the CLI hands `Report` the probe (`Report.themeProbe`).
  Off an ANSI terminal the header is plain upper case, and on the Linux console it is bold.
- **A column is as wide as its widest cell**, and two spaces separate columns.
  A fixed width is either wasted or too small.
- **Numbers end at the same column** (`Table.right`), so their sizes compare at a glance.
- **A column no row fills is left out** (`Table.optional`), as `isx list` does for OWNER and PURPOSE.
- **A report starts at column 0.**
  Only rows under a heading are indented, by two.
- **Tone says what a piece is, and colour never says it alone.**
  `Report.Tone` has the TUI's roles: text, strong, quiet, good, caution and bad.
  A running instance is good and a stopped one quiet, and both still say so in a word.
  Off an ANSI terminal, or under `NO_COLOR`, the same text is written without escapes.
- **Every cell is one line that cannot drive the terminal.**
  The table passes each cell through `OutputFormat.oneLine`, so a command cannot forget to.
- **A report fits the terminal.**
  On a terminal the last column is cut with `…` at the terminal's width, and a list is wrapped to it.
  Through a pipe nothing is cut, so `isx list | grep` sees whole rows, and a list wraps at 100 columns.
- **A list belongs under its row, wrapped under its first item** (`Table.detail`, `Report.wrap`).
  The label is quiet and the names are not; a single note can take a tone of its own, such as quiet for a follower count.
  When `detailUnder` names the last column and the row above left it empty, the first detail starts inline on that row instead of floating below blank space.
- **Every table carries headers, and label-value blocks use `Report.fields()`.**
  `Report.table(firstHeader, moreHeaders...)` requires at least one non-blank header and rejects rows with more cells than headers, so no query command can fall back to headerless per-section mini-tables whose columns drift apart.
  Single-item details, status blocks and path/size summaries (`isx proxy status`, `isx proxy logs`, `isx tools show`, `isx account show`, `isx clean`, `isx reset`, `isx update-base`) use `Report.fields()`, which fits labels to the widest one, passes values through `OutputFormat.oneLine`, and wraps notes under the value column on a terminal.
- **The common case is counted and the exceptions are named** (`Report.count`).
  `isx account` names the instances pinned to an account and counts those following a default, which are nearly all of them.
  `--verbose` names them, and `plain` and `json` always hold every name.

**What this gives up.**
A cut last column hides the end of a long description on a narrow terminal; `plain` and `json` hold it whole.
Putting `NAMESPACE` and `DEFAULT` in one banded table for `isx account` costs columns on the left compared to per-namespace headings, so a long Vertex description cuts sooner on a narrow terminal, in exchange for one alignment across the whole report and no `default  default` stutter.
The width is counted in code points, so a table of wide characters, such as CJK text, is cut a little late.
The terminal's width costs a process (`stty size`), so `Report` asks for it only when a line is longer than 80 columns.
A terminal narrower than that wraps such a report itself.

**Adding a report.**
Build a `Report.table(headers...)` for a listing or `Report.fields()` for a label-value block, and `print` it to `BuildOutput.results()`.
Give a cell a tone with `Report.cell`, title a block with `Report.heading`, and never pad with a format string or hand-counted spaces.
`ReportTableGateTest` fails a command class that pads a table or label by hand.
It exempts only `isx init`'s boxed step frames, which are its own.
`table` may change in any release, so a script reads `plain` or `json` ("Output for scripts" below).

## One layout for a question with several choices

A menu that each step laid out by hand read as a wall of text under the previous answer, and its numbered lines read as steps to follow in order (#2492).
`Prompts.choose(question, options, note, enterDoes)` gives every such question one layout.
It leaves a blank line (`BuildOutput.gap()`, which does not double one a closing group just left), asks the question as given (a question and a numbered list need no "Choose one:" after them, #2528), lists the options numbered and indented as a group, states a note that holds for several options once after the list, and ends with a prompt that says what Enter does in one of two forms (#2528).
Where Enter takes one of the choices, that choice is in brackets, `Choice [1]:` (`Prompts.chooseDefault`), as `Choice [Y]:` and `(Y/n)` show theirs.
Where Enter does something no choice does, the prompt ends in it, `Choice, or Enter to skip:`, as `Paste the token, or Enter to go back:` does; where Enter does nothing, the prompt is `Choice:`.
Both forms are built in one place, `Prompts.choiceEnterTakes` (a number or a letter), `Prompts.choiceEnterDoes` and `Prompts.choice` (Enter does nothing), which `choose`, `chooseDefault` and every menu laid out by hand use (#2593).
Before that, the forms held only as long as each author remembered them, and rewording one was an edit at every site that asked.
`ChoicePromptGateTest` fails a `"Choice` literal in main source outside `Prompts`.
An option's second line is written as a newline in its text and aligns under the first.
The layout leaves the caveats of each option out of the choice, at the cost of a step that needs a long disclosure having to put it elsewhere.
A menu keyed by letters (account management) is not yet on it.
`PromptsChooseTest` pins the text.

## Output for scripts: `--format=table|plain|json`

A script driving isx needs output it can parse, and the human output is the wrong thing to parse: padded columns, a header, ages like `3h ago` that contain a space, prose when the list is empty.
So query commands take `--format` (#1036), through one shared helper, `OutputFormat` (`common/.../util/OutputFormat.java`), rather than each inventing its own.

- **`table`** is the human output and the default.
  It may change in any release.
- **`plain`** is one record per line, tab-separated, `-` for an empty field, with no header, padding, colour or glyph, and no output at all for no results.
- **`json`** is an array of objects (one object for a single-item command).
  An absent value is `null`, times are ISO-8601 with their offset (`+02:00`, or `Z` on a UTC host; a legacy date-only stamp is an ISO-8601 date, an unreadable one `null`), sizes are bytes.
  A response isx cannot read is an error (exit 1), never an empty result, which a script would take for "nothing there".
- **Exit codes**: 0 success (an empty listing included), 1 when the command fails or rejects a value it checks itself (`--format=yaml`), 2 when aesh cannot parse the command line (unknown option, missing value, stray argument; the usage goes to stderr).
  2 is aesh's, for every command, so the contract documents it rather than remapping it; `ExitCodeTest` pins both.
- **The contract**: `plain` and `json` fields may be added at the end, never renamed, removed or reordered.
  Results go to stdout and only results: errors and diagnostics go to stderr.
- **Control characters** (#1118): both formats are read on terminals too, and a value can be a stamp someone set by hand, so neither writes a control character in a value raw.
  `plain` is lossy: every C0 control (tab and line breaks included), DEL, C1 control and U+2028/U+2029 becomes a space (`OutputFormat.oneLine`), which keeps a record one safe line, and so does every bidi embedding, override and isolate (U+202A-U+202E, U+2066-U+2069), which would make a terminal draw the rest of the line, the following fields included, out of order.
  The marks (U+200E, U+200F, U+061C) stay: they reorder nothing beyond their neighbours.
  `json` is exact: jjq escapes C0 as JSON requires (tab, line feed, carriage return, backspace and form feed as `\t` `\n` `\r` `\b` `\f`, the rest as `\uXXXX`).
  `OutputFormat` also escapes DEL, C1, U+2028/U+2029 and the bidi controls as `\uXXXX`, which JSON allows and every parser reverses.
  Both formats test one predicate, `OutputFormat.isControl`, so they cannot disagree on the set.
  A script that needs a value exactly reads `json`.
  Escaping in `plain` instead (`\e`, `\\`) was rejected: it would make every reader decode, and change the many values with a backslash for the rare one with a control character.
  The `isx list` table and the TUI show an instance stamp (parent, created, the MCP fields) through the same `oneLine`, so they cannot disagree; `\p{Cntrl}`, which the MCP column used before, is ASCII-only and let U+009B (8-bit CSI) through.
  The `isx templates` and `isx tools` tables (`list -v`, `tools show`) and `isx templates edit`'s validation findings do the same for definition text (#1133).
  A project-local definition ships with whatever repository was cloned, so its name, source and description are as untrusted as a stamp.
  A validation error keeps the line breaks of the advice isx writes into it.
  So the definition text it quotes goes through `oneLine` where the message is built (`HostResourceSetup`'s refusals, `YamlErrors.friendly`).
  `HostResourceSetup`'s build and start notes and warnings (mounted, copied, source not found, the macOS overlay refusal) quote a source, mode and container path the same way (#1235): a confined source is the project's real path with the definition's text appended.
  A build step's label quotes definition text too (#1610): `RepoCloner.repoDisplayName`, `BuildProgress`'s step runners (`runWithSpinner`, `runDnf`, `runLiveStep`) and its shared renderer (`formatStepLine`, with the dim context) pass it through `oneLine`.
  So step lines and output headers show a repository's URL or a COPR name as text.
  `BuildOutput.note` prints a note through `oneLine` as a whole (a note is one line; advice over several lines is several notes), and `warn`, `stepWarn`, `stepStart`, `stepNote` and `stepFail` make each line safe while keeping isx's own line breaks, so text they quote that no call site quoted (a repository's path, URL or prime command) cannot drive the terminal either.
  Once a message is assembled, a forged line break cannot be told from isx's own.
  Each line is made safe again when it is printed.
  `isx init`'s credential step prints a tool's description and each configuration entry's description and help through `oneLine` too (`CredentialSetup`, #1222): `ToolDefLoader` reads the project's `.incus-spawn/tools/`, so running init in a cloned repository shows its text.
  `isx build`'s base-image refusals do the same for the template's name and source, the image alias and the importing project (`downloadAndAliasImage`, `requireImageTrustedFor`, #1228).
  The build header printed before a refusal (`BuildOutput.buildHeader`), the too-long and stranded-storage refusals and the closing list of failed templates show the name through `oneLine` too.
  So does a refusal raised once the build has started: its "Build failed for" line (or the shutdown hook's "Build interrupted for"), the failure-report and promote lines after it, and the VM-image and broken-image refusals.
  That line also carries messages isx did not build, such as Incus quoting the instance name, so it is printed one `oneLine` at a time, keeping its line breaks.
  The account refusal quotes the template's `accounts:` entries, and the unparsable-file and name-conflict refusals quote the files a cloned repository named; all of these go through `oneLine` as well.

A command parses its `--format` with `OutputFormat.parse` (`isx list`, which also has `--plain`, with `OutputFormat.resolve`), builds each record once, as an ordered map of field name to value, and hands the list to `format.print` (or one record to `format.printOne`, an object in `json`).
Both machine formats print the same map, so the field order of `plain` is the field order of `json` and the two cannot drift apart.
Maps rather than records are what jjq serializes without a mapping or reflection registration in the native image.
A list value (`tools show`'s `packages`, `account list`'s `pinned_by`) is a JSON array and, in `plain`, its elements joined by `,`, so a record stays one line.

Every query command takes it (#1038): `templates`, `tools list`/`show`, `account list`/`show`, `proxy status`, `doctor`, `vm status`, `update-base --list`, and `branch`, whose record is the new name alone so that `$(isx branch ... --format=plain)` captures it.
`branch` is the one exception to one map for both formats (#1720): its `plain` record stays the name alone, which that capture relies on, and only `json` gains fields (who owns the instance and how a program reaches it over SSH).
Appending them to `plain` would have been the usual rule and would have broken every script that captures the name.
The bare group commands (`isx templates`, `isx tools`, `isx account`) run their `list` and take its `--format`.
A command whose work prints progress as it runs (`doctor`'s checks, `branch`'s flow) runs it under `BaseCommand.withStdoutOnStderr`, so stdout holds only the result whatever the code underneath prints.
The machine formats never prompt: `doctor` offers no remediation and `branch` opens no shell.
Exit codes are those of the table output, so a script reads the same state from either.
`proxy status` prints its record in every state and exits 0/1/2/3 (when it cannot check at all, on Linux with Incus unreachable, the record says `status: "unknown"` with a `check_error`: it exits 1 like `not_running`, as the table always has, but no longer reads like it), `doctor` exits 1 when a check fails, and `vm status` exits 1 when Incus is unreachable (#1037 made the table do so).
Each command with more than one failing state keeps its codes in one `exitCode` method that every format returns, so they cannot drift.
`account list` prints `null` for `pinned_by`/`following` when Incus could not be asked, never an empty list, which would read as "nobody".
`isx templates` adds each definition's build state and staleness at the end of its record (#1115): `built`, `built_at`, and the TUI's three marks as `version_outdated`, `definition_changed`, `parent_rebuilt`.
Both read one judgement, `TemplateStaleness`, which takes only what it is handed.
So the CLI pays for one `GET /1.0/instances?recursion=1` (for the table's build status and age as well) and fingerprints tools only for `plain`/`json` when a built template's definition is compared, never the TUI's reload.
As for `account list`, a listing that cannot be read makes those fields `null` (and the table's status `unknown`) rather than "not built".
`--built` and `--unbuilt` filter across all formats and fail closed with exit 1 when Incus cannot be reached, so a script never mistakes an unreadable listing for an empty result.
Nothing the table tells a person about state is left out of the record.
Problems a template's choice causes (`account show`'s `template_problem`), whether a proxy restart can clear drift (`restart_helps`), a leaking vsock forwarder (`vsock_connections_high`) and a pinned base image (`pinned`) are fields.
`update-base --list` gives the current base image a record of its own (`listed: false`, last, no date) when it is not among the releases fetched -- older than all of them, unpublished or deleted, so not a statement about its age -- and a script always finds it.
Only descriptive detail (a tool's parameter types, the system diagnostics under `vm status`) stays table-only.
`doctor`'s `detail` and `remediation` are text for people, not values a script should parse; the table's wrapping parentheses are dropped from `detail`.
`QueryCommandFormatTest` pins the JSON of each, and `ExitCodeTest` that each rejects `--format=yaml` alike.

**One schema per listing** (#3938).
A listing once named each field twice, in its table and in its records, and the names drifted: the workshop table said `CHANGED` where `json` said `updated`.
`OutputSchema` (`common/.../util/OutputSchema.java`) declares a field once, and derives the table's header from the name `plain`, `json` and `--fields` use, so there is no second name to drift.
The table may still word a value its own way (`2h ago` for a time), since a person and a script need different forms of it.
What this gives up is a friendlier header where the machine name is a technical one.
The functions of a field that is not printed never run, and a command asks the selection before it reads a source, so `isx workshop list --fields=session,proposals` asks Incus for nothing.
A field named in `--fields` is shown even when every row is empty, since leaving it out would look like a mistake in the option.
`--fields` starts from nothing and prints exactly what it lists.
A syntax to add to or leave out of the default (`+created,-proposals`) was dropped: its result depends on a default the reader has to know and a later release may change.
What that gives up is a short way to add one column: the person lists the others too.
The schema changes no machine field: where a table and its records disagree, the table's header moves, because it may change and the records may not.
It uses plain lambdas, so the native image needs no reflection registration.
`isx account list` and `isx overview` stay outside it: one hangs lists of instances under its rows, and the other's columns each sum up several fields.

**`isx list` from the CLI is cheap.**
Outside the TUI it reads the instance listing once (`GET /1.0/instances?recursion=1`) and, against Incus, nothing else: no definition reload, tool loader, pool or btrfs probes, which the TUI's `reloadData()` runs and a script polling `isx list` should not pay for.
At `recursion=2` Incus also gathers the network and disk state of every running instance, asking each VM's agent, so the wait grew with the number of running instances (#3749, docs/dev/PERFORMANCE-NOTES.md "What `isx list` asks Incus for").
The one thing the list used of that was the address, which isx assigned itself and stamped on the instance (`Metadata.STATIC_IP`).
So the address shown is the assigned one, even while an instance is still starting or if someone changed its address by hand inside it.
An instance without the stamp that is not stopped, such as one branched before isx assigned addresses, costs one more request, for its own state; an airgapped one has no address to ask for.
When Incus does not answer that request, the instance is listed without an address and a warning on stderr names it, since every other row is already read.
On macOS a VM that is set up but stopped is started first (`VmManager.ensureRunning`, its progress on stderr), so the list is not an error; one never set up is left to `isx init`, and `-q` never starts it, because a TAB must not boot a VM (#1393).
An empty table after `isx vm reset` says the data disk was reset and when (`VmManager.dataDiskResetOn`, a date `resetDataDisk` writes next to the disk and the first non-empty listing forgets), not the first-run hint.
`ListCommandOutputTest` pins the requests.
The `created` time comes from `Metadata.createdIso`, next to `Metadata.now()` which writes the stamp, so every command that prints one prints the same instant.
A branch has no stamp of its own until it is configured, and none at all if isx was killed before that.
The copy request drops its source's and names its own parent, and `InstanceListing` shows Incus's `created_at` for it instead (`Metadata.createdOr`, #3894).
The copy request does not stamp the current time, because `isx mcp` takes an airgapped copy with an empty stamp as one that was never configured.
It tells templates apart by the `base` type every build stamps on them, so it needs no definitions, and never by the `tpl-` name prefix: a branch may be called `tpl-anything`.
A copy carries its template's `base` type.
So `BranchFlow` stamps `clone` in the copy request itself, as it does the instance secret.
A branch interrupted before `configureBranch` (Ctrl-C, a failed write) is still listed, never mistaken for a template and leaked (`InterruptedBranchTest`).
Incus instances isx did not create (no isx metadata) are not listed.
`-q`/`--quiet` prints names only, and `--status=running|stopped` filters.

**`isx instances` is removed** (#1802).
It listed every Incus instance not named `tpl-*`, which disagreed with `isx list` both ways.
It was deprecated, hidden, as an alias for `isx list -q` (#1036), kept for completion scripts installed by older releases, which call it by name.
Those scripts now offer no instance names until regenerated (docs/dev/MIGRATIONS.md); the scripts isx generates call `isx list -q`.

**Commands that act need clean stdout, not a format** (#1037).
`BuildOutput` writes colour only when `BuildOutput.ansi()` says so, which is `TerminalProgress.isAnsiTerminal()`: false without a console, for `TERM=dumb`, and when `NO_COLOR` is set to anything non-empty (no-color.org), so the live spinner also falls back to `label... done.` lines.
`TerminalLink.link()` asks the same gate and prints the bare URL off a terminal, since an OSC 8 hyperlink is an escape too.
An AI answer never reaches the terminal raw (#1413): `TerminalLink.plainText` turns what `OutputFormat.isControl` names into spaces, line feeds and tabs apart.
`TerminalLink.parseSegments` and `linkify` pass the text around a link through it, and `isx ask` prints a chunk through it off a terminal.
An AI request's error goes through `OutputFormat.oneLine`: `AiHelpClient` passes a provider's text through it, and AI Help every error it shows.
Output captured from a guest command is someone else's text too (#1588).
`BuildOutput.guestText` is how such output is shown: complete control strings (OSC, DCS, APC and the like), control sequences and other escapes dropped, each line's last text a carriage return left, then `TerminalLink.plainText`.
Its one pattern ends a control string at the next escape or introducer, as a terminal does, so a guest's long line costs linear time, never a stall.
A control string runs to its terminator across lines and ignores the controls in it, as a terminal reads it (#1920).
A C0 control inside a control sequence or escape is acted on as outside one, and the sequence carries on.
CAN and SUB abort a control string, as they do a sequence, so a terminator after one does not end anything.
A build step's `StepProgress` cleans its detail and log through it as it is made, the detail also through `OutputFormat.oneLine`, since a prime is code the repository controls.
So the live line, the plain failure line, the log's warning and the saved failure report all show it as text, and the failure line is the last one with text left.
A build's single steps (`BuildProgress.runDnf`, `runWithSpinner`, `runLiveStep`) are the seam's live step, drawn by the renderer every step uses (#1791): a failed one ends in its ✗ (a plain terminal ends its `label...` line), then, when it captured a log, one warning, `label failed` with the detail when the log does not end on it, the end of the log under it.
The exception carries all of the log for the failure report (#1703).
A failed prime also names its step and command (#1742), its carriage returns turned to spaces before `guestText`, so one cannot draw over the step's name: the failure line reads ``prime `<command>` failed`` with the command's first line cut to 40 characters, so the reason after it survives the terminal's width.
Its output's heading reads `prime output`, and the whole command leads that output as a shell shows it (`$ `, then `> ` per continued line), so a report trimmed to the last 100 lines keeps it.
The failure report holds only the command that failed, so each build also keeps a log of every command its definitions declared (`BuildLog`, `Environment.buildLogFile`): tools' `run`, `run_as_user` and `verify`, repositories' `prime`.
A command whose exec throws is recorded too, as exit status -1 with why, and the file is readable by its owner alone.
They run through `Container.runDeclared` (`runDeclaredAsUser`, `shDeclaredAsUser`), which record each into the `CommandLog` its build container was made with, as `$ <command>`, all its output and its exit status.
Only those commands, never isx's own: those can carry an instance's proofs, and each entry is also scrubbed and shown through `guestText` (`SecretRedactor.scrubGuest`).
A build's own temporary proofs do reach those commands, since a login shell sources them, so the scrub removes the marker and digest of every proof isx mints and leaves its public prefix (`ProofToken.ANY_PROOF`, from the parts `tokenFor` joins).
A pattern that also took the prefix would open with an unbounded run, and searching a long line of such characters would take quadratic time.
`ProofScrubTest` checks one proof per placeholder a built-in tool declares, so a new kind is covered without being listed.
**The scrub is hygiene, not a security boundary.**
It exists for the accidental leak: a template's `user:pass@host` clone URL, or a step that prints its environment, landing in a log that someone later pastes into an issue.
A guest that sets out to defeat it is outside its threat model, for three reasons.
A guest holds no real credential, only per-instance proofs that are worthless away from the proxy, and a build's proofs are revoked when the build ends.
The log is the host user's own owner-only file, and that user already holds every real credential.
A guest that wanted to leak what it holds has easier ways out than escape sequences in a log.
The screen model below already goes further than accidental output needs, and it stays as defence in depth.
A further gap is worth closing only when a real tool's ordinary output opens it, never when only crafted input does (#1919, #1920 and #1927 are the crafted kind).
Every saved copy of what a guest printed is scrubbed as printed and as shown (`SecretRedactor.scrubGuest`, #1878): the build log, the failure report and the instance's `~/inbox/BUILD_FAILURE.txt`.
Neither scrub alone is enough.
Colour codes can split a token that matches only once they are gone, as `grep --color` splits `isx` from `_<digest>` (#1864).
A control byte turned into a space, or a carriage return dropping a key's BEGIN line, hides a shape only the raw text shows.
So both scrubs run, `BuildOutput.shownGuestText` says which raw character each shown one came from, and each run of what either redacts becomes one marker.
A lone control (a NUL, SO/SI or a backspace) splits a token in both: it ends the shape raw, and the space it becomes ends it shown (#1888).
A character that draws no cell (a combining mark, a zero-width space or joiner) splits a token in both as well, though a terminal draws one unbroken word (#1900).
So two more views are scrubbed: the shown text with its lone controls and the characters that may draw no cell (a soft hyphen too) dropped, and the raw text as a terminal's screen shows it (`SecretRedactor.Screen`).
On that screen a character overwrites the cells under it and keeps the cells to its right, which is how `man` prints bold and underline with backspaces.
A backspace, a carriage return, a tab, a line feed and the cursor sequences that move along a line or up and down it (CUF, HPR, CUB, CHA, CHT, CBT, CUU, CUD, VPR, CNL, CPL, CUP, VPA, a saved position (xterm's private 1048 and 1049 too), the escapes DECBI and DECFI, and the 8-bit IND, NEL and RI) move the cursor, and REP draws the last character again; colour and other sequences move nothing.
A tab, CHT and CBT stop where the guest set its tab stops (HTS, its 8-bit form too, and TBC), until DECST8C or RIS puts back one every eight columns.
Terminals differ here: VTE also clears every stop on TBC 2 and 5, and reads CTC, which xterm ignores.
So when a guest sends one of those, a screen with VTE's stops is scrubbed as well as xterm's.
DCH and ICH shift the cells right of the cursor along its row, and what ICH pushes past the last column is gone (#1919).
DL and IL shift the rows from the cursor's down and put the cursor at the line's start, as xterm does, and SU and SD shift them from the piece's first row (#1927).
A row DL or SU removes stays in the view, since a token drawn whole on it was shown.
A terminal shifts no row outside scrolling margins (DECSTBM), and the piece's first row only stands for the top SU and SD scroll from.
So after DECSTBM, SU or SD, a screen that leaves the rows in place is scrubbed as well.
Without margins it reads the top as above every row, so there SU and SD move the cursor along fixed rows.
Cell widths follow `wcwidth` (`SecretRedactor.cellWidth`): a wide character takes two cells, and a zero-width one none, joining the cell before the cursor and the one last written.
A span there redacts every raw character written to its cells, so no overwritten half of a token is kept beside the marker.
That holds when the cell was drawn over from another row too, so a row repainted from further down also redacts what lies between: it fails closed, losing log lines around a secret rather than half of one.
Erasing is not modelled, since a cell the screen shows blank never holds a token's character.
Rows count from the start of each piece.
The cursor stops at a piece's first row, as at the top of a terminal the piece starts at.
On a terminal where the piece starts further down it goes higher, and from there SU or DL can bring a row onto the cursor's (#1957).
So once a guest sends the cursor above that row, a screen that lets it go a terminal's height higher, into blank rows of its own, is scrubbed as well.
There SU and SD shift the rows from the highest of those.
An absolute row (CUP, VPA) counts from there too, as if the piece started at the top of a screen it cleared.
Output that has scrolled addresses rows from a top long gone, so a second screen counts them from where the first absolute row is, and both are scrubbed.
The alternate screen (xterm's 47, 1047 and 1049) is a region of rows of its own, with its own saved cursor, so what a program draws there neither overwrites the main screen nor is lost.
Only written cells are kept, so the screen grows with what a guest printed, never with how far it moved the cursor, and a guest cannot make it allocate without bound.
Each row is a treap of its cells and of runs of blank ones, so a shift splits and joins the row instead of moving every cell past the cursor.
Each screen's rows are a treap of the same kind, rows and runs of rows nothing was written to, so a row shift costs as little.
What a shift drops is reused for the next cells, so the screen holds what its rows show, never every shift's leftovers.
Tab stops are searched 64 columns at a time, so neither a guest's stops nor a long CHT costs a line's worth of work per sequence.
REP draws at most one cell for each raw character, and the screen is built only when a piece can move the cursor back or repeat (`Screen.mayMoveBack`), so most coloured output pays nothing for it.
No order of two passes does the same: a raw pass first leaves a marker that cuts a split token short, and a shown pass first misses what showing hid.
So the scrub gets the raw text: a `Printed` holds it and scrubs it whole, which is how the error line quotes stderr and the diagnostics quote dmesg, and `appendDiag` keeps the LXC log raw.
`Container.failed`, `StepProgress` and npm's skip reasons scrub their output while it is still raw.
A definition's own command is scrubbed the same way from the text the template wrote, in the build log's header and as `StepProgress.command` (`RepoCloner.commandText`, #1886).
Its carriage returns, form feeds and vertical tabs go to that scrub as another control, which shows as a space but, unlike one, does not end a credential's shape, since a shell keeps each inside the word it splits.
`StepProgress` keeps one form for showing and saving, so its detail and log are redacted on the terminal too.
A detail that ends in the log's last line takes that line from the scrubbed log, since a key cut short leaves its last body line with no BEGIN header of its own.
A line picked out of guest output to quote, such as the last one or Git's first `fatal:`, comes from the whole output scrubbed this way (`BuildProgress.lastNonEmptyLine`, `RepoCloner.firstGitError`), so `update-all`'s warnings and a clone's failure message keep no secret the log redacts.
The log is written as each command ends, the failure report names it, and `isx build --verbose` prints it through `BuildOutput.frame` once the template's build is over, before its failure, so a live batch's lines are never interleaved with it.
`Container.runQuiet`, `runAsUserQuiet` and `NpmGlobalInstall` show a failed command's output through it too, since a tool's `run:` step or an npm package's install script decides that output.
They report it as one warning, its lines as details (`TerminalText.guestLines`), to the container's `Output`: the caller's when it made the `Container` with one, else the bound output (#1703).
A long output shows its last 40 lines (`BuildOutput.lastOf`), after one saying how many came before.
The exception thrown carries all of it (`Container.failed`, `withStepOutput`), so the build's failure report keeps what the warning leaves out.
`VmAgentFailure` quotes a VM's console lines through it too, since whatever runs in the guest can write its console.
The console is decided by stdin and stdout, never stderr, and Java cannot ask whether stderr alone is a terminal without native code.
So the contract is that escapes follow stdout: redirecting stdout or setting `NO_COLOR` clears both streams, while `2>log` alone from a terminal keeps colour in the log.
`docs/CLI.md` ("Scripting isx") says so rather than promising more.
`warn`, `stepWarn` and `note` go to stderr: a step line is what the command did, a warning or note is a diagnostic about it.
The blank line that closes a warning goes to stdout, because it separates the warning from stdout's own flow.
A following header then neither repeats it on a terminal nor loses it in `>out.log`.
So a line that is the command's result, such as `clean --dry-run`'s "Would delete ...", is a step, not a note.
A status command's report is its result whatever it says.
`isx proxy status` prints it on stdout in every state and tells them apart by exit code (1 not running, 2 stale DNS overrides, 3 stale bridge address), and `isx vm status` exits 1, the reason on stderr, when Incus is unreachable.
Every other styled line (`isx init`, the proxy banners, build failure reports) goes through the same `BuildOutput.styled()` (#1082); only what is drawn on a terminal alone (live steps, `TerminalProgress` formatters) writes escapes directly.
Every window title, the shell's `isx:<name>`, the TUI's `isx` and the TUI shell's auth-error one, goes through `Output.windowTitle` or its save and restore (`pushWindowTitle`, `popWindowTitle`), which `TerminalOutput` writes only on a terminal (not a colour, so `NO_COLOR` keeps it), as one line.
`AnsiEscapeGateTest` fails on any ESC literal unless its line carries a `// raw ANSI: <why>` comment (on that line, so a marker never covers another).
It matches every literal spelling (`\033`, `\33`, `\u001b`, `(char) 27` with 27 in any literal form, `Character.toString(27)`, `Character.toChars(27)`) whatever follows, so splitting `"\033" + "["` does not hide one.
A regular expression that matches escapes carries the marker too (`// raw ANSI: matches escapes, writes none`), so no line is exempt for what else it holds, and only a `//` comment holds a marker, never a string, a text block or a block comment (the file is blanked whole to tell them apart).
A bare number (`(byte) 0x1B`, `new byte[]{0x1B}`), as the shell status bar writes ESC and `EscapeSequenceParser` reads it, is one the gate cannot tell from any other.
An escape a library writes is in none of isx's sources, so that scan cannot see it (#3648).
aesh is the one library whose text isx prints outside the TUI, and it coloured help and usage errors by rules of its own: `isx --help` (#3630) and a bare `isx proxy` were coloured in a pipe, and `FORCE_COLOR` coloured a piped usage error.
So isx takes aesh's runner and its rendered help from one class, `Aesh`, which asks `BuildOutput.ansi()`, and the same test fails any other class that asks aesh for either.
**Alternative:** `BuildOutput.results()` strips escapes when `ansi()` is false.
**Why not:** a query's answer must hold exactly what it names, every answer would pay for the scan, and aesh prints usage errors on stderr itself, past that stream.
**What it gives up:** another library whose text isx starts to print needs its own such class, and no test notices that one is missing.
Only the three gates (`BuildOutput`, `TerminalOutput`, `TerminalLink`), `TerminalProgress` and the shell status bar are exempt as whole files, by repository path, so a new escape on an ordinary path in `BuildCommand` or in a namesake of a gate still fails.
`RawOutputGateTest` does the same for the raw streams (#1703): `System.out`, `System.err`, `System.setOut`/`setErr`, `System.console()`, `FileDescriptor.out`/`err` and `printStackTrace()`, and a print literal indented by hand.
It also refuses what writes to the same streams by another road: `Thread.dumpStack()`, a logger (Quarkus, JBoss, `java.util.logging`, `System.Logger`, SLF4J, Log4j, Commons Logging, Logback) and reflection on `System.class`.
A child process that inherits the terminal (`Subprocess.interactive`, a launch's `inheritStderr()`, `inheritIO()`, `Redirect.INHERIT`) and a string or text block that names it (`/dev/tty`, `/dev/stdout`, `/proc/self/fd/1` or `/proc/thread-self/fd/1`, with `//` or `/./` separators, a shell's `> /dev/tty` included) are allowed only in the files it names, each with why, and a file may name only its own device.
It decodes Unicode escapes first, as the compiler does, so `System.\u006fut` or a `\u000a` that ends a comment cannot spell a stream past it.
What no source gate can see is an addition to its own lists, a stream or ESC reached through a computed value, or a path spelled with octal escapes (`"/dev/\164ty"`); review catches those.
The rule against printing from code the TUI can reach was prose for five rounds of fixes, and nothing failed when the next site was added.
It began as a ratchet over the 1,300 uses that predated it, a baseline counted per file that each migration lowered; the migration emptied it, so a raw use outside a gate class now fails wherever it is.
A static import of a stream is refused outright, since it would hide every bare `out.println` after it, and an exemption whose file no longer writes fails as well.
Code that must reach the terminal itself, to hand it to an interactive guest command, draw on it whole or speak another program's protocol on it (`isx git-remote-helper`, `isx ssh-proxy`), takes the streams from the gate `TerminalStreams` rather than being exempted file by file, so a stray print beside it is still caught; only the files the gate test names may call it, a method reference included, and a named file that no longer calls it fails.
Its `terminal()` holds the one copy of the JDK 22 to 24 check that stdin and stdout are a terminal, which `Prompts.terminal()` reuses.
It is a source scan rather than forbiddenapis, which reads Java 25 class files as of 3.9 but cannot see an indentation literal.
A styled string is never a `static final`: it would be decided when the native image is built.
`BuildOutputTest` and `StatusCommandOutputTest` pin these.

## Shell completion asks the running binary

`isx completion <shell>` prints a script that answers every TAB by running `isx --aesh-complete -- <words>`, for bash, zsh and fish (#1842) as for PowerShell (#1744).
That request walks the command tree this binary registered, so a platform's commands are offered only on that platform: on Linux there is no `vm` to strip, because the Linux top command has none.
The scripts list no command, option or value of their own, so they cannot drift from the commands.
The hand-written ones they replace did: zsh listed `init`, `update-all` and `mcp` but had no case for them, so their options did not complete, and three regex edits (`stripVmCommand`) kept `vm` out of the Linux scripts.
The values come from aesh completers on the commands' own arguments and options (`Completers`): instances (`isx list -q`'s source, one Incus request at `recursion=1`), `--from` sources with the built templates, template and tool definitions, `<namespace>=<account>` selections, credentials and fixed values such as `--format`.
They follow the rules the scripts' old sources did: names only, never a credential, nothing that starts a VM, and nothing at all when the source fails, since an error would be drawn over the line being typed.
`Completers.answer` replaces aesh's own `--aesh-complete` handler, which in aesh 3.18 gave completers no working directory (a `Path` option threw) and asked the shell for files after every command without a positional argument.
It answers each candidate as the whole word it replaces (`--format=json`, not `json`), with a description after a TAB: a command's or option's, or the one its completer gave the value, such as `default` beside the default account.
aesh's completer values carry no description, so a completer hands it to `answer` through the request's context (`Names.describe`).
Words and candidates are plain values, so the request stays the same for every shell and each script quotes for its own.

The scripts are isx's, not aesh's generated ones.
aesh's bash script runs `compgen -W "$values"` over what isx prints and inserts candidates unquoted, which reopens the hole #1778 closed: a `$(...)` in a name ran on TAB or on Enter.
Its PowerShell script sent a quoted word with its quotes and inserted a path with a space as two arguments.
Each of isx's sends every word's value, its quoting removed by something that does not expand anything, and inserts each candidate quoted by its shell's own rules:
- bash reads the words from `COMP_LINE` with its own loop (`_isx_words`), since bash-completion's dequoting calls `eval` and its words split at every word break, `@` included; it never uses `compgen` or `eval`.
  Readline replaces only what follows the word's last unquoted `COMP_WORDBREAKS` character or its open quote, so that much of the typed word is dropped from each candidate before quoting.
  A closing quote is no break, so a second TAB into a directory completed inside a quote replaces the whole word.
  Readline closes a lone candidate's quote only when the line does not already end in that character, so a lone candidate whose quoting ends in it gets the quote closed by the script.
  Nor does readline double an opening quote: inserted text starting with that quote's character replaces it, so a candidate whose quoting starts with it gets one more in front, or Enter ran what followed a leading `!`.
  A redirection's target is left to readline's file names, as bash-completion's `_init_completion` did.
  It quotes each candidate for the quote the word left open, and uses `printf %q` only outside one.
  It keeps to bash 3.2, macOS's stock shell: there history expansion also reads a `!` inside `$'...'`, so a `!` is written outside every quote but `'`.
  Inside `"`, the `$'...'` form `%q` writes for a character the locale cannot print leaves a `$(...)` live, and Enter ran it (found in review: a directory named `x` U+2028 `$(...)`, completed after `--inbox "`).
- zsh removes quoting with `(Q)` and inserts through `_describe`, whose `compadd` quotes; `-U` takes each candidate as isx matched it.
- fish reads the words with `commandline -opc` and `string unescape`, and gets back its own format, a candidate then a TAB and a description, which it quotes and never evaluates.
- PowerShell single-quotes a candidate it would otherwise split, expand or glob, and as it reads a bare `a,b` as a list and replaces only its last item, inserts only that item.

A directory or a bare `<namespace>=` gets no trailing space, so the next TAB continues it.
Paths come from `Completers.HostPath` rather than aesh's file completer, whose escaping of a lone candidate (`my\ dir/`) only aesh's readline reads back, and which cannot be undone exactly.
A typed `~/` is answered with the home directory, which reads the same quoted or not.
Where a shell matches against the word as typed, the answer gets its `~/` back: in fish always, and in bash where the `~/` lies before a word break readline keeps (`~/a=b`).
A candidate holding a control character is dropped, since a newline or TAB would split its line.
It never offers `git-remote-helper`, `ssh-proxy` or `completion` (`IncusSpawn.NOT_COMPLETED`), which stay runnable.
`isx account list --completion` and `isx account add --completion` stay for scripts saved by earlier releases, which call them (docs/dev/MIGRATIONS.md); no script isx prints now does.
A TAB costs one process start, about 3.5 ms on the native binary, plus one Incus request where instance names are offered.
On a JVM install that start is a JVM's, about 200 ms, which the hand-written scripts paid only for values.

## Keeping a long-lived TUI current

The TUI is routinely left open for days, while instances are created, stopped and deleted from other terminals, scripts, or `incus` itself.
Three things used to go stale: ages ("today 21:20" still showing at 08:00), instance state (listed as running after being stopped elsewhere, deleted instances lingering, new ones missing), and -- worst -- actions against instances that no longer existed, which failed with raw Incus errors.

**Event-driven, not polled.**
Incus publishes every instance state change on `/1.0/events?type=lifecycle`, so the TUI subscribes once per session (`InstanceEventWatcher`) and refreshes when something relevant happens: changes appear within about a second, and an idle TUI costs nothing.
Polling was rejected as the primary mechanism because an interval short enough to feel live would re-list every instance continuously across a days-long session -- over vsock on macOS -- mostly to learn nothing changed.
Polling survives only as the fallback while the subscription is down (every 60s), so an older daemon or a flaky appliance still converges.
Lost events are the subscription's inherent gap, so every successful (re)connect triggers one full re-read rather than trusting the stream to be complete.

**Live updates yield to the Incus channel.**
The subscription is a convenience layered on the connection every other isx operation depends on, so when the two conflict, live updates lose.
The watcher gives up for the session after three failures in a row -- a connect that fails, or a subscription that drops within a minute -- and the TUI falls back to 60s polling with a one-line notice.
The reason is the macOS tunnel.
Every attempt is a new vsock stream through the appliance's forwarder, where closed streams can linger until reaped (see design/macos-and-vms.md "macOS vsock robustness"), so an unbounded reconnect loop over a days-long session is exactly the leak pattern that degraded every connection there.
A subscription that lived past a minute resets the budget, so a daemon restart is survived.
`tui-live-refresh: false` in `config.yaml` turns the whole mechanism off -- no subscription, no polling -- for anyone who would rather refresh by hand.
The action allowlist excludes `instance-exec`/`-console`/`-file-*`: the TUI's own shells and the proxy's probes produce those constantly and they change no row.
A start also schedules two follow-up reads, because the instance's address appears seconds after the start event and no event announces it.

**Keepalive and liveness.**
An event subscription can be silent for hours, which is exactly what the macOS forwarder's inactivity reaper (`socat -T`) and a half-open vsock stream after sleep/resume (see design/macos-and-vms.md "macOS vsock robustness") punish.
Incus heartbeats its event listeners with a ping about every 10s and drops listeners that never answer, so the event stream's reads (`readMessage()`) answer pings with pongs.
The exec/shell read path (`readPayload()`) deliberately still skips them without replying.
Incus doesn't ping exec sockets, and a pong written from the reader thread would have to wait for the lock a stdin write holds -- a stall risk on the channel that matters most, for no benefit.
`IncusApi.openEvents()` also pings every 15s and closes the stream after 50s with nothing received (five missed heartbeats), turning a half-open connection into an end-of-stream the watcher reconnects from, instead of a read blocked forever while the TUI believes it is live.
Event messages are read with `readMessage()`, which reassembles fragmented frames: the exec path could ignore frame boundaries because its payloads are byte streams, but an event is one JSON document per message.

**A cheap refresh path.**
`reloadData()` does far more than list instances -- it re-reads every YAML definition, measures pool usage, reads btrfs accounting status (an agent round trip on macOS), and may run a privileged rfer probe.
Proxy health and macOS appliance-skew checks run off the UI thread on virtual threads and request a repaint only when their result changes.
They run on every full reload and on every refresh a TUI task asks for, the proxy check at most once per `Tui.PROXY_AUTH_CHECK_INTERVAL_MS`.
Running `reloadData()` per event would stall the UI during bursts (`isx clean`, a template rebuild's create/rename/delete).
So events and the TUI's own background tasks (both intermediate pending-operation markers and completion refreshes) drive a *light* refresh: the instance listing and pool usage are fetched on a background thread and merged on the UI thread with the definitions already in memory, reusing the last full reload's disk-accounting results.
Definitions cannot change because an instance did, and the accounting reads are deliberately on their own cadence ("the privileged read is rare, not per-refresh").
Full reloads remain on `r` and on TUI re-entry, so `render()` no longer runs `reloadData()`, and a generation counter discards a light result that a full reload overtook.
A full reload asked for while the TUI draws (`r`, Ctrl+L, a clean that freed space) reads the template and tool definitions, `config.yaml`, the listing, the pool and the accounting status on a background thread, and the tick merges what it read, so the screen stays live meanwhile (#3273).
A press while one runs is served by it, and light refreshes wait for it, since it reads the listing too.
The merge and the rare rfer probe of a template never measured stay on the UI thread.
The merge also publishes the tool definitions that were read (`ToolDefLoader.publish`), in the same step that adds the stamps' fallback tools: the tool loader is shared, and a key must never find those missing between the two.
The edit dialog's purpose write and rename, and the stop a rename needs first, run as a background task the same way; the old name vanishing from a refresh that lands first closes its details without calling it gone.
The branch and accounts dialogs read the source instance and config.yaml off the UI thread before they open, and open only if the screen is still where the key was pressed.
For a VM the branch dialog also reads there the host's CPU count and memory size, which its default limits come from and which macOS answers only through a `sysctl` process each.
Enter in the accounts dialog reads config.yaml and the instance the same way before the change is checked (#3354).
The dialog stays on screen and says it is checking, holds the selection it sent, and still closes on Esc, which drops the late answer.
The check itself runs on the UI thread on what was read, since its setups come from the shared tool loader.
An action key's last checks read the same way, and the key acts when they land (#3363).
A shell's network mode, proxy check and repairs, Shift+F2's read of the tasks, F5's and the branch dialog's proxy checks, and `c`'s pool scan, under its progress line, all wait off the UI thread.
A tool action that keeps the TUI on screen, such as opening VS Code, runs there too, since it starts host processes and waits on them (`Tui.runInTui`).
The status line names it until its result lands, and the same action on that instance does not start twice meanwhile.
What this gives up: a quit can come before the action is done, so isx then waits for it, up to a limit, before it exits (`Tui.finishRunningActions`).
A result that lands after the TUI came back from a shell or a build does not replace a message already on the status line: a failure goes to the warning log, text to copy by hand shows after the next key, and any other success is not shown.
An action's failure, a background task's failure and text to copy by hand hold the status line until a key in the tables, since the person may not have read or copied it yet.
A key ends only what a frame has shown, since several keys can arrive between two frames.
When another message is written over one of them, it shows again after the next key.
A failure goes earlier once the same thing is tried again, a refresh of the listing included, since it no longer says how things are (`StatusLine.replace`).
What arrives meanwhile waits behind them, one message per key, and a failure or text to copy still on the line or waiting when the TUI quits is printed on the terminal (`StatusLine.waitForKey`).
A failure of the build, branch or edit the terminal was lent for, or of the read a key waits for, holds it the same way.
News that came with no key of its own holds the line until the next key: that build's success, that an instance no longer exists, which instances a batch stop left out.
A key's plain answer, such as that an instance is busy, holds nothing, since pressing the key again says it again.
Every message goes through one class, `StatusLine`, whose methods each take one kind of message and whose state is private, so the compiler refuses a write that skips the choice (#3776).
What this gives up: after a build or a branch, the end of a background task shows only after a key.
A read that lands wakes the UI thread (`Tui.Wake`), so the key acts at once rather than at the next tick (`Tui.runnerConfig` sets its rate).
Enter in the clean dialog deletes off the UI thread too, and the dialog stays and says so until the result replaces it (#3448).
No key closes it meanwhile, since a build started beside a clean could lose the base image it starts from.
Ctrl+C quits isx, so a wedged Incus does not hold the terminal; the clean then stops between two deletes, and the next scan finds what is left.
What this gives up: nothing else can be done in the TUI while a long clean runs.
What reading before acting gives up: a key that opens another dialog, or a second action key, even one the listing answers at once, pressed before the first one's read lands drops the first, which does nothing.
A destroy the person already confirmed is the exception, and follows its check whatever the screen does meanwhile.
A shell whose checks land after a stop, restart or destroy of its instance began does not open, and the status line says why.
One whose instance was destroyed meanwhile says it no longer exists, not that Incus failed, at the cost of one listing of the instances after a failed step, which must answer without it.
A shell's repairs, which can start the instance, run only once its network mode and proxy checks landed and the key still goes ahead, one at a time for each instance, so a dropped or repeated key does not repair twice at once.
They claim the instance as a stop or destroy does, so none races them: a destroy of every or of the marked instances skips it, and any key that acts on the instance pressed meanwhile, in the table or the details, is refused rather than dropping the shell.
A confirmed destroy's instance or template counts as busy while its check reads.
A new TUI session drops every answer still out from the one before, since the screen it was asked on is gone.
F3 on a template shows its repositories at once and looks for their host checkouts off the UI thread, saying so until each answer lands.
Re-entry after a shell reloads before its first frame, since nothing of the TUI is on screen to keep live.
What this gives up: after a task such as a destroy, the btrfs accounting status, its repair poll and the referenced-size backfill are read again only on `r` or TUI re-entry.

A light refresh merges and rebuilds every row even when the listing did not change, such as after the TUI's own pending-operation marker is set and cleared.
That costs well under a millisecond on the UI thread, at most once a second, so it is not skipped (docs/dev/PERFORMANCE-NOTES.md "A light refresh of an unchanged listing").
What this gives up: about half a megabyte of short-lived allocation per refresh with sixty instances.

**Nothing on the UI thread blocks, and the tests check it** (#3359, #3657).
A key or a tick that waits on Incus, a process or `config.yaml` freezes the whole TUI while Incus is slow or wedged, and the tests' Incus answers at once, so no test noticed.
So the TUI marks the thread doing its work: `UiThread.within` wraps each `handleEvent` and `render` call, from the runner or from a test.
Each seam that blocks checks the mark once: `IncusApi`'s transport (every Incus request), `Subprocess` and `GuestExec` (host and guest processes), and `SpawnConfig.loadStrict`.
On a marked thread the check throws, naming the seam and the call, and keeps what it threw, so `UiThreadReachedExtension` fails the cli test even when a key handler caught it.
The executors the tests swap to run a read in place (`fullReloadRunner`, `dialogReader`, `BackgroundTaskManager`'s and the like) run their task through `UiThread.leaving`, so a read that is off the UI thread for a person counts as off it in a test too.
A place that blocks on purpose, or has not been moved off yet, says why through `UiThread.allowBlocking`.
The check is on only in a test JVM, which surefire's `isx.test.ui-thread-check` property turns on.
In the shipped binaries `UiThread.CHECKED` is false, and the native image folds every check away.
That check finds only what a test presses, and #3448, #3657 and #3685 were freezes no test pressed.
So `UiThreadGateTest` also follows the calls in the compiled classes from `Tui.handleEvent` and `Tui.render`, and fails when they lead to a seam, naming the way there.
The seams are the methods that call `UiThread.check`, so both checks share one list and one `allowBlocking`.
A lambda counts as run where it is made, unless it is handed to a helper the gate lists as running it off the UI thread, such as `actWhenRead`'s read.
What background work posts back to the UI thread, through `Tui.onUiThread` or the workshop dialog's `Host.onUi`, runs there, so the walk starts from each of those lambdas too.
Run on the commits before those three fixes, it names each of the freezes, and it takes about a second.
What it gives up: a new helper of that kind must be added to the gate's list, and a wrong entry there hides what it covers from the gate.
A new way to post work back to the UI thread must be added too, or what it posts is not checked.
It does not follow a function kept in a field through a constructor, a lambda in a variable to where it runs, reflection, or calls inside libraries.
The tool definitions and the daemon's version are taken as already in memory, which only the run-time check can disprove.
Plain file reads are checked by neither, since the tick reads small local files that cost well under a millisecond.

Splitting `applyReload` so its merge never gets an Incus client was rejected: it would have stopped one of those three freezes, and the others were in `Tui`.
A production watchdog that logs a slow tick's stack was rejected too: it reports a freeze after a person met it, at the cost of a thread and a log they must send.
It is worth weighing again if a freeze is reported that both checks missed.

**Background work always settles** (#3663).
Work off the UI thread that ends in an `Error`, such as running out of memory, passes a `catch` of `RuntimeException`.
The state that says it runs then stays set: the list stopped refreshing until a restart (#3626), and a repository's step stayed `Priming` (#2380).
So `InFlight` owns the flag of the TUI's work that runs at most once at a time, and clears it however the work ends.
It replaced a flag for each piece of work, each with a `finally` of its own to remember, and costs one small object each.
Work that runs once and hands its result to the UI thread has no flag to own.
It catches `Error` where it already catches `RuntimeException`, and hands over the failure.
No gate test looks for a flag cleared outside a `finally`.
Such a flag has no shape a source scan can tell from any other boolean, and the bugs of this kind that had no flag, such as a dialog's busy line, would pass it.
What this gives up: a contributor can still write a boolean by hand, and review has to notice it.

**Races are closed at the point of action.**
No refresh latency makes "the list is current" true at the instant a key is pressed, so actions re-check existence immediately before running and report "no longer exists" in the TUI instead of an Incus error.
While the subscription is up and every received event has been applied, the listing itself answers -- asking Incus on each keypress would let a wedged daemon freeze the UI -- and only otherwise does the check cost one `GET /1.0/instances/<name>`.
That request runs off the UI thread, and the action follows when it lands, only while the screen is still where the key was pressed (#3363).
An action on several marked instances checks them all with one `GET /1.0/instances`, whose answer holds only their names.
The one gap, an event still in transit, is covered by the action's own error handling and by the shell path re-checking before it connects.
Dialogs whose target disappears are closed with the same notice on the next refresh.
The detail and actions dialogs render the current table selection, so otherwise a refresh that moved the selection off a deleted row would silently repoint them at a different instance.
A failing existence check does not block the action: an Incus hiccup should surface as the action's own error, not freeze the UI.

**The cursor comes back to the instance the terminal was lent out for.**
A shell, a branch and a deferred action each hand the terminal over for one instance (`Tui.returnsToInstance`), and a person back from it most often acts on that instance next, so the next session selects it by name and tints its row (`Tui.leaveFor`, `enterSession`).
The instance may be gone by then, destroyed from another terminal or by `isx mcp`'s cleanup: the status line says `<name> no longer exists`, and the cursor goes to its nearest neighbour still listed, the rule a deleted row follows, never silently to the first row.
A branch that failed made no instance, so nothing is said to be gone and the cursor stays on the instance it was on.
A search left open, which only a task joined from it does, is closed on return: it could hide the very row the cursor comes back to.
What it gives up: an instance renamed from another terminal meanwhile reads as gone, since the listing holds nothing that ties the two names together.

**Ages as elapsed time.**
A wall-clock age ("today 21:20") is wrong the moment the date changes unless re-rendered, and misleading across midnight even when it is.
Ages are now elapsed-time wording ("3h ago") computed on whole minutes, so the text is a pure function of the current minute and the TUI re-renders rows exactly when the minute changes -- no Incus call involved.
The absolute timestamp is still in the F3 detail view.

## Warnings while the TUI owns the terminal

A warning printed while the TUI renders is drawn over and scrambles the screen, so shared code reports through a sink each caller routes (CLAUDE.md).
Two things were still wrong after that rule was written (#872).

**Some code has no caller to take a sink from.**
`ToolDefLoader` printed tool-definition problems to stderr, and loaders are built far from any command: `ToolProxyResolver.proxyToolSetups(config)` builds one for account validation, which the TUI reaches through `AccountSelection`.
Threading a `Consumer<String>` through every such path would change a dozen signatures for a warning none of them care about.
`Warnings` (`common`) is the entry point for this case: `warn(message)` goes to the bound output like every other warning (see "One output seam" below).
The TUI binds its log around its reloads and while its runner draws; while it has released the terminal to a build or a shell, which must print their own errors, it binds a terminal that also copies warnings into the log.
A TUI-launched build that refuses an unparsable file says "see the error above", so the error has to be above it.
Taking a sink from the caller stays the first choice; `Warnings` is for code where there is none.
The loaders also keep what they found (`ToolDefLoader.warnings()`, like `conflicts()` and `parseFailures()`), so tests and callers that want to act on it need not listen.
The default sinks of `ImageDef.loadAll()`/`loadAllWithConflicts()` go through it too, since `BranchFlow` -- which the TUI branches through -- calls `loadAll()`.

**A branch made from the TUI keeps its warnings in the log** (#1646).
The TUI branches on the released terminal, so `BranchFlow` prints there as `isx branch` does.
But the shell that follows draws over it, and the TUI redraws over that, so a warning printed then was gone before anyone read it.
The TUI binds `Output.copying` around every action it lends the terminal to, the branch included, which copies every warning of the branch into the `WarningLog`, as for a build.
So code on the branch path warns through `BuildOutput.warn` or a sink the caller gives it, which `RuntimeSetup.setupRuntime` takes for an incomplete setup and a failed SSH host entry.
A bare `System.err` line reaches the terminal only.
The sites on the branch path that printed one (GUI and KVM passthrough's explanations, the CA mismatch note, #1690) now warn through `BuildOutput`.
GUI and KVM passthrough return why they could not, the cause and then what to do about it, and the branch makes it one warning with what it does instead (`Unavailable.warn`), since the log used to keep only "Continuing without GUI passthrough." with no cause.
The pre-upgrade CA note is a warning rather than a note, so the TUI's copying binding keeps it.
`common/vm` and `common/proxy` report through `BuildOutput` too: the VM's start before the TUI opens is the same header, start and wait as `isx vm start`, and a proxy refusal is one banner the TUI's log keeps (`ProxyHealthCheck.refusal`).
The TUI's error dialog for a proxy that cannot serve instances shows the same words, from `ProxyHealthCheck.explanation`, so the two never drift apart (#2542).
`ProxyService` reports its install, stop and restart the same way: what was done as steps, why it failed as an error with the journal's lines or launchd's last run under it.
A command's answer has a kind of its own, `Output.results()`: a stream rather than a method per line, since the printers (`OutputFormat`, the tables) already take a `PrintStream`.
A terminal's is its stdout, as it is at that moment, so a result written during a live step freezes the step's line first; an output that is not a terminal has none, so a result is never drawn over the TUI.
A status report lays out its fields itself (`ProxyCommand.Status.field`): a result is content, and the fence on indented print literals is for progress and diagnostics, which groups indent.
A template's validation findings are not a result: `isx templates edit` reports each one as an error or a warning, and a clean file as an `ok`, so they take the terminal's colours and the safe lines every diagnostic gets.
A restart reached from a start (`tryAutoRestart`) reports to the `Output` its caller hands it, and so does `LaunchdJob`, whose refusals are warnings the TUI's log keeps.
The proxy daemon runs some of that code (the bridge DNS, certificates, the API traffic log), so it binds `Output.logTo`, which keeps progress as info lines instead of dropping them, as a log-only output would.
Why a command failed is an `error`, a kind of its own (red `Error:` on stderr, no closing blank line), since a warning would say it went on; off a terminal it is a diagnostic, and the TUI's copying binding keeps it.
Notes go to their own sink, which the proxy prints on stderr alone (`ProxyLog.trace`): the API traffic log writes one per request, which the lifecycle log of starts and reloads should not keep.
The daemon's own code says what it says through `ProxyLog` too, the proxy module's one gate to the raw streams.
Its help, version and start banner are `ProxyLog.stdout`, laid out as given; a reload, a start failure and a config watcher's failure are levels, which the lifecycle log keeps, advice lines included; a request's cache line or upstream error is a `trace`, with its stack trace where there is one.
The console tee that copies both streams into `proxy.log` lives there as well (`teeConsoleTo`), so the proxy's main replaces no stream itself.
A proxy refusal's lines are plain text, since the TUI's log keeps them as given; `tryAutoRestart` and `waitForDns` report their progress as notes and why they failed as warnings, so the log says why a restart did not help.
Progress stays on the terminal, where it is read while the branch runs.
A start's warning is a typed `warn` on the `Output` its caller hands it, its advice as details, so no message in `lifecycle/` marks itself `Warning:` for a sink that would print it as it comes.
Neither does code outside it: `AutoRemoteService` takes the caller's `Output` too, a remote added or removed a step, one it could not add or remove a warning.
`BuildOutput.warningText` still drops a leading marker from any warning's text, such as a guest command's own `Warning:` line.

**Editing a template from the TUI prints only what a question is about.**
The TUI draws over the terminal as soon as the editor closes.
What the edit printed there was seen only later, above the output of the next build, where "Template is valid" three times read as the build checking one template three times.
A warning of a missing credential was lost the same way.
So editing and creating a template bind the warning log alone inside the copying terminal, and `TemplatesCommand.OnValid` hands the TUI the template's name and its warnings.
The log merges only identical texts, and the reload on return logs what the loaders find, so a warning a loader also gives is logged in the loader's words.
Any other names the template first.
The status line says that the template is valid only when the edit raised no warning, since it would hide the announcement of one.
An override of a built-in that the edit created is said there either way, and a warning is then announced after the next key.
The findings of a file that is not valid still print, because the "Re-edit?" question under them asks about them.
What it gives up: the terminal keeps no record of an edit made from the TUI.

`Warnings` reports a distinct message once per output.
The same files are loaded many times in one command (every fresh loader re-reads them), and before this `isx branch` could print one broken tool file's warning several times.
The memory is per output, not per process.
The TUI's drawing output lives for the whole TUI session, so returning from a shell does not re-announce the same definition problems, while the terminal is another destination, so a build still prints a warning the TUI already logged.
`forgetReported()` clears an output's memory for the one case that wants repeats: the user asking for a reload.

**One output seam** (#1703).
Before it, three mechanisms reported with no boundary between them: `BuildOutput`'s static printer, `Warnings` with its own redirect, and `Consumer<String>` sinks.
The TUI had to redirect one and copy the other, and the copy caught `BuildOutput.warn` alone, so a `stepWarn` or a banner on the branch path was drawn over and lost.
Progress printed while the TUI drew scrambled its screen, since only `Warnings` were redirected.
Now `BuildOutput`'s static methods hand every message to one bound `Output`, and only the owner of the terminal binds it: the CLI keeps the `TerminalOutput` default, the TUI binds its log while it draws and a copying terminal while it lends it out, `PreTuiOutput` a terminal that holds what `Warnings` reports, `isx mcp` a terminal on stderr, the proxy its log.
The first run of `isx init` binds `Output.detailsLogged` around its block of setup and its build (#2528): outcomes, warnings and questions reach the terminal, while step lines, notes and lists go to the client log, shown only before a warning or question that follows them.
The client log (`ClientLog`, `~/.local/state/incus-spawn/client.log`) keeps to a size, since every isx process on the host appends to it for as long as the host is used.
It rolls over as `mcp.log` does (design/mcp.md "The audit log rolls over at a size"), at `ClientLog.MAX_FILE_BYTES` and keeping `ClientLog.KEPT` older files.
The size is set from its largest writer, a first run's details and the whole output of its host commands, so the current file holds several such runs.
A rollover during a run leaves that run's first lines in `client.log.1`, so when `client.log` is short `isx doctor --bundle` makes up the rest of its tail from that file.
A failure's diagnostics are a kind of their own, `Output.failureDetail`: a note wherever a person reads the whole report, and in this output a line of the log that is never shown again.
A failed build's container status and LXC log were notes, which this output held and replayed before the warning that names the saved report: twenty lines wider than the frame, above a closing box that said "Fix the error above".
The error and the warning with the report's path stay on the screen.
A failed step is printed, not copied: whoever called it reports the failure, as the TUI's status line does.
An output that is not a terminal ignores progress and notes by default, while every diagnostic defaults to `warn`, so a new binding cannot lose a warning by forgetting a method.
The TUI binds its copying terminal around every action it lends the terminal to, not per action, so the next action added cannot forget it.
The one exception is under "Editing a template from the TUI prints only what a question is about".
`Warnings` remembers what it reported per destination (`Output.destinations()`), so a copy of the TUI's log does not add a warning that log already holds.
It reports through `Output.warnAside`, which a terminal prints on stderr alone: a command's own warning ends with a blank line on stdout, which would add an empty record to a query's results.
Bindings nest; one closed out of order throws, since it would put back an output already gone.
Every call site kept compiling, and the binding is one volatile read per message, so the branch/start/shell path costs nothing more.
**Alternative:** a tee of `System.err` into the TUI's log.
**Why not:** it splits multi-line messages, captures notes as warnings and hides the raw prints the fence (`RawOutputGateTest`) exists to expose.
**`lifecycle/` takes an `Output`, not `Consumer<String>` sinks.**
Its sinks lost the kind of each message: a progress sink also carried warnings, marked `Warning:` and indented by hand so a sink that printed as it came would show them, and a multi-line explanation had nowhere typed to go.
Some callers had no sink to pass at all: the TUI's restart started an airgapped instance with `msg -> {}`, so a dropped inbox went unsaid.
Now every reporting method there takes one `Output`, where a step is a `step` and a warning a `warn` with its details, and `StaticIpAllocator.Output` is gone for the same type.
The CLI passes `BuildOutput.bound()`, which forwards each message to whatever is bound when it is reported, and the TUI its drawing log, from its background threads too.
**Alternative:** let `lifecycle/` call `BuildOutput`'s static methods and rely on the binding.
**Why not:** the binding is process-wide, and the TUI runs lifecycle code on background threads while it draws (a restart, an account switch, a destroy); an explicit output keeps those messages with the TUI's log whatever is bound meanwhile.
Paths only the CLI or a lent terminal reaches (a branch, a build's starts) take `BuildOutput.bound()` from their caller, or default to it.

**A build's lines belong to their sections** (#1935).
The seam fixed where a line goes and what kind it is, but not which section it sits in.
Any code could call the static `BuildOutput.note` or `stepStart`, and its line landed wherever the cursor was.
A note about an auto-added tool once printed after the DNS check and before the Packages group, outside the Tools group it was about.
So on the build path a line inside a section is written through the `Output.Group` that section's code holds, and a tool setup is handed the Tools group (`ToolSetup.install` and `reconfigure` with an `Output.Group`), through which it reports its progress.
Outside a build, a setup reports through its container's output (`ToolSetup.outsideBuild`), never the static calls.
A helper a setup shares with other commands, such as npm's registry retries, reports through its container's output too, since `isx update-all` runs it with no Tools group.
The gate does not see a call through a container's output; that output is the bound one in a build, so the line still lands on the live step.
Code that plans a build (`BuildTools`, `BuildDownloads`, the definition loaders) returns data, and the section that renders it prints it.
`SectionOutputGateTest` holds all three, and `BuildTranscriptsTest` records a whole build from its parent and a chain set up in one instance against `FakeIncusDaemon`.
The transcript catches what the types cannot: a line printed between two sections, a tool named twice, a check that reports nothing.
The build's own steps directly under its header (`Starting from`, `Configuring DNS`) belong to no group, so `BuildCommand` and the step runners still make static calls.
The gate counts them per file and fails when a count goes up, or goes down without the count being lowered with it.
It counts `isx branch`, `isx start` and `isx update-all` the same way, the commands it covers next.
**Alternative:** give `Output.Block`, the build's header, the step methods too, and remove every static line-level call from the build path at once.
**Why not:** it rewrites every step of `BuildCommand` and the runners shared with other commands in one change, for lines that are already where they belong.
**What it gives up:** a step directly under the header can still be printed out of place; the transcript's list of the build's own steps is what catches one.

**Text the seam draws is typed** (#3163).
Text isx did not write kept reaching the terminal unfiltered, and each case was found by a person: prime output, VM console lines, repository paths, an exception's message quoting a guest's `/proc/uptime` (#3160).
The opposite mistake was as common: `OutputFormat.oneLine` wrapped names validated long before and whole messages of isx's own wording, so a reader could not tell which calls protected anything.
`TerminalText` (`common/util`) is text that is safe to draw, named for that guarantee rather than for where the text came from.
Each factory says how it became safe: `literal` is isx's own wording, `line` one line with every control a space, `lines` keeps its line feeds and makes each line safe the same way, `plain` keeps line feeds and tabs and makes every other control a space (`TerminalLink.plainText`) for text a person may copy, `guest` is `BuildOutput.guestText` of output already scrubbed, `link` is `TerminalLink.link`, which drops every control from the URL, and `format`, `concat` and `join` join only `TerminalText`.
`styled` adds a constant colour, and `boldRgb` and `boldIndexed` a colour made from numbers alone, which the logo's gradient computes cell by cell.
`"x" + text` gives back a plain `String`, so a mistake no longer looks like a filtered call.
`Output` and `BuildOutput` take `TerminalText` beside `String`, and `TerminalTextGateTest` holds cli and common to it, whole, reading javac's attributed tree rather than guessing types from the source; what it requires is `.claude/rules/terminal-output.md` "Text the seam draws is `TerminalText`".
**Alternative:** a type per origin (`GuestString`, `ConfigString`).
**Why not:** the sources have no end, and a bare `String` from an origin nobody typed stays unprotected, while the places that draw are few.
The `String` overloads stay for isx's own constant wording, which the gate holds them to.
**Alternative:** remove them.
**Why not:** each fixed message would then be wrapped in `literal`, which protects nothing the gate does not already check.
The gate leaves out `Output` and `BuildOutput`, whose overloads hand that wording on, and the proxy's sources, which call no sink themselves.
`isx doctor`'s list of findings goes to the results stream, which the gate does not see, so `formatFindings` makes it safe: each finding is one `line`, since it can quote what a guest or a program printed, and the advice under it keeps its `lines`.
Two findings keep their `lines` too, indented under the finding, since isx words their advice over several lines with commands to copy (`Finding.laidOut`): an Incus that does not answer, and a VM that cannot start because `isx-vm` is missing.
`Prompts` shows only `TerminalText`: it makes a question or a said line given as a `String` safe with `lines`, since a question often names an account, a path or what the person typed, and a caller whose question holds a link or a colour hands it over typed, or its escape would be shown as text.
Every output implements the typed methods, so the type reaches the terminal, the logs and the recorder whatever code called it.
`Warnings.warn` makes a `String` safe with `lines` before it reports it.
**What it gives up:** the gate, not the compiler, refuses a run-time `String`, so a mistake is found by the tests rather than while compiling.
`list` takes `TerminalText` items alone, so there the compiler refuses a `String`.
A credential namespace is still wrapped in `line` at each use.

**What a command printed is a type** (#3163).
A command's `stdout` and `stderr`, in a guest (`IncusClient.ExecResult`, `GuestExec`) or on the host (`Subprocess.Output`), are each a `Printed`.
A failure message that quoted them as strings showed a credential whenever one caller forgot the scrub, and `ExecResult.assertSuccess` forgot it for all of its callers.
`Printed.toString` is the scrubbed text, so `"Failed: " + result.stderr()` is safe as it is written, and so are a log line, a record's `toString` and `TerminalText.line(result.stderr())`.
A part, such as the last line, is taken from `Printed.scrubbed()`, which is the whole output scrubbed.
Code that reads a value from the output, or writes it back to a file, asks for `forParsing()`, which is an ordinary `String`.
**What it covers:** the compiler refuses the stream where a `String` is wanted, so a new caller has to choose, and joining it to a message, which compiles, is the safe choice.
**What it gives up:** after `forParsing()` the compiler no longer knows the text was printed.
`PrintedGateTest` refuses `forParsing()` in a statement that throws, logs or shows, and does not follow a value kept in a variable, so that stays a rule.
A record that hands a command's output on, such as `SudoPrompt.Ran` or `LaunchdJob.Result`, holds the `Printed`, since a message made from its `String` looks the same and is not scrubbed.
A tool that reads a value with `toString()` gets a stripped and possibly redacted one, and the compiler does not object.
Incus's own logs of an instance (`IncusClient.getLog`, `consoleLog`, `qmpLogOrNull`) are a `Printed` too, since whatever runs in the guest can write to its console, and so is what a `TailBuffer` kept.
So is what a delegated task printed (`Tasks.Status`, `Tasks.run`).
There the coordinator is the program that asked: the output of an `exec` or a command task's result, an agent's report and its diff reach it as printed, since a marker in a diff or a file it reads would mislead it.
What isx picks to say why something failed or what an agent is doing is scrubbed: a refusal, `agent_stderr`, the recent activity and the last lines of a command `task_status` shows.
A line of that activity is scrubbed before it is cut to its length (`StreamJsonEvents.snippet`), since a URL cut inside its password no longer holds the `@` it is known by.
Some text is cut before isx has it: the instance sends only the end of an agent's stderr or of a command's output, and the start of a runner's error.
There the line that lost its start, or the word that lost its end, is left out of what is shown (a carriage return ends a line too, since a progress bar may print no line feed), and a note stands in for a line that was all there was.
**What that gives up:** a single line longer than the limit is not quoted, though its end might have said what failed.
**Alternative:** send more than is shown and cut after the scrub.
**Why not:** a longer line is still cut somewhere, so the rule would be needed anyway.
That line goes only once the whole text is scrubbed: it may hold what a credential on the next lines is known by, such as a private key's `BEGIN` marker or an `Authorization` header, so nothing the scrub would have redacted is shown.
So the instance sends the end as it is and says whether it was cut (`TaskScripts.status`, `AskScript`), and no script decides what to leave out.
**What that gives up:** a coordinator that reads a file with a credential in it still receives the credential.
**Alternative:** refuse to join a `Printed` at all.
**Why not:** Java cannot refuse it, since `+` takes any object, so the join has to be the safe case.

**A `Printed` knows where it was cut** (#3594).
Each place that cut a text was first fixed alone, and the next one showed part of a password again.
So whatever drops part of an output says so when it makes the `Printed`: `endOf` for a dropped start, `endsOf` for a dropped middle, `asLastLines` for a log's last lines.
Each kept piece is scrubbed whole first, and only then loses the line the cut fell in, since that line may hold what the next ones are known by.
A private key whose `BEGIN` marker the cut dropped is not recognized by that scrub.
So what follows the cut also loses all up to an `END` line with no `BEGIN` before it, or the lines right after the cut that read as a key's body.
A key that was open where a gap starts runs on after it, up to its `END` line, or through all that follows when there is none, as in an output that was not cut.
`forParsing()` still gives the output as printed.
Two streams shown together are joined with `Printed.join` and scrubbed once, since a key may run from one into the next.
Code that joins an output to other text and scrubs the whole takes `toScrub()`: raw when nothing was dropped, and already scrubbed when something was.
`PrintedGateTest` refuses a scrub of `forParsing()` or a new `Printed` made of it, since either forgets the cut.
**What it gives up:** a gap in the middle loses up to a line on each side of the note that says how much was left out, and a first line that only looks like a key's body, such as a bare SHA-256 sum, is redacted.
A line after a cut that only names a key's `END` marker hides everything from the cut to that marker, since nothing checks that the lines before it read as a key: a stricter check would show more rests of one.
When a key was open where a gap starts and its `END` line fell in the gap, all that follows is redacted, and with it why the command failed.
Three rests of a key are still shown when its `BEGIN` line was dropped and no `END` line follows: a last short line right after the line the cut fell in, a body in lines shorter than 60 characters, and a body whose lines carry a log's prefix.
**Alternative:** a gate on `tail -c` and `head -c` in the guest's scripts.
**Why not:** nearly all of them bound a value isx reads and never shows, so the gate would be a list of exceptions.

**A command isx stopped may be cut in its last line** (#3597).
`Subprocess` marks what a process printed as `Printed.unfinished` whenever the process did not exit by itself, or when reading its output failed, and `GitProcess` does the same for a Git it stopped.
A guest command that ended with no exit code is marked too, since the instance or the connection may have gone while it printed (`ExecResult`, `GuestExec.Outcome.Exited`, `TailBuffer.text(int)`, `Container.execLines`).
So is what a delegated task printed while it still runs, once it is lost, or when a signal ended it, as a cancel does (`Tasks.parse`).
What is shown then leaves out a last line with no line feed, unless it ends in blank space.
A prompt such as `Password: ` does, and it often says why the command hung.
No credential the scrub knows is cut there, since none but a private key holds blank space, and a key is redacted from its `BEGIN` line on.
**What that gives up:** a last line that ends in neither a line feed nor blank space, such as `Password:` or `Connecting to example.org`, is not quoted.
So the progress bar of a running task is shown only when it ends each redraw with its carriage return.
**Alternative:** leave out only its last word, as for a line that is too long.
**Why not:** half a line reads as a whole one, and a control character that is shown as a space would split a password in two words.

**A VM's console log may be cut anywhere before its last 1 MiB** (#3597).
QEMU keeps the console in a ring of that size, each read empties the ring, and Incus appends what it read to one file.
When the VM printed more than that between two reads, the file goes on with a line that lost its start, and nothing marks the place.
So isx shows the last 1 MiB of a log at least that long, without its first line, since no such cut can fall later (`IncusClient.vmConsole`).
When the part left out says that the VM's agent failed, a line of isx's own says so in its place, since isx does not restart such a VM.
**What that gives up:** the start of a longer log, the boot messages included, though nothing may have been cut there.
A private key whose `BEGIN` line is in the part left out, with no `END` line after it, may be partly shown: the three rests named above are.
A scrub of the whole log knew that key by its `BEGIN` line, so here more is shown than before.
**Alternative:** show the whole log without its first line only.
**Why not:** isx reads the console repeatedly while it waits for a VM, so the cut is often not at the start.
**What it does not cover:** output lost while a person was attached to the console, or after a NUL character, leaves a shorter log, which isx cannot tell from a whole one.
A container's own console buffer keeps its last 128 KiB, and isx does not read it: `getLog` reads `lxc.log`, a file that is not cut.

**`guest` takes only scrubbed output** (#3163).
The saved copies of what a guest printed were scrubbed, while the warning on the screen showed the same output as it came, and each caller kept the order "scrub, then show" by hand.
`SecretRedactor.scrubGuest` returns a `ScrubbedText`, which nothing else can make, and `TerminalText.guest` and `guestLines` take nothing else, so the compiler refuses output that was not scrubbed.
The order matters twice: the scrub needs the raw text, which `guestText` changes, and the whole text, since the last lines of a key hold no BEGIN header to be known by.
So a part is taken from the `ScrubbedText` (`lines`, `lastLines`, `lastFilledLine`), never from the output before it.
What a host command printed (`sudo`, a package manager, the proxy's journal) goes through the same scrub, since it can print a credential too and one rule needs no judgement at each call.
**Alternative:** a second factory for output that needs no scrub.
**Why not:** each caller would decide again whether its output can hold a secret, which is the judgement the type removes.
**What it gives up:** a password a tool prints on purpose is redacted on the screen as well, and a person who needs it runs the command in the instance.
Nothing stops a caller from handing a guest's output to `line` or `lines`, which take any `String`; that stays a rule.

**isx scrubs what it writes once more, as a net** (#3163).
An exception's message can quote what a program printed, and the code that shows it cannot know.
So `line`, `lines` and `plain` redact credential shapes too (`SecretRedactor.scrubOwnText`), as do `ClientLog`, `ProxyLog`, the proxy's auth error on `/health`, the shell's status bar, and the TUI's status line, warnings, error dialog, workshop messages and failed AI Help answers, which are strings.
It is a net and not the scrub: a key's last lines, cut from their header, pass through it, so a program's output is still scrubbed whole before a part is taken.
The `sk-` of an OpenAI or Anthropic key counts there only where a word starts, or after an escaped character such as `\n` or `%3D`, since instances named `task-fix-the-login-flow` and `task-ant-build-cache` hold one too, and only with a run of letters and digits as long as a key has, since one named `sk-learn-pipeline-debugging` starts with it.
A key run on to a letter is left to the scrub of what programs print.
**Alternative:** the net alone, at the few places that draw.
**Why not:** it sees one line at a time, after the cut.
**What it gives up:** a URL with a password in it is shown redacted even where isx quotes it on purpose.
What a person approves in `isx workshop review` is not redacted (`TerminalText.exact`), since a marker could hide what they say yes to: the files, their names and paths, what the check found in them, the host reach, and the domains, accounts and tools of the proxy question.
Its helpers that wrap a text rebuild the pieces with `exact`, so what was redacted before stays so and the rest stays whole.
The text of a `copy-to-clipboard` action, shown where isx reaches no clipboard, is not redacted either (`TerminalText.toCopy`), since a person copies it from there.
A link (`TerminalText.link`) and a query's answer on `BuildOutput.results()` are not scrubbed, since both must hold exactly what they name.
The proxy's `--debug` traffic files and `isx proxy dump` stay raw, since a person asked for the traffic.

**A checked instance name is a type `format` accepts** (#3163).
`InstanceName` (`common`) is the name of an instance or a template, and it cannot be made from a name Incus would refuse, so it holds nothing a terminal acts on.
`format` and `concat` take it as it is (`ShowsAsText`), so such a name needs no `line`.
A name still held as a `String` keeps its `line`, checked or not, since `format` takes no `String`.
Code that works on an instance takes an `InstanceName`; a name a person or an agent typed stays a `String` until it is checked or Incus has an instance of that name.
A name that fails the check is answered as a missing instance (`InstancePrep.named`) or refused with the rule before anything is created (`BranchFlow.preflight`, `isx project create`), and before `isx branch` offers to build a template that is not built.
`NamespaceName` is the same type for a credential namespace, which the loader already holds to an identifier: `isx account` and the credential menus take it, while a namespace a person typed, or one an instance is pinned to, stays a `String` with its `line`.
**Alternative:** leave names as `String` and wrap each use in `line`.
**Why not:** the wraps hid which calls protected anything.
**What it gives up:** `InstanceName.of` throws on a name nobody checked, so a missed check ends a command with an error of isx's own, and requests to Incus, which take a `String`, ask for `value()`.

**Tests record, they do not capture** (#1703).
Tests used to swap `System.out` and `System.err` and search the bytes, which asserted on how a terminal draws a message rather than on what was said or of which kind.
A binding is process-wide too, so recording does not make tests safe to run in parallel; it makes them assert on meaning.
`RecordingOutput` (common test-jar) is the recording binding: every method of `Output` records a typed event (kind, message, details), and `OutputBindingTest` holds it to every method, so no kind falls through unrecorded.
A test binds it, or hands it to code that takes an `Output`; how an event is drawn is `BuildOutputTest`'s alone.
Checks whose only point was that nothing reached stderr, or that a copy reached a listener, were dropped, since the raw-output gate and the binding tests prove there is no other path; tests of which warnings a flow raises stay, reading the recorder or the log binding.
Nothing outside the gate classes prints raw any more, so only tests of a gate's own stream swap one: the terminal printer's rendering, the bindings, the pre-TUI hold and the proxy's `ProxyLog` lines.
`StreamSwapGateTest` lists them, each with why, and an entry that no longer swaps fails.
A class that calls another's swapping helper counts as swapping; it lists classes, not swaps, so a listed class's own helper can take a new caller, which review has to catch until the class is dropped.

**One status line cannot hold several warnings.**
The TUI used to put each warning on its status line, which shows one message until the next key.
Two operations warning close together -- a reload that finds a broken tool file, then a start that drops a missing inbox -- overwrote each other.
Each site had grown its own "first warning (+N more)" squeeze with no way to read the rest.
They now all go to one `WarningLog`, whichever thread raised them.
The status line only *announces* what arrived since the last frame (the latest, led by how many arrived, since a long line is cut off at the terminal width), and only when it is empty or holds an older announcement, so an action's result ("Failed to build") is never replaced -- the warnings wait for the next key; the header keeps "⚠ N warnings (w)" up while any are unread, so an announcement cleared by a keypress is not lost; and `w` opens a dialog listing every warning, newest first, with its lines intact -- several warnings carry a command or a YAML fix to copy, which a one-line status bar cannot show.
A warning raised again moves to the end with the new time instead of appearing twice, and the log is capped at 100 entries.
Warnings still unread when the TUI exits are printed once the terminal is released, so quitting does not discard them.
A refusal too long for the line, such as a branch's missing credentials with their remedy and a tool's note (#1759), goes to the log too: the line keeps its first sentence and points at `w`, and the log entry counts as announced.
AI Help with no account that can answer once refused on the line the same way (#1765); since #2541 it is not a refusal at all.
The TUI lends the terminal to the question that adds such an account, which says there why none answers, and waits for Enter when none was added, the error kept in the log.

The log is not cleared by a reload, because it records warnings that happened, not the definitions' current state: a fixed tool file's warning stays, with its time, until cleared (`c` in the dialog).
Clearing also calls the TUI channel's `forgetReported()`, so a warning that is still true comes back on the next reload rather than staying hidden for the rest of the session.

**What isx says before the TUI opens is drawn over too** (#1154).
Bare `isx` gets ready first -- on macOS it starts the VM, which also checks the running appliance against the installed one; a fresh host runs `isx init` -- and anything printed then sits on the screen only until the TUI takes it over, to be read after quitting.
Fixing each message would leave the next one to be found the same way, so `IncusSpawn.launchTui()` opens a window (`PreTuiOutput`) that the TUI closes before its first reload (so time spent at the pause leaves no stale listing).
Inside it, `Warnings` go to a held list that is handed to the TUI's `warningChannel` (so it does not announce the same one again) and from there to the `WarningLog`, which announces them as it does any other warning.
The stale-appliance notice reaches it this way (`VmManager.warnOfSkew`), at no cost to the user.
The header's "Appliance X: restart VM for Y" stays where the skew remains visible, and keeps skipping the first load so opening the TUI asks the VM nothing extra.
Everything else still reaches the terminal when it is written (a VM start or init that hangs must show its progress).
But `System.out`/`System.err` are wrapped to note that something was printed, and if anything was, isx asks for Enter before opening the TUI.
The wrapping is `StreamWatch`, a gate class of `RawOutputGateTest` (#1703): it watches the raw streams rather than the bound output, so a print that bypasses the bound output still counts.
The held warnings are then printed above that prompt as well, since a Ctrl-C there would otherwise lose them (the TUI that would have shown them never opens).
An Enter typed while isx got ready is discarded so it cannot end the pause unseen.
The window wraps `isx init` too: init's own text is exactly what the pause must not let the TUI cover.
The cost is that a `Warnings` warning raised during init is shown at the pause rather than among init's prompts.
The two remedies the issue named are both used, each where it fits.
Deferring a warning keeps the common case free of a keypress, while progress and prompts are not warnings, and replaying them into the log would bury the warnings that are.
A TUI that never opens (init declined) prints the held warnings as it closes, so none is lost.
Without a terminal there is nothing to wait on and no TUI to cover anything, so no pause.

## The main screen's tabs

The main screen has five tabs: Overview, Templates, Instances, Work and Storage.
Overview is the screen as it was before tabs: templates above, instances below.
Templates and Instances each give one list the whole height, Work is the instance list with columns of its own and a preview of the selected instance ("The overview of what each instance did"), and Storage shows the copy-on-write lineage tree, pool buckets and host caches (design/storage.md "The Storage tab: lineage tree, ghost parents, orphans and caches").

**Why tabs.**
The stacked screen was designed for short lists.
With many templates and many instances the two panels each get half the height, so both scroll and neither shows much.
A split that follows the focus was considered and rejected: rows would move on every Tab, and it has no place for a third list.
The overview of what was done in each instance (#2241) became the fourth, Work, which later got a layout of its own: a table to scan and a preview to read.

**The Overview is split in its middle.**
Each panel gets half of the height, and an odd row goes to the instances (`Tui.templatePanelHeight`, `PanelSplitTest`).
A list that does not fit in its half takes rows from the other panel, but only rows that the other list leaves empty.
It leaves one of them, so the lighter panel ends in an empty row that says its list is complete.
Before, the template panel was exactly as tall as its list and the instances got the rest, and with two long lists the height was shared in proportion to their lengths.
So a short list got a short panel, the border between the two moved whenever a list changed, and the screen looked lopsided.
What the middle split gives up is density: with two short lists, the empty rows are divided between the panels instead of collected at the bottom.

**Overview stays, and the TUI opens on it.**
People know the stacked screen, and with short lists it is still the best view, since it shows what is running beside what can be branched.
Opening on it every time keeps the first screen predictable.
The tab chosen is kept for the rest of that TUI run, across a shell or a build.

**Keys.**
Left and Right move between tabs, as do `h` and `l` beside the `j` and `k` that move between rows.
They stop at either end instead of wrapping, so holding one always lands on the same tab.
Digits were not free: a digit is its F-key ("Keyboards without F-keys").
Tab and Shift+Tab keep their meaning, the other panel.
In a tab that draws one panel the other panel is on the other such tab, so Tab shows that one.
The search bar keeps Left and Right for its cursor.

**One state, three views.**
The selection, the marks and the search filter belong to the lists, not to a tab, so switching never loses a place.
The Work tab finds more with the same search text, since it also matches each instance's work ("The Work tab's search finds an instance by its work").
The focused panel is always on screen: an action that focuses the other panel, such as returning from a new branch's shell, shows the tab that draws it.

**The tab bar costs one row.**
It could not share the header band, which at 80 columns is already full with the version, the running count or a warning, and the storage gauge.
Each tab is a filled cell, and the showing one is bold as well as in the selection's fill, for terminals without colour ([The TUI's visual language](visual-language.md)).
A one-panel tab carries its row count, which is what says how much a tab holds while it is out of sight.

**What this gives up.**
Every list has one row less than before, on every terminal.
Two keys, `h` and `l`, are no longer free for an action.

## Terminals the TUI cannot assume

Two things that looked fine in Ghostty broke in Termius (#1681).

**The screen is cleared before the first frame.**
tamboui sends only the cells that differ from the previous frame, and its first frame is compared with a blank one, so a cell the TUI leaves blank is never sent.
A terminal that keeps its old contents on entering the alternate screen showed them through those cells, such as the cursor gutter left of each table.
tamboui clears the screen before its first frame, since 0.7.0 (#597).
Ctrl+L clears it again in any mode, for output something else wrote over the TUI, and the next frame redraws the rows on screen while its reload runs.
tamboui clears again only on resize, so Ctrl+L is still isx's.

**No RGB colour is written unless the terminal proved it reads one.**
tamboui writes an RGB colour as a 24-bit escape whatever the terminal supports, and Termius drew every one of them in the same green.
The `isx` badge, the disabled function keys and the scrollbar track became green, and RGB backgrounds became black.
The theme is written in RGB and fitted to the terminal's `ColorDepth` before anything is drawn.
Truecolor is used only where the terminal says it draws it or `ISX_COLORS=truecolor` asks for it, and every other terminal gets the nearest 256-colour palette entry.
SSH does not pass `COLORTERM` on, so most remote sessions get the palette, as every session did while the theme held palette entries only.
`TuiTheme.of` fits each colour of the theme, and `ColorFit`, the last step of every frame, fits what a blend drew.
`TuiThemeTest` fails on an RGB colour in a theme below truecolor, on one left in a fitted frame, and on two surfaces that sit together and fit to the same entry.
The rest is in [The TUI's visual language](visual-language.md) "Colour depth".

**Keys are read in their legacy encoding.**
Pi and Claude Code turn on the kitty keyboard protocol, and Pi also xterm's `modifyOtherKeys`.
One that does not exit cleanly, or a multiplexer between, leaves the terminal sending Esc as `CSI 27 u` and Ctrl+C as `CSI 99;5 u`.
tamboui before 0.7.0 read neither, so Esc and Ctrl+C did nothing, and a dialog that closes only on them could not be left.
Only terminals that speak the protocol do this, which is why Esc worked in one terminal and not another.
The runner's config says tamboui's `KeyboardProtocol.LEGACY` and `LegacyKeyboardBackend` pushes no kitty flags but its own zero, since tamboui 0.7.0 otherwise pushes kitty flags 5 and reads the keys in that encoding, and LEGACY pushes nothing itself.
`LegacyKeyboardBackend` pushes kitty flags of zero on the TUI's alternate screen and pops them before it leaves, never touching the main screen's stack.
What still arrives encoded, from a terminal that ignores the push or a multiplexer that keeps its own mode, isx's `KeyboardProtocol` decoder turns back into legacy bytes before tamboui parses them.
It decodes `CSI code;mods u` and `CSI 27;mods;code ~`, drops key releases and keys with no legacy byte, and hands every other sequence on byte for byte.
Shift with a key that reports its shifted form (kitty's alternate keys, which Pi turns on) becomes that form, so Alt+Shift+1 is Alt+`!` as on a legacy terminal, never Alt+1 (Shift+F1).
A dropped key reads as a timeout rather than a second wait, since a release follows every press under Pi's flags and would hold back the runner's tick.
`ShiftTabBindings` no longer takes an unknown key for Shift+Tab: tamboui reads `CSI Z` itself now, and the old fallback turned an undecoded Esc into focus moving back.
`KeyboardProtocolTest` runs each encoding through tamboui's own parser.

**Keyboards without F-keys** (#1824).
Many keyboards have no F row, or give it to media keys, as MacBooks and 60% boards do.
So a digit is its F-key, 0 being F10, and Alt with a digit is Shift with that F-key.
The key bar keeps its F-key labels and draws each one's digit bold, and the rule is stated only in the F1 dialog, as what to press (`No F-keys? Use the number row instead:`).
On the context line it was constant noise that confused more than it helped.
The F1 dialog lists both forms of every key, and on macOS the setting that makes Option send Alt in Terminal.app, iTerm2 and Ghostty.
Its text does not wrap, so each line is kept short enough for a 70-column pane (`AboutModalTest`).
The rule is the same on every keyboard layout.
A terminal sends a digit as the digit however the layout types it, and Alt as an Esc before it, which tamboui reports as `ALT`.
It never reports Shift on a digit, only the layout's own symbol above it (`@` on US, `"` on UK and German), and the TUI reads keys in their legacy encoding, without the Kitty keyboard protocol or `modifyOtherKeys`, the only ways a terminal says more.
Shift+digit as the US symbols `!@#$%^&*()` was rejected as confusing everywhere else (Sanne): on AZERTY `&` is the unshifted 1 key, and would restart a row at once.
`Tui.handleEvent` translates the key once, before the mode dispatch (`DigitKeys`), so every F-key check in every dialog takes it and none changes.
A mode that reads digits itself says so on its `Mode` constant, which every constant must: the text fields (branch, edit, new template, AI Help) and the build menu, whose options are numbered.
The search bar keeps them too.
Mnemonic letters lost because the free letters do not match the labels (`r`, `a`, `c` and `n` are taken) and the bar has no room for a second key per item.
Esc then a digit, as Midnight Commander offers, lost because tamboui folds Esc and a key into Alt only within 50 ms, and Esc already clears the marks.
Ctrl+digit lost because terminals send most of them as control characters such as NUL and Esc.

## The overview of what each instance did
With many instances running, a person cannot tell from the list which ones hold work (#2241).
`isx overview`, the TUI's Work tab and `o` on its instance table show, beside each instance's status, purpose and last start, what the proxy's event log says it did.
That is the tokens its model calls spent, the first and last day it was active, the branches it pushed and kept, and the pull requests it opened.
Beside it they show what only the instance and GitHub know: what its clones hold, and whether each pull request is still open.
The TUI's view is the instance table with other columns, so the rows, the marks and F8 are the table's own, and marked rows are destroyed together as anywhere else.
The Work tab is that view in a tab, beside a preview of the selected instance, and `o` stays for a person already on the instance table (Sanne on #2264).

**The Work tab is a table to scan and a preview to read.**
With one column per fact, a row held nine columns, and each was cut to a stub: a closing message to twenty cells, the GitHub references to what fit beside them.
So the table keeps what a person scans to find the instance to look at: NAME, IDLE, WORK and TOKENS.
IDLE is the time since the newer of the last start (`last_used_at`) and the last line the event log holds of the instance (`44m`, `22h`, `3d`, `4w`), so an instance whose agent is still at work does not read as idle.
WORK is a symbol: `✓` clean, `±3` changes not committed, `↑1` commits not pushed, `±3↑1` both, `≡2` stashes alone, `?` unknown and `–` not read, so it reads with colour off (`WorkTable.work`).
A trailing `?` says a clone could not be read beside the work counted; stashes beside other work are in the preview alone.
Under a row, a second line holds the purpose, dim, and then the pull requests and pushed branches, only when there is one of them (`WorkTable.secondLine`).
The two lines are one row: the selection fills both, a mark is on the first, and the table's offset stays at a row's first line, so the whole selected instance is on screen (`MainScreen.alignedOffset`).
Tamboui clips a cell's second line to its column, so the second line is drawn across the table after it renders, in the row's own style.
NAME is the one column that gives width up: past 38 cells, or where the table is narrower, a name is cut in its middle (`WorkTable.middleCut`), so the end that tells `mcp-isx-agent-2458-companion-y27vl` from its siblings stays.
The Instances tab still never cuts a name, since there every column but the name can be left out instead.

The preview shows the selected instance in full (`WorkPreview`): its state and parent, the purpose wrapped, how long it has been idle and since what, the days it was active, the tokens and model calls, each clone that holds work, every pull request with its state, every pushed branch, and what its sessions said they did.
From 110 columns it stands beside the table, which keeps 64 cells until the preview reaches its cap of 90; on a wider terminal the table takes the rest.
A divider runs between them from the title rule, which names the instance, to the footer rule.
Beside the selected row the divider is heavy and in the accent, and a preview that does not all fit counts its hidden lines and scrolls with `J` and `K` ([The TUI's visual language](visual-language.md) "Layout").
Narrower, `p` shows it under the table when the panel has eight rows for it, and on a wide terminal `p` hides it; on the Work tab F6 edits the purpose, which `p` does elsewhere.
Whether the preview is drawn is one test (`Tui.previewDrawn`), which the context line's hint and the merge follow, so a terminal too short for it offers no key for it.
A title longer than the table keeps all it says, and the instance's name follows it on the rule.
What this gives up: a closing message, the active days and the state of each pull request are read one instance at a time, by moving the cursor, where the old columns showed a stub of each for every row at once.

`EventLogReader` (`common`) reads the sums of what rolled out and then the log's five files, oldest first, and matches a line to an instance by its incarnation, the listing's `created_at` (#1063).
A rename keeps an instance's lines, and a name branched again starts with none.
A line the proxy wrote without an incarnation is matched by name, so it may be an earlier instance's of that name.
The log keeps about 80 MiB of lines and daily sums beyond, so the counts start at its oldest line, which the TUI's title and the line under the table name, with the lines the proxy lost.

The log is read only while a person looks: on `isx overview`, on `o`, on entering the Work tab, and on `r` while the overview is shown.
In the TUI it is also read every few seconds while the overview's columns are on screen (`Tui.overviewWatchMs`), which costs a few file stats when nothing was added (#3290).
`r` reads every guest and asks GitHub again.
Otherwise a running guest is read again only when it was not read since its start, its reading is as old as `Tui.OVERVIEW_FRESH`, or the log says more of it than when it was read: a model call, a push or a pull request.
The watch applies no age, so an idle instance costs nothing while the tab stays open, and one whose agent works is read after its calls.
It reads such a guest at most once per `Tui.overviewGuestGap`, since a working agent calls the model every few seconds and each read costs the guest a few tenths of a second of CPU (docs/dev/PERFORMANCE-NOTES.md "The Work tab's watch against a working agent").
A call within the gap is read once the gap has passed, though the agent made none since.
What this gives up: while the agent works, the WORK and DONE columns may lag its clones and sessions by up to that gap and the watch's own interval; the log's counts are not delayed.
A guest whose work could not be read is read again on entering the tab, but not by the watch until the log says it worked.
A call the log records after a guest read started counts as not yet read, since the reading may not show what came of it, so the watch reads that guest again.
A working agent's sessions change at every read, so the merged summary is never in the cache after a watch read.
So the watch asks the model to merge an instance at most once per `Tui.OVERVIEW_FRESH`, and only for the instance the preview shows.
A merge it skips is owed, and is asked once that interval has passed, though the agent made no call since.
What this gives up: while the agent works, its merged summary may be up to that old, beside a WORK column that is current.
A failure that lasts, such as an unreadable config, is said once, until that part works again or `r` asks for everything.
GitHub is never asked again by the watch for the same pull requests, answered or not.
GitHub is asked again on the same terms, its answer aging like a reading, and when the log names other pull requests.
A stopped instance's kept reading is loaded again only when the instance stopped or started since.
So switching tabs quickly reads no guest again, and the rows on screen follow the agents at work.
What this gives up: work a person does in a shell, with no model call, is seen only once its reading is that old and the tab is entered again, or on `r`.
A pull request merged on GitHub likewise waits for the next entry once GitHub's answer is that old, or `r`.
`tui-live-refresh: false` turns the watch off with the rest of the live refresh.
In the TUI each row is shown as soon as what it needs has arrived, never held back by the slowest guest (#2625).
The log, the running guests and the host's config are read at once, and GitHub is asked as soon as the log is in.
A stopped instance's row is shown at once, with the reading kept on the host and its last merged summary, both from the disk ("A stopped instance shows its last reading").
A running one shows its WORK as soon as its guest answers, and its merged summary when the cache holds it.
A merge the model must make waits until the preview shows that instance ("Several sessions are merged by one model call").
The reads of the guests whose rows are on screen are started first, so they take the first read slots.
A cell says `…` only while nothing was read for it yet: a refresh, on `r`, on coming back to the Work tab or by the watch, keeps the last read's values until each is read again, and the title counts the guests still being read (`Work since Nov 1, ◐ reading 3/12 instances`, the glyph a spinner while motion is on).
What that gives up: for a moment a row shows the previous reading beside newer ones, and only the title says the refresh is still under way.
Only the latest read changes the table, so a read that ends after a later one started is dropped.
`isx list` never reads it, since completion runs it on every TAB.
A one-shot read parses every line of up to 80 MiB, which took about 0.4 s on the JVM (docs/dev/PERFORMANCE-NOTES.md "Reading the event log with task runs booked"); reading a line has become cheaper since ("Reading the event log" there).
The TUI keeps its read for the session (`EventLogReader.Incremental`) and parses only the lines the current file gained since.
That holds while the older files and the sums are the same files, unchanged, and the current file is the same file, grown; a rollover, a fold, a truncation or a file system without file keys reads the whole log again.
A file made again can get a deleted one's inode, and so its file key, so the last line read must also still end where the next read starts.
A last line the proxy has not yet ended with its newline is left for the next read.

The overview never shows a state nobody established.
A branch shows as pushed only when GitHub's answer reported it updated (design/proxy.md "The event log", #2266).
GitHub answers 200 even to a push whose branch it refused, a non-fast-forward or a protected one, so the proxy reads the per-branch report inside that answer.

**The Work tab's search finds an instance by its work** (#2736).
On the Work tab, `/` matches what the tab shows of each instance's work, beside the name, parent and address the Instances tab matches (`WorkTable.matchesSearch`).
That is its purpose and `isx mcp`'s, the pull requests it opened, by `owner/repo#12` and by address, and the branches it pushed.
A number alone, `2728` or `#2728`, names an issue or a pull request.
It finds a pull request of that number, or that whole number in the name, a branch or a purpose, and never part of a longer number or of an address, so `27` does not find every address holding 27.
Only what isx holds is matched: an issue named only on GitHub, such as in a claim comment, is not found, since asking GitHub on each keystroke would cost a request per instance.
Workers name their branches and purposes after their issue, so the local fields find them.
A search typed before the event log is read finds more once the log is in, and keeps the selected row.
Shift+F2 or Alt+2 joins the selected row's task without leaving the search, and the search bar names that key where the context line did.
The task picker it may open keeps the filter under it, so closing the picker returns to the narrowed rows.
What this gives up: on the Work tab, a search for a number no longer finds it inside an address or a longer number.

**The work state is read in the guest, and fails closed.**
`WorkState` runs one fixed script in each running instance through `IncusClient.execProbe`: as agentuser, with no login shell, killed after 10 seconds, its output cut at 64 KiB.
For each clone directly under the home directory or one level below, at most 50, it counts the entries of `git status --porcelain`, the commits `git rev-list HEAD --branches --not --remotes --glob=refs/isx/host/*` lists, less those under a tag a remote's fetch refspec names and under the commit the clone was made at, and `git stash list`.
Such a tag counts as kept because a shallow clone isx pinned to a tag keeps no remote-tracking branch, only the refspec `+refs/tags/<tag>:refs/tags/<tag>`, and its tag's history is no work.
Every other tag is ignored, so commits an agent tagged but did not push still count (review of #2272).
A named tag the clone no longer has, one the agent deleted, is left out of the count rather than failing it.
A full clone isx prepared from a snapshot for a tag pin, which is what a tag pin without `depth` gets, keeps the broad refspec and no remote-tracking branch instead.
For it the script reads the commit the clone checked out from the first `clone:` entry of HEAD's reflog, and leaves its history out, if the commit is still there.
An agent's tag never matches that entry, so it saves nothing; a reflog expired or rewritten loses the entry, and the history then counts, which errs on `unsaved`.
A clone with no remote at all counts every commit after its clone.
A clone isx prepared from a host checkout (`repos[].host-source`) keeps each exported tip as `refs/isx/host/<branch>`, which the script excludes like a remote-tracking branch, since the host still holds those commits (#2273).
So it counts only the commits made in the guest since the copy.
An instance built before that has no such refs until rebuilt, and counts the commits of its other exported branches that HEAD did not hold at the copy.
It fetches nothing, and `GIT_OPTIONAL_LOCKS=0` keeps `git status` from rewriting the index under an agent at work.
So the read never refreshes an index, and Git would hash every file it cannot vouch for again on each read (#2627).
Two things made that every file of a pre-cloned repository.
A clone writes its index in the second it checks out most of its files, and Git holds an entry as unproven while the file is not older than the index.
So the build refreshes each clone's index once the clock has left that second (`RepoCloner.settleIndexes`), waiting at most a second and a half for the whole build.
It waits until a tenth of a second past that second, since a file's time comes from the kernel's coarse clock, a tick or more behind the one `date` reads (#3169).
And every branch is a copy-on-write copy whose files are on another device than the index recorded, so the read runs `git status` with `core.checkStat=minimal`.
That compares only the size and the whole seconds of mtime and ctime, since `core.trustCtime` stays on.
What that gives up: a file replaced by one of the same size, within the same seconds of mtime and ctime as the index recorded, is not seen as changed.
An instance built before the change keeps its unproven entries until an agent's own `git status` refreshes the index, and gains only from the second fix.
The clones are read four at a time, fewer on fewer CPUs, each line tagged with its place and put back in order, and a line lost on the way makes the answer `unknown`.
A plain `.git` directory, not a worktree's or a reftable one, is read without asking Git where it is, and `git stash list` runs only when it holds a `refs/stash`, loose or packed.
The agents' sessions are read at the same time as the clones, into a file removed as soon as it is open, and written after the work section, so the output keeps its order and the 64 KiB bound cuts the same section.
The state is `unsaved` when any clone holds work, and `clean` only when every clone was read and holds none.
A timeout, a failed exit, an answer cut short, a line that is not the script's, a count Git would not give or a 51st clone make it `unknown`.
A stopped instance is never started to be read: that would cost its boot and change its last use, for a question the person did not ask of it.
It shows the reading kept on the host instead, and is `not read` only when there is none ("A stopped instance shows its last reading").
What this gives up: a clone elsewhere, such as `/tmp` or `/workspace`, and work outside any clone are not seen.
Every running instance is read in parallel, so the slowest one sets the wait of `isx overview`, while the TUI shows each as it answers.

**A stopped instance shows its last reading** (#2752).
A stopped instance's clones and sessions cannot change until it starts again, and every start moves its `last_used_at`.
So the read just before a stop stays exact for as long as the instance stays stopped.
A reading taken earlier while it ran is not: the guest may have worked between that read and the stop.
`KeptReads` keeps that reading on the host, in `~/.cache/incus-spawn/overview-reads/`, one file per incarnation, as the merged summaries are kept.
Two occasions write it: every read of a running guest that the overview, `o` and the Work tab make, and a read just before each stop isx makes.
Those stops are `isx stop`, the TUI's stop and its stop before a rename, and `isx mcp`'s two stops, each after its tools are told and before the stop request.
A rename moves the reading to the new name.
The read before a stop is the overview's own script with a shorter limit (`KeptReads.STOP_LIMIT`), since a person waits for the stop.
A guest that does not answer is stopped all the same, and its earlier reading stays.
Only an answer whose script ended well (exit 0) is kept, on either occasion, so a read killed at its limit or cut short by a stop never replaces a good reading with `unknown`.
A restart, and the stops a build, a network repair or `isx update-all` makes, read nothing, since the instance runs again or is not a person's.
A stopped instance shows the kept reading with its age: the preview says `read 4 days ago, before it stopped`, the overview's WORK cell `clean, read 4 days ago`, and its formats `read_at`.
Each kept file records which of the two occasions wrote it, and the instance's `last_used_at` as Incus gave it at the read.
Every stop isx makes writes its own read, except `isx stop --force`, since an overloaded guest would not answer it.
So a live read is left as the last reading only after a forced stop, or when the stop was not isx's: a host reboot, a shutdown in the guest or a plain `incus stop`.
Such a reading may miss what the guest did after it: the preview says `while it ran, so it may have changed before it stopped`, the overview's cell `while it ran`, and the formats `read_at_stop: false`.
When the instance started again after the reading, its `last_used_at` differs from the one recorded: the preview says `before its last start, so it may have changed`, the overview's cell `before its last start`, and the formats `read_before_last_start`.
In both cases the Work tab's WORK cell ends in a warning `?`, and DONE is never `untouched`.
The start is compared on Incus's own stamp, never the host's clock against Incus's, since on a Mac the VM's clock can drift from the host's; a file an older isx kept, with no stamp recorded, compares the read's time.
What is kept is the guest's answer as the exec gave it, already bounded, and it is parsed again when shown, so it stays the guest's untrusted text; an answer to another version of the script is not read back.
An overview of every instance removes the files of instances no longer listed, and the temporary files of a write a crash interrupted.
The TUI keeps a stopped row's shown reading until the kept one is read only when it was made after the instance was created, since the readings it shows are by name.
Reading a stopped instance's disk from the host was refused: `git status` on a clone whose `.git/config` the guest wrote runs that config's commands, such as `core.fsmonitor`, as the host user, and a VM's disk, or any disk on a Mac, is not readable from the host.
What this gives up: each stop isx makes waits for one read of the guest, which took 0.2 to 0.8 s in the measurement of "The overview's guest read, on Linux" in docs/dev/PERFORMANCE-NOTES.md, and at most `KeptReads.STOP_LIMIT` plus the exec's kill.

**Pull requests are asked about with the instance's own GitHub account** (Sanne on #2264).
`PullRequestStates` resolves the account the proxy would use for the instance: its `account.github` stamp, else the namespace's default.
A pin to a missing account, `inherit`, or no token means no request, so no other account learns which repositories an instance works in.
The pull requests asked about are every one the event log recorded for the instance, including one the proxy passed through without injecting the account, because the guest did not present its GitHub proof.
So the account may be asked about a repository it was never used for in that instance; GitHub answers only for what the account can see, and nothing of the answer reaches the guest.
All the pull requests of the instances on one account go in one GraphQL request, the repositories and numbers as variables, never written into the query, and a name that is not GitHub's shape is not asked about.
The accounts are asked at once, over one HTTPS client.
In the TUI, a pull request GitHub answered merged is not asked about again for that account while the session lasts, since a merged pull request stays merged.
One GitHub could not see, or a failed request, leaves its state unknown, and the cell shows the pull request without one.
Branch and repository names are the guest's text, so they are shown through `OutputFormat.oneLine`, and the newest 50 of each are kept per instance.
A pull request is shown as its `owner/repo#number`, never cut through, since a cut name does not say which pull request it is (Sanne on #2292).
`isx overview`'s GITHUB cell holds whole references only: a pull request without room for its state shows without it, and the ones after the last that fits are counted as `+3`.
Only a first reference wider than the whole cell is cut.
The Work tab's second line holds whole references the same way (`WorkTable.fitReferences`), after the purpose, which keeps at least 24 cells.
There the first pull request of a repository is `owner/repo#12` and a later one of the same repository `#14`, an open one in the link colour and a merged or closed one dimmed, and a pushed branch is `⇡ name`, which alone may be cut when it comes first and does not fit.
The preview lists every pull request whole, with its state in a word.
In the TUI a pull request links to its page with an OSC 8 hyperlink, its short form included, so a click opens it in a terminal that supports links.
The link is made only when the name has GitHub's shape (`EventLogReader.PullRequest.url()`), the shape `PullRequestStates` asks about, so no other guest text becomes a link.
The TUI has no hint for `o` on its context line, which has no room left at 80 columns; the F1 dialog lists it, and the Work tab shows the same columns without a key to learn.
The Work table has the same four columns at every width; what a wider terminal adds is the preview beside it, from 110 columns, and room for longer names.

**What was done is the agents' own closing messages, read in the same exec** (#2241, part 3).
`GuestRead` runs one script per running guest, in sections: the work state's first, then one per agent reader (`AgentSessions.GuestReader`), each in its own subshell and parsed on its own.
So a session read that fails or overflows leaves WORK as it was read: the output bound is 64 KiB for the work section plus 1 MiB per reader of sessions, and only the section it cut is not read.
A reader that failed names its agent as not read, and the other agents' sessions still show (`AgentSessions.merge`); only when no reader answered are the sessions `unknown`.
The newest eight sessions of all the agents together are kept, and every session is counted, so what a merge is given stays bounded.
Claude Code, Codex, Pi and Antigravity CLI keep a JSON Lines transcript per session, and one reader serves all four (`JsonlSessions`), each agent saying where its files are and which lines may be what.
Claude Code's (`ClaudeSessions`) lists `~/.claude/projects/*/*.jsonl`, regular files only and not a subagent's `agent-*.jsonl`.
Codex's (`CodexSessions`, verified with Codex 0.169.0) lists `~/.codex/sessions/<year>/<month>/<day>/rollout-*.jsonl`, and not `archived_sessions`.
Pi's (`PiSessions`, verified with Pi 1.5.2) lists `~/.pi/agent/sessions/*/*.jsonl`, and also sends each file's first line, its header, which names where the session ran.
Antigravity CLI's (`AntigravitySessions`, verified with agy 1.5.13, #2478) lists `~/.gemini/antigravity-cli/brain/<id>/.system_generated/logs/transcript.jsonl`, and not the `transcript_full.jsonl` and chunks beside it.
Its ask is the first `USER_INPUT` step the person wrote (`USER_EXPLICIT`), cut to what agy wraps in `<USER_REQUEST>`, without the time and settings agy adds after it.
Its closing message is the last `PLANNER_RESPONSE` step with text in its `content`, as the swarm sidecar agy ships reads it.
The first line was read from a run of agy 1.5.13 whose model call was refused, and the model's steps from that sidecar, since no model answered.
When Codex's or Pi's directory holds files but no session where its reader looks, that agent is not read, since a setting or another version may keep them elsewhere.
Claude Code's projects directory also holds memory files, so the same does not apply there.
Each reads the newest eight.
From each it sends the person's first lines among the first 500 and the agent's last lines with text among the last 5,000, read from the end with `tac`, so a transcript of any length costs a bounded read; eight 224 MB transcripts took 56 ms.
Each line is cut at 8 or 24 KiB and sent in base64, so no transcript text can frame the output.
The script runs only in a guest, always Fedora, and uses GNU `find -printf`, `tac` and `base64 -w0`, so its tests that read sessions run on Linux hosts alone; on macOS the parsing and the summary are still tested.
The script selects lines by substring only; the host decides on the parsed JSON's own fields (`Jjq.parseForeign`): the closing message is the last top-level `assistant` message, not a subagent's, with text.
Codex sends its own context as `user` messages too, the environment and a repository's `AGENTS.md`, so its ask is a message whose `content_item_kinds` are `user.text` alone, or, in a rollout that names no kinds, one that does not open with that context's markers.
The script already leaves those lines out, since an `AGENTS.md` longer than the bound would otherwise be the first candidate and leave no ask.
Its closing message is the last `assistant` message, never `task_complete`'s `last_agent_message`, which a turn interrupted after a completed one leaves at the older report.
opencode keeps its sessions in `~/.local/share/opencode/opencode.db`, so its reader (`OpencodeSessions`, verified with opencode 1.19.5) asks `sqlite3 -readonly`, which `OpencodeSetup` installs.
A database is read by its fields, so the query selects: sessions with no `parent_id` (one with a parent is a subagent's), archived ones included, and the text parts of the first `user` and the last `assistant` message.
Neither is a compaction's summary, nor a part opencode made up (`synthetic`) or set aside (`ignored`).
Each value is cut in the query to one code point past what is kept and sent in hex.
A database `sqlite3` cannot read (none installed, a schema the query does not know, a damaged file), or the JSON `storage` of an opencode from before its database, makes opencode not read.
Gemini CLI's reader (`GeminiSessions`, verified with Gemini CLI 0.68.0, #2363) lists `~/.gemini/tmp/<project>/chats/session-*.jsonl`, and not a subagent's chats one directory deeper.
Its first `user` message is the context Gemini CLI sends itself (`<session_context>`), often longer than the bound, so the script leaves it out.
Its ask is the first `user` message with text that is neither that context nor a command, the lines Gemini CLI's own session list skips; its closing message is the last `gemini` message with text.
A chat names no directory, so a Gemini CLI session shows none.
A file named with `@` puts its text in the message before what the person typed (`displayContent`), and a reply's thoughts follow its text, so the script trims such a line to the fields read before the bound cuts it (`JsonlSessions` `sed` trims, over at most 1 MiB of a line).
A rewind (`$rewindTo`) is not followed, so a reply the person rewound away may still show; what this gives up is exactness after a rewind, for a read with no state.
Copilot's reader (`CopilotSessions`, verified with Copilot CLI 1.0.114) lists `~/.copilot/session-state/<id>/events.jsonl`, and sends its first line, `session.start`, which names where the session ran.
Its ask is the first `user.message` the person sent, as shown rather than as sent to the model; its closing message is the last `assistant.message` with text; an event with an `agentId` is a subagent's and is neither.
A session that ended before its first message has no `events.jsonl` and is no session.
Its ask line drops `transformedContent`, the text sent to the model with the files attached, and its closing line keeps a message only through its text, since the model's reasoning follows it on the same line.
Bob's reader (`BobSessions`, verified with Bob 2.1.0) asks `sqlite3 -readonly`, which `BobSetup` installs, for the tasks of `~/.bob/db/bob.db` with no `parent_id`.
Its ask is a task's `first_message`, and its closing message the last `assistant` row of `messages` whose content is text, in the order of `rowid`, since Bob writes a task's rows at once with one `created_at`.
Bob 2.1.0 leaves a task's `directory` empty, so where it ran is the `workspace` of its `env`.
A database `sqlite3` cannot read makes Bob not read, as it does opencode.
The three readers were written from files each agent wrote against a local stand-in model that called a tool and then answered, since no account was at hand.
Sessions in a layout no reader knows are only found (`UnreadSessions`), and their agent is named as not read, so an instance only it worked in is never `untouched`.
Each check looks for session files alone, never the agent's directory, which a build fills with settings, extensions and policies.
Gemini CLI's chats saved whole as `session-*.json`, before JSON Lines, are found this way, and so is a file directly in Copilot's `session-state`, where Copilot keeps a directory per session.
Antigravity CLI's conversations are `~/.gemini/antigravity-cli/conversations/<id>.db`, one each, beside their transcripts in `brain/<id>`; Gemini CLI's reader never counts them, nor theirs Gemini CLI's (#2366).
Only a conversation with no transcript is found this way, and names Antigravity CLI as not read (#2478).
Their sections come before the readers', each a few lines with a 256-byte share of the bound, so the bound never cuts them.
A check that answered is not a reader that answered, so when every reader failed the sessions are still `unknown` (`GuestReader.readsSessions`).
When the newest candidate does not parse, cut at the bound or not JSON, the closing message is unreadable, and an older message is never shown in its place.
The ask is the same: when the first candidate does not parse, none is shown, never a later message.
The text is scrubbed as a guest's output is (`SecretRedactor.scrubGuest`), cut to 4,000 code points (500 for the ask), and shown a line at a time through `OutputFormat.oneLine`.
`isx overview`'s DONE column shows the newest session's first line that says something, `newest of 3:` before it when there were several.
The Work tab's preview shows the session count and the newest one's agent, then its whole closing message, wrapped, and the instance details show the ask and up to 20 lines of the closing message with the session count and the newest one's age.
In the instance details these are sections of their own, a blank line before each, every label at one indent and a long value wrapped under its start, since a value wider than the dialog was cut off at its edge (Sanne on #2292).
The details also list the instance's pull requests, each by its full URL as a link with its state, and its pushed branches, from the overview's last read of the log.
One session's message is shown as it is, with no model call.

**Several sessions are merged by one model call, on the instance's own Claude account** (#2241, part 3).
`SessionMerge` sends the closing messages and first asks of the sessions read, newest first, and each clone's counts, never a transcript.
It asks for four labelled lines: a headline, what was done, where the work stands, and what looks pending.
The call goes from the host through `AiHelpClient`'s transport to the account the proxy would use for the instance: its `account.claude` stamp, else the namespace's default.
The instance's sessions and code already go to that account, so no content reaches another one.
A pin to a missing account, `inherit`, or a Pro/Max subscription (whose token serves Claude Code alone) means no call, and DONE and the preview keep the newest session's message; the AI Help account is never used.
The answer is the guest's text at one remove, so it is read only in that exact shape, scrubbed and cut like a closing message, and shown through `OutputFormat.oneLine`; an answer in another shape is not shown and not kept.
`isx overview`'s DONE puts the session count and age before the headline, `merged from 3 sessions 2h ago: …`, so a cut cell keeps them, and `from 6 of 12` when only six of the twelve sessions were read with a closing message.
The preview shows the same label, then the headline and the three lines under the labels the instance details give them: Finished, State and Pending, inferred.
The instance details add the clones it saw: `from 3 sessions, 1 repository, 2h ago`.
The instance details show the other three lines, pending labelled as inferred.

**Merged summaries are cached on the host, one file per incarnation.**
`SessionMerge.Cache` keeps each in `~/.cache/incus-spawn/overview-summaries/`, named by a hash of the instance's name and `created_at`, so a new instance of the same name never shows an older one's summary.
Its fingerprint is a hash of the model, the prompt and the whole question, so the cache holds exactly when the model would be shown the same thing.
That covers what the issue named: a new session or closing message changes it, and so do the clones' counts of uncommitted changes, unpushed commits and stashes.
A commit that leaves the counts as they were, such as one pushed at once, does not; the closing messages describe it, which is what is merged.
A stopped instance is never merged anew, even from its kept reading: nothing starts it, and it makes no model call.
With no kept reading it shows its last cached summary with its age.
With one, it shows the cached summary only when that summary was made of the reading's sessions and clones, whatever model or account merged them, and otherwise the newest session's own message, so a merge of earlier sessions never stands for later work.
The cache keeps a hash of the prompt and the question beside the fingerprint for that match, leaving out only the model, so a merge made with another prompt is not taken for a merge of these sessions.
An overview of every instance removes the files of instances no longer listed; one filtered by `--status` removes none.
Files are written whole through a rename and readable by the host user alone.
At most four calls run at once in `isx overview`, which merges every instance that needs it before it prints.
The TUI asks for a merge only for the instance whose merged summary is on screen: the one its preview shows, or the one whose F3 details are open, the only two places it shows one, and it makes one call at a time (`Tui.mergePreviewed`).
Before, opening the Work tab made a call for every instance with several sessions whose cache missed, most of them for rows nobody looked at.
While the call runs the preview and F3 say `merging 3 sessions` with the spinner; a cursor that moves on starts no second call, the answer is still kept in the cache, and the instance then previewed is asked for next.
A summary the cache holds is shown at once for every instance, as before.
The cost and the wait of the lazy merge were not measured against a real Incus or a real account.
What this gives up: the first overview after an instance's work changed waits for its call, up to the transport's two minutes; a model's summary can be wrong, and the exact columns beside it are the check.
`untouched` is shown only when no session was found, every clone was read and holds nothing, the event log saw no activity, and every agent's sessions were read.
So a read that failed, a stopped instance with no kept reading or with one from before its last start, or an opencode database that could not be read never reads as untouched.
Beside the newest message, DONE and the preview name such an agent as not read, since it may have worked since.
What this gives up: a closing message can overstate what the agent finished, and WORK beside it is the check; a person's work outside an agent is not described.

## Interface text has rules of its own

The writing rules reached only the docs, while the text isx prints was written under no loaded rule, and no test read its wording, only its form (`StepLabelGateTest`, `RawOutputGateTest`) (#2542).
The review of the first run of `isx init` (#2528) found the same faults at every step, after two passes that were asked to fix exactly them.
So the rules for that text are `.claude/rules/interface-text.md`, which loads on every source that words a prompt, a message, a TUI label, a 403 body or an `isx mcp` tool description.

It is a file of its own rather than a wider `writing.md`, because an agent editing a Java source should not load 24 KB of rules about web pages.
It cites `writing.md` for the principles both share, and holds only what a prompt or a status line needs beyond them: what each answer does, one outcome on one line, a line that fits its frame.
What this gives up: a principle changed in `writing.md` reaches interface text only through that citation, so the two files are read together when one changes.

Every text uses one vocabulary, the first run included: "instance" for what an agent runs in, which the first run's intro explains (#2673).
The first run also calls the computer "this Mac" or "this computer", never "host", for a person who has met no isx term yet (#2528).
Only the walk through a first setup is the first run; `isx init --help`, its `--plan` and errors from shared code say "host", as every other text does (#2673).

A gate is worth having, since the rules alone did not hold for the docs either.
It reads generated transcripts of the main flows rather than string literals, because a message is assembled from several of them.
It checks only what is mechanical: line width, the first run's forbidden words, a step number shown once, and a negated noun outside a marked exception.
That gate is `TranscriptGate`, run by the transcript tests of the first run, of `isx init` outside it and of `isx account add`.
`HelpTextGateTest` runs its negation check, with the vocabulary, over every command's `--help` text, which is one annotation per option and so needs no transcript.
`McpToolTextGateTest` runs the same check over what `isx mcp` tells a model: its instructions, its prompts, and each tool's description with those of its arguments and results.
Its refusals are assembled at run time, so a reviewer reads them.
A negated noun it may not flag is one of a short list of labels, each meant, such as "None for now", so a new exception is one more phrase in that list, which a reviewer sees.
What this gives up: a flow without a transcript test is not read, and a term used before it is introduced is left to a reviewer, since a pattern cannot tell which terms a person has met.

## Interactive shell resize and status bar rendering

`IncusApi.execPty` reads terminal dimensions, enters raw mode and restores the prior terminal settings directly via POSIX `ioctl(TIOCGWINSZ)`, `tcgetattr` and `tcsetattr` over Java 25 FFM (`NativeTerminal`), in the native binary.
It runs `stty` on a JVM, and in the native binary when a call is unavailable.
So the native binary runs no `stty` when a shell opens, resizes or closes, and it reuses the exact foreign downcall descriptors `tamboui-panama-backend` already registers for native image.
Settings apply at once (`TCSANOW`), so what a person types while the shell opens or closes is kept.
What this gives up: isx keeps each platform's `termios` layout and flag values itself.
If tamboui's metadata stops listing one of these calls, the native binary goes back to `stty` without saying so, which the `isx shell` check of `test-host-distro.sh` catches in CI.
On a JVM, linking the calls takes longer than the `stty` runs when isx has already started a process, such as `infocmp` for a `TERM` that is not a stock one, and less time when `stty` would be the first (docs/dev/PERFORMANCE-NOTES.md "Terminal setup on a JVM").
A JVM install therefore keeps `stty`, which gives up the gain of the second case and leaves two paths to keep working.
The unit tests make the native calls on a JVM, on a pseudo-terminal of their own.
It also watches for terminal resizes with a `SIGWINCH` signal handler instead of polling.
If registering `SIGWINCH` is unsupported, it polls the size instead.
It checks the size once when the handler is in place, since a resize before then sent it no signal.
`execPty` also opens the control and data WebSockets concurrently, saving one handshake round trip on shell attach.

`ShellStatusBar` pre-encodes its repaint frame and invalidates that byte array only when its size, menu, hint, flash message or context changes.
Streaming shell output then writes the cached byte array directly, without per-chunk ANSI formatting.
On the input side, `EscapeSequenceParser` skips its escape scan when a chunk of keystrokes holds no ESC byte.
