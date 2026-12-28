#!/bin/bash
# Riding out another service's outage in CI (#3795). GitHub has answered release downloads with
# 503 and 504 and let connections time out for most of an hour (#2042), and Fedora's mirror list
# has given dnf no usable URL (#3652), failing jobs no change caused.
# No helper weakens what it guards: a rerun verifies its download as the first run did, a pinned
# file is checked against its SHA-256 whether it was cached or downloaded, and the reachability check
# still needs a reply to arrive through the host's firewall.
#
# Sourced for its functions, or run as `net-retry.sh <function> <args...>`.

# The failures that are another service's outage, each as two entries: the pauses, in seconds,
# before each rerun, and the message as an extended regex. A new kind of outage is added here.
NET_RETRY_OUTAGES=(
    # isx's DownloadCache, once its own retries of a transient failure (a 5xx, a 429, a broken
    # connection) ran out: "Download failed: HTTP 504 from github.com for <url> (after 5 attempts)"
    '60 120 240' 'Download failed: .* \(after [0-9]+ attempts\)'
    # dnf, when no URL of a repository's metalink served its metadata: "Failed to download metadata
    # (metalink: "https://mirrors.fedoraproject.org/...") for repository "updates": Usable URL not
    # found". The next dnf has succeeded seconds later, so the pauses are shorter.
    '10 30 60' 'Failed to download metadata \(metalink: .*\) for repository .*: Usable URL not found'
)
# Pauses, in seconds, between rounds of the HTTPS reachability probe
NET_RETRY_PROBE_PAUSES=${NET_RETRY_PROBE_PAUSES:-10 30}

# Runs a command, and runs it again after a pause while the error that ended it is one of
# NET_RETRY_OUTAGES. Any other failure is returned at once, unretried.
retry_download_outage() {
    local log rc entry pause
    local -a pauses reruns=()  # reruns counts them per entry: one outage never uses up another's pauses
    log=$(mktemp)
    while :; do
        # Shown as it runs, so a build the job's timeout kills still leaves its output. The
        # pipeline's status is tee's: the command's own is written beside the log.
        { "$@" 2>&1 && echo 0 >"$log.rc" || echo $? >"$log.rc"; } | tee "$log"
        rc=$(cat "$log.rc")
        if [ "$rc" -eq 0 ] || ! entry=$(outage_entry "$(ending_error "$log")"); then
            rm -f "$log" "$log.rc"
            return "$rc"
        fi
        read -ra pauses <<<"${NET_RETRY_OUTAGES[entry]}"
        pause=${pauses[${reruns[entry]:-0}]:-}
        [ -n "$pause" ] || break
        reruns[entry]=$((${reruns[entry]:-0} + 1))
        echo "net-retry: the download failed on every attempt; running '$*' again in ${pause}s"
        sleep "$pause"
    done
    rm -f "$log" "$log.rc"
    echo "net-retry: the download failed again after ${#pauses[@]} reruns of '$*' for the same outage"
    return "$rc"
}

# What a failed command's output says ended it: isx's own error line for a build, which prints
# diagnostics after it, and else the last line. An outage named anywhere else did not end the command:
# a build goes on, and says so, when an optional package could not be downloaded.
ending_error() {
    local error
    error=$(grep -E 'Build failed for [^ ]+: ' "$1" | tail -n 1)
    if [ -z "$error" ]; then
        grep '[^[:space:]]' "$1" | tail -n 1
        return
    fi
    echo "$error"
    # A tool's run: step, such as docker's dnf install, is named there by its exit code alone
    [[ $error =~ \(exit\ code\ [0-9]+\)$ ]] || return 0
    failed_command_error "$1"
}

# The last line that the command isx last reported as failed printed. isx's Container shows the
# output indented under its title, up to an empty line.
failed_command_error() {
    awk '{ match($0, /^ */) }
         /The failed command printed:$/ { inside = 1; title = RLENGTH; last = ""; next }
         inside && RLENGTH <= title { inside = 0 }
         inside && /[^[:space:]]/ { last = $0 }
         END { print last }' "$1"
}

# outage_entry <error>: where the outage's pauses are in NET_RETRY_OUTAGES. Fails when the error is
# no outage.
outage_entry() {
    local i
    for ((i = 0; i < ${#NET_RETRY_OUTAGES[@]}; i += 2)); do
        [[ $1 =~ ${NET_RETRY_OUTAGES[i + 1]} ]] || continue
        echo "$i"
        return 0
    done
    return 1
}

# Not sha256sum -c --status: macOS's sha256sum has no --status, and unit-tests-macos runs this too.
sha256_of() { sha256sum "$1" | cut -d' ' -f1; }

# fetch_pinned <url> <sha256> <file>: leaves the pinned download in <file>, which CI keeps in the
# Actions cache. A file already there that matches the pin is used as it is, with no request. A
# download takes the name only once it matches, so no other content is ever cached. curl's backoff
# is about four minutes of pauses, with no new attempt after ten. A transfer ends for being stalled,
# under 10 kB/s for a minute, never for its length: a VM image is over ten times gitleaks' size.
fetch_pinned() {
    local url=$1 sha=$2 file=$3
    if [ -f "$file" ]; then
        if [ "$(sha256_of "$file")" = "$sha" ]; then
            echo "net-retry: using the cached ${file##*/}"
            return 0
        fi
        echo "::warning::net-retry: the cached ${file##*/} does not match its pinned SHA-256; downloading it again"
        rm -f "$file"
    fi
    mkdir -p "$(dirname "$file")"
    echo "net-retry: downloading $url"
    curl -sSfL --retry 8 --retry-all-errors --retry-max-time 600 --connect-timeout 30 \
        --speed-limit 10000 --speed-time 60 -o "$file.part" "$url" || return
    if [ "$(sha256_of "$file.part")" != "$sha" ]; then
        rm -f "$file.part"
        echo "::error::net-retry: $url does not match its pinned SHA-256 $sha"
        return 1
    fi
    mv "$file.part" "$file"
}

# Any HTTP status from any of the URLs proves a reply came back through the host's firewall.
# Each round asks every URL, so github.com being down does not read as the host blocking
# HTTPS, and says which it was; only when none answers in any round does the check fail.
https_reply_from_any() {
    local pause url code err first=${1:?https_reply_from_any needs a URL}
    err=$(mktemp)
    for pause in $NET_RETRY_PROBE_PAUSES ""; do
        for url in "$@"; do
            code=$(curl -sS -m 20 -o /dev/null -w '%{http_code}' "$url" 2>"$err") || true
            if [ -n "$code" ] && [ "$code" != 000 ]; then
                [ "$url" = "$first" ] || echo "net-retry: $first did not reply but $url did: the host passes HTTPS replies"
                rm -f "$err"
                return 0
            fi
            echo "net-retry: no reply from $url: $(tr '\n' ' ' <"$err")"
        done
        [ -n "$pause" ] || break
        sleep "$pause"
    done
    rm -f "$err"
    echo "net-retry: none of $* replied in any round: the host does not pass HTTPS replies"
    return 1
}

if [ "${BASH_SOURCE[0]}" = "$0" ]; then
    set -euo pipefail
    case "${1:-}" in
        retry_download_outage|fetch_pinned|https_reply_from_any) "$@" ;;
        *) echo "usage: $0 retry_download_outage <command...> | fetch_pinned <url> <sha256> <file> | https_reply_from_any <url...>" >&2; exit 2 ;;
    esac
fi
