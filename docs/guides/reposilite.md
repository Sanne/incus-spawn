---
title: Use Reposilite as a Maven mirror for sandboxes
description: Keep Maven and Gradle dependencies on a Reposilite server you run, so Maven Central is asked once and every isx instance builds from that shared copy.
---

# Use Reposilite as a Maven mirror for isx instances

This guide takes you from an installed isx and a running Reposilite to a cold build whose dependencies came from your server.
Your instances then share one copy of each artifact, and Maven Central is asked once.
If the server is down, builds go to Central and still succeed.

## Before you start

You need isx installed and set up with `isx init`: the [Quick Start](../../README.md#quick-start) covers both.
You also need [Reposilite](https://reposilite.com) running where your host reaches it.
To try it on your host, start it with one command:

```shell
podman run -it -p 127.0.0.1:8080:8080 -e REPOSILITE_OPTS='--token admin:secret' dzikoysk/reposilite:latest
```

That serves Reposilite at `http://localhost:8080`, and its dashboard takes the name `admin` and the secret `secret`.

Use that command for a quick experiment only.
It is not secure: anyone on this host can sign in with that secret, though `127.0.0.1` keeps other machines off the port.
It keeps its data with that container alone: a new container does not start with that data.
Reposilite's own guides cover both: [Tokens](https://reposilite.com/guide/tokens) for access and [Docker](https://reposilite.com/guide/docker) for storage.

A server on another machine is best served over HTTPS, with a certificate from a CA your host trusts, as [Who confirms what](#who-confirms-what) explains.
Reposilite's [SSL](https://reposilite.com/guide/ssl) guide covers serving over HTTPS.

## Set up a repository that proxies Central

In Reposilite's dashboard, create a repository named `central`.
Add `https://repo.maven.apache.org/maven2` as its mirrored repository, and turn `Store` on, so Reposilite keeps what it fetches.
Without `Store`, the server asks Central every time and shares nothing.

Reposilite now serves Central at `http://localhost:8080/central/`, or at a URL such as `https://nas:8443/central/` on another machine.
Open `http://localhost:8080/central/org/apache/maven/maven-core/3.9.9/maven-core-3.9.9.pom.sha1` in a browser to check that it answers.

## Name it in config.yaml

Add the mirror to `~/.config/incus-spawn/config.yaml`.
Central has two host names that the proxy caches, so give one entry for each:

```yaml
maven-mirrors:
  - repository: https://repo.maven.apache.org/maven2/
    mirror: http://localhost:8080/central/
  - repository: https://repo1.maven.org/maven2/
    mirror: http://localhost:8080/central/
```

The mirror may use any port and plain `http`, and its host may be a single name such as `nas`.
[A mirror for a Maven repository](../CONFIGURATION.md#a-mirror-for-a-maven-repository) lists what isx refuses.
Check the file:

```shell
isx validate ~/.config/incus-spawn/config.yaml
```

The proxy picks the change up by itself.

## Check that it works

Ask isx to try the mirror:

```shell
isx doctor
```

It reports `Maven mirror ... serves ...` when the mirror answers, and warns when it does not.

Then run a build whose dependencies the proxy has not cached, in any instance, and follow the proxy log in another terminal:

```shell
isx proxy logs
```

Each artifact taken from your server appears as `Fetching ... from its mirror`.
An artifact your host's own `~/.m2/repository` holds comes from there instead, so it does not appear.

Run the same build again in a new instance, since in the same one Maven's local repository answers and the proxy is not asked.
It is faster, because the proxy's own cache now serves it and your server is not asked.

## When the mirror is down

The proxy then asks Maven Central, so the build still succeeds.
One `5xx` answer, or a mirror that does not answer, rests the mirror for 30 seconds before the proxy asks it again.
`isx doctor` warns while the mirror is down.

## Who confirms what

The proxy still has Central confirm each mirrored copy the next time a build uses it, and drops a copy Central disagrees with.
Your server saves downloads, but does not decide what a build gets once it has been used.

The proxy's design page gives [the reasoning](../../design/proxy.md).

The mirror's operator is trusted for the build that first fetches an artifact, as [the configuration reference](../CONFIGURATION.md#a-mirror-for-a-maven-repository) says.
Over plain `http` to another machine, so is every network between your host and that machine, which is why HTTPS is the better choice there.
