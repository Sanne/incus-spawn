# Host files

How isx writes and reads its own files on the host, so that a crash never leaves a file half written and a file isx cannot read is never replaced.

## Host files go through HostFile

The same mistake kept coming back, one file at a time (#3114).
A power loss right after `isx account add` could leave `config.yaml` empty, because the temporary file and the rename were never synced (#3061).
An SSH key that `sudo isx` left owned by root could not be read, isx took that for a broken key and made a new pair, and every instance then refused SSH (#3053, #3055).
The write was not whole and durable in the first case, and in the second a failed read was taken as proof that the file was broken.
`HostFile` (`common/util`) makes both halves one API, and a gate keeps new code on it, as `Subprocess` does for host processes (design/host-processes.md).

**The choices that matter are stages.**
`HostFile.at(file)` returns the first of four stages, so leaving one out does not compile and a reviewer sees each choice where the call is.
The first says how long the file must last.
`durable()` syncs the temporary file before the rename and the directory after it, so a power loss leaves the old file or the new one.
`remadeWhenLost()` skips both syncs, only for a file whose reader makes it again, such as a proxy leaf certificate written inside a TLS handshake.
The second says what a link at the name means.
`followingLinks()` writes the end of the chain, so a dotfiles-managed `config.yaml` stays a link, and makes missing directories.
`notFollowingLinks()` never follows one and makes no directory, for a directory isx does not trust, such as a project's `.incus-spawn/`.
The third is the mode: `ownerOnly()` (0600), `readable()` (0644) or `executable()` (0755).
The temporary file is named after the target, with a digest of its name in place of its end when the name is too long to take a temporary file's ending, so any name of up to 255 bytes, the most Linux and macOS file systems take, can be written.
A crash's temporary files are found by that literal name, never by a pattern built from it, so another file's are never deleted.
The temporary file is created 0600 and widened to the chosen mode before a byte is written, so the umask never narrows it and no reader ever sees a wider mode than the caller chose.
The last says how the file lands: `replace` renames over what is there, and `createOnce` links the file into place with `link(2)`, which never replaces, so the first of two writers wins.
The content is a string, bytes or a stream `HostFile` opens, never a path the caller writes to, so the gate can tell a write through the API from one beside it.
The one exception is `createOnceFrom`, for content another program writes, such as the archive `tar` makes: `HostFile` gives the caller's scratch file beside the target its mode, syncs it and links it into place itself, so the content is never on the disk twice.

**Each write deletes what a killed one left of the same file.**
A process killed between making the temporary file and renaming it leaves that file, such as a copy of `config.yaml` with its credentials.
That was fixed one place at a time, four times, until `HostFile` did it for every file (#3650).
Only a copy older than `HostFile.STALE_COPY` goes, since another process may be writing a younger one.
A copy that cannot be deleted never fails the write, and the next write tries again.
A caller still asks for it itself in three cases.
One whose lock covers every writer takes copies of any age (`removeLeftovers`).
A host route's secret and the private cache's key are not made while a copy cannot go (`removeStaleLeftovers`).
The SSH key's copies go even when only its public key is derived again.
What it gives up: a listing of the file's directory at each write (docs/dev/PERFORMANCE-NOTES.md "Sweeping a killed write's copies at each HostFile write"), a copy that stays until its file is written again, and any copy in a directory that is itself a link, which is not swept.
Code that makes temporary files without `HostFile`, such as a cache's downloads, sweeps its own, since when one is abandoned differs: a free lock, a dead process, an age.
`HostFileGateTest` lists each such file with what deletes its leftovers, so a new one has to answer that.
The alternative, one helper that sweeps every kind, would have needed all those rules as options, for callers that each use one.

**A file isx makes again takes `remadeWhenLost().notFollowingLinks().ownerOnly()`.**
These are isx's own small state and cache files, such as the overview's kept guest reads, the merged session summaries, the AI Help account that last answered, the disk hint's stamp, the terminal theme marker and the skill pack's list.
A lost one costs a read, a model call or a question again, so neither sync is worth its wait.
None has a reason to be a link, so a link at its name is replaced, never written through; a linked directory on the path, such as a `~/.cache` on another disk, is still followed.
Each is its owner's alone, since several hold what a guest or a model said.
A write that fails is not reported, since the next run makes the file again, with two exceptions.
The merged summaries say so, naming the instance before the `HostFile.Failure` as it is, and a skill pack's list that cannot be written fails the fetch that made it.

**A record isx relies on takes `durable().notFollowingLinks().ownerOnly()`.**
These are isx's own records of what it did, which it cannot learn again: which host repositories hold an instance's remotes, which proxy binary the service was last restarted onto, and the event log's aggregate.
A lost one costs more than a sync: remotes nobody can find to remove, a proxy restart that cuts every instance's connections, or the token counts of a folded file.
Each is written before what depends on it, the remote added or the folded file deleted, so its write must reach the disk first.
None has a reason to be a link, and each is its owner's alone.
The cleanup record and the aggregate are read with `readIfPresent`, so one that cannot be read is never rewritten without what it held.
The fold removes a crash's temporary copies of the aggregate before it writes, since the proxy's one writer thread is the only one to fold its log.
A copy it cannot remove does not fail the fold, so it never counts toward deleting a rolled file unfolded; a failed read of that file or of the aggregate, or a failed write of the aggregate, does.
A drift record that cannot be written is warned about, since the next command may then restart the proxy.

**A file made once takes `createOnce`.**
These are files whose first copy must stay: the secret a host route's controller checks, the private Maven cache's key, a new template or tool definition, the example template init writes, and the archive a reset writes before it deletes.
Replacing one would cut off a controller, orphan the cache's partitions, or overwrite what a person wrote, so each is linked into place and never replaces what is there.
Each is `durable()`, since it is written once and what depends on it, a controller's request or the deletes of a reset, comes after.
The secret and the key are `ownerOnly()` and made only when `isAbsent` proves nothing is there, so one this user cannot look at is refused with its advice, never made again.
A definition is `readable()` (0644) whatever the umask, since it holds no secret.
What that gives up: in a project directory a group shares under umask 002, the group no longer gets write on a new definition, and someone in it runs `chmod g+w` on the file to edit it.
All of them are `notFollowingLinks()`: a link planted in a project's `.incus-spawn/` or the directory a reset runs in may lead anywhere.
A link among the user's own templates may lead into a dotfiles checkout not cloned yet, and writing through it would make the checkout's directory before its clone does.
So the example template init writes is skipped when a link is at its name, and a built-in's override is refused with HostFile's advice.
Two proxies may make a secret or a key at once with no lock between them, so a crash's copies are removed only once they are older than `HostFile.STALE_COPY` (`HostFile.removeStaleLeftovers`).
A copy a crash left after its link is a second name for the live secret, which deleting the secret to rotate it would otherwise leave on the disk.
Each also removes, once as old, the temporary names an isx before `HostFile` used: `.secret-*.tmp` beside the secrets and `.key<digits>.tmp` beside the cache's key.
`createOnce` is `link(2)`, so a file made once needs a file system with hard links: a new definition in a project on exFAT or vfat is refused with that reason, where an isx before `HostFile` wrote it.
A reset's backup into a directory there, such as a USB stick, is refused too, where an isx before `HostFile` wrote it on Linux.
The reset then stops before it deletes anything, with the error the file system gave, and the person runs it from a directory on another file system or passes `--no-backup`.
A create that never replaces needs `link(2)`: a rename would replace a file that appeared at the name, which a backup must never do.

**A file another program reads takes `durable()` and the mode that program needs.**
These are the proxy's systemd unit and the start script it runs, the launch agents' plists, the script `isx init --no-sudo` hands to root, and the Git remote helper.
systemd, launchd, root's shell and Git read them with no isx in between to notice one a crash emptied, and the proxy would then not start at the next boot.
So each is synced and renamed into place whole: the unit and the plists are `readable()`, the start script and the helper `executable()`.
The script for root is `readable()` too, since it is run with `sudo sh`, and durable even though init writes it again, because root must never run one cut off in the middle of a command.
The helper is written only when nothing is at its name, and then with `replace` rather than `createOnce`, so the directory beside isx needs no hard links.
Two inits writing it at once write the same bytes, so the race `createOnce` would close costs nothing.
The init marker, without which the proxy does not start, and the records of what isx added to herdr, Rex and hc take `durable().notFollowingLinks().ownerOnly()`, as the records above do.
The VM's pid file, the launcher's `Info.plist`, the skew warning's stamp and the data disk's reset date take `remadeWhenLost()`: a power loss also ends the VM a pid names, and the others are compared or written again.
The appliance's version stamps are durable, because their directory's sync also keeps the renames that put the disk or kernel they name in place, whose content is synced before its rename.
None of these is a link for a reason, so all are `notFollowingLinks()`: a unit or plist a person linked into a dotfiles checkout becomes a file of its own at the next write.
The VM's disk images stay exempt, since they are grown sparse and an unpacked disk is checked before its rename.

**The SSH key, its config and the CA are made again only on proof.**
Every instance trusts isx's SSH key and its CA, so a new one cuts every instance off, as #3053 did.
Both are made again only when `isAbsent` proves nothing is at the private key's name.
A key that is there but cannot be used, unreadable or a link to a missing target, is named with `HostFile`'s advice and kept.
`ssh-keygen` reads the SSH key, so `requireReadable` checks it first; a key ssh-keygen reads and refuses as damaged is the one proof that lets it go.
The private key is made with `createOnce`, so a second isx whose lock degraded never puts its key over the first's.
For the same reason a crash's copies of it are removed only once older than `HostFile.STALE_COPY`.
What that gives up: a younger copy stays until a later generation finds it stale, which may never come once a key is in place.
Such a copy is owner-only in the key's own directory, and holds either the key in place or one no instance trusts.
A public key is written `durable()` and `readable()`, since an empty one would count as present and be handed to every instance.
Only the private key decides what it holds, so a public key that is a link to a missing target, or to one isx cannot reach, is derived again from the private key, as a missing one is.
The managed SSH config and `known_hosts` take `durable().notFollowingLinks().ownerOnly()`: one lost to a power loss drops every Host block, or every pin until each instance starts again.
A branch writes both on a virtual thread beside the rest of its start, since nothing before the shell reads them, and waits for them before its host integrations and before a failed branch's cleanup.
Their syncs had cost a branch 10 to 18 ms in sequence (docs/dev/PERFORMANCE-NOTES.md "Durable host files on a branch's first start").
Each is read with `readIfPresent`, so one that cannot be read is reported, never rewritten holding only the block or pin being added.
`~/.ssh/config` takes `followingLinks()`, so a dotfiles link stays one, and a link to a missing target is reported rather than replaced by the `Include` line alone.
Its bytes are written back as they were after the `Include` line, decoded only to look for that line, so a character that is not UTF-8 is never replaced.
A CA certificate missing beside its key is issued again over that key, never with a new key, so the leaves the proxy signs still verify in instances that hold the old certificate.
The key and the certificate are each made with `createOnce`, and a process that finds one made meanwhile loads it, so the two on disk always belong together.
They are made under `.ca.lock`, the CLI's and the proxy's alike, since a second maker would delete the certificate the first just made.
A certificate left without its key is replaced only once the new key has landed, and kept when it is already over that key, as another isx may have made it.
A certificate over another key than the one beside it, as a crash between the two steps leaves, is issued again over the key there.
A CA key isx reads but cannot use is kept, and the error names the `rm` that makes a new CA: only the person can decide to make every template's CA stale.
A certificate isx reads but cannot parse beside a usable key is kept too, as a corrupt CA always was, and the error names the `rm -f` after which isx issues it again over the same key.
What it gives up: a new certificate has a new fingerprint, so an instance stamped with the old one reads as built against another CA, as it did when the whole CA was made again.

**Root-owned host files are renamed into place by root.**
These are the files `isx init`, `isx proxy uninstall` and `isx reset` write through sudo: UFW's `before.rules`, firewalld's `direct.xml`, `/etc/subuid` and `/etc/subgid`, the sysctl, NetworkManager and KSM drop-ins, the user namespace drop-in and the btrfs sudoers rule.
UFW, firewalld, systemd and sudo read them at boot with no isx in between, so a `before.rules` a power loss emptied leaves the firewall without its rules.
`HostFile` cannot write them, since isx does not run as root, so `RootFile` (`common/util`) stages the content in a directory only this user can enter, written through `HostFile`.
One sudo then runs a fixed script: it installs the copy beside the target under a name `mktemp -u` picks, `.<name>.<random>.isx-new`, so two writes of one target never share a copy, syncs it, renames it over the target and syncs the directory.
`mktemp -u` only names the copy and `install` creates it, so the script holds the name before the file exists and a signal at any point removes it; that is safe because only root may write in these directories.
A failure of any step fails the write, the last sync included, and removes the copy, and so does a signal that stops the script, such as a time limit's.
Its advice is what `install`, `mv` or `sync` printed, since only root's own tools see why root could not write: a read-only or full file system, or a policy such as SELinux.
`isx init` shows that output as notes under the step's warning; `isx proxy uninstall` and `isx reset` do not show it, and say only which file they could not write.
A failure, a time limit or a refusal under `--no-sudo` names the command as `sudo isx-write-root-file <file>`, never the script's lines.
The copy's name starts with a dot and ends in `.isx-new`, so the readers of `*.conf` drop-ins skip it, and sudo skips a name in `sudoers.d` that holds a dot.
A copy a power loss leaves keeps its random name, so the next write does not replace it; readers skip it, and it holds only what root was about to write.
isx's own drop-ins and the sudoers rule are given their mode whatever an earlier release left, so a 0600 file from before #821 is read back on the next run.
The sudoers rule is checked by `visudo -cf` as the root-owned copy beside its target, before the rename, so the rule checked is the rule that lands, and a rule it refuses never does.
What `visudo` said is shown as notes under the step's warning, which names the file.
A file of the system's, `before.rules`, `direct.xml` and the two subid files, keeps its owner and mode, and is root's 0600 when it is not there yet.
What it gives up: a link at the target's name becomes a file, as it did when `install` wrote it, though `cp` wrote `before.rules` through one.
The new file takes the label SELinux gives a new file in its directory, which `restorecon` would also give it, never a label set on the old file by hand.
It does not keep the old file's POSIX ACLs or other extended attributes either.
The script uses GNU options (`install -T`, `mv -T`, `chown --reference`), which every Linux distribution isx sets up has.
The script `isx init --no-sudo` hands to root writes them the same way.
It defines `isx_write_root_file` once at its top (`RootFile.SHELL_FUNCTION`), which runs the same fixed script on its input, without sudo since the script already runs as root.
`install` reads that input from `/dev/stdin`, so the function stages nothing that a stopped script could leave in `/tmp`.
Each step's lines call it with the arguments the run gives the sudo command, and so does UFW's edit, both for the edited file and for the copy it puts back when UFW refuses the edit.
The function is defined in the script's header, not in a step's lines, so a step's key in the script's record does not change when the function does.
What it gives up: the steps that write a file were given new lines, so a host whose record holds an older script's keys for the btrfs rule or a UFW edit sees them as not recorded.
The next script makes them again, which changes nothing.

**A read never takes unreadable for missing.**
`readIfPresent` answers empty only on `NoSuchFileException`, and `isAbsent` is true only then; every other failure is thrown.
A directory on the path that is a link to a missing target fails too, rather than reading as absence.
A link whose target is missing is an error too: its target is a file the person keeps elsewhere, such as in a dotfiles checkout not there yet.
`Files.exists` answers false when it cannot tell, so it is not proof that a file is gone.
Code that makes again a file others rely on, such as the CA, the SSH key or a host route secret, must hold that proof first, or a read that succeeded and showed the content broken.
Where another program does the read, such as `ssh-keygen`, `requireReadable` checks with `access(2)` first, since that program's failure would not say why.
Where Java reads, its `AccessDeniedException` already answers, and a check beforehand is a race that also says yes under root.

**Every failure says what to do.**
A failure is a `HostFile.Failure`, whose message names the file, says what refused in the person's terms, and gives the command that fixes it, shell-quoted.
The advice is derived once, from the exception and the owner and mode of whatever refused: the file when it is there and named, else its directory.
Another user owns it: `sudo chown "$USER" '<path>' && chmod u+rw '<path>'` (`u+rwx` for a directory).
That command is offered only for a path inside the home, compared by real path: a link can lead to `/root` or another user's home, which are never this user's to take over, so there the owner is named and no command is offered.
This user owns it and its mode refuses: `chmod` alone.
The mode allows it: an ACL or a security policy such as SELinux refused, and no command is offered.
A full or read-only file system and an input/output error are named as such, with no command, since none fixes them from isx.
The `chmod` adds the owner's bits and removes none, so the advice never widens or narrows a mode the person chose.
A caller whose path cannot stop the command, such as the start path, warns with the same message through its `Output` rather than swallowing it.

**A gate keeps new code on it.**
`HostFileGateTest` fails a `Files.writeString`, `Files.write`, `Files.newOutputStream`, `Files.newBufferedWriter`, `Files.createLink`, `Files.copy`, `ATOMIC_MOVE`, `FileOutputStream`, `FileWriter`, `RandomAccessFile`, or a `PrintWriter` or `PrintStream` given a file anywhere but in `HostFile` and the files its `EXEMPT` map names, each with why.
It fails a `FileChannel.open` or `Files.newByteChannel` too, when its statement names an option that writes, such as `WRITE`, `APPEND` or `CREATE`.
Every site that existed before `HostFile` is listed there under the group of #3114 it belongs to and moves to the API by area; an entry that no longer writes a file fails the gate, so the list only shrinks.
Large or streamed caches stay exempt, since they are verified on read and a sync would cost throughput, and so do append-only logs, staging directories published whole by a rename, and lock files nothing reads.
The gate cannot see a write through sudo, so a root-owned file written another way than `RootFile` needs review to catch it.

**What it gives up.**
A `durable()` write waits for two syncs, which is why a file its reader makes again may skip them.
The advice matches the C library's English messages for a full or read-only file system; under a locale that translates them, the message is shown as it is, with no command.
The gate reads source text, so a write through a helper of another library is not seen, and review still has to catch it.
For the same reason it sees a `PrintWriter` or `PrintStream` write a file only when its first argument is a literal name, a `new File` or a `toFile()`, since one built on a stream looks the same.
A channel whose options are held in a constant, such as the event log appender's, is not seen either.

## Saving config.yaml keeps what changed meanwhile

A command that asks a question holds the `config.yaml` it read for as long as the person takes to answer.
`isx account add claude` waited for the browser, `isx account add github` in another terminal saved its token, and the first command then wrote back the file it had read, without the GitHub account and without a word (#3618).
An edit made in an editor meanwhile was lost the same way.

**`SpawnConfig.save()` applies the change, not the file.**
A loaded configuration remembers the bytes it was read from.
A save takes `.config.lock`, reads the file again, and writes as before when the bytes are the same.
When they differ, `ConfigMerge` compares what was loaded, what this command made of it and what the file holds now, and writes the current file with only this command's changes in it.
The lock is held for that read and write alone, never while a question waits.

**Where both changed the same key, the later save wins and says so.**
The person answered it last, so its value is the one they expect, and a warning names the key without its value.
An account counts as one key, since half of one credential beside half of another is neither.
So does an item of a tool's list, such as one Jira site, or one site's API token could be sent to another's address.
A credential still in the flat, pre-accounts layout is compared as the account `default`, so a command that only added an account does not bring back a token replaced or removed since.
When one side removed the account the other made the default, the default goes back to the one the other side had, if that account still works, or else to the first usable account, and a warning names it.
A list, such as `searchPaths`, keeps what each side added and drops what each side removed.
The default isx gives a namespace's first account is nobody's answer, so it gives way when the file has an account there by then.
So does the default kept while the credential of the only account is replaced, if another command chose one meanwhile.
The same goes for the default isx moves to when this command removes the default account, if another command chose one meanwhile.
Comparing the two files cannot tell those picks from a person's choice, nor a new ChatGPT sign-in from the old one, since both entries hold only `type: chatgpt`.
So a configuration also records which accounts were given a credential and which defaults isx picked since the last save (`AccountEdits`).
An account signed in to again is a change even when its entry reads the same, and is written back when another command removed it.
A value kept at "Keep current?" is not a change, so one replaced meanwhile stays replaced when nothing else of that account was entered.
When something was, such as a new region beside a kept key, the account is saved whole as this command has it, the kept key included, and a warning names the account.
The warning is missing in one case: an account moved from a sign-in to the key its namespace holds beside `accounts:` gets a copy of the key the person was shown, even if the namespace's key was replaced meanwhile.
An account this command renamed takes the values the file holds for it now, such as a token replaced meanwhile.
The order this command gave a list, and the place of an account it renamed, are kept, since both decide what applies.
A rename made by the other side is not followed: a new token for the old name stays under that name, beside the renamed account, and a warning names it.
Following it would mean guessing the rename, and would put the token under a name the person did not enter.
When each side added an account and their names differ only in case, both are kept and a warning says to rename one.
"Replace all accounts" removes the accounts the question listed, not one added since, and its account becomes the default, since the person took the others away.

**A file that is missing, empty or only comments removed nothing.**
An editor may empty the file before it writes it, or move it away first, so a save that finds it so writes this command's whole configuration and warns.
What that gives up: a person who deletes the file during a question gets its settings back, and is told.
A file isx saved after the last account was removed still has its keys, so it is not taken for an emptied one.

**A file that no longer parses stops the save.**
It is left as it is, and the error says that nothing was saved.

The alternatives:

- Collect each flow's answers first, then load, change and save under the lock.
  About twenty places save the file, several of them in the middle of a flow, and each new one would have to follow the rule by itself.
- Refuse to save a file that changed.
  That loses no account, but it throws away the sign-in the person just finished.

What it gives up: an editor takes no lock, so an edit saved in the instant between the read and the rename is still lost.
An editor that still shows the file as it was before isx saved writes that back, unless it notices that the file changed.
The questions of a flow describe the file as it was when the flow began.
On a home whose files cannot be locked, two saves in the same instant can still collide, and isx warns that it goes on without the lock.

## A delete says why the path is isx's

isx has deleted files that were the person's, or still in use: an SSH key it could not read (#3053), a key with a passphrase (#3081), the zmx directories of running instances (#2926).
Each was fixed where it happened, and nothing stopped the next one, since a delete had no shared rule while a write had `HostFile`.
So a delete goes through `HostFile.delete(path)`, whose first stage says why the path is isx's to delete, and a delete that cannot say does not compile (#3194).

**Three reasons, each with its own check.**
`insideOwnDirectory()` is for a path in isx's configuration, cache, state or data directory, or one of those directories itself.
It is checked just before the delete on the real path of the directory the path is in, so a link already on the way, or a `..`, cannot lead the delete outside.
`madeHere()` is for a temporary or scratch file or directory the same code made, which the code beside it proves, so it is not checked.
The artifact store's copies and the npm cache's tarballs, with their sidecars, say it too, since only their own commit writes them.
`under(root)` is for an entry of a directory a class keeps for isx, such as a cache's or a store's root, or the records of an integration.
It is checked on the path's spelling alone, with no file system access: the path must hold no `..` and lie strictly under the root.
That makes it cheap enough for a cache's eviction, and it holds for a root a test puts anywhere.
`because(why, seen)` is for anything else, and for a file in isx's directories that isx cannot make again, such as the SSH key.
It names why the delete is safe, and `seen` is what `HostFile.look` found at the name when isx decided: the entry is deleted only while it is still that one, by its identity, size and time of change.
A file put in its place since, by a person or another isx, is refused with a `HostFile.Failure` that says why isx meant to delete it and that it changed.
A file isx wrote outside its own directories, the proxy's systemd unit and its launch agents, takes `because` once its text shows it is still isx's (`ProxyService.deleteWritten`).
A link at the name, or a file that does not hold the line isx writes, stays, and the uninstall says so.
The check comes before the stop or the `launchctl bootout`, so a service of the person's at that name is not stopped either.
An `isx-` link in the zmx directory, which is the person's, is deleted only while it is still the symbolic link isx looked at, so a session of theirs by that name stays.

**A link is deleted itself, never its target.**
A tree delete removes the links in it and follows none, so nothing outside the tree goes.
A tree delete keeps what it is told, with the directories that lead to it, which is how `isx clean` and `isx reset` keep a templates checkout (#2666) and a running instance's zmx sessions (#2926).

**A gate keeps new code on it.**
`HostFileDeleteGateTest` fails a `Files.delete`, `Files.deleteIfExists`, a `FileTrees` delete, a `File`'s delete reached through `toFile()` or a `deleteOnExit` anywhere but in `HostFile` and `FileTrees`.
It exempts no other file: every site that existed before the API has moved to it.
Test sources are not read, since a test deletes in a temporary directory of its own.

**What it gives up.**
The ownership check resolves two real paths per delete, which is why a cache's eviction says `under(root)` instead.
That form does not notice a link on the way inside the root, and it trusts the caller's word that the root is isx's.
`madeHere()` is a claim the gate cannot check, so review has to.
The check and the delete are two steps, so a link that a process able to write in isx's directories puts on the path between them is followed.
A `seen` compares the entry's identity, size and modification time, so a change that keeps all three, within the time's resolution, is not noticed.
The gate reads source text, so a `delete()` on a variable holding a `File` reads like any other call and is not seen.
Nor does it see a delete through Vert.x's file system, which the spool store uses to unlink a file it has just opened.
