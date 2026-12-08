#!/bin/bash
# The native host isx mcp creates an instance and delegates a task in it (#3030).
#
# Runs on the host, with tpl-minimal built. It builds tpl-test-delegate with the fixture tool
# test-claude-worker.yaml, a stub `claude` that records each call and exits 0, so the delegate's
# worker runs and ends without a real agent. The fixture is named claude, which overrides the
# built-in tool, its proxy entries and its credential check, so it is in the tools directory only
# while this script runs. The script approves the template in mcp.yaml and restores both on exit.
#
# An isx built from main after 0.6.2 failed every delegate on a host: a log record made on a
# virtual thread broke smallrye's HostName in the native image. This drives the same tool calls
# through the same binary.
#
# Usage: bash .github/scripts/test-mcp-delegate.sh

set -u

HERE=$(cd "$(dirname "$0")" && pwd)
CONFIG=~/.config/incus-spawn
WORKER=$CONFIG/tools/test-claude-worker.yaml
INSTANCE=""
BUILT=""
LOG=$(mktemp -d)
FAIL=0

fail() { printf '  \033[31mFAIL\033[0m  %s\n' "$1"; [ -n "${2:-}" ] && printf '         %s\n' "$2" | head -c 2000; FAIL=1; }
pass() { printf '  \033[32mPASS\033[0m  %s\n' "$1"; }

cleanup() {
    [ -n "${MCP_PID:-}" ] && kill "$MCP_PID" 2>/dev/null
    [ -n "$INSTANCE" ] && isx destroy "$INSTANCE" --skip-confirmation >/dev/null 2>&1
    [ -n "$BUILT" ] && isx destroy tpl-test-delegate --skip-confirmation >/dev/null 2>&1
    rm -f "$WORKER" "$CONFIG/images/test-delegate.yaml"
    if [ -e "$LOG/mcp.yaml" ]; then cp "$LOG/mcp.yaml" "$CONFIG/mcp.yaml"; else rm -f "$CONFIG/mcp.yaml"; fi
    rm -rf "$LOG"
}
trap cleanup EXIT

echo "========================================"
echo " Native isx mcp: create_instance and delegate (#3030)"
echo "========================================"

[ -e "$CONFIG/mcp.yaml" ] && cp "$CONFIG/mcp.yaml" "$LOG/mcp.yaml"
mkdir -p "$CONFIG/images" "$CONFIG/tools"
BUILT=1
printf 'name: tpl-test-delegate\nparent: tpl-minimal\ntools:\n  - claude\n' > "$CONFIG/images/test-delegate.yaml"
cp "$HERE/../test-fixtures/tools/test-claude-worker.yaml" "$WORKER"
if ! bash "$HERE/net-retry.sh" retry_download_outage isx build tpl-test-delegate --yes > "$LOG/build" 2>&1; then
    cat "$LOG/build"
    fail "isx builds tpl-test-delegate"
    exit 1
fi
printf 'templates: [tpl-test-delegate]\n' > "$CONFIG/mcp.yaml"

coproc MCP { exec isx mcp 2> "$LOG/stderr"; }
MCP_PID=$MCP_PID
exec {TO_MCP}>&"${MCP[1]}" {FROM_MCP}<&"${MCP[0]}"
ID=0

# Sends one JSON-RPC request and prints its response, skipping notifications; fails after 300 s
call() {
    ID=$((ID + 1))
    jq -cn --argjson id "$ID" --arg method "$1" --argjson params "$2" \
        '{jsonrpc: "2.0", id: $id, method: $method, params: $params}' >&"$TO_MCP"
    local line
    while IFS= read -r -t 300 line <&"$FROM_MCP"; do
        if [ "$(jq -r '.id // empty' <<< "$line")" = "$ID" ]; then
            printf '%s\n' "$line"
            return 0
        fi
    done
    echo "no response to $1 (isx mcp's stderr: $(tail -c 1500 "$LOG/stderr"))" >&2
    return 1
}
tool() { call tools/call "$(jq -cn --arg name "$1" --argjson args "$2" '{name: $name, arguments: $args}')"; }
# Whether a tool call's result is not an error
ok() { jq -e '.result and (.result.isError | not)' <<< "$1" >/dev/null; }
text() { jq -r '.result.content[0].text // .error.message // .' <<< "$1"; }

call initialize '{"protocolVersion": "2025-06-18", "capabilities": {}, "clientInfo": {"name": "ci", "version": "1"}}' > /dev/null \
    || { fail "isx mcp answers initialize"; exit 1; }
printf '%s\n' '{"jsonrpc": "2.0", "method": "notifications/initialized"}' >&"$TO_MCP"

out=$(tool create_instance '{"template": "tpl-test-delegate", "name_hint": "delegate"}')
if ok "$out"; then
    INSTANCE=$(jq -r '.result.structuredContent.instance' <<< "$out")
    pass "create_instance made $INSTANCE"
else
    fail "create_instance" "$(text "$out")"
    exit 1
fi

out=$(tool delegate "$(jq -cn --arg i "$INSTANCE" '{instance: $i, agent: "claude", instruction: "Say hello."}')")
if ok "$out"; then
    TASK=$(jq -r '.result.structuredContent.task_id' <<< "$out")
    pass "delegate started task $TASK"
else
    fail "delegate" "$(text "$out")"
    exit 1
fi

out=$(tool task_status "$(jq -cn --arg t "$TASK" '{task_id: $t, wait_seconds: 120}')")
state=$(jq -r '.result.structuredContent.state // empty' <<< "$out")
if ok "$out" && [ "$state" = "finished" ]; then
    pass "task_status says the task finished"
else
    fail "task_status says the task finished (state: ${state:-none})" "$(text "$out")"
fi

# The failure broke every call after the first log record, not only that one
out=$(tool delegate "$(jq -cn --arg i "$INSTANCE" '{instance: $i, agent: "claude", instruction: "Say hello again."}')")
if ok "$out"; then pass "a second delegate starts too"; else fail "a second delegate" "$(text "$out")"; fi

if grep -q 'HostName' "$LOG/stderr"; then
    fail "isx mcp's stderr does not mention HostName" "$(grep -m3 HostName "$LOG/stderr")"
fi

echo ""
if [ "$FAIL" -eq 0 ]; then echo "All passed"; else echo "Failed"; exit 1; fi
