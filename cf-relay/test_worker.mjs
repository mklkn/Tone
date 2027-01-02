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
  async get(k) {
    if (Array.isArray(k)) {
      const out = new Map();
      for (const key of k) {
        if (this.map.has(key)) out.set(key, this.map.get(key));
      }
      return out;
    }
    return this.map.get(k);
  }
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
  async deleteAlarm() { this.alarm = null; }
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
let turnFetchFailOnce = false;
let turnFetchDelayMs = 0;
const context = {
  console,
  setTimeout,
  clearTimeout,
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
    if (turnFetchDelayMs > 0) {
      const d = turnFetchDelayMs;
      turnFetchDelayMs = 0;
      await new Promise((r) => setTimeout(r, d));
    }
    if (turnFetchFailOnce) {
      turnFetchFailOnce = false;
      return { ok: false, status: 500, json: async () => ({}) };
    }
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
  // Delayed alarm with future expiresAt must NOT close active pair session
  await pairDo.alarm();
  assert.equal(okSrv.webSocket.peer.closed, null);
  assert.ok(env.RELAY_DO.get("pair")._entry.ctx.storage.alarm > Date.now());
  // Once expired, alarm closes both pair sockets and clears storage
  await env.RELAY_DO.get("pair")._entry.ctx.storage.put("expiresAt", Date.now() - 1);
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

// 10. ?rotate=1 skips redundant ice_servers/presence bloat and cleanly replaces old client socket
{
  const rEnv = makeEnv();
  const rPhone = await worker.fetch(new Request("https://w.example/ws/bridge/phone", {
    headers: { Upgrade: "websocket", Authorization: `Bearer ${phoneTok}` },
  }), rEnv);
  const rClient = await worker.fetch(new Request("https://w.example/ws/bridge/web", {
    headers: { Upgrade: "websocket", "X-Web-Token": clientTok },
  }), rEnv);
  const phoneWs1 = rPhone.webSocket.peer;
  const clientWs1 = rClient.webSocket.peer;
  const clientBefore = clientWs1.sent.length;
  const phoneBefore = phoneWs1.sent.length;

  // Phone seamless rotation (?rotate=1): omits ice_servers & client_token, no redundant presence to client
  const rPhoneRot = await worker.fetch(new Request("https://w.example/ws/bridge/phone?rotate=1", {
    headers: { Upgrade: "websocket", Authorization: `Bearer ${phoneTok}` },
  }), rEnv);
  assert.equal(rPhoneRot.status, 101);
  const phoneRotWelcome = JSON.parse(rPhoneRot.webSocket.peer.sent[0]);
  assert.equal(phoneRotWelcome.payload.ice_servers, undefined);
  assert.equal(phoneRotWelcome.payload.client_token, undefined);
  assert.equal(phoneWs1.closed.code, 4000);
  assert.equal(clientWs1.sent.length, clientBefore);

  // Client seamless rotation (?rotate=1): omits ice_servers, closes old client with 4000, no redundant presence to phone
  const phoneWs2 = rPhoneRot.webSocket.peer;
  const phone2Before = phoneWs2.sent.length;
  const rClientRot = await worker.fetch(new Request("https://w.example/ws/bridge/web?rotate=1", {
    headers: { Upgrade: "websocket", "X-Web-Token": clientTok },
  }), rEnv);
  assert.equal(rClientRot.status, 101);
  const clientRotWelcome = JSON.parse(rClientRot.webSocket.peer.sent[0]);
  assert.equal(clientRotWelcome.payload.ice_servers, undefined);
  assert.equal(clientRotWelcome.payload.phone_online, true);
  assert.equal(clientWs1.closed.code, 4000);
  assert.equal(phoneWs2.sent.length, phone2Before);
  assert.equal(phoneWs1.sent.length, phoneBefore);
}

// 11. Authenticated HTTP GET /ice returns cached Cloudflare Realtime TURN for both phone and client tokens
{
  const iEnv = makeEnv();
  const unauth = await worker.fetch(new Request("https://w.example/ice"), iEnv);
  assert.equal(unauth.status, 401);

  const badCli = await worker.fetch(new Request("https://w.example/ice", {
    headers: { "X-Web-Token": "wrong-token" },
  }), iEnv);
  assert.equal(badCli.status, 401);

  const okPhone = await worker.fetch(new Request("https://w.example/ice", {
    headers: { Authorization: `Bearer ${phoneTok}` },
  }), iEnv);
  assert.equal(okPhone.status, 200);
  const phoneJson = await okPhone.json();
  assert.equal(phoneJson.ok, true);
  assert.equal(phoneJson.ice_servers[0].username, "u-tk1");

  const okCli = await worker.fetch(new Request("https://w.example/ice", {
    headers: { "X-Web-Token": clientTok },
  }), iEnv);
  assert.equal(okCli.status, 200);
  assert.equal(okCli.headers.get("cache-control"), "no-store");
  const cliJson = await okCli.json();
  assert.equal(cliJson.ok, true);
  assert.equal(cliJson.ice_servers[0].username, "u-tk1");
}

// 12. Multi-client ?rotate=1&cid= only replaces matching client, leaving other clients open
{
  const mEnv = makeEnv();
  await worker.fetch(new Request("https://w.example/ws/bridge/phone", {
    headers: { Upgrade: "websocket", Authorization: `Bearer ${phoneTok}` },
  }), mEnv);
  const c1 = await worker.fetch(new Request("https://w.example/ws/bridge/web?cid=devA", {
    headers: { Upgrade: "websocket", "X-Web-Token": clientTok },
  }), mEnv);
  const c2 = await worker.fetch(new Request("https://w.example/ws/bridge/web?cid=devB", {
    headers: { Upgrade: "websocket", "X-Web-Token": clientTok },
  }), mEnv);
  const c1Rot = await worker.fetch(new Request("https://w.example/ws/bridge/web?rotate=1&cid=devA", {
    headers: { Upgrade: "websocket", "X-Web-Token": clientTok },
  }), mEnv);
  assert.equal(c1Rot.status, 101);
  assert.equal(c1.webSocket.peer.closed?.code, 4000);
  assert.equal(c2.webSocket.peer.closed, null);
}

// 13. TURN 500 negative-caches for 60s and rotating TURN_KEY_API_TOKEN invalidates ice_cache
{
  const nEnv = makeEnv();
  const mainEntry = nEnv.RELAY_DO.get("main")._entry;
  turnFetchFailOnce = true;
  const count0 = turnFetchCount;
  const fallback = await mainEntry.inst.getCachedIceServers();
  assert.equal(fallback[0].urls[0], "stun:stun.cloudflare.com:3478");
  assert.equal(turnFetchCount, count0 + 1);
  // Negative cache avoids immediate retry storm
  const cachedFallback = await mainEntry.inst.getCachedIceServers();
  assert.equal(cachedFallback[0].urls[0], "stun:stun.cloudflare.com:3478");
  assert.equal(turnFetchCount, count0 + 1);
  // Rotating TURN_KEY_API_TOKEN invalidates cache immediately
  nEnv.TURN_KEY_API_TOKEN = "ta2";
  const fresh = await mainEntry.inst.getCachedIceServers();
  assert.equal(fresh[0].username, "u-tk1");
  assert.equal(turnFetchCount, count0 + 2);
}

// 14. Binary frames are dropped on main room; webSocketError closes with 1011 and updates presence
{
  const bEnv = makeEnv();
  const rPhone = await worker.fetch(new Request("https://w.example/ws/bridge/phone", {
    headers: { Upgrade: "websocket", Authorization: `Bearer ${phoneTok}` },
  }), bEnv);
  const rClient = await worker.fetch(new Request("https://w.example/ws/bridge/web", {
    headers: { Upgrade: "websocket", "X-Web-Token": clientTok },
  }), bEnv);
  const phoneWs = rPhone.webSocket.peer;
  const clientWs = rClient.webSocket.peer;
  const mainDo = bEnv.RELAY_DO.get("main")._entry.inst;
  const before = clientWs.sent.length;
  await mainDo.webSocketMessage(phoneWs, new Uint8Array([1, 2, 3, 4]));
  assert.equal(clientWs.sent.length, before);
  await mainDo.webSocketError(phoneWs);
  assert.equal(phoneWs.closed?.code, 1011);
  assert.equal(JSON.parse(clientWs.sent[clientWs.sent.length - 1]).payload.online, false);
}

// 15. Concurrent phone upgrade supersedes slow stale upgrade with 409
{
  const sEnv = makeEnv();
  turnFetchDelayMs = 40;
  const slowP = worker.fetch(new Request("https://w.example/ws/bridge/phone", {
    headers: { Upgrade: "websocket", Authorization: `Bearer ${phoneTok}` },
  }), sEnv);
  const fastP = worker.fetch(new Request("https://w.example/ws/bridge/phone?rotate=1", {
    headers: { Upgrade: "websocket", Authorization: `Bearer ${phoneTok}` },
  }), sEnv);
  const [slowRes, fastRes] = await Promise.all([slowP, fastP]);
  assert.equal(fastRes.status, 101);
  assert.equal(slowRes.status, 409);
  assert.equal(fastRes.webSocket.peer.closed, null);
}

// 16. Zero-PC /ice works with auto-generated client_token
{
  const zPhoneTok = "zero-pc-ice-secret";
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
  const rPhone = await worker.fetch(new Request("https://w.example/ws/bridge/phone", {
    headers: { Upgrade: "websocket", Authorization: `Bearer ${zPhoneTok}` },
  }), zEnv);
  const autoTok = JSON.parse(rPhone.webSocket.peer.sent[0]).payload.client_token;
  const iceResp = await worker.fetch(new Request("https://w.example/ice", {
    headers: { "X-Web-Token": autoTok },
  }), zEnv);
  assert.equal(iceResp.status, 200);
  assert.equal(iceResp.headers.get("cache-control"), "no-store");
}

// 17. Authenticated HTTP GET /status verifies token, DO access, and real phone_online state
{
  const stEnv = makeEnv();
  const unauth = await worker.fetch(new Request("https://w.example/status"), stEnv);
  assert.equal(unauth.status, 401);

  const badTok = await worker.fetch(new Request("https://w.example/status", {
    headers: { "X-Web-Token": "wrong-token" },
  }), stEnv);
  assert.equal(badTok.status, 401);

  const offlineRes = await worker.fetch(new Request("https://w.example/status", {
    headers: { "X-Web-Token": clientTok },
  }), stEnv);
  assert.equal(offlineRes.status, 200);
  assert.equal(offlineRes.headers.get("cache-control"), "no-store");
  assert.deepEqual(await offlineRes.json(), {
    ok: true,
    mode: "cf-e2e-relay",
    auth: true,
    phone_online: false,
  });

  const rPhone = await worker.fetch(new Request("https://w.example/ws/bridge/phone", {
    headers: { Upgrade: "websocket", Authorization: `Bearer ${phoneTok}` },
  }), stEnv);
  assert.equal(rPhone.status, 101);

  const onlineRes = await worker.fetch(new Request("https://w.example/status", {
    headers: { Authorization: `Bearer ${clientTok}` },
  }), stEnv);
  assert.equal(onlineRes.status, 200);
  assert.deepEqual(await onlineRes.json(), {
    ok: true,
    mode: "cf-e2e-relay",
    auth: true,
    phone_online: true,
  });

  // Zero-PC /status works with auto-generated DO client_token and rejects wrong tokens
  const zPhoneTok = "zero-pc-status-secret";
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
  const zrPhone = await worker.fetch(new Request("https://w.example/ws/bridge/phone", {
    headers: { Upgrade: "websocket", Authorization: `Bearer ${zPhoneTok}` },
  }), zEnv);
  const autoTok = JSON.parse(zrPhone.webSocket.peer.sent[0]).payload.client_token;
  const zBad = await worker.fetch(new Request("https://w.example/status", {
    headers: { "X-Web-Token": "wrong" },
  }), zEnv);
  assert.equal(zBad.status, 401);
  const zOk = await worker.fetch(new Request("https://w.example/status", {
    headers: { "X-Web-Token": autoTok },
  }), zEnv);
  assert.equal(zOk.status, 200);
  assert.equal((await zOk.json()).phone_online, true);
}

// 18. Non-rotate reconnect with same cid closes old socket cleanly (no zombie or double presence count) and supersedes concurrent stale cid upgrade
{
  const rcEnv = makeEnv();
  const rPhone = await worker.fetch(new Request("https://w.example/ws/bridge/phone", {
    headers: { Upgrade: "websocket", Authorization: `Bearer ${phoneTok}` },
  }), rcEnv);
  const phoneWs = rPhone.webSocket.peer;
  const mainEntry = rcEnv.RELAY_DO.get("main")._entry;

  const cA1 = await worker.fetch(new Request("https://w.example/ws/bridge/web?cid=devA", {
    headers: { Upgrade: "websocket", "X-Web-Token": clientTok },
  }), rcEnv);
  const cB = await worker.fetch(new Request("https://w.example/ws/bridge/web?cid=devB", {
    headers: { Upgrade: "websocket", "X-Web-Token": clientTok },
  }), rcEnv);
  assert.equal(cA1.status, 101);
  assert.equal(cB.status, 101);
  assert.equal(mainEntry.inst.openSockets("client").length, 2);

  // Non-rotate reconnect with same cid=devA replaces cA1, leaves cB open, and reports count=2 (not 3)
  const cA2 = await worker.fetch(new Request("https://w.example/ws/bridge/web?cid=devA", {
    headers: { Upgrade: "websocket", "X-Web-Token": clientTok },
  }), rcEnv);
  assert.equal(cA2.status, 101);
  assert.equal(cA1.webSocket.peer.closed?.code, 4000);
  assert.equal(cB.webSocket.peer.closed, null);
  assert.equal(mainEntry.inst.openSockets("client").length, 2);
  assert.equal(mainEntry.inst.openSockets("cid:devA").length, 1);
  assert.deepEqual(JSON.parse(phoneWs.sent[phoneWs.sent.length - 1]), {
    type: "relay.presence",
    payload: { online: true, count: 2 },
  });

  // Closing the replaced zombie socket afterwards still keeps count=2
  await mainEntry.inst.webSocketClose(cA1.webSocket.peer, 4000, "replaced");
  assert.deepEqual(JSON.parse(phoneWs.sent[phoneWs.sent.length - 1]), {
    type: "relay.presence",
    payload: { online: true, count: 2 },
  });

  // Concurrent upgrade for same cid supersedes the slower handshake with 409
  await mainEntry.ctx.storage.delete("ice_cache");
  turnFetchDelayMs = 40;
  const slowC = worker.fetch(new Request("https://w.example/ws/bridge/web?cid=devA", {
    headers: { Upgrade: "websocket", "X-Web-Token": clientTok },
  }), rcEnv);
  const fastC = worker.fetch(new Request("https://w.example/ws/bridge/web?rotate=1&cid=devA", {
    headers: { Upgrade: "websocket", "X-Web-Token": clientTok },
  }), rcEnv);
  const [slowRes, fastRes] = await Promise.all([slowC, fastC]);
  assert.equal(fastRes.status, 101);
  assert.equal(slowRes.status, 409);
  assert.equal(fastRes.webSocket.peer.closed, null);
  assert.equal(mainEntry.inst.openSockets("cid:devA").length, 1);
  // Per-cid sequence entries must be cleaned up once upgrades complete so memory never grows unbounded.
  assert.equal(mainEntry.inst.clientUpgradeSeq.size, 0);
}

console.log("ALL CF-RELAY SMOKE TESTS PASSED!");
