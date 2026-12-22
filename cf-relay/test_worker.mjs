import assert from "node:assert/strict";
import { createHash } from "node:crypto";
import fs from "node:fs";
import path from "node:path";
import vm from "node:vm";

// Minimal mock for cloudflare:workers + WebSocketPair so index.js runs under plain Node.
class MockSocket {
  constructor() {
    this.sent = [];
    this.closed = null;
    this.peer = null;
  }
  send(data) { this.sent.push(data); }
  close(code, reason) { this.closed = { code, reason }; }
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
      .filter(([, tags]) => tags.includes(tag))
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
const srcPath = path.resolve("cf-relay/src/index.js");
const raw = fs.readFileSync(srcPath, "utf8")
  .replace('import { DurableObject } from "cloudflare:workers";', "class DurableObject { constructor(ctx, env) { this.ctx = ctx; this.env = env; } }")
  .replace(/export\s+async\s+function/g, "async function")
  .replace(/export\s+class/g, "class")
  .replace("export default", "globalThis.__worker =");

const context = {
  crypto: globalThis.crypto,
  TextEncoder,
  URL,
  Headers,
  Request,
  Response: MockResponse,
  WebSocketPair: MockWebSocketPair,
  fetch: async () => ({ ok: true, json: async () => ({ iceServers: [{ urls: ["turn:turn.cloudflare.com:3478"], username: "u", credential: "c" }] }) }),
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
  return {
    PHONE_TOKEN_SHA256: phoneHash,
    CLIENT_TOKEN: clientTok,
    TURN_KEY_ID: "tk1",
    TURN_KEY_API_TOKEN: "ta1",
    RELAY_DO: {
      idFromName: (name) => name,
      get: (name) => {
        if (!dos.has(name)) {
          const ctx = new MockCtx();
          dos.set(name, { ctx, inst: new ToneRelayDO(ctx, env) });
        }
        const entry = dos.get(name);
        return { fetch: (req) => entry.inst.fetch(req), _entry: entry };
      },
    },
  };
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
  assert.equal(phoneWelcome.payload.ice_servers[0].username, "u");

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

console.log("ALL CF-RELAY SMOKE TESTS PASSED!");
