# Host setup: the first run of `isx init`

How a person gets from an installed package to a first agent, and what init leaves for later.
The plan this came from is docs/dev/ONBOARDING-PLAN.md; the rest of init's design is in DESIGN.md "Goals", under "Idempotent setup".

## The first run asks first, then works (#2412)

A person installing isx today meets every feature at once, and experienced developers and administrators were seen to struggle with a walk of about fifteen steps that ended with YAML to copy from a web page.
So a first run asks only what a first agent needs, and ends with that agent built.

A run is a first run when it has a terminal, prints the `table` format and init never completed on the host (`InitCommand.isFirstRun`: no init-complete marker, of any version), or when `--all` is given.
A host that completed init once gets the menu of #2407 instead, never the first run again, so an upgrade that bumps `INIT_VERSION` asks nothing new.
A run without a terminal, or in a machine format, keeps the walk it always had: the agent-driven install of docs/AGENT-INSTALL.md and CI's `isx init </dev/null` see no change.

`runFirstRun` takes these steps, in order:

1. It prints a welcome in its banner (`printFirstRunIntro`): the logo, with "Welcome to isx." and two short lines beside it saying what the person came for and that it takes no more than 5 minutes, then the run as three numbered stages (the questions, isx installing what it needs and then building an example template, and the agent ready to open in an instance, which the third stage explains).
   The stages are sentences with isx as the actor: an earlier form labelled its rows "You answer", "isx then" and "You get", which read as orders.
   The logo is the TUI's, three rows beside the welcome's three lines (design/visual-language.md), and is drawn nowhere else in the run: once it is a signature, and the closing box is kept short.
   It is kept to eight lines of text, so it leaves out what isx installs (the Linux VM, Incus, the proxy) and what a template is for, which the setup block and the closing box say where they happen; on Linux it keeps the sudo password, which the person must be ready for.
   It then waits at `Press Enter to begin, or Ctrl+C to leave:` (`waitToBegin`), since the first question's header would otherwise be drawn straight under the welcome, and a person answers what is asked before reading what is above it.
   Enter begins, and so does end of input; `n`, `no`, `q`, `quit` or `exit` leaves before the first question.
   `a` or `all` begins the full walk, as `--all` does, and two lines above the prompt say so ("The full walk", below).
   A re-run, which shows its own banner, does not wait, and neither does a run without a terminal.
   The pause costs every first run one keypress.
   Before it waits, it starts the downloads of `tpl-minimal`'s build in the background (`BackgroundDownloads`, `BuildDownloads.plan` with nothing counted as built).
   The questions it lists are those this run asks: an account already set up is left out.
2. It asks for the preferred agent (`askAgent`).
   One the person already prefers, else one `HostAgentProbe` found signed in, else one found installed, is offered and chosen by Enter, with `o` for the list and `n` for no agent; the prompt says what each letter does.
   With none found the list is shown once, and Enter chooses nothing: an answer that is no number of the list gets one line saying which numbers there are, so isx never picks a vendor for the person.
   The list shows the agents found on this computer first, each marked as found, then the others, each group by the name shown (`InitCommand.agentsInListOrder`), so no order of isx's own ranks one vendor above another.
   "None for now" is a choice, and stores nothing.
   The answer starts the agent's own pinned downloads, less those already started.
   An agent with a question of its own (`ToolSetup.firstRunQuestion`) is asked it next, unless a `tpl-agent` is kept (#2536).
   Pi and opencode ask which provider: Claude, OpenAI, Gemini, or a local provider or another gateway, typed and checked against the parameter's pattern, with no vendor chosen on bare Enter.
   The answer is the agent's parameter in the `tpl-agent.yaml` init writes (`- pi: {provider: openai}`), and Claude's writes none, being the default.
   So the next step finds that provider's account through the template, and a local provider or another gateway gets a note that a custom isx tool can add its key from the host, rather than encouraging keys inside the guest.
   The question belongs to the tool, so init names no agent.
3. It sets up the account the agent spends (`setUpAgentCredential`).
   Which one is not named in init: `agentGaps` runs `CredentialCheck.missingByCredential` over the example template for the agent, as a build of it would, and each gap runs the credential step `isx account add` runs for it.
   So Pi and opencode reach the Claude step through the credential their tool declares, and a new agent needs nothing here.
   A step that is not the agent's own is introduced by one line saying so (`InitCommand.sayWhoseAccount`), since its questions name another product: Pi is asked about Claude.
   For an agent with a `provider` parameter whose kept `tpl-agent` decided the provider, it also says to choose "None for now" for another provider, and links the agent's page, which shows how.
   The OpenAI step of a first run for an agent other than Codex offers only an API key, since a ChatGPT session gives Pi and opencode no key (#2525).
   When the account is GitHub's (Copilot), the step is the GitHub question of the next step, which is then not asked a second time.
   For any other agent, GitHub's account is the next step's alone, even when a `tpl-agent.yaml` an earlier run wrote lists `gh` (`agentGaps`), so that question always has its own header and count.
   A namespace that already has a usable account is not asked again.
4. It asks as which GitHub account the agent acts (`CredentialSetup.offerGitHubForAgent`), and after "None for now" asks the Git identity question of design/accounts.md "A Git identity no account supplies".
5. On a Mac being set up for the first time it asks how much memory the VM gets (`VmMemoryStep`, design/macos-and-vms.md "The VM's memory"); on Linux it asks for sudo, and installs the dependencies.
6. It runs the plumbing as one block (`firstRunPlumbing`): on Linux the dependencies first, then today's steps that ask nothing, the Git remote helper and DNS among them, then the services.
   The block shows one line per outcome (#2528): it binds `Output.detailsLogged`, so a step line, a note and a list go to the client log, and are shown only before a warning or a question that follows them.
   A host command's output goes to the log too, as in every run, with the last lines of a failed one shown under its step; its input is empty, `runHostQuiet`'s included, in every run.
   sudo asks again with the terminal released only when its credentials expired, so its prompt is never drawn over.
   The proxy service's lifecycle lines stay in its own log, and a continuation under `sg` carries on the block under its parent's header.
   DNS is inside the block, since no step before it adds a search path, whose tools' domains it writes.
7. It writes `tpl-agent.yaml` for the agent (`ExampleTemplate`), or with no agent nothing, and builds it, or `tpl-minimal`.
   The build shows its live steps, outcomes and warnings, its details in the log, as the block of setup does.
   It does not print the build's missing-account warning (`BuildCommand.warnMissingAccounts`), since `isx branch` has not been introduced yet.
   The completion message right after lists every account the template lacks, in order, so none goes unnamed (`InitCommand.finishFirstRun`).
   An account another tool of a kept `tpl-agent` needs, GitHub's included when it is not the agent's own, is a step of its own there, never called the agent's (`InitCommand.otherAccountCommands`), and init then does not offer to open the agent.
   The agent's accounts are those of the agent the template installs, with the parameters the template sets for it, since a kept `tpl-agent` asks no agent question (`InitCommand.templateAgentNamespaces`).
   The account questions split GitHub's account off by the same agent, so a kept Copilot `tpl-agent` asks for its GitHub account as Copilot's, whichever agent was chosen, and never says it is set up already (`InitCommand.templateGaps`).
   A local sign-in's step warns of keys isx does not read in its namespace, as the full menu does, once per run; a key found only in the environment is not taken for the agent's own sign-in.
   Sanne had first chosen the warning over saying it once; this run takes the review's recommendation of one place in order (#2528, PR #2609).
   Its step labels name no container or image ("Starting from tpl-minimal", "Stopping the build"), as every build's now do.
   A `tpl-agent` already there is said to be kept only when it installs another agent than the one chosen.
   A template with no coding agent in its chain says nothing of agents' Git identity: `tpl-minimal`, built first for `tpl-agent`, told a person who had just chosen their own GitHub account that its agents had no identity (`AgentGitIdentity.applyAndReport`).
   It lists the `gh` tool after the agent only when a usable GitHub account is saved by then, so the first agent uses the account the person gave and a person who skipped it gets no missing-credential warning (#2535).
   A definition already named `tpl-agent`, in the person's directory or a search path, is built as it is and nothing is written, since a second one would make the build refuse both.
   Only trusted definitions decide the first template: a project's `.incus-spawn/` in the working directory is a cloned repository's.
   When a build there would read a project's template or tool for a layer of the chain, init builds and opens nothing, and says to build from a directory with no `.incus-spawn/` of its own.
   Leaving any shell, here or after `isx branch`, `isx shell` and `isx run`, says that isx leaves the instance running and names `isx shell` and `isx stop` for it (`ShellFarewell.left`): before, the person saw the guest's `logout` and their own prompt.
   The line says what isx does and reads nothing, so it adds no request to the shell path.
   Nothing is said on entering one: the first run opens a machine only when it has an agent, which draws its own screen over any line, and a plain shell's prompt names the machine.
8. It prints the completion message, then asks `Run 'isx branch my-first --from tpl-agent' now?`, which branches `my-first` (or the first free `my-first-<n>`) from the template.

**Every question comes before the long work.**
The plumbing and the build take minutes, and a question in the middle waits for a person who has left.
This gives up something: a person whose plumbing then fails has already given a credential, which is saved on the host so the next run does not ask for it again.

**The services are installed without a question** in a first run, since nearly everyone wants them; `--no-service` still declines.
Without a terminal they still need `--service`, as before, so a scripted install changes nothing.
Under `--all` they are installed without a question too, as `--all` is a first run.

**Some runs build nothing.**
An init `requireInit` started for another command writes the template and builds nothing, since that command carries on with its own work.
A first run whose proxy is not a running service builds nothing either, since a build needs the proxy.
The completion message then names the build command.

**The completion message is what the person does next, in order** (#2528).
The box holds the result and the next command: the template, built or not, which is where "template" is explained in every variant of the box, and the command that opens the agent in a new instance (`InitCommand.firstRunNextSteps`).
When more is left, it lists it as numbered steps, one command to a line, in the order that works: start the services, build the template, add the agent's account, open the agent.
Its title reads "Setup complete" only when opening the agent is all that is left, and otherwise counts the steps left; a build that failed is named.
When a service install failed, a later run's box names the service it finished without in its header, and starting it stays the first step (#2597).
Otherwise its header is "Setup complete" when no service step is left, and "One step left: start isx's services" when one is, that step first; "install" takes the place of "start" when the step installs them.
When the person declined the services, the header has no warning's mark, since a warning must not contradict their answer: `isx is ready. Start its services when you need them:`.
The service step follows that colon alone, and the template's steps come after it under their own label, since building a template is not a way to start the services.
A later run's header never says that a setup just completed when there is something left, since that run may have skipped every step (#2542).
A single next step is not numbered.
A running service that the run restarted counts only once the proxy answers, within the proxy's start wait (`ready-timeouts.proxy`), as `isx proxy install` waits: the unit reads `active` before a new proxy that exits at once has exited (#2619).
An answer from another proxy on the service's ports does not count, and a unit the upgrade left down fails without the wait.
A unit that reads `activating`, systemd waiting out `RestartSec` to start a proxy that exited, is not down: init waits for it too (`ProxyService.isActiveOrStarting`).
`ProxyService.restart` counts it as restarted the same way, so `isx proxy restart` and doctor's restart remedies fail when the proxy does not answer within that wait.
A proxy that systemd stopped for a configuration error (exit 78) is named as that, in each of them and in `isx proxy start` (`ProxyService.notAnsweringAfterRestart`).
An agent that needs something of the person at its first start says so under its step (`ToolSetup.firstStartNote`): Antigravity CLI on a Google account signs in from the instance.
Under the box come the commands for later: return to the instance, see your instances, edit the template, the guide to what to set up next and `isx init`.
That guide, `docs/guides/next.md`, routes to the other guides and the reference: a template for the person's project, more agents and accounts, the tools that run agents in parallel, the IDEs, Git and the caches.
It takes the place of a link to the templates reference, which it links first, so the list stays as short and a person who wants more than a template finds it.
No line is wider than the box, which `InitFirstRunTest#everyLineOfTheClosingBoxEndsAtItsBorderAsTheTerminalDrawsIt` holds with escapes on: a link is an OSC 8 string, whose URL the terminal does not draw, and padding counted it until #2528.

**A run that stops half way says how to go on.**
A setup step that fails ends the run with its error, after a line saying that the agent and the accounts set up are saved and that `isx init`, run again, keeps the agent on Enter and asks only for the accounts skipped.

**The agent opens only when the person says so.**
An agent takes the whole terminal, so opening one unasked would hide the completion message, which comes first.

## Skipping the agent's credential

A person may not have the credential at hand, or may want to see isx work first.
Init then does everything else, so the agent opens as soon as the credential is added.
The build inside init runs with `BuildCommand.askForAccounts` and `warnMissingAccounts` off, so it neither asks again for the credential just declined nor warns about `isx branch` before the closing box introduces it.
It still warns of an account a tool cannot use, unless the questions did (design/accounts.md "An account a tool cannot use is warned about, never refused").
The completion message says the agent has no account yet, with the command that adds each one it lacks, and init does not ask to open the agent, which could not sign in.
The first `isx branch` at a terminal asks for it (#2405).

A Claude Code subscription found on the host answers which kind of account to set up (`CredentialSetup.setupClaudeSubscription`): it is re-issued with `claude setup-token`, never copied, since the proxy and the host's Claude Code would otherwise share one refresh token.
Other local sign-ins answer it too: a local Claude API key, Codex CLI's ChatGPT sign-in or API key and Antigravity CLI's Google account (`InitCommand.localAgentSignIn`).
Each of those steps names the sign-in it found and says that isx keeps a separate credential for instances.
Enter sets up that kind, `o` offers the other kinds and `s` skips; Enter at a pasted key's prompt goes back to that choice.
GitHub Copilot CLI's sign-in is only named above the GitHub question, which then asks as it always does.
The subscription's step says what will happen before it asks: the command runs and opens the browser, the person approves, then isx reads the token, or the person pastes it when isx cannot.
Its answers are `Y` (run it here), `n` (run it by hand), `o` (another kind of account) and `s` (skip), and Enter at the paste goes back to them.
With `Y`, isx reads the token the command prints, so the person does not copy a wrapped token of about 108 characters back into the terminal (#2543).
The command draws a full-screen program and needs a terminal, which the JVM cannot open, so it runs under `script(1)`: `script -q /dev/null claude setup-token` on macOS, `script -q -e -f -c 'claude setup-token' /dev/null` with util-linux.
`script` gives it a pseudo-terminal with the keyboard's settings and window size and logs to `/dev/null`, and isx copies every byte of its stdout to the screen while it reads it (`SetupTokenCapture`).
Nothing is written to disk: the token is held in memory until it is verified, then saved in `config.yaml` like a pasted one.
Claude Code places words with cursor moves, wraps the token at the window's width and may redraw only the cells that changed, so isx reads a small screen model rather than matching the bytes.
Each reading is a candidate: up to three whole ones are verified, longest first, and the first that verifies is saved with one line saying so.
When none is read or none verifies, the step says so and the person pastes the token, told the prefix it starts with.
When `script` is missing (Fedora ships it as `util-linux-script`), the command gets the terminal itself and the person pastes the token too.
A reading that did not verify is never saved without the person's answer at that paste.
Before a run, isx keeps the terminal's settings (`stty -g`) and restores them after a timeout or an interrupt, since a `script` that dies on SIGTERM may leave the terminal raw.
Masking the token on the screen, so it stays out of the scrollback, is left for later: masking a wrapped token inside another program's drawing is harder than reading it.
A pasted token whose shape is off is warned of before its check; a token read from `CLAUDE_CODE_OAUTH_TOKEN` was never pasted, so nothing is said of a paste.
A credential in the environment, or accounts already saved, take the full step instead, which reads and keeps those.

## A GitHub account in the first run

The step is about identity: as which account the agent deals with other people on GitHub.
Its hint says so before the list: everything the agent does on GitHub is published under one account's name, and with a separate account for the agent other people can tell what the agent wrote from what the person wrote.
That is the reason for the option the list recommends, which an earlier hint ("The agent acts on GitHub as this account") left to the option itself.
The recommended option then gives the second reason, of access: the account's permissions are independent of the person's, and with the token isx suggests the agent can work only on the repositories that account owns, or those of an organization it belongs to.
The limit is said of that token, not of the account, because the token guide that follows offers a classic token for a repository the account only collaborates on (#3190).
This keeps the option short and gives up naming collaborator access before the person chooses.
Copilot CLI's variant says it of the account, since its guide offers no classic token.
An earlier text said "the repositories you open to that account", which reads as inviting it as a collaborator, where the token isx's page creates cannot write (#2545).
Its label is "A separate account for the agent": "An account of the agent's own" made the reader wait for the last word to learn what kind of account it is.
The text does not claim that a separate account is the only way to limit access, since a restricted token of the person's own account limits it too, under their name; so the option for the `gh` login says that it uses gh's token, with all of the person's access.
It has three options, each saying what it gives and what it costs: a separate account for the agent (recommended), the person's own account through the host's `gh` login, and "None for now".
There is no default, so Enter asks again, and the `gh` login is taken only when the person types its number.
With no signed-in `gh`, the second option is absent, and a line says how to get it.
The agent's own account gets a guide that starts from being signed in as that account, which a browser signed in as the person is not.
So isx does not open the pre-filled token page, since a click opens the browser that is signed in as the person.
The guide names the kind of token because GitHub offers two, fine-grained and classic, and a person who reaches the token settings by hand has to choose one.
It recommends the fine-grained one before the first step, with the reason that it can change only the repositories the person picks, and the steps then describe that one path.
That line has the token for its subject, not isx, since it says what the token does.
The guide's second step holds the address of GitHub's pre-filled page, printed whole as plain text under a line that says to paste it in that window rather than click it, and then says which permissions it fills in.
An address shown only when a letter asked for it was easy to miss, and the prompt did not name the letter (PR #2928).
The address is in the step that uses it: printed under the steps, with "The address is below" in step 2, it made the person look for it.
Under the steps, the guide says when to create a classic token instead, by what it does: a fine-grained token cannot write to a repository the account only collaborates on (docs/GITHUB.md).
It names the `repo` scope, since GitHub's classic form starts with no scope selected, and a token without it cannot write there either.
It gives the reason and not "if you already have one", since which kind fits depends on what the agent must reach, and it says isx accepts both.
It also says that Copilot CLI does not take a classic token, since `isx account add github` leaves Copilot's lines out unless Copilot CLI is the preferred agent, and Copilot CLI may be used anyway.
When Copilot CLI is set up, which does not take a classic token, the guide leaves those lines out.
Its opening lines then say that Copilot CLI needs the pasted token to be fine-grained, and that a classic one, which isx accepts for Git and gh, does not work for it.
They name the pasted token, since Copilot CLI also takes the token a browser sign-in of `gh` gets (docs/GITHUB.md).
A person who made a token for Git and gh learned that isx accepts both kinds, so a recommendation alone would not tell them that this time one kind is required.
What this gives up: many terminals make a plain address clickable anyway, and a click opens it in the person's own account, so only the line above it keeps the person from clicking.
The address is longer than the frame, so on a terminal narrower than the step's indent plus the length of `GH_PAT_NEW_URL` it wraps in the middle of step 2.
The prompt names every answer it takes: the token, `c` to copy the address to the clipboard, and Enter.
It calls it the step 2 address, since the classic-token lines can stand between that step and the prompt.
`c` is offered only where a clipboard command reaches the person's own screen (`Clipboard.command`, which tool actions use too: `pbcopy`, `wl-copy`, `xclip` or `xsel`, and never over SSH), which gives up copying for a person on a remote terminal.
`u`, which once printed the address, is no longer offered but still prints it again, and so does a `c` typed where no clipboard can be reached, so neither letter is ever taken for a token.
Enter at that prompt goes back to the three options.
The guide's repository step says a new account's list is empty and that "All repositories" also covers later ones.
It links to docs/GITHUB.md, which lists the arrangements by which that account reaches the person's repositories: a fork, an organization, collaborator access (#2545).
They were checked against GitHub's documentation: a fine-grained token cannot write to a repository where its account is only a collaborator, nor to a public one its account neither owns nor belongs to through an organization.
No permission on the token page changes that, so the page's set stays as it was.
Creating a fork through the API needs Administration, which would let every agent's token delete repositories and change their visibility.
The page does not add it, and Sanne decided it stays out until there is a compelling reason, and even then limited in some way (PR #2590).
The docs page sends the person to a fork made in the browser and does not mention the permission.
A token that verified asks which email the agent's commits carry: GitHub's private address, `<id>+<login>@users.noreply.github.com`, or the account's primary one, Enter taking the private one.
With no primary address to read, the private one is taken without asking, so a token without the email permission no longer asks for another token.
A token that still belongs to the `gh` login is a mistake the guide cannot rule out, so isx names it and asks `Use it anyway?` before the email question (#2544).
No, Enter included, goes back to the token prompt, and `isx account add github` asks the same.
The two logins are compared without case, as GitHub compares them; without a signed-in `gh`, the step has nothing to compare with and does not ask.
A namespace that already holds accounts, usable or not, gets the full step, which keeps them.

## The first run's words (#2528)

Sanne reviewed the first run screen by screen on a Mac, and the text it prints follows nine rules agreed then (#2528, #2542).
What an agent runs in is an "instance", the noun every isx command names, and the computer is "this Mac" or "this computer" (`Platform.thisComputer`).
The intro's third stage explains the word before any other text uses it.
The first run once said "isx machine", with a closing line bridging to "instance"; Sanne moved it to "instance" on #2673, so a person learns the one word they read in every command afterwards.
What is asked comes before why, a step that starts something says what will happen first, and each answer says what it does.
A step header shows its number once, as `[2/3]`.
Each header after the first also recaps the answers so far, above its title (`InitCommand.Answered`, `recapLine`): "Coding agent", "Its account" and "GitHub", each with a tick and what was chosen, or a hyphen and "left for later" or "none for now".
By the third question a person has scrolled past a token guide and another program's output, and the count alone does not say what was decided.
The account's line names the kind of account set up (Claude subscription, Anthropic API key, Vertex AI, ChatGPT, OpenAI API key, Gemini API key, Google account, IBM Bob API key, or the GitHub login), never a credential, and an answer too long for the box is cut.
The agent's line carries the answer to the agent's own question as the person gave it: the label they picked, "Pi (OpenAI)", or the name they typed.
The account's line goes by the namespace the account step filled, never by what the agent could use, since Pi can use three providers' accounts and the step sets up one; a local provider or another gateway reads "not managed here".
After a skipped GitHub account, the Git identity the person agreed to has a line of its own, "Commits as".
An account saved without a check that passed reads `⚠` and "not checked" after its kind, never a tick (`InitCommand.Mark`, #2587).
That is a key saved unverified because its check could not run or reach the service, or a key whose tool declares no check (`CredentialSetup.savedUnchecked`).
The step's own "unverified" line says so too, but a later question may have pushed it off the screen, and a tick there would claim a check that did not happen.
The closing box does not repeat it: the account is saved and a build uses it, and the step's line already named the command that replaces it.
The recap is the questions' own: it is cleared when they end, so a header the setup shows later has none, and it costs each header two to four lines.
When the questions end, a banner titled "Questions done" shows every answer with its mark, the last one included, which no header showed, and one sentence saying what comes next: isx installs what it needs on the computer, and will then build the template (`printQuestionsDone`).
The sentence, the welcome's second stage and the title of the setup block say "installs what it needs": "sets up this Mac" named nothing that happens to the computer.
Without it the setup's first line, on a Mac the VM starting, followed straight on the last answer, and nothing said the questions were over.
Starting each question on a cleared screen under that recap is an experiment left for later (#2583).
The count is the run's own: before the agent is chosen it counts the questions for the agent offered first, and with none to offer it shows the most a run asks: the agent, its account and GitHub (`InitCommand.questionsFor`).
So the total can drop at the next header and never reads `+`; it grows only when the person turns down the agent offered for one with an account to set up.
After the choice it counts again, so a Copilot run, whose account step is the GitHub question, reads `[2/2]`, and the intro's first stage lists the same questions.
With no agent chosen, the GitHub step and the Git identity question speak of instances, never of "the agent" (`CredentialSetup.noAgent`).
A check that fails is answered with one letter per meaning across the step: `Y` tries again and `s` skips, as in the step's own menu.
Every key the first run accepts is checked before it is saved, or its definition says why it cannot be (#2566).
OpenAI's key is checked with `GET /v1/models`, and a tool's secret with the `check.url` its configuration entry declares (`SecretCheck`), sent with the header its own auth entry for that host injects.
That host must be a literal domain of such an entry, so a check never sends a key where the proxy does not, and `ToolDefValidator` refuses any other.
`SecretCheckTest` holds every built-in secret to a check or a `check.none` reason.
The check always comes from the definition the proxy uses, loaded without the project's `.incus-spawn/tools/` (`CredentialSetup.toolsOf`), since a cloned repository's definition could otherwise name its own host and receive a real key.
A 2xx verifies a key, a 401 rejects it, and so does a 400 that calls it invalid or expired; any other answer, a 403 included, lets the person save it unverified.
`s` after a failed check skips the account and saves nothing of the step.
Claude's and GitHub's steps check their credentials in code; Bob's, Atlassian's and TypeSafe's keys declare `none`, since no documented request checks them.
A pasted key nothing checks (a user's tool that declares no check, or `none`) is reported in one line, `saved on this computer, not checked`, with the command that replaces it (#2528).
Every pasted secret gets a receipt first, `Received N characters`, with its masked ends (`CredentialSetup.received`, #2565).
A secret is not echoed, so the receipt is the only sign that the paste arrived, and it comes before a check that can take a while and before the GitHub step's email question, which is asked ahead of the outcome line.
It carries no tick, which is kept for a credential that was checked, and it costs a second line beside the outcome line.
A ChatGPT sign-in, in the browser or by one-time code, says isx waits while the person signs in, and one that did not finish offers the same `Y` and `s` (`CredentialSetup.signInChatGptInBrowser`, `signInChatGptWithDeviceCode`).
Saving unverified (`u`) is offered only when the check could not run or reach the service (`CredentialSetup.AuthResult.reached`), since a credential the service rejected fails the same way in every instance.
A namespace with a hosted sign-in (Gemini's Google account) offers its kinds as the Claude step does, each with a line under it and "None for now", and offers the hosted kind only to the agents that can use it (`ToolSetup.HostedSignIn.tools`): a first run for Gemini CLI never offers Antigravity CLI's Google sign-in.
No line under a step header, its indent included, is wider than `InitCommand.BOX_WIDTH` columns (.claude/rules/interface-text.md "A line fits its frame"): text built from names breaks through `Lines.wrap`.
The frame is wide enough for the GitHub token prompt to name `c` and Enter on one line, and the box with its borders still fits an 80-column terminal.
What this gives up: in a terminal narrower than the box, every line of the box wraps.
`InitTranscriptsTest` renders every branch of the first run through the terminal's own output, escapes on, and reduces it to what a terminal draws; it writes one transcript per branch to `cli/target/init-transcripts/` and fails a line wider than the frame, or a word of the rule file's "Never" column anywhere in the flow.
The transcripts are how a branch nobody walks at a terminal is read and reviewed.
A branch on a Mac says "this Mac" on any OS that writes it: the test runs it under `Platform.wordedAs`, which changes `Platform.thisComputer` for that run alone and never the platform role (#2588, #1800).
It fails a branch that says the other platform's words, so text that writes "this computer" itself is caught.
Only the host is the test's: what is found, what a check answers, and markers where the plumbing, the build and the branch run.
The whole runs are the exception for the setup (#2588): on Linux with `--no-sudo`, on Linux from a computer with no Incus, and on a Mac, the setup's own steps run.
They run over a host of the test's: its files under a temporary root, its commands recorded and answered as a host that runs them would, and Incus a `FakeIncusDaemon`.
So the block of setup is read and gated like the questions, and each branch writes the host commands it asked for beside its transcript.
What cannot be faked honestly is a marker that names it: sudo's password, systemd or launchd starting the services, and the Mac's VM, whose appliance a first run downloads and boots.
The branches run under `Privilege.forbid()`, so a sudo that escapes the seams fails the transcript instead of running.
Those whole runs, and one whose Incus refuses the DNF cache's volume, also run the real `isx build tpl-agent` (#2588).
It builds `tpl-minimal` and then `tpl-agent` over the same `FakeIncusDaemon`, whose guest answers every command with nothing.
Its downloads come from files of the test's (`OfflineDownloads`), so the base image says it is cached where a first run downloads it, and a marker says so.
The proxy's health check is skipped there, since its service is a marker too.
The third run shows a build that warns: the build goes on without the DNF cache, and its warning is held to the frame like the rest.
The other branches keep a marker for the build, since their build is the same one.
The Mac's build runs in the role of the OS that runs the test: on Linux it is worded as a Mac's, and it takes the Linux path where the build itself reads the platform.

## The continuation under `sg` asks nothing

On a fresh Linux host the first plumbing step adds the user to `incus-admin`, and init runs its command line again under `sg incus-admin` (DESIGN.md "Goals", `InitCommand.continueInGroup`).
The questions came before, so the continuation asks none of them.
What is a setting is in config.yaml by then: the preferred agent, the credential, the GitHub account and the Git identity.
What stores nothing is passed beside `ISX_INIT_CONTINUED`, in `ISX_INIT_ANSWERS` (`InitCommand.FirstRunAnswers`): that the questions were asked, and which were declined, the agent's credential, the GitHub account, the identity and "none for now".
None of them is a secret.
The parent stays alive until the continuation ends, so the downloads it started go on, and the continuation's build waits for a file still downloading under the cache's lock.
The closing offer to open the agent is the continuation's, since it holds the group the branch needs.

## The full walk

The first run left experienced users to find `--all` in `--help`, and `--all` itself still decided three things for them: one agent, the services installed, the example template built.
So the welcome names the full walk above its prompt, where `a` before Enter starts it, and the walk asks those three as well.
The offer costs every first run two lines under the welcome.

The walk's own steps come with the other questions, before the setup, in this order:

1. After the agent's account, which other agents the example template installs (`InitCommand.moreAgentsStep`).
   Each is asked its own question and, when it lacks an account, gets the account step the preferred agent gets, run with that agent in the preferred one's place (`InitCommand.asAgent`).
   An agent whose account is GitHub's leaves it to the GitHub step's logic, as Copilot does when it is the preferred agent.
   The agents are listed after the preferred one in `tpl-agent.yaml` (`ExampleTemplate.More`), which stays the template's `default-action`.
   One template with every agent was chosen over one template per agent: it is one build, and any instance runs any of them.
   It gives up a lean image, since every instance carries all the agents and the template's memory need is their sum.
   The step is not asked over a `tpl-agent` of the person's own, which isx never writes.
2. Credential Setup and the three deferred steps, as `--all` always asked them.
3. Whether to install the services (`InitCommand.servicesQuestionStep`), unless a flag answered or they are installed.
   The setup's service step then installs them or records the answer as declined, and asks nothing.
4. Which template the setup builds first (`InitCommand.firstTemplateStep`): the example, which Enter takes, a trusted template of the person's own, or none for now.
   One of their own is treated as a kept `tpl-agent` is: built as it is, nothing written, its own agent and account gaps in the closing box.
   Its accounts are not asked for, since the choice comes after the account steps; the closing box lists what it lacks.
   The agents added in step 1 were for the example, so one of their own leaves them in no template: the step says so, and the recap marks each as not in that template.
   Asking for the template first would have avoided that, and was not chosen: the question would come before the agent that the example is named for.
   The step is not asked after the services were declined, by the walk's question or by `--no-service`, since nothing is built without the proxy.
   It is not asked either when another command started init (`InitCommand.requireInit`), which builds nothing; the walk's other steps still take effect there.

The recap gives each added agent a line of its own, with its answer and what became of its account, as the preferred agent has.

What these steps decide stores nothing in config.yaml, so the continuation under `sg` gets it in `ISX_INIT_ANSWERS` with the other answers (`InitCommand.walkWords`, `takeWalk`).
`InitTranscriptsTest` holds the walk's screens to the frame and the vocabulary in its `41` to `47` branches.

## Nothing is taken from experienced users

The first run gets shorter, and isx does not get smaller.

- Every step a first run leaves out runs by name, `isx init agent | credentials | search-paths | code-directories | mcp | podman`, and is in the menu of a later run (#2407), `podman` only on a host it concerns (below).
- `agent` is in that menu too, though a first run asks it (#3604).
  A host can complete init without a `tpl-agent`: init ran without a terminal, the person chose no agent, or deleted the file.
  The workshop and the closing box then name `isx init agent`, which asks the first run's agent and account questions and writes the template (`InitCommand.setUpAgentTemplate`).
  A plain `isx init` does not ask by itself, since a person may have no `tpl-agent` on purpose.
  The step does not build, so it needs neither Incus nor the proxy, and it does not ask for a GitHub account, which `credentials` sets up.
  What this gives up: the person runs `isx build tpl-agent`, or lets the workshop offer it.
  It is not a step of `--plan`, since a run of init does not take it on such a host, and `isx doctor` does not note it.
  Without a terminal the closing box still links the Quick Start, since nobody can answer the step there.
- `isx init --all` asks every step in turn, those left out included, on a first run or a later one.
  They are asked with the first run's questions, before the plumbing, so DNS still follows the search paths.
  "The full walk" says what it asks beyond them.
- `podman` is asked on a first run only where the host restricts user namespaces, as one question beside the others, and the setup acts on the answer, since lifting the restriction needs the run's sudo (#3010).
  Under `--no-sudo` it is not asked, and the setup names the step.
  A later run's menu, the walk and `--plan` list it only on such a host, or where isx lifted the restriction (`HostSetup.podmanStepApplies`): elsewhere it only says there is nothing to do, which reads as a step the person missed.
  What this gives up: on other hosts only `isx init podman` confirms that Podman can run, and `--plan` has no record of the step.
  In a container whose outer host has the restriction on, only `isx doctor` and that command say so.
- The flags that answer init's questions stay; in a first run, a step whose answer flag is given runs with that answer.
- The completion message names `isx init`, whose menu lists each deferred step that concerns the host.
- A later run's closing box reads whether any template is built, in one listing (`InitCommand.anyTemplateBuilt`) (#2598).
  When one is, it lists only what is left on the host: the services to start, the credential gaps, a branch and the TUI.
  The way to a first agent comes back only when no template is built, or when the listing cannot be read.
- `InitFirstRunTest#everyStepIsInTheFirstRunOrInTheMenu` holds that every step `isx init --plan` lists, on Linux and on macOS, is in the first run or in the menu, so a step cannot be dropped from both.

## A reset keeps what a person wrote (#2666)

A reset or a clean of the configuration never deletes a person's own files, and what it does delete can be recovered.
`isx init` offers `~/.config/incus-spawn/incus-spawn-templates` as the place for the templates checkout, and `--fork-templates` takes it without asking.
`isx reset`, `isx clean config` and `isx clean all` deleted `~/.config/incus-spawn` whole.
The plan showed that directory as one line, so a person who reset to repair a failed install lost templates they had not committed.

Two rules decide what stays (`KeptPaths`).
A directory that `searchPaths` in `config.yaml` names stays, wherever it lies in the directories being removed.
A Git checkout in the config directory stays, whether or not a search path names it.
The second rule is what makes a second reset safe for a checkout: the first one deleted `config.yaml`, so nothing names the search paths any more, but the checkout is still found on disk.
A search path that is not a Git checkout has no such protection: once `config.yaml` is gone nothing names it, so a later reset deletes it and it is only in that reset's archive.
With `--no-backup` on that later reset it is lost, which is accepted, since the flag is asked for by name and init's default path is a checkout.
Writing the kept search paths to a new `config.yaml` would close this, but init would then take the host for a configured one and present itself as a repair.
It stops at the config directory because isx prepares Git repositories of its own in the cache, which a clean is there to delete.
A search path is compared by its real path, so one spelled through a symlink, such as `/home` on a host whose home is `/var/home`, is kept all the same.
A `config.yaml` that cannot be read leaves the search paths unknown: the plan warns that only Git checkouts are kept, and the archive still holds the rest.
The config directory itself is never kept, even when it is a checkout or a search path, since a reset has to remove the configuration.

Everything else in the config directory is deleted as before, hand-written definitions under `images/` and `tools/` included.
So before anything is deleted, what will be deleted from the config directory is archived (`ConfigBackup`).
The archive goes to the directory the command runs in, as `isx-config-backup-<date>-<time>.tar.gz`.
It is written and then read back before the first delete, and a failure of either stops the command with nothing removed: a full disk passes a check that the directory is writeable.
In a reset this happens before the first instance is destroyed.
What is kept is left out of it, so a templates checkout with its history does not go into every archive.
`tar` writes it, since the JDK's zip keeps neither the mode of a key nor a symlink.
`tar` fills a scratch file beside it, named after it with a `.partial` ending, and `HostFile` syncs that file and links it into place, never over a file (design/host-files.md "A file made once takes `createOnce`").
So the backup's name never holds half an archive, and a power loss after the deletes still leaves the backup on the disk.
The scratch file is the backup itself under another name, never copied, so the archive is on the disk once and a kill leaves no hidden copy of it.

The archive holds every credential of the config directory: the API keys, the CA key, the SSH keys and the session tokens.
This is what the design gives up: after a reset the credentials are no longer gone from the disk, and the file lies wherever the person stood.
So it is created for its owner alone, it never replaces a file, the plan says that it holds credentials and is the person's to delete, and a working directory inside a Git checkout gets a warning not to commit it.
With `--no-backup` the command does not write the archive.
`--skip-confirmation` only answers the question, so a scripted reset is as safe as one a person confirms.
`tar` reports a file that changed while it was read, such as a certificate the proxy wrote, with exit status 1; the archive is accepted then, since it still reads back whole.
A working directory that is itself being deleted, or that cannot be written to, stops the command before it asks.

Init's default clone path stays where it is.
Moving it would not help an install that already has the checkout there, and one directory to look in is simpler for a person.
A reset followed by `isx init` finds the kept checkout at that path and adds it to the search paths again.

`uninstall.sh --purge` keeps the Git checkouts in the config directory and does not write an archive: a script cannot read the search paths, and `--purge` is asked for by name.
Its plan names each checkout it keeps before it asks (#2685).

## Incus gets virtiofsd on a host that can run VMs (#3480)

Incus gives a VM its disk devices through virtiofsd, and without it falls back to 9p, which cannot be hot-plugged.
A VM build adds its downloads and host directories to a running VM, so every VM build failed on a host without it.
Fedora's `incus` package does not pull it in.
The Incus step installs `virtiofsd` on a Linux host with `/dev/kvm` where Incus finds none (`HostSetup.lacksVirtiofsd`), without a question, like the dependencies.
On apt it falls back to `qemu-system-common`, which ships it on releases older than the standalone package, as `scripts/local-incus.sh` does.
Incus looks for it only as it starts, so the step then restarts the Incus service, which leaves its instances running.
Without a package manager isx knows, the run warns and the plan only notes the package, so `--no-sudo` hands no script a change it cannot make.
`isx doctor` warns when it is missing on a host with KVM, and a VM build that fails on it says what to install instead of showing the VM's state.
When Incus refuses virtiofsd on a host that has it, the build adds a restart of Incus to its error, for an Incus started before the install.
What this gives up: a host that never runs a VM still gets one more package.

## VS Code on WSL

Windows SSH cannot read the SSH aliases isx maintains in the WSL distribution.
The first VS Code action on WSL asks which profile to use, so people who never open the editor get no extra question during host setup.
The shell menu shares the terminal with the running guest and directs users to `isx setup` when a choice is needed.
The dedicated profile uses a separate VS Code user-data directory, so its SSH setting applies only when isx opens an instance.
On WSL that directory and the SSH command live under Windows LocalAppData, with one directory per Linux account in each distribution.
A WSL import can carry a saved choice from another distribution or account, so the next interactive launch offers the choice again.
The bridge runs SSH as the account that selected the profile and waits for Windows to reach the forwarded port before passing the bootstrap output to VS Code.
The TUI offers a terminal hyperlink only when Windows or the desktop can open the selected profile from the URI alone.
Setup writes the bridge durably because VS Code needs it on every dedicated launch.
Both profiles use the Windows CLI to list extensions and open the folder, with a user-data directory argument only for the dedicated profile.
The usual profile can also open through the desktop URL handler if the CLI cannot start.
The `code` shell script can delegate both operations to the WSL extension, which can read the extensions installed in Linux.
Setup allows 15 seconds for PowerShell to start and reads the Windows profile path from standard output so warnings stay out of it.
Only a successful extension listing can show that Remote - SSH is missing.
