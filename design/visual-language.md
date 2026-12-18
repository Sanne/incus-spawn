# The TUI's visual language

These are the rules every screen and dialog of the TUI follows, so that a new one looks like the rest without a decision of its own.
The terminal output of commands has its own rules, in [Terminal output and the TUI](terminal.md) "Terminal Output Visual Language".

## What the rules are for

A person reads the TUI to find one instance and act on it.
So the rows are the loudest thing on the screen, and everything around them is quieter than they are.
Three rules follow from that, and the sections below apply them.

- **Colour and weight are spent on what the person came for.**
  A running instance, the row under the cursor and a warning get them.
  A column header, a border, a hint and a disabled key do not.
- **Nothing is said by colour alone.**
  Every state has a glyph or a word, so the screen reads the same on a terminal with no colour.
- **The screen never waits for decoration.**
  A frame is complete before anything moves over it, and a key is handled at once.

## Colour

A colour is named by the role it plays, never by its hue, and the roles are the fields of `TuiTheme`.
Code asks the theme for a role and never writes a colour of its own.

| Role | Theme fields | Used for |
|---|---|---|
| Text | terminal default, `highlightFg` | A name, a value, what is read first |
| Quiet text | `textDim` | A secondary column, a description, a label of a hint |
| Faint text | `textFaint` | A column header, a disabled key, a placeholder, the version |
| Accent | `accent`, `modalAccent`, `barKeyFg` | The brand chip, the focused panel's title, the showing tab, a key to press |
| Second accent | `accentAlt` | The far end of the logo's gradient, and nothing else |
| Good | `statusRunning`, `statusSuccess` | Running, done, enough storage |
| Caution | `statusWarning` | An operation under way, a stale template, low storage |
| Bad | `statusFailure`, `modalWarn` | A failure, a destructive dialog, critical storage |
| Rule | `panelBorderUnfocused` | A panel's rule, a scrollbar track, the unused part of the gauge |
| Raised surface | `modalBg` | A dialog, a tab that is not showing |
| Input | `inputBg`, `inputInactiveBg` | A text field, focused or not |
| Selection | `highlightBg` | The row under the cursor, the showing tab |

**One accent.**
The accent means "this is where you are, or what you can press".
A second decorative colour would compete with the three state colours, which each mean something.

**State colours mean state.**
Green, amber and red are used only for good, caution and bad.
A decoration never takes one of them, so a green cell always says something is running or done.

**Primary text is the terminal's own.**
A name in a table is drawn in the terminal's default foreground, so it follows the person's colour scheme.
The theme sets a foreground only to make text quieter or to give it a meaning.

### Fills

A filled cell draws the eye more than any foreground colour does, so the TUI fills five things and no others.

- The row under the cursor.
- A dialog, and the inputs in it.
- The brand chip.
- Each tab, as wide as its label and one cell at each side.
- What isx just saw change, or where a key's consequence landed, for under a second (see "Motion").

The header, the tab bar, the context line and the key bar are not bands.
A tab is filled although the bar is not, because a row of unfilled labels did not show where one label ends and the next begins (`Templates 5   Instances 6`).
The showing tab has the selection's fill, which says "you are here" for a row as well, and the others the raised surface.
On sixteen colours only the showing tab is filled, and the gaps separate the others.
They were filled before this page, and the key bar, a full-width cyan strip, was the loudest thing on a screen whose subject is the rows.
What this gives up is the Midnight Commander look that some people read at once as "a key bar".
The bar keeps its place on the last row and its `F1` to `F10` order, which is what that habit relies on.

### Colour depth

The theme is written in RGB, and every colour is fitted to what the terminal is known to draw before it is written.
tamboui writes an RGB colour as a 24-bit escape whatever the terminal supports, and Termius drew every one of them in the same green (#1681).
`ColorDepth` has three levels.

- `TRUECOLOR`: the colour as written.
  It is used only when the terminal says it draws 24-bit colour, or when `ISX_COLORS=truecolor` says so.
- `INDEXED`: the nearest entry of the 256-colour palette, from its colour cube or its grey ramp.
  This is the fallback, and what an SSH session gets, since SSH does not pass `COLORTERM` on.
- `ANSI`: the sixteen ANSI colours, for a terminal that has no palette.
  No tint exists there, so a dialog is told from the screen by its frame alone, and nothing blends.

Two places fit colours, and both are needed.
`TuiTheme.of` fits every role when the theme is made, so a dialog rendered in a test holds the colours a terminal would get.
`ColorFit` is the last step of every frame the runner draws, and fits whatever a blend left in the buffer.
With it, no 24-bit escape reaches a terminal that has not proven it reads one, whatever a widget or an effect draws.

Surfaces are the terminal's own background moved a few percent towards white on a dark terminal, or towards black on a light one.
The terminal is asked for its background, and `TuiTheme.DARK_BACKGROUND` or `LIGHT_BACKGROUND` stands in when it does not answer.
The amounts are chosen so that two surfaces that sit on each other stay apart after fitting to 256 colours, which `TuiThemeTest` checks.

What the fallback gives up is smoothness.
A fade drawn in 256 colours moves through the grey ramp in visible steps, and the logo's gradient becomes two or three colours.
Nothing else differs between the depths.

## Text

Weight and case say what a piece of text is, in the same way everywhere.

- **Bold** is for the one thing a line is about: the row under the cursor, the name on the context line, a dialog's title, a key to press.
- **Upper case** is for a table's column headers only, drawn faint.
- **Italic and dimmed** together mark a row that is being deleted, and dimmed alone a row that is stopping or restarting.
- **Underline** marks a link that a click opens.

A key is written as it is pressed (`F7`, `Enter`, `Esc`, `Space`), in the accent and bold, and its label follows in quiet text.
An action that opens a dialog ends in `…`, and one that acts at once does not.

## Glyphs

A glyph has one meaning, and `Glyphs` holds them.
An instance's state is the glyph before its name, in its state's colour, and no table has a STATUS column.
A dimmed word follows the name only where the glyph does not say enough: an operation under way (`stopping`), or a status neither running nor stopped (`frozen`, `error`).
A marked row is `◆`, since the running instance's `●` sits right beside the gutter.
Where two meanings still share a glyph, the column tells them apart: `↑` is a rebuilt parent in BUILT and commits not pushed in WORK, and `✓` is work that ended well on the context line and a clean instance in WORK.

| Glyph | Meaning | Where |
|---|---|---|
| `●` | Running | Before an instance's name, the header's count |
| `○` | Stopped | Before an instance's name |
| `◐` | Between states, or an operation under way while motion is off | Before an instance's name |
| `⠋` and its frames | An operation under way | Before an instance's name, the context line, a progress dialog |
| `◆` | A marked row | The cursor gutter's second cell |
| `✓` `±` `↑` `≡` `?` `–` | Clean, changes not committed, commits not pushed, stashes alone, unknown, not read | The Work tab's WORK column |
| `⇡` | A pushed branch | The second line of a Work row |
| `·` | Between a row's purpose and its references | The second line of a Work row |
| `┃` | Where the selected row meets its preview | The Work tab's divider, beside the selected row |
| `▸` | The cursor, and a dialog's focused field | The cursor gutter's first cell |
| `✓` `✗` | Work that ended well, or failed | The context line, the status line |
| `⚠` | Something to look at | The header, and an account the first run saved unchecked in its recap |
| `!` `△` `↑` `◌` | A template that is outdated, changed, behind its parent, or without a definition | The BUILT column, with a legend under the table |
| `━` `─` | The used and the unused part of the storage gauge | The header |

The gauge is a heavy line as far as the pool is used and a light line beyond, so the weight says the level where there is no colour.

## Layout

The screen is read top to bottom: where am I, what is there, what is selected, what can I press.

```
 isx  1.2.3  ● 2 containers running                  Storage ━━━━━━━━───── 63%  63G/100G
 Overview   Templates 5   Instances 6   Work                             ←/→ Switch view
 Templates ─────────────────────────────────────────────────────────────────────────────
   NAME            BUILT          DISK    DESCRIPTION
 ▸ tpl-minimal     1 week ago     -       Minimal Fedora

 Instances ─────────────────────────────────────────────────────────────────────────────
     NAME              IP      PARENT        RUNTIME     AGE
   ● quarkus-42871           tpl-quarkus   container   1h ago
   ○ docs-site               tpl-minimal   container   2 days ago
 ───────────────────────────────────────────────────────────────────────────────────────
 tpl-minimal  Minimal Fedora  Space Mark
 F1 Info   F2 Shell   F3 Details   F4 Branch…   F5 Build…   F6 Edit…   F7 Stop   …
```

**A panel is a rule and a title, not a box.**
A box around each table spent two columns and a row on lines that say nothing, and two boxes stacked drew four horizontal lines between the tables' rows.
A panel has one rule across its top that carries its title, and the next panel's rule ends it.
The last panel is ended by a rule with no title, above the messages and the keys, so a warning under the list is not read as one of its rows.
A terminal shorter than 16 rows has no such rule and gives the row to the lists.
The table inside keeps the width it had in a box, through one cell of padding at each side, so the widths at which the OWNER and PURPOSE columns appear are unchanged.
The focused panel's title is bold and in the accent, and only the focused panel shows the cursor, so focus reads without colour.

**Two stacked panels split the height in its middle.**
A panel grows past its half only into rows the other panel's list leaves empty, less one, so the rule between them stays where it is while lists change ([Terminal output and the TUI](terminal.md) "The main screen's tabs").

**A dialog is a raised surface with a thin rounded frame.**
The screen behind it is dimmed, which already says the dialog is on top, so it has no shadow and no double line.
A destructive dialog's frame and message are in the bad colour.

**Every dialog has the same shape.**
Its content starts on the first row inside the frame, one blank row follows it, and its keys are on the last row.
Before, some dialogs opened with a blank row and some closed with one, so two dialogs of the same kind sat differently on the screen.
A dialog that scrolls has no blank row, since its content fills what the screen gives it.

```
╭ Edit 'dev-1' ──────────────────────────────────────╮
│ Name (renaming a running one asks to stop it):     │
│ dev-1                                              │
│ Purpose (empty removes it):                        │
│ review                                             │
│                                                    │
│  Enter Confirm   Tab Next field   Esc Cancel       │
╰────────────────────────────────────────────────────╯
```

- **The title** is in sentence case and names what the dialog acts on in quotes: `Edit 'dev-1'`, `Actions for 'dev-1'`, `Credential accounts of 'review-1'`.
- **A label** (`Status:`, `Parent:`) is in quiet text and its value in the dialog's text colour, so the value is what is read.
  The accent is not used for a label: it means a key to press or where the person is.
- **A state** in a dialog has the glyph it has in the table (`● Running`).
- **A list to choose from** marks the current line with `▸` in the accent, and a line picked by a key shows that key as a key (`▸ 1  Rebuild tpl-dev`).
- **Text that does not fit is wrapped**, never cut at the frame.
- **Work under way** has the spinner in the caution colour, in a dialog as before an instance's name.

**The key bar fits the terminal in one of three forms.**
From 100 columns each key stands apart from its label (`F1 Info`) and the bar is spread over the row.
From 89 columns the two are together (`F1Info`), told apart by colour and weight.
Narrower, each key gets an equal share and a label is cut, as it was before this page.
What a narrow terminal gives up is whole labels, since ten of them do not fit in 80 columns.

**A table's columns are as wide as what they hold.**
A column is as wide as its widest cell (`ColumnFit`), measured over every row and not only the rows a search leaves, so the columns hold still while a person types.
Before, spare width was shared evenly whatever the cells held, so a name was cut (`bench-nativ`) beside a column of blanks.

- **With room to spare,** each column stands up to three cells apart from the next, and the rest goes to the column of free text (DESCRIPTION, PURPOSE, DONE), or stays blank at the end.
- **An instance's name is never cut.**
  It is what a person acts on, and two cut names can read the same.
- **Without room, the free text is cut first, and then whole columns are left out** (`ColumnFit.kept`).
  The Instances table leaves out RUNTIME, IP, DISK and PARENT in that order, then OWNER, PURPOSE and AGE.
  A column left out says less than three columns cut to stubs, and the instance details still show it.
- **Only then is a column cut,** each down to its floor in a set order, the name last.
- **A cut cell ends in `…`,** so a cut value is never taken for a whole one.
  This holds in a table narrower than every floor too: the columns give the rest up from the right, and the table's own layout never narrows them unmarked.
- **IP keeps room for an address.**
  The room counts when columns are left out, so an instance that starts never costs the table a column.
  A table with room has the same widths before the address arrives and after.
  Where the content alone fills the table, the address takes its room from the gaps between columns, and they shift.

What this gives up is columns that line up between the two panels of the Overview, which they did not do before either.

**A Work row may take two lines.**
The second line is there only when the instance has a purpose or a pull request or branch to show, indented past the state glyph, the purpose dim and the references after a faint `·`.
It is part of the row: the selection fills both lines, a mark is drawn on the first, and the cursor moves one instance at a time.
A reference is never cut (Sanne on #2292): those that do not fit are counted as `+2`.
The Work table cuts a long name in its middle with `…`, since the end of an agent's instance name is what tells it from its siblings.

**The Work tab has a preview beside its table.**
From 110 columns the selected instance's preview stands right of the table, behind a faint `│` that meets the title rule at `┬` and the footer rule at `┴`, and the title rule names the instance in the accent.
The preview is quiet labels (`Purpose`, `Idle`, `Work`) at one indent and values wrapped under their start, as in a dialog, but it is not filled.
Narrower, `p` shows it under the table behind a rule that names the instance, and the context line says so (`p Preview`).

**The selected row and its preview are joined.**
A filled row at the left and a name on a rule at the top right did not read as one thing: nothing at the row's height pointed across.
Beside the selected row the divider is a heavy `┃` in the accent, on the row's own fill, so the row opens into its preview and the eye crosses there.
Heavy against light reads with no colour.
The title rule repeats the row's state glyph before the name, in the same colour, so the same mark stands at both ends.

**IDLE is graded by age.**
Within the hour it is in the text's own colour, within the day quiet, and older or never faint, so the table is scanned for what is live.

**A preview that does not all fit says so.**
Its last row counts the lines below and above what is shown and names the keys that move it (`12 more lines   J/K Scroll`).
Before, the lines that did not fit were dropped unmarked, so a closing message ended mid-thought.
Another instance's preview starts at its top.

```
 Work since Nov 24 ─────────────────────────────────────────────┬─ ● mcp-isx-agent-2458-companion-y27vl ──────
     NAME                                 IDLE   WORK   TOKENS  │ ● Running   from tpl-claude
   ◐ bench-native restarting               40m   ≡2          -  │
   ● isx-coordinator-1                      2h   ±1       1.3G  │ Idle     2 days since its last logged
       Sanne/isx-workflow#132 #135 Sanne/incus-spawn#2650       │          activity, last start 4 days ago
 ▸ ● mcp-isx-agent-2458-companion-y27vl     2d   ↑22     16.8M  ┃ Active   Nov 24
       ⇡ chatgpt-workspace-backfill                             ┃ Tokens   16.8M in 1 model call
   ● quarkus-42871                         30m   ±3↑1     4.2M  │ Work     22 unpushed
       Fix the dev-mode reload race · ⇡ fix-reload-race         │          incus-spawn: 22 unpushed
   ● review-pr-2301                         2h   ✓       48.1M  │ Pushed   ⇡ chatgpt-workspace-backfill
       Review of the proxy cache c… · Sanne/incus-spawn#2457 +3 │
```

**An empty panel says what to do next.**
With no instance, the panel shows the logo, "No instances yet" and the key that makes one, in its middle.
The logo is drawn in three other places, from the same rows (`Logo.ROWS`): the welcome of `isx init`'s first run, `isx --version`, where its three rows stand beside the three lines, and the top of `isx --help`, with the description beside its middle row.
In `--version` and `--help` it is drawn only for a person at a terminal (`Logo.beside`, on `BuildOutput.ansi()`): a pipe or a command substitution gets the lines as they always were, since output a script reads is a contract.
A script that wants the version asks for it as a record, `isx --version --format=plain|json` (`IncusSpawn.versionRecord`), which never holds the logo.
There it is outside the TUI, which asks the terminal for its background; a command that prints lines does not ask, since the answer arrives on the stream its prompts read.
So its gradient runs between two colours halfway between the dark theme's accents and the light theme's (`Logo.FROM`, `Logo.TO`), in 24-bit colour only on proof of it, in the 256-colour palette where `TERM` names it, and otherwise bold in the terminal's own cyan.
When a search is why the panel is empty, it says "No instance matches the search" and names the key that ends the search, since the pool is not empty.

## Motion

Motion says that something is happening or has just happened, and is never decoration over idle content.
`Motion` draws all of it, over a frame that is already complete.

| What moves | When | How long |
|---|---|---|
| A spinner before an instance's name, beside "Running:" and in a progress dialog | While an operation is under way | As long as it lasts |
| A band of the caution colour crossing the name of what is being worked on | The same | One pass every 1.8 s |
| A tint on a row, fading | The row's status changed, the row is new, a read changed what the Work table says of it, or the cursor came back to it from a shell, a branch or an action | 0.9 s |
| A tint on a part of the Work tab's preview, fading | Its value arrived, or a read changed it, while the instance stayed selected | 0.9 s |
| A tint on a tab, fading | Its count changed, other than by a search | 0.9 s |
| A spinner in the Work tab's title, before "reading" | While the event log or the guests are being read | As long as it lasts |
| A lighter tint on the preview's title and on the divider beside the selected row | The cursor landed on another instance | 0.4 s after the last key |

**The shimmer's band is in the caution colour.**
That colour already says "under way" in the spinner before the name, so the band adds no meaning of its own.
A band from grey to white was tried first, and at 256 colours it had four steps of the grey ramp to move through, which nobody saw.
A change of hue survives the fitting.
A row that is stopping or restarting is dimmed, and the band is not, or the terminal would dim the band with the row.

**What a key asks for is drawn whole in its first frame.**
A dialog, a tab, the screen itself and a preview's text have no entrance, fade or slide.
A dialog that faded in over 0.16 s was tried, and it read as a slower TUI rather than as an effect, which is the opposite of what isx is for.
The rule was first written as "nothing moves in answer to a key", which was wider than that finding, and F8 already broke its wording: the row it destroys shimmers.

**Motion after a key may mark where the key's consequence landed.**
It does so only where that is away from where the person is looking, and it is drawn over the finished frame.
On the Work tab the eye is on the list at the left when the cursor moves, and the preview changes at the right.
So the preview's title and the divider beside the selected row are tinted, lighter and for less long than what isx saw change, since the person caused it.
The preview's text is not tinted: it is what is read.
Each further key starts the fade again, so the tint holds still while the cursor keeps moving and fades once after the last key.
A tint started afresh on every row of a held arrow would flicker.
Opening the preview or the tab tints nothing.

**A first read is not news.**
A row is tinted when a read says something else than an earlier read did, never for the first one of a session.
A part of the preview is tinted when its value arrives too, since the person is waiting on it there, but not when the cursor brought another instance's preview.
Idle is never tinted: the clock alone changes it.

**Motion never delays anything.**
The frame under an effect is the finished one, and a key pressed while a row is tinted acts on it at once.

**An idle TUI draws nothing.**
The TUI is left open for days, so motion asks for frames only while something moves, 25 a second, and stops asking when it ends.
A spinner alone draws a frame only when its glyph changes, every `Motion.SPINNER_FRAME_MS`, since the frames between would draw the same screen.
Its frames are measured in docs/dev/PERFORMANCE-NOTES.md "The TUI at rest and with a spinner".
With nothing under way the TUI wakes as often as it did before this page.

**Motion can be turned off.**
`ISX_MOTION=off` leaves every glyph still: the spinner is `◐`, and nothing is tinted or shimmers.
A terminal with sixteen colours gets the spinner alone, since nothing blends there.
In a test nothing moves, because motion starts only when a runner draws on a terminal, so a snapshot is the same on every run.

What motion costs is output: a shimmer redraws a few cells 25 times a second for as long as an operation lasts.
Only the cells that changed are written, which over SSH is a few hundred bytes a second.

The effects are written in `Motion` rather than taken from `tamboui-tfx`.
Its effects are entrances and exits, which the TUI does not have, and its fade paints every cell of an area in one colour.
`Motion` blends each cell from that cell's own colour.

## Trying a change

`scripts/tui-demo.sh` runs the real TUI on a real terminal over a made-up listing, with no Incus and no isx setup.
Everything it shows comes from a `FakeIncusDaemon` in a temporary home, so a key that stops or destroys changes only that.
A key that would leave the TUI for a shell, a build or an editor returns to it at once.

```shell
scripts/tui-demo.sh                          # a few templates and instances, one mid-restart
scripts/tui-demo.sh empty                    # no instance yet
ISX_THEME=light scripts/tui-demo.sh          # the light theme
ISX_COLORS=256 scripts/tui-demo.sh           # as a terminal without truecolor draws it
ISX_MOTION=off scripts/tui-demo.sh           # nothing moves
```

The same three variables work on `isx` itself.

Stopping an instance in the demo (`F7`) shows the tint on its row, and the `bench-native` row shows the spinner and the shimmer for as long as the demo runs.

## Adding to the TUI

A new screen, dialog or column follows from the sections above, and these are the questions to ask of it.

- Does every colour come from a role of `TuiTheme`, and does every state colour mean that state?
- Does it read with no colour: is each state a glyph from `Glyphs` or a word?
- Does it fill anything beyond the selected row, a tab, a dialog and its inputs?
- Is the loudest thing on it the thing the person came for?
- Does anything move while nothing is happening?
- Is what a key asks for whole in its first frame, with motion only where its consequence landed away from the cursor?
- Does a dialog start on its first row and end in a blank row and its keys, with quiet labels and nothing cut at its frame?
- Does a table size its columns through `ColumnFit`, with the column a person reads first cut last?
- Is it snapshotted at 80 by 24, and looked at in `scripts/tui-demo.sh` in both themes and at `ISX_COLORS=256`?
