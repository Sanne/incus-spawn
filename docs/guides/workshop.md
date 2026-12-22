---
title: Let your coding agent write your sandbox template
description: Have your coding agent work out what your project needs, try it in a sandbox and propose an isx template, which you review on your host before it is saved.
---

# Let your agent write an isx template

A template for your project needs the right packages, tools and setup commands, and your agent can work them out for you.
`isx workshop` runs the agent in an instance of its own, where it tries what your project needs and proposes template files.
None of them changes your templates until you approve it on your host.

## Before you start

You need isx set up with `isx init`, which built `tpl-agent` with your agent: the [Quick Start](../../README.md#quick-start) covers both.
The workshop runs Claude Code, Codex, Pi, opencode or Antigravity CLI.

To write the template yourself instead, follow [Write an isx template for your project](project-template.md).

## Start the workshop

Run it in your checkout of the project:

```shell
cd ~/my-app
isx workshop
```

isx asks two questions before the agent starts:

1. What may the agent read of your own templates and tools?
   Enter shows it only the ones built into isx, and it can ask you for more later.
2. What should the workshop work on?
   Enter takes the first choice: a fresh clone of your checkout's remote, or a copy of its commits when it has no remote isx can clone.

The agent does not see your uncommitted changes, whichever you choose.
A clone of the remote also leaves out the commits you have not pushed.
To start from a repository you have not cloned, pass its URL with `--repo`, and [`isx workshop`](../CLI.md#isx-workshop) describes every option.

## Tell the agent what you need

The agent opens in a new instance, reads its instructions and asks what the template is for.
Antigravity CLI starts without a first message, so isx prints the line to give it.

Say what you want to do in the instances you will branch, and what to call the template:

```text
I want instances that build and test this project. Call the template tpl-my-app.
```

isx tells the agent to read the project's build files, and to try the packages and setup commands in its instance, before it proposes the template.
You can ask it to change a proposal for as long as you like.

## Answer its read requests

If the agent tries to read one of your own templates or tools that you did not share, isx refuses and records a request for you to answer.
Leave the agent open, and answer from another terminal on your host:

```shell
isx workshop review
```

You allow that file, allow every template and tool file of yours, or deny the request.
An agent that is waiting for your answer goes on by itself.
If it has stopped instead, tell it to continue.

You can also exit the agent and answer in the same terminal.
When nothing else waits for you, isx then takes you back to the conversation.

## Review what it proposed

Exit the agent when it says the template is ready.
The review opens in the same terminal, with each proposed file, what it changes and what it reaches on your host.
Read any line under "Host reach" with care: it names something of your host that instances of the template can use.

Below the files, isx asks what to do with them:

```
a  Apply the files and build their templates
s  Save the files only, without building
p  Pick the files to apply
e  Edit a file in your editor
d  Discard the proposals
r  Return to the workshop
```

- To have the agent change something, press `r`, tell it what, and exit again for a new review.
- To take the template, press `a`: isx saves the file and builds the template.
- To decide later, press Enter: the proposals stay staged, which means they wait on your host, and `isx workshop review` shows them again.

A proposed tool that uses your credentials gets a question of its own, which names the domains and the accounts.
Enter declines it, and isx then saves none of the files.

If the build fails, isx offers to return to the agent, and to give it the failure report once you have looked at it.
The saved file is now one of your own templates, so expect a read request before the agent can change it, unless you let the agent read your files whole.

If you apply or save everything in the review that opens when you exit the agent, and no build fails, isx destroys the workshop's instance, and the conversation with it.

## Branch a machine from it

When the workshop ends, isx prints the command that tries the new template:

```shell
isx branch my-app-1 --from tpl-my-app
```

If you saved the template without building it, isx prints the `isx build` command to run first.

## Check that it worked

`isx templates list` shows `tpl-my-app` on your host.
In a shell in the new machine, from `isx shell my-app-1`, run your project's own build or test command.
It should pass without installing anything first.
If the template does not clone your project, put your code in that machine first.

If something is missing and the template includes your agent, run the agent in a fresh copy of the template, where it can meet the problem itself:

```shell
isx workshop tpl-my-app --from tpl-my-app
```

If the template has no agent, `isx workshop tpl-my-app` starts the workshop from `tpl-agent` instead.
Either way, the agent may read your current file, since you named it.

## Keep the workshop for later

To stop before the template is ready, exit the agent and keep the instance.
isx offers that when nothing waits for review, and when you leave proposals waiting.

It then prints three commands with the name of your workshop, to go back to the agent, review its proposals and end it.
The first one continues the conversation, and the review opens again when you exit the agent:

```shell
isx workshop --resume workshop-7147cfe2
```

The same command brings back a workshop whose terminal you closed.
If you no longer have the name, `isx workshop list` shows every workshop on your host.

The command that ends it destroys the instance and removes the proposals you did not apply.
Run it also after you apply the files with `isx workshop review`, because that review leaves the instance running.

## Have the agent build the template first

By default the agent tries packages and commands one by one, and the first full build is the one on your host.
With `--verify-builds`, the agent can build the template and branch from it inside the workshop, and isx tells it to do so before it proposes the file:

```shell
isx workshop --verify-builds
```

This workshop runs in a VM with an isx of its own, so it needs a Linux host with KVM, and does not work on macOS.
The VM comes from a template of its own, `tpl-workshop-vm`.
The first time, isx offers to write and build it, which takes a few minutes: answer `y`.

The agent's first build downloads a base image inside the VM, so expect it to take minutes too.
[isx in an instance](../TOOLS.md#isx-in-an-instance-nested-isx) says what that isx can use.

## Next steps

- Give the agent its work: [Run Claude Code in an isx sandbox](claude-code.md) or [Run Codex CLI in an isx sandbox](codex-cli.md) goes from a template to a task.
- Have new templates saved in a Git checkout you share: [Where the workshop saves new files](../CONFIGURATION.md#where-the-workshop-saves-new-files).
- Learn the fields the agent used: [Image schema fields](../TEMPLATES.md#image-schema-fields).
