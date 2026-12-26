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
WEB_TOKEN = os.getenv("BRIDGE_WEB_TOKEN", "dev-web-token").strip()
DEFAULT_STUN_URLS = ["stun:stun.l.google.com:19302"]
COTURN_URLS = [
    u.strip()
    for u in os.getenv("BRIDGE_COTURN_URLS", "stun:stun.l.google.com:19302").split(",")
    if u.strip()
] or list(DEFAULT_STUN_URLS)
COTURN_SECRET = os.getenv("BRIDGE_COTURN_STATIC_AUTH_SECRET", "").strip()
COTURN_TTL = int(os.getenv("BRIDGE_COTURN_TTL_SECONDS", "3600"))
PHONE_HEARTBEAT_TIMEOUT_S = int(os.getenv("BRIDGE_HEARTBEAT_TIMEOUT_S", "50"))
SEND_TIMEOUT_S = 5.0
MAX_WS_MSG_BYTES = 262_144
MAX_PAIR_MSG_BYTES = 16_384
PAIR_TTL_S = 300
ROOM_HEX_RE = re.compile(r"^[0-9a-f]{32}$")
SHA256_HEX_RE = re.compile(r"^[0-9a-f]{64}$")


def ctrl_msg(msg_type: str, payload: dict[str, Any]) -> str:
    return json.dumps({"type": msg_type, "payload": payload}, ensure_ascii=False)


def generate_ice_servers(role: str) -> list[dict[str, Any]]:
    urls = COTURN_URLS or DEFAULT_STUN_URLS
    if not COTURN_SECRET:
        return [{"urls": list(urls)}]
    exp = int(time.time()) + COTURN_TTL
    username = f"{exp}:{role}"
    digest = hmac.new(COTURN_SECRET.encode(), username.encode(), hashlib.sha1).digest()
    credential = base64.b64encode(digest).decode()
    stun_urls = [u for u in urls if u.lower().startswith(("stun:", "stuns:"))]
    turn_urls = [u for u in urls if not u.lower().startswith(("stun:", "stuns:"))]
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
            await asyncio.wait_for(ws.send_text(raw), timeout=SEND_TIMEOUT_S)
            return True
        except Exception:
            try:
                await asyncio.wait_for(ws.close(code=1011), timeout=2.0)
            except Exception:
                pass
            if self.phone_ws is ws:
                self.phone_ws = None
                await self.notify_clients_presence(False)
            return False

    async def broadcast_clients_raw(self, raw: str) -> None:
        items = list(self.clients.items())
        if not items:
            return

        async def _send_one(cid: str, ws: WebSocket) -> tuple[str, WebSocket] | None:
            try:
                await asyncio.wait_for(ws.send_text(raw), timeout=SEND_TIMEOUT_S)
                return None
            except Exception:
                try:
                    await asyncio.wait_for(ws.close(code=1011), timeout=2.0)
                except Exception:
                    pass
                return (cid, ws)

        results = await asyncio.gather(*(_send_one(cid, ws) for cid, ws in items))
        dead = [r for r in results if r is not None]
        removed = False
        for cid, ws in dead:
            if self.clients.get(cid) is ws:
                self.clients.pop(cid, None)
                removed = True
        if removed:
            await self.notify_phone_presence()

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
        now = time.time()
        timed_out = hub.phone_ws
        if timed_out is not None and (now - hub.phone_last_seen) > PHONE_HEARTBEAT_TIMEOUT_S:
            logger.warning("phone heartbeat timed out")
            try:
                await timed_out.close(code=4408)
            except Exception:
                pass
            if hub.phone_ws is timed_out:
                hub.phone_ws = None
                await hub.notify_clients_presence(False)

        ps = hub.pair_session
        if ps is not None and now >= ps.expires_at:
            for pws in (ps.client_ws, ps.server_ws):
                if pws is not None:
                    try:
                        await pws.close(code=1000)
                    except Exception:
                        pass
            ps.client_ws = None
            if hub.pair_session is ps:
                hub.pair_session = None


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


def _is_relay_ping(raw: str) -> bool:
    if len(raw) >= 128 or "relay.ping" not in raw:
        return False
    try:
        obj = json.loads(raw)
    except ValueError:
        return False
    return isinstance(obj, dict) and obj.get("type") == "relay.ping"


async def _reject_ws(ws: WebSocket, code: int, reason: str = "") -> None:
    """Accept then immediately close so Uvicorn sends the real WS close code instead of HTTP 403."""
    try:
        await ws.accept()
        await ws.close(code=code, reason=reason)
    except Exception:
        pass


@app.websocket("/ws/bridge/phone")
async def ws_phone(ws: WebSocket) -> None:
    if not _is_phone_authorized(ws):
        await _reject_ws(ws, 4401, "unauthorized")
        return

    await ws.accept()
    prev_phone = hub.phone_ws
    hub.phone_ws = ws
    hub.phone_last_seen = time.time()
    try:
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

        while True:
            raw = await ws.receive_text()
            if len(raw.encode("utf-8")) > MAX_WS_MSG_BYTES:
                continue
            hub.phone_last_seen = time.time()
            if _is_relay_ping(raw):
                continue
            if _is_ice_request(raw):
                await ws.send_text(ctrl_msg("relay.ice", {"ice_servers": generate_ice_servers("phone")}))
                continue
            if raw.lstrip().startswith("{"):
                continue
            await hub.broadcast_clients_raw(raw)
    except (WebSocketDisconnect, KeyError, RuntimeError):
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
        await _reject_ws(ws, 4401, "unauthorized")
        return

    await ws.accept()
    cid = str(uuid.uuid4())
    hub.clients[cid] = ws
    try:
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

        while True:
            raw = await ws.receive_text()
            if len(raw.encode("utf-8")) > MAX_WS_MSG_BYTES:
                continue
            if _is_ice_request(raw):
                await ws.send_text(ctrl_msg("relay.ice", {"ice_servers": generate_ice_servers("client")}))
                continue
            if raw.lstrip().startswith("{"):
                continue
            await hub.send_phone_raw(raw)
    except (WebSocketDisconnect, KeyError, RuntimeError):
        pass
    finally:
        if hub.clients.pop(cid, None) is not None:
            await hub.notify_phone_presence()
            logger.info("client disconnected count=%d", len(hub.clients))


@app.websocket("/ws/bridge/pair")
@app.websocket("/ws/pair")
async def ws_pair(ws: WebSocket) -> None:
    room = (ws.query_params.get("room") or "").strip().lower()
    role = (ws.query_params.get("role") or "").strip().lower()
    if not ROOM_HEX_RE.fullmatch(room) or role not in ("server", "client"):
        await _reject_ws(ws, 4400, "invalid_params")
        return

    if role == "server":
        if not _is_phone_authorized(ws):
            await _reject_ws(ws, 4401, "unauthorized")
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
        try:
            if prev is not None:
                for old_ws in (prev.client_ws, prev.server_ws):
                    if old_ws is not None and old_ws is not ws:
                        try:
                            await old_ws.close(code=4000)
                        except Exception:
                            pass
            while True:
                remaining = session.expires_at - time.time()
                if remaining <= 0:
                    try:
                        await ws.close(code=1000)
                    except Exception:
                        pass
                    break
                try:
                    raw = await asyncio.wait_for(ws.receive_text(), timeout=max(0.1, remaining))
                except asyncio.TimeoutError:
                    try:
                        await ws.close(code=1000)
                    except Exception:
                        pass
                    break
                if time.time() >= session.expires_at:
                    try:
                        await ws.close(code=1000)
                    except Exception:
                        pass
                    break
                if len(raw.encode("utf-8")) > MAX_PAIR_MSG_BYTES:
                    continue
                target = session.client_ws
                if target is not None:
                    try:
                        await asyncio.wait_for(target.send_text(raw), timeout=SEND_TIMEOUT_S)
                    except Exception:
                        pass
        except (WebSocketDisconnect, KeyError, RuntimeError):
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
        await _reject_ws(ws, 4410, "pair_unavailable")
        return

    session.used = True
    try:
        await ws.accept()
    except Exception:
        session.used = False
        raise
    if hub.pair_session is not session or time.time() >= session.expires_at:
        try:
            await ws.close(code=4410, reason="pair_unavailable")
        except Exception:
            pass
        return
    session.client_ws = ws
    try:
        while True:
            remaining = session.expires_at - time.time()
            if remaining <= 0:
                try:
                    await ws.close(code=1000)
                except Exception:
                    pass
                break
            try:
                raw = await asyncio.wait_for(ws.receive_text(), timeout=max(0.1, remaining))
            except asyncio.TimeoutError:
                try:
                    await ws.close(code=1000)
                except Exception:
                    pass
                break
            if time.time() >= session.expires_at:
                try:
                    await ws.close(code=1000)
                except Exception:
                    pass
                break
            if len(raw.encode("utf-8")) > MAX_PAIR_MSG_BYTES:
                continue
            try:
                await asyncio.wait_for(session.server_ws.send_text(raw), timeout=SEND_TIMEOUT_S)
            except Exception:
                break
    except (WebSocketDisconnect, KeyError, RuntimeError):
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
