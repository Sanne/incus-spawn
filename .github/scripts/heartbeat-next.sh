#!/bin/bash
# Starts a runner heartbeat's next run, which waits before it asks the runner again (#3276).
#
# GitHub runs a scheduled workflow when it has room, which has meant every few hours rather than
# every 10 minutes, and runner-route.sh sends jobs to the project's runner only after a heartbeat
# completed within 25 minutes. So each heartbeat run ends by dispatching the next one on main, with
# `chained` set, and its schedule stays only to start the chain again if it ever stops.
#
# Only the newest chain carries on: a run that sees a newer run of its workflow not yet completed
# (the schedule's, or one started by hand) starts none, so two chains never become many. When
# GitHub cannot be asked, the run starts the next one anyway, since a second chain ends at its
# next turn while a chain that stops waits for the schedule.
#
#   heartbeat-next.sh WORKFLOW     with GH_TOKEN (actions: write), GITHUB_REPOSITORY, GITHUB_RUN_ID

set -u

workflow=${1:?usage: heartbeat-next.sh WORKFLOW}
: "${GITHUB_REPOSITORY:?}" "${GITHUB_RUN_ID:?}"
TRIES=${HEARTBEAT_NEXT_TRIES:-3}
PAUSE=${HEARTBEAT_NEXT_PAUSE:-10}   # the tests set it to 0

case "$GITHUB_RUN_ID" in ''|*[!0-9]*) echo "GITHUB_RUN_ID is not a run id: $GITHUB_RUN_ID" >&2; exit 1 ;; esac

newer=$(gh api "repos/$GITHUB_REPOSITORY/actions/workflows/$workflow/runs?per_page=20" \
    --jq "[.workflow_runs[] | select(.id > $GITHUB_RUN_ID and .status != \"completed\") | .id] | first // \"\"" \
    2>/dev/null) || newer=""
case "$newer" in
    '') ;;
    *[!0-9]*) ;;
    *) echo "Run $newer of $workflow is newer and carries on, so this run starts no other"; exit 0 ;;
esac

for try in $(seq 1 "$TRIES"); do
    if gh workflow run "$workflow" -R "$GITHUB_REPOSITORY" --ref main -f chained=true; then
        echo "The next heartbeat is started"
        exit 0
    fi
    [ "$try" -lt "$TRIES" ] && sleep "$PAUSE"
done
echo "::warning::Could not start the next heartbeat: the project's runner gets no routed job until the schedule runs $workflow again"
exit 1
