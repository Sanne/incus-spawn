#!/usr/bin/env node
// A stdio MCP server that forwards to a Streamable HTTP one (#2476), for an agent that reads no
// variable and runs no header helper in its MCP config (Antigravity CLI), or that cannot read a
// header from a file (Codex, for the instance secret). A credential in a file
// (--header-file) is read when each request is sent, so a rotation reaches the next request. One in
// a variable (--bearer-env) is the bridge's environment as agy started it, and changes only when
// agy starts the bridge again.
//
//   node isx-mcp-bridge.cjs --url <https url> --bearer-env <VAR>
//   node isx-mcp-bridge.cjs --url <https url> --header <Name> --header-file <path>
'use strict';
const fs = require('fs');
const http = require('http');
const https = require('https');
const readline = require('readline');
const { setTimeout: pause } = require('timers/promises');

const args = process.argv.slice(2);
const opt = (name) => { const i = args.indexOf(name); return i >= 0 ? args[i + 1] : undefined; };
const url = opt('--url');
const bearerEnv = opt('--bearer-env');
const headerName = opt('--header');
const headerFile = opt('--header-file');
if (!url || (!bearerEnv && !(headerName && headerFile))) {
  process.stderr.write('usage: isx-mcp-bridge --url https://… (--bearer-env VAR | --header NAME --header-file PATH)\n');
  process.exit(2);
}

/** The credential header, read now: its variable or file, whichever the bridge was given. */
function credentialHeaders() {
  if (bearerEnv) {
    const token = process.env[bearerEnv];
    return token ? { Authorization: 'Bearer ' + token } : {};
  }
  try {
    const value = fs.readFileSync(headerFile, 'utf8').trim();
    return value ? { [headerName]: value } : {};
  } catch (e) {
    return {};
  }
}

let sessionId;
let protocolVersion;
let initialized = Promise.resolve();
let initMessage;

// Requests go through node:http, never fetch: fetch ends a call whose answer stays silent for
// 300 s, and a .cjs cannot hand it a dispatcher without that limit (#3320). This agent sets no
// socket timeout, so the agent's own deadline and its cancellation decide when a call ends. A
// server need not answer a request it was told is cancelled, nor close its stream, so the bridge
// ends that request's POST itself (inFlight).
const target = new URL(url);
const transport = target.protocol === 'https:' ? https : http;
const connections = new transport.Agent({ keepAlive: true });

/** Sends one request; its response, with the part of fetch's shape the bridge reads. */
function request(method, headers, body, signal) {
  return new Promise((resolve, reject) => {
    const req = transport.request(target, { method, headers, agent: connections, signal }, (res) => resolve({
      status: res.statusCode,
      ok: res.statusCode >= 200 && res.statusCode < 300,
      headers: { get: (name) => { const v = res.headers[name.toLowerCase()]; return Array.isArray(v) ? v.join(', ') : v; } },
      body: res,
    }));
    req.on('error', reject);
    req.end(body);
  });
}

const out = (message) => process.stdout.write(JSON.stringify(message) + '\n');
const fail = (id, text) => { if (id !== undefined && id !== null) out({ jsonrpc: '2.0', id, error: { code: -32000, message: text } }); };

/** The data of each event of a text/event-stream body, as it arrives. */
async function* events(body) {
  const decoder = new TextDecoder();
  let buffer = '';
  for await (const chunk of body) {
    buffer += decoder.decode(chunk, { stream: true });
    let end;
    while ((end = buffer.search(/\r?\n\r?\n/)) >= 0) {
      const block = buffer.slice(0, end);
      buffer = buffer.slice(end).replace(/^\r?\n\r?\n/, '');
      const data = block.split(/\r?\n/).filter((l) => l.startsWith('data:')).map((l) => l.slice(5).replace(/^ /, '')).join('\n');
      if (data) yield data;
    }
  }
  const tail = buffer.split(/\r?\n/).filter((l) => l.startsWith('data:')).map((l) => l.slice(5).replace(/^ /, '')).join('\n');
  if (tail) yield tail;
}

/** Each JSON-RPC text of a response: the data of every event of a stream, or its body whole. */
async function* texts(response) {
  if ((response.headers.get('content-type') || '').includes('text/event-stream')) yield* events(response.body);
  else {
    const chunks = [];
    for await (const chunk of response.body) chunks.push(chunk);
    yield Buffer.concat(chunks).toString('utf8');
  }
}

/** Drops a response's body: a stream may never end, so it is cut; any other is read to its end, keeping the connection. */
const discard = (response) => {
  if ((response.headers.get('content-type') || '').includes('text/event-stream')) response.body.destroy();
  else response.body.resume();
};

const shutdown = new AbortController();

/** What ends the POST of each request still running, by its JSON-RPC id: the agent's cancellation of it. */
const inFlight = new Map();

function post(message, signal) {
  const headers = {
    'Content-Type': 'application/json',
    Accept: 'application/json, text/event-stream',
    ...credentialHeaders(),
  };
  if (message.method !== 'initialize') { // which starts a session, so it names none
    if (sessionId) headers['Mcp-Session-Id'] = sessionId;
    if (protocolVersion) headers['MCP-Protocol-Version'] = protocolVersion;
  }
  // node:http follows no redirect, so the secret header never reaches another origin: a redirect is answered as an error
  return request('POST', headers, JSON.stringify(message), signal ? AbortSignal.any([shutdown.signal, signal]) : shutdown.signal);
}

/** How long an initialize the server refuses for now is sent again, in all. */
const INITIALIZE_WAIT_SECONDS = 30;

/**
 * Sends an initialize, and again after each 429 that says when (Retry-After, in seconds): isx's proxy
 * starts one session of an instance at a time and refuses all but the next (#3628). The last answer
 * is returned, a refusal too once the wait would pass INITIALIZE_WAIT_SECONDS.
 */
async function postInitialize(message, signal) {
  for (let waited = 0; ;) {
    const response = await post(message, signal);
    const seconds = Math.max(1, Number.parseInt(response.headers.get('retry-after'), 10));
    if (response.status !== 429 || !(waited + seconds <= INITIALIZE_WAIT_SECONDS)) return response;
    discard(response);
    await pause(seconds * 1000, undefined, { signal: signal ? AbortSignal.any([shutdown.signal, signal]) : shutdown.signal });
    waited += seconds;
  }
}

/**
 * The server ended our session (another client initialized, or it restarted): initialize again, with what agy sent the first time.
 * The ended session's id is kept until there is a new one, so a call sent meanwhile, or after a renewal that failed, is
 * answered 404 and renews in its turn.
 */
let renewing = null;
function renew() {
  renewing = renewing || (async () => {
    const response = await postInitialize({ ...initMessage, id: 'isx-renew' });
    if (!response.ok) { discard(response); return false; }
    sessionId = response.headers.get('mcp-session-id');
    for await (const text of texts(response)) {
      try {
        const parsed = JSON.parse(text);
        if (parsed && parsed.result && parsed.result.protocolVersion) protocolVersion = parsed.result.protocolVersion;
      } catch (e) { /* not the answer */ }
    }
    discard(await post({ jsonrpc: '2.0', method: 'notifications/initialized' }));
    return true;
  })().catch(() => false).finally(() => { renewing = null; });
  return renewing;
}

async function send(message, retried, cancel) {
  const isRequest = message.method !== undefined && message.id !== undefined;
  const isInitialize = isRequest && message.method === 'initialize';
  // A request the agent cancelled gets no answer of the bridge's: the agent waits for none
  const failed = (text) => { if (isRequest && !(cancel && cancel.signal.aborted)) fail(message.id, text); };
  if (isInitialize) initMessage = message;
  else await initialized;
  const used = sessionId;
  let response;
  try {
    response = await (isInitialize ? postInitialize : post)(message, cancel && cancel.signal);
  } catch (e) {
    return failed('the MCP server could not be reached: ' + (e.code || e.message));
  }
  const session = response.headers.get('mcp-session-id');
  if (session) sessionId = session;
  if (response.status === 404 && used && !isInitialize && !retried && initMessage) {
    discard(response);
    if (sessionId !== used || await renew()) return send(message, true, cancel);
    return failed('the MCP server ended the session and would not start another');
  }
  if (response.status === 202 || !isRequest) {
    discard(response);
    if (!response.ok) failed('the MCP server answered ' + response.status);
    return;
  }
  if (!response.ok) {
    discard(response);
    return failed('the MCP server answered ' + response.status);
  }
  let answered = false;
  try {
    for await (const text of texts(response)) {
      if (relay(text, isInitialize, message.id)) answered = true;
    }
  } catch (e) {
    return failed('the MCP server\'s answer was cut off: ' + e.message);
  }
  if (!answered) failed('the MCP server sent no answer to the request');
}

/** Writes a JSON-RPC message through; whether it is the response to request {@code id}. */
function relay(text, isInitialize, id) {
  let parsed;
  try { parsed = JSON.parse(text); } catch (e) { return false; }
  if (isInitialize && parsed && parsed.result && parsed.result.protocolVersion) protocolVersion = parsed.result.protocolVersion;
  out(parsed);
  return parsed !== null && typeof parsed === 'object' && parsed.id === id && (parsed.result !== undefined || parsed.error !== undefined);
}

process.stdout.on('error', () => process.exit(0)); // agy is gone

const pending = new Set();
const rl = readline.createInterface({ input: process.stdin });
rl.on('line', (line) => {
  if (!line.trim()) return;
  let message;
  try { message = JSON.parse(line); } catch (e) { return; }
  if (message === null || typeof message !== 'object' || Array.isArray(message)) return;
  if (message.method === 'notifications/cancelled' && message.params) {
    const cancel = inFlight.get(JSON.stringify(message.params.requestId));
    if (cancel) cancel.abort();
  }
  const key = message.method !== undefined && message.id !== undefined ? JSON.stringify(message.id) : undefined;
  const cancel = key !== undefined ? new AbortController() : undefined;
  if (cancel) inFlight.set(key, cancel);
  const run = send(message, false, cancel).catch((e) => {
    if (message.method !== undefined && !(cancel && cancel.signal.aborted)) fail(message.id, e.message);
  }).finally(() => { if (cancel && inFlight.get(key) === cancel) inFlight.delete(key); });
  if (message.method === 'initialize') initialized = run;
  pending.add(run);
  run.finally(() => pending.delete(run));
});
rl.on('close', async () => {
  const grace = setTimeout(() => shutdown.abort(), 5000);
  grace.unref();
  try {
    await Promise.allSettled([...pending]);
  } finally {
    clearTimeout(grace);
  }
  if (sessionId) {
    try { discard(await request('DELETE', { 'Mcp-Session-Id': sessionId, ...credentialHeaders() }, undefined, AbortSignal.timeout(2000))); } catch (e) { /* ending anyway */ }
  }
  process.exit(0);
});
