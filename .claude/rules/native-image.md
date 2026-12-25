---
paths:
  - "common/src/main/java/dev/incusspawn/graal/**"
  - "common/src/main/java/dev/incusspawn/Environment.java"
  - "common/src/main/java/dev/incusspawn/RuntimeConstants.java"
  - "common/src/main/java/dev/incusspawn/Platform.java"
  - "cli/src/main/java/dev/incusspawn/RuntimeServices.java"
  - "cli/src/main/resources-filtered/application.properties"
  - "proxy/src/main/resources-filtered/application.properties"
  - "cli/pom.xml"
  - "proxy/pom.xml"
  - "install.sh"
  - "common/src/main/java/dev/incusspawn/util/VirtualThreadPollers.java"
  - "common/src/main/java/dev/incusspawn/util/LogHostName.java"
  - "scripts/native-log-check/**"
  - "cli/src/main/java/dev/incusspawn/IncusSpawn.java"
  - "proxy/src/main/java/dev/incusspawn/proxy/ProxyMain.java"
---

# Native Image: Build-Time Initialization

Quarkus initializes application classes **at image-build time** unless they are named in `--initialize-at-run-time`.
Everything reachable from a static initializer is therefore constructed by the *builder* and snapshotted into the image heap, fields and all.
On Linux the builder is **root inside the GraalVM builder container** (`install.sh` runs native-image through docker/podman, where `$HOME=/root`), so a field holding an `Environment` path freezes `/root/...` into the binary and every user's run then fails on a directory they cannot even stat.

**Two classes may hold host-derived state, and both are on the flag:**

- `RuntimeConstants` (`common`) — `DOWNLOAD_CACHE_DIR` and `SKILLS_CACHE_DIR`.
- `RuntimeServices` (`cli`) — lazily resolved Incus client, background tasks, lock manager, tool-def loader (keep lazy fields directly on `RuntimeServices`, never in undeferred inner holder classes).

`Environment` is on the list too and stays **method-based** on purpose: that is what lets tests point `user.home` at a temp dir.
`Platform` is deliberately *not* on it — its `os.name` lookup is meant to be constant-folded so platform branches die at build time.
`NativeImageInitializationTest` fails if it is listed: deferred, it would read `os.name` when the binary runs, where `-Dos.name` sets it.
An `os.name` claiming macOS stands only where `/System/Library/CoreServices/SystemVersion.plist` exists and `/proc/sys/kernel/ostype` is not Linux (otherwise Linux, or isx refuses to start), so `-Dos.name` or `JAVA_TOOL_OPTIONS` cannot put the released uber-jars in macOS's role either (#1800).

Anywhere else: call `Environment` or `CpuInfo` at run time, never in a static initializer (including integer counts such as `CpuInfo.logicalCores()`, which `BakedHostStateFeature` does not catch).
Pure host-independent metadata (`ToolDefLoader.CDI_TOOLS`, built-in `tools/*.yaml` and `images/*.yaml` prototypes, static `ProxyDef` / `ParameterDef` / `ActionEntry` definitions) stays build-time initialized, with host-dependent objects such as `DownloadCache` constructed lazily only when needed.

**Deferring the class that resolves host state is not enough.**
GraalVM does not reject a build-time initializer that touches a run-time-initialized class.
It initializes it early and folds the value, silently (design/native-image.md "Build-time initialization must not capture host paths").
Any static holder that captures host state has to be deferred too.

The flag is declared **once per module**, in its `resources-filtered/application.properties`.
Arguments only one platform takes come in through placeholders the list includes, empty by default and set by a pom profile: `svm.target.name.args` (`-Dsvm.targetName=Linux`, from an `<os><name>linux</name></os>` profile, in both modules), `macos.min.args` (the `-mmacosx-version-min` linker option for the root pom's `macos.deployment.target`, from its `<os><family>mac</family></os>` profile, in both modules), the CLI's `macos.plist.args` (the Info.plist linker options, from `macos-native`), and the proxy's `proxy.native.heap.args` (`-R:MaxHeapSize=` with `proxy.native.max.heap`, from `linux-g1`).
`native.pgo.args`, in both modules, is set by the `pgo` profile (`-Dnative.pgo=<dir>`, an absolute path: `--pgo=<dir>/<module>.iprof.gz` and `-H:+PGOPrintProfileQuality`, unlocked as an experimental option, the CLI at `-O3`) and the `pgo-instrument` profile (`-Dnative.pgo.instrument`: `--pgo-instrument` and `-H:+ParseRuntimeOptions`).
It comes last in the list, so the instrumented build's `-H:+ParseRuntimeOptions` overrides the list's `-H:-ParseRuntimeOptions` (design/native-image.md "Profile-guided optimization").
A pom must never redefine `quarkus.native.additional-build-args` itself: a pom property overrides `application.properties`, so the copy would be the only list that platform builds with, and no build elsewhere exercises it.
The CLI's `macos-native` profile had such a copy, and it drifted — macOS release builds kept `-R:MaxRAM=128m` after Linux moved to 512m, and ignored `-Dnative.optimization` (#489).
`NativeImageInitializationTest` (in `cli`) parses both lists and asserts each defers the right classes, registers its guards *and* passes no `-E` environment variable to the builder.
It fails if any pom (root included) defines the list, or if a list drops a placeholder it must carry — so drift fails `mvn test` rather than shipping.
How it reads the initialization lists, placeholder values included, is in design/native-image.md "Build-time initialization must not capture host paths".
A new class that reads a class-path resource in its static initializer is added to the test's `READS_RESOURCES_IN_THE_BUILDER` with the resources it reads (same section).

## Build-time guards (`graal/`)

Registered via `--features=` in both modules' `application.properties`, comma-escaped as `\\,` so Quarkus does not split the argument:

- **`BakedHostStateFeature`** — registers an object replacer and aborts the build if any `String`, `Path`, `File`, `URI` or `URL` in the image heap trips one of four checks, or if the heap holds a live instance of a type listed in `FORBIDDEN_HEAP_TYPES` (design/native-image.md "Build-time initialization must not capture host paths").
  A new class that holds host state at run time, such as a client or a loaded config, is added to that list.
  The four checks:
  - **Canaries.**
    Before analysis (and so before build-time class initialization) it sets the builder's `user.home` and `user.name` to values carrying a random name; a constant containing one was derived at build time.
    Exact whoever builds and wherever.
    It is what catches the regression that shipped: verified by dropping `RuntimeConstants` from the flag (reports the download and skills caches as both `String` and `UnixPath`) and by a build-time `System.getProperty("user.name")`.
  - **The builder's real home** (`user.home` before the swap, and `$HOME`, which survives `native-image`'s environment sanitization) and anything under it, embedded in a longer string included — catching what never reads the property during analysis: values Quarkus recorded in the Maven JVM, `getenv("HOME")`, JDK internals that cached `user.home` at startup.
    **Disabled, with a loud notice, when the builder's home is `GUEST_HOME` (`/home/agentuser`)**: building inside an isx instance would otherwise flag every guest-path literal the tool setups write into instances (issue #708).
    The canaries and `RuntimeOnly` call-site traps still run there.
  - **The builder's `user.dir`** (real value — the builder resolves relative paths against it; it is the `target/` source-jar directory, which no literal matches).
  - **Credentials in the builder's environment**, by name (`SecretRedactor.looksSecret`) or shape (`SecretRedactor.hasSecretShape`); the report names the variable and withholds the value.
    Normally inert: `native-image` gives the builder only `HOME`, `LANG`, `PATH`, `PWD` (measured), so a build-time `getenv` of a token returns null.
    That sanitization is the real protection, and `NativeImageInitializationTest` keeps it by failing on any `-E<name>` pass-through.
    `sun.nio.fs.UnixPath` stores bytes and materializes its `String` lazily, which is why `Path` is checked as well as `String`.
- **`ReachabilityGuardFeature`** aborts the build when a method or class that must be pruned is reachable after analysis: the other OS's code, the other binary's, and on Linux the `uname()` behind `os.name`.
  Its list in the class is the only one; when a change makes something unreachable on purpose, add it there (design/native-image.md "Build-time initialization must not capture host paths").
  A library class it names must also be resolved by a test whose class path holds that library: `ReachabilityGuardFeatureTest` in `common`, or `ReachabilityGuardCliClassesTest` in `cli` for a CLI dependency such as tamboui.
  The build fails when it cannot find an isx class or a tamboui class the guard names, since a rename would leave the check with nothing to look at.
  It reports only a class that may be absent by design, ArC's or the JDK's, as `not on the class path`, and does not check it (design/native-image.md "Build-time initialization must not capture host paths").
- **`PlatformRoleFeature`** — aborts the build unless `Platform.isMacOS()` and `isLinux()` match the image's target OS (`org.graalvm.nativeimage.Platform`).
  The role decides whether the proxy keeps the Linux address check, so a Linux binary in macOS's role would drop it (#1800).
  It catches an `os.name` given to the builder and a `Platform` other than the one compiled from `common`, such as the macOS-role test build's.

All three features print a `[isx-…-guard]` report to stderr during the build; check it when touching one.

A method that reads host state other than a path, such as the CPU count or the host's RAM, calls `RuntimeOnly.requireRuntime` first, as `Environment`, `CpuInfo`, `ResourceLimits` and `SpawnConfig.load()` do (design/native-image.md "Build-time initialization must not capture host paths").

Linux CI (`build-native-cli`) also runs `scripts/check-native-binary.sh` on the built CLI, which fails when a short command touches the builder's paths or calls `uname()`.
Run it after a change to what those commands read at startup, with `REQUIRE_STRACE=1` as CI does, since without `strace` it skips those checks.

## Java deserialization stays out (#458)

Both lists pass `-H:AbortOnMethodReachable=java.io.ObjectInputStream.readObject0`, inside the `UnlockExperimentalVMOptions` pair, and `NativeImageInitializationTest` fails if either drops it.
A native build that fails on it has a new path to the JDK's object reader: read the `reports/trace_methods_*.txt` it names, and cut the path with a substitution (`NativeImageSubstitutions` in `common` for the JDK, `VertxDeserializationSubstitutions` in `proxy` for Vert.x), never by dropping the gate.
Do not gate on the type instead: `-H:AbortOnTypeReachable=java.io.ObjectInputStream` fails for a hello world on GraalVM 25, through query metadata that compiles no code (design/native-image.md "Java deserialization is not compiled in").

## Regular expressions are constants

Every regex in `main` is a `static final Pattern`, so a build-time-initialized class carries it compiled in the image heap (#1929).
Never call `String.matches`, `replaceAll`, `replaceFirst` or a regex `split` with a pattern; use the constant's `matcher(...)` or `split(...)`.
`PatternConstantGateTest` fails otherwise, unless the line says `// regex at run time: <why>`.

## Socket wakeups come from platform threads (#2129)

`IncusSpawn.main` and `ProxyMain.main` first call `VirtualThreadPollers.usePlatformThreads()`, which sets `jdk.pollerMode=1` (`SYSTEM_THREADS`) unless a mode was set already.
The JDK's `sun.nio.ch.Poller` reads it once, when the first virtual thread waits on a socket, a pipe or a selector, so a new entry point calls it before anything else.
In mode 1 platform `Read-Poller` and `Write-Poller` threads unpark a waiting reader, without the virtual sub-pollers of the Linux default (design/native-image.md "Socket wakeups come from platform threads").
In a native image a sub-poller started during `Poller`'s static initializer can lose its wakeup for good: the class-initialization wait parks through `LockSupport` and spends the permit the master poller's unpark set.
`VirtualThreadPollersTest` checks the mode in a JVM of its own.

## Log records never look up the host name (#3030)

Keep `quarkus.log.min-level=WARN` in the CLI's `application.properties`: it is read when the image is built, and without it the JDK logs a DEBUG event whenever isx parses a certificate.
Each entry point calls `LogHostName.set()` before it starts any virtual thread, and a new entry point does too: in `IncusSpawn.main`, and in `ProxyMain.main` before `Quarkus.run`.
Without either, the first log record made on a virtual thread fails `HostName`'s initialization in a native image, and every record after it throws into the code that logged; `isx mcp` handles every tool call on a virtual thread (design/native-image.md "Log records never look up the host name").
`isx-integration-tests-native` runs `.github/scripts/test-mcp-delegate.sh`, and `build-native-cli` runs `scripts/native-log-check/native-log-check.sh`, which needs the failure without the call and its absence with it.

## The default locale is `Locale.ROOT` (#3631)

`IncusSpawn.main` and `ProxyMain.main` set it before anything else, and a new entry point does too, or the user's locale changes scripts and keys that programs read (design/native-image.md "The user's locale does not change what isx writes").
