#!/usr/bin/env bash
# Uploads a source RPM to COPR and waits for its build (#3808, design/upstream.md "COPR is published
# without its client").
#
#   COPR_LOGIN=... COPR_USERNAME=... COPR_TOKEN=... publish-copr.sh <project> <source rpm>
#
# Fails when COPR refuses the upload, when the build fails or is canceled, and when it has not
# ended in time. The upload is never sent twice: COPR would build the package twice.
#
# Bash 3.2: unit-tests-macos runs its test on macOS.
set -euo pipefail

[ $# -eq 2 ] || { echo "usage: publish-copr.sh <project> <source rpm>" >&2; exit 2; }
project=$1
srpm=$2
# Set by PublishCoprScriptTest alone
url=${COPR_URL:-https://copr.fedorainfracloud.org}
poll=${COPR_POLL_SECONDS:-30}
limit=${COPR_LIMIT_SECONDS:-5400}

fail() {
    echo "::error::publish-copr: $*" >&2
    exit 1
}
for name in COPR_LOGIN COPR_USERNAME COPR_TOKEN; do
    [ -n "${!name:-}" ] || fail "$name is not set"
done
[ -f "$srpm" ] || fail "there is no source RPM at $srpm"

private=$(mktemp -d "${RUNNER_TEMP:-/tmp}/publish-copr.XXXXXX")
trap 'rm -rf "$private"' EXIT
# In a file, since any process on the machine can read curl's command line.
host=${url#*://}
printf 'machine %s login %s password %s\n' "${host%%[:/]*}" "$COPR_LOGIN" "$COPR_TOKEN" > "$private/netrc"
unset COPR_LOGIN COPR_TOKEN
jq -n --arg owner "$COPR_USERNAME" --arg project "$project" \
    '{ownername: $owner, projectname: $project}' > "$private/json"

# COPR reads the build's options from a file part named json, not from a form field.
echo "Uploading $(basename "$srpm") to $COPR_USERNAME/$project"
answer=$(curl -sS --fail-with-body --connect-timeout 30 --max-time 1800 --netrc-file "$private/netrc" \
    -F "json=@$private/json;type=application/json;filename=json" \
    -F "pkgs=@$srpm;type=application/x-rpm" \
    "$url/api_3/build/create/upload") || fail "COPR did not take the upload: $(tr '\r\n' '  ' <<<"$answer")"
rm -f "$private/netrc"
id=$(jq -er '.id // .items[0].id | numbers' <<<"$answer") \
    || fail "COPR's answer to the upload names no build: $(tr '\r\n' '  ' <<<"$answer")"
build=$url/coprs/build/$id
echo "COPR build: $build"

# Reading a build takes no token. A read that fails is tried again until the time is up.
last=
deadline=$((SECONDS + limit))
while true; do
    state=$(curl -sSf --connect-timeout 30 --max-time 60 "$url/api_3/build/$id" | jq -r '.state // empty') || state=
    if [ -n "$state" ] && [ "$state" != "$last" ]; then
        echo "$(date +%H:%M:%S) build $id: $state"
        last=$state
    fi
    case "$state" in
        succeeded|skipped) exit 0 ;;
        failed|canceled) fail "the COPR build $state: $build" ;;
    esac
    [ "$SECONDS" -lt "$deadline" ] || fail "the COPR build has not ended after $limit seconds, last seen ${last:-unread}: $build"
    sleep "$poll"
done
