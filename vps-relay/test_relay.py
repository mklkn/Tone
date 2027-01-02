"""Smoke tests for headless E2E Tone VPS Relay."""

import base64
import hashlib
import hmac
import json
import os

from fastapi.testclient import TestClient
from starlette.websockets import WebSocketDisconnect

os.environ.setdefault("TONE_ALLOW_DEV_TOKENS", "1")
import relay


def main() -> None:
    with TestClient(relay.app) as c:
        # 1. /healthz does not leak phone_online or client count
        h = c.get("/healthz").json()
        assert h == {"ok": True, "mode": "vps-e2e-relay"}, h

        # 2. Reject invalid tokens
        for path, hdr in [
            ("/ws/bridge/phone", {"Authorization": "Bearer wrong"}),
            ("/ws/bridge/web", {"X-Web-Token": "wrong"}),
        ]:
            try:
                with c.websocket_connect(path, headers=hdr) as ws:
                    ws.receive_text()
                raise AssertionError(f"Should reject {path}")
            except WebSocketDisconnect as e:
                assert e.code == 4401, e.code

        # Reject query-param token
        try:
            with c.websocket_connect(f"/ws/bridge/web?token={relay.WEB_TOKEN}") as ws:
                ws.receive_text()
            raise AssertionError("Should reject query token")
        except WebSocketDisconnect as e:
            assert e.code == 4401, e.code

        ph = {"Authorization": f"Bearer {relay.PHONE_TOKEN_PLAIN}"}
        wh = {"X-Web-Token": relay.WEB_TOKEN}

        # 3. Main E2E room: welcome, client_token visibility, blind forwarding to 2 clients, ICE request
        with c.websocket_connect("/ws/bridge/phone", headers=ph) as pw:
            p0 = pw.receive_json()
            assert p0["type"] == "relay.welcome", p0
            assert p0["payload"]["phone_online"] is True
            assert p0["payload"]["pc_online"] is False
            assert p0["payload"]["client_count"] == 0
            assert p0["payload"]["client_token"] == relay.WEB_TOKEN
            assert p0["payload"]["ice_servers"]

            with c.websocket_connect("/ws/bridge/web", headers=wh) as w1:
                w1_welcome = w1.receive_json()
                assert w1_welcome["type"] == "relay.welcome"
                assert w1_welcome["payload"]["phone_online"] is True
                assert "client_token" not in w1_welcome["payload"]
                assert w1_welcome["payload"]["ice_servers"]

                pres1 = pw.receive_json()
                assert pres1 == {"type": "relay.presence", "payload": {"online": True, "count": 1}}, pres1

                with c.websocket_connect("/ws/bridge/web", headers=wh) as w2:
                    w2_welcome = w2.receive_json()
                    assert w2_welcome["type"] == "relay.welcome"
                    assert "client_token" not in w2_welcome["payload"]

                    pres2 = pw.receive_json()
                    assert pres2 == {"type": "relay.presence", "payload": {"online": True, "count": 2}}, pres2

                    # Blind ciphertext forwarding phone -> both clients
                    opaque_s2c = "v1:BASE64_OPAQUE_CIPHERTEXT_S2C=="
                    pw.send_text(opaque_s2c)
                    assert w1.receive_text() == opaque_s2c
                    assert w2.receive_text() == opaque_s2c

                    # Blind ciphertext forwarding client -> phone
                    opaque_c2s = "v1:BASE64_OPAQUE_CIPHERTEXT_C2S=="
                    w1.send_text(opaque_c2s)
                    assert pw.receive_text() == opaque_c2s

                    # Phone keepalive ping updates heartbeat without leaking to E2E clients
                    old_seen = relay.hub.phone_last_seen
                    pw.send_text(json.dumps({"type": "relay.ping"}))
                    # Follow with a normal opaque message so we confirm relay.ping was NOT forwarded
                    pw.send_text("v1:AFTER_PING==")
                    assert w1.receive_text() == "v1:AFTER_PING=="
                    assert w2.receive_text() == "v1:AFTER_PING=="
                    assert relay.hub.phone_last_seen >= old_seen

                    # Spoofed relay.* JSON control frames are dropped and never forwarded
                    for spoof in (
                        json.dumps({"type": "relay.ice", "payload": {"ice_servers": [{"urls": ["turn:evil:3478"]}]}}),
                        json.dumps({"type": "relay.welcome", "payload": {"phone_online": False}}),
                        json.dumps({"type": "relay.presence", "payload": {"online": False}}),
                        "  " + json.dumps({"type": "relay.ice", "payload": {"ice_servers": []}}),
                    ):
                        pw.send_text(spoof)
                        w1.send_text(spoof)
                    # Sentinel opaque Base64 frames confirm all spoofed JSON frames were dropped
                    pw.send_text("v1:SENTINEL_S2C==")
                    assert w1.receive_text() == "v1:SENTINEL_S2C=="
                    assert w2.receive_text() == "v1:SENTINEL_S2C=="
                    w1.send_text("v1:SENTINEL_C2S==")
                    assert pw.receive_text() == "v1:SENTINEL_C2S=="

                    # On-demand ICE refresh
                    w1.send_text(json.dumps({"type": "relay.ice_request"}))
                    ice_resp = w1.receive_json()
                    assert ice_resp["type"] == "relay.ice" and ice_resp["payload"]["ice_servers"], ice_resp

                    pw.send_text(json.dumps({"type": "relay.ice_request"}))
                    p_ice_resp = pw.receive_json()
                    assert p_ice_resp["type"] == "relay.ice" and p_ice_resp["payload"]["ice_servers"], p_ice_resp

                # w2 disconnected -> phone notified with count=1
                pres_after_w2 = pw.receive_json()
                assert pres_after_w2 == {"type": "relay.presence", "payload": {"online": True, "count": 1}}

            # w1 disconnected -> phone notified with online=False, count=0
            pres_after_w1 = pw.receive_json()
            assert pres_after_w1 == {"type": "relay.presence", "payload": {"online": False, "count": 0}}

        # 4. One-time pairing at /ws/bridge/pair (and /ws/pair)
        room = "0123456789abcdef0123456789abcdef"
        wrong_room = "fedcba9876543210fedcba9876543210"

        # Invalid room / role -> 4400
        try:
            with c.websocket_connect("/ws/bridge/pair?room=nothex&role=client") as ws:
                ws.receive_text()
            raise AssertionError("Should reject invalid room")
        except WebSocketDisconnect as e:
            assert e.code == 4400, e.code

        # Unauthorized server -> 4401
        try:
            with c.websocket_connect(
                f"/ws/bridge/pair?room={room}&role=server",
                headers={"Authorization": "Bearer wrong"},
            ) as ws:
                ws.receive_text()
            raise AssertionError("Should reject unauthorized pair server")
        except WebSocketDisconnect as e:
            assert e.code == 4401, e.code

        # Unopened room -> 4410
        try:
            with c.websocket_connect(f"/ws/bridge/pair?room={room}&role=client") as ws:
                ws.receive_text()
            raise AssertionError("Should reject unopened pair room")
        except WebSocketDisconnect as e:
            assert e.code == 4410, e.code

        with c.websocket_connect(f"/ws/bridge/pair?room={room}&role=server", headers=ph) as ps:
            # Wrong room -> 4410
            try:
                with c.websocket_connect(f"/ws/bridge/pair?room={wrong_room}&role=client") as ws:
                    ws.receive_text()
                raise AssertionError("Should reject wrong pair room")
            except WebSocketDisconnect as e:
                assert e.code == 4410, e.code

            # Valid client attaches and exchanges opaque pairing frames
            with c.websocket_connect(f"/ws/pair?room={room}&role=client") as pc:
                # Second client rejected with 4410
                try:
                    with c.websocket_connect(f"/ws/bridge/pair?room={room}&role=client") as ws2:
                        ws2.receive_text()
                    raise AssertionError("Should reject second pair client")
                except WebSocketDisconnect as e:
                    assert e.code == 4410, e.code

                pc.send_text("ENC_PAIR_CLAIM")
                assert ps.receive_text() == "ENC_PAIR_CLAIM"
                ps.send_text("ENC_PAIR_GRANT")
                assert pc.receive_text() == "ENC_PAIR_GRANT"

        # 5. enforce_non_loopback_secrets rejects default, empty, placeholder, and non-64-hex hashes
        prev_allow = os.environ.pop("TONE_ALLOW_DEV_TOKENS", None)
        orig_hash = relay.PHONE_TOKEN_SHA256
        orig_web = relay.WEB_TOKEN
        valid_hash = hashlib.sha256(b"prod-phone-secret-token").hexdigest()
        valid_web = "prod-client-secret-token-0123456789"
        try:
            for host in ("0.0.0.0", "127.0.0.1"):
                # Valid WEB_TOKEN + bad PHONE_TOKEN_SHA256 -> must fail
                relay.WEB_TOKEN = valid_web
                for bad_hash in (
                    orig_hash,
                    "",
                    hashlib.sha256(b"").hexdigest(),
                    "replace_with_64_char_sha256_hex",
                    "not-a-sha256-raw-token",
                    "g" * 64,
                ):
                    relay.PHONE_TOKEN_SHA256 = bad_hash
                    try:
                        relay.enforce_non_loopback_secrets(host)
                        raise AssertionError(f"Should refuse {host} with hash={bad_hash!r}")
                    except SystemExit:
                        pass

                # Valid PHONE_TOKEN_SHA256 + bad WEB_TOKEN -> must fail
                relay.PHONE_TOKEN_SHA256 = valid_hash
                for bad_web in (
                    "",
                    "   ",
                    "dev-web-token",
                    "replace_with_random_client_token",
                ):
                    relay.WEB_TOKEN = bad_web
                    try:
                        relay.enforce_non_loopback_secrets(host)
                        raise AssertionError(f"Should refuse {host} with web_token={bad_web!r}")
                    except SystemExit:
                        pass

                # Valid pair -> must succeed without raising SystemExit
                relay.PHONE_TOKEN_SHA256 = valid_hash
                relay.WEB_TOKEN = valid_web
                relay.enforce_non_loopback_secrets(host)
        finally:
            relay.PHONE_TOKEN_SHA256 = orig_hash
            relay.WEB_TOKEN = orig_web
            if prev_allow is not None:
                os.environ["TONE_ALLOW_DEV_TOKENS"] = prev_allow

        # 6. generate_ice_servers HMAC format, case-insensitive STUN/STUNS, and empty fallback
        orig_urls = relay.COTURN_URLS
        orig_secret = relay.COTURN_SECRET
        try:
            relay.COTURN_URLS = ["STUN:stun.example.com:3478", "stuns:stuns.example.com:5349", "turns:turn.example.com:5349"]
            relay.COTURN_SECRET = "test-coturn-secret"
            ice = relay.generate_ice_servers("client")
            assert len(ice) == 2, ice
            assert ice[0] == {"urls": ["STUN:stun.example.com:3478", "stuns:stuns.example.com:5349"]}
            turn = ice[1]
            assert turn["urls"] == ["turns:turn.example.com:5349"]
            assert turn["username"].endswith(":client")
            expected_cred = base64.b64encode(
                hmac.new(b"test-coturn-secret", turn["username"].encode(), hashlib.sha1).digest()
            ).decode()
            assert turn["credential"] == expected_cred

            # Empty COTURN_URLS falls back to default Google STUN
            relay.COTURN_URLS = []
            relay.COTURN_SECRET = ""
            fallback_ice = relay.generate_ice_servers("client")
            assert fallback_ice == [{"urls": ["stun:stun.l.google.com:19302"]}], fallback_ice
        finally:
            relay.COTURN_URLS = orig_urls
            relay.COTURN_SECRET = orig_secret

        # 7. Phone replacement closes previous phone socket with code 4000 and reason "replaced"
        with c.websocket_connect("/ws/bridge/phone", headers=ph) as pw1:
            pw1.receive_json()
            with c.websocket_connect("/ws/bridge/phone", headers=ph) as pw2:
                pw2.receive_json()
                try:
                    pw1.receive_text()
                    raise AssertionError("Old phone socket should be closed on replacement")
                except WebSocketDisconnect as e:
                    assert e.code == 4000, e.code
                    assert e.reason == "replaced", e.reason

        # 8. Oversized main and pair frames are dropped without breaking the connection
        with c.websocket_connect("/ws/bridge/phone", headers=ph) as pw:
            pw.receive_json()
            with c.websocket_connect("/ws/bridge/web", headers=wh) as w1:
                w1.receive_json()
                pw.receive_json()
                pw.send_text("X" * (relay.MAX_WS_MSG_BYTES + 1))
                pw.send_text("v1:AFTER_OVERSIZE==")
                assert w1.receive_text() == "v1:AFTER_OVERSIZE=="

        pair_room2 = "abcdef0123456789abcdef0123456789"
        with c.websocket_connect(f"/ws/bridge/pair?room={pair_room2}&role=server", headers=ph) as ps:
            with c.websocket_connect(f"/ws/bridge/pair?room={pair_room2}&role=client") as pc:
                pc.send_text("Y" * (relay.MAX_PAIR_MSG_BYTES + 1))
                pc.send_text("PAIR_OK_AFTER_OVERSIZE")
                assert ps.receive_text() == "PAIR_OK_AFTER_OVERSIZE"

        # 9. PairSession uses monotonic clock expiry and rejects expired client attach
        orig_ttl = relay.PAIR_TTL_S
        try:
            relay.PAIR_TTL_S = 1
            pair_room3 = "11112222333344445555666677778888"
            with c.websocket_connect(f"/ws/bridge/pair?room={pair_room3}&role=server", headers=ph) as ps:
                assert relay.hub.pair_session is not None
                relay.hub.pair_session.expires_at = relay.time.monotonic() - 0.1
                try:
                    with c.websocket_connect(f"/ws/bridge/pair?room={pair_room3}&role=client") as ws:
                        ws.receive_text()
                    raise AssertionError("Expired pair room should reject client")
                except WebSocketDisconnect as e:
                    assert e.code == 4410, e.code
        finally:
            relay.PAIR_TTL_S = orig_ttl

        # 10. Slow-client queue overflow evicts slow client without blocking healthy client
        import asyncio

        class _DummyWs:
            def __init__(self) -> None:
                self.closed: list[tuple[int, str]] = []

            async def close(self, code: int = 1000, reason: str = "") -> None:
                self.closed.append((code, reason))

        async def _verify_slow_eviction() -> None:
            test_hub = relay.RelayHub()
            slow_ws = _DummyWs()
            fast_ws = _DummyWs()
            slow_entry = relay.ClientConn(cid="slow", ws=slow_ws, queue=asyncio.Queue(maxsize=2))
            fast_entry = relay.ClientConn(cid="fast", ws=fast_ws, queue=asyncio.Queue(maxsize=4))
            test_hub.clients["slow"] = slow_entry
            test_hub.clients["fast"] = fast_entry
            for idx in range(3):
                await test_hub.broadcast_clients_raw(f"v1:MSG_{idx}==")
            if test_hub._bg_tasks:
                await asyncio.gather(*list(test_hub._bg_tasks))
            assert "slow" not in test_hub.clients
            assert "fast" in test_hub.clients
            assert fast_entry.queue.qsize() == 3
            assert slow_ws.closed and slow_ws.closed[0][0] == 1008

        asyncio.run(_verify_slow_eviction())

        # 11. Authenticated GET /status (401 unauthorized, 200 offline/online, Cache-Control: no-store)
        r_unauth = c.get("/status")
        assert r_unauth.status_code == 401, r_unauth.status_code
        assert r_unauth.headers.get("cache-control") == "no-store"

        r_bad = c.get("/status", headers={"X-Web-Token": "wrong"})
        assert r_bad.status_code == 401, r_bad.status_code

        r_off_web = c.get("/status", headers=wh)
        assert r_off_web.status_code == 200, r_off_web.status_code
        assert r_off_web.headers.get("cache-control") == "no-store"
        assert r_off_web.json() == {
            "ok": True,
            "mode": "vps-e2e-relay",
            "auth": True,
            "phone_online": False,
        }, r_off_web.json()

        r_off_phone = c.get("/status", headers=ph)
        assert r_off_phone.status_code == 200, r_off_phone.status_code
        assert r_off_phone.json()["phone_online"] is False

        with c.websocket_connect("/ws/bridge/phone", headers=ph) as pw:
            pw.receive_json()
            r_on_bearer = c.get("/status", headers={"Authorization": f"Bearer {relay.WEB_TOKEN}"})
            assert r_on_bearer.status_code == 200, r_on_bearer.status_code
            assert r_on_bearer.headers.get("cache-control") == "no-store"
            assert r_on_bearer.json() == {
                "ok": True,
                "mode": "vps-e2e-relay",
                "auth": True,
                "phone_online": True,
            }, r_on_bearer.json()

        # 12. MAX_CLIENTS rejects excess client with close code 4029
        orig_max_clients = relay.MAX_CLIENTS
        try:
            relay.MAX_CLIENTS = 2
            with c.websocket_connect("/ws/bridge/web", headers=wh) as w1:
                w1.receive_json()
                with c.websocket_connect("/ws/bridge/web", headers=wh) as w2:
                    w2.receive_json()
                    try:
                        with c.websocket_connect("/ws/bridge/web", headers=wh) as w3:
                            w3.receive_text()
                        raise AssertionError("Should reject client above MAX_CLIENTS")
                    except WebSocketDisconnect as e:
                        assert e.code == 4029, e.code
        finally:
            relay.MAX_CLIENTS = orig_max_clients

    print("ALL TONE RELAY SMOKE TESTS PASSED!")


def test_relay_smoke() -> None:
    main()


if __name__ == "__main__":
    main()
