#!/bin/bash
# Riding out another service's outage in CI. GitHub has answered release downloads with 503 and
# 504 and let connections time out for most of an hour (#2042), and Fedora's mirrors have given a
# guest's dnf no usable URL for its metadata (#3652), failing jobs no change caused.
# No helper weakens what it guards: a rerun verifies its download as the first run did,
# and the reachability check still needs a reply to arrive through the host's firewall.
#
# Sourced for its functions, or run as `net-retry.sh <function> <args...>`.

# Pauses, in seconds, before each rerun of a command whose download isx gave up on
NET_RETRY_PAUSES=${NET_RETRY_PAUSES:-60 120 240}
# Pauses, in seconds, before each rerun of a dnf that Fedora's metalink gave no usable URL: shorter,
# since the next dnf in the same guest, seconds later, has succeeded
NET_RETRY_DNF_PAUSES=${NET_RETRY_DNF_PAUSES:-10 30 60}
# Pauses, in seconds, between rounds of the HTTPS reachability probe
NET_RETRY_PROBE_PAUSES=${NET_RETRY_PROBE_PAUSES:-10 30}

# isx's DownloadCache, once its own retries of a transient failure (a 5xx, a 429, a broken
# connection) ran out: "Download failed: HTTP 504 from github.com for <url> (after 5 attempts)"
NET_RETRY_EXHAUSTED='Download failed: .* \(after [0-9]+ attempts\)'

# dnf, when no URL of a repository's metalink served its metadata: "Failed to download metadata
# (metalink: "https://mirrors.fedoraproject.org/...") for repository "updates": Usable URL not found"
NET_RETRY_NO_MIRROR='Failed to download metadata \(metalink: .*\) for repository .*: Usable URL not found'

# Runs a command, and runs it again after a pause while it failed only because isx's own
# download retries ran out. Any other failure is returned at once, unretried.
retry_download_outage() { rerun_while_failing_with "$NET_RETRY_EXHAUSTED" "$NET_RETRY_PAUSES" "$@"; }

# The same for a dnf that found no usable mirror. It stopped at the metadata, so it installed nothing.
retry_dnf_outage() { rerun_while_failing_with "$NET_RETRY_NO_MIRROR" "$NET_RETRY_DNF_PAUSES" "$@"; }

# rerun_while_failing_with <regex> <pauses> <command...>
rerun_while_failing_with() {
    local pattern=$1 pauses=$2 log rc pause
    shift 2
    log=$(mktemp)
    for pause in $pauses ""; do
        # Shown as it runs, so a build the job's timeout kills still leaves its output. The
        # pipeline's status is tee's: the command's own is written beside the log.
        { "$@" 2>&1 && echo 0 >"$log.rc" || echo $? >"$log.rc"; } | tee "$log"
        rc=$(cat "$log.rc")
        if [ "$rc" -eq 0 ] || ! grep -Eq "$pattern" "$log"; then
            rm -f "$log" "$log.rc"
            return "$rc"
        fi
        [ -n "$pause" ] || break
        echo "net-retry: the download failed on every attempt; running '$*' again in ${pause}s"
        sleep "$pause"
    done
    rm -f "$log" "$log.rc"
    echo "net-retry: the download failed on every run of '$*'"
    return "$rc"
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
        retry_download_outage|retry_dnf_outage|https_reply_from_any) "$@" ;;
        *) echo "usage: $0 retry_download_outage|retry_dnf_outage <command...> | https_reply_from_any <url...>" >&2; exit 2 ;;
    esac
fi
