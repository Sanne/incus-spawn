#!/usr/bin/env python3
"""Drives the real Claude Code against claude-ai-stub.py (#1257, phase A).

probe-claude-ai-login.sh runs it as the probe's user inside a network namespace that has only
loopback, with Anthropic's host names pointing at the stub. Each step checks what Claude Code
sent, so a run on a newer Claude Code shows what moved. It needs python3-pexpect.

Usage: claude-ai-probe.py <work dir> <stub log>
"""

import json
import os
import re
import sys
import time

import pexpect

WORK, LOG = sys.argv[1], sys.argv[2]
HOME = os.environ["HOME"]
CREDENTIALS = os.path.join(HOME, ".claude", ".credentials.json")
PROJECT = os.path.join(WORK, "project")
BROWSER_FILE = os.path.join(WORK, "browser.txt")
STAND_IN_ACCESS = "sk-ant-oat01-isx_" + "0" * 16
STAND_IN_REFRESH = "sk-ant-ort01-isx_" + "1" * 16
FULL_SCOPES = ["user:inference", "user:profile", "user:sessions:claude_code", "user:mcp_servers",
               "user:file_upload", "user:plugins"]

passed, failed = 0, []


def check(description, ok, detail=""):
    global passed
    if ok:
        passed += 1
        print(f"  PASS  {description}")
    else:
        failed.append(description)
        print(f"  FAIL  {description}" + (f"\n        {detail}" if detail else ""))


def requests():
    if not os.path.exists(LOG):
        return []
    with open(LOG) as f:
        return [json.loads(line) for line in f]


def since(mark):
    return requests()[mark:]


def credential(entry):
    """Which credential a request carried: the login, a server-issued secret, or none"""
    auth = entry["headers"].get("Authorization", "")
    if not auth:
        return "none"
    token = auth.removeprefix("Bearer ")
    if token.startswith("sk-ant-oat01-"):
        return "login"
    if token.startswith("envsec_"):
        return "environment secret"
    if token.startswith("wjwt_"):
        return "worker token"
    return "other"


def template(path):
    path = re.sub(r"cse_probe[0-9a-f]+", "{session}", path)
    path = re.sub(r"session_probe[0-9a-f]+", "{session}", path)
    path = re.sub(r"env_probe\d+", "{environment}", path)
    path = re.sub(r"organizations/[0-9a-f-]{36}", "organizations/{organization}", path)
    return re.sub(r"/sdk-[A-Za-z0-9]+", "/sdk-{key}", path)


def saw(entries, method, path, cred=None):
    return [e for e in entries if e["method"] == method and template(e["path"]) == path
            and (cred is None or credential(e) == cred)]


def spawn(args, extra_env=None):
    env = dict(os.environ)
    env.update(extra_env or {})
    return pexpect.spawn("claude", args, cwd=PROJECT, env=env, encoding="utf-8", timeout=30,
                         dimensions=(50, 250))


def headless(extra_env=None):
    child = spawn(["-p", "say hi"], extra_env)
    child.sendeof()
    child.expect(pexpect.EOF, timeout=90)
    child.close()
    return child.exitstatus, child.before


def write_credentials(access, refresh, expires_in_s, scopes):
    with open(CREDENTIALS) as f:
        creds = json.load(f)
    oauth = creds["claudeAiOauth"]
    oauth.update(accessToken=access, refreshToken=refresh,
                 expiresAt=int(time.time() * 1000) + expires_in_s * 1000, scopes=scopes)
    with open(CREDENTIALS, "w") as f:
        json.dump(creds, f)


def remote_control(extra_env=None):
    """Starts `claude remote-control` and returns what it printed once it registered or refused"""
    child = spawn(["remote-control", "--name", "probe-rc"], extra_env)
    outcome = child.expect([r"environment=env_probe\d+", r"Enable Remote Control\? \(y/n\)", r"Error: [^\r\n]+",
                            pexpect.TIMEOUT], timeout=40)
    if outcome == 1:
        child.send("y")
        child.send("\r")
        outcome = child.expect([r"environment=env_probe\d+", r"Error: [^\r\n]+", pexpect.TIMEOUT], timeout=40)
        outcome = {0: 0, 1: 2, 2: 3}[outcome]
    text = child.after if isinstance(child.after, str) else ""
    if outcome == 0:
        time.sleep(5)  # a poll or two
        child.sendintr()
        if child.expect([pexpect.EOF, pexpect.TIMEOUT], timeout=30) == 1:
            child.terminate(force=True)  # a slow shutdown must not end the run before the summary
    else:
        child.terminate(force=True)
    return outcome == 0, text


os.makedirs(PROJECT, exist_ok=True)
with open(os.path.join(HOME, ".claude.json"), "w") as f:
    # A trusted folder, as isx's own Claude setup marks the instance's projects
    json.dump({"hasCompletedOnboarding": True, "projects": {PROJECT: {"hasTrustDialogAccepted": True}}}, f)

print(f"[1] Sign in with `claude auth login`, the code pasted as a person in an instance would")
mark = len(requests())
login = spawn(["auth", "login"], {"BROWSER": os.path.join(os.path.dirname(os.path.abspath(__file__)),
                                                           "claude-ai-probe-browser.sh"),
                                   "PROBE_BROWSER_FILE": BROWSER_FILE})
login.expect("Paste code", timeout=40)
printed = re.findall(r"https://\S+?(?=\x1b|\s)", login.before)
print(f"        printed URL: {printed[-1] if printed else '(none)'}")
check("the printed sign-in URL is a short claude.ai link", bool(printed) and printed[-1].startswith(
    "https://claude.ai/oauth/authorize?"), repr(login.before[-300:]))
for _ in range(50):  # Claude Code opens the browser beside printing the link
    if os.path.exists(BROWSER_FILE):
        break
    time.sleep(0.1)
with open(BROWSER_FILE) as f:
    browser_url = f.read().split()[0]
print(f"        browser URL: {browser_url}")
scope = re.search(r"[?&]scope=([^&]+)", browser_url)
check("the browser URL names Claude Code's OAuth client and asks for user:inference and user:profile",
      "client_id=9d1c250a-e61b-44d9-88ed-5944d1962f5e" in browser_url and scope is not None
      and "user%3Ainference" in scope.group(1) and "user%3Aprofile" in scope.group(1), browser_url)
state = re.search(r"[?&]state=([^&]+)", browser_url).group(1)
login.sendline(f"probe-code#{state}")
outcome = login.expect(["Login successful", pexpect.TIMEOUT, pexpect.EOF], timeout=40)
check("the pasted code signs in", outcome == 0, login.before[-300:])
login.expect(pexpect.EOF, timeout=20)
exchange = saw(since(mark), "POST", "/v1/oauth/token")
body = json.loads(exchange[0]["body"]) if exchange else {}
print(f"        exchange: {exchange[0]['host'] if exchange else '-'} {json.dumps(body)}")
check("the exchange goes to platform.claude.com as JSON with no credential header",
      bool(exchange) and exchange[0]["host"] == "platform.claude.com"
      and exchange[0]["headers"].get("Content-Type") == "application/json" and credential(exchange[0]) == "none")
check("the exchange carries the code, its verifier, the state and the manual callback",
      body.get("grant_type") == "authorization_code" and body.get("code") == "probe-code"
      and body.get("state") == state and bool(body.get("code_verifier"))
      and body.get("redirect_uri") == "https://platform.claude.com/oauth/code/callback"
      and body.get("client_id") == "9d1c250a-e61b-44d9-88ed-5944d1962f5e", json.dumps(body))
with open(CREDENTIALS) as f:
    oauth = json.load(f).get("claudeAiOauth", {})
print(f"        credentials file keys: {sorted(oauth)}")
check("the credentials file holds the tokens, expiries, scopes and plan",
      {"accessToken", "refreshToken", "expiresAt", "refreshTokenExpiresAt", "scopes", "subscriptionType",
       "rateLimitTier", "accountUuid", "organizationUuid"} <= set(oauth), json.dumps(sorted(oauth)))
check("the plan comes from the profile read with the new token",
      oauth.get("subscriptionType") == "max" and bool(saw(since(mark), "GET", "/api/oauth/profile", "login")))

print("[2] Stand-in tokens with the real scopes pass the local check")
with open(os.path.join(HOME, ".claude", "settings.json"), "w") as f:
    json.dump({"remoteControlAtStartup": True}, f)
write_credentials(STAND_IN_ACCESS, STAND_IN_REFRESH, 3600, FULL_SCOPES)
mark = len(requests())
status, out = headless()
check("a headless turn runs on the stand-in", status == 0 and "probe reply" in out, out[-300:])
turns = saw(since(mark), "POST", "/v1/messages")
check("the turn carries the stand-in as its bearer",
      bool(turns) and turns[0]["headers"].get("Authorization") == "Bearer " + STAND_IN_ACCESS)
check("a headless turn does not register for Remote Control even when remoteControlAtStartup is on",
      not [e for e in since(mark) if "/environments" in e["path"] or "/code/sessions" in e["path"]])
os.remove(os.path.join(HOME, ".claude", "settings.json"))

print("[3] `claude remote-control` on the stand-in")
mark = len(requests())
ok, text = remote_control()
check("Remote Control registers on a stand-in with the real scopes", ok, text)
new = since(mark)
register = saw(new, "POST", "/v1/environments/bridge", "login")
check("registration carries the login token", bool(register))
if register:
    fields = json.loads(register[0]["body"])
    print(f"        registration: {json.dumps(fields)}")
    check("registration names the machine by its host name",
          fields.get("machine_name") == os.uname().nodename, fields.get("machine_name"))
check("polling carries the environment secret, never the login",
      bool(saw(new, "GET", "/v1/environments/{environment}/work/poll", "environment secret"))
      and not saw(new, "GET", "/v1/environments/{environment}/work/poll", "login"))
check("the session for the environment is created with the login token",
      bool(saw(new, "POST", "/v1/sessions", "login")))
check("going offline carries the environment secret",
      bool(saw(new, "POST", "/v1/environments/bridge/{environment}/offline", "environment secret")))

print("[4] The local check reads the file's scopes, not the token's shape, and the variable overrides the file")
for scopes, expect in ((["user:inference"], "full-scope"), (["user:inference", "user:sessions:claude_code"], "full-scope"),
                       (["user:profile", "user:sessions:claude_code"], "subscription")):
    write_credentials(STAND_IN_ACCESS, STAND_IN_REFRESH, 3600, scopes)
    ok, text = remote_control()
    check(f"scopes {' '.join(scopes)} are refused locally ({expect})", not ok and expect in text, text)
write_credentials(STAND_IN_ACCESS, STAND_IN_REFRESH, 3600, ["user:inference", "user:profile"])
ok, text = remote_control()
check("user:inference and user:profile are enough locally", ok, text)
write_credentials("isx_" + "2" * 16, "isx_" + "3" * 16, 3600, FULL_SCOPES)
ok, text = remote_control()
check("a stand-in with no sk-ant- prefix passes too", ok, text)
write_credentials(STAND_IN_ACCESS, STAND_IN_REFRESH, 3600, FULL_SCOPES)
ok, text = remote_control({"CLAUDE_CODE_OAUTH_TOKEN": STAND_IN_ACCESS})
check("CLAUDE_CODE_OAUTH_TOKEN beside the file blocks Remote Control", not ok and "full-scope" in text, text)

print("[5] An interactive claude with remoteControlAtStartup")
with open(os.path.join(HOME, ".claude", "settings.json"), "w") as f:
    json.dump({"remoteControlAtStartup": True}, f)
mark = len(requests())
interactive = spawn([])
deadline = time.time() + 60
while time.time() < deadline and not saw(since(mark), "POST", "/v1/code/sessions/{session}/bridge"):
    try:
        interactive.expect(pexpect.TIMEOUT, timeout=1)
    except pexpect.EOF:
        break
deadline = time.time() + 40  # the stub's worker token is short-lived, so one renewal happens
while time.time() < deadline:  # keep reading, so a full pty never blocks claude's writes
    try:
        interactive.expect(pexpect.TIMEOUT, timeout=1)
    except pexpect.EOF:
        break
interactive.sendintr()
interactive.sendintr()
interactive.terminate(force=True)
new = since(mark)
create = saw(new, "POST", "/v1/code/sessions", "login")
check("the session is created with the login token", bool(create))
if create:
    print(f"        session: {create[0]['body']}")
    check("the session names no machine, only a title that starts with the host name",
          "machine_name" not in json.loads(create[0]["body"])
          and json.loads(create[0]["body"]).get("title", "").startswith(os.uname().nodename))
check("the worker token is fetched, and renewed, with the login token",
      len(saw(new, "POST", "/v1/code/sessions/{session}/bridge", "login")) >= 2)
worker = [e for e in new if "/worker" in e["path"]]
check("the worker's own traffic carries the worker token alone",
      bool(worker) and all(credential(e) == "worker token" for e in worker))
os.remove(os.path.join(HOME, ".claude", "settings.json"))

print("[6] A refresh of an expired stand-in")
write_credentials(STAND_IN_ACCESS, STAND_IN_REFRESH, -60, FULL_SCOPES)
mark = len(requests())
status, out = headless()
refresh = [e for e in saw(since(mark), "POST", "/v1/oauth/token") if '"refresh_token"' in e["body"]]
body = json.loads(refresh[0]["body"]) if refresh else {}
print(f"        refresh: {json.dumps(body)}")
check("the refresh sends the stand-in refresh token, the client and a scope list, with no credential header",
      body.get("grant_type") == "refresh_token" and body.get("refresh_token") == STAND_IN_REFRESH
      and body.get("client_id") == "9d1c250a-e61b-44d9-88ed-5944d1962f5e" and "scope" in body
      and credential(refresh[0]) == "none")
with open(CREDENTIALS) as f:
    after = json.load(f)["claudeAiOauth"]
check("the refresh runs the turn", status == 0 and "probe reply" in out, out[-300:])
check("the refreshed pair replaces both tokens in the file",
      after.get("accessToken", "").startswith("sk-ant-oat01-STUB")
      and after.get("refreshToken", "").startswith("sk-ant-ort01-STUB"), json.dumps(after))

print("[7] Sign-out")
mark = len(requests())
logout = spawn(["auth", "logout"])
logout.expect(pexpect.EOF, timeout=40)
revoke = saw(since(mark), "POST", "/v1/oauth/token/revoke")
print(f"        revoke: {revoke[0]['body'] if revoke else '-'}")
check("sign-out revokes the refresh token at platform.claude.com",
      bool(revoke) and json.loads(revoke[0]["body"]).get("token_type_hint") == "refresh_token")
check("sign-out removes the credentials file", not os.path.exists(CREDENTIALS))

print("\nEvery call Claude Code made, and the credential it carried:")
table = {}
for e in requests():
    key = (e["host"], e["method"], template(e["path"]))
    table.setdefault(key, set()).add(credential(e))
for (host, method, path), creds in sorted(table.items()):
    print(f"  {host:22} {method:5} {path:62} {', '.join(sorted(creds))}")

print(f"\n{passed} passed, {len(failed)} failed")
for f in failed:
    print(f"  - {f}")
sys.exit(1 if failed else 0)
