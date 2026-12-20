# Identifiers derived from names

How isx turns a name it is given, such as a path, a URL or a tool's name, into an identifier of its own, and why two names never get one identifier.

## One encoding that cannot collide

isx names devices, files and directories after what it was given, so a person reading `incus config show` can tell which is which.
Three times, two different inputs became one identifier, or one input could not be found again (#3196).
Two host resources whose paths differ only in punctuation shared one device, and one mount was lost (#3100).
A 31-bit hash in the download cache's file names let one URL overwrite another's cached file (#2418).
An account name holding a dot was listed, but its key was never read (#2700).
Each was fixed in its own place, with an encoding of its own.

`DerivedName` (`common/util`) is the one encoding for a new derivation.
Each `DerivedName.Kind` declares its target: what it is, its longest identifier and the punctuation it takes besides letters and digits.
`Kind.of` keeps what the target takes and escapes everything else, the escape character `_` included, as `_` and two hex digits per UTF-8 byte.
So `a.b`, `a-b` and `a_b` stay three names wherever the target takes only one of the three.
A readable form at least as long as the target allows is replaced by the hashed form, which is exactly that long.
It keeps the start of the readable form, then `-` and the first `DerivedName.HASH_BITS` bits of the SHA-256 of the whole input, in lower-case base32.
A readable form is always shorter, so it never equals a hashed one.
The readable form keeps the input's case, so a kind serves only a target that tells case apart, as Incus's names do, and never a file name on a case-insensitive file system such as macOS's default.
`DerivedName.hash` is the same hash alone, for a name whose readable part is joined by its caller, such as the mount point of a Git reference.
`DerivedNameTest` holds every kind to its target and feeds it inputs that differ only in punctuation, case, a separator or what lies past the cut.

What it gives up: an escaped name is harder to read than a folded one, and a hashed name keeps only the start of its input.
A hot-plugged device's limit leaves room for little beside the hash, so a reference's device is `ref-` and a hash, where it once showed the repo's name.
The hashed form of a hot-plugged device keeps only the first few readable characters, so a tool with a long name has its download device read `dl--` and a hash, and the device no longer names the tool.
The hashed form keeps its full length even where the cut ends in `-`, since that length is what keeps it apart from every readable form.
The hash is cut short of SHA-256's full width, because a target as short as a hot-plugged device's has no room for all of it.
A collision then still needs an astronomical number of inputs, where a 31-bit hash such as `String.hashCode` meets one after tens of thousands.

**No gate enforces it.**
The inventory below found a handful of derivations, and a gate cannot tell a derived identifier from any other string built by concatenation.
`.claude/rules/build.md` names the type for a contributor who adds a derivation instead.

## File names on a case-insensitive disk

A Mac's disk is case-insensitive by default, so `JSONStream` and `jsonstream` name one file there, while npm holds them as two packages.
The Mac runner saw the proxy serve one's tarball for the other, from one cached file and one stored package ETag (#3225).
`DerivedName.caseApart` names such a file instead: an upper-case letter becomes `^` and the letter in lower case, `^` becomes `^^`, and any character outside printable ASCII becomes `^{hex}` of its code point.
Its result holds no upper-case letter and no character Unicode could fold or normalize, so no case-insensitive disk merges two of them.
A name in lower-case ASCII without `^` keeps its form, so the many cached files under such names stay where they are.
The proxy's npm, Maven and Gradle caches name every file this way, on Linux too, so one encoding is tested on every host.

A copy cached before this encoding could still be served under the wrong name on a Mac.
There `JSONStream/` answers for `jsonstream/`, and a lower-case entry may hold what the other case stored, its stored digest and ETag included.
A hit within the tiers, or an offline serve, trusts those.
So once per cache root the proxy takes out what was stored the old way and writes the root's `.case-apart` marker (`ArtifactCacheHandler.takeOutCaseFoldedLegacyEntries`).
It does so once it holds its ports, so an older proxy it replaces no longer writes there, and until then it relays every request under an unmarked root uncached (`holdUnsweptRoots`).
It asks the root's disk whether it folds case, with a probe file, rather than asking the platform.
On a disk that folds case it takes out every entry, since nothing stored before tells the two cases apart.
On a disk that tells case apart it takes out only the entries whose name the encoding changes, since no request reaches them any more.
It follows a root that is a link to where it leads.
It moves the entries into a batch of its own in the root's `.case-apart-trash`, so a sweep a crash cut short does not meet its own names again, and deletes the trash afterwards.
The private repositories' key and its directory stay, and only their partitions are taken out.
A root it could not sweep keeps no marker, is not cached while this proxy runs, and is swept again at the next start.
One window stays open: a commit the replaced proxy had already queued can land after the marker, under its old name, and on a Mac that entry would answer for the other case.
It needs an upgrade during a download whose commit is still queued when the old proxy frees its ports, a matter of milliseconds.
A later start does not look again, since that would walk every cache at every start.

What it gives up: on a Mac the whole npm, Maven and Gradle cache is downloaded again once.
On Linux every copy whose name has an upper-case letter is, such as each `*.Final` version of a Maven artifact.
While the first start after the change walks each Linux cache, its requests are not cached (docs/dev/PERFORMANCE-NOTES.md "The cache sweep for names kept case apart").
An encoded name such as `^j^s^o^n^stream` is harder to read than the package's own.

## Where isx derives an identifier, and which can collide

The inventory taken for #3196, with what each site does now.

**Moved to `DerivedName`, since nothing outlives a build or a copy under these names:**
- A tool download's hot-plugged device (`YamlToolSetup`, `dl-dir-` or `dl-file-` and the tool's name), attached for one copy and removed after it.
  Neither prefix starts the other, so a tool named `file-x` and a tool named `x` keep two devices.
- A Git reference's hot-plugged device and its mount point in the guest (`GitRemoteUtils.referenceDeviceName` and `referenceContainerPath`), attached for one clone.
  Both hashed the URL with `String.hashCode`, so two URLs could share a device and a mount: `https://github.com/aan/repo` and `https://github.com/ac0/repo` did.
  The repo's name is part of the device's input, and a second entry for the same repo and URL hashes its index in too (`RepoCloner`).

**Kept as they are, because existing instances or files hold these names:**
- A host resource's device (`HostResourceSetup.deviceName`), which folds every other character to `-` and ends a name too long for Incus with a 31-bit hash.
  Existing instances hold their devices under these names, and a branch or a start finds a device to replace or remove by its name, so a new encoding would leave the old devices behind.
  `HostResourceSetup.HostDeviceNames` already gives clashing resources names of their own and refuses a list where two names still meet (design/host-resources.md "Host Resources").
- A cached download's file name (`DownloadCache.cacheFilename`), which holds the full SHA-256 of the URL since #2418.
- The proxy's certificate files (`CertStore.fileName`), where `*.d` is stored as `_wildcard.d`.
  A host name `_wildcard.d` would share its files, but the proxy mints a certificate under an exact name only for a domain it intercepts, which host config names, so no guest can make it.

**Derived from a validated name with a fixed prefix or suffix, or from a full-width hash, so they cannot collide:** account stamps (`Metadata.accountKey`), guest task units (`TaskScripts.unit`), session and preparation cache keys, credential proofs, instance-secret and template locks, and the host-route secret files.
A name chosen at random, such as an `isx mcp` instance's, does not derive from its input at all.
An account's host session is a directory named after the account, and account names that differ only in case are refused, so no two accounts share one on macOS (design/accounts.md).

The proxy's npm, Maven and Gradle caches name a file after the request's path through `DerivedName.caseApart` (see "File names on a case-insensitive disk").

**Collisions this inventory found that need a change of their own** are tracked as issues rather than moved here: a template's build names a temporary instance and a failed one by adding a fixed suffix, which an instance a person named that way can already hold.
