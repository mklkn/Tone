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

from fastapi import FastAPI, Request, WebSocket, WebSocketDisconnect
from fastapi.responses import JSONResponse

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
COTURN_TTL = int((os.getenv("BRIDGE_COTURN_TTL_SECONDS", "3600") or "3600").strip() or "3600")
PHONE_HEARTBEAT_TIMEOUT_S = int((os.getenv("BRIDGE_HEARTBEAT_TIMEOUT_S", "50") or "50").strip() or "50")
SEND_TIMEOUT_S = 5.0
MAX_CLIENTS = 16
CLIENT_QUEUE_MAXSIZE = 64
MAX_WS_MSG_BYTES = 262_144
MAX_PAIR_MSG_BYTES = 16_384
PAIR_TTL_S = 300
ROOM_HEX_RE = re.compile(r"^[0-9a-f]{32}$")
SHA256_HEX_RE = re.compile(r"^[0-9a-f]{64}$")


def ctrl_msg(msg_type: str, payload: dict[str, Any]) -> str:
    return json.dumps({"type": msg_type, "payload": payload}, ensure_ascii=False)


async def _safe_close(ws: WebSocket, code: int, reason: str = "", timeout: float = 2.0) -> None:
    try:
        await asyncio.wait_for(ws.close(code=code, reason=reason), timeout=timeout)
    except Exception:
        pass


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


def _is_phone_token_valid(token: str) -> bool:
    if not token:
        return False
    digest = hashlib.sha256(token.encode()).hexdigest()
    return hmac.compare_digest(digest, PHONE_TOKEN_SHA256)


def _is_phone_authorized(ws: WebSocket) -> bool:
    return _is_phone_token_valid(_extract_bearer(ws.headers.get("authorization", "")))


def _is_client_token_valid(token: str) -> bool:
    if not token or not WEB_TOKEN:
        return False
    return hmac.compare_digest(token.encode("utf-8"), WEB_TOKEN.encode("utf-8"))


@dataclass
class PairSession:
    room: str
    expires_at: float
    server_ws: WebSocket
    client_ws: WebSocket | None = None
    used: bool = False


@dataclass
class ClientConn:
    cid: str
    ws: WebSocket
    queue: asyncio.Queue[str]
    sender_task: asyncio.Task[None] | None = None


class RelayHub:
    def __init__(self) -> None:
        self.phone_ws: WebSocket | None = None
        self.phone_send_lock: asyncio.Lock | None = None
        self.phone_upgrade_seq: int = 0
        self.phone_last_seen: float = 0.0
        self.clients: dict[str, ClientConn] = {}
        self.pair_session: PairSession | None = None
        self._bg_tasks: set[asyncio.Task[Any]] = set()

    def _track_bg_task(self, coro: Any) -> asyncio.Task[Any]:
        task = asyncio.create_task(coro)
        self._bg_tasks.add(task)
        task.add_done_callback(self._bg_tasks.discard)
        return task

    def add_client(self, cid: str, ws: WebSocket) -> ClientConn:
        entry = ClientConn(cid=cid, ws=ws, queue=asyncio.Queue(maxsize=CLIENT_QUEUE_MAXSIZE))
        self.clients[cid] = entry
        entry.sender_task = asyncio.create_task(self._client_sender_loop(entry))
        return entry

    def _detach_client(self, entry: ClientConn, cancel_sender: bool) -> bool:
        removed = self.clients.get(entry.cid) is entry
        if removed:
            self.clients.pop(entry.cid, None)
        if cancel_sender and entry.sender_task is not None and not entry.sender_task.done():
            entry.sender_task.cancel()
        return removed

    async def remove_client(self, entry: ClientConn) -> bool:
        removed = self._detach_client(entry, cancel_sender=False)
        if removed and entry.sender_task is not None and not entry.sender_task.done():
            entry.sender_task.cancel()
        if entry.sender_task is not None:
            try:
                await entry.sender_task
            except (asyncio.CancelledError, Exception):
                pass
        return removed

    async def _client_sender_loop(self, entry: ClientConn) -> None:
        try:
            while True:
                raw = await entry.queue.get()
                await asyncio.wait_for(entry.ws.send_text(raw), timeout=SEND_TIMEOUT_S)
        except asyncio.CancelledError:
            raise
        except Exception:
            logger.warning("evicting slow or broken client cid=%s", entry.cid)
            evicted = self._detach_client(entry, cancel_sender=False)
            await _safe_close(entry.ws, 1011, "send_timeout")
            if evicted:
                await self.notify_phone_presence()

    async def _evict_overflowed_clients(self, overflowed: list[ClientConn]) -> None:
        evicted = False
        for entry in overflowed:
            if self._detach_client(entry, cancel_sender=True):
                evicted = True
                self._track_bg_task(_safe_close(entry.ws, 1008, "slow_consumer"))
        if evicted:
            await self.notify_phone_presence()

    async def enqueue_client(self, entry: ClientConn, raw: str) -> bool:
        if self.clients.get(entry.cid) is not entry:
            return False
        try:
            entry.queue.put_nowait(raw)
            return True
        except asyncio.QueueFull:
            await self._evict_overflowed_clients([entry])
            return False

    async def send_phone_raw(self, raw: str, expected_ws: WebSocket | None = None) -> bool:
        ws = self.phone_ws
        if ws is None or (expected_ws is not None and ws is not expected_ws):
            return False
        lock = self.phone_send_lock
        if lock is None:
            lock = asyncio.Lock()
            self.phone_send_lock = lock
        try:
            async with lock:
                if self.phone_ws is not ws:
                    return False
                await asyncio.wait_for(ws.send_text(raw), timeout=SEND_TIMEOUT_S)
            return True
        except Exception:
            await _safe_close(ws, 1011)
            if self.phone_ws is ws:
                self.phone_ws = None
                self.phone_send_lock = None
                await self.notify_clients_presence(False)
            return False

    async def broadcast_clients_raw(self, raw: str) -> None:
        if not self.clients:
            return
        overflowed: list[ClientConn] = []
        for entry in list(self.clients.values()):
            try:
                entry.queue.put_nowait(raw)
            except asyncio.QueueFull:
                overflowed.append(entry)
        if overflowed:
            await self._evict_overflowed_clients(overflowed)

    async def notify_phone_presence(self) -> None:
        await self.send_phone_raw(
            ctrl_msg("relay.presence", {"online": bool(self.clients), "count": len(self.clients)})
        )

    async def notify_clients_presence(self, online: bool) -> None:
        await self.broadcast_clients_raw(ctrl_msg("relay.presence", {"online": online}))

    async def close_all(self, code: int = 1001, reason: str = "shutdown") -> None:
        sockets: list[WebSocket] = []
        if self.phone_ws is not None:
            sockets.append(self.phone_ws)
            self.phone_ws = None
            self.phone_send_lock = None

        client_entries = list(self.clients.values())
        self.clients.clear()
        sender_tasks: list[asyncio.Task[None]] = []
        for entry in client_entries:
            sockets.append(entry.ws)
            if entry.sender_task is not None:
                if not entry.sender_task.done():
                    entry.sender_task.cancel()
                sender_tasks.append(entry.sender_task)

        ps = self.pair_session
        self.pair_session = None
        if ps is not None:
            if ps.client_ws is not None:
                sockets.append(ps.client_ws)
                ps.client_ws = None
            if ps.server_ws is not None:
                sockets.append(ps.server_ws)

        for t in sender_tasks:
            try:
                await t
            except (asyncio.CancelledError, Exception):
                pass

        if sockets:
            await asyncio.gather(*(_safe_close(ws, code, reason) for ws in sockets))

        bg_tasks = list(self._bg_tasks)
        for t in bg_tasks:
            if not t.done():
                t.cancel()
        for t in bg_tasks:
            try:
                await t
            except (asyncio.CancelledError, Exception):
                pass


hub = RelayHub()


async def heartbeat_watchdog() -> None:
    while True:
        await asyncio.sleep(10)
        now = time.monotonic()
        timed_out = hub.phone_ws
        if timed_out is not None and (now - hub.phone_last_seen) > PHONE_HEARTBEAT_TIMEOUT_S:
            logger.warning("phone heartbeat timed out")
            await _safe_close(timed_out, 4408, "heartbeat_timeout")
            if hub.phone_ws is timed_out:
                hub.phone_ws = None
                hub.phone_send_lock = None
                await hub.notify_clients_presence(False)

        ps = hub.pair_session
        if ps is not None and now >= ps.expires_at:
            for pws in (ps.client_ws, ps.server_ws):
                if pws is not None:
                    await _safe_close(pws, 1000, "expired")
            ps.client_ws = None
            if hub.pair_session is ps:
                hub.pair_session = None


def _configured_bind_host() -> str:
    for i, arg in enumerate(sys.argv):
        if arg == "--host" and i + 1 < len(sys.argv):
            return sys.argv[i + 1]
        if arg.startswith("--host="):
            return arg.split("=", 1)[1]
    return (os.getenv("BRIDGE_HOST") or os.getenv("HOST") or "127.0.0.1").strip() or "127.0.0.1"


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
        try:
            await task
        except asyncio.CancelledError:
            pass
        await hub.close_all(code=1001)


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


@app.get("/status")
def status(request: Request) -> JSONResponse:
    no_store = {"Cache-Control": "no-store"}
    bearer = _extract_bearer(request.headers.get("authorization", ""))
    web_tok = request.headers.get("x-web-token", "").strip() or bearer
    if not (_is_phone_token_valid(bearer) or _is_client_token_valid(web_tok)):
        return JSONResponse({"ok": False, "error": "unauthorized"}, status_code=401, headers=no_store)
    return JSONResponse(
        {
            "ok": True,
            "mode": "vps-e2e-relay",
            "auth": True,
            "phone_online": hub.phone_ws is not None,
        },
        status_code=200,
        headers=no_store,
    )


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
        await asyncio.wait_for(ws.accept(), timeout=2.0)
    except Exception:
        return
    await _safe_close(ws, code, reason)


@app.websocket("/ws/bridge/phone")
async def ws_phone(ws: WebSocket) -> None:
    if not _is_phone_authorized(ws):
        await _reject_ws(ws, 4401, "unauthorized")
        return

    hub.phone_upgrade_seq += 1
    seq = hub.phone_upgrade_seq

    await ws.accept()
    if seq != hub.phone_upgrade_seq:
        await _safe_close(ws, 4000, "superseded")
        return

    client_count = len(hub.clients)
    try:
        await asyncio.wait_for(
            ws.send_text(
                ctrl_msg(
                    "relay.welcome",
                    {
                        "phone_online": True,
                        "pc_online": client_count > 0,
                        "client_count": client_count,
                        "client_token": WEB_TOKEN,
                        "ice_servers": generate_ice_servers("phone"),
                    },
                )
            ),
            timeout=SEND_TIMEOUT_S,
        )
    except Exception:
        await _safe_close(ws, 1011)
        return

    if seq != hub.phone_upgrade_seq:
        await _safe_close(ws, 4000, "superseded")
        return

    prev_phone = hub.phone_ws
    hub.phone_ws = ws
    hub.phone_send_lock = asyncio.Lock()
    hub.phone_last_seen = time.monotonic()
    try:
        if prev_phone is not None and prev_phone is not ws:
            await _safe_close(prev_phone, 4000, "replaced")

        if len(hub.clients) != client_count:
            await hub.notify_phone_presence()
        await hub.notify_clients_presence(True)
        logger.info("phone connected")

        while True:
            raw = await ws.receive_text()
            if len(raw) > MAX_WS_MSG_BYTES or len(raw.encode("utf-8")) > MAX_WS_MSG_BYTES:
                continue
            hub.phone_last_seen = time.monotonic()
            if _is_relay_ping(raw):
                continue
            if _is_ice_request(raw):
                if not await hub.send_phone_raw(
                    ctrl_msg("relay.ice", {"ice_servers": generate_ice_servers("phone")}),
                    expected_ws=ws,
                ):
                    break
                continue
            if raw.lstrip().startswith("{"):
                continue
            await hub.broadcast_clients_raw(raw)
    except (WebSocketDisconnect, KeyError, RuntimeError):
        pass
    finally:
        if hub.phone_ws is ws:
            hub.phone_ws = None
            hub.phone_send_lock = None
            await hub.notify_clients_presence(False)
            logger.info("phone disconnected")


@app.websocket("/ws/bridge/web")
async def ws_client(ws: WebSocket) -> None:
    token = ws.headers.get("x-web-token", "").strip() or _extract_bearer(ws.headers.get("authorization", ""))
    if not token or not hmac.compare_digest(token.encode("utf-8"), WEB_TOKEN.encode("utf-8")):
        await _reject_ws(ws, 4401, "unauthorized")
        return

    if len(hub.clients) >= MAX_CLIENTS:
        await _reject_ws(ws, 4029, "too_many_clients")
        return

    await ws.accept()
    phone_online = hub.phone_ws is not None
    try:
        await asyncio.wait_for(
            ws.send_text(
                ctrl_msg(
                    "relay.welcome",
                    {
                        "phone_online": phone_online,
                        "ice_servers": generate_ice_servers("client"),
                    },
                )
            ),
            timeout=SEND_TIMEOUT_S,
        )
    except Exception:
        await _safe_close(ws, 1011)
        return

    if len(hub.clients) >= MAX_CLIENTS:
        await _safe_close(ws, 4029, "too_many_clients")
        return

    cid = str(uuid.uuid4())
    entry = hub.add_client(cid, ws)
    try:
        if (hub.phone_ws is not None) != phone_online:
            await hub.enqueue_client(entry, ctrl_msg("relay.presence", {"online": hub.phone_ws is not None}))
        await hub.notify_phone_presence()
        logger.info("client connected count=%d", len(hub.clients))

        while True:
            raw = await ws.receive_text()
            if len(raw) > MAX_WS_MSG_BYTES or len(raw.encode("utf-8")) > MAX_WS_MSG_BYTES:
                continue
            if _is_ice_request(raw):
                ice_msg = ctrl_msg("relay.ice", {"ice_servers": generate_ice_servers("client")})
                if not await hub.enqueue_client(entry, ice_msg):
                    break
                continue
            if raw.lstrip().startswith("{"):
                continue
            await hub.send_phone_raw(raw)
    except (WebSocketDisconnect, KeyError, RuntimeError):
        pass
    finally:
        if await hub.remove_client(entry):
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
            expires_at=time.monotonic() + PAIR_TTL_S,
            server_ws=ws,
            client_ws=None,
            used=False,
        )
        hub.pair_session = session
        try:
            if prev is not None:
                for old_ws in (prev.client_ws, prev.server_ws):
                    if old_ws is not None and old_ws is not ws:
                        await _safe_close(old_ws, 4000, "replaced")
            while True:
                remaining = session.expires_at - time.monotonic()
                if remaining <= 0:
                    await _safe_close(ws, 1000, "expired")
                    break
                try:
                    raw = await asyncio.wait_for(ws.receive_text(), timeout=max(0.1, remaining))
                except asyncio.TimeoutError:
                    await _safe_close(ws, 1000, "expired")
                    break
                if time.monotonic() >= session.expires_at:
                    await _safe_close(ws, 1000, "expired")
                    break
                if len(raw) > MAX_PAIR_MSG_BYTES or len(raw.encode("utf-8")) > MAX_PAIR_MSG_BYTES:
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
                await _safe_close(session.client_ws, 1000, "pair_closed")
                session.client_ws = None
            if hub.pair_session is session:
                hub.pair_session = None
        return

    # role == "client"
    session = hub.pair_session
    now = time.monotonic()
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
    if hub.pair_session is not session or time.monotonic() >= session.expires_at:
        await _safe_close(ws, 4410, "pair_unavailable")
        return
    session.client_ws = ws
    try:
        while True:
            remaining = session.expires_at - time.monotonic()
            if remaining <= 0:
                await _safe_close(ws, 1000, "expired")
                break
            try:
                raw = await asyncio.wait_for(ws.receive_text(), timeout=max(0.1, remaining))
            except asyncio.TimeoutError:
                await _safe_close(ws, 1000, "expired")
                break
            if time.monotonic() >= session.expires_at:
                await _safe_close(ws, 1000, "expired")
                break
            if len(raw) > MAX_PAIR_MSG_BYTES or len(raw.encode("utf-8")) > MAX_PAIR_MSG_BYTES:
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

    bind_host = (os.getenv("BRIDGE_HOST") or os.getenv("HOST") or "127.0.0.1").strip() or "127.0.0.1"
    bind_port = int((os.getenv("BRIDGE_PORT") or os.getenv("PORT") or "8080").strip() or "8080")
    enforce_non_loopback_secrets(bind_host)
    uvicorn.run(
        app,
        host=bind_host,
        port=bind_port,
        reload=False,
        ws_max_size=MAX_WS_MSG_BYTES,
    )
