#!/bin/bash
# Functional integration tests for incus-spawn instances.
# Exercises end-to-end behavior, one numbered section each: proxy interception,
# git, sudo, systemd, /tmp on disk, a noatime root, DNS, login shell, agent context, npm, TLS
# certificates, trust variables and tool proxy credentials.
#
# Usage: incus file push test-instance.sh net-retry.sh <instance>/tmp/   (--core needs no net-retry.sh)
#        incus exec <instance> -- bash /tmp/test-instance.sh [--core]

TESTS=0
PASS=0
FAIL=0
# Failed checks whose only cause was Maven Central's rate limit (#2278)
THROTTLED=0
ERRORS=""
# The exit code of fetch_matching when every attempt got a 429 (or a 404 with a Retry-After), and of report when every failed
# check was such a fetch: the host may then ask Maven Central without the proxy (#2278).
THROTTLED_EXIT=75

# The exit code of the last check assert ran
LAST_EXIT=0

assert() {
    local desc="$1"; shift
    local output
    TESTS=$((TESTS + 1))
    LAST_EXIT=0
    output=$("$@" 2>&1) || LAST_EXIT=$?
    if [ "$LAST_EXIT" -eq 0 ]; then
        printf '  \033[32mPASS\033[0m  %s\n' "$desc"
        PASS=$((PASS + 1))
    else
        printf '  \033[31mFAIL\033[0m  %s\n' "$desc"
        if [ -n "$output" ]; then
            printf '         %s\n' "$output" | head -5
        fi
        FAIL=$((FAIL + 1))
        ERRORS="${ERRORS}  - ${desc}\n"
    fi
}

assert_eq() {
    local desc="$1" expected="$2"; shift 2
    local actual
    actual=$("$@" 2>/dev/null)
    TESTS=$((TESTS + 1))
    if [ "$actual" = "$expected" ]; then
        printf '  \033[32mPASS\033[0m  %s\n' "$desc"
        PASS=$((PASS + 1))
    else
        printf '  \033[31mFAIL\033[0m  %s  (expected: %s, got: %s)\n' "$desc" "$expected" "$actual"
        FAIL=$((FAIL + 1))
        ERRORS="${ERRORS}  - ${desc} (expected '${expected}', got '${actual}')\n"
    fi
}

# Fetches a URL and checks its body against an extended regex. An answer other than 200 is
# reported with its status and Server header: Maven Central sometimes refuses a runner's
# address with a 403, which the proxy relays unchanged, and that is not a TLS failure (#1810).
# Such an answer is retried first, FETCH_ATTEMPTS times in all: Maven Central's rate limit (429)
# and its passing 403s and 404s clear, though Cloudflare's 429 to a runner has outlasted 30 s
# without a Retry-After (#2063, #2268). Each wait is the answer's Retry-After in seconds, else
# 5 s doubling each time, capped at FETCH_MAX_DELAY: about two minutes in all by default when no
# answer names a Retry-After. A failed connection is not retried, since that one is the proxy's.
# A Retry-After longer than the wait left of FETCH_WAIT_BUDGET seconds (150 by default) ends the
# fetching at once: Maven Central names 9 to 20 hours for a blocked runner (#2447), which no wait
# here outlasts. A 429 on the last attempt returns THROTTLED_EXIT, any other failure 1.
fetch_matching() {
    local url="$1" pattern="$2" dir status server retry_after delay attempt=1 waited=0
    local attempts="${FETCH_ATTEMPTS:-6}" max_delay="${FETCH_MAX_DELAY:-60}" budget="${FETCH_WAIT_BUDGET:-150}"
    dir=$(mktemp -d)
    while :; do
        if ! status=$(curl -sS -D "$dir/headers" -o "$dir/body" -w '%{http_code}' "$url"); then
            rm -rf "$dir"
            return 1
        fi
        [ "$status" = 200 ] && break
        # Retry-After in seconds; an HTTP-date, or any other form, takes the default wait.
        retry_after=$(grep -i '^retry-after:' "$dir/headers" | tail -n 1 | cut -d: -f2- | tr -d '\r' | sed 's/^ *//; s/ *$//')
        local too_long=0
        case "$retry_after" in
            ''|*[!0-9]*) ;;
            ?????????*) too_long=1 ;;
            *) [ "$((10#$retry_after))" -gt "$((budget - waited))" ] && too_long=1 ;;
        esac
        if [ "$attempt" -ge "$attempts" ] || [ "$too_long" = 1 ]; then
            server=$(grep -i '^server:' "$dir/headers" | tail -n 1 | cut -d: -f2- | tr -d '\r' | sed 's/^ *//')
            echo "HTTP $status (Server: ${server:-none}, Retry-After: ${retry_after:-none}) for $url after $attempt attempts and ${waited}s of waiting: the TLS handshake with the proxy succeeded, an answer without the upstream Server header is the proxy's own"
            rm -rf "$dir"
            # Maven Central's edge sends a throttled host a 404 with a Retry-After (#2422)
            [ "$status" = 429 ] || { [ "$status" = 404 ] && [[ "$retry_after" =~ ^[1-9][0-9]*$ ]]; } \
                && return "$THROTTLED_EXIT"
            return 1
        fi
        delay="$retry_after"
        case "$delay" in
            ''|*[!0-9]*) delay=$((5 << (attempt - 1))) ;;
            ?????*) delay="$max_delay" ;;
        esac
        # Base 10, so a Retry-After of 08 or 09 is not read as a bad octal number
        delay=$((10#$delay))
        [ "$delay" -gt "$max_delay" ] && delay="$max_delay"
        sleep "$delay"
        waited=$((waited + delay))
        attempt=$((attempt + 1))
    done
    local found=0
    grep -qE "$pattern" "$dir/body" || { echo "the body of $url does not match $pattern"; found=1; }
    rm -rf "$dir"
    return $found
}

# assert for fetch_matching, which also counts a check that failed only on a 429, or a 404 with a Retry-After, as THROTTLED.
assert_fetch() {
    local desc="$1"
    shift
    assert "$desc" fetch_matching "$@"
    [ "$LAST_EXIT" -eq "$THROTTLED_EXIT" ] && THROTTLED=$((THROTTLED + 1))
    return 0
}

# The totals, and a failing exit if any check failed: THROTTLED_EXIT when every failed check was
# a fetch Maven Central's rate limit refused, else 1.
report() {
    echo "========================================"
    printf " Results: \033[1m%d/%d passed\033[0m" "$PASS" "$TESTS"
    if [ "$FAIL" -gt 0 ]; then
        printf ", \033[31m%d failed\033[0m" "$FAIL"
    fi
    echo ""
    echo "========================================"

    if [ "$FAIL" -gt 0 ]; then
        echo ""
        echo "Failed tests:"
        printf "$ERRORS"
        if [ "$FAIL" -eq "$THROTTLED" ]; then
            echo "Every failure was Maven Central's rate limit (HTTP 429, or 404 with a Retry-After): exiting $THROTTLED_EXIT"
            exit "$THROTTLED_EXIT"
        fi
        exit 1
    fi
    exit 0
}

# --core, which the host-distro jobs pass, skips what needs the native job's setup: GitHub's
# interception (section 2 and its DNS checks), which a GitHub credential turns on, and everything
# after section 6b. Section 9 needs the echo server and fixture tools, and 7 and 8 spend minutes on
# package installs that test the guest, not the host.
core_only() { [ "${1:-}" = --core ]; }

# Sourcing defines the helpers above for tests of them, and runs no checks.
[ "${BASH_SOURCE[0]}" = "$0" ] || return 0

echo "========================================"
echo " incus-spawn functional integration tests"
echo "========================================"
echo ""

# --- 1. Maven artifact download (MITM proxy interception) ---
# Verifies the full MITM chain: DNS override resolves repo1.maven.org
# to the bridge gateway, iptables redirects :443 to the proxy on :18443,
# proxy terminates TLS with its CA, re-encrypts to upstream Maven Central.
echo "[1] Maven Artifact Download (Proxy Interception)"
# The jar first, cold: CI's config names a mirror for Maven Central, which the proxy asks before
# Central, and the host's grading reads in its log that it did (#2447). The jar again is the one
# request Central gets: the proxy confirms the mirrored copy with it, graded by the host too.
# The .sha1 comes last, once the copy is confirmed, so the proxy serves it from its store: a .sha1
# fetched before would go to Central, as the mirrored copy is committed unconfirmed.
JUNIT_JAR=https://repo1.maven.org/maven2/junit/junit/4.13.2/junit-4.13.2.jar
assert_fetch "download Maven JAR through proxy" "$JUNIT_JAR" 'META-INF/MANIFEST.MF'
assert_fetch "download the confirmed Maven JAR through proxy" "$JUNIT_JAR" 'META-INF/MANIFEST.MF'
assert_fetch "download Maven JAR checksum through proxy" "$JUNIT_JAR.sha1" '^[0-9a-f]{40}$'
echo ""

# --- 2. Git clone over HTTPS (proxy + git) ---
# Tests GitHub domain interception, which a GitHub credential on the host turns on (the native
# job configures one). Under --core there is none, so GitHub is not intercepted.
if ! core_only "$@"; then
    echo "[2] Git Clone over HTTPS (Proxy)"
    assert "clone public GitHub repo through proxy" \
        bash -c "rm -rf /tmp/test-clone && \
            git clone --depth 1 -q https://github.com/octocat/Hello-World.git /tmp/test-clone && \
            test -d /tmp/test-clone/.git"
    assert "cloned repo has commits" \
        bash -c "cd /tmp/test-clone && git log --oneline | head -1 | grep -q ."
    rm -rf /tmp/test-clone
    echo ""
fi

# --- 3. Passwordless sudo ---
# isx creates agentuser with a sudoers rule during template build.
echo "[3] Passwordless Sudo"
assert "agentuser can sudo without password" \
    su -l agentuser -c "sudo -n true"
assert "agentuser can run commands as root via sudo" \
    su -l agentuser -c "sudo cat /etc/shadow"
echo ""

# --- 4. Systemd service lifecycle ---
# Full system containers run systemd as init — services, timers, and
# nested containers all work, unlike Docker-style app containers.
echo "[4] Systemd Service Lifecycle"
cat > /etc/systemd/system/isx-test.service << 'UNIT'
[Service]
Type=oneshot
ExecStart=/bin/touch /tmp/isx-service-ran
UNIT
systemctl daemon-reload
rm -f /tmp/isx-service-ran
assert "start a oneshot systemd service" systemctl start isx-test
assert "service produced its side effect" test -f /tmp/isx-service-ran
assert "systemctl reports service as inactive (finished)" \
    bash -c "systemctl is-active isx-test 2>&1 | grep -q inactive"
rm -f /tmp/isx-service-ran /etc/systemd/system/isx-test.service
echo ""

# --- 4b. /tmp on disk (#1561) ---
# tpl-minimal masks tmp.mount, so /tmp survives a restart instead of being a tmpfs.
echo "[4b] /tmp on disk"
assert_eq "tmp.mount is masked" "masked" systemctl is-enabled tmp.mount
assert "/tmp is not a tmpfs" bash -c '[ "$(findmnt -n -o FSTYPE --target /tmp)" != tmpfs ]'
echo ""

# A VM's fstab mounts its root noatime, and a container's raw.lxc mount hook remounts it so
# before init (#2860, #3026): a read in a branch does not write a new read time. Nothing in the
# guest does it, so no unit of isx's for it can fail or leave systemd degraded.
echo "[4c] Root mounted noatime"
assert "/ is mounted noatime" bash -c 'case ",$(findmnt -n -o OPTIONS /)," in *,noatime,*) ;; *) exit 1 ;; esac'
assert "no unit in the guest mounts it" bash -c '[ ! -e /etc/systemd/system/isx-root-noatime.service ]'
echo ""

# --- 5. DNS interception ---
# Intercepted domains (Maven, GitHub, Docker) resolve to the bridge
# gateway where the proxy listens, not their real IPs. This is how isx
# routes traffic through the proxy without modifying any tools. GitHub only with a credential,
# so not under --core.
echo "[5] DNS Interception"
gateway=$(grep nameserver /etc/resolv.conf | head -1 | cut -d' ' -f2)
intercepted="repo1.maven.org github.com"
core_only "$@" && intercepted="repo1.maven.org"
for host in $intercepted; do
    assert "$host resolves to proxy gateway" \
        bash -c "getent ahostsv4 $host | grep -q '$gateway'"
done
# AAAA must get no answer: not '::', which clients treat as loopback so a nested isx
# refused every intercepted domain (#814), and not the real IPv6 addresses, which would
# bypass the proxy. With no AAAA, glibc maps the A answer, so only ::ffff:<gateway> is left.
for host in $intercepted; do
    assert "$host has no IPv6 answer besides the mapped gateway" \
        bash -c "! getent ahostsv6 $host | cut -d' ' -f1 | grep -qvx '::ffff:$gateway'"
done
echo ""

# --- 6. Login shell environment ---
# isx sets ISX_TEMPLATE and ISX_CONTAINER in agentuser's .bashrc so
# tools can detect they're running inside an isx container.
echo "[6] Login Shell Environment"
assert "ISX_TEMPLATE is set" \
    su -l agentuser -c 'bash -c "source ~/.bashrc 2>/dev/null; test -n \"\$ISX_TEMPLATE\""'
# The instance's own name, never the base image's `fedora` a VM kept (#2334). EXPECT_INSTANCE_NAME
# is the name the host gave it; without it the guest's hostname, which then only checks the expansion.
expected_name=${EXPECT_INSTANCE_NAME:-$(uname -n)}
assert "ISX_CONTAINER is the instance name ($expected_name)" \
    su -l agentuser -c "bash -c 'source ~/.bashrc 2>/dev/null; [ \"\$ISX_CONTAINER\" = $expected_name ] || { echo \"ISX_CONTAINER=\$ISX_CONTAINER\"; false; }'"
echo ""

# --- 6b. Agent context file ---
# The build stores the generated instructions once; each installed agent's location
# is a hardlink to that file (#1788). EXPECT_AGENT_LINKS names the locations this
# template's agents declare (none by default): each must be a link, the others absent.
# The user layer must NOT be created or clobbered.
echo "[6b] Agent Context File"
STORE=/etc/isx/agent-instructions.md
assert "agent instructions are stored" \
    test -f "$STORE"
assert "stored instructions carry the generated preamble" \
    grep -q '^# incus-spawn environment' "$STORE"
assert "stored instructions name the template" \
    grep -q 'built from the .* template' "$STORE"
for location in /etc/claude-code/CLAUDE.md /AGENTS.md; do
    case " ${EXPECT_AGENT_LINKS:-} " in
        *" $location "*) assert "$location is a link to the stored copy" test "$location" -ef "$STORE" ;;
        *) assert "no agent declares $location, so it is absent" bash -c "! test -e $location" ;;
    esac
done
assert "user-layer CLAUDE.md was not created by the build" \
    bash -c '! test -e /home/agentuser/.claude/CLAUDE.md'
echo ""

core_only "$@" && report

# The dnf installs below are run again when Fedora's metalink gives dnf no usable mirror (#3652)
# shellcheck source=SCRIPTDIR/net-retry.sh
source "$(dirname "${BASH_SOURCE[0]}")/net-retry.sh" || { echo "push net-retry.sh beside this script"; exit 1; }

# --- 7. npm install through proxy (tarball caching) ---
# Verifies npm registry interception: packument fetch, tarball download,
# and cache hit on repeat install.
echo "[7] npm Install (Proxy + Cache)"
assert "install nodejs/npm through proxy" \
    retry_download_outage dnf install -y -q nodejs npm
assert "npm install a package through proxy" \
    bash -o pipefail -c "cd /tmp && rm -rf npm-test && mkdir npm-test && cd npm-test && \
        npm init -y --silent >/dev/null 2>&1 && \
        npm install --prefer-online is-odd@3.0.1 2>&1 | tail -1"
assert "installed package is usable" \
    bash -c "cd /tmp/npm-test && node -e 'require(\"is-odd\")'"
assert "npm install scoped package through proxy" \
    bash -o pipefail -c "cd /tmp/npm-test && \
        npm install --prefer-online @sindresorhus/is@5.6.0 2>&1 | tail -1"
rm -rf /tmp/npm-test
echo ""

# --- 8. TLS certificate quality (AKI/SKI extensions) ---
# Python 3.14+ (OpenSSL 3.5+) rejects MITM leaf certs missing Authority
# Key Identifier or Subject Key Identifier extensions.
echo "[8] TLS Certificate Quality (AKI/SKI)"
# Installed rather than assumed: tpl-minimal ships neither. Asserted so a failure
# here is reported as a missing tool, not as three confusing cert failures.
assert "python3 and openssl installable through the proxy" \
    retry_download_outage dnf install -y -q python3 openssl

# VERIFY_X509_STRICT is forced rather than relying on the container Python's
# default, so this pins the regression on any Python (3.13+ enables it itself).
# An HTTP error status means the handshake succeeded, so only section 1 reports
# an upstream refusal (#1810).
assert "strict TLS validation accepts the MITM proxy chain" \
    python3 -c "
import ssl, urllib.error, urllib.request
ctx = ssl.create_default_context()
ctx.verify_flags |= ssl.VERIFY_X509_STRICT
try:
    urllib.request.urlopen(
        '$JUNIT_JAR',
        context=ctx, timeout=30)
except urllib.error.HTTPError as e:
    print(f'TLS accepted; upstream answered HTTP {e.code} (Server: {e.headers.get(\"Server\")})')
"
assert "leaf cert has Authority Key Identifier" \
    bash -c "echo | openssl s_client -connect repo1.maven.org:443 2>/dev/null \
        | openssl x509 -noout -text | grep -q 'Authority Key Identifier'"
assert "leaf cert has Subject Key Identifier" \
    bash -c "echo | openssl s_client -connect repo1.maven.org:443 2>/dev/null \
        | openssl x509 -noout -text | grep -q 'Subject Key Identifier'"
# The trust anchor is checked too: strict validation rejects a CA cert without an
# SKI, so a leaf-only fix leaves every pre-existing install broken. Anchors are named
# isx-<sha256>.crt, and under host-ca propagation an outer isx's CA sits beside this
# instance's own: the one checked is the anchor whose SKI is the served leaf's AKI.
own_mitm_ca_has_ski() {
    local aki f
    aki=$(echo | openssl s_client -connect repo1.maven.org:443 2>/dev/null \
        | openssl x509 -noout -ext authorityKeyIdentifier | tail -n +2 | tr -d ' ' | sed 's/^keyid://')
    [ -n "$aki" ] || { echo "the proxy's leaf has no Authority Key Identifier"; return 1; }
    for f in /etc/pki/ca-trust/source/anchors/isx-*.crt; do
        [ "$(openssl x509 -noout -ext subjectKeyIdentifier -in "$f" 2>/dev/null | tail -n +2 | tr -d ' ')" = "$aki" ] \
            && return 0
    done
    echo "no isx-*.crt anchor has the SKI $aki that the proxy's leaf names"
    ls /etc/pki/ca-trust/source/anchors/
    return 1
}
assert "trusted MITM CA cert has Subject Key Identifier" own_mitm_ca_has_ski
echo ""

# --- 8b. Trust variables (#713) ---
# The convention variables (SSL_CERT_FILE, CURL_CA_BUNDLE, ...) reach login shells, systemd user
# sessions and system services, but not this exec, so the root checks above never read them.
# Each path must exist: curl and Codex fail on a missing one instead of falling back to the system store.
echo "[8b] Trust variables"
TRUST_CONF=/etc/environment.d/00-isx-trust.conf
# Each path-valued line of the drop-in, checked as root and then as a login shell sees it; every
# bad line is reported. A drop-in that is missing or names no path fails, so neither check can
# pass on nothing.
TRUST_CHECK='grep -q "=/" '"$TRUST_CONF"' || { echo "no paths in '"$TRUST_CONF"'"; exit 1; }
bad=$(grep "=/" '"$TRUST_CONF"' | while IFS== read -r n v; do
    [ -e "$v" ] || echo "$n=$v is missing"
    [ -z "$ISX_TRUST_CHECK_LOGIN" ] || [ "$(printenv "$n")" = "$v" ] || echo "$n=$(printenv "$n") in the login shell"
done)
[ -z "$bad" ] || { echo "$bad"; exit 1; }'
assert "every path in $TRUST_CONF exists" sh -c "$TRUST_CHECK"
assert "a login shell exports the same paths" su - agentuser -c "ISX_TRUST_CHECK_LOGIN=1; $TRUST_CHECK"
# A system service reads neither file, so the system manager gives it the same assignments (#2748).
assert "the system manager gives services every variable of $TRUST_CONF" \
    sh -c 'env=$(systemctl show-environment) && while read -r l; do
        printf "%s\n" "$env" | grep -qxF "$l" || { echo "$l missing"; exit 1; }; done < '"$TRUST_CONF"
# A JDK unpacked by hand ships its own cacerts; isx-trust links it to the store update-ca-trust
# extracts, which must exist (a link to a missing store leaves the JDK on its vendor roots).
assert "isx-trust binds a JDK's cacerts to the extracted Java store" \
    sh -c 'd=$(mktemp -d) && mkdir -p "$d/jdk/lib/security" && echo vendor > "$d/jdk/lib/security/cacerts" \
        && isx-trust "$d" >/dev/null && test -s /etc/pki/ca-trust/extracted/java/cacerts \
        && [ "$(readlink -f "$d/jdk/lib/security/cacerts")" = /etc/pki/ca-trust/extracted/java/cacerts ]'
# Without -f: any HTTP answer proves the handshake, so an upstream refusal is section 1's to report.
assert "curl in a login shell trusts the proxy" \
    su - agentuser -c "curl -sS -o /dev/null $JUNIT_JAR"
echo ""

# --- 9. Tool-contributed proxy credential injection ---
# An HTTPS echo server on the host echoes back request headers so we can
# verify the proxy injects the right credentials for each auth type and
# for the built-in GitHub/OpenAI/Anthropic tools.
echo "[9] Tool-contributed proxy credential injection"

# 9a. Test fixture tool — bearer auth
assert "tool proxy bearer: Authorization header injected" \
    bash -c "bash /tmp/proof-curl.sh https://echo.incus-spawn.test/ -sf | grep -q 'Bearer test-bearer-token-for-ci'"

# 9b. Test fixture tool — basic auth
assert "tool proxy basic: Authorization header injected" \
    bash -c "bash /tmp/proof-curl.sh https://echo-basic.incus-spawn.test/ -sf | grep -q 'Basic '"

# 9c. Test fixture tool — custom header auth
assert "tool proxy header: X-Custom-Auth header injected" \
    bash -c "bash /tmp/proof-curl.sh https://echo-header.incus-spawn.test/ -sf | grep -q 'Key test-api-key-for-ci'"

# 9d. Built-in codex tool — bearer auth via config-path
assert "codex: Bearer token injected for api.openai.com" \
    bash -c "bash /tmp/proof-curl.sh https://api.openai.com/ -sf | grep -q 'Bearer sk-test-openai-key-for-ci'"

# 9e. Built-in Anthropic — x-api-key header (hardcoded handler)
assert "anthropic: x-api-key header injected for api.anthropic.com" \
    bash -c "bash /tmp/proof-curl.sh https://api.anthropic.com/ -sf | grep -q 'sk-ant-placeholder-for-ci'"

# 9f. Built-in gh.yaml — bearer auth via wildcard *.github.com
assert "github: Bearer token injected for api.github.com (wildcard)" \
    bash -c "bash /tmp/proof-curl.sh https://api.github.com/ -sf | grep -q 'Bearer '"

# A NATed child arrives with this same source address. Address alone must never
# turn its missing, static or independent credential into the parent's account.
assert "a request without proof gets no host credential" \
    bash -c "! curl -sf https://echo.incus-spawn.test/ | grep -q 'test-bearer-token-for-ci'"
assert "a static placeholder gets no host credential" \
    bash -c "curl -sf -H 'Authorization: Bearer tpt_placeholder' https://echo.incus-spawn.test/ | grep -q 'Bearer tpt_placeholder'"
assert "an independent inner credential passes through unchanged" \
    bash -c "curl -sf -H 'Authorization: Bearer inner-account-B' https://echo.incus-spawn.test/ | grep -q 'Bearer inner-account-B'"
echo ""

report
