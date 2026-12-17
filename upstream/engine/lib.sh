# Sourced by upstream.sh and the source types: what every part of the engine knows about the manifest
# and a version (#2036, design/upstream.md). Needs bash 4+, jq, yq (mikefarah), curl, git, sort -V.
#
# A "tree" is a checkout directory the engine reads a pin from or rewrites one in; TREE names it.
# Everything an upstream sends (a version, a tag, a URL, a sum) is data: it is matched against a
# shape before it is used, and never reaches a shell line unquoted or a jq filter unbound.

set -euo pipefail
# A die inside $(...) must end the engine, not leave an empty value for the next line: that needs
# inherit_errexit, bash 4.4. An older bash (macOS ships 3.2 as /bin/bash) fails here rather than run
# without it; the engine runs on Linux CI, and a Mac runs it with Homebrew's bash on PATH.
if (( BASH_VERSINFO[0] < 4 || (BASH_VERSINFO[0] == 4 && BASH_VERSINFO[1] < 4) )); then
    echo "ERROR: the upstream engine needs bash 4.4 or later, not $BASH_VERSION" >&2
    exit 1
fi
shopt -s inherit_errexit

ENGINE_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
# The repository this engine's scripts come from: main of Sanne/incus-spawn, or for a sibling the
# incus-spawn commit that sibling pins (#2210, design/upstream.md "Sibling repositories").
ENGINE_ROOT="$(cd "$ENGINE_DIR/../.." && pwd -P)"
# The repository whose pins are watched: its manifest, its keys, its files and the history plan and
# verify make worktrees of. The engine's own unless UPSTREAM_REPO_ROOT names a sibling's checkout.
# Both are physical paths, so a symlink to the engine's own checkout is never taken for a sibling.
REPO_ROOT="$(cd "${UPSTREAM_REPO_ROOT:-$ENGINE_ROOT}" && pwd -P)"
MANIFEST="${MANIFEST:-$REPO_ROOT/upstream/manifest.yaml}"
# The tree whose pins are read and rewritten; the watched repository's checkout unless told otherwise.
TREE="${TREE:-$REPO_ROOT}"

# sibling: the watched repository is not the engine's own, so its issues, opened in the engine's
# repository (the only one the run's token reaches), name it.
sibling() { [[ "$REPO_ROOT" != "$ENGINE_ROOT" ]]; }

log() { printf '%s\n' "$*" >&2; }
die() { log "ERROR: $*"; exit 1; }

# Hex and version shapes: a value that does not match one is refused, whoever sent it.
SHA256_RE='^[0-9a-f]{64}$'
VERSION_RE='^[A-Za-z0-9][A-Za-z0-9._-]*$'
ITEM_RE='^[a-z0-9][a-z0-9-]*$'

SHA512_RE='^[0-9a-f]{128}$'
is_sha256() { [[ "$1" =~ $SHA256_RE ]]; }
is_sha512() { [[ "$1" =~ $SHA512_RE ]]; }
is_version() { [[ "$1" =~ $VERSION_RE ]]; }

# manifest <yq path>: a value of the manifest, "" when absent (yq prints null).
manifest() {
    local v
    v="$(yq -r "$1 // \"\"" "$MANIFEST")"
    printf '%s' "$v"
}
manifest_repo() { manifest '.repo'; }
app_login() { manifest '.app.login'; }
items() { yq -r '.items | keys | .[]' "$MANIFEST"; }
# item <item> <key> [<default>]: one scalar of an item.
item() {
    local v
    v="$(manifest ".items[\"$1\"].$2")"
    printf '%s' "${v:-${3:-}}"
}
# item_list <item> <key>: a list of an item, one entry per line.
item_list() { yq -r ".items[\"$1\"].$2 // [] | .[]" "$MANIFEST"; }
# item_first <item> <key>: the list's first entry. Never "item_list ... | head -1" or "| grep -q": under
# pipefail, the reader exiting early kills yq with SIGPIPE while it still writes, which fails at random (#2576).
item_first() { yq -r ".items[\"$1\"].$2 // [] | .[0] // \"\"" "$MANIFEST"; }
item_class() { item "$1" class judgement; }
# item_proposed <item>: the engine writes this item's bump as a PR. A mechanical one the bot may merge
# once it is proven; a review one (#2210) is proven the same way and merged by Sanne alone.
item_proposed() { local c; c="$(item_class "$1")"; [[ "$c" == mechanical || "$c" == review ]]; }
item_source_type() { item "$1" source.type; }

# duration_seconds <24h|7d|30m|0>: a cooling period in seconds; anything else fails.
duration_seconds() {
    case "$1" in
        0) echo 0 ;;
        *h) echo $(( ${1%h} * 3600 )) ;;
        *d) echo $(( ${1%d} * 86400 )) ;;
        *m) echo $(( ${1%m} * 60 )) ;;
        *) die "not a duration: '$1'" ;;
    esac
}

# newest <versions...>: the newest, by the loaded source's src_order when it defines one (oldest
# first, from stdin), else by sort -V.
newest() {
    if declare -F src_order > /dev/null; then
        printf '%s\n' "$@" | src_order | tail -1
    else
        printf '%s\n' "$@" | sort -V | tail -1
    fi
}
# is_newer <a> <b>: a is strictly newer than b.
is_newer() { [[ "$1" != "$2" && "$(newest "$1" "$2")" == "$1" ]]; }

# load_source <item>: sources the item's source type and checks it defines every function the
# engine calls; a type the engine lacks fails here, before anything is fetched.
load_source() {
    local type f
    type="$(item_source_type "$1")"
    [[ "$type" =~ ^[a-z][a-z0-9-]*$ ]] || die "item $1 has no source.type"
    f="$ENGINE_DIR/source-$type.sh"
    [[ -f "$f" ]] || die "item $1: unknown source type '$type'"
    ITEM="$1"
    # The optional hooks of the type loaded before this one must not carry over: plan asks for
    # src_extra_issues by name, and the kernel's would file its EOL issue under any later item;
    # newest asks for src_order, and the base image's would order the next item's versions.
    unset -f src_extra_issues src_stale_issues src_validate src_order src_issue_title src_findings src_confirms
    # shellcheck source=/dev/null
    . "$f"
    # A findings source (#2227) pins nothing: it has no version, no bump and no verifier, only the
    # findings the watch turns into issues, so it defines src_findings and none of the rest.
    if declare -F src_findings > /dev/null; then return 0; fi
    for fn in src_current src_series src_releases src_released_at src_apply src_fields src_verifier src_first_party src_describe; do
        declare -F "$fn" > /dev/null || die "source type $type lacks $fn"
    done
}

# item_findings: the loaded source is a findings source (#2227): issues, never a pin or a PR.
item_findings() { declare -F src_findings > /dev/null; }

# closed_issue_exists <title>: an issue of exactly that title was closed, so a person has answered it
# and the watch does not open it again. A read that fails counts as "no": ensure_issue still keeps
# one open issue per title. Asked where ensure_issue opens them, the step's own repository, which is
# the engine's for a sibling's items too (#2210).
closed_issue_exists() {
    local n
    n="$(gh issue list --state closed --limit 100 --search "in:title \"$1\"" --json title 2> /dev/null \
        | jq -r --arg t "$1" '[.[] | select(.title == $t)] | length' 2> /dev/null)" || return 1
    [[ "$n" =~ ^[0-9]+$ && "$n" != 0 ]]
}

# fetch <url> <file>: one download, failing loudly. Tests put a curl on PATH that serves fixtures.
# A failure is tried FETCH_ATTEMPTS times in all, waiting a second doubling each time or the
# Retry-After the server names, while the waits stay within FETCH_WAIT_BUDGET seconds: Maven Central
# answered a run's listing with four 429s inside the seven seconds that curl's three retries wait
# (#2461), and later with seven 429s and no Retry-After across 63 s of waits (#3307). No single wait
# is capped: the doubling's last wait is 128 s, and the waits add up to 255 s. The budget counts the
# waits alone, never a transfer, so a large download that drops after minutes is still tried again;
# curl's --retry-max-time counts the transfers too and would not. A Retry-After past what is left of
# the budget fails at once (curl's own retry sleeps it out, an hour or more), and a download that
# still fails fails the run as before. A 4xx answer fails at once, since asking again cannot change
# it, unless it names a Retry-After or is a 403, 408 or 429: Central has refused runners with a 403
# that cleared and throttled with a 404 that names a Retry-After (#1810, #2422).
# UPSTREAM_FETCH_PAUSE sets the first wait (tests use 0).
FETCH_ATTEMPTS=9
FETCH_WAIT_BUDGET=300
fetch() {
    local attempt=1 pause="${UPSTREAM_FETCH_PAUSE:-1}" waited=0 wait out code after at
    while true; do
        out="$(curl -fsSL --connect-timeout 10 -w '%{http_code} %header{retry-after}' "$1" -o "$2")" && return 0
        rm -f "$2"
        code="${out%% *}"; after=""
        [[ "$out" != *" "* ]] || after="${out#* }"
        (( attempt < FETCH_ATTEMPTS )) || break
        [[ ! "$code" =~ ^4[0-9][0-9]$ || "$code" =~ ^(403|408|429)$ || -n "$after" ]] || break
        wait="$pause"
        if [[ "$after" =~ ^[0-9]+$ ]]; then
            # Ten digits or more is past any budget, and too long for bash's arithmetic to be trusted.
            if (( ${#after} > 9 )); then wait=$((FETCH_WAIT_BUDGET + 1)); else wait="$((10#$after))"; fi
        elif [[ -n "$after" ]] && at="$(date -u -d "$after" +%s 2> /dev/null)"; then
            wait="$((at - $(date -u +%s)))"
            (( wait > 0 )) || wait=0
        fi
        (( waited + wait <= FETCH_WAIT_BUDGET )) || break
        sleep "$wait"
        waited=$((waited + wait)); pause=$((pause * 2)); attempt=$((attempt + 1))
    done
    die "failed to download $1"
}

# verify_signed <key file> <signature> <signed file> <fingerprint...> (#2210): the detached OpenPGP
# signature is good for the file, made by a key of the committed key file whose primary fingerprint is
# one of those given. gpgv exiting 0 is not enough: a key file may hold many keys (Apache's KEYS does),
# so the signer is read from the status lines and must be a pinned one, and an expired, revoked or
# unknown key fails.
verify_signed() {
    local key="$1" sig="$2" data="$3" home status ok=1 f
    shift 3
    home="$(mktemp -d)"
    chmod 700 "$home"
    gpg --homedir "$home" --batch --quiet --dearmor < "$key" > "$home/ring.gpg" 2> /dev/null || { rm -rf "$home"; die "$key is not an armored OpenPGP key"; }
    status="$(GNUPGHOME="$home" gpgv --keyring "$home/ring.gpg" --status-fd 1 "$sig" "$data" 2> /dev/null)" || ok=0
    rm -rf "$home"
    (( ok )) || die "$sig is not a good signature of $(basename "$data") by a key of $key"
    grep -q '^\[GNUPG:\] GOODSIG ' <<<"$status" || die "$sig has no good signature"
    ! grep -qE '^\[GNUPG:\] (BADSIG|ERRSIG|EXPSIG|EXPKEYSIG|REVKEYSIG) ' <<<"$status" || die "$sig is signed by an expired, revoked or unknown key"
    for f in "$@"; do
        # VALIDSIG <signing key> <date> <ts> <expiry> <version> <reserved> <algo> <hash> <class> <primary>
        awk -v want="$f" '$1 == "[GNUPG:]" && $2 == "VALIDSIG" && toupper($12) == want { found = 1 } END { exit !found }' <<<"$status" && return 0
    done
    die "$sig is signed by a key that is not one of the pinned fingerprints"
}

# replace_once <file> <old> <new>: rewrites the one occurrence of <old> in <file>, as a literal, and
# fails when it is there zero or several times, so a rewrite never lands on a line it did not mean.
# Byte-stable: nothing else in the file changes, and two engines on two machines write the same.
replace_once() {
    local file="$1" old="$2" new="$3" count
    [[ "$old" != "$new" ]] && {
        count="$(grep -cF -- "$old" "$file" || true)"
        [[ "$count" == 1 ]] || die "'$old' occurs $count times in $file, not once"
        OLD="$old" NEW="$new" perl -0pi -e 's/\Q$ENV{OLD}\E/$ENV{NEW}/' "$file"
    }
    return 0
}

# ours_filter: the jq test for this repository's own PR, never a fork's of the same branch name.
ours_filter() { printf 'select(.headRepositoryOwner.login == "%s" and .isCrossRepository == false)' "$(manifest_repo | cut -d/ -f1)"; }

# declined_version <item> <version>: a closed, unmerged PR of this repository on upstream/<item>
# carried <version> (the marker pr.sh writes, pending or not): Sanne declined it, and neither plan
# nor verify takes it again. An unanswerable query reads as declined (fail closed).
declined_version() {
    local n
    n="$(gh pr list -R "$(manifest_repo)" --head "upstream/$1" --state closed --limit 200 \
            --json body,mergedAt,headRepositoryOwner,isCrossRepository 2>/dev/null \
        | jq -r --arg m "<!-- upstream-watch: $1 $2 -->" --arg p "<!-- upstream-watch: $1 $2, pending -->" \
            "[.[] | $(ours_filter) | select(.mergedAt == null and ((.body | contains(\$m)) or (.body | contains(\$p))))] | length" 2>/dev/null)" \
        || n=""
    [[ "$n" =~ ^[0-9]+$ ]] || return 0
    [[ "$n" != 0 ]]
}

# cooled <item> <version>: the item's cooling period has passed since the publisher dated the
# version; a version the publisher does not date is not cooled. Needs the item's source loaded.
cooled() {
    local secs rel
    secs="$(duration_seconds "$(item "$1" cooling)")"
    (( secs > 0 )) || return 0
    rel="$(src_released_at "$2")" || return 1
    (( rel + secs <= $(date -u +%s) ))
}
