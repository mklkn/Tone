"""Smoke test for headless Tone Relay."""

from fastapi.testclient import TestClient
from starlette.websockets import WebSocketDisconnect

import relay


def main() -> None:
    with TestClient(relay.app) as c:
        h = c.get("/healthz").json()
        assert h == {"ok": True, "phone_online": False, "clients": 0}, h

        # Reject invalid tokens
        for path, hdr in [
            ("/ws/bridge/phone", {"Authorization": "Bearer wrong"}),
            ("/ws/bridge/web", {"X-Web-Token": "wrong"}),
        ]:
            try:
                with c.websocket_connect(path, headers=hdr) as ws:
                    ws.receive_text()
                raise AssertionError(f"Should reject {path}")
            except WebSocketDisconnect as e:
                assert e.code == 4401

        # Reject query-param token
        try:
            with c.websocket_connect(f"/ws/bridge/web?token={relay.WEB_TOKEN}") as ws:
                ws.receive_text()
            raise AssertionError("Should reject query token")
        except WebSocketDisconnect as e:
            assert e.code == 4401

        ph = {"Authorization": f"Bearer {relay.PHONE_TOKEN_PLAIN}"}
        wh = {"X-Web-Token": relay.WEB_TOKEN}

        # Client offline feedback when phone is absent
        with c.websocket_connect("/ws/bridge/web", headers=wh) as ww:
            w0 = ww.receive_json()
            assert w0["type"] == "phone.welcome" and w0["payload"]["phone_online"] is False
            assert w0["payload"]["ice_servers"]
            ww.send_text("{not json")
            ww.send_json({"type": "sms.send", "payload": {"external_id": "s1", "sim_slot": 0, "address": "900", "body": "hi"}})
            assert ww.receive_json()["payload"]["error_text"] == "phone_offline"
            ww.send_json({"type": "call.dial", "payload": {"call_id": "d1", "sim_slot": 0, "remote_number": "+7999"}})
            dial_fail = ww.receive_json()
            assert dial_fail["type"] == "call.state" and dial_fail["payload"]["state"] == "failed"
            ww.send_json({"type": "ping", "payload": {}})
            assert ww.receive_json()["type"] == "pong"

        # Bidirectional relay phone <-> client
        with c.websocket_connect("/ws/bridge/phone", headers=ph) as pw:
            p0 = pw.receive_json()
            assert p0["type"] == "phone.welcome" and p0["payload"]["ice_servers"]
            with c.websocket_connect("/ws/bridge/web", headers=wh) as ww:
                w0 = ww.receive_json()
                assert w0["payload"]["phone_online"] is True
                pres = pw.receive_json()
                assert pres["type"] == "pc.presence" and pres["payload"]["online"] is True

                ww.send_json({"type": "sync.request", "payload": {}})
                assert pw.receive_json()["type"] == "sync.request"

                pw.send_json({"type": "call.incoming", "payload": {"call_id": "c1", "sim_slot": 0, "remote_number": "+7999"}})
                assert ww.receive_json()["payload"]["call_id"] == "c1"

                ww.send_json({"type": "call.mute_phone_mic", "payload": {"call_id": "c1", "muted": True}})
                m = pw.receive_json()
                assert m["type"] == "call.mute_phone_mic" and m["payload"]["muted"] is True

                # Large sync.contacts payload (>100 KiB) must not be dropped silently
                big_contacts = [{"contact_id": f"c{i}", "display_name": "Контакт " * 10 + str(i), "phone_display": f"+7999000{i:04d}"} for i in range(600)]
                pw.send_json({"type": "sync.contacts", "payload": {"items": big_contacts}})
                got_contacts = ww.receive_json()
                assert got_contacts["type"] == "sync.contacts" and len(got_contacts["payload"]["items"]) == 600

        # Non-loopback bind with default or empty tokens must fail even outside __main__
        for bad_hash in (relay.PHONE_TOKEN_SHA256, "", relay.hashlib.sha256(b"").hexdigest()):
            orig_hash = relay.PHONE_TOKEN_SHA256
            try:
                relay.PHONE_TOKEN_SHA256 = bad_hash
                relay.enforce_non_loopback_secrets("0.0.0.0")
                raise AssertionError(f"Should refuse 0.0.0.0 with hash={bad_hash!r}")
            except SystemExit:
                pass
            finally:
                relay.PHONE_TOKEN_SHA256 = orig_hash

    print("ALL TONE RELAY SMOKE TESTS PASSED!")


if __name__ == "__main__":
    main()
