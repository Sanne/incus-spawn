---
paths:
  - "cli/src/main/java/dev/incusspawn/tui/**"
  - "cli/src/main/java/dev/incusspawn/command/TemplateDetails.java"
  - "cli/src/main/java/dev/incusspawn/command/TemplateChanges.java"
  - "cli/src/test/java/dev/incusspawn/tui/**"
  - "common/src/main/java/dev/incusspawn/util/UiThread.java"
  - "common/src/main/java/dev/incusspawn/incus/BtrfsUsage.java"
  - "common/src/main/java/dev/incusspawn/incus/BtrfsSysfs.java"
---

# TUI

**Never call a blocking seam from a key handler or `render`** (#3359, design/terminal.md "Nothing on the UI thread blocks"): an Incus request, a host or guest process, or a read of `config.yaml` goes off the UI thread, through `openWhenRead` or `actWhenRead`, a background task or the reload runners, and its result comes back through `onUiThread` followed by `landed()`, or it waits for the next tick.
A key that acts once a read answers passes the rest of its work as the `act` of `actWhenRead`, `whenPresent`, `whenShellReady` or `whenProxyServes`, never as code after the call.
The TUI tests fail when the UI thread reaches one, even when the handler caught the failure, so a read in place shows up as a failing test, never as a freeze a person finds.
`UiThreadGateTest` fails too when the code of a key, a tick or a frame leads to one, pressed by a test or not (#3657).
A new helper that runs a task off the UI thread is added to its `OFF`, with only the parameters that are such tasks.
A new way to post work back to the UI thread, other than `onUiThread`, is added to its `POSTING`.
A call that must stay says why with `UiThread.allowBlocking("why", ...)`.
A new executor a test swaps for one that runs in place wraps its task in `UiThread.leaving`, and a new seam that blocks checks `UiThread.check` once, where every caller passes through it.

**Background work that runs one at a time keeps its flag in an `InFlight`** (#3663), never in a boolean of its own, so an `Error` cannot leave the flag set until a restart.
Work that hands its result back once, to a dialog or a set of busy names, catches `Error` beside `RuntimeException` and hands that back too (design/terminal.md "Background work always settles").

**No `System.out`/`System.err` while the TUI renders** (see CLAUDE.md): anything a TUI action calls reports through a sink the TUI routes to its warning log.
Code running after the runner has closed (the `pendingAction` switch, e.g. `ShellLaunch.shellInto`) prints through `BuildOutput`, which the TUI binds to a copying terminal there; the shell's auth-error title goes through `BuildOutput.windowTitle` (#1703).

**The screen is cleared before the first frame and on Ctrl+L** (#1681, design/terminal.md "Terminals the TUI cannot assume").
tamboui does the first clear itself since 0.7.0, and `TuiScreenClearTest` checks it and Ctrl+L.
**Every runner config sets `keyboardProtocol(LEGACY)`** (`Tui.runnerConfig()`, and the tests' own builders): tamboui 0.7.0 pushes kitty flags 5 by default, over the flags 0 that `LegacyKeyboardBackend` pushes, and a `HeadlessBackend` cannot write the push at all.

**How the TUI looks and moves follows design/visual-language.md**: colour by role, what may be filled, the glyphs, the layout of a panel and a dialog, and motion.
Read it before adding a screen, a dialog or a column, and end with its "Adding to the TUI" questions.
A colour comes from a role of `TuiTheme`, never written in place, and a state glyph from `Glyphs`.
Only the row under the cursor, a dialog with its inputs and the brand chip are filled: no band, no shadow, no box around a table.
**No RGB colour is written unless the terminal proved it reads one** (#1681).
The theme is written in RGB and `TuiTheme.of` fits each colour to the terminal's `ColorDepth` (truecolor on proof or `ISX_COLORS`, else the 256-colour palette, else the sixteen ANSI colours).
`ColorFit` is the last step of every frame the runner draws and fits what a blend left, so `Tui.drawUntilQuit` is the one place a runner is made.
`TuiThemeTest` fails on an RGB colour below truecolor and on two surfaces that fit to the same palette entry.
**A table's column widths come from `ColumnFit`**, never from `Constraint.min` or `fill`: each column is as wide as its widest cell (`Tui.instanceNatural`, over every instance, not the search's), gives width up in its `give` order down to its `floor`, and a cut cell ends in `…` (`ColumnFit.clipped`).
An instance's name is never cut on the Instances tab (`give` 0): where the table does not fit, `ColumnFit.kept` leaves whole columns out in their `dropping` order, RUNTIME, IP, DISK, PARENT, OWNER, PURPOSE, then AGE.
An empty panel says whether a search emptied it (`MainScreen.searchHidesAll`).
Every table measures over every row, the search's or not: `Tui.templateNatural`, `instanceNatural`, and `measuredRows` for the Work tab's columns.
A column's `reserving` width counts in `kept`, and `widths` grants it from the content's width, so content arriving moves no column where the table has room.
A new column says its floor, its turn to be cut and whether it is the free text that takes spare room (`ColumnFitTest`).
**Every dialog has one shape**: content from the first row inside the frame, one blank row, the keys on the last row (`ModalRenderer.confirmModalHeight` adds four to the text's lines).
A dialog's label is `textDim` and never the accent, a list's current line is marked with `Glyphs.CURSOR`, a title names its subject in quotes, and text is wrapped, never cut at the frame.
A spinner in a dialog is `ModalRenderer.spinner()` in `statusWarning`, never a clock of its own.
**Motion is drawn by `Motion`, over a finished frame** (a spinner, a shimmer on the name being worked on, a tint on what changed).
The shimmer's band blends towards `statusWarning` and is undimmed on a dimmed row: grey to white did not show at 256 colours.
What a key asks for is whole in its first frame: a dialog's fade-in was tried and read as a slower TUI (Sanne), so nothing has an entrance.
After a key, motion may only mark where its consequence landed away from the cursor, with `Motion.settle`, which holds while keys keep coming and fades once (the Work preview's title and divider, `Tui.notePreviewed`).
`Motion.flash(key)` tints whatever area a frame registered under that key with `Motion.row`: a row, a tab (`Tui.tabKey`) or a part of the preview (`Tui.previewKey`).
Flash only what isx saw change: `Tui.workSays` never tints a row for its first read, and `Tui.previewSays` tints a part when its value arrives or changes while its instance stays selected.
The one flash of the cursor's own row is on the return from a lent terminal (`Tui.returnedTo`): the whole screen is new to the person then, and the tint says where the cursor came back to (design/terminal.md "Keeping a long-lived TUI current").
A value the clock or the spinner alone changes stays out of what is compared (`WorkPreview.Block.says`).
A frame calls `Motion.process` before its dialog and again after it, so no tint or shimmer of the main screen is drawn across a dialog.
It runs only between `Motion.start` and `stop`, which `drawUntilQuit` calls, so a test's rendering holds still.
It asks for frames (`Motion.FrameEvent`, 25 a second) only while something moves, so an idle TUI draws nothing; `ISX_MOTION=off` turns it off.
`scripts/tui-demo.sh` runs the real TUI over a `FakeIncusDaemon` listing (`TuiDemo`, test scope) with no Incus, to look at a change in a real terminal.

**Warnings go to the `WarningLog`, not the status line** (#872).
`runTuiSessions()` binds its own `drawing` output (`Output.diagnosticsTo(warningLog::add)`, #1703) around each `reloadData()` and the runner, so every warning goes to the log and progress nowhere.
Around every `pendingAction` it lends the terminal to (a build, a branch, a shell, a template edit) it binds `Output.copying(BuildOutput.terminal(), drawing)` instead, so those print their own warnings and keep them in the log.
The terminal prints a `Warnings` message the TUI has already logged, while the log, the same `drawing` destination, does not take it twice.
And TUI code passes its `drawing` output to shared code it runs while it draws (`InstanceLifecycle.restartForUse` and `changeAccounts` on background threads, the repairs before a shell through `InstancePrep.Notices`), and `warningLog::add` to the sinks not yet typed (the host-firewall advisory `FirewallDetector.warnIfNotRunning(banner)` that `isx shell` prints as a banner, #1458).
The log keeps every warning, from any thread, deduplicated (a repeat moves to the end with a new time) and capped at 100.
`render()` announces what arrived since the last frame on the status line, but only when the line is empty or holds an older announcement (`StatusLine.canAnnounce`).
An action's result such as "Failed to build" is never replaced, the warnings wait for the next key (`WarningLog.statusLine`: the latest, led by the count when several arrived, since a long line is cut off at the terminal width), the header shows "⚠ N warnings (w)" while any are unread, ahead of the running badge, and `w` opens `WarningsModal` (extracted and snapshot-tested like `HelpChatModal`): every warning, newest first, in full with its lines kept.
`c` clears the log and calls `Warnings.forgetReported(drawing)`, so any that are still true come back on the next reload.
`reloadData()` sends definition warnings through `Warnings.warn` rather than straight to the log, so the reloads on each TUI re-entry do not re-announce them; `r` calls `Warnings.forgetReported(drawing)` first, so an explicit reload does.
Warnings still unread when the TUI exits are printed to stderr once the terminal is released.
**Before the TUI opens** (#1154), bare `isx` runs inside a `PreTuiOutput` window (`IncusSpawn.launchTui()` opens it, `doExecute()` hands it over first thing, before the first reload, so a pause leaves no stale listing).
`Warnings` raised meanwhile (the macOS VM's stale-appliance notice, `VmManager.warnOfSkew`) are held by `Output.holding`, then go into the `WarningLog` through `Warnings.warn(drawing, ...)`, so the TUI does not announce them a second time; a `BuildOutput.warn` still prints under its step.
Anything printed to stdout/stderr still shows, and makes isx print the held warnings too and wait for Enter (`PreTuiOutput.waitForEnter`, asked through `Prompts.terminal()`, the same pause the TUI makes after an action that does not auto-return, only at a terminal, discarding an Enter typed while it got ready) before the TUI covers it.
`StreamWatch` notes those writes on the raw streams, so a write that bypasses the bound output counts too; it is the TUI's one gate class in `RawOutputGateTest`.
A notice meant for the TUI belongs on `Warnings`, so it costs no keypress.
`TuiLaunchHandOverTest` drives `IncusSpawn.launchTui(ready, tui)` with a `StandInTui` (test scope, overriding `runTuiLoop`/`waitForUser`, reading `warningMessages()`) and fails if either end of the window is unwired.
A failure escaping `open()` is reported as an `error`, and `Tui.run` returns false, so bare `isx` exits non-zero (#1785).

`Tui` is the TUI implementation using Tamboui widgets.
It lives in `dev.incusspawn.tui` with every class it is made of: `MainScreen`, `ListingLoader`, `ShellLaunch`, `InstanceActions`, the disk model and formatting, and one class per dialog.
Of these, only `Tui.run` (for `IncusSpawn`) and `InstanceDetailView.mcpDetailRows` (for `ListCommandOutputTest`) are public; the `command/` members the TUI calls (`InstanceListing`, `CleanCommand.scanPool`, `TemplatesCommand.editLoop` and the like) are public for it.
`MainScreen` draws the screen below the dialogs (header, both tables, legend, search bar, context line and key bar) from what `Tui` holds, and changes none of it.
`ShellLaunch` opens a shell from the TUI: the repairs an instance may owe first, the start, the shell with its auth-error title, and a branch made from the branch dialog before its shell.
`ListingLoader` loads what the TUI shows (`reloadData`, `mergeInstances`, the disk model and its accounting checks, the pool gauge, the proxy and appliance status) and writes the rows into `Tui`, which keeps the selection and the live refresh.
`isx list` is `ListCommand`, which prints the listing and never opens the TUI; both parse the Incus listing through `InstanceListing`.
Two panels (Templates + Instances) with modal dialogs for branching, renaming, and building.
**The main screen has tabs** (`Tui.View`, design/terminal.md "The main screen's tabs"): Overview stacks both panels as before tabs existed and is where the TUI opens, Templates and Instances each draw one panel at full height, Work draws the instance panel with the overview's columns, and Storage (`StorageView`, `StorageModel`, `StorageScanner`) draws the copy-on-write lineage tree, pool breakdown and host caches off the UI thread (`Tui.storageExecutor`).
The Overview is split in its middle (`Tui.templatePanelHeight`): a list that does not fit its half takes only rows the other list leaves empty, less one that stays under the lighter list, since a panel sized to its list looked lopsided (Sanne).
Left and Right (`h`, `l`) move between tabs and stop at either end; Tab and Shift+Tab move the focus to the other panel, which in a one-panel tab shows the other such tab.
Set the focus with `Tui.focus(Panel)` and the tab with `Tui.show(View)`, never the fields: the two keep the focused panel on screen.
The tab bar (`MainScreen.renderTabs`) is one row under the header, each tab a filled cell (the showing one bold on the selection's fill, the others on the raised surface, since unfilled labels did not show where one ends: Sanne), each one-panel tab with its row count.
A new tab is a `View` constant; one with rows of its own (such as `View.STORAGE`) names no panel, and adds its rendering to `Tui.render`, its keys to `handleBrowseEvent` and its count to `MainScreen.tabLabel`.
`TuiCharacterisationTest` snapshots each tab and pins the keys.
The runner's backend is `LegacyKeyboardBackend`, never a bare `PanamaBackend`: it keeps keys in their legacy encoding when a program left the kitty keyboard protocol or `modifyOtherKeys` on, so Esc and Ctrl+C still close a dialog (`KeyboardProtocol`, design/terminal.md "Keys are read in their legacy encoding").
An unknown key is never Shift+Tab (`ShiftTabBindings.isShiftTab` is Tab with Shift alone).

**Staying current (live refresh).**
The TUI is often left open for days, so it follows Incus rather than waiting for `r`.
`InstanceEventWatcher` (`tui/`) holds one `/1.0/events?type=lifecycle` subscription (`IncusClient.openLifecycleEvents()`) for the whole `runTuiLoop()` session, on a daemon thread.
Relevant instance actions (`RELEVANT_ACTIONS`: created/deleted/renamed/updated/started/stopped/...; deliberately *not* `instance-exec`, `-console`, `-file-*`, which shells and proxy probes emit constantly) set `liveRefreshRequested`; start-type actions also schedule follow-ups at +3s/+10s (`START_FOLLOW_UP_DELAYS_MS`) because the IPv4 arrives after the start event and nothing announces it.
A profile's update, rename or delete (`PROFILE_CHANGES`) does too, and like an event for the branch dialog's source it keeps the branch from taking the dialog's read (`Tui.branchSourceIfCurrent`, design/instances.md "Replacing a template that others copy from").
Every successful (re)connect fires a resync request -- events while unsubscribed are lost, and that includes the window before the first connect.
Reconnects back off from 2s, doubling; while `isConnected()` is false the TUI polls every `FALLBACK_POLL_MS` (60s) instead.
**The watcher gives up rather than keep knocking**.
After `MAX_CONSECUTIVE_FAILURES` (3) failures in a row -- a connect that fails, or a subscription that drops within `HEALTHY_SESSION_MS` (60s) -- it stops for the session (`hasGivenUp()`), the TUI says "Live updates unavailable" once and stays on 60s polling.
A session that lasted past 60s resets the budget, so a daemon restart gets ~14s of retries.
Each attempt is a new connection (a vsock stream through the macOS forwarder, where closed streams can linger until `socat -T` reaps them), so a reconnect loop must be bounded.
`tui-live-refresh: false` in `config.yaml` (`SpawnConfig.tuiLiveRefreshEnabled()`, null = on and never written back) turns all of it off: no subscription, no polling, no light refreshes for events; a vanished-target hit and a TUI task's own refresh still take the light path.
Ages still re-render (no Incus involved).

A request is served by a **light refresh**, not `reloadData()`.
`tickLiveRefresh()` (called from the `TickEvent` handler, debounced by `REFRESH_DEBOUNCE_MS`) starts `startLiveRefresh()`, which runs `collectEntries()` + `clearStalePendingOps()` + the pool-usage read on a virtual thread and parks a `LiveSnapshot`.
The next tick applies it on the UI thread via `applyLiveInstances()` -> `mergeInstances()` / `applyDiskModel(false)` / `publishRows()`, with `preservingSelection()` keeping both panels on the same names.
A rename made in the TUI is the one exception: the first listing holding the new name moves the cursor there (`renamedSinceListing`), never to a neighbour.
The light path never re-reads YAML and never probes btrfs (`applyDiskModel(false)` re-applies the last full reload's in-memory backfill, `backfilledReferenced`, instead of probing) -- those stay on `reloadData()` (`r` and TUI re-entry).
Refreshes a TUI task asks for (`needsRefresh`, `refreshAfterBackground()`) use the same off-thread light path even when `tui-live-refresh` is off, so `render()` never runs `reloadData()`.
An action that changes no definition on disk, such as the edit dialog's rename or purpose, asks for one the same way rather than calling `refreshData()`, which runs `reloadData()` on the UI thread.
Dispatching one also runs `ListingLoader.refreshHealth()`, the proxy and appliance checks a full reload runs; nothing else runs them between presses of `r`.
A full reload clears `liveRefreshRequested` and `needsRefresh` (it satisfies every earlier request; start follow-ups stay scheduled) and bumps `dataGeneration`; a snapshot from an older generation is dropped so it can't overwrite newer data.
Light-refresh failures never open the error modal: they show one status line (`liveRefreshErrorShown`) until a refresh succeeds.

Vanished targets are handled at two points.
After any reload, `closeDialogIfTargetVanished()` closes a dialog whose instance (`dialogTarget()`: delete confirm, rename, branch source, F3 details via `detailInstanceName`, F9 actions) is no longer in `liveInstanceNames`, saying "`<name>` no longer exists".
The detail/actions dialogs follow the table selection, so without this they would silently switch to another row.
And right before acting, `whenPresent(name, act)` checks (instance action keys via `isInstanceActionKey`, template branch/delete, the confirm/rename/branch/actions dialogs' Enter), and runs `act` only when the instance exists.
While `listIsCurrent()` -- subscribed, and no refresh requested, in flight, waiting to be applied or failed since the last listing -- it answers from `liveInstanceNames` with no Incus call, so a wedged daemon can't freeze the UI on a keypress.
Otherwise it does one `incus.exists()` off the UI thread, and `whenAllPresent()` checks several marked instances with one `incus.instanceNames()`.
`ShellLaunch.shellInto()` re-checks the status itself, covering an event still in transit.
A failed existence check lets the action proceed rather than blocking the UI.

**Purpose** (#2239): F6 and `p` on an instance open `EditDialog` (#2621) at its name or its purpose, and `p` in F3's details opens it at the purpose and returns there.
A purpose is one metadata write on a running or a stopped one (empty text unsets it), and none when unchanged; only a new name asks to stop a running instance (`CONFIRM_STOP_FOR_RENAME`), after both fields passed their checks, and Esc there writes neither.
F3's details always show a Purpose row, `-` when unset, so a person finds where it goes.
The branch dialog's Purpose field, right after the name, goes to the copy request as `Metadata.PURPOSE` in `extraConfig`.
The instance table's PURPOSE column (`MainScreen.PURPOSE_COLUMN_MIN_WIDTH`, 118, or `PURPOSE_ALONE_MIN_WIDTH`, 108, when OWNER is not shown) is drawn only when some instance has a purpose, a person's or its agent's, from the eighth cell of each row, `ListCommand.purposeCell`.
`Tui.buildRowData` always makes eight cells and `MainScreen` keeps those of the columns it draws.
Neither table has a STATUS column: the state glyph is before the name, in its state's colour (`Tui.stateGlyph`), and a dimmed word follows the name only for an operation under way or a status neither running nor stopped (`Tui.unusualState`).
NAME is measured with the word of a lasting state (`error`, `frozen`) and without an operation's (`Tui.nameCellWidth`), so an operation starting moves no column; NAME reserves spare room for the longest operation word after the widest name (`Tui.OPERATION_WORD`), which leaves no column out.

**The overview** (#2241): `o` on the instance table sets `Tui.overview`, the Work tab shows the same (`Tui.overviewShown()`), and `MainScreen.workColumns` draws NAME, IDLE, WORK and TOKENS at every width, the cells made by `WorkTable` and `OverviewCommand`'s cell methods from the parked `Tui.overviewLog` and `Tui.overviewReading`.
NAME is cut in its middle in the Work table alone (`WorkTable.middleCut`, past `NAME_MOST`, 38 cells); IDLE counts from `Tui.overviewClock`, which tests fix.
Its NAME reserves spare room for `Tui.OPERATION_WORD` too, and the shimmer of an operation under way covers the name as its cell draws it on either tab (`MainScreen.drawnName`, `shimmerWidth`), never the word, IDLE or WORK.
A row with a purpose or a reference is two lines tall (`Row.height(2)`): the second line is drawn across the table after it renders (`MainScreen.renderSecondLines`, `WorkTable.secondLine`), since tamboui clips a cell's second line to its column.
The table's offset then counts lines: `rowTops` places marks, row motion and second lines from the offset the table used, a row the offset cuts drawn from the top as tamboui draws it, `alignedOffset` keeps the offset at a row's first line and the whole selected row on screen, and `Tui.instanceFirstRow` is the first row shown, for `viewportFirst`.
`ColumnFit.clipped` keeps a row's height.
The references are `WorkTable.references`, each whole (`fitReferences`, the rest counted), the first pull request of a repository as `owner/repo#n` and later ones as `#n`, each a hyperlink span to `PullRequest.url()` (#2292).
The divider beside the selected row is `Glyphs.LINK` on the row's fill (`MainScreen.linkSelectedRow`), the preview's title repeats the row's state glyph (`previewName`), and IDLE's colour is `WorkTable.age`.
A preview that does not all fit ends in `WorkPreview.cutLine`, and `J` and `K` move `Tui.previewScroll`, which another instance resets.
On the Work tab alone, `WorkPreview` draws the selected instance's preview beside the table from `WorkTable.SIDE_PREVIEW_MIN_WIDTH` (110) columns, the divider's `┴` drawn by `renderToolbar` from `MainScreen.previewDividerX`; narrower, `p` shows it under the table (`Tui.previewChoice`, `previewShown`), and there `p` never opens the purpose edit, which F6 does, and works while the instance is busy.
`Tui.previewDrawn` (the choice, and `previewFits`, which `MainScreen` sets from the panel's room) is the one test of whether the preview is drawn, for the hint and the merge.
`Tui.readOverview` reads the log (`eventLogReader`, an `EventLogReader.Incremental` kept for the session), the running guests (`GuestRead.readEach`, the rows on screen first, `viewportFirst`) and the config at once, then GitHub's `PullRequestStates` once the log is in (`overviewGitHub`, `overviewConfig` are the seams; `overviewSettled` keeps the merged pull requests), on `o`, on entering the Work tab and on `r` while the overview is shown, through `overviewExecutor` (a virtual thread; tests run it when they choose, `TuiOverviewTest`), never on a live refresh or in `render()`.
Only `r` reads everything (`OverviewRead.ASKED`): `o` and entering the Work tab (`SHOWN`) read a running guest only when `guestFresh` has no good read of its incarnation and start within `OVERVIEW_FRESH`, or the log's `Effort` for it differs from `effortAtRead`, which `baseline` takes only from lines older than the guest read's start, and GitHub only when its answer is that old or `pullsOf` changed (#3290).
While the overview is shown, `watchOverview` starts a `WATCH` read every `overviewWatchMs` once the last read ended (`overviewEnded`) and only while the view draws `Panel.INSTANCES`, since `overview` stays set on the Templates tab; it applies no age, and runs only with `tui-live-refresh` on.
So a merge waiting for the preview outlives later reads: `publishMerge` shows it while the reading it was made of is the one shown, and a read drops only the waiting merges of the guests it reads again and of instances no longer listed as that incarnation.
A failed read, of a guest or of a stopped row's kept reading, is retried by `SHOWN` and `ASKED`, never by `WATCH` (a not-good `GuestFresh`, an incomplete `KeptShown`), and so is a stopped row whose merge was not in the cache.
A `WATCH` read queues the merge of an instance the model was asked to merge less than `OVERVIEW_FRESH` before (`mergeAskedAt`, stamped when `mergePreviewed` asks) with a `notBefore` that long after, since a working agent's sessions miss the cache at every read; `mergePreviewed`, which every watch tick calls, takes it only once `due` (a conditional `remove`, never a remove and put back), and `mergingSessions` does not count it before; a `WATCH` read that reads its guest again keeps it, so a failed read does not lose it, and drops it once the guest answered unless that read queues the merge again.
The merge then being made is shown beside that read's reading (`mergeStandsIn`), until a cache hit or a newer queued merge replaces it.
Every overview failure is said through `warnOnce` with what failed, and `worked` when that part succeeds again; `r` clears them, since `WarningLog` announces a repeated message again.
A guest leaves `overviewPending` only once its merge is shown or queued, in the same `finishGuest` lock block, so a read that starts before then reads it again; `guestFresh` is written under the lock that publishes the guest.
Each arrival updates `overviewReading` through `publishOverview`, under `overviewLock` and the `overviewReads` generation, so a superseded read changes nothing (#2625).
A guest's merged summary comes from `SessionMerge.Merger.step` as it answers: a cached one at once, and a model call only for the instance whose merge is on screen, the preview's or the open F3 details' (`Tui.mergePreviewed`, from `notePreviewed` after every event and from the guest's answer), one at a time (`mergingNow`); a queued merge (`pendingMerges`) carries its read and its reading, a newer read of that guest drops it under `overviewLock` and a cache hit removes it, on `overviewMergeExecutor`; a call that ends after the cursor moved on still fills the cache, and the instance then previewed is asked next.
A refresh keeps the last read's values; a cell says `…` only while `overviewAwaits` (its guest is in `overviewPending` with nothing read for it), and the title counts `overviewPending` against `overviewReadingOf`.
Rows, marks and F8 are the table's own; the title says what the log covers (design/terminal.md "The overview of what each instance did").
F3's details add the newest session's ask and closing message from the parked reading (`InstanceDetailView.summaryRows`).
They also list the pull requests and pushed branches from the parked log (`InstanceDetailView.githubRows`, #2292); every `DetailRow` is wrapped under its value's start by `rowLines`, a row with a `url` a hyperlink, and `BLANK` separates the sections.

**Credential accounts** (`a` on an instance, in the list or its F3 details).
`AccountsModal`, extracted like `HelpChatModal` and snapshot-tested in `AccountsModalTest`, offers per namespace "default (<current default>)" then every usable account.
A pin to an account that is gone stays selectable as "(not configured)" so opening and applying unchanged never re-points anything.
`changes()` holds only the rows the user changed (null = follow the default).
`Tui` checks them on the event thread with `InstanceLifecycle.checkAccountChange` so a refusal (e.g. a Claude auth mode the build did not bake) is shown in the dialog while the user is still choosing, then applies them with `InstanceLifecycle.changeAccounts` in a background task, with sinks, not stdout -- the same path as `isx account set/unset`.
The F3 instance details are `InstanceDetailView` (`InstanceDetailViewTest`): it owns its scrolling and rendering, and hands F2, `a`, Enter and Esc back to `Tui`, which also resolves the accounts it shows.
The F3 instance details show the same resolution as `isx account show` (`AccountUsage`), re-read when a background change finishes (`detailAccountsStale`).
They read `config.yaml`, the instance's pins from Incus, the host integrations' records (`HostIntegration.registeredWith`), and for a coordinator the trusted definitions and `mcp.yaml`, off the UI thread (`readDetailFiles`): a file or Incus read on the keypress freezes the TUI while it waits.
The pins are never taken from the listing, which a refresh fetched before an account change ended can still hold.
They also say how an instance an `isx mcp` session made stands (`InstanceDetailView.mcpDetailRows`, from the `McpStanding` that `collectEntries` reads off the listing: held by whom, orphaned since when -- and, for one a sweep stopped as dormant (#1028), since when and that `dormant-grace-hours` in `mcp.yaml` comes next, as `list_instances` gives `dormant_since` only while it is stopped -- or kept; its purpose and the session's cwd) -- and only there: Sanne ruled out an instance-table column for it (#1053), since the table has no width to spare.
Tool setups come from the TUI's own `toolDefLoader` (`AccountSelection.namespaceSetups(config, loader)`), not a fresh loader.

The F5 build menu is `BuildMenu` (`BuildMenuTest`): it builds its options from the template definitions, rows and out-of-sync set `Tui` passes in, owns their keys and its rendering, and hands the chosen option back, so `Tui` leaves the build pending and quits the runner.
`Tui.markedTemplates` is the set Space marks on the templates table (#1131, `TuiTemplateMarksTest`); `BuildMenu` leads with options for it, and `Tui` clears it when one of those (`BuildMenuOption.marked`) is built.
Each option names the templates it rebuilds (`BuildMenuOption.rebuilds`, a chain from `BuildCommand.withParentsChain`/`withDescendantsChain`), and `Tui` refuses it while any of them, or for an option not about the marks the row under the cursor, has an operation under way; so with marks set F5 opens even on a busy row.
`Tui.markedInstances` is the same set for the instances table (#1482, `TuiInstanceMarksTest`).
With instance marks set, F8 opens `DeleteConfirm.ofSeveral` for them, and F7 / Shift+F7 open `MarkedStopConfirm` (`MarkedStopConfirmTest`) for the marked running ones; both are handled before the cursor row's busy check.
Both list every name they act on through `ModalRenderer.listMessage`: one per line while the dialog fits the screen, wrapped otherwise, never "and N more" (Sanne, #1482).
On y, `Tui` checks them again, since a refresh may have stopped or busied them while the dialog was open, and stops or restarts those still running.
Any listed instance it no longer acts on is named, with their count, in the warning log, and announced at once, holding the line (`StatusLine.hold`, #1497).
A held notice keeps the status line until the next key: status messages that arrive meanwhile (a stop failing before the next frame) wait and show after that key, and new warnings wait to be announced.
A failure and text to copy by hand hold the line too, as design/terminal.md says.
A new message picks its `StatusLine` method by kind: `answer` for what a key did or refused, `fail` for what the person asked for and did not get, `hold` for news with no key of its own, `show` for what ended in the background, `offer` for what the screen says elsewhere too.
A background thread posts a failure with `setFailureMessage`, never `setStatusMessage`.
With a try's progress line and with its outcome it passes how the messages begin that these make untrue, its own progress and an earlier try's failure in each wording it can have (`Tui.destroyFailures`), so that no later key shows them.
Such a failure names its instance and change, or one instance's outcome would remove another's failure unseen.
`ModalRenderer.confirmLines` widens any confirm dialog for a word too long or text too tall for it; text that still does not fit keeps the buttons and says how many lines are hidden.
F8 on marked templates (`confirmDestroyMarkedTemplates`) destroys the built ones.
`Tui.derivedFirst` orders either batch so a row goes after anything derived from it, by the parents the rows record.
A batch is refused while any marked row is busy, and launching one clears its table's marks; Esc clears both sets.
With instance marks set, the key bar enables F7 only while a marked instance is running (`Tui.anyMarkedInstanceRunning`), since then F7 ignores the cursor row.
A mark must not move anything (Sanne, #1482).
`MainScreen.renderMarks` draws `Glyphs.MARKED` (`◆`, apart from the running `●` beside it) after the table renders, into the second cell of the cursor gutter (`▸ `), which `HighlightSpacing.ALWAYS` reserves on every row.
`TuiInstanceMarksTest.markingMovesNothingElseOnTheScreen` pins it.
The key bar has no room left at 80 columns, so `Space Mark` is hinted at the end of both tables' context lines.
The count of marks comes after it, so a mark only adds to the end of the line.
The workshop dialog is `WorkshopModal` (`WorkshopModalTest`, #3340, design/templates.md "The workshop in the TUI"): it reads and writes the staging store only through `WorkshopDesk`, on `Tui.workshopWorker`, and a save writes only the session it showed.
`WorkshopDesk` shows what `isx workshop review` shows by calling `WorkshopReview`'s own methods; a change to what the review shows goes there, never into a copy in the TUI.
The question that ends a workshop destroys an instance on Enter, so it takes no key before it was drawn (`WorkshopModal.endDrawn`), and `Tui.endWorkshop` checks the session's stamp first.
The header's workshop badge comes from `Tui.pollWorkshop`, which never reads the store on the UI thread (`TuiWorkshopTest`).
The F1 dialog (versions and keyboard shortcuts) is `AboutModal` (`AboutModalTest`): what it says about the build and the host comes through its `Source`, and it hands Esc and `?` (AI Help) back to `Tui`.
**A digit is its F-key, and Alt+digit Shift with it** (#1824, design/terminal.md "Keyboards without F-keys"): `DigitKeys.asFunctionKey` translates once in `Tui.handleEvent`, after the search bar and before the mode dispatch, so a handler checks only `KeyCode.F<n>`.
A mode that reads digits itself (a text field, the build menu's numbered options) is `Mode(true)`; a new mode must choose.
The key bar draws each F-key's digit bold, the context line does not repeat the rule (it was noise), and `AboutModal` lists both forms of every key (`AboutModalTest`).
The F9 actions dialog is `ActionsMenu` (`ActionsMenuTest`): it owns the list, the selection and its rendering, and hands Enter back, so `Tui` checks the instance still exists and runs the selected action through `dispatchAction`.
`n` on an instance row leaves `SHELL_NEW_SESSION` pending: `ShellLaunch` opens the login shell in `ShellSession.NEW`, a zmx or tmux session the guest names by the first free number from 2, so it is independent of every other terminal (#2059); on a template row `n` is still a new child template.
Shift+F2 (in the table and in F3 details) joins a delegated task's conversation as `isx shell --task` does (`TaskJoin`, #1509).
`Tui.joinTask` reads the tasks on the keypress, never while rendering, and only for a running instance with the `isx mcp` stamp; the context line hints `⇧F2 Join task` for such an instance alone.
One task leaves `SHELL_WITH_COMMAND` pending with `pendingCommandOnly`, so the command runs outside the instance's tmux or zmx session; several open `TaskPicker`; anything else is a status line.
The branch dialog is `BranchModal` (`BranchModalTest`): it owns its fields, their keys and its rendering, and hands Enter back, so `Tui` runs the proxy, credential and still-exists checks and creates the branch from `BranchModal.request` once the terminal is released.
Its MCP control box (#1811) is `isx branch --mcp-client`: ticked from `BranchFlow.Defaults.mcpClient` (the template's `coordinator:`, #1812) and always sent as shown, never left to `BranchFlow`'s default (a grant is what the person saw), its row saying "off: project-local definition" when `Defaults.mcpClientNote` is set (`create` gives that note only for a null choice), unticked and skipped by Tab while the network is Airgapped (`BranchFlow.mcpClientUnreachable`) and given back what it held when the network leaves Airgapped, and `ShellLaunch` runs `McpClientGrant.check` after the branch when it is granted.
The edit dialog is `EditDialog` (`EditDialogTest`): it owns the name and purpose inputs, their keys and its rendering, and hands Enter back, so `Tui` keeps `renameSourceName` and the dialog through the stop-first confirm and runs the checks, the purpose write and the rename (`applyEdit`).
The new-template dialog is `NewTemplateModal` (`NewTemplateModalTest`): it owns the name, parent and location fields, their keys and its rendering, while `Tui` lists the locations (from `SpawnConfig`), checks the name and parent on Enter, and creates the template from `NewTemplateModal.parent` and `locationDir` once the terminal is released.
The delete confirmation is `DeleteConfirm` (`DeleteConfirmTest`): it holds the target (one name, `--all` / `--all-instances`, or the marked names from `ofSeveral`) and the note `Tui.cowDeleteNote` worked out when it opened, its keys and its rendering, while `Tui` runs the destroy; every target of several goes through `Tui.destroyBatch`.
**Branch dialog accounts** (`BranchAccountChoices`, snapshot-tested in `BranchAccountChoicesTest`): account rows follow the inbox field (`accountFieldBase()`), one per credential the template's tools use with more than one account.
Each row is a dropdown the class draws itself (Tamboui has none): entry 0 is *inherit* (`BranchFlow.inheritedAccounts`, what `isx branch` without `--account` does), the rest explicit pins -- the inherited account included, since pinning the default is not following it.
Space opens, ←→ cycles, Enter confirms the branch; while open it takes every key.
`overrides()` feeds `BranchFlow.Request.accountOverrides`.
Tool lookups use `toolDefLoader.allToolSetups()`, not `find()`, which knows only YAML tools.
The dialog's height counts its hint line (it used to be 11, which gave the hints zero height).

**F3 template details** (`TemplateDetailView`, extracted like `HelpChatModal` and snapshot-tested in `TemplateDetailViewTest`) open full screen, not as a dialog.
The compact view shows the template's *effective* settings (type, GUI, workdir, shell command, default action, build state, base image, then packages/tools/repos/host resources and -- only when set -- accounts, env, skills, package repos, removed packages, masked services, agent notes).
The tree view shows each setting on the layer that declares it.
`TemplateDetails.resolve()` does the chain resolution and must call the build's own resolvers (`ImageDef.resolveType`/`resolveAccounts`, `BuildCommand.resolveEffectiveWorkdir`/`resolveEffectiveDefaultAction`, `ImageDef.resolveImageUrl`) rather than re-derive them, or the view drifts from what a build produces.
The type a template was *built* as comes from its `instance-mode` stamp (`TemplateInfo.instanceMode`); when it differs from the definition the view says a rebuild is needed.
Under `Source:` it names the definition this one overrides from an earlier search layer (`LayeredDefinitions.overriddenSource()`, from the load the TUI already does) and, when the build stamped another file (`BuildSource.sourceOf()` on the `build-source` stamp the listing already carries, re-parsed only when the stamp changes), "built from <path>" (`TemplateDetailView.sourceLabel` says the `built-in` placeholder in words).
The list's △ context line names that file by its file name only, so the warnings after it stay on the bar (#1099, `TuiBuiltFromTest`).
Behind its △ row the view lists the packages, tools (with parameters) and repos as built versus now, and `isx build <name>`; under Tools it names each tool a parent provided at build time that the chain no longer does (`TemplateChanges`, from the same stamp, parsed whole only when the view asks, #1201).
The list's context line carries neither: there is no room on the bar for them.
A directory scanned twice (a search path naming the user directory, or reaching one through a symlink) records no override of a file by itself.
The later layer's path and definition are recorded as for any layer, since project-local confinement is read from them (`ToolDefLoader.projectLocalToolNames()` from the path, images from the definition's `projectRoot`), and the override the earlier spelling recorded is carried over to the later one so `Overrides:` survives (`LayeredDefinitionsTest`, `ToolDefLoaderTest#aProjectToolAlsoReachedThroughASymlinkedSearchPathStaysProjectLocal`).
A new `ImageDef` field belongs in both views.
Env values that look secret (`SecretRedactor`) are masked.

**Ages** (`Metadata.ageDescription`) are elapsed-time wording -- "just now", "12 min ago", "3h ago", then days/weeks/months -- computed on whole calendar minutes (both stamps truncated), so they change exactly when `Metadata.ageRefreshKey` does.
`rebuildRowData()` records the key in `rowsAgeKey`, and `tickLiveRefresh()` rebuilds the rows when the minute moves on; no Incus call is involved.
Legacy date-only stamps use calendar days ("today", "yesterday").

**Disk-space metrics**: An always-present **header row** (`MainScreen.renderHeader`, not a filled band) sits above the panels.
A bold accent "brand chip" (` isx ` on the accent, plus the faint version) anchors app identity on the left, and a compact **storage gauge** is right-aligned on the same row when pool usage is available (fed by `IncusClient.getPoolUsageBytes(findUsablePool())`, cached in `poolUsage`, refreshed by each `reloadData()` and each light live refresh -- never per frame).
The gauge is a line, heavy as far as the pool is used and light beyond.
Its colour is green, amber at `PoolUsage.isLow()` and red at `PoolUsage.isCritical()`, the one rule build diagnostics and doctor share (a percentage and a free-space floor, design/storage.md); at critical it also raises a one-shot status warning.
The gauge bar grows with the terminal (`HEADER_BAR_MIN`..`HEADER_BAR_MAX`, ~width/5).
Between the two, a quiet **"N running" badge** (`runningSummary`, split by kind -- e.g. `* 2 containers, 1 VM running`, counted across `allEntries` by `runningCounts`) fills the gap; it is lower priority than the gauge and is shown only when it fits the leftover space, so it never evicts the gauge.
On narrow terminals the badge drops first, then the gauge (then its bar), so the brand always survives; the gauge is simply omitted on `dir` pools that report no usage.
Both panels carry a **DISK** column showing per-instance/per-template used bytes.

Per-row disk weight has two models.
The Incus API only ever exposes each btrfs subvolume's *exclusive* bytes (`state.disk.<dev>.usage` in the existing `recursion=2` listing, summed by `sumDiskUsage`), and exclusive collapses to ~0 for any subvolume that has a CoW descendant.
So it can't show a template's real weight.
The accurate figure is btrfs *referenced* (rfer) bytes (a subvolume's full logical size including blocks shared with ancestors), which Incus does not expose.
So `BuildCommand.probeReferencedSize()` measures rfer once at build time (templates are immutable and rfer is stable) via `BtrfsUsage.probe()` and `stampReferencedSize()` records it as `user.incus-spawn.disk-referenced` metadata (excluded from `contentFingerprint()`, so it never triggers a rebuild).
The TUI reads that metadata for free each reload and, when **every** built template carries the stamp on a btrfs pool (`canUseReferencedModel`), shows each template as a delta from its parent (`applyReferencedTemplateDeltas` -> `referencedDelta`): the root template's delta is its own rfer (the base-image weight), derived templates show only what their layer added (e.g. the GraalVM/Maven tools), and instances keep their exclusive usage -- for a branch with no descendants that already equals its delta from the template, and it's free from the API.
When any built template predates the stamp (cache-only, no backfill) or the pool isn't btrfs, it falls back to `foldBaseWeightIntoRootTemplate()`, which attributes the shared remainder -- `sharedBaseBytes(poolUsage.usedBytes, sum row usage)` -- to the single root template (skipped when the root is ambiguous).
Either way `baseTemplateName` tracks the template that owns the base weight, driving the `~` prefix and the delete-confirmation note (`cowDeleteNote`, warning the space is shared with everything derived from it).

Instances are mutable, so they are never stamped -- an instance row is always live exclusive usage, meaning "space reclaimed by deleting just this row".
This makes instance->instance branching (F4 on an instance) safe with no extra bookkeeping: nothing is cached, so deleting a branched-from instance needs no invalidation -- the surviving branch's exclusive usage grows to absorb the now-unshared blocks on the next reload.
In the pre-deletion state the source's exclusive reads ~0 (its blocks are shared with the descendant, floating in the gauge like any CoW-shared blocks).
`cowDeleteNote` warns about this via `hasDescendant(name, rowParentNames())`.
If anything was branched/derived from the target (detected from the `Metadata.PARENT` each row records), it flags that deletion frees little while descendants remain.
Delta-model parent lookup for *templates* climbs the definitional (YAML) chain via `nearestStampedAncestorRfer` so a deleted intermediate template doesn't corrupt the surviving rows' deltas.

`BtrfsUsage` (in `common`) reads rfer without an Incus API.
On **Linux** it runs `sudo -n btrfs qgroup show -re --raw [--sync]`/`subvolume list` against the pool mount (a scoped NOPASSWD sudoers rule is installed by `isx init`).
On **macOS** the pool lives in the appliance VM, so it asks the in-VM control agent's `btrfs-usage` verb (the agent runs as root and can read `/var/lib/incus/storage-pools`).
Both feed the same `BtrfsUsage.parse()` join (qgroup rfer join subvolume paths -> instance name), which is unit-tested without btrfs.
Any failure yields an empty map and the exclusive/fold fallback.
`diskCell` renders values as `~3.1G` (or `-` when unknown).

`probe(pool, sync)` has **two flavours**.
The plain read (`sync=false`, the default `probe(pool)`) reports committed accounting as-is -- cheap, for a future periodic-sampling cadence where a whole-filesystem commit per tick would be wasteful.
The `--sync` read (`sync=true`) forces a commit first, so rfer reflects still-uncommitted writes; it's the rare accuracy-critical read, currently only `BuildCommand.probeReferencedSize()` right after a build.
Keep the flag/option in step across the three layers or the read breaks: the Java command (`BtrfsUsage`), the `isx-agent` verb (`btrfs-usage <pool> [sync]`, allowlisted second token), and the sudoers rule (which lists **both** command forms).
`probeReferencedSize()` measures rfer against the *temp* build name **before** the rebuild's `deleteIfExists`/rename (and `stampReferencedSize()` records it after the rename).
Deleting a btrfs subvolume can mark qgroup accounting inconsistent, so a read taken after the delete (i.e. on every rebuild) returns stale/zero rfer.
A missing/zero rfer drops that template's stamp.
The delta model tolerates a missing stamp on a *derived* template (`canUseReferencedModel` gates only on every built **root** being stamped -- an unstamped derived row falls back to its own exclusive usage, `applyReferencedTemplateDeltas`), but an unstamped root sends the whole display to the shared-base fold (`foldBaseWeightIntoRootTemplate`).
To self-heal a missing stamp (pre-feature template, or a build that left it unstamped while the accounting was under repair) without a rebuild, `fillMissingReferencedSizes()` backfills it on reload with a single **live** probe -- but *only* when there's an actual gap (`unstampedBuiltTemplates`), never overwriting an existing stamp, so the "privileged read is rare, not per-refresh" posture holds for a healthy install.
A template's first backfill is also saved as its stamp (`ReferencedBackfill`, through `BuildCommand.stampReferencedSize`), under a build's conditions: the template held in place, the accounting re-read consistent just before and after the read (never the reload's cached `qgroupStatus`), and the sync flavour.
The hold is `TemplateLock.tryReading`, which never waits, since this runs on the UI thread: a template a swap holds is left out and keeps its gap for a later reload.
A gap that could not be filled, or whose stamp write failed, is read again only non-sync, in memory, and a name stamped this way is forgotten, so a rebuild in the same session is measured afresh.
`ReferencedBackfillTest` drives the decision through its `Pool` seam (probe, status, locks and stamp).

**Accounting trust and auto-repair.**
None of the above helps when btrfs itself has stopped counting.
The kernel flags a pool's qgroup accounting `inconsistent` (and freezes every counter at its last value) when quotas are enabled on an already-populated pool -- which is how Incus enables them, lazily on the first instance size limit -- or when a subvolume delete exceeds `drop_subtree_threshold` (3 on the appliance kernel; every template rebuild deletes one).
The frozen values are plausible non-zero numbers (typically the base image's rfer inherited at snapshot time), so they pass the `<= 0` stamp guard, get recorded, and the delta model subtracts identical stamps to exactly `~0B` per layer -- while the exclusive fallback and Incus's own `state.disk` usage read the same frozen qgroups, so there is no clean fallback.
Only the statfs-based gauge stays right.
Nothing clears the flag on its own.
`IncusClient.delete()` — the one method every subvolume deletion funnels through (branch/template removal, `isx clean`, a rebuild's `deleteIfExists`, ...) — calls `BtrfsUsage.repairIfInconsistentThrottled` right after the delete succeeds, since a delete is exactly the operation that can cause this.
That catches it at the moment of poisoning rather than waiting for the next reload.
The throttled variant collapses a burst of deletes (`isx clean`, destroying several branches) into one check on a 5s minimum spacing, and defers the caller's pool lookup behind the same gate.
N deletes must not mean N status reads, each an agent round trip on macOS.
`MAX_RESCAN_TRIGGERS` bounds *consecutive* failed repairs and resets once accounting reads consistent, so a long TUI session never runs out of self-healing budget.
The TUI also calls it every reload (`refreshAccountingStatus()`, cadence-limited to 30s normally / 2s while a repair is pending, to bound the macOS agent round trip).
It reads the kernel's flags from sysfs (`/sys/fs/btrfs/<fsid>/qgroups/{enabled,inconsistent,mode,drop_subtree_threshold}` -- world-readable, no sudo; `BtrfsSysfs` on Linux, the agent's `btrfs-status` verb on macOS, one shared `parseStatus`) and, when inconsistent, starts a background `btrfs quota rescan` (throttled: at most one trigger per 60s and five per process).
While `QgroupStatus.untrusted()` the delta model keeps using existing stamps (a stamp from consistent accounting stays valid -- templates are immutable), but nothing is *read live*: no backfill, no shared-base fold (`baseTemplateName` cleared), and a one-shot status hint says a repair is underway.
The reload that first sees the flag clear marks the stamps suspect, and `revalidateStampsIfNeeded()` starts one live probe off the UI thread, which re-stamps any template whose stamp differs and asks for a light refresh to show it.
`StampRevalidation` holds each template (`TemplateLock.tryReading`) from before the probe until its stamp is written, under the same conditions as the backfill's save; never stamp a template by name without that hold.
That's the only path that overwrites an existing stamp, and it also fires at most once per session on the poisoned-stamp heuristic `hasSuspiciousStamps` (a built derived template stamped with exactly its parent's value), which heals a pool that broke before the check existed.
A status that can't be read (old agent answering `error: unknown verb`, pre-6.1 kernel without the sysfs attributes, quota off) is `available=false`, never "trusted": the display simply behaves as it did before the check.
`BuildCommand.probeReferencedSize()` runs the same detect-and-repair before stamping and never waits for it: an inconsistent pool leaves the template unstamped, silently, for the backfill (a rescan walks the whole pool, and every rebuild's swap can flag it again).
`isx doctor` reports the state and offers the rescan as a remediation for when the automatic one couldn't run (e.g. a Linux sudoers rule from before `INIT_VERSION` 6 added `btrfs quota rescan`).
The `C` key reclaims space via a two-phase flow: `CleanCommand.scanPool(incus)` discovers reclaimable items (with a "Scanning the storage pool" progress overlay), then a `CLEAN_CONFIRM` modal always opens showing all four categories (failed builds, unused images, cached base images, DNF build cache).
Actionable categories are checkboxes with counts/sizes (failed builds and unused images pre-checked; cached base images and DNF cache unchecked, since removing them only costs the next build a re-download).
`CleanCommand.classifyImages` decides the split.
An image behind a template's `image_url`/`vm_image_url` alias (`BuildCommand.vmImageAlias` for the latter) is a cached base image, never "unused".
Empty categories are shown as disabled dim lines with a short reason (e.g. "none", "all match a template", "no cache volume").
Focus navigation skips disabled categories.
When nothing is reclaimable, the modal shows "Nothing to clean." with only an Esc/Close hint.
On macOS, a dim `isx vm resize` tip appears when the pool is low (`PoolUsage.isLow()`).
Space toggles, Enter executes the selected categories via `CleanCommand.cleanPool(incus, builds, images, baseImages, dnf)`, and the `CLEAN_RESULT` modal shows what was freed.
The clean runs off the UI thread, and `CLEANING` is the dialog meanwhile, which no key but Ctrl+C (quit) leaves: nothing that builds may start beside a clean (#3448, design/terminal.md "A cheap refresh path").
All three modals are `CleanModal` (`CleanModalTest`): it owns the checkboxes, their keys and the rendering, and hands Enter back, so `Tui` scans the pool to open it and runs the clean.

**Growing the appliance disk (`isx vm resize`, macOS)**: `VmManager.resizeDataDisk()` grows the sparse raw data-disk image (`Environment.vmDataImage()`, the guest's `/dev/vdc` btrfs volume mounted at `/var/lib/incus` that backs the `cow` pool) via `RandomAccessFile.setLength` -- grow-only, VM must be stopped.
The guest expands btrfs to fill the larger device on the next boot (appliance `rcS` runs `btrfs filesystem resize max /var/lib/incus`, mirroring the existing root-disk resize).
`VmCommand.Resize` orchestrates: validate size > current -> confirm -> stop -> grow image -> start -> wait for Incus -> verify the pool total actually grew (warning if the appliance predates the auto-resize `rcS` line).
The persistent data disk survives root-disk upgrades, so an isx upgrade that re-extracts the root disk picks up the new `rcS` without losing data.

## Rendering tests (snapshots)

To see what a TUI change looks like, render it headlessly rather than launching `isx` (which needs Incus and triggers `isx init` on a fresh box).
`TuiSnapshot` (test scope) renders into an in-memory buffer; `TuiSnapshot.assertMatches(name, buffer)` compares against `cli/src/test/resources/tui-snapshots/<name>.txt` and always writes the actual output to `cli/target/tui-snapshots/<name>.{txt,ansi}` -- read those files to review a layout.
Accept intended changes with `mvn test -pl cli -am -Dtest=<Test> -Dsurefire.failIfNoSpecifiedTests=false -Dtui.snapshots.update=true`, then check the golden diff.

`TuiCharacterisationTest` renders the whole TUI this way: it hands the TUI class its services and a `FakeIncusDaemon` listing (`startSession`) and drives keys through a real `TuiRunner` on a `HeadlessBackend`.
It snapshots the main screen (both panels, search open, no instances) at 80×24 and 120×40, since its panels and columns reflow with the size, and its storage gauge, legend and status line once; it also pins what each key leads to: the mode a dialog opens in, Esc closing it, and the action F2, Enter in the branch dialog, a build-menu choice and `q` leave pending.
Every rendering keeps at least one snapshot, and no duplicates beyond that (#1251).
One per dialog or screen state, and one per variant that renders differently (a VM's branch dialog and details, each delete target, the cleanup's result); a second size or context only where it shows something the first cannot, such as wrapping at 80 columns or the main screen's panels reflowing.
A state that renders the same as another gets an equality assertion instead of a golden: closing the search must render the screen it started from.
A dialog is snapshotted standalone by its own test; only a rendering that exists only over the main screen (the two inline confirms, stop-for-rename and build-for-branch) is snapshotted in context, by `TuiCharacterisationTest`.
Pin a snapshot's inputs rather than normalising its output: a VM's limits default from the host, so `BranchModal` takes them as `VmLimits` in its test, and the current version is `Tui.currentVersion()`, which the test overrides, since the header lays out around its width and templates are judged outdated against it.
`BackgroundTaskManager` runs task bodies on the `Executor` it is given, so a test can hold tasks and run them when it says (`TuiDeleteTargetTest`): an action's lambda must read the dialog state it needs into locals before it is submitted, since another dialog may have replaced that state by the time it runs (#1248).
A dialog is easier to test on its own once it has its own class.
`HelpChatModal` is the pattern: it owns its state, key handling (`handleKey` returns false to close) and `render(frame, screen)`, and takes its side effects (the `Asker`, an `Executor`, an on-answer callback) as constructor arguments so tests can answer synchronously.
When touching another modal, prefer extracting it the same way and adding a snapshot at 80×24, plus another size only where it shows something 80×24 cannot.
`ModalRenderer.renderScrollableContent` is the shared scroll-with-scrollbar helper.
Text the TUI wraps itself is measured in terminal cells, never `String.length()` (#1412): `ModalRenderer.wrapText` and the AI Help answer's `SegmentWrap` use TamboUI's `CharWidth`.
`SegmentWrap` breaks a word wider than the line between grapheme clusters, so an emoji is never split; `wrapText` breaks only at whitespace and leaves such a word whole, as a confirm dialog widens for one.

