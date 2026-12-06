#!/usr/bin/env bash
# Installs Ubuntu packages on a GitHub runner without letting a slow mirror eat the job (#1993).
#
#   sudo .github/scripts/apt-install.sh <package>...
#
# A runner's apt reads its archive from a mirror list (/etc/apt/apt-mirrors.txt), Azure's first.
# When that mirror crawls (seen at ~90 kB/s), apt keeps receiving data, so its own
# Acquire::http::Timeout never fires and a plain `apt-get update && apt-get install` runs into
# the job's timeout with no output.
# So the two network phases, the index update and the package download, are each bounded
# with `timeout`, and a phase that stalls or fails drops the mirror apt tried first and runs
# again.
# Killing either phase is safe: neither touches the installed system.
# The install itself runs only once everything is downloaded, with --no-download, so dpkg is
# never interrupted and never waits on the network.
# The runner's resolver has also failed every ubuntu.com name for hours at a time (#2146), and
# then each index waits out the resolver on every listed mirror.
# So the list gains a mirror outside ubuntu.com, and mirrors whose host does not resolve are
# dropped before the first attempt; the archive's signatures are checked whichever mirror serves it.
# Each failed attempt drops one mirror, so with three ubuntu.com mirrors ahead of it the fallback
# was never tried first when all three timed out (#2388). So the last attempt keeps only the
# fallback when it is listed, whatever the list's length, and the bound stays three attempts.
# The runner image also lists sources of its own, such as packages.microsoft.com, and one answering
# 403 failed every attempt's update, each dropping a mirror that was never the problem (#2699).
# None of the packages a workflow installs come from them, so apt reads only Ubuntu's ubuntu.sources
# and the sources a caller names in APT_KEEP_SOURCES (install-incus.sh names Zabbly's), from a copy;
# the image's own files are left as they are.
set -euo pipefail

if [ $# -eq 0 ]; then
    echo "usage: $0 <package>..." >&2
    exit 2
fi

ATTEMPTS=${APT_ATTEMPTS:-3}
PHASE_TIMEOUT=${APT_PHASE_TIMEOUT:-120}
MIRRORS=${APT_MIRRORS:-/etc/apt/apt-mirrors.txt}
# Empty for none.
FALLBACK_MIRROR=${APT_FALLBACK_MIRROR-https://mirrors.edge.kernel.org/ubuntu/}
RESOLVE_TIMEOUT=${APT_RESOLVE_TIMEOUT:-15}
SOURCES_DIR=${APT_SOURCES_DIR:-/etc/apt/sources.list.d}
# File names in SOURCES_DIR, beside ubuntu.sources, that apt reads; space separated.
KEEP_SOURCES="ubuntu.sources ${APT_KEEP_SOURCES:-}"
# For a mirror that fails rather than stalls: apt's own retry, then the next mirror.
NET_OPTS=(-o Acquire::Retries=3 -o Acquire::http::Timeout=30 -o Acquire::https::Timeout=30)
export DEBIAN_FRONTEND=noninteractive

# Rewrites the mirror list with only the given line numbers, keeping the file's owner and mode;
# no `sed -i`, which BSD sed reads differently.
keep_lines() {
    awk -v keep=" $* " 'index(keep, " " NR " ")' "$MIRRORS" > "$MIRRORS.isx-tmp"
    cat "$MIRRORS.isx-tmp" > "$MIRRORS"
    rm -f "$MIRRORS.isx-tmp"
}

# Lists the fallback mirror last, then drops every mirror whose host does not resolve, unless none does.
prepare_mirrors() {
    [ -f "$MIRRORS" ] || return 0
    # The fallback carries amd64's archive only, so a ports list (arm64 runners) gets none.
    if [ -n "$FALLBACK_MIRROR" ] && ! grep -q 'ubuntu-ports' "$MIRRORS" \
        && ! awk -v m="$FALLBACK_MIRROR" '$1 == m { found = 1 } END { exit !found }' "$MIRRORS"; then
        local last
        [ ! -s "$MIRRORS" ] || [ -z "$(tail -c 1 "$MIRRORS")" ] || echo >> "$MIRRORS"
        # apt tries an entry without priority:N after every one with it, so then the fallback goes untagged.
        last=$(awk '!/^[[:space:]]*(#|$)/ {
                if (!match($0, /priority:[0-9]+/)) { untagged = 1; next }
                p = substr($0, RSTART + 9, RLENGTH - 9) + 0; if (p > max) max = p
            } END { print untagged ? "" : max + 0 }' "$MIRRORS")
        if [ -n "$last" ]; then
            printf '%s\tpriority:%d\n' "$FALLBACK_MIRROR" "$((last + 1))" >> "$MIRRORS"
        else
            printf '%s\n' "$FALLBACK_MIRROR" >> "$MIRRORS"
        fi
    fi
    local dir n=0 live=0 line host resolved=() dropped=()
    dir=$(mktemp -d)
    while IFS= read -r line; do
        n=$((n + 1))
        [[ "$line" =~ ^[[:space:]]*(#|$) ]] && continue
        host=${line#"${line%%[![:space:]]*}"}
        host=${host%%[[:space:]]*}
        host=${host#*://}
        host=${host%%[/:]*}
        # in parallel: a host that does not resolve costs the resolver's whole timeout
        { timeout "$RESOLVE_TIMEOUT" getent ahosts "$host" > /dev/null && touch "$dir/$n"; } &
    done < "$MIRRORS"
    wait
    n=0
    while IFS= read -r line; do
        n=$((n + 1))
        if [[ "$line" =~ ^[[:space:]]*(#|$) ]]; then
            resolved+=("$n")
        elif [ -f "$dir/$n" ]; then
            resolved+=("$n")
            live=$((live + 1))
        else
            dropped+=("${line%%[[:space:]]*}")
        fi
    done < "$MIRRORS"
    rm -rf "$dir"
    [ ${#dropped[@]} -gt 0 ] || return 0
    if [ "$live" -eq 0 ]; then
        echo "::warning::apt-install: no mirror's host resolves, keeping them all: ${dropped[*]}"
        return 0
    fi
    echo "::warning::apt-install: dropping mirrors whose host does not resolve: ${dropped[*]}"
    keep_lines "${resolved[@]}"
}

# Drops the mirror apt tries first (the lowest priority:N, else the first line) when another remains.
drop_first_mirror() {
    [ -f "$MIRRORS" ] || return 0
    local entries first
    entries=$(grep -Ecv '^[[:space:]]*(#|$)' "$MIRRORS" || true)
    [ "$entries" -gt 1 ] || return 0
    first=$(awk '!/^[[:space:]]*(#|$)/ {
            p = 1e9
            if (match($0, /priority:[0-9]+/)) p = substr($0, RSTART + 9, RLENGTH - 9) + 0
            if (best == "" || p < bestp) { best = NR; bestp = p }
        } END { print best }' "$MIRRORS")
    echo "apt-install: dropping mirror $(awk -v n="$first" 'NR == n { print $1 }' "$MIRRORS")"
    keep_lines $(awk -v n="$first" 'NR != n { print NR }' "$MIRRORS")
}

# Keeps only the fallback mirror for the last attempt, when it is listed and another is too.
keep_only_fallback() {
    [ -n "$FALLBACK_MIRROR" ] && [ -f "$MIRRORS" ] || return 1
    local line
    line=$(awk -v m="$FALLBACK_MIRROR" '$1 == m { print NR; exit }' "$MIRRORS")
    [ -n "$line" ] || return 1
    [ "$(grep -Ecv '^[[:space:]]*(#|$)' "$MIRRORS" || true)" -gt 1 ] || return 1
    echo "apt-install: last attempt, keeping only the fallback mirror $FALLBACK_MIRROR"
    keep_lines "$line"
}

# Copies the kept sources into a directory of their own and points every apt-get call at it.
# Expanded as ${SOURCE_OPTS[@]+...}: bash 3.2 (macOS, where the test runs it) calls an empty array unbound.
# The update keeps the lists of the sources left out (List-Cleanup=0), so the image's apt state stays as it was.
SOURCE_OPTS=()
only_kept_sources() {
    [ -d "$SOURCES_DIR" ] || return 0
    local kept f name left=()
    kept=$(mktemp -d)
    # shellcheck disable=SC2064 # expanded now: kept is local
    trap "rm -rf '$kept'" EXIT
    for f in "$SOURCES_DIR"/*.list "$SOURCES_DIR"/*.sources; do
        [ -f "$f" ] || continue
        name=${f##*/}
        if [[ " $KEEP_SOURCES " == *" $name "* ]]; then
            cp "$f" "$kept/"
        else
            left+=("$name")
        fi
    done
    # a typo, a renamed source or one apt does not read would otherwise leave a repository out unsaid,
    # and fail later as no candidate
    for name in $KEEP_SOURCES; do
        if [ -f "$kept/$name" ]; then
            continue
        elif [ -f "$SOURCES_DIR/$name" ]; then
            echo "::warning::apt-install: apt does not read $SOURCES_DIR/$name: a source's name ends in .list or .sources"
        else
            echo "::warning::apt-install: $SOURCES_DIR has no $name to read"
        fi
    done
    [ ${#left[@]} -eq 0 ] || echo "apt-install: of sources.list.d, apt reads only ubuntu.sources and APT_KEEP_SOURCES, leaving out: ${left[*]}"
    SOURCE_OPTS=(-o "Dir::Etc::sourceparts=$kept" -o APT::Get::List-Cleanup=0)
}

# Runs one network phase under the time bound; reports and fails when it stalls or fails.
phase() {
    local what=$1 rc=0
    shift
    timeout "$PHASE_TIMEOUT" "$@" || rc=$?
    if [ "$rc" -eq 124 ]; then
        echo "::warning::apt-install: $what did not finish within ${PHASE_TIMEOUT}s"
    elif [ "$rc" -ne 0 ]; then
        echo "::warning::apt-install: $what failed (exit $rc)"
    fi
    return "$rc"
}

prepare_mirrors
only_kept_sources
for attempt in $(seq 1 "$ATTEMPTS"); do
    if phase "apt-get update (attempt $attempt)" apt-get -q "${NET_OPTS[@]}" ${SOURCE_OPTS[@]+"${SOURCE_OPTS[@]}"} update \
        && phase "downloading $* (attempt $attempt)" \
            apt-get -q "${NET_OPTS[@]}" ${SOURCE_OPTS[@]+"${SOURCE_OPTS[@]}"} install -y --download-only "$@"; then
        apt-get -qq ${SOURCE_OPTS[@]+"${SOURCE_OPTS[@]}"} install -y --no-download "$@"
        exit
    fi
    if [ "$attempt" -eq $((ATTEMPTS - 1)) ]; then
        keep_only_fallback || drop_first_mirror
    elif [ "$attempt" -lt "$ATTEMPTS" ]; then
        drop_first_mirror
    fi
done
echo "::error::apt-install: no attempt of $ATTEMPTS installed $*"
exit 1
