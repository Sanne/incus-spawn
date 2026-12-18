#!/bin/bash
# Tests the docker tool with compose=true: Docker Engine from Docker's repository,
# its socket reached by agentuser through the docker group, a privileged container
# (as Testcontainers' Ryuk may run), and a Compose service on a published port.
#
# Usage: incus file push test-docker.sh <instance>/tmp/
#        incus exec <instance> -- bash /tmp/test-docker.sh

set -uo pipefail

PASS=0
FAIL=0
ERRORS=""

assert() {
    local desc="$1"; shift
    if "$@" >/dev/null 2>&1; then
        printf '  \033[32mPASS\033[0m  %s\n' "$desc"
        PASS=$((PASS + 1))
    else
        printf '  \033[31mFAIL\033[0m  %s\n' "$desc"
        FAIL=$((FAIL + 1))
        ERRORS="${ERRORS}  - ${desc}\n"
    fi
}

assert_eq() {
    local desc="$1" expected="$2"; shift 2
    local actual
    actual=$("$@" 2>/dev/null) || true
    if [ "$actual" = "$expected" ]; then
        printf '  \033[32mPASS\033[0m  %s\n' "$desc"
        PASS=$((PASS + 1))
    else
        printf '  \033[31mFAIL\033[0m  %s  (expected: %s, got: %s)\n' "$desc" "$expected" "$actual"
        FAIL=$((FAIL + 1))
        ERRORS="${ERRORS}  - ${desc} (expected '${expected}', got '${actual}')\n"
    fi
}

# Pulls as agentuser, retrying: Docker Hub can refuse a pull now and then
pull() {
    local image="$1"
    for attempt in 1 2 3; do
        if su -l agentuser -c "docker pull ${image}" </dev/null >/dev/null 2>&1; then
            return 0
        fi
        echo "  Pull of ${image} failed (attempt ${attempt}), retrying..."
        sleep 2
    done
    return 1
}

echo "========================================"
echo " Docker integration test (compose=true)"
echo "========================================"
echo ""

echo "[1] Packages and repository"
assert "docker-ce comes from Docker's repository" \
    sh -c "dnf repoquery --installed --qf '%{from_repo}' docker-ce | grep -qx docker-ce-stable"
assert "the repository checks signatures with the key the tool wrote" \
    sh -c "grep -qx 'gpgcheck=1' /etc/yum.repos.d/docker-ce.repo && grep -qx 'gpgkey=file:///etc/pki/rpm-gpg/docker-ce.asc' /etc/yum.repos.d/docker-ce.repo"
assert "Docker's rpm key is imported" \
    sh -c "rpm -q gpg-pubkey --qf '%{version}\n' | grep -qiE '(^|c52feb6b)621e9f35$'"
assert_eq "iptables is iptables-nft" "/usr/bin/iptables-nft" \
    readlink /etc/alternatives/iptables
assert "podman-docker is not installed" \
    sh -c "! rpm -q podman-docker"

echo ""
echo "[2] Socket and group"
assert "docker.socket is enabled" \
    systemctl is-enabled docker.socket
assert "agentuser is in the docker group" \
    sh -c "id -nG agentuser | tr ' ' '\n' | grep -qx docker"
assert "agentuser reaches the daemon" \
    su -l agentuser -c 'docker info'

echo ""
echo "[3] Containers"
if pull docker.io/library/alpine:3; then
    assert_eq "a container runs" "ok" \
        su -l agentuser -c 'docker run --rm docker.io/library/alpine:3 echo ok'
    assert "a privileged container runs" \
        su -l agentuser -c 'docker run --rm --privileged docker.io/library/alpine:3 ls /dev'
else
    FAIL=$((FAIL + 1))
    ERRORS="${ERRORS}  - docker pull alpine failed\n"
fi

echo ""
echo "[4] Compose (compose=true)"
assert "docker compose is installed" \
    su -l agentuser -c 'docker compose version'
su -l agentuser -c 'mkdir -p ~/compose-test && cat > ~/compose-test/compose.yaml' << 'EOF'
services:
  web:
    image: docker.io/library/alpine:3
    command: ["sh", "-c", "while true; do printf 'HTTP/1.0 200 OK\\r\\n\\r\\nok' | nc -l -p 8080; done"]
    ports: ["18080:8080"]
EOF
if su -l agentuser -c 'cd ~/compose-test && docker compose up -d' 2>&1; then
    answer=""
    for i in $(seq 1 30); do
        answer=$(curl -s --max-time 2 http://127.0.0.1:18080/ 2>/dev/null)
        [ "$answer" = "ok" ] && break
        sleep 1
    done
    assert_eq "a Compose service answers on its published port" "ok" echo "$answer"
else
    FAIL=$((FAIL + 1))
    ERRORS="${ERRORS}  - docker compose up failed\n"
fi
su -l agentuser -c 'cd ~/compose-test && docker compose down' >/dev/null 2>&1

echo ""
echo "========================================"
TOTAL=$((PASS + FAIL))
printf " Results: \033[1m%d/%d passed\033[0m" "$PASS" "$TOTAL"
if [ "$FAIL" -gt 0 ]; then
    printf ", \033[31m%d failed\033[0m" "$FAIL"
fi
echo ""
echo "========================================"

if [ "$FAIL" -gt 0 ]; then
    echo ""
    echo "Failed tests:"
    printf "$ERRORS"
    exit 1
fi
