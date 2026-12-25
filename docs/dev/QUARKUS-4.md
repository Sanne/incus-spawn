# Quarkus 4

This is the record of moving incus-spawn from Quarkus 3.40.1.1 to Quarkus 4.0.0.
The port was first made on Beta2 and then moved to Beta3, CR1 and the final 4.0.0; what each release changed is recorded beside each item.
We are Quarkus maintainers, and we use this project to validate Quarkus 4 on a real application before it ships.
So we treat each prerelease as a final release: every problem still open is written down here, and the Q-* and V-* items go back upstream.
An item is removed once a release fixes it.

| | Quarkus 3.40.1.1 | Quarkus 4.0.0 |
|---|---|---|
| Vert.x | 4.5.35 | 5.2.3 |
| Netty | 4.1.139 | 4.2.20 |
| Jackson | 2.x, test scope only since jjq (#1263) | 3.1.8 core reaches the proxy through `vertx-core`; no test uses Jackson 2 since #1702 |
| CDI API | `jakarta.enterprise` | `jakarta.cdi` 5.0.0 |
| SmallRye Config | 3.x | 4.2.2 |
| GraalVM minimum | 25.0 | 25.0.4 (Q-12), so no Intel macOS build |

## Landed ahead of the upgrade

These need no Quarkus 4, so they went to `main` on their own:

- #961: a relative redirect resolves against the request's authority, which pins the `authority()` switch.
- #962: `MitmTlsTest`, the SNI lookup off the event loop, and a reload that keeps per-SNI certificates, protocol and ALPN.
- #963: tests for the WebSocket relay's early frames, including the pipelined frame Vert.x 5 drops.
- #964: experimental native-image options locked again after unlocking them.
- #1025: `quarkus-jackson` dropped, since under Quarkus 4 it is the Jackson 3 extension and we never injected its mapper.
- #1669: client pools sized with `PoolOptions`, and `WebSocketClient` for the upstream WebSocket leg.
- #1687: `MitmProxy.mitmServerOptions()`, which `start()` and `reload()` both build from, with the SSL engine on worker threads.

## What the upgrade itself changes

Every remaining change is in the proxy; `common` and `cli` compile and pass unchanged.

- **The WebSocket handshake.** `webSocketHandler` with `setHandshake(Future)` became `webSocketHandshakeHandler(ServerWebSocketHandshake)`.
  The future that waited for the caller's account now ends in `reject(status)` or `accept()`, and the relay is wired once `accept()` succeeds.
  Vert.x 5 leaves a handshake that is neither accepted nor rejected open until the idle timeout, where Vert.x 4 completed it when the handler returned.
  So every path decides it: an unexpected exception rejects with 502, a failed `accept()` is logged, and a failure wiring the relay closes the client with 1011.
  The accepted socket is paused first thing.
  ChatGPT's route (#1332) accepts through `relayWebSocketWith` the same way, and rejects its own refusals.
- **`HttpClientRequest.getHost()/getPort()` became `authority()`.**
  It is the request's own `Host`, never the `setServer()` target, so redirects and download resumes behave as before.
- **`updateSSLOptions` takes `ServerSSLOptions`.**
  `HttpServerOptions.getSslOptions()` returns one, so the reload from `mitmServerOptions()` (#1687) compiles unchanged.
- **`sendHead()` became `writeHead()`** for the 100-continue relay; `sendHead()` is deprecated for removal in Vert.x 6.
- **Test doubles**: `WriteStream.write(Buffer, Handler)` and `end(Handler)` are gone, and `HttpServerRequest.host()` became `authority()`.
- **An unreachable client is closed.**
  Vert.x 5 wraps every `HttpClient` and `WebSocketClient` in a cleanable client, which a cleaner closes once it is unreachable.
  A test that kept no reference to its WebSocket client after `connect()` failed now and then on a loaded runner, when a GC closed it mid-handshake (#2006).
  Every client is now held until it is closed, and `HostRouteProxyTest#aWebSocketIsRefused` forces a GC after its connect.
- **A frame pipelined with the upgrade request closes the connection.**
  The Vert.x 4 proxy relayed such a frame, though RFC 6455 says a client must wait for the 101.
  Vert.x 5.2.2 dropped it and leaked its buffer, and still handed the proxy an accepted socket (V-W1, eclipse-vertx/vert.x#6475).
  Vert.x 5.2.3, in Beta3, releases it and fails `accept()` after the 101 (eclipse-vertx/vert.x#6490), so the proxy dials nothing for that upgrade.
  `WebSocketProxyTest#framePipelinedWithTheUpgradeRequestClosesTheConnectionAndIsNeverDialled` pins that, and fails on Beta2.

## Verification

The final 4.0.0 manages the same Vert.x, Netty, Jackson, SmallRye Config and GraalVM SDK versions as CR1, so the move from CR1 is a version bump with no code change (#2377).
It was checked on Oracle GraalVM 25.0.5.0.3, x86_64, against CR1 at 8b5d05c7:

- **`mvn package`**: all three modules pass: common runs 3613 tests, cli 2934 and the proxy 1171.
- **Native, unprofiled**: both builds are given the same `native-image` arguments, byte for byte.
  The CLI is 40,897,656 bytes against 40,832,120 on CR1, and the proxy 106,892,624 against 106,958,160.
  Each differs by 64 KiB, within the noise of rebuilding one commit: the proxy's `-O3` code area alone moved by 128 KiB between two builds that reached the same 72,956 methods.
  Each reaches one more method than on CR1; reachable types differ by a few even between two builds of the same commit.
- **Startup is unchanged**, measured in a quiet window with the binaries above, alternated and run twice in swapped order.
  The CLI's `--version` took a median 7.12 to 7.14 ms on 4.0.0 against 7.13 to 7.16 ms on CR1, and `--help` 5.44 to 5.45 ms against 5.43 to 5.44 ms, over 300 runs each.
  The proxy answered its first `/health` a median 22.7 ms after its process started on both versions, over 20 starts each.
- **Native, against a real Incus** (a KVM guest, so not nested): `isx build tpl-minimal`, a branch, a stop and a start, all with the native CLI.
  From the branch, the native proxy intercepted, verified and cached a Maven artifact, and relayed an npm packument and an unintercepted site.
- **One cleanup**: the proxy no longer needs the event-bus deserialization substitution, since Vert.x 5's `SerializableCodec` reads through `SerializableUtils.fromBytes`, which the shared-data substitution already cuts (design/native-image.md "Java deserialization is not compiled in").
  4.0.0 did not change this: the substitution has cut nothing since the move to Vert.x 5, and CR1 already had the same 5.2.3, so it was found by this upgrade's inventory of workarounds.
  The shared-data one is still needed: without it the native build fails its `readObject0` gate.

The figures are in `PERFORMANCE-NOTES.md`, "Quarkus 4.0.0 against CR1".
Throughput was not measured for 4.0.0, since no library it depends on changed from CR1.

Quarkus 4.0.1 manages the same Vert.x, Netty, Jackson, SmallRye Config and GraalVM SDK versions as 4.0.0, and fixes no open Q-* item, so the move to it is a version bump too (#2678).

CR1 keeps Beta3's Vert.x 5.2.3 and Netty 4.2.20, so the move from Beta3 is a version bump with no code change.
It was checked on Oracle GraalVM 25.0.4.1.1, x86_64, against Beta3 at 8b8fd9b4 (#2169):

- **`mvn package`**: all three modules pass: common runs 3481 tests, cli 2708 and the proxy 962.
- **Native, unprofiled**: the proxy is 104,664,400 bytes against 105,516,368 on Beta3, 832 KiB less.
  Netty's `DnsNameResolver` is gone from it, since CR1 substitutes the async DNS resolver away again (Q-1, fixed by quarkusio/quarkus#58134).
  The native CLI is 39,652,472 bytes on both.
- **Native proxy against a real Incus**: a container behind it fetched a Maven artifact, which the proxy intercepted, verified and cached, as well as an npm packument and an unintercepted site.
  This ran in a nested isx instance, so no template was built or branched (`validate-on-real-incus`).
- **Native benchmarks**: `bench/run.sh` on both binaries, alternated, with the `maven`, `npm` and `saturate` loads (`PERFORMANCE-NOTES.md`, "Quarkus 4.0.0.CR1 against Beta3").
  The cached artifact and npm paths and resident memory are unchanged.
  The plain-HTTP `/health` ceiling is 1 to 4% lower on CR1, in every one of five pairs; release builds take a profile, which unprofiled builds do not show.
  CLI startup is unchanged.

On Beta3 the proxy had added 2.8 MiB to Quarkus 3 (105,450,832 bytes against 102,501,712 at af8907c4), where Beta2 added 4.7 MiB.
The repro program was rerun on Vert.x 5.2.3, and V-T1 still reproduces.

The release workflow with PGO built, profiled and smoke-tested the three shipped platforms on Beta3, in dispatch run 42024366815 at f7e8516b (`docs/dev/PGO.md`).
Every build passed its floors, the lowest at 15.03% applicability and 97.25% relevance (macOS aarch64), and the macOS build the keychain smoke.
Intel Macs are not built any more (Q-12).
That run has not been repeated on CR1.

## Open decisions

- **D-1: Jackson 2 in tests.**
  Closed: #1702 moved the test doubles and fixtures to jjq and networknt's schema validator to Jackson 3, so no module uses Jackson 2.
  Jackson 3 core still reaches the proxy through `vertx-core` (Q-3).
- **D-2: Connect upstream before accepting a client WebSocket?**
  The handshake split allows it, and upstream's 401, 403 or 429 would then reach the client as a real HTTP status instead of a 101 followed by close 1011.
  `reject(int)` cannot carry headers or a body, and `accept()` cannot choose the sub-protocol (V-W4), so it is a follow-up.
- **D-3: Netty allocator.**
  Netty 4.2 defaults to `AdaptiveByteBufAllocator`, and Quarkus 4 sets `io.netty.noUnsafe=true` in native (Q-7).
  A JVM-mode test, four 32 MB TLS relays, measured peak RSS of 625 MB on Vert.x 4, 533 MB on Vert.x 5 pooled and 448 MB on Vert.x 5 adaptive.
  The adaptive allocator kept 68 MB of direct memory after the burst, against 8 MB pooled.
  The native proxy runs with `-R:MaxRAM=256m` on macOS (serial GC) and `-R:MaxHeapSize=256m` on Linux (G1, PR #2981).
  On CR1 the unprofiled native proxy peaked at 110 MB resident under the `maven` load and 113 MB under `npm`, as on Beta3, so nothing calls for pinning one yet.
  Quarkus means to enforce the adaptive allocator (quarkusio/quarkus#57860, open).
- **D-4: `sendFile(FileChannel)`.**
  Closed: `CachedFile.send` opens cached copies on a worker thread and serves them with Vert.x 5's `sendFile(FileChannel)`, closing the channel when the send completes.
- **D-5: `InterceptedCertOptions.MAX_SERVED_NAMES`.**
  It was set on the belief that Vert.x caches an `SslContext` per SNI name forever, but both 4.5 and 5 keep a 16-entry LRU (`SslContextProvider.DEFAULT_SNI_CACHE_SIZE`).
  The cap bounds isx's own set of answered names and guards nothing on Vert.x's side, and with more than 16 hot names every miss rebuilds a context.

## Feedback for the Quarkus team

Q-1 is fixed in CR1 and removed (quarkusio/quarkus#58134).
Q-3, Q-7, Q-8 and the `--enable-url-protocols` part of Q-10 still hold in 4.0.0's sources and native build, as they did in CR1, which partly fixed Q-8 and Q-10.
Q-12 is new in Beta3 and was not rechecked against 4.0.0.
Q-9 is confirmed against Beta3, and Q-11 was noted during the port; neither is rechecked.

- **Q-3: Jackson 3 core is always reachable in Vert.x native images.**
  `VertxCoreProcessor` registers `io.vertx.core.json.jackson.v3.JacksonCodec` for reflection unconditionally, which adds 0.87 MiB with no JSON in use.
  Unchanged in CR1 and 4.0.0; not filed yet.
- **Q-7 (undocumented default): `io.netty.noUnsafe=true` in native.**
  It changes buffer performance for TLS-heavy native apps, and neither the migration guide nor the release notes mention it.
- **Q-8 (stale tuning): `quarkus.netty.allocator-max-order` is inert by default.**
  Netty 4.2 defaults to the adaptive allocator, and `io.netty.allocator.maxOrder` only affects the pooled one.
  Beta3 documents the property as pooled-only (quarkusio/quarkus#57840, fixing quarkusio/quarkus#57374), and CR1 deprecates it.
  Pinning the allocator, which would make the warning moot, is quarkusio/quarkus#57860 (open).
- **Q-9 (migration guide gaps).**
  It has no Vert.x 4 to 5 or Netty 4.2 section, not even a pointer to the Vert.x guide.
  It does not say that Jackson 2 is still managed, or that `quarkus-jackson` is now Jackson 3.
  Its Jackson defaults table omits `SORT_PROPERTIES_ALPHABETICALLY`, which silently changes serialized output.
  The CDI API group change and the `smallrye-common-vertx-context` rename are missing, and both matter to explicit exclusions and enforcer rules.
- **Q-10 (minor).**
  The native build still passes the deprecated `--enable-url-protocols` in 4.0.0.
  The `NativeConfig` javadoc no longer names `jdk-21` builder images (quarkusio/quarkus#57953, Beta3).
  The uber-jar builder warns about duplicate Jackson 2 and 3 license files, which the BOM itself produces.
  `vertx-core` hard-depends on the HTTP/3, QUIC and tcnative classes: none reaches a native image, but all sit on the JVM classpath.
  `quarkus-netty` depended on Netty's `netty-codec` umbrella too, which CR1 replaced with `netty-codec-base`.
- **Q-11 (suggestion): reflection-free Jackson outside REST.**
  The build-time generated (de)serializers exist only in `quarkus-rest-jackson`, for REST endpoint types.
  An application mapping its own model with mappers it builds itself has no way to use them.
- **Q-12 (new in Beta3, migration guide): GraalVM 25.0.4 is the minimum, which leaves Oracle GraalVM no macOS x64 build.**
  quarkusio/quarkus#57922 raised the minimum to 25.0.4 because of oracle/graal#12453.
  Oracle GraalVM and GraalVM CE stopped shipping macOS x64 after 25.0.1, so Beta3 refuses every Oracle toolchain on an Intel Mac.
  Liberica NIK still ships it, and built our Intel binaries in dispatch run 41928844885, but we do not ship a release built with it.
  So isx dropped Intel Macs: v0.4.2 and v0.5.0-dev.2 are the last releases with an Intel binary (design/native-image.md "Intel Macs are not shipped").
  The migration guide mentions neither the floor nor what it costs macOS x64.

## Feedback for the Vert.x team (5.2.3)

The reproducers are in [`quarkus-4-repro/`](quarkus-4-repro/), each a single Java file depending only on `vertx-core`.
`./run.sh <vertx-version> <file>` runs one.
The TLS reproducer exits 1 when the bug reproduces.

V-T1 is confirmed against 5.2.3 by its reproducer.
The other items were read from the 5.2.2 sources; 5.2.3 changes none of the code they cite, since its only other fix is to the connection pool's waiter list.

- **V-T1 (regression): a server's SNI key-manager lookup runs on the event loop by default.**
  4.5 always ran `keyManagerFactoryMapper` on a worker; 5.2.3 runs it on the engine's delegated-task executor, which is immediate unless `setUseWorkerThread(true)`.
  The proxy sets that option (#1687), and keeps it.
  The `serverNameAsyncMapping` javadoc still says "worker thread".
  Repro: `tls/SniMappingOnEventLoop.java`.
- **V-T4 (docs): `updateSSLOptions(ServerSSLOptions)` ignores the update's SNI, ALPN and handshake timeout.**
  Those stay as captured at listen time.
- **V-T5 (minor):** superseded server SSL providers stay in a 64-entry cache after reloads, and the per-SNI `SslContext` cache is a fixed, undocumented 16-entry LRU.
- **V-T6 (migration guide):** Netty 4.2 clients verify hostnames by default, which changes code that builds Netty `SslContext`s directly.
- **V-W2:** the server-side `accept()` hands over an unpaused socket, while the client side pauses a new WebSocket until the user's callback has run.
- **V-W3 (docs):** the `webSocketHandshakeHandler` javadoc does not say that it now works without a `webSocketHandler`, that setting both runs both, that an undecided handshake hangs until the idle timeout, or that `accept()` resolves only after the 101 is flushed.
- **V-W4 (API gap for proxies):** `accept()` cannot set the sub-protocol or response headers, and `reject(int)` cannot send headers or a body.
- **V-W5:** `WebSocketConnectOptions` inherits `setServer()`, but `WebSocketClient` uses it only when no host is set, so a caller cannot pin an address while keeping SNI.
- **V-W6:** `ServerWebSocketHandshaker.reject()` fails its own future with a bare `RejectedExecutionException`.
- **V-H1 (docs):** nothing says whether `HttpClientRequest.authority()` is the `Host` value or the connect target under `setServer()`; it is the former.
- **V-H2:** client ALPN is decided by whether `HTTP_2` is in the protocol list, not by `setUseAlpn`, and Vert.x 5 now also offers `http/1.0`.
- **V-H3 (minor):** `LIFO_SELECTOR` never updates `last` (eclipse-vertx/vert.x#6474, open), and `PoolOptions()` sets `http3MaxSize` from the HTTP/2 default.
- **V-P1:** `vertx-core`'s `Java21` profile makes Jackson 3 core and databind non-optional.
  Quarkus excludes databind in its BOM since Beta2 (quarkusio/quarkus#57401), so it no longer reaches Quarkus apps.

## Known before the upgrade, not changed by it

- The WebSocket relay has no upgrade timeout, and the 51st concurrent WebSocket to one host waits with none either.
- The MITM server never selects a sub-protocol, while upstream may choose one.
