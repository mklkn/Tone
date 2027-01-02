import { DurableObject } from "cloudflare:workers";

const MAX_MAIN_MSG_BYTES = 262_144;
const MAX_PAIR_MSG_BYTES = 16_384;
const PAIR_TTL_MS = 5 * 60_000;
const ICE_CACHE_MS = 6 * 3600_000;
const ICE_ERROR_CACHE_MS = 60_000;
const TURN_TTL_SEC = 86_400;
const DEFAULT_STUN = [{ urls: ["stun:stun.cloudflare.com:3478"] }];
const ROOM_HEX_RE = /^[0-9a-f]{32}$/;
const CLIENT_ID_RE = /^[A-Za-z0-9_-]{1,32}$/;
const encoder = new TextEncoder();

function hexFromBytes(buf) {
  const bytes = new Uint8Array(buf);
  let out = "";
  for (let i = 0; i < bytes.length; i++) {
    out += bytes[i].toString(16).padStart(2, "0");
  }
  return out;
}

function generateSecretHex(numBytes = 32) {
  const bytes = new Uint8Array(numBytes);
  crypto.getRandomValues(bytes);
  return hexFromBytes(bytes);
}

async function sha256Hex(text) {
  return hexFromBytes(await crypto.subtle.digest("SHA-256", encoder.encode(text)));
}

function timingSafeEqualStr(a, b) {
  const ab = encoder.encode(String(a || ""));
  const bb = encoder.encode(String(b || ""));
  if (ab.length === 0 || ab.length !== bb.length) return false;
  let diff = 0;
  for (let i = 0; i < ab.length; i++) diff |= ab[i] ^ bb[i];
  return diff === 0;
}

function extractBearer(request) {
  const auth = request.headers.get("authorization") || "";
  return auth.startsWith("Bearer ") ? auth.slice(7).trim() : "";
}

function extractClientToken(request) {
  return (request.headers.get("x-web-token") || "").trim() || extractBearer(request);
}

/** Supports either PHONE_TOKEN (zero-PC browser setup) or PHONE_TOKEN_SHA256 (CLI setup). */
async function isPhoneAuthorized(request, env) {
  const token = extractBearer(request);
  if (!token) return false;
  const expectedHash = (env.PHONE_TOKEN_SHA256 || "").trim().toLowerCase();
  if (expectedHash) {
    return timingSafeEqualStr(await sha256Hex(token), expectedHash);
  }
  const rawPhoneToken = (env.PHONE_TOKEN || "").trim();
  if (!rawPhoneToken) return false;
  return timingSafeEqualStr(await sha256Hex(token), await sha256Hex(rawPhoneToken));
}

function jsonResp(obj, status = 200, extraHeaders = null) {
  const headers = { "content-type": "application/json; charset=utf-8" };
  if (extraHeaders) Object.assign(headers, extraHeaders);
  return new Response(JSON.stringify(obj), { status, headers });
}

function ctrlMsg(type, payload) {
  return JSON.stringify({ type, payload });
}

function safeSend(ws, data) {
  try {
    ws.send(data);
    return true;
  } catch {
    return false;
  }
}

export async function generateIceServers(env, fetchImpl = fetch) {
  const keyId = (env.TURN_KEY_ID || "").trim();
  const apiToken = (env.TURN_KEY_API_TOKEN || "").trim();
  if (!keyId || !apiToken) return DEFAULT_STUN;
  try {
    const resp = await fetchImpl(
      `https://rtc.live.cloudflare.com/v1/turn/keys/${encodeURIComponent(keyId)}/credentials/generate-ice-servers`,
      {
        method: "POST",
        headers: {
          Authorization: `Bearer ${apiToken}`,
          "Content-Type": "application/json",
        },
        body: JSON.stringify({ ttl: TURN_TTL_SEC }),
        signal: typeof AbortSignal !== "undefined" && typeof AbortSignal.timeout === "function" ? AbortSignal.timeout(4000) : undefined,
      }
    );
    if (!resp.ok) {
      console.warn("TURN API HTTP", resp.status);
      return DEFAULT_STUN;
    }
    const data = await resp.json();
    if (Array.isArray(data?.iceServers) && data.iceServers.length > 0) {
      return data.iceServers;
    }
    return DEFAULT_STUN;
  } catch {
    return DEFAULT_STUN;
  }
}

export class ToneRelayDO extends DurableObject {
  constructor(ctx, env) {
    super(ctx, env);
  }

  openSockets(tag) {
    return this.ctx.getWebSockets(tag).filter((s) => s.readyState === undefined || s.readyState === 1);
  }

  /** Uses env.CLIENT_TOKEN if configured; otherwise auto-generates and persists a 256-bit token in SQLite DO storage. */
  async getOrCreateClientToken() {
    const envTok = (this.env.CLIENT_TOKEN || "").trim();
    if (envTok) return envTok;
    const saved = await this.ctx.storage.get("client_token");
    if (typeof saved === "string" && saved.length >= 32) return saved;
    const generated = generateSecretHex(32);
    await this.ctx.storage.put("client_token", generated);
    return generated;
  }

  async getCachedIceServers() {
    const now = Date.now();
    const keyId = (this.env.TURN_KEY_ID || "").trim();
    const apiToken = (this.env.TURN_KEY_API_TOKEN || "").trim();
    const tokenHash = apiToken ? (await sha256Hex(apiToken)).slice(0, 16) : "";
    const cached = await this.ctx.storage.get("ice_cache");
    if (
      cached &&
      cached.keyId === keyId &&
      cached.tokenHash === tokenHash &&
      cached.expMs > now &&
      Array.isArray(cached.iceServers) &&
      cached.iceServers.length > 0
    ) {
      return cached.iceServers;
    }
    const iceServers = await generateIceServers(this.env);
    const hasTurn = iceServers.some((s) =>
      (Array.isArray(s?.urls) ? s.urls : [s?.urls]).some((u) => typeof u === "string" && (u.startsWith("turn:") || u.startsWith("turns:")))
    );
    if (hasTurn) {
      await this.ctx.storage.put("ice_cache", { keyId, tokenHash, iceServers, expMs: now + ICE_CACHE_MS });
    } else if (keyId && apiToken) {
      // Short negative cache so transient TURN API failures don't hammer Cloudflare on every call.
      await this.ctx.storage.put("ice_cache", { keyId, tokenHash, iceServers, expMs: now + ICE_ERROR_CACHE_MS });
    } else if (cached && typeof this.ctx.storage.delete === "function") {
      await this.ctx.storage.delete("ice_cache");
    }
    return iceServers;
  }

  async fetch(request) {
    const mode = request.headers.get("x-tone-mode") || "main";
    const role = request.headers.get("x-tone-role") || "";
    if (mode === "ice") return this.handleIceRequest(role, request);
    if (mode === "status") return this.handleStatusRequest(role, request);
    if ((request.headers.get("upgrade") || "").toLowerCase() !== "websocket") {
      return jsonResp({ ok: false, error: "websocket_required" }, 426);
    }
    const room = request.headers.get("x-tone-room") || "";
    if (mode === "pair") return this.handlePairUpgrade(role, room);
    return this.handleMainUpgrade(role, request);
  }

  async handleStatusRequest(role, request) {
    const noStore = { "cache-control": "no-store" };
    if (role !== "phone" && role !== "client") return jsonResp({ ok: false, error: "bad_role" }, 400, noStore);
    if (role === "client") {
      const provided = extractClientToken(request);
      const expectedEnv = (this.env.CLIENT_TOKEN || "").trim();
      const expected = expectedEnv || (await this.ctx.storage.get("client_token")) || "";
      if (!provided || !expected || !timingSafeEqualStr(await sha256Hex(provided), await sha256Hex(expected))) {
        return jsonResp({ ok: false, error: "unauthorized" }, 401, noStore);
      }
    }
    return jsonResp({
      ok: true,
      mode: "cf-e2e-relay",
      auth: true,
      phone_online: this.openSockets("phone").length > 0,
    }, 200, noStore);
  }

  async handleIceRequest(role, request) {
    const noStore = { "cache-control": "no-store" };
    if (role !== "phone" && role !== "client") return jsonResp({ ok: false, error: "bad_role" }, 400, noStore);
    if (role === "client") {
      const provided = extractClientToken(request);
      const expectedEnv = (this.env.CLIENT_TOKEN || "").trim();
      const expected = expectedEnv || (await this.ctx.storage.get("client_token")) || "";
      if (!provided || !expected || !timingSafeEqualStr(await sha256Hex(provided), await sha256Hex(expected))) {
        return jsonResp({ ok: false, error: "unauthorized" }, 401, noStore);
      }
    }
    const iceServers = await this.getCachedIceServers();
    return jsonResp({ ok: true, ice_servers: iceServers }, 200, noStore);
  }

  async handleMainUpgrade(role, request) {
    if (role !== "phone" && role !== "client") return jsonResp({ ok: false, error: "bad_role" }, 400);

    if (role === "client") {
      const provided = extractClientToken(request);
      const expectedEnv = (this.env.CLIENT_TOKEN || "").trim();
      const expected = expectedEnv || (await this.ctx.storage.get("client_token")) || "";
      if (!provided || !expected || !timingSafeEqualStr(await sha256Hex(provided), await sha256Hex(expected))) {
        return jsonResp({ ok: false, error: "unauthorized" }, 401);
      }
    }

    const url = new URL(request.url);
    const isRotate = url.searchParams.get("rotate") === "1";
    let seq = 0;
    let cid = "";
    let cidTag = "";
    if (role === "phone") {
      seq = (this.phoneUpgradeSeq || 0) + 1;
      this.phoneUpgradeSeq = seq;
    } else {
      const rawCid = (url.searchParams.get("cid") || request.headers.get("x-client-id") || "").trim();
      cid = CLIENT_ID_RE.test(rawCid) ? rawCid : "";
      cidTag = cid ? `cid:${cid}` : "";
      if (cid) {
        if (!this.clientUpgradeSeq) this.clientUpgradeSeq = new Map();
        seq = (this.clientUpgradeSeqCounter || 0) + 1;
        this.clientUpgradeSeqCounter = seq;
        this.clientUpgradeSeq.set(cid, seq);
      }
    }

    let iceServers = null;
    try {
      iceServers = isRotate ? null : await this.getCachedIceServers();

      if (role === "phone") {
        if (seq !== this.phoneUpgradeSeq) {
          return new Response("Superseded", { status: 409 });
        }
        const clientToken = isRotate ? null : await this.getOrCreateClientToken();
        if (seq !== this.phoneUpgradeSeq) {
          return new Response("Superseded", { status: 409 });
        }
        const pair = new WebSocketPair();
        const [client, server] = Object.values(pair);
        const hadPhones = this.openSockets("phone").length > 0;
        this.ctx.acceptWebSocket(server, ["phone"]);
        for (const old of this.ctx.getWebSockets("phone")) {
          if (old !== server) {
            try { old.close(4000, "replaced"); } catch {}
          }
        }
        const clients = this.openSockets("client");
        const clientCount = clients.length;
        const welcomePayload = {
          phone_online: true,
          pc_online: clientCount > 0,
          client_count: clientCount,
        };
        if (clientToken) welcomePayload.client_token = clientToken;
        if (iceServers) welcomePayload.ice_servers = iceServers;
        safeSend(server, ctrlMsg("relay.welcome", welcomePayload));
        if (!isRotate || !hadPhones) {
          for (const c of clients) {
            safeSend(c, ctrlMsg("relay.presence", { online: true }));
          }
        }
        return new Response(null, { status: 101, webSocket: client });
      }

      if (cid && this.clientUpgradeSeq?.get(cid) !== seq) {
        return new Response("Superseded", { status: 409 });
      }
      const tags = cidTag ? ["client", cidTag] : ["client"];

      const pair = new WebSocketPair();
      const [client, server] = Object.values(pair);
      const hadSameScope = cidTag ? this.openSockets(cidTag).length > 0 : this.openSockets("client").length > 0;
      this.ctx.acceptWebSocket(server, tags);
      if (cidTag || isRotate) {
        const toReplace = cidTag ? this.ctx.getWebSockets(cidTag) : this.ctx.getWebSockets("client");
        for (const old of toReplace) {
          if (old !== server) {
            try { old.close(4000, "replaced"); } catch {}
          }
        }
      }
      const phones = this.openSockets("phone");
      const allClients = this.openSockets("client");
      const welcomePayload = {
        phone_online: phones.length > 0,
      };
      if (iceServers) welcomePayload.ice_servers = iceServers;
      safeSend(server, ctrlMsg("relay.welcome", welcomePayload));
      if (!isRotate || !hadSameScope) {
        for (const p of phones) {
          safeSend(p, ctrlMsg("relay.presence", { online: true, count: allClients.length }));
        }
      }
      return new Response(null, { status: 101, webSocket: client });
    } finally {
      if (cid && this.clientUpgradeSeq?.get(cid) === seq) {
        this.clientUpgradeSeq.delete(cid);
      }
    }
  }

  async handlePairUpgrade(role, room) {
    const now = Date.now();
    if (role === "server") {
      if (!ROOM_HEX_RE.test(room)) return jsonResp({ ok: false, error: "bad_pair_request" }, 400);
      const pair = new WebSocketPair();
      const [client, server] = Object.values(pair);
      this.ctx.acceptWebSocket(server, ["pair-server"]);
      for (const old of this.ctx.getWebSockets("pair-client")) {
        try { old.close(4000, "replaced"); } catch {}
      }
      for (const old of this.ctx.getWebSockets("pair-server")) {
        if (old !== server) {
          try { old.close(4000, "replaced"); } catch {}
        }
      }
      const exp = now + PAIR_TTL_MS;
      await this.ctx.storage.put({ room, expiresAt: exp, used: false });
      if (typeof this.ctx.storage.setAlarm === "function") {
        await this.ctx.storage.setAlarm(exp);
      }
      return new Response(null, { status: 101, webSocket: client });
    }

    if (role === "client") {
      if (!room || this.openSockets("pair-server").length === 0 || this.openSockets("pair-client").length > 0) {
        return jsonResp({ ok: false, error: "pair_unavailable" }, 410);
      }
      const state = await this.ctx.storage.get(["room", "expiresAt", "used"]);
      const savedRoom = state.get("room") || "";
      const expiresAt = state.get("expiresAt") || 0;
      const used = state.get("used") || false;
      if (
        savedRoom !== room ||
        used ||
        expiresAt <= now ||
        this.openSockets("pair-server").length === 0 ||
        this.openSockets("pair-client").length > 0
      ) {
        return jsonResp({ ok: false, error: "pair_unavailable" }, 410);
      }
      await this.ctx.storage.put("used", true);
      const pair = new WebSocketPair();
      const [client, server] = Object.values(pair);
      this.ctx.acceptWebSocket(server, ["pair-client"]);
      return new Response(null, { status: 101, webSocket: client });
    }

    return jsonResp({ ok: false, error: "bad_role" }, 400);
  }

  async webSocketMessage(ws, message) {
    const tags = this.ctx.getTags(ws);
    const isPair = tags.includes("pair-server") || tags.includes("pair-client");
    if (!isPair && typeof message !== "string") return;
    const limit = isPair ? MAX_PAIR_MSG_BYTES : MAX_MAIN_MSG_BYTES;
    if (typeof message === "string") {
      if (message.length > limit || encoder.encode(message).length > limit) return;
    } else if (message.byteLength > limit) {
      return;
    }

    if (isPair) {
      const targetTag = tags.includes("pair-server") ? "pair-client" : "pair-server";
      for (const target of this.openSockets(targetTag)) {
        safeSend(target, message);
      }
      return;
    }

    if (message.length < 256 && message.includes("relay.ice_request")) {
      try {
        const obj = JSON.parse(message);
        if (obj?.type === "relay.ice_request") {
          const iceServers = await this.getCachedIceServers();
          safeSend(ws, ctrlMsg("relay.ice", { ice_servers: iceServers }));
          return;
        }
      } catch {}
    }

    // Drop any other JSON frame so peers cannot spoof relay.* control messages (E2E frames are opaque Base64).
    if (message.trimStart().startsWith("{")) {
      return;
    }

    // Blind forward: E2E ciphertext is never inspected, logged, or stored.
    const targetTag = tags.includes("phone") ? "client" : "phone";
    for (const target of this.openSockets(targetTag)) {
      safeSend(target, message);
    }
  }

  async webSocketClose(ws, code, reason) {
    const c = (code === 1000 || (code >= 3000 && code <= 4999)) ? code : 1000;
    try { ws.close(c, reason || ""); } catch {}
    await this.handleSocketGone(ws);
  }

  async webSocketError(ws) {
    try { ws.close(1011, "error"); } catch {}
    await this.handleSocketGone(ws);
  }

  async handleSocketGone(ws) {
    const tags = this.ctx.getTags(ws);
    if (tags.includes("pair-server")) {
      const remainingServers = this.openSockets("pair-server").filter((s) => s !== ws);
      if (remainingServers.length === 0) {
        for (const c of this.openSockets("pair-client")) {
          try { c.close(1000, "pair_closed"); } catch {}
        }
        await this.ctx.storage.deleteAll();
        await this.ctx.storage.deleteAlarm?.();
      }
      return;
    }
    if (tags.includes("phone")) {
      const remainingPhones = this.openSockets("phone").filter((s) => s !== ws);
      if (remainingPhones.length === 0) {
        for (const c of this.openSockets("client")) {
          safeSend(c, ctrlMsg("relay.presence", { online: false }));
        }
      }
    } else if (tags.includes("client")) {
      const remainingClients = this.openSockets("client").filter((s) => s !== ws);
      for (const p of this.openSockets("phone")) {
        safeSend(p, ctrlMsg("relay.presence", { online: remainingClients.length > 0, count: remainingClients.length }));
      }
    }
  }

  async alarm() {
    const expiresAt = await this.ctx.storage.get("expiresAt");
    if (expiresAt && expiresAt > Date.now()) {
      if (typeof this.ctx.storage.setAlarm === "function") {
        await this.ctx.storage.setAlarm(expiresAt);
      }
      return;
    }
    for (const s of [...this.ctx.getWebSockets("pair-server"), ...this.ctx.getWebSockets("pair-client")]) {
      try { s.close(1000, "expired"); } catch {}
    }
    await this.ctx.storage.deleteAll();
  }
}

export default {
  async fetch(request, env) {
    const url = new URL(request.url);
    if (url.pathname === "/healthz") {
      return jsonResp({ ok: true, mode: "cf-e2e-relay" });
    }
    if (url.pathname === "/status") {
      if (await isPhoneAuthorized(request, env)) {
        const stub = env.RELAY_DO.get(env.RELAY_DO.idFromName("main"));
        const h = new Headers(request.headers);
        h.set("x-tone-mode", "status");
        h.set("x-tone-role", "phone");
        return stub.fetch(new Request(request.url, { headers: h }));
      }
      const provided = extractClientToken(request);
      if (!provided) return jsonResp({ ok: false, error: "unauthorized" }, 401, { "cache-control": "no-store" });
      const expectedEnv = (env.CLIENT_TOKEN || "").trim();
      if (expectedEnv && !timingSafeEqualStr(await sha256Hex(provided), await sha256Hex(expectedEnv))) {
        return jsonResp({ ok: false, error: "unauthorized" }, 401, { "cache-control": "no-store" });
      }
      const stub = env.RELAY_DO.get(env.RELAY_DO.idFromName("main"));
      const h = new Headers(request.headers);
      h.set("x-tone-mode", "status");
      h.set("x-tone-role", "client");
      return stub.fetch(new Request(request.url, { headers: h }));
    }
    if (url.pathname === "/ice") {
      if (await isPhoneAuthorized(request, env)) {
        const stub = env.RELAY_DO.get(env.RELAY_DO.idFromName("main"));
        const h = new Headers(request.headers);
        h.set("x-tone-mode", "ice");
        h.set("x-tone-role", "phone");
        return stub.fetch(new Request(request.url, { headers: h }));
      }
      const provided = extractClientToken(request);
      if (!provided) return jsonResp({ ok: false, error: "unauthorized" }, 401, { "cache-control": "no-store" });
      const expectedEnv = (env.CLIENT_TOKEN || "").trim();
      if (expectedEnv && !timingSafeEqualStr(await sha256Hex(provided), await sha256Hex(expectedEnv))) {
        return jsonResp({ ok: false, error: "unauthorized" }, 401, { "cache-control": "no-store" });
      }
      const stub = env.RELAY_DO.get(env.RELAY_DO.idFromName("main"));
      const h = new Headers(request.headers);
      h.set("x-tone-mode", "ice");
      h.set("x-tone-role", "client");
      return stub.fetch(new Request(request.url, { headers: h }));
    }
    if ((request.headers.get("upgrade") || "").toLowerCase() !== "websocket") {
      return jsonResp({ ok: false, error: "not_found" }, 404);
    }

    if (url.pathname === "/ws/bridge/phone") {
      if (!(await isPhoneAuthorized(request, env))) return jsonResp({ ok: false, error: "unauthorized" }, 401);
      const stub = env.RELAY_DO.get(env.RELAY_DO.idFromName("main"));
      const h = new Headers(request.headers);
      h.set("x-tone-mode", "main");
      h.set("x-tone-role", "phone");
      return stub.fetch(new Request(request.url, { headers: h }));
    }

    if (url.pathname === "/ws/bridge/web") {
      const provided = extractClientToken(request);
      if (!provided) {
        return jsonResp({ ok: false, error: "unauthorized" }, 401);
      }
      const expectedEnv = (env.CLIENT_TOKEN || "").trim();
      if (expectedEnv) {
        if (!timingSafeEqualStr(await sha256Hex(provided), await sha256Hex(expectedEnv))) {
          return jsonResp({ ok: false, error: "unauthorized" }, 401);
        }
      }
      const stub = env.RELAY_DO.get(env.RELAY_DO.idFromName("main"));
      const h = new Headers(request.headers);
      h.set("x-tone-mode", "main");
      h.set("x-tone-role", "client");
      return stub.fetch(new Request(request.url, { headers: h }));
    }

    if (url.pathname === "/ws/pair") {
      const room = (url.searchParams.get("room") || "").trim().toLowerCase();
      const role = (url.searchParams.get("role") || "").trim().toLowerCase();
      if (!ROOM_HEX_RE.test(room) || (role !== "server" && role !== "client")) {
        return jsonResp({ ok: false, error: "bad_pair_request" }, 400);
      }
      if (role === "server" && !(await isPhoneAuthorized(request, env))) {
        return jsonResp({ ok: false, error: "unauthorized" }, 401);
      }
      const stub = env.RELAY_DO.get(env.RELAY_DO.idFromName("pair"));
      const h = new Headers(request.headers);
      h.set("x-tone-mode", "pair");
      h.set("x-tone-role", role);
      h.set("x-tone-room", room);
      return stub.fetch(new Request(request.url, { headers: h }));
    }

    return jsonResp({ ok: false, error: "not_found" }, 404);
  },
};
