#!/bin/bash
# Which jobs of test-integration.yml a pull request's changes need (#3245).
#
#   ci-changes.sh            reads the changed paths on stdin, one per line, and prints
#                            unit=true|false and full=true|false for $GITHUB_OUTPUT
#   ci-changes.sh --docs     prints the documentation patterns, one per line
#
# Each path is one of three kinds, by the first list below it matches:
#   - documentation: needs no job here (docs-gates.yml tests it);
#   - read only by the unit tests: needs the unit jobs;
#   - anything else: needs every job. A path no list names, a new directory or a renamed
#     module included, therefore runs everything; a list only ever lets a job be skipped.
# unit is true when any path is not documentation, full when any path is of the third kind.
# No path at all runs everything too.
#
# The patterns are GitHub's: ** matches across directories, * within one.
# DOCS is docs-gates.yml's paths and test-integration.yml's push paths-ignore (DocsGatesWorkflowTest).
#
# Bash 3.2: unit-tests-macos runs its test on macOS.

set -euo pipefail

DOCS=(
    '*.md'
    'docs/**'
    'site/**'
    'LICENSE'
    'design/**'
    '.claude/**'
    '.github/workflows/pages.yml'
)

# Paths that need every job although a pattern of UNIT_ONLY matches them.
ALWAYS_FULL=(
    '.github/workflows/test-integration.yml'
    '.github/workflows/build-appliance.yml'
    'bench/isxbench.py'
    # isx-integration-tests-native swaps each in (.github/scripts/test-previous-release-config.sh)
    'common/src/test/resources/config-compat/**'
)

# Paths no job of test-integration.yml reads but the unit tests: tests, other workflows and
# the scripts they alone run, and tools for people.
UNIT_ONLY=(
    'cli/src/test/**'
    'common/src/test/**'
    'proxy/src/test/**'
    '.github/workflows/*.yml'
    '.github/scripts/release-sha256sums.sh'
    '.github/scripts/publish-copr.sh'
    '.github/scripts/check-pgo-quality.sh'
    '.github/scripts/update-homebrew-formula.sh'
    '.github/scripts/macos-keychain-smoke.sh'
    '.github/scripts/base-image-sums.sh'
    '.github/scripts/verify-base-image-sums.sh'
    '.github/scripts/test-gitleaks-allowlist.sh'
    'scripts/pgo-merge.sh'
    'scripts/check-macos-minos.py'
    'scripts/local-incus.sh'
    'scripts/tui-demo.sh'
    'scripts/verify-tool-checksum.sh'
    'scripts/macos-keychain-deny-check.sh'
    'scripts/agent-install/**'
    'bench/**'
    'upstream/engine/**'
    'upstream/test/**'
    'upstream/manifest.yaml'
    'integrations/**'
    'packaging/**'
    'jbang-catalog.json'
    'release.sh'
)

# A GitHub path pattern as an extended regular expression.
regex() {
    printf '%s' "$1" | sed -e 's/[.+^$()|{}\\]/\\&/g' -e 's/\*\*/@@/g' -e 's/\*/[^\/]*/g' -e 's/@@/.*/g'
}

# PATTERN... as one anchored regular expression that matches a path any of them matches.
# Built once per list, before the paths are read, so a change of thousands of files reads fast.
alternation() {
    local pattern all=
    for pattern in "$@"; do all="$all${all:+|}$(regex "$pattern")"; done
    printf '^(%s)$' "$all"
}

if [ "${1:-}" = --docs ]; then
    printf '%s\n' "${DOCS[@]}"
    exit 0
fi
if [ $# -gt 0 ]; then
    echo "usage: ci-changes.sh [--docs] < changed-paths" >&2
    exit 2
fi

DOCS_RE=$(alternation "${DOCS[@]}")
ALWAYS_FULL_RE=$(alternation "${ALWAYS_FULL[@]}")
UNIT_ONLY_RE=$(alternation "${UNIT_ONLY[@]}")

unit=false
full=false
any=false
while IFS= read -r path || [ -n "$path" ]; do
    [ -n "$path" ] || continue
    any=true
    if [[ "$path" =~ $DOCS_RE ]]; then continue; fi
    unit=true
    if [[ "$path" =~ $ALWAYS_FULL_RE ]] || ! [[ "$path" =~ $UNIT_ONLY_RE ]]; then
        full=true
        # Nothing a later path holds changes the answer
        break
    fi
done

if [ "$any" = false ]; then
    unit=true
    full=true
fi
echo "unit=$unit"
echo "full=$full"
