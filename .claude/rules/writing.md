---
paths:
  - "README.md"
  - "CLAUDE.md"
  - "AGENTS.md"
  - ".claude/rules/**"
  - "DESIGN.md"
  - "design/**"
  - "docs/**"
  - "site/**"
---

# Writing prose: README, DESIGN.md, docs, the website

The reader has little patience.
They skim, read a sentence or two where the page seems to answer them, and leave.
Some know Incus and TLS well, some are new to both, and many read English as a second language.
Every rule here serves that reader.
The home page (`site/index.html`) is the reference example of the shape and the voice.

The Shape and Voice rules are checked by `DocsShapeTest` and `DocsOneSentencePerLineTest` (`cli`) on `README.md`, `docs/*.md` and the guides in `docs/guides/`.
`DocsListsTest` checks that the pages' lists mirror the code's: top-level commands, built-in tools, and tools with a proxy credential.
A fact that is a list in the code is a list in the docs, and the test is what keeps them equal.
`docs/dev/` is maintainer notes and is exempt from the budgets, and DESIGN.md and its `design/` pages keep their own register.

## What the reader needs comes first

One rule is underneath every other on this page: find the thing the argument turns on, and write it down.
A text can be accurate, short and well formed and still leave out the one thing its reader most needed.
The reader should never have to work that thing out.

Check a text in this order, and stop at the first check it fails:

1. What is the point for the reader?
2. Is it true?
3. Is each sentence clear ("A clear sentence")?
4. Does it fit the budgets (Shape)?

A sentence that fails the first check is not rescued by passing the others.
No test covers the first three, so a review has to.
These rules hold for every text a person reads: the user pages, the website, DESIGN.md and `design/`, a PR description and a review comment.
They hold for the text isx prints too, and `.claude/rules/interface-text.md` adds what a prompt, a warning or a TUI label needs beyond them; it loads on the sources that word that text.

### The point

**Start from what the reader fears or wants.**
Ask it before writing: what is this reader afraid of, or trying to do, at this place in the page?
The sentence answers that.

**Use the reader's things, then the mechanism.**
The reader's things are their code, their review, their host and their credentials.
A commit, a hash, a proof and a stamp are mechanism.
Mechanism comes second, as the reason to believe the point, or goes to the reference page.
A sentence in `docs/FAQ.md` was rewritten three times to be more exact about Git:

> Even if the agent adds or rewrites commits on its branch between your review and your merge, you act on the exact commit you reviewed.

Each version was more accurate and further from the point, which is that the code cannot change after the review:

> The code you reviewed is the code you merge, whatever the agent does afterwards.
> Git identifies each commit by a hash of its content, so a fetch never gives you a mix of old and new files.

The first sentence is the point, and the second is why the reader can believe it.

**A design decision says what could happen to you, what isx does about it, what you give up, and what you get for it.**
The risk comes first and is concrete.
What you give up is stated plainly, because a decision with no loss reads as a sales claim:

> With a read-write mount, what the agent writes runs on your host without your review.
> For that reason isx does not mount your project directory read-write into an instance.
> You give up having the agent's files as a local folder on your host.
> In return, the agent's files do not reach your host until you fetch them.

Where the page promises an action first, as the FAQ does, the order is the action, the risk, then the decision.
An example on this page is copied into the docs as fact, so each one must be true.

**Stop when the outcome is stated.**
A fact and its outcome are enough, and the reader draws the judgement.
Do not add what the fact means for isx's purpose, or how the reader should feel about it:

> A login inside the instance would put a real credential where the agent can read it, which is what isx exists to prevent.

The last clause adds no fact, stacks one clause inside another, and overstates, since isx exists for more than that.
The sentence ends at "can read it".
The test is to delete the clause: when the reader loses no fact, it stays deleted.
The same holds for a word that only adds weight, such as "exactly", "simply", "of course" or "it is important that".
"State the consequence" asks for the outcome to be written, and this rule asks for nothing after it.

**A list of properties ends with what they add up to.**
The README listed four: a machine of its own, no credentials inside, instant branches, no permission prompts.
What they add up to is the selling point, and it was missing: you can run many agents side by side, and build automations that run with nobody watching.
State it after the list, as its consequence, where the reader has just been given the reasons to believe it.

**Engaging means a concrete case the reader recognises.**
It never means an adjective, or a claim nobody can check.
"Nothing leaves the building" was engaging and untrue, since an agent's model calls carry code to the provider.

**This applies in full to a page that explains**: the README, the FAQ, `docs/SANDBOXES.md`, `docs/VISION.md` and every section opener.
A reference row stays a plain fact, because its reader came for the mechanism.
Voice, "Lead with the reason, then the mechanism", is the same rule for a section opener.

### A scenario

A scenario is a short story of what happens to the reader, and it is the best way to show a risk.
The reader must be able to follow what happened, in order, and see where it hurt.

**Tell events in the order they happen, in one tense.**
The present tense is the default.
A sentence that ends with "after…" or "before…", or that reveals an earlier event in the past tense, makes the reader put the story back in order.

**Say whether events follow each other or overlap.**
"Then" and "afterwards" are for a step that follows.
"While" and "meanwhile" are for something that happens at the same time.
The wrong one changes the story: "then" makes a race sound like a sequence.

**Introduce the second actor before it acts.**
"The agent is still working" tells the reader that two things are going on at once.

**Say what the reader can and cannot see.**
When the harm depends on the reader not knowing something, that is a fact of the scenario, and it gets a sentence.

**End on the outcome for the reader, good or bad.**
Do not stop at the event.

The worked example is from `docs/FAQ.md`, on why a live mount is unsafe:

> You inspect a git hook or build script, decide it is safe and run your build, but the agent changed the file after you inspected it.

It tells the events out of order, changes tense, hides that the two overlap, and stops before the outcome.
Rewritten:

> You inspect a git hook or build script and decide it is safe.
> The agent is still working, and it changes that file while you read or just afterwards.
> Nothing on your side shows the change.
> You run your build, and the build runs a version you never reviewed.

A scenario of a benefit ends on the benefit:

> The agent breaks its instance beyond repair.
> You destroy it and branch again, and the new instance starts from the clean template.

### Accuracy

**Never fix anything by going vague.**
A concrete statement that is only partly true has two honest repairs.
Either state the point at a level where it is true and still says something, or give the full mechanism with its cases.
Swapping the concrete word for an abstract one is not a repair: a sentence that cannot be wrong because it says nothing is no better.
The page's reader decides which repair: a page that explains states the point, and a reference page gives the mechanism with its cases.
Before either, ask whether the reader of this page needs the statement at all.
The README described how a host service identifies an instance, by address and secret, which is false on macOS.
The repair was neither a Linux-only sentence nor a vaguer one: the paragraph moved to `docs/INTEGRATIONS.md`, whose reader builds such a service.
`docs/VISION.md` said:

> You choose the accounts when you branch, and the proxy resolves them from the caller's address.

That is false on macOS, where the proxy knows an instance by its proof.
The first repair, "resolves them from which instance is calling", was true everywhere and said nothing.
The second states what matters to the reader, and is true on both:

> You choose the accounts when you branch.
> The proxy applies that choice on the host, where the agent cannot change it.

The address and the proof are in `docs/CREDENTIAL-PROOFS.md`, whose reader came for them.

The same holds for any other fault: a contradiction, an awkward join, an overclaim.
`docs/SANDBOXES.md` said "In daily use, one command creates a workstation", and then listed five commands.
The repair "each step of a task is one command" covered all five and named no task and no step.
The two sentences were badly joined, not contradictory, and the first had a point worth keeping:

> In daily use, one command gives you a new workstation: `isx branch` creates an instance instantly.

A weak join between two sentences is repaired by connecting them, not by rewriting one until it fits.

**An absolute is checked, or narrowed.**
"Never", "nothing", "every", "always" and "any" claim every case, and one exception makes the sentence false.
Stating the point pulls towards them, so each one is checked against the code before it is written.
When it does not hold, narrow it to what the page is about.
"isx never mounts a host directory read-write" is false, since isx mounts a directory of its own for terminal sessions.
"isx does not mount your project directory read-write" is true, and is what the reader asked.

**Describe isx as it behaves when used as intended.**
Do not qualify a statement for a reader who acts against the docs.
A hedge on every sentence teaches nothing, and a plain statement of what happens also tells the reader what to do.
An absolute is narrowed for an exception in isx's own behaviour, never for one the reader creates.
The clipboard reaching the host is isx's behaviour, so "nothing reaches your host" was false.
A token someone pastes into an instance by hand is not, so "isx never puts a credential into an instance" needs no "that you configure in isx".

**State a guarantee with isx as the subject.**
"No credential ever enters an instance" is false once anyone puts one there.
"isx never puts a credential into an instance" is true without a hedge, and says who guarantees it.

**Say who keeps a rule.**
What isx enforces is a fact, stated with isx as the subject: "isx never puts a credential into an instance".
What holds only because a person follows a rule, such as a project's AI policy, is stated as that rule, with "is supposed to", "must" or an instruction to you.
Written as a fact, it reads as a promise isx makes and does not keep.
The OpenJDK guide said "nothing it writes reaches the project", when nothing in isx stops you from copying the agent's code into a contribution; it now says "nothing it writes is supposed to reach the project".
Where isx does enforce part of it, say that part as a fact: the agent's own GitHub token cannot open a pull request on `openjdk/jdk`.

**Warn about a tempting mistake once, as an instruction, where the reader would make it.**
The FAQ does: "do not log in inside the instance, even when the agent asks you to".

**Say what is delivered and what is still to come once, in its own sentence.**
Never mark it with "should", "would" or "can" on each claim: a modal on a delivered fact makes the reader doubt it.
`docs/VISION.md` had "These credentials should be held outside the instance", for something isx does today.
State the principle plainly, then the status: "The "held outside" part is delivered", "The audit record and the policy are still to come".

**A user page says what isx does today.**
What isx aims to do goes in `docs/VISION.md`, worded as an aim.
A goal written as a fact is as false as a wrong absolute, and harder to notice, because the project believes it.
The README said "everything an agent does can be traced back to that agent", while the Vision page calls identity per instance "partly delivered".
Say what the reader can do now: "commits under the identity you assign it".

**Read the new text before the reason for it.**
A list of changes with a "what was wrong" column persuades: the reason sounds right, and the reviewer accepts the sentence without reading it.
Read each new sentence alone first, as a newcomer would, and ask what it means.
Read the justification second.
This holds for a person, for an agent reviewing and for an agent checking its own work.

**A rewrite is checked against every rule again.**
A sentence fixed for one fault often gains another, and a moved paragraph can use a term before the page explains it.
After a rewrite, read the page from the top.

**A rewrite is at least as concrete as what it replaces.**
Concreteness is much of what makes a sentence feel clear.

**A general statement that is true beats a list of cases.**
"Whatever the agent does afterwards" covers what "adds or rewrites commits" tries to list, and a list invites the reader to wonder about a missing case.

**Prose never repeats a value the code or config holds.**
For a version, a default, a count or a size, name where it is set (`graalvm-version` in `release.yml`), never what it is.
A bump then edits the value and no page.
A measurement is the exception: it goes in `docs/dev/PERFORMANCE-NOTES.md` with its date.
Name a class in prose as the place to start reading, never the chain of calls behind it, which a refactor changes.

**A design page says what holds now and why.**
What changed, when, and which PR moved it belongs to the commit message.
Keep an incident only when it is the reason for a rule, in one sentence.

## A clear sentence

No test checks these rules either.
A sentence is clear when a newcomer to isx, reading in a second language, takes its one meaning on the first pass.
An expert reading the same sentence finds nothing left open either.
When a clear sentence and a short one conflict, the clear one wins.
The budgets under Shape are ceilings, never targets: a sentence that passes them and makes the reader guess has failed.
**Negate the verb.**
Write "isx does not filter the connections", not "isx filters nothing".
A reader takes "isx filters" as a yes, and has to reverse it at "nothing".
This holds for a verb of action: filter, list, match, grant, approve, rebuild.
"Has no", "needs no" and "there is no" are plain English and stay, and so does "nothing" as the subject ("nothing it changes reaches the template").
"Costs nothing" and "does nothing" stay too: each is a fixed phrase a reader takes whole.

**A verb names what it acts on.**
"Filters" what: requests, callers, ports?
"Does not approve" what: a template, an instance, a command?
The reader should never have to carry the object over from an earlier sentence.

**A place and a direction are named.**
"On the way", "on the way out", "in between" and "along the path" leave the reader to rebuild the route.
Say from where and to where: "as the request leaves the instance", "between the instance and the host service".

**Literal words, not idiom or understatement.**
"Under the hood", "on its own", "says nothing about" and "at no cost" each have a literal form that is as short.
The check is a translator, a machine one included: would the meaning survive?
Understatement is the same fault in a warning: "may be surprising" where the truth is "deletes the instance".

**State the consequence.**
Two facts joined by "and" leave the reader to work out why they sit together.
In a warning that inference is the message, so write it, with the true connective (Voice, "A connective must be true").

**The reader is "you", and a condition starts from what you do.**
Write "if you unpack a runtime into `/opt`, isx links it", not "isx does the same when the runtime is placed in a directory isx watches".
A passive hides that the reader is the one acting, and a condition at the end makes the reader wait to learn whether the sentence is about them.

**"Each" and the singular for what holds per thing.**
"Each agent gets a full Linux workstation" says one machine per agent.
"Agents get Linux workstations" leaves open whether they share one.
The plural is for what is true of the group: "you can run many side by side".

**An example shows what a qualifier only names.**
"Placed directly in a watched directory" needs working out, and "`/opt/jdk-21`" does not.

**The common word is the literal word.**
"Automatically" is plain and stays.
Do not replace an idiom with a rarer phrase: "on its own" became "without being asked", which is longer and no clearer.

The worked example for these three:

> isx does the same without being asked when the runtime is placed directly in a directory isx watches (such as `/opt`).

It points back to the sentence before, hides who acts, puts the condition last and explains nothing about "directly" or "watches".
Rewritten:

> isx watches a few directories, such as `/opt`.
> If you unpack a runtime there, such as `/opt/jdk-21`, isx links it automatically, shortly afterwards.

**A time word says when, and a consequence word says why.**
"Then", "while" and "afterwards" mark time.
"So" and "because" mark consequence.
"And" marks neither, and never stands in for either.

**The worked example** is a sentence that passed every budget:

> Many development services trust a loopback caller completely, and isx filters nothing on the way.

It negates the object, names neither what is filtered nor where, and stops before its point.
Rewritten:

> Many development services trust any caller on loopback completely.
> isx does not filter the connections it passes to the service, so an instance can do whatever the service allows.

The rewrite is nearly twice as long and is the better text.
It is in `docs/CONFIGURATION.md`, "What exposing a port gives away".

## Shape

**A paragraph holds one idea**: at most four sentences and about 60 words.
Past that it becomes a list, a table or a subsection.
Two ideas get two paragraphs.

**A sentence is about 20 words and never over 40.**
A parenthesis holds an example, a path or a flag, never a clause with a verb of its own.
"Say" and "e.g." asides become a sentence of their own, or go.

**Facts that are a list get a list.**
An item is one or two sentences.
Fields, flags, modes and commands get a table, one row each.
Ten independent facts in one paragraph is the shape to avoid.

**A page opens with two or three sentences**: what this is, and when you need it.
A section opens with one sentence saying what it is for.
The reader decides from that opener whether to read on.

**One sentence per line in the source** (CLAUDE.md "Markdown source").
A 40-word sentence is then a 300-character line, visible in every diff.

## Voice

**"You" is the reader, "the agent" is the agent, isx and the proxy do things.**
No passive where isx or the proxy is the actor: "isx removes the remote", not "the remote is removed".

**No dash joins two parts of a sentence.**
Not an em-dash, not an en-dash, not a spaced double hyphen.
A full stop or a colon takes its place.
A hyphen still joins words (copy-on-write), and a range is written "9 to 10".

**Styling is rare: bold only for a defined term, code font only for what the reader types or reads back.**
Never bold or italic for emphasis inside a sentence.
If a sentence needs emphasis, it needs rewriting.
A list item's lead-in may be bold when the list defines terms; a list of plain statements needs none, the line break already sets each off.
Code font marks a command, a flag, a key, a file name or a value the reader will see verbatim.
A concept ("orphan", "session", "the proxy") is a word, never a code span, and a UI label ("tick MCP control") is plain text.
A page where every line carries a code span or a bold run reads like a log, and the eye has nothing to rest on.

**One word per concept.**
- *template*: the image you prepare once (`isx build`).
- *branch*: an instance made by `isx branch`; use it when that is the point, as in "the agent's branch".
- *instance*: the generic thing isx runs and the CLI names; the default noun in the docs.
- *machine*: the pitch word, on the home page and in the README's opening; not in reference pages.
- *container*: only where it contrasts with a VM; an instance is a container or a VM.
- *host*: your computer, where isx and the proxy run.
- *agent*: the AI coding agent inside an instance.

**No issue numbers, class names or "now" in README and docs.**
They are for DESIGN.md, which records why.
A user page says what is, never what changed.
A roadmap item, or a limitation a user may still meet, may link to its issue, as a link.

**A connective must be true.**
"So", "therefore", "because", "which means" claim that the second statement follows from the first.
Use one only when it does; the reader checks, and a false "so" reads as a non sequitur.
Two statements that merely sit together get a full stop, or the real relation spelled out.
The isx.run credentials section is the worked example: "the agent can do anything inside its machine, with no approval steps to babysit.
*So* the machine holds nothing worth stealing" claims the second follows from the first, when the truth runs the other way: the freedom is *safe only because* the machine holds nothing worth stealing.
Write the true direction.

**Lead with the reason, then the mechanism.**
A section opens with why it exists for the reader (the agent must be free to act, so its machine cannot hold secrets), and names the implementation (the proxy, copy-on-write, Incus) afterwards, as what makes it work.

**Short factual sentences, plain words.**
Short is the second virtue: "What the reader needs comes first" decides when the two conflict.
"Terminates TLS" becomes "adds the credentials as the requests leave the machine".

**Say what is meant before using the word.**
Introduce "branch" (what `isx branch` makes) before using it as a noun; the same for template, remote, worktree.

**"Instant", not a time.**
Branching is sub-second and the project is proud of it; "in seconds" undersells it and invites a comparison.
The value is creating a new machine, never disposing of one.

## Documents

**The home page** is the pitch, read once, quickly.
It says what isx is worth, not how it works.

**A page title names the page first and the brand last**: `<what the page is> — isx`, so a search result leads with the words a person searched for.
Only the home page's title starts with `isx`.
`site/render.js` adds the suffix to every docs and guide page and fails the build on a title that lacks it or is longer than its `TITLE_MAX`; `SiteTitlesTest` holds the hand-written heads and keeps isx out of a guide's `title:`.
The `og:title` and `twitter:title` of a page are its title.

**The README** is the newcomer's path, and nothing else.
Its order: the pitch, Quick Start, the core concepts at about 150 words each with a pointer to their page, the CLI table, further reading.
Argument, reference and history go to a `docs/` page.
`DocsLinksTest` keeps it short.

**A `docs/` page** is a reference.
Its reader arrived from a search with a question and wants the answer, not the story.
An opener, sections with one-sentence openers, tables for the enumerable.

**One page, one reader.**
A person setting something up, a programmer writing against an interface, and a maintainer wanting to know why are three readers, and a page serves one of them.
`docs/MCP.md` is for the person; `docs/MCP-PROTOCOL.md` is for the programmer; DESIGN.md is for the maintainer.
A fact the page's reader never acts on does not belong on it: a header name, a file under `/run`, a lock, a helper's name, how a registration reads its secret.
If a reader would never type it or read it back, it goes to the programmer's page or to DESIGN.md.

**Re-read the page when a feature appends a section.**
The shape tests pass sentence by sentence while a page drifts into a second register, which is how `docs/MCP.md` grew past 3,800 words with a Python snippet and protocol field tables.
After adding a section, read the page's opener and ask whether its reader wanted the section.
A page over about 2,000 words of prose has usually gained a second reader and wants splitting.
A release note ("after upgrading, restart", "before downgrading") is never a user page's business; it goes to `docs/dev/`.

**A guide** (`docs/guides/<slug>.md`, published at `isx.run/guides/<slug>`) is one task, from an installed isx to the working result.
Its reader searched for that task, so its heading is the phrase they typed, such as "Run Claude Code in an isx sandbox".
Its front matter states its `title:`, the search title without the brand, such as "Run Claude Code in a safe sandbox", and `render.js` adds the suffix (`SiteTitlesTest`).
It gives the commands and the template in order, and ends with how to tell that it worked.
It links to the reference for every option and every mechanism, and never restates them: a copy ranks poorly and goes stale.
Its front matter states its `description:`, the line a search result shows, at most 160 characters (`GuidesTest`).
`site/llms.txt` lists it.
A guide links to the guides its reader needs next, and a reference section that walks through the same task links to it.
`docs/guides/next.md` is the one exception to one task per guide: `isx init`'s closing message links it, and it routes to the other guides and the reference by what the reader wants to set up next.
It lists the tools that run agents in parallel in alphabetical order and recommends none over the others.
The guides become a section of the site, an index at `/guides`, a sidebar group and a nav link, only once there are `SECTION_FROM` of them in `site/render.js`; until then each one is reached by the links to it.
`GuidesTest` keeps the nav links, the home page's footer link and the `llms.txt` index line in step with that number.
Each guide is checked by running it on a clean host before it is published.
Every whole template a guide shows passes `isx templates validate`'s check and names only built-in tools or a tool the same guide shows, which passes `isx tools validate`'s check (`GuidesTest`).

**A code block** a reader runs or pastes names its language on its fence (`shell`, `yaml`, `text` for a prompt), which gives it the home page's Copy button on the site (`site/render.js`).
Output and file trees use a bare fence, which gets none.
A `shell` block holds only what to type: no `$ ` prompt, no output, since the button copies the block whole (`DocsCopyButtonsTest`).

**A project guide** ("Contribute to Quarkus from an isx sandbox") sets up a machine for contributing to one well-known project.
Its first section, before any command, is that project's own rules for AI-assisted work, linked to where the project publishes them and summarised from that text alone.
It says what the rules allow and what they do not, and the rest of the guide follows them: the agent works inside its machine, and the person reads, owns and sends every change.
Where a project forbids contributing generated content, as OpenJDK does, the guide is for building, diagnosing and experimenting, and says so.
Where a project publishes no such rules, the guide says it found none, links the contributing guide, and keeps to the strictest reading.
Its sections, in order: the project's rules, before you start, the template (its YAML, then one line for each line particular to the project), build it, branch a machine, check that it works with the project's own test command, take the change and send it yourself, clean up.

**`docs/dev/`** is maintainer notes and is not published.
DESIGN.md and its `design/` pages are the record of why, and the one place for issue numbers and internals.

**A `.claude/rules/` file** is read whole by an agent before every edit in its area, so each sentence is paid for on every such change.
It holds imperatives with a one-clause reason: what to do, what never to do, which seam to use.
How the mechanism works, what was measured and the incident behind it stay in the `design/` page the rule links.
`CLAUDE.md` is read in every session, so it holds only what binds every change.

**Each fact has one home.**
A page links to the section that states a fact and does not state it again.
When an edit finds the same fact in two files, it deletes one of them.

**A PR description is scaled to its change.**
It always says what changed, in the reader's terms, and what it was verified on.
Any other section is written only when it has content, never to say "none" or "nothing".
A review finding is reported only when the reviewer must decide on it.
A mechanical change, such as a pin, a rename or a doc fix, is described in at most five lines.

## Splitting a sentence

**Splitting a sentence** (#1243) changes its form, never its meaning.
These are the only word changes a split may make:
- the joining `;`, `,`, `:` or `—` becomes a full stop, and the next word takes a capital letter;
- a plain "and" at the join is dropped;
- a relative "which" or "who" becomes "This", "It" or "They", naming the same thing.

A connective that claims a relation ("so", "but", "because", "which means", "therefore") stays, as the first word of the new sentence.
A name written in lower case (`dnf`, `vfkit`) keeps its case, so a split before one is a line break only, or not made.
If the sentence does not split within these changes, it stays long.
Never start a new line with `#`, `-`, `+`, `>`, `|`, `<` or a number followed by `.` or `)` and a space, which would turn the sentence into a block of its own.
