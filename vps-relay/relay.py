"""Headless stateless WebSocket relay for Tone Server <-> VPS <-> Tone Client.

No web UI, no database, no SMS/OTP/SDP written to disk or logged.
"""

from __future__ import annotations

import asyncio
import base64
import hashlib
import hmac
import json
import logging
import os
import sys
import time
import uuid
from contextlib import asynccontextmanager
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
MAX_WS_MSG_BYTES = 524_288


def now_ms() -> int:
    return int(time.time() * 1000)


def envelope(msg_type: str, payload: dict[str, Any]) -> str:
    return json.dumps(
        {"type": msg_type, "id": str(uuid.uuid4()), "ts": now_ms(), "payload": payload},
        ensure_ascii=False,
    )


def parse_ws_message(raw: str) -> tuple[str, dict[str, Any]] | None:
    try:
        msg = json.loads(raw)
    except ValueError:
        return None
    if not isinstance(msg, dict):
        return None
    payload = msg.get("payload")
    return str(msg.get("type", "")), (payload if isinstance(payload, dict) else {})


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


class RelayHub:
    def __init__(self) -> None:
        self.phone_ws: WebSocket | None = None
        self.phone_last_seen: float = 0.0
        self.clients: dict[str, WebSocket] = {}
        self.active_client_id: str | None = None

    async def send_phone(self, msg_type: str, payload: dict[str, Any]) -> bool:
        ws = self.phone_ws
        if ws is None:
            return False
        try:
            await ws.send_text(envelope(msg_type, payload))
            return True
        except Exception:
            return False

    async def send_client(self, client_id: str, msg_type: str, payload: dict[str, Any]) -> bool:
        ws = self.clients.get(client_id)
        if ws is None:
            return False
        try:
            await ws.send_text(envelope(msg_type, payload))
            return True
        except Exception:
            self.clients.pop(client_id, None)
            return False

    async def broadcast_clients(
        self, msg_type: str, payload: dict[str, Any], exclude_id: str | None = None
    ) -> None:
        data = envelope(msg_type, payload)
        dead: list[str] = []
        for cid, ws in list(self.clients.items()):
            if cid == exclude_id:
                continue
            try:
                await ws.send_text(data)
            except Exception:
                dead.append(cid)
        for cid in dead:
            self.clients.pop(cid, None)

    async def notify_presence(self) -> None:
        await self.send_phone("pc.presence", {"online": bool(self.clients), "active_tabs": len(self.clients)})


hub = RelayHub()


async def heartbeat_watchdog() -> None:
    while True:
        await asyncio.sleep(10)
        if hub.phone_ws is not None and (time.time() - hub.phone_last_seen) > PHONE_HEARTBEAT_TIMEOUT_S:
            logger.warning("phone heartbeat timed out")
            try:
                await hub.phone_ws.close(code=4408)
            except Exception:
                pass
            hub.phone_ws = None
            await hub.broadcast_clients("phone.status", {"online": False})


def _configured_bind_host() -> str:
    for i, arg in enumerate(sys.argv):
        if arg == "--host" and i + 1 < len(sys.argv):
            return sys.argv[i + 1]
        if arg.startswith("--host="):
            return arg.split("=", 1)[1]
    return os.getenv("HOST", "127.0.0.1")


def enforce_non_loopback_secrets(bind_host: str | None = None) -> None:
    host = bind_host if bind_host is not None else _configured_bind_host()
    is_loopback = host in ("127.0.0.1", "localhost", "::1")
    phone_hash = PHONE_TOKEN_SHA256.strip().lower()
    empty_phone = not phone_hash or phone_hash == hashlib.sha256(b"").hexdigest()
    empty_web = not WEB_TOKEN.strip()
    using_default_phone = phone_hash == hashlib.sha256(b"dev-phone-token").hexdigest()
    if not is_loopback and (using_default_phone or WEB_TOKEN == "dev-web-token" or empty_phone or empty_web):
        raise SystemExit(
            "Refusing non-loopback bind with default or empty tokens. "
            "Set BRIDGE_PHONE_TOKEN_SHA256/BRIDGE_PHONE_TOKEN and BRIDGE_WEB_TOKEN."
        )


@asynccontextmanager
async def lifespan(_app: FastAPI):
    enforce_non_loopback_secrets()
    task = asyncio.create_task(heartbeat_watchdog())
    try:
        yield
    finally:
        task.cancel()


app = FastAPI(title="Tone Relay (Headless)", version="1.0.0", docs_url=None, redoc_url=None, openapi_url=None, lifespan=lifespan)


@app.get("/healthz")
def healthz() -> dict[str, Any]:
    return {"ok": True, "phone_online": hub.phone_ws is not None, "clients": len(hub.clients)}


@app.websocket("/ws/bridge/phone")
async def ws_phone(ws: WebSocket) -> None:
    token = _extract_bearer(ws.headers.get("authorization", ""))
    digest = hashlib.sha256(token.encode()).hexdigest()
    if not token or not hmac.compare_digest(digest, PHONE_TOKEN_SHA256):
        await ws.close(code=4401)
        return

    await ws.accept()
    if hub.phone_ws is not None:
        try:
            await hub.phone_ws.close(code=4000)
        except Exception:
            pass
    hub.phone_ws = ws
    hub.phone_last_seen = time.time()
    await ws.send_text(
        envelope(
            "phone.welcome",
            {
                "pc_online": bool(hub.clients),
                "active_tabs": len(hub.clients),
                "ice_servers": generate_ice_servers("phone"),
            },
        )
    )
    await hub.broadcast_clients("phone.status", {"online": True})
    logger.info("phone connected")

    try:
        while True:
            raw = await ws.receive_text()
            if len(raw.encode("utf-8")) > MAX_WS_MSG_BYTES:
                continue
            hub.phone_last_seen = time.time()
            parsed = parse_ws_message(raw)
            if parsed is None:
                continue
            mtype, payload = parsed
            if mtype == "ping":
                await ws.send_text(envelope("pong", {}))
            elif mtype in ("webrtc.offer", "webrtc.answer", "webrtc.ice"):
                if hub.active_client_id:
                    await hub.send_client(hub.active_client_id, mtype, payload)
                else:
                    await hub.broadcast_clients(mtype, payload)
            elif mtype:
                if mtype == "call.state" and payload.get("state") in ("ended", "missed", "rejected", "failed"):
                    hub.active_client_id = None
                elif mtype == "call.hangup":
                    hub.active_client_id = None
                await hub.broadcast_clients(mtype, payload)
    except WebSocketDisconnect:
        pass
    finally:
        if hub.phone_ws is ws:
            hub.phone_ws = None
            hub.active_client_id = None
            await hub.broadcast_clients("phone.status", {"online": False})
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
        envelope(
            "phone.welcome",
            {
                "phone_online": hub.phone_ws is not None,
                "ice_servers": generate_ice_servers("web"),
            },
        )
    )
    await hub.notify_presence()
    logger.info("client connected count=%d", len(hub.clients))

    try:
        while True:
            raw = await ws.receive_text()
            if len(raw.encode("utf-8")) > MAX_WS_MSG_BYTES:
                continue
            parsed = parse_ws_message(raw)
            if parsed is None:
                continue
            mtype, payload = parsed
            if mtype == "ping":
                await ws.send_text(envelope("pong", {}))
            elif mtype in ("call.dial", "call.answer", "webrtc.offer", "webrtc.answer", "webrtc.ice"):
                hub.active_client_id = cid
                if mtype == "call.answer":
                    await hub.broadcast_clients("call.answered_elsewhere", {"call_id": payload.get("call_id")}, exclude_id=cid)
                sent = await hub.send_phone(mtype, payload)
                if not sent and mtype == "call.dial":
                    hub.active_client_id = None
                    await ws.send_text(envelope("call.state", {"call_id": payload.get("call_id", ""), "state": "failed"}))
            elif mtype:
                sent = await hub.send_phone(mtype, payload)
                if mtype in ("call.reject", "call.hangup") and hub.active_client_id == cid:
                    hub.active_client_id = None
                if not sent and mtype == "sms.send":
                    await ws.send_text(envelope("sms.status", {"external_id": payload.get("external_id", ""), "status": "failed", "error_text": "phone_offline"}))
                elif not sent and mtype == "ussd.send":
                    await ws.send_text(envelope("ussd.result", {"request_id": payload.get("request_id", ""), "status": "error", "response": "phone_offline"}))
    except WebSocketDisconnect:
        pass
    finally:
        hub.clients.pop(cid, None)
        if hub.active_client_id == cid:
            hub.active_client_id = None
        await hub.notify_presence()
        logger.info("client disconnected count=%d", len(hub.clients))


if __name__ == "__main__":
    import uvicorn

    bind_host = os.getenv("HOST", "127.0.0.1")
    enforce_non_loopback_secrets(bind_host)
    uvicorn.run("relay:app", host=bind_host, port=int(os.getenv("PORT", "8080")), reload=False)
