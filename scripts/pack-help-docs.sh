#!/bin/sh
# Pack isx's embedded Markdown documentation into a single deterministic gzipped
# resource for HelpContext (`isx ask`), which shrinks the CLI native binary against one
# uncompressed resource per page (docs/dev/PERFORMANCE-NOTES.md, "The CLI without Quarkus'
# container, and its documentation packed").
set -eu

REPO_ROOT="${1:?usage: pack-help-docs.sh <repo-root> <output-gz>}"
OUT_FILE="${2:?usage: pack-help-docs.sh <repo-root> <output-gz>}"

mkdir -p "$(dirname "$OUT_FILE")"

emit() {
    rel="$1"
    printf -- '--- %s ---\n' "$rel"
    cat "$REPO_ROOT/$rel"
    printf '\n\n'
}

# Written whole before gzip runs: plain sh has no pipefail, so in a pipeline a missing page's
# failing cat would be hidden behind gzip's exit status.
TMP_FILE="$OUT_FILE.tmp"
{
    emit "README.md"
    for f in $(cd "$REPO_ROOT" && LC_ALL=C ls docs/*.md 2>/dev/null | LC_ALL=C sort); do
        emit "$f"
    done
    for f in $(cd "$REPO_ROOT" && LC_ALL=C ls docs/guides/*.md 2>/dev/null | LC_ALL=C sort); do
        emit "$f"
    done
    emit "DESIGN.md"
    for f in $(cd "$REPO_ROOT" && LC_ALL=C ls design/*.md 2>/dev/null | LC_ALL=C sort); do
        emit "$f"
    done
} > "$TMP_FILE"
gzip -n -9 < "$TMP_FILE" > "$OUT_FILE"
rm -f "$TMP_FILE"
