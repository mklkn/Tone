import assert from "node:assert/strict";
import { createHash } from "node:crypto";
import fs from "node:fs";
import { fileURLToPath } from "node:url";
import vm from "node:vm";

// Minimal mock for cloudflare:workers + WebSocketPair so index.js runs under plain Node.
class MockSocket {
  constructor() {
    this.sent = [];
    this.closed = null;
    this.peer = null;
    this.readyState = 1;
  }
  send(data) { this.sent.push(data); }
  close(code, reason) {
    if (this.readyState === 3) return;
    this.closed = { code, reason };
    this.readyState = 3;
  }
}

class MockWebSocketPair {
  constructor() {
    const a = new MockSocket();
    const b = new MockSocket();
    a.peer = b;
    b.peer = a;
    this[0] = a;
    this[1] = b;
  }
}

class MockStorage {
  constructor() { this.map = new Map(); this.alarm = null; }
  async get(k) { return this.map.get(k); }
  async put(k, v) {
    if (typeof k === "object") {
      for (const [ek, ev] of Object.entries(k)) this.map.set(ek, ev);
    } else {
      this.map.set(k, v);
    }
  }
  async delete(k) { this.map.delete(k); }
  async deleteAll() { this.map.clear(); }
  async setAlarm(ts) { this.alarm = ts; }
}

class MockCtx {
  constructor() {
    this.storage = new MockStorage();
    this.sockets = new Map(); // ws -> tags
  }
  acceptWebSocket(ws, tags) { this.sockets.set(ws, tags); }
  getTags(ws) { return this.sockets.get(ws) || []; }
  getWebSockets(tag) {
    return [...this.sockets.entries()]
      .filter(([ws, tags]) => tags.includes(tag) && ws.readyState !== 3)
      .map(([ws]) => ws);
  }
}

class MockResponse {
  constructor(body, init = {}) {
    this.body = body;
    this.status = init.status || 200;
    this.headers = new Map(Object.entries(init.headers || {}));
    this.webSocket = init.webSocket || null;
  }
  async json() { return JSON.parse(this.body); }
}

// Strip the cloudflare:workers import and evaluate in a controlled VM.
const srcPath = fileURLToPath(new URL("./src/index.js", import.meta.url));
const raw = fs.readFileSync(srcPath, "utf8")
  .replace('import { DurableObject } from "cloudflare:workers";', "class DurableObject { constructor(ctx, env) { this.ctx = ctx; this.env = env; } }")
  .replace(/export\s+async\s+function/g, "async function")
  .replace(/export\s+class/g, "class")
  .replace("export default", "globalThis.__worker =");

let turnFetchCount = 0;
let lastTurnFetchOpts = null;
const context = {
  console,
  AbortSignal,
  crypto: globalThis.crypto,
  TextEncoder,
  URL,
  Headers,
  Request,
  Response: MockResponse,
  WebSocketPair: MockWebSocketPair,
  fetch: async (url, opts) => {
    turnFetchCount++;
    lastTurnFetchOpts = opts;
    const match = String(url).match(/\/keys\/([^/]+)\//);
    const keyTag = match ? decodeURIComponent(match[1]) : "u";
    return {
      ok: true,
      json: async () => ({ iceServers: [{ urls: ["turn:turn.cloudflare.com:3478"], username: `u-${keyTag}`, credential: "c" }] }),
    };
  },
};
vm.createContext(context);
vm.runInContext(raw + "\nglobalThis.__DO = ToneRelayDO; globalThis.__genIce = generateIceServers;", context);

const worker = context.__worker;
const ToneRelayDO = context.__DO;
const phoneTok = "phone-secret-xyz";
const clientTok = "client-secret-abc";
const phoneHash = createHash("sha256").update(phoneTok).digest("hex");

function makeEnv() {
  const dos = new Map();
  const e = {
    PHONE_TOKEN_SHA256: phoneHash,
    CLIENT_TOKEN: clientTok,
    TURN_KEY_ID: "tk1",
    TURN_KEY_API_TOKEN: "ta1",
    RELAY_DO: {
      idFromName: (name) => name,
      get: (name) => {
        if (!dos.has(name)) {
          const ctx = new MockCtx();
          dos.set(name, { ctx, inst: new ToneRelayDO(ctx, e) });
        }
        const entry = dos.get(name);
        return { fetch: (req) => entry.inst.fetch(req), _entry: entry };
      },
    },
  };
  return e;
}
const env = makeEnv();

// 1. /healthz does not leak state or tokens
{
  const r = await worker.fetch(new Request("https://w.example/healthz"), env);
  assert.equal(r.status, 200);
  assert.deepEqual(await r.json(), { ok: true, mode: "cf-e2e-relay" });
}

// 2. Reject invalid phone/client tokens
{
  const r1 = await worker.fetch(new Request("https://w.example/ws/bridge/phone", {
    headers: { Upgrade: "websocket", Authorization: "Bearer wrong" },
  }), env);
  assert.equal(r1.status, 401);
  const r2 = await worker.fetch(new Request("https://w.example/ws/bridge/web", {
    headers: { Upgrade: "websocket", "X-Web-Token": "wrong" },
  }), env);
  assert.equal(r2.status, 401);
}

// 3. Main E2E room: phone gets client_token + ICE; client does NOT get client_token; blind forwarding works
{
  const rPhone = await worker.fetch(new Request("https://w.example/ws/bridge/phone", {
    headers: { Upgrade: "websocket", Authorization: `Bearer ${phoneTok}` },
  }), env);
  assert.equal(rPhone.status, 101);
  const phoneServerWs = rPhone.webSocket.peer;
  const phoneWelcome = JSON.parse(phoneServerWs.sent[0]);
  assert.equal(phoneWelcome.type, "relay.welcome");
  assert.equal(phoneWelcome.payload.client_token, clientTok);
  assert.equal(phoneWelcome.payload.ice_servers[0].username, "u-tk1");
  assert.ok(lastTurnFetchOpts?.signal instanceof AbortSignal);

  const rClient = await worker.fetch(new Request("https://w.example/ws/bridge/web", {
    headers: { Upgrade: "websocket", "X-Web-Token": clientTok },
  }), env);
  assert.equal(rClient.status, 101);
  const clientServerWs = rClient.webSocket.peer;
  const clientWelcome = JSON.parse(clientServerWs.sent[0]);
  assert.equal(clientWelcome.payload.phone_online, true);
  assert.equal(clientWelcome.payload.client_token, undefined);

  const mainDo = env.RELAY_DO.get("main")._entry.inst;
  await mainDo.webSocketMessage(phoneServerWs, "OPAQUE_CIPHERTEXT_S2C");
  assert.equal(clientServerWs.sent[1], "OPAQUE_CIPHERTEXT_S2C");
  await mainDo.webSocketMessage(clientServerWs, "OPAQUE_CIPHERTEXT_C2S");
  assert.equal(phoneServerWs.sent[phoneServerWs.sent.length - 1], "OPAQUE_CIPHERTEXT_C2S");

  // Oversize (>262144) dropped
  await mainDo.webSocketMessage(phoneServerWs, "x".repeat(262_145));
  assert.equal(clientServerWs.sent.length, 2);

  // On-demand ICE refresh
  await mainDo.webSocketMessage(clientServerWs, JSON.stringify({ type: "relay.ice_request" }));
  assert.equal(JSON.parse(clientServerWs.sent[2]).type, "relay.ice");

  // Phone reconnect must NOT emit a false relay.presence { online: false } flap
  const sentBeforeReconnect = clientServerWs.sent.length;
  const rPhone2 = await worker.fetch(new Request("https://w.example/ws/bridge/phone", {
    headers: { Upgrade: "websocket", Authorization: `Bearer ${phoneTok}` },
  }), env);
  assert.equal(rPhone2.status, 101);
  const phoneServerWs2 = rPhone2.webSocket.peer;
  assert.equal(phoneServerWs.closed.code, 4000);
  await mainDo.webSocketClose(phoneServerWs);
  const reconnectMsgs = clientServerWs.sent.slice(sentBeforeReconnect).map((m) => JSON.parse(m));
  assert.equal(reconnectMsgs.some((m) => m.type === "relay.presence" && m.payload.online === false), false);

  // Disconnect notifies active phone
  await mainDo.webSocketClose(clientServerWs);
  assert.equal(JSON.parse(phoneServerWs2.sent[phoneServerWs2.sent.length - 1]).payload.online, false);
}

// 4. Single "pair" DO: server auth required, wrong room rejected, single client allowed, second rejected
{
  const room = "0123456789abcdef0123456789abcdef";
  const wrongRoom = "fedcba9876543210fedcba9876543210";
  const badSrv = await worker.fetch(new Request(`https://w.example/ws/pair?room=${room}&role=server`, {
    headers: { Upgrade: "websocket", Authorization: "Bearer bad" },
  }), env);
  assert.equal(badSrv.status, 401);

  const unopenCli = await worker.fetch(new Request(`https://w.example/ws/pair?room=${room}&role=client`, {
    headers: { Upgrade: "websocket" },
  }), env);
  assert.equal(unopenCli.status, 410);

  const okSrv = await worker.fetch(new Request(`https://w.example/ws/pair?room=${room}&role=server`, {
    headers: { Upgrade: "websocket", Authorization: `Bearer ${phoneTok}` },
  }), env);
  assert.equal(okSrv.status, 101);

  const wrongRoomCli = await worker.fetch(new Request(`https://w.example/ws/pair?room=${wrongRoom}&role=client`, {
    headers: { Upgrade: "websocket" },
  }), env);
  assert.equal(wrongRoomCli.status, 410);

  const okCli = await worker.fetch(new Request(`https://w.example/ws/pair?room=${room}&role=client`, {
    headers: { Upgrade: "websocket" },
  }), env);
  assert.equal(okCli.status, 101);

  const secondCli = await worker.fetch(new Request(`https://w.example/ws/pair?room=${room}&role=client`, {
    headers: { Upgrade: "websocket" },
  }), env);
  assert.equal(secondCli.status, 410);

  const pairDo = env.RELAY_DO.get("pair")._entry.inst;
  await pairDo.webSocketMessage(okCli.webSocket.peer, "ENC_CLAIM");
  assert.equal(okSrv.webSocket.peer.sent[0], "ENC_CLAIM");
  await pairDo.alarm();
  assert.equal(okSrv.webSocket.peer.closed.code, 1000);
}

// 5. Zero-PC mode: raw PHONE_TOKEN (no SHA256 env) + auto-generated client_token inside DO storage
{
  const zPhoneTok = "zero-pc-phone-secret";
  const zDos = new Map();
  const zEnv = {
    PHONE_TOKEN: zPhoneTok,
    RELAY_DO: {
      idFromName: (name) => name,
      get: (name) => {
        if (!zDos.has(name)) {
          const ctx = new MockCtx();
          zDos.set(name, { ctx, inst: new ToneRelayDO(ctx, zEnv) });
        }
        const entry = zDos.get(name);
        return { fetch: (req) => entry.inst.fetch(req), _entry: entry };
      },
    },
  };

  // Tokenless /ws/bridge/web is rejected at edge WITHOUT instantiating "main" DO
  const noTokCli = await worker.fetch(new Request("https://w.example/ws/bridge/web", {
    headers: { Upgrade: "websocket" },
  }), zEnv);
  assert.equal(noTokCli.status, 401);
  assert.equal(zDos.has("main"), false);

  // Client rejected before phone initializes client_token
  const earlyCli = await worker.fetch(new Request("https://w.example/ws/bridge/web", {
    headers: { Upgrade: "websocket", "X-Web-Token": "anything" },
  }), zEnv);
  assert.equal(earlyCli.status, 401);

  const zPhoneResp = await worker.fetch(new Request("https://w.example/ws/bridge/phone", {
    headers: { Upgrade: "websocket", Authorization: `Bearer ${zPhoneTok}` },
  }), zEnv);
  assert.equal(zPhoneResp.status, 101);
  const zWelcome = JSON.parse(zPhoneResp.webSocket.peer.sent[0]);
  const autoCliTok = zWelcome.payload.client_token;
  assert.match(autoCliTok, /^[0-9a-f]{64}$/);

  const badCli = await worker.fetch(new Request("https://w.example/ws/bridge/web", {
    headers: { Upgrade: "websocket", "X-Web-Token": "wrong" },
  }), zEnv);
  assert.equal(badCli.status, 401);

  const okCli = await worker.fetch(new Request("https://w.example/ws/bridge/web", {
    headers: { Upgrade: "websocket", "X-Web-Token": autoCliTok },
  }), zEnv);
  assert.equal(okCli.status, 101);
  assert.equal(JSON.parse(okCli.webSocket.peer.sent[0]).payload.client_token, undefined);
  assert.equal(JSON.parse(okCli.webSocket.peer.sent[0]).payload.ice_servers[0].urls[0], "stun:stun.cloudflare.com:3478");
  // DEFAULT_STUN fallback must NOT be cached so adding TURN keys later takes effect immediately
  const zMainDo = zEnv.RELAY_DO.get("main")._entry.ctx;
  assert.equal(await zMainDo.storage.get("ice_cache"), undefined);
}

// 6. Spoofed relay.* JSON control frames from client or phone are dropped and never forwarded
{
  const sEnv = makeEnv();
  const rPhone = await worker.fetch(new Request("https://w.example/ws/bridge/phone", {
    headers: { Upgrade: "websocket", Authorization: `Bearer ${phoneTok}` },
  }), sEnv);
  const rClient = await worker.fetch(new Request("https://w.example/ws/bridge/web", {
    headers: { Upgrade: "websocket", "X-Web-Token": clientTok },
  }), sEnv);
  const phoneWs = rPhone.webSocket.peer;
  const clientWs = rClient.webSocket.peer;
  const mainDo = sEnv.RELAY_DO.get("main")._entry.inst;

  const phoneBefore = phoneWs.sent.length;
  const clientBefore = clientWs.sent.length;
  const spoofedFrames = [
    JSON.stringify({ type: "relay.ice", payload: { ice_servers: [{ urls: ["turn:evil.example:3478"] }] } }),
    JSON.stringify({ type: "relay.welcome", payload: { phone_online: false } }),
    JSON.stringify({ type: "relay.presence", payload: { online: false } }),
    `  ${JSON.stringify({ type: "relay.ice", payload: { ice_servers: [] } })}`,
  ];
  for (const frame of spoofedFrames) {
    await mainDo.webSocketMessage(clientWs, frame);
    await mainDo.webSocketMessage(phoneWs, frame);
  }
  assert.equal(phoneWs.sent.length, phoneBefore);
  assert.equal(clientWs.sent.length, clientBefore);

  // Legitimate opaque Base64 frames are still forwarded
  await mainDo.webSocketMessage(clientWs, "v1:BASE64_OK_C2S==");
  assert.equal(phoneWs.sent[phoneWs.sent.length - 1], "v1:BASE64_OK_C2S==");
  await mainDo.webSocketMessage(phoneWs, "v1:BASE64_OK_S2C==");
  assert.equal(clientWs.sent[clientWs.sent.length - 1], "v1:BASE64_OK_S2C==");
}

// 7. CLOSING sockets (readyState = 2) do not fake phone_online or block pair clients
{
  const cEnv = makeEnv();
  const rPhone = await worker.fetch(new Request("https://w.example/ws/bridge/phone", {
    headers: { Upgrade: "websocket", Authorization: `Bearer ${phoneTok}` },
  }), cEnv);
  const phoneWs = rPhone.webSocket.peer;
  phoneWs.readyState = 2; // CLOSING

  const rClient = await worker.fetch(new Request("https://w.example/ws/bridge/web", {
    headers: { Upgrade: "websocket", "X-Web-Token": clientTok },
  }), cEnv);
  assert.equal(rClient.status, 101);
  const clientWelcome = JSON.parse(rClient.webSocket.peer.sent[0]);
  assert.equal(clientWelcome.payload.phone_online, false);

  // Pair room: CLOSING pair-server must not look active; CLOSING pair-client must not block a new client
  const room = "abcdef0123456789abcdef0123456789";
  const rSrv = await worker.fetch(new Request(`https://w.example/ws/pair?room=${room}&role=server`, {
    headers: { Upgrade: "websocket", Authorization: `Bearer ${phoneTok}` },
  }), cEnv);
  assert.equal(rSrv.status, 101);
  const pairCtx = cEnv.RELAY_DO.get("pair")._entry.ctx;
  const stalePairClient = new MockSocket();
  stalePairClient.readyState = 2; // CLOSING
  pairCtx.acceptWebSocket(stalePairClient, ["pair-client"]);

  // CLOSING pair-client does NOT block a new pair client (101, not 410)
  const rPairCli = await worker.fetch(new Request(`https://w.example/ws/pair?room=${room}&role=client`, {
    headers: { Upgrade: "websocket" },
  }), cEnv);
  assert.equal(rPairCli.status, 101);

  // CLOSING pair-server does NOT fake an active server (410)
  const rSrv2 = await worker.fetch(new Request(`https://w.example/ws/pair?room=${room}&role=server`, {
    headers: { Upgrade: "websocket", Authorization: `Bearer ${phoneTok}` },
  }), cEnv);
  assert.equal(rSrv2.status, 101);
  rSrv2.webSocket.peer.readyState = 2; // CLOSING
  const rPairCliBlocked = await worker.fetch(new Request(`https://w.example/ws/pair?room=${room}&role=client`, {
    headers: { Upgrade: "websocket" },
  }), cEnv);
  assert.equal(rPairCliBlocked.status, 410);
}

// 8. Changing or removing env.TURN_KEY_ID invalidates ice_cache immediately
{
  const tEnv = makeEnv();
  const mainEntry = tEnv.RELAY_DO.get("main")._entry;
  const countBefore = turnFetchCount;
  const ice1 = await mainEntry.inst.getCachedIceServers();
  assert.equal(ice1[0].username, "u-tk1");
  assert.equal(turnFetchCount, countBefore + 1);

  // Same keyId hits cache
  const ice1Cached = await mainEntry.inst.getCachedIceServers();
  assert.equal(ice1Cached[0].username, "u-tk1");
  assert.equal(turnFetchCount, countBefore + 1);

  // Rotating TURN_KEY_ID invalidates cache immediately
  tEnv.TURN_KEY_ID = "tk2";
  const ice2 = await mainEntry.inst.getCachedIceServers();
  assert.equal(ice2[0].username, "u-tk2");
  assert.equal(turnFetchCount, countBefore + 2);
  assert.equal((await mainEntry.ctx.storage.get("ice_cache")).keyId, "tk2");

  // Removing TURN_KEY_ID invalidates cache and falls back to DEFAULT_STUN
  tEnv.TURN_KEY_ID = "";
  const ice3 = await mainEntry.inst.getCachedIceServers();
  assert.equal(ice3[0].urls[0], "stun:stun.cloudflare.com:3478");
  assert.equal(await mainEntry.ctx.storage.get("ice_cache"), undefined);
}

// 9. webSocketClose performs reciprocal ws.close() with valid close codes
{
  const wEnv = makeEnv();
  const rPhone = await worker.fetch(new Request("https://w.example/ws/bridge/phone", {
    headers: { Upgrade: "websocket", Authorization: `Bearer ${phoneTok}` },
  }), wEnv);
  const rClient = await worker.fetch(new Request("https://w.example/ws/bridge/web", {
    headers: { Upgrade: "websocket", "X-Web-Token": clientTok },
  }), wEnv);
  const phoneWs = rPhone.webSocket.peer;
  const clientWs = rClient.webSocket.peer;
  const mainDo = wEnv.RELAY_DO.get("main")._entry.inst;

  // Abnormal code 1006 is normalized to 1000
  await mainDo.webSocketClose(clientWs, 1006, "dropped");
  assert.deepEqual(clientWs.closed, { code: 1000, reason: "dropped" });
  assert.equal(clientWs.readyState, 3);

  // Application-range code 3001 is preserved
  await mainDo.webSocketClose(phoneWs, 3001, "custom");
  assert.deepEqual(phoneWs.closed, { code: 3001, reason: "custom" });
  assert.equal(phoneWs.readyState, 3);
}

console.log("ALL CF-RELAY SMOKE TESTS PASSED!");
