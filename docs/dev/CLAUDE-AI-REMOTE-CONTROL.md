# Remote Control on a claude.ai login kept on the host: what Claude Code sends

Status: phase A of #1257, probed and not built.
Probed on 2026-12-20 against Claude Code 2.1.353, with no account: the real `claude` binary against a local stub of Anthropic's hosts.
`.github/scripts/probe-claude-ai-login.sh` runs it again, in a network namespace that reaches nothing but the stub, and checks each finding below.
Run it on a Claude Code bump: a failed check names what moved.

The design this serves is the 2026-12-20 `### Design` comment on #1257: a `claude-ai` account whose login stays on the host, with stand-in tokens in the instance and the proxy putting the real token on an exact list of calls.
This page records only what the client does.
What Anthropic's server accepts needs a real account, which is phase B.

## What the probe settles

- **Stand-in tokens pass the local check.**
  Claude Code reads the scopes in `~/.claude/.credentials.json`, never the token's shape: `sk-ant-oat01-isx_…` ran a turn and started Remote Control, and a bare `isx_…` started Remote Control too.
  So the stand-ins can carry the instance's proof in any form the proxy recognizes.
- **The local check wants `user:inference` and `user:profile` in the file.**
  Without `user:profile` it refuses as "requires a full-scope login token".
  Without `user:inference` it refuses as "requires a claude.ai subscription".
  `subscriptionType` must name a plan, which Claude Code fills from `/api/oauth/profile` at sign-in.
- **`CLAUDE_CODE_OAUTH_TOKEN` beside the file blocks Remote Control**, so a `claude-ai` instance must not get it, as the design says.
- **A headless `claude -p` does not register**, even with `remoteControlAtStartup` on, so `delegate` workers are unaffected.
- **Remote Control first asks the feature-flag service.**
  `claude remote-control` refuses to start unless `POST /api/eval/sdk-<key>` answers with `tengu_ccr_bridge` on, and that call carries the login token.
  So the endpoint list needs the flag call, which the design's list does not name.

## The sign-in

`claude auth login` prints a short link, `https://claude.ai/oauth/authorize?z-<code challenge>`, and opens its browser at the full URL.
The full URL is `https://claude.com/cai/oauth/authorize` with Claude Code's public client (`client_id=9d1c250a-e61b-44d9-88ed-5944d1962f5e`), a PKCE challenge, a `state`, and a `localhost` callback.
It asks for `org:create_api_key user:profile user:inference user:sessions:claude_code user:mcp_servers user:file_upload user:plugins user:privacy_consents:write org:desktop_config`.
In an instance the browser cannot reach that callback, so the person pastes the code the callback page shows, as `<code>#<state>`.

The exchange is one `POST https://platform.claude.com/v1/oauth/token`, a JSON body with no credential header:

```json
{"grant_type": "authorization_code", "code": "<code>", "redirect_uri": "https://platform.claude.com/oauth/code/callback",
 "client_id": "9d1c250a-e61b-44d9-88ed-5944d1962f5e", "code_verifier": "<verifier>", "state": "<state>"}
```

It names no scope: the answer's `scope` becomes the file's `scopes`.
Claude Code then reads `/api/oauth/profile` and `/api/oauth/claude_cli/roles` with the new access token, and writes:

```json
{"claudeAiOauth": {"accessToken": "...", "refreshToken": "...", "expiresAt": 0, "refreshTokenExpiresAt": 0,
  "scopes": ["..."], "subscriptionType": "max", "subscriptionTypeSource": "profile",
  "rateLimitTier": "default_claude_max_20x", "accountUuid": "...", "organizationUuid": "..."}}
```

`~/.claude.json` gets `oauthAccount`: the email, names, organization and role from the same two reads.

## Refresh and sign-out

An expired access token is refreshed with `POST https://platform.claude.com/v1/oauth/token`, again JSON with no credential header: `grant_type`, the file's `refresh_token`, `client_id`, and a `scope` list.
Claude Code writes both returned tokens back, so a refresh rotates the stand-in pair too.
When the refresh is refused it empties both tokens in the file.
`claude auth logout` sends `POST https://platform.claude.com/v1/oauth/token/revoke` with the refresh token (`token_type_hint: refresh_token`) and deletes the file.
The proxy must answer that revoke locally, since relaying it with the real refresh token would end the host's session for every instance.

## The two ways Remote Control connects

**`claude remote-control`** registers the machine with `POST /v1/environments/bridge`, on the login token.
Its body names the machine: `machine_name` is the host name, beside a random `machine_id`, the folder and its branch.
The answer's `environment_secret` then carries the polling (`GET /v1/environments/<id>/work/poll`) and the offline notice (`POST /v1/environments/bridge/<id>/offline`).
The session it creates (`POST /v1/sessions`) and an archive (`POST /v1/sessions/<id>/archive`) carry the login token.

**An interactive `claude` with `remoteControlAtStartup`** takes another path, with no environment.
It creates a session with `POST /v1/code/sessions`, on the login token, whose body has no `machine_name`: only a `title` that starts with the host name.
`POST /v1/code/sessions/<id>/bridge`, on the login token, answers a `worker_jwt` with its `expires_in`, and Claude Code asks for a new one five minutes before it expires.
Everything under `/v1/code/sessions/<id>/worker` (the event stream, events, heartbeat, state) carries that worker token alone.
`POST /v1/code/sessions/<id>/client/presence` carries the login token.

So the design's rewrite of `machine_name` covers only `claude remote-control`.
For the setting the issue asks for, the name the app shows comes from the `title`, which the proxy would have to rewrite instead.

## Every call, and the credential it carried

From one run of the probe: a sign-in, a turn, both Remote Control paths, a refresh and a sign-out.
"login" is the claude.ai access token or its stand-in; the server-issued secrets are the environment secret and the worker token.

| Host | Call | Credential |
|---|---|---|
| platform.claude.com | `POST /v1/oauth/token` (both grants) | none, the code or refresh token in the body |
| platform.claude.com | `POST /v1/oauth/token/revoke` | none, the refresh token in the body |
| api.anthropic.com | `POST /v1/messages` | login |
| api.anthropic.com | `POST /api/eval/sdk-<key>` | login |
| api.anthropic.com | `GET /api/oauth/profile`, `GET /api/oauth/claude_cli/roles`, `GET /api/oauth/account/settings` | login |
| api.anthropic.com | `POST /v1/environments/bridge`, `POST /v1/sessions`, `POST /v1/sessions/<id>/archive` | login |
| api.anthropic.com | `POST /v1/code/sessions`, `POST /v1/code/sessions/<id>/bridge`, `POST /v1/code/sessions/<id>/client/presence` | login |
| api.anthropic.com | `GET /v1/environments/<id>/work/poll`, `POST /v1/environments/bridge/<id>/offline` | environment secret |
| api.anthropic.com | `/v1/code/sessions/<id>/worker`, `.../worker/events`, `.../worker/events/stream`, `.../worker/heartbeat` | worker token |
| api.anthropic.com | `GET /v1/mcp_servers`, `POST /api/artifacts/mcp`, `POST /api/oauth/validate` | login |
| api.anthropic.com | `GET /api/claude_cli/bootstrap`, `/api/claude_code_grove`, `/api/claude_code_penguin_mode`, `/api/frame/contract/latest`, `/api/organization/claude_code_first_token_date`, `/api/oauth/organizations/<org>/referral/eligibility`, `/v1/privacy-consents/checkup` | login |
| api.anthropic.com | `POST /api/event_logging/v2/batch` | login, or none |
| api.anthropic.com | `HEAD /api/hello`, `GET /api/directory/server-urls` | none |

The stub answered 404 to every call of the last four login rows but `/api/eval`, and a turn and both Remote Control paths still worked.
So refusing them did not stop the client here, though what a 403 does to each needs a run through the proxy.

## Left to phase B

- Whether claude.ai expands the short link into an authorize request whose callback is the manual one the exchange names.
- Whether Anthropic accepts the login relayed through the proxy, on every login call above.
- Whether the server binds reconnect and archive to the registration that made the session.
- Whether the app shows a rewritten `machine_name` or `title`.
- Whether two instances on one login stay connected at once.
- Whether the token answer carries a refresh-token lifetime: the stub sent none, and Claude Code still wrote `refreshTokenExpiresAt`.
