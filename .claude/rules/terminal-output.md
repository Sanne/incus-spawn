---
paths:
  - "common/src/main/java/dev/incusspawn/**"
  - "cli/src/test/java/dev/incusspawn/TerminalTextGateTest.java"
  - "cli/src/test/java/dev/incusspawn/PrintedGateTest.java"
  - "cli/src/main/java/dev/incusspawn/command/VmCommand.java"
  - "cli/src/test/java/dev/incusspawn/ReportTableGateTest.java"
  - "cli/src/main/java/dev/incusspawn/command/BuildProgress.java"
  - "cli/src/main/java/dev/incusspawn/command/RepoCloner.java"
  - "cli/src/test/java/dev/incusspawn/RawOutputGateTest.java"
  - "cli/src/test/java/dev/incusspawn/StreamSwapGateTest.java"
  - "cli/src/test/java/dev/incusspawn/StepLabelGateTest.java"
---

# Terminal Output

All multi-step lifecycle commands use `BuildOutput` (`common/.../util/BuildOutput.java`) for terminal output formatting -- not just build/branch but also `vm` (start/stop/resize), `destroy`, `update-all`, `update-base`, `project`, and the shared `VmManager`.
`isx init` keeps its own frames (the setup banner, the numbered step boxes, the closing box), which `InitCommand` lays out and `BuildOutput.frame` draws as given (a kind of its own: not a result, nothing off a terminal); what it reports between them is steps, warnings and errors like any command's (#1703).
Its questions are shown by the `Prompts` that reads their answers (`show`, `ask`, and `say` for a line said only because one is asked), which the terminal's shows through `BuildOutput.prompt` at the step indent; `BaseCommand.askYesNo` asks a yes/no question that way.
A question with several choices goes through `Prompts.choose`, which spaces it with `BuildOutput.gap()`: one blank line before a block, none when a closing group or warning just printed one.
Every question in `cli/command` is asked through `Prompts` (`askYesNo` for yes or no), `isx update-base`'s choice and `isx run`'s wait included; the old `askConfirmation` overloads, which printed the question as the caller wrote it, are gone.
This centralizes ANSI constants and step patterns -- individual commands should not define their own.
This file says which call prints a text; how the text is worded is `.claude/rules/interface-text.md` (#2542).
`BuildOutput`'s printing methods delegate to the bound `Output` (#1703); the printing itself, with the indent depth and the live step, lives in `TerminalOutput`.
A change to how a line looks goes there; a new kind of message is a method on `Output`, with a default for outputs that are not terminals.
Key helpers: `section()` for a block of work at column 0 and `header()` (bold bullet) / `buildHeader()` / `branchHeader()` each return an `Output.Block` (try-with-resources; `block.success()` closes the block at the header's column), `group(title, detail)` (try-with-resources; `▸ Title  detail`, children one level deeper, a blank line on close -- used for Packages, Tools, Skills, Repositories) with `list()` for a wrapping comma-separated list, `step()` for complete lines, `ok()` for a `✓` result line, `stepStart()`/`stepDone()`/`stepDone(detail)`/`stepBreak()` for slow operations, `stepProgress(detail)` for the live phase (a `Supplier<String>`, read again on every frame, for a value that keeps changing), `stepNote()`/`stepWarn()` for detail one level under the step above, `note()`, `warn()` (both warnings end with a blank line, which a closing group does not repeat), `error()` (why a command failed: red `Error:` on stderr, no blank line), `warnBanner()`.

**Five kinds, and bare labels (#1791).**
Every line under a header is picked without judgement: work that was done is a live step (`stepStart`/`stepDone`, or `ok` when it was already complete), work that was skipped is a `note`, the command's own answer is a `step`, detail about the step above is `stepNote`/`stepWarn`, and `block.success()` closes the block.
`success` exists only on `Output.Block` (never as a free-standing `BuildOutput.success`), so a column-2 `  ✓ <bold msg>` close cannot be printed without opening a header or section first; a standalone single-line command with no steps uses `ok()`.
`stepFail(msg)` is `stepBreak()` and then `msg` as a `stepWarn` under the `✗`.
`BuildOutput.liveStep(label, work)` runs work that starts no step of its own as a live step: a ✓ when it returns true, a ✗ when it returns false or throws, and what the work prints meanwhile freezes the line and is shown below it.
A step's work starts no step of its own: a `stepStart` inside a live step freezes the outer line as `… label`, and its late end draws a ✗ when it failed and nothing otherwise (#3299); a re-derive does its work under the step its caller started.
`abandonStep` is the exception path: it ends the live step and every step it froze, each as a ✗ there; code that fails its own step and goes on, such as a `liveStep` whose work returned false, ends that step alone with `abandonOwnStep`.
A label is a bare phrase in source, with no `...` and no period: `TerminalOutput` prints `label... done.` on a plain terminal and the spinner and `✓ label` on an ANSI one.
`StepLabelGateTest` fails on a `step`, `stepStart`, `liveStep`, `ok`, `success`, `note` or `stepFail` call whose last string literal (a `liveStep`'s first argument's) ends in `...` or `…`, or in a period for `stepStart`, `liveStep`, `ok` and `success`.

**The seam (#1703).**
`BuildOutput` is the one way out: its static methods hand every message to the bound `Output`, a `TerminalOutput` unless the owner of the terminal bound another with `BuildOutput.bind`.
Only owners bind: the TUI binds `Output.diagnosticsTo(warningLog::add)` while it draws or reloads, and `Output.copying(terminal, drawing)` around every action it lends the terminal to.
Inside that, editing and creating a template bind the log alone, since the TUI draws over the terminal as soon as the editor closes: a template left valid reports nothing there, and only the findings a "Re-edit?" question is about are printed (`TemplatesCommand.OnValid`).
`PreTuiOutput` binds `Output.holding`, the first run of `isx init` binds `Output.detailsLogged` around its block of setup and its build (#2528: details to the client log, shown before a warning or a question that follows them), `isx mcp` binds `TerminalOutput.stderrOnly()` (`StdioGuard`), and the proxy binds `Output.logTo(ProxyLog::info, ProxyLog::trace, ProxyLog::warn)`: progress as info, notes (a request's debug line) on stderr alone, warnings as warnings.
A line of diagnostics gathered after a failure is `BuildOutput.failureDetail`, never a `note`: a note everywhere else, and under `detailsLogged` a line of the log that no warning replays (`BuildCommand.appendDiag`).
An output that is not a terminal drops progress and notes, and still receives every diagnostic: `error`, `warnAside`, `stepWarn` and `warnBanner` default to `warn`, and `stepFail` reports through `stepWarn`.
Bindings nest, and closing one out of order throws.
Shared code takes an `Output` from its caller (`InstanceLifecycle.startForUse(..., out)`, `ensureReady(..., out)`, `StaticIpAllocator.claim`): the CLI passes `BuildOutput.bound()`, the TUI its `drawing` log from code it runs while it draws, background threads included.
Code the TUI runs once it has released the terminal (the `pendingAction` switch, `ShellLaunch.shellInto`, a branch) reports through `BuildOutput`, and the copying binding keeps its warnings in the log (#1646); a failed step is not copied, since the status line reports it.
Code with no caller to take a sink from (a definition loader built several layers down, as `ToolProxyResolver` builds `ToolDefLoader`s) reports through `Warnings.warn()`: to the bound output, on stderr alone on a terminal (`Output.warnAside`, so a query's stdout holds only results), each distinct message once per destination.
A long-running process that re-reads definitions calls `Warnings.forgetReported()`, as the proxy does on each reload.
Work that re-reads what another command reports on, as the workshop resolves the proxy's tools, runs under `Warnings.withheld`, which drops only its own thread's warnings; binding a silent output instead would silence every thread.
Work on a thread of its own whose caller reports its warnings later, beside its own lines, runs under `Warnings.collected`, as the TUI's stamp revalidation does; a notice of a wait still under way goes through `Warnings.warnNow`, which `collected` does not hold.
Work whose caller cannot print while it runs, such as the host integrations and a branch's SSH entry beside a shell, runs under `Warnings.collectedWithWaits`, which holds those notices too.
`common/lifecycle`, `common/config`, `common/vm` and `common/proxy` report through the caller's output or `BuildOutput` alone (#1690): GUI and KVM passthrough return why they could not (`Unavailable`), and the branch warns of it once, the cause with its advice and what it does instead.
Before the TUI opens, bare `isx` holds `Warnings` for the TUI's log and waits for Enter if anything else was printed (`PreTuiOutput`, #1154), so a pre-TUI notice is a `Warnings.warn`.
The proxy daemon's own lines go through `ProxyLog`, its one gate: `stdout` for its help, version and start banner, the levels (`info`, `warn`, `error`, with advice lines) for what its lifecycle log keeps, and `trace` for a request's line, on stderr alone.

**Text the seam draws is `TerminalText` (#3163).**
A command's `stdout` and `stderr` are each a `Printed` (`ExecResult`, `GuestExec`, `Subprocess.Output`, `TailBuffer.text`, a delegated task's `Tasks.Status`), as are Incus's logs of an instance (`IncusClient.getLog`, `consoleLog`), which is scrubbed text once joined to a message, so quote it as it is, and take a part, such as its last line, from its `scrubbed()`.
Call `forParsing()` only to read a value or write the output back, never for a message, a log or an error, not even through a variable or a record of your own; `PrintedGateTest` holds the direct case (design/terminal.md "What a command printed is a type").
Cut a text to a length only after its scrub, since a URL cut inside its password is not recognized.
Where a text has to be cut first, make it a `Printed` that knows where: `Printed.endOf` when the start is dropped, `endsOf` when the middle is, `asLastLines` for a log's last lines, `unfinished` when the command was stopped, `join` to put two together.
They drop the line the cut fell in after the scrub, never before, so a guest script sends the end as it is with whether it was cut.
A scrub of your own takes `Printed.toScrub()`, never `forParsing()`, which still holds the part of a credential a cut left (`PrintedGateTest`).
A text whose end is dropped loses the word the cut fell in (`cut` in `runner-io.cjs`, `LineOutputStream`).
A new record or method that hands a command's output on for a message gives the `Printed` or its scrubbed text, not a raw `String`.
A message built at run time reaches `Output`/`BuildOutput` as a `TerminalText` (`common/util`): `literal` for isx's own constant wording, `line` for a value shown on one line, `lines` for a message that quotes another, such as an exception's, keeping its line feeds, `plain` for text a person may copy, keeping line feeds and tabs, `guest` for what a program printed, once scrubbed (`guestLines` and `lastOf` for its lines as a warning's details), `link` for a URL to click, `styled` for a constant colour and `boldRgb`/`boldIndexed` for one computed from numbers, and `format`/`concat`/`join` to join them (`%s` only; a number is `number(n)`).
In cli and common, held by `TerminalTextGateTest`, a `String` handed to the seam or to `Warnings.warn` must be a compile-time constant, a `Supplier<String>` (`stepProgress`) is refused, and a sink is never passed as a method reference (`out::step`).
Only `Output.java` and `BuildOutput.java` (`SEAM`) are exempt, whose `String` overloads take that constant wording.
An output implements the `TerminalText` methods alone and never overrides a `String` overload, which hands its text on as given (`TerminalText.given`, the seam's alone); `OutputBindingTest` holds every output in common and the recorder to it.
What a guest, or a host command isx ran, printed goes through `SecretRedactor.scrubGuest` whole, whose `ScrubbedText` is all `guest` and `guestLines` take; take its last lines or one line from that (`lastLines`, `filledLines`), never from the raw output before it.
Never hand such output to `line` or `lines` instead: they redact a credential they see whole (`SecretRedactor.scrubOwnText`), but not a key's last lines cut from their header.
`exact` and `toCopy` redact nothing: use them only for text a person approves by reading it, or copies whole, never for a message.
Text drawn or logged without `TerminalText`, as the TUI's messages are, goes through `scrubOwnText` where it is drawn or written.
`Output.stepProgress` takes a `Supplier<TerminalText>`, since a `Supplier<String>` twin would erase to the same method; `BuildOutput` adapts the `String` forms.
A helper's lines a warning shows as its details become `TerminalText.each(...)`; a lock's `Consumer<String>` warning becomes `degraded -> Warnings.warn(lines(degraded))`.
`literal`, `format`'s template, `styled`'s style and `join`'s separator must be constants, and a constant template's `%s` count must match its arguments.
An `InstanceName` goes into `format` and `concat` as it is, never through `line`.
Make one with `InstanceName.of` only where the name was checked or Incus has the instance: it throws on any other, so check a typed name first (`InstancePrep.named`, `InstanceName.isValid`).
A `NamespaceName`, a credential namespace a tool declares, follows the same two rules: check a typed one with `NamespaceName.isValid`.
Look either up in a map or set of strings with `value()`: `Map.get` and `contains` take any object, so the typed name compiles there and never matches.
A helper that words a message for several callers returns `TerminalText` (`InstanceLifecycle.secretNotGiven`), so its callers do not wrap it again.
`TerminalText.lines` is a static import that a class's own `lines` method shadows: call it qualified there.
A question or said line with a link or a colour is handed to `Prompts` and `askYesNo` as `TerminalText`, since their `String` forms go through `lines`, and an implementation of `Prompts` overrides the `TerminalText` `show` and `say` alone.
The rationale is design/terminal.md "Text the seam draws is typed".

**Clean off a terminal (#1037).**
Every escape `BuildOutput` writes goes through `styled()`/`ansi()`, which is `TerminalProgress.isAnsiTerminal()`: false without a console, for `TERM=dumb`, and under a non-empty `NO_COLOR`.
A report (a query command's `table` format, the accounts of `isx account`) is laid out with `Report` (`common/util`): `Report.table(firstHeader, moreHeaders...)` with headers for a listing, printed to `BuildOutput.results()`, and `Report.fields()` for a label-value block.
Never lay one out with a padded format string or hand-counted spaces, and never print a table without headers.
`ReportTableGateTest` enforces it; which commands use which, and every rule of the layout, are in design/terminal.md "Reports".
`warn`, `stepWarn`, `note` and `warnBanner` write to stderr; steps, headers, groups and `success` to stdout, so a piped action command's stdout holds what it did, not diagnostics.
A line that *is* the command's result (a dry-run's "Would delete ...", pool usage, the current base image, "already installed") is a `step()`, never a `note()`.
A query's answer (a status report, a table, `OutputFormat`'s records) is printed as given to `BuildOutput.results()`: the terminal's stdout, nothing while the TUI draws.
Printers take it as a `PrintStream`, and tests hand them a `RecordingOutput`'s `results()`, which records each line as a `RESULT`.
Styled text anywhere, a command included, goes through the public `BuildOutput.styled(style, text)` with its colour constants; only paths that draw on an ANSI terminal alone (the live step, `TerminalProgress` line formatters, the shell status bar) append them directly.
`TerminalLink.link()` asks the same gate (`BuildOutput.ansi()`) and prints the bare URL off a terminal.
aesh colours by rules of its own, so take its runner and its rendered help from `Aesh` (`cli/.../command`) alone, which asks the gate; a command that only groups others returns `printHelp()` (#3648).
`AnsiEscapeGateTest` fails any other class that asks aesh for either.
An AI answer never reaches the terminal raw (#1413): `TerminalLink.plainText` turns what `OutputFormat.isControl` names into spaces, line feeds and tabs apart.
`TerminalLink.parseSegments` and `linkify` pass the text around a link through it, and `isx ask` prints a chunk through it off a terminal.
An AI request's error goes through `OutputFormat.oneLine`: `AiHelpClient` passes a provider's text through it, and AI Help every error it shows.
A build step's label quotes definition text too (#1610): `RepoCloner.repoDisplayName`, `BuildProgress`'s step runners (`runWithSpinner`, `runDnf`, `runLiveStep`) and its shared renderer (`formatStepLine`, with the dim context) pass it through `oneLine`.
So step lines and output headers show a repository's URL or a COPR name as text.
Output captured from a guest command is someone else's text too (#1588).
`BuildOutput.guestText` is how such output is shown: complete control strings (OSC, DCS, APC and the like), control sequences and other escapes dropped, each line's last text a carriage return left, then `TerminalLink.plainText`.
Its one pattern ends a control string at the next escape or introducer, as a terminal does, so a guest's long line costs linear time, never a stall.
A control string runs to its terminator across lines and ignores the controls in it, as a terminal reads it (#1920).
A C0 control inside a control sequence or escape is acted on as outside one, and the sequence carries on.
CAN and SUB abort a control string, as they do a sequence, so a terminator after one ends nothing.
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
`AnsiEscapeGateTest` fails on any ESC literal (`\033`, `\33`, `\u001b`, `(char) 27` with 27 in any literal form, `Character.toString(27)`, `Character.toChars(27)`, whatever follows it) whose line lacks a `// raw ANSI: <why>` comment, apart from the gates, `TerminalProgress` and `ShellStatusBar`, named by repository path (#1082).
A regular expression that matches escapes carries the marker too (`// raw ANSI: matches escapes, writes none`), and only a `//` comment holds a marker, never a string, a text block or a block comment; a byte `0x1B` (`ShellStatusBar`, `EscapeSequenceParser`) is beyond the scan.
`RawOutputGateTest` fails on raw stream use or replacement (`System.setOut`/`setErr`), console or `printStackTrace()` use and on a print literal that starts with spaces, outside the gate classes (#1703): its `EXEMPT` map, each with why, and the build-time `graal/*Feature` classes.
`Thread.dumpStack()`, a logger API and reflection on `System.class` count as raw stream use.
Only the files `MAY_INHERIT_TERMINAL` names may hand a child process the terminal (`Subprocess.interactive`, a launch's `inheritStderr()`, `inheritIO()`, `Redirect.INHERIT`), and only those `MAY_OPEN_TERMINAL_DEVICE` names may name `/dev/tty`, `/dev/stdout`, `/dev/stderr`, `/dev/console`, `/dev/pts/`, `/dev/fd/0` to `2` or `/proc/self/fd/0` to `2`, in a string or a text block (`Presence`'s guest script stats `/dev/console`), each listed file only the one device it names; `/proc/thread-self/`, `/proc/<pid>/task/<tid>/` and `//` or `/./` separators count too.
Every source gate decodes Unicode escapes before it scans (`RawOutputGateTest.unicodeDecoded`), so an escaped identifier, ESC or comment end cannot hide a use.
An exemption whose file no longer writes fails too, and a static import of a stream fails in any file.
Progress or a diagnostic that needs an indent goes in a `group`, whose children sit one level deeper; a result is content and lays out its own fields (`ProxyCommand.Status.field`).
A line about a section is printed by the code that renders that section, never by code that plans it (#1935): tool resolution returns its auto-added dependencies (`ToolResolution.autoAdded`) and the Tools group puts each one's reason on its line.
Such a line is written through the `Output.Group` the section's code holds (`group.step`, `group.stepStart`, `group.note`), which writes to the output that opened it.
The build opens each tool's step from data (`ToolResolution.line`), so a tool setup never labels its own step.
A setup reports what it is doing through the Tools group the build hands `install` and `reconfigure` (`tools.stepProgress`), and outside a build through `ToolSetup.outsideBuild(container)`, never a static `BuildOutput` call.
A helper a setup shares with other commands, such as npm's registry retries (`NpmGlobalInstall`), reports through its container's output (`c.out()`), which is the bound output in a build.
`SectionOutputGateTest` holds this on the build path: a tool setup makes no static line-level call, planning code (`BuildTools`, `BuildDownloads`, the definition loaders) uses no `BuildOutput` at all, and each file in `BUILD_PATH`, the build's and the commands the gate covers next (branch, start, update-all), makes no more than its count.
A count only goes down: move a line onto its group's handle and lower the count in the same change (design/terminal.md "A build's lines belong to their sections").
`BuildTranscriptsTest` records a whole build against `FakeIncusDaemon`, and a new line directly under the build fails it until its expected list names that line.
A line that names definitions says what each one is: "Installing the sshd tool, which the herdr and orca tools require".
A tool's version is shown only on its line under Verifying, from its verify command (`ToolVerifier`); a setup never prints one, and a step label never carries one.
Every built-in tool that puts something in the image declares a verify command, or `ToolVerifyDeclaredTest.NO_CHECK` says why not.
Code that hands the terminal over or draws on it whole (an interactive guest command's inherited output, an interactive shell's raw bytes and its status bar, `TerminalProgress`, `isx git-remote-helper`'s and `isx ssh-proxy`'s protocol streams) takes the process's streams and console from the gate `TerminalStreams` (`common/util`), so a stray print in the same file is still caught.
A window title is no such thing.
`InteractiveShell` saves, sets and restores it through `BuildOutput.pushWindowTitle` and `popWindowTitle`, and the TUI through `BuildOutput.terminal()`, since the output bound while it draws writes no title.
The reconnect notice is one `warn` per lost connection, each retry after it a `note`, and a session that stayed up past the longest wait (10 s) and dropped counts its retries afresh, while one that drops at once is a retry.
`TerminalStreams.terminal()` also holds the one copy of the JDK 22 to 24 check that stdin and stdout are a terminal, which `Prompts.terminal()` calls, and `BuildInterrupt.atTerminal()` through it.
Only the files `RawOutputGateTest.MAY_USE_TERMINAL_STREAMS` names may call it, a method reference included, and an entry that no longer calls it fails.
Tests assert on `RecordingOutput`'s typed events (common test-jar) instead of swapping streams: bind it (`BuildOutput.bind`, `RecordingOutput.during`) or hand it to code that takes an `Output`.
`StreamSwapGateTest` allows a swap only in the test classes its `MAY_SWAP` map lists, where the streams themselves are what they test (`BuildOutputTest`, `OutputBindingTest`, the pre-TUI hold, the proxy's `ProxyLog` lines).
Escapes follow stdout: `System.console()` never looks at stderr, so `2>log` alone keeps colour (documented, not fixable without native code).
A warning's closing blank line goes to stdout, so stdout's flow keeps its layout when stderr is redirected.
A styled string is never a `static final` (it would be decided when the native image is built): `InitCommand`'s borders are methods for that reason.

**Live steps.**
On an ANSI terminal `stepStart` animates a spinner (plus the `stepProgress` detail) until `stepDone`, which rewrites it as `✓ label` (elapsed time appended past 2s); `stepBreak` gives `✗ label`.
Without a terminal the same calls print `label... done.` (`done in 41s.` past 2s).
A step must cover *all* of its work -- e.g. `ToolVerifier` gives each `verify` its own step and reports it only after the command returns, since a slow verify after "done" looks like a hang.
While a step is live, `System.out`/`System.err` are wrapped so any other write first freezes the line (`… label`) and stops the spinner; `BaseCommand` calls `abandonStep()` after every command so an exception cannot leave the wrap installed.
Anything that hands the terminal to a child directly (inherited IO, a `sudo` that may prompt on the tty) must call `BuildOutput.releaseTerminal()` first -- the wrap cannot see that output.
A frozen line stays on the screen, so a `sudo` whose output isx captures freezes it only when sudo asks: `SudoPrompt.run` runs the command under `sudo -n` first, and again with the line frozen only when sudo says a password is required (#2595).
Host commands run inside a step should capture output rather than inherit it.
`TerminalProgress`-based blocks (repo clones, host repo refresh: N live lines at once) render at `BuildOutput.indent()` and finish with the same `✓`/`✗` glyphs (`BuildOutput.CHECK`/`CROSS`).
Off an ANSI terminal `RepoCloner`'s parallel block reports each repository as it ends, from its state (`TerminalProgress.run` with `plainDone`): a step when ready, a warning when it failed.
On any terminal the start of a failed repository's command and the end of its log are one warning (#1703).
Headers live in command classes; shared helpers like `VmManager` emit only steps so they nest correctly under whichever header the caller prints.
A build that fails says why as an error, its diagnostics as notes as they are found (a later probe may hang), and where the failure report was saved, with the container promoted for inspection, as warnings, so the TUI's log keeps where to look (`BuildCommand.reportBuildFailure`, #1703).
See design/terminal.md "Terminal Output Visual Language" for the full spec.
