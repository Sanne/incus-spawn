#!/usr/bin/env python3
"""A local stand-in for Anthropic's sign-in endpoints and Remote Control (#1257, phase A).

probe-claude-ai-login.sh runs the real Claude Code against it inside a network namespace that
has nothing but loopback, so no step needs a claude.ai account or reaches Anthropic. It answers
what Claude Code (the version the probe records) asks for during a claude.ai sign-in, a turn,
Remote Control and a sign-out:

  platform.claude.com  POST /v1/oauth/token          authorization_code and refresh_token
                                                     grants (JSON bodies); mints a fresh pair
                       POST /v1/oauth/token/revoke   recorded, 200
  api.anthropic.com    GET  /api/oauth/profile       a Max plan, which sets subscriptionType
                       GET  /api/oauth/claude_cli/roles
                       POST /api/eval/sdk-<key>      feature flags, with tengu_ccr_bridge on:
                                                     Remote Control refuses to start without it
                       POST /v1/messages             one turn, streamed or not
                       POST /v1/environments/bridge  `claude remote-control` registers here and
                                                     gets an environment secret
                       GET  /v1/environments/<id>/work/poll   no work, after a short wait
                       POST /v1/sessions             a session for that environment
                       POST /v1/code/sessions        the session an interactive claude creates
                                                     when remoteControlAtStartup is on
                       POST /v1/code/sessions/<id>/bridge     a worker token for it
                       /v1/code/sessions/<id>/worker...       the worker's own traffic, 200

Everything else is recorded and answered 404, so the probe sees every call a client made.
The credential a request carries is what the probe is about, so every request is logged with
its headers and the start of its body.

Tokens are minted here, random per run. Nothing here is a real credential.

Usage: claude-ai-stub.py <cert.pem> <key.pem> <log.jsonl> [port]
"""

import json
import secrets
import ssl
import sys
import threading
import time
import uuid
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from urllib.parse import urlsplit

CERT, KEY, LOG = sys.argv[1], sys.argv[2], sys.argv[3]
PORT = int(sys.argv[4]) if len(sys.argv) > 4 else 443
RUN = secrets.token_hex(4)
ACCOUNT = str(uuid.uuid4())
ORG = str(uuid.uuid4())
EMAIL = "probe@example.invalid"
# What the authorize URL of Claude Code 2.1.353 asks for; a token answer grants all of it
SCOPES = ("org:create_api_key user:profile user:inference user:sessions:claude_code user:mcp_servers"
          " user:file_upload user:plugins user:privacy_consents:write org:desktop_config")
# Short enough that an interactive session renews its worker token within the probe
WORKER_TTL = 315

lock = threading.Lock()
counter = {"environment": 0, "session": 0}


def mint(prefix):
    return prefix + RUN + secrets.token_hex(12)


def record(entry):
    with lock, open(LOG, "a") as f:
        f.write(json.dumps(entry) + "\n")


def turn_events(model):
    message = {"id": "msg_probe", "type": "message", "role": "assistant", "model": model, "content": [],
               "stop_reason": None, "stop_sequence": None, "usage": {"input_tokens": 1, "output_tokens": 1}}
    return [
        ("message_start", {"type": "message_start", "message": message}),
        ("content_block_start", {"type": "content_block_start", "index": 0, "content_block": {"type": "text", "text": ""}}),
        ("content_block_delta", {"type": "content_block_delta", "index": 0, "delta": {"type": "text_delta", "text": "probe reply"}}),
        ("content_block_stop", {"type": "content_block_stop", "index": 0}),
        ("message_delta", {"type": "message_delta", "delta": {"stop_reason": "end_turn", "stop_sequence": None},
                           "usage": {"output_tokens": 2}}),
        ("message_stop", {"type": "message_stop"}),
    ]


class Handler(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"

    def log_message(self, *args):
        pass

    def read_body(self):
        length = int(self.headers.get("Content-Length") or 0)
        if length:
            return self.rfile.read(length)
        if self.headers.get("Transfer-Encoding", "").lower() != "chunked":
            return b""
        out = b""
        while True:
            size = int(self.rfile.readline().strip() or b"0", 16)
            if size == 0:
                self.rfile.readline()
                return out
            out += self.rfile.read(size)
            self.rfile.readline()

    def send(self, code, obj=None, raw=None, ctype="application/json"):
        """Holds the answer: handle_any records the request first, so a client that exits on it is already logged"""
        self.answer = (code, raw if raw is not None else json.dumps(obj if obj is not None else {}).encode(), ctype)
        return code

    def write_answer(self):
        code, data, ctype = self.answer
        self.send_response(code)
        self.send_header("Content-Type", ctype)
        self.send_header("Content-Length", str(len(data)))
        self.end_headers()
        if self.command != "HEAD":  # a HEAD answer has headers alone, or the next response reads the body
            self.wfile.write(data)

    def handle_any(self):
        body = self.read_body()
        url = urlsplit(self.path)
        host = (self.headers.get("Host") or "").split(":")[0]
        try:
            fields = json.loads(body) if body else {}
        except ValueError:
            fields = {}
        try:
            status, note = self.route(url.path, fields if isinstance(fields, dict) else {})
        except Exception as e:  # keep the probe going, and record why
            status, note = self.send(500, {"error": str(e)}), "stub error"
        record({"t": time.time(), "method": self.command, "host": host, "path": url.path, "query": url.query,
                "headers": dict(self.headers.items()), "body": body[:8192].decode("utf-8", "replace"),
                "status": status, "note": note})
        self.write_answer()

    do_GET = do_POST = do_PUT = do_PATCH = do_DELETE = do_HEAD = handle_any

    def tokens(self):
        return {"token_type": "Bearer", "access_token": mint("sk-ant-oat01-STUB"),
                "refresh_token": mint("sk-ant-ort01-STUB"), "expires_in": 28800, "scope": SCOPES,
                "organization": {"uuid": ORG, "name": "Probe Org"},
                "account": {"uuid": ACCOUNT, "email_address": EMAIL}}

    def route(self, path, j):
        if path == "/v1/oauth/token":
            grant = j.get("grant_type")
            if grant in ("authorization_code", "refresh_token"):
                return self.send(200, self.tokens()), grant
            return self.send(400, {"error": "unsupported_grant_type"}), "unknown grant"
        if path == "/v1/oauth/token/revoke":
            return self.send(200, {}), "revoke"
        if path == "/api/hello":
            return self.send(200, {"message": "hello"}), "hello"
        if path == "/api/oauth/profile":
            return self.send(200, {
                "account": {"uuid": ACCOUNT, "email": EMAIL, "email_address": EMAIL, "full_name": "Probe",
                            "display_name": "Probe", "has_claude_max": True, "has_claude_pro": False,
                            "created_at": "2025-01-01T00:00:00Z"},
                "organization": {"uuid": ORG, "name": "Probe Org", "organization_type": "claude_max",
                                 "billing_type": "stripe_subscription", "rate_limit_tier": "default_claude_max_20x",
                                 "has_extra_usage_enabled": False}}), "profile"
        if path == "/api/oauth/claude_cli/roles":
            return self.send(200, {"organization_role": "admin", "workspace_role": None,
                                   "organization_name": "Probe Org"}), "roles"
        if path.startswith("/api/eval/sdk-"):
            return self.send(200, {"features": {"tengu_ccr_bridge": {"defaultValue": True}}}), "feature flags"
        if path == "/v1/messages":
            if j.get("stream"):
                raw = "".join(f"event: {e}\ndata: {json.dumps(d)}\n\n" for e, d in turn_events(j.get("model", "x")))
                return self.send(200, raw=raw.encode(), ctype="text/event-stream"), "turn"
            return self.send(200, {"id": "msg_probe", "type": "message", "role": "assistant",
                                   "model": j.get("model", "x"), "content": [{"type": "text", "text": "probe reply"}],
                                   "stop_reason": "end_turn", "stop_sequence": None,
                                   "usage": {"input_tokens": 1, "output_tokens": 2}}), "turn"
        if path == "/v1/messages/count_tokens":
            return self.send(200, {"input_tokens": 1}), "count tokens"
        if path == "/v1/environments/bridge":
            with lock:
                counter["environment"] += 1
                n = counter["environment"]
            return self.send(200, {"environment_id": f"env_probe{n}",
                                   "environment_secret": mint("envsec_STUB")}), "register"
        if path.startswith("/v1/environments/") and path.endswith("/work/poll"):
            time.sleep(2)
            return self.send(200, raw=b"null"), "poll"
        if path == "/v1/sessions" and self.command == "POST":
            return self.send(200, {"id": "session_probe" + secrets.token_hex(4), "title": j.get("title"),
                                   "environment_id": j.get("environment_id"), "session_status": "idle"}), "session"
        if path == "/v1/code/sessions" and self.command == "POST":
            return self.send(200, {"session": {"id": "cse_probe" + secrets.token_hex(4),
                                               "title": j.get("title")}}), "code session"
        if path.startswith("/v1/code/sessions/") and path.endswith("/bridge") and self.command == "POST":
            return self.send(200, {"worker_jwt": mint("wjwt_STUB"), "expires_in": WORKER_TTL,
                                   "api_base_url": "https://api.anthropic.com", "worker_epoch": 1}), "worker token"
        if path.startswith("/v1/code/sessions/") and "/worker" in path:
            if path.endswith("/worker/events/stream"):
                time.sleep(5)
                return self.send(200, raw=b"", ctype="text/event-stream"), "worker stream"
            if path.endswith("/worker") and self.command == "GET":
                return self.send(200, {"worker_epoch": 1, "external_metadata": {}, "worker_status": "idle"}), "worker"
            return self.send(200, {}), "worker"
        return self.send(404, {"type": "error", "error": {"type": "not_found_error", "message": "probe stub"}}), "unhandled"


server = ThreadingHTTPServer(("127.0.0.1", PORT), Handler)
server.daemon_threads = True
context = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
context.load_cert_chain(CERT, KEY)
server.socket = context.wrap_socket(server.socket, server_side=True)
print("stub up", RUN, flush=True)
server.serve_forever()
