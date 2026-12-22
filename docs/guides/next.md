---
title: What to set up next for sandboxed coding agents
description: After isx init, choose what to set up next: a template for your project, more agents, a tool that runs agents in parallel, your IDE, Git remotes and caches.
---

# What to do next after isx init

`isx init` leaves you with one template, and an agent you can open in an instance of its own.
This page lists what people set up next, each with the guide or the reference section that covers it.
None of it is required, and you can take the sections in any order.

## Give the agent your project

The template `isx init` wrote holds your agent and nothing of your code.

- Add your project's packages and a clone of its code: [Write an isx template for your project](project-template.md).
- Or let your agent write that template with you, in an instance, and review what it proposes: [Let your agent write an isx template](workshop.md).
- Give the agent a task and take its work back: [Run Claude Code in an isx sandbox](claude-code.md) or [Run Codex CLI in an isx sandbox](codex-cli.md).
- Read a real project's template: [Contribute to Quarkus from an isx sandbox](contribute-to-quarkus.md).

## Add agents and accounts

`isx init` set up one agent and its account, and isx can hold more of both.

- Add an account for another agent, or a second account for the same one, with [`isx account add`](../CLI.md#isx-account).
- Find each agent's template entry and parameters on the [Agents](../AGENTS.md) page.
- Keep one client's work on that client's accounts: [Credential accounts](../CONFIGURATION.md#credential-accounts).
- Choose how a separate GitHub account for the agent reaches your repositories: [GitHub accounts for agents](../GITHUB.md).

## Run several agents at once

Each `isx branch` makes an instance of its own, so several agents can work at the same time.
The tools below help you start them, watch them and return to them.
isx works with each of these tools and recommends none over the others, so the table is in alphabetical order.

| Tool | What it gives you | Where to start |
|------|-------------------|----------------|
| herdr | Agents in terminal workspaces, with each instance added to herdr and to its core, `hc`, as a machine | [Use herdr with isx sandboxes](herdr.md) |
| Orca | Each Orca workspace in an instance, created and destroyed with it | [Run Orca workspaces in isx sandboxes](orca.md) |
| Rex | A terminal multiplexer on your host that reaches a session in each instance | [Rex](../INTEGRATIONS.md#rex) |
| tmux | Sessions inside the instance that outlive your terminal | [Sessions in tmux](../TOOLS.md#sessions-in-tmux) |
| zmx | A session in the instance that outlives your terminal | [Keep agent sessions alive with zmx and isx](zmx.md) |

A tool that is not in the table can still drive isx: [Driving isx from other tools](../INTEGRATIONS.md) says what isx needs from it.

isx has two ways of its own to work with several agents:

- Run `isx` with no arguments for the interactive view of your templates and instances, and [`isx overview`](../CLI.md#isx-overview) for what each instance did.
- Let a coding agent on your host hand tasks to agents in instances: [Delegate tasks from Claude Code to agents in isx sandboxes](delegate-over-mcp.md).

## Work in your IDE

VS Code and JetBrains IntelliJ can open a project that lives in an instance.
The IDE's window runs on your host, and its indexing, builds and terminals run in the instance.

- Set up VS Code: [VS Code (Remote SSH)](../TOOLS.md#vs-code-remote-ssh).
- Set up IntelliJ: [JetBrains IntelliJ (Gateway)](../TOOLS.md#jetbrains-intellij-gateway).
- Read why isx does not mount a host directory read-write for your IDE: [FAQ](../FAQ.md#why-cant-i-mount-a-host-directory-read-write-to-follow-agent-work-in-my-ide).

## Move work with Git

An agent's work reaches your host as commits, which you fetch with plain Git.

- Fetch, review and take the commits: [Review and take an agent's commits from an isx sandbox](agent-commits.md).
- Have isx add a Git remote for each instance to your own checkouts: [Automatic remotes](../../README.md#automatic-remotes).
- Make a template's clones faster by reading from your host checkouts: [Git cache](../CONFIGURATION.md#git-cache).

`isx init code-directories` tells isx where your repositories are, which the last two need.

## Make builds faster with caches

The proxy on your host caches what instances download, and every instance shares that cache.

- See what isx caches with no setup: [Caching](../CONFIGURATION.md#caching).
- Serve Maven and Gradle dependencies from a server you run: [Use Reposilite as a Maven mirror for isx instances](reposilite.md).
- Cache a private or additional Maven repository: [More Maven repositories](../CONFIGURATION.md#more-maven-repositories).
- Cache the downloads of GitHub Actions jobs: [Run a self-hosted GitHub Actions runner in an isx sandbox](github-actions-runner.md).
- Cache downloads from another HTTPS domain: [A cache for any HTTPS domain](../CONFIGURATION.md#a-cache-for-any-https-domain).

## Check and change the setup

Run `isx init` again at any time: it repairs what is missing, and lists the steps the first run left for later.
`isx init --all` asks every step in turn, more agents and the template to build included: [Every step](../CLI.md#every-step).
Each of those steps also runs by name, as [`isx init`](../CLI.md#one-step-by-name) describes.
[`isx doctor`](../CLI.md#isx-doctor) checks the host and says how to fix what it finds.
