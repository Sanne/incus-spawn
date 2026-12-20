#!/bin/bash
# Phase A of #1257: what the real Claude Code sends during a claude.ai sign-in, a refresh,
# Remote Control and a sign-out, recorded against a local stub with no account.
# The results are in docs/dev/CLAUDE-AI-REMOTE-CONTROL.md; run this again on a Claude Code bump
# to see what moved.
#
# Nothing here can reach Anthropic, and that is enforced, not assumed: Claude Code and the stub
# run in a new network namespace whose only interface is loopback, with Anthropic's host names
# pointing at 127.0.0.1 and no resolver for any other: names come from the hosts file alone, not
# even from systemd-resolved. A negative control proves both before
# anything runs. Claude Code trusts the stub's throwaway CA through NODE_EXTRA_CA_CERTS.
#
# Claude Code runs as the calling user with a home under the work directory, so the user's own
# ~/.claude is never read or written. The system's managed settings (/etc/claude-code) still
# apply, as they would in an instance.
#
# Usage (passwordless sudo, openssl, python3-pexpect and claude on PATH):
#   probe-claude-ai-login.sh
# Environment:
#   CLAUDE=<binary>   the Claude Code to probe (default: the one on PATH)
#   KEEP=1            keep the work directory, with the stub's log of every request

set -euo pipefail

HERE=$(cd "$(dirname "$0")" && pwd)
CLAUDE=$(readlink -f "${CLAUDE:-$(command -v claude)}")
WORK=$(mktemp -d /tmp/isx-claude-ai-probe.XXXXXX)
HOSTS="api.anthropic.com platform.claude.com claude.ai claude.com console.anthropic.com
  statsig.anthropic.com mcp-proxy.anthropic.com downloads.claude.ai code.claude.com"

cleanup() {
    if [ "${KEEP:-0}" = 1 ]; then echo "Kept $WORK"; else rm -rf "$WORK"; fi
}
trap cleanup EXIT

python3 -c 'import pexpect' 2>/dev/null || { echo "needs python3-pexpect" >&2; exit 2; }
command -v openssl >/dev/null || { echo "needs openssl" >&2; exit 2; }
echo "Probing $("$CLAUDE" --version) ($CLAUDE)"

# A throwaway CA, and one certificate for every name the stub answers
mkdir -p "$WORK/pki" "$WORK/home/.claude" "$WORK/bin"
san=$(for h in $HOSTS; do printf 'DNS:%s,' "$h"; done)
openssl req -x509 -newkey ec -pkeyopt ec_paramgen_curve:P-256 -nodes -days 1 -subj /CN=isx-claude-ai-probe \
    -addext basicConstraints=critical,CA:TRUE -addext keyUsage=critical,keyCertSign \
    -keyout "$WORK/pki/ca.key" -out "$WORK/pki/ca.pem" 2>/dev/null
openssl req -newkey ec -pkeyopt ec_paramgen_curve:P-256 -nodes -subj /CN=stub \
    -keyout "$WORK/pki/stub.key" -out "$WORK/pki/stub.csr" 2>/dev/null
openssl x509 -req -days 1 -in "$WORK/pki/stub.csr" -CA "$WORK/pki/ca.pem" -CAkey "$WORK/pki/ca.key" \
    -CAcreateserial -out "$WORK/pki/stub.pem" \
    -extfile <(printf 'subjectAltName=%s\nextendedKeyUsage=serverAuth\n' "${san%,}") 2>/dev/null
{ printf '127.0.0.1 localhost\n::1 localhost\n'; for h in $HOSTS; do echo "127.0.0.1 $h"; done; } > "$WORK/hosts"
: > "$WORK/resolv.conf"
# Names come from the hosts file alone: nss-resolve would ask systemd-resolved over a Unix socket,
# which the new network namespace does not cut
sed -E 's/^hosts:.*/hosts: files/' /etc/nsswitch.conf > "$WORK/nsswitch.conf"
grep -q '^hosts: files$' "$WORK/nsswitch.conf" || echo 'hosts: files' >> "$WORK/nsswitch.conf"
ln -s "$CLAUDE" "$WORK/bin/claude"
touch "$WORK/stub.log"

# Runs as root in the new namespaces, then hands over to the calling user
inner() {
    set -euo pipefail
    ip link set lo up
    mount --bind "$WORK/hosts" /etc/hosts
    mount --bind "$WORK/resolv.conf" /etc/resolv.conf
    mount --bind "$WORK/nsswitch.conf" /etc/nsswitch.conf
    python3 -I "$HERE/claude-ai-stub.py" "$WORK/pki/stub.pem" "$WORK/pki/stub.key" "$WORK/stub.log" > "$WORK/stub.out" 2>&1 &
    stub_pid=$!
    # Nothing waits for the stub once this shell ends, so stop it here
    trap 'kill "$stub_pid" 2>/dev/null || true' EXIT
    for _ in $(seq 1 50); do grep -q 'stub up' "$WORK/stub.out" && break; sleep 0.1; done
    as_user() {
        setpriv --reuid="$USER_ID" --regid="$GROUP_ID" --init-groups env -i HOME="$WORK/home" USER="$USER_NAME" \
            TERM=xterm-256color LANG=C.UTF-8 PATH="$WORK/bin:/usr/bin:/bin" \
            NODE_EXTRA_CA_CERTS="$WORK/pki/ca.pem" "$@"
    }
    echo "[0] The namespace reaches nothing but the stub"
    if as_user curl -s -m 5 -o /dev/null https://1.1.1.1/; then echo "  FAIL  an address outside reached"; exit 1; fi
    echo "  PASS  no route to an outside address"
    if as_user getent hosts github.com >/dev/null; then echo "  FAIL  an outside name resolved"; exit 1; fi
    echo "  PASS  no outside name resolves"
    if ! as_user curl -s -m 5 -o /dev/null --cacert "$WORK/pki/ca.pem" https://api.anthropic.com/api/hello; then echo "  FAIL  the stub is not reached"; exit 1; fi
    echo "  PASS  api.anthropic.com is the stub"
    as_user python3 -I "$HERE/claude-ai-probe.py" "$WORK" "$WORK/stub.log"
}

export WORK HERE USER_ID=$(id -u) GROUP_ID=$(id -g) USER_NAME=$(id -un)
sudo --preserve-env=WORK,HERE,USER_ID,GROUP_ID,USER_NAME unshare --net --mount --propagation private --fork \
    bash -c "$(declare -f inner); inner"
