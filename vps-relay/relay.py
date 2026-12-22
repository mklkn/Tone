"""Headless stateless E2E WebSocket relay for Tone Server <-> VPS <-> Tone Client.

No web UI, no database, no SMS/OTP/SDP/plaintext written to disk or logged.
All application frames are opaque E2E ciphertext forwarded verbatim.
"""

from __future__ import annotations

import asyncio
import base64
import hashlib
import hmac
import json
import logging
import os
import re
import sys
import time
import uuid
from contextlib import asynccontextmanager
from dataclasses import dataclass
from typing import Any

from fastapi import FastAPI, WebSocket, WebSocketDisconnect

logging.basicConfig(level=logging.INFO, format="%(asctime)s %(levelname)s %(message)s")
logger = logging.getLogger("tone-relay")

PHONE_TOKEN_PLAIN = os.getenv("BRIDGE_PHONE_TOKEN", "dev-phone-token")
PHONE_TOKEN_SHA256 = os.getenv(
    "BRIDGE_PHONE_TOKEN_SHA256",
    hashlib.sha256(PHONE_TOKEN_PLAIN.encode()).hexdigest(),
).strip().lower()
WEB_TOKEN = os.getenv("BRIDGE_WEB_TOKEN", "dev-web-token")
COTURN_URLS = [
    u.strip()
    for u in os.getenv("BRIDGE_COTURN_URLS", "stun:stun.l.google.com:19302").split(",")
    if u.strip()
]
COTURN_SECRET = os.getenv("BRIDGE_COTURN_STATIC_AUTH_SECRET", "")
COTURN_TTL = int(os.getenv("BRIDGE_COTURN_TTL_SECONDS", "3600"))
PHONE_HEARTBEAT_TIMEOUT_S = int(os.getenv("BRIDGE_HEARTBEAT_TIMEOUT_S", "50"))
MAX_WS_MSG_BYTES = 262_144
MAX_PAIR_MSG_BYTES = 16_384
PAIR_TTL_S = 300
ROOM_HEX_RE = re.compile(r"^[0-9a-f]{32}$")
SHA256_HEX_RE = re.compile(r"^[0-9a-f]{64}$")


def ctrl_msg(msg_type: str, payload: dict[str, Any]) -> str:
    return json.dumps({"type": msg_type, "payload": payload}, ensure_ascii=False)


def generate_ice_servers(role: str) -> list[dict[str, Any]]:
    if not COTURN_SECRET:
        return [{"urls": COTURN_URLS}]
    exp = int(time.time()) + COTURN_TTL
    username = f"{exp}:{role}"
    digest = hmac.new(COTURN_SECRET.encode(), username.encode(), hashlib.sha1).digest()
    credential = base64.b64encode(digest).decode()
    stun_urls = [u for u in COTURN_URLS if u.startswith("stun:")]
    turn_urls = [u for u in COTURN_URLS if not u.startswith("stun:")]
    servers: list[dict[str, Any]] = []
    if stun_urls:
        servers.append({"urls": stun_urls})
    if turn_urls:
        servers.append({"urls": turn_urls, "username": username, "credential": credential})
    return servers


def _extract_bearer(header_value: str) -> str:
    return header_value[7:].strip() if header_value.startswith("Bearer ") else ""


def _is_phone_authorized(ws: WebSocket) -> bool:
    token = _extract_bearer(ws.headers.get("authorization", ""))
    if not token:
        return False
    digest = hashlib.sha256(token.encode()).hexdigest()
    return hmac.compare_digest(digest, PHONE_TOKEN_SHA256)


@dataclass
class PairSession:
    room: str
    expires_at: float
    server_ws: WebSocket
    client_ws: WebSocket | None = None
    used: bool = False


class RelayHub:
    def __init__(self) -> None:
        self.phone_ws: WebSocket | None = None
        self.phone_last_seen: float = 0.0
        self.clients: dict[str, WebSocket] = {}
        self.pair_session: PairSession | None = None

    async def send_phone_raw(self, raw: str) -> bool:
        ws = self.phone_ws
        if ws is None:
            return False
        try:
            await ws.send_text(raw)
            return True
        except Exception:
            return False

    async def broadcast_clients_raw(self, raw: str) -> None:
        dead: list[str] = []
        for cid, ws in list(self.clients.items()):
            try:
                await ws.send_text(raw)
            except Exception:
                dead.append(cid)
        for cid in dead:
            self.clients.pop(cid, None)

    async def notify_phone_presence(self) -> None:
        await self.send_phone_raw(
            ctrl_msg("relay.presence", {"online": bool(self.clients), "count": len(self.clients)})
        )

    async def notify_clients_presence(self, online: bool) -> None:
        await self.broadcast_clients_raw(ctrl_msg("relay.presence", {"online": online}))


hub = RelayHub()


async def heartbeat_watchdog() -> None:
    while True:
        await asyncio.sleep(10)
        timed_out = hub.phone_ws
        if timed_out is not None and (time.time() - hub.phone_last_seen) > PHONE_HEARTBEAT_TIMEOUT_S:
            logger.warning("phone heartbeat timed out")
            try:
                await timed_out.close(code=4408)
            except Exception:
                pass
            if hub.phone_ws is timed_out:
                hub.phone_ws = None
                await hub.notify_clients_presence(False)


def _configured_bind_host() -> str:
    for i, arg in enumerate(sys.argv):
        if arg == "--host" and i + 1 < len(sys.argv):
            return sys.argv[i + 1]
        if arg.startswith("--host="):
            return arg.split("=", 1)[1]
    return os.getenv("BRIDGE_HOST") or os.getenv("HOST", "127.0.0.1")


def enforce_non_loopback_secrets(bind_host: str | None = None) -> None:
    """Refuses default, placeholder, empty, or malformed tokens on ALL bind hosts
    (including 127.0.0.1 behind nginx) unless TONE_ALLOW_DEV_TOKENS=1 is set on loopback."""
    host = bind_host if bind_host is not None else _configured_bind_host()
    is_loopback = host in ("127.0.0.1", "localhost", "::1")
    allow_dev = os.getenv("TONE_ALLOW_DEV_TOKENS", "").strip().lower() in ("1", "true", "yes")
    phone_hash = PHONE_TOKEN_SHA256.strip().lower()
    web_tok = WEB_TOKEN.strip()
    empty_phone = not phone_hash or phone_hash == hashlib.sha256(b"").hexdigest()
    invalid_phone_hash = not bool(SHA256_HEX_RE.fullmatch(phone_hash))
    empty_web = not web_tok
    using_default_phone = phone_hash in (
        hashlib.sha256(b"dev-phone-token").hexdigest(),
        "replace_with_64_char_sha256_hex",
    )
    using_default_web = web_tok in ("dev-web-token", "replace_with_random_client_token")
    if (
        empty_phone or invalid_phone_hash or empty_web or using_default_phone or using_default_web
    ) and not (is_loopback and allow_dev):
        raise SystemExit(
            "Refusing startup with default, placeholder, empty, or non-SHA256-hex tokens. "
            "Set BRIDGE_PHONE_TOKEN_SHA256 (64-char hex) and BRIDGE_WEB_TOKEN "
            "(or TONE_ALLOW_DEV_TOKENS=1 on loopback for local tests)."
        )


@asynccontextmanager
async def lifespan(_app: FastAPI):
    enforce_non_loopback_secrets()
    task = asyncio.create_task(heartbeat_watchdog())
    try:
        yield
    finally:
        task.cancel()


app = FastAPI(
    title="Tone Relay (Headless E2E)",
    version="2.0.0",
    docs_url=None,
    redoc_url=None,
    openapi_url=None,
    lifespan=lifespan,
)


@app.get("/healthz")
def healthz() -> dict[str, Any]:
    return {"ok": True, "mode": "vps-e2e-relay"}


def _is_ice_request(raw: str) -> bool:
    if len(raw) >= 256 or "relay.ice_request" not in raw:
        return False
    try:
        obj = json.loads(raw)
    except ValueError:
        return False
    return isinstance(obj, dict) and obj.get("type") == "relay.ice_request"


@app.websocket("/ws/bridge/phone")
async def ws_phone(ws: WebSocket) -> None:
    if not _is_phone_authorized(ws):
        await ws.close(code=4401)
        return

    await ws.accept()
    prev_phone = hub.phone_ws
    hub.phone_ws = ws
    hub.phone_last_seen = time.time()
    if prev_phone is not None and prev_phone is not ws:
        try:
            await prev_phone.close(code=4000)
        except Exception:
            pass

    await ws.send_text(
        ctrl_msg(
            "relay.welcome",
            {
                "phone_online": True,
                "pc_online": bool(hub.clients),
                "client_count": len(hub.clients),
                "client_token": WEB_TOKEN,
                "ice_servers": generate_ice_servers("phone"),
            },
        )
    )
    await hub.notify_clients_presence(True)
    logger.info("phone connected")

    try:
        while True:
            raw = await ws.receive_text()
            if len(raw.encode("utf-8")) > MAX_WS_MSG_BYTES:
                continue
            hub.phone_last_seen = time.time()
            if _is_ice_request(raw):
                await ws.send_text(ctrl_msg("relay.ice", {"ice_servers": generate_ice_servers("phone")}))
                continue
            await hub.broadcast_clients_raw(raw)
    except (WebSocketDisconnect, KeyError):
        pass
    finally:
        if hub.phone_ws is ws:
            hub.phone_ws = None
            await hub.notify_clients_presence(False)
            logger.info("phone disconnected")


@app.websocket("/ws/bridge/web")
async def ws_client(ws: WebSocket) -> None:
    token = ws.headers.get("x-web-token", "").strip() or _extract_bearer(ws.headers.get("authorization", ""))
    if not token or not hmac.compare_digest(token.encode("utf-8"), WEB_TOKEN.encode("utf-8")):
        await ws.close(code=4401)
        return

    await ws.accept()
    cid = str(uuid.uuid4())
    hub.clients[cid] = ws
    await ws.send_text(
        ctrl_msg(
            "relay.welcome",
            {
                "phone_online": hub.phone_ws is not None,
                "ice_servers": generate_ice_servers("client"),
            },
        )
    )
    await hub.notify_phone_presence()
    logger.info("client connected count=%d", len(hub.clients))

    try:
        while True:
            raw = await ws.receive_text()
            if len(raw.encode("utf-8")) > MAX_WS_MSG_BYTES:
                continue
            if _is_ice_request(raw):
                await ws.send_text(ctrl_msg("relay.ice", {"ice_servers": generate_ice_servers("client")}))
                continue
            await hub.send_phone_raw(raw)
    except (WebSocketDisconnect, KeyError):
        pass
    finally:
        hub.clients.pop(cid, None)
        await hub.notify_phone_presence()
        logger.info("client disconnected count=%d", len(hub.clients))


@app.websocket("/ws/bridge/pair")
@app.websocket("/ws/pair")
async def ws_pair(ws: WebSocket) -> None:
    room = (ws.query_params.get("room") or "").strip().lower()
    role = (ws.query_params.get("role") or "").strip().lower()
    if not ROOM_HEX_RE.fullmatch(room) or role not in ("server", "client"):
        await ws.close(code=4400)
        return

    if role == "server":
        if not _is_phone_authorized(ws):
            await ws.close(code=4401)
            return
        await ws.accept()
        prev = hub.pair_session
        session = PairSession(
            room=room,
            expires_at=time.time() + PAIR_TTL_S,
            server_ws=ws,
            client_ws=None,
            used=False,
        )
        hub.pair_session = session
        if prev is not None:
            for old_ws in (prev.client_ws, prev.server_ws):
                if old_ws is not None and old_ws is not ws:
                    try:
                        await old_ws.close(code=4000)
                    except Exception:
                        pass
        try:
            while True:
                raw = await ws.receive_text()
                if time.time() >= session.expires_at:
                    await ws.close(code=1000)
                    break
                if len(raw.encode("utf-8")) > MAX_PAIR_MSG_BYTES:
                    continue
                target = session.client_ws
                if target is not None:
                    try:
                        await target.send_text(raw)
                    except Exception:
                        pass
        except (WebSocketDisconnect, KeyError):
            pass
        finally:
            if session.client_ws is not None:
                try:
                    await session.client_ws.close(code=1000)
                except Exception:
                    pass
                session.client_ws = None
            if hub.pair_session is session:
                hub.pair_session = None
        return

    # role == "client"
    session = hub.pair_session
    now = time.time()
    if (
        session is None
        or session.room != room
        or session.used
        or now >= session.expires_at
        or session.server_ws is None
        or session.client_ws is not None
    ):
        await ws.close(code=4410, reason="pair_unavailable")
        return

    session.used = True
    session.client_ws = ws
    await ws.accept()
    try:
        while True:
            raw = await ws.receive_text()
            if time.time() >= session.expires_at:
                await ws.close(code=1000)
                break
            if len(raw.encode("utf-8")) > MAX_PAIR_MSG_BYTES:
                continue
            try:
                await session.server_ws.send_text(raw)
            except Exception:
                break
    except (WebSocketDisconnect, KeyError):
        pass
    finally:
        if session.client_ws is ws:
            session.client_ws = None


if __name__ == "__main__":
    import uvicorn

    bind_host = os.getenv("BRIDGE_HOST") or os.getenv("HOST", "127.0.0.1")
    bind_port = int(os.getenv("BRIDGE_PORT") or os.getenv("PORT", "8080"))
    enforce_non_loopback_secrets(bind_host)
    uvicorn.run(
        "relay:app",
        host=bind_host,
        port=bind_port,
        reload=False,
        ws_max_size=MAX_WS_MSG_BYTES,
    )
