#!/bin/bash
# Whether every job a run of test-integration.yml needed passed: the one check that says so,
# whichever jobs the run's changes skipped (#3245, ci-changes.sh).
#
#   NEEDS        the run's needs context as JSON: each job's result and outputs
#   UNIT_JOBS    the jobs that must pass when changes said unit=true
#   FULL_JOBS    the jobs that must pass when changes said full=true
#   FALLBACKS    <twin>:<job> pairs: the twin must pass when <job>'s fell-back output is true
#   OTHER_JOBS   the jobs whose result says nothing alone: a route, and the job that cancels the run
#
# It fails when the changes job did not pass or gave no selection (unit and full each true or false,
# full only with unit), when a job that had to pass did not, and when any
# other job failed or was cancelled. A job it was not told about fails it too, so a new job is
# classified before the check can pass (CiSelectionWorkflowTest holds the lists to the workflow).
#
# Bash 3.2: unit-tests-macos runs its test on macOS.

set -euo pipefail

: "${NEEDS:?}" "${UNIT_JOBS?}" "${FULL_JOBS?}" "${FALLBACKS?}" "${OTHER_JOBS?}"

failed=0
fail() {
    echo "::error::$1"
    failed=1
}

result() { jq -r --arg j "$1" '.[$j].result // "missing"' <<<"$NEEDS"; }
output() { jq -r --arg j "$1" --arg o "$2" '.[$j].outputs[$o] // ""' <<<"$NEEDS"; }

if [ "$(result changes)" != success ]; then
    fail "changes did not pass ($(result changes)), so no job knows whether it was needed"
    exit 1
fi
unit=$(output changes unit)
full=$(output changes full)
echo "Needed: unit=$unit full=$full"
# A selection it cannot read requires nothing, so it would pass with every job skipped
case "$unit/$full" in
    true/true|true/false|false/false) ;;
    *)
        fail "changes said unit='$unit' full='$full', which is no selection, so no job knows whether it was needed"
        exit 1 ;;
esac

# required JOB...: each must have passed
required() {
    local job
    for job in "$@"; do
        r=$(result "$job")
        if [ "$r" = success ]; then echo "passed: $job"; else fail "$job was needed and is $r"; fi
    done
}

known=" changes "
for job in $UNIT_JOBS $FULL_JOBS $OTHER_JOBS; do known="$known$job "; done
for pair in $FALLBACKS; do known="$known${pair%%:*} "; done

if [ "$unit" = true ]; then required $UNIT_JOBS; fi
if [ "$full" = true ]; then required $FULL_JOBS; fi
for pair in $FALLBACKS; do
    twin=${pair%%:*}
    job=${pair#*:}
    if [ "$(output "$job" fell-back)" = true ]; then required "$twin"; fi
done

for job in $(jq -r 'keys[]' <<<"$NEEDS"); do
    case "$known" in
        *" $job "*) ;;
        *) fail "$job is a job ci-result does not know whether to require" ;;
    esac
    case " $OTHER_JOBS " in *" $job "*) continue ;; esac
    r=$(result "$job")
    case "$r" in
        failure|cancelled) fail "$job is $r" ;;
    esac
done

if [ "$failed" -ne 0 ]; then exit 1; fi
echo "Every job this run needed passed"
