# Tone Relay Audio/Stability Fix & Connection Priority UI

## Goal
Fix Tone Relay (E2E) mid-session disconnects, failover phase-lock bouncing, and WebRTC audio pre-connect failures, and add a "Connection priority" (`Приоритет подключений`) dialog under "Save & connect" in Client Settings to reorder and toggle configured backup channels.

## Tasks

- [x] **1. Eliminate MQTT broker split-brain & Doze ping kicks (`shared/ru/gsmbridge/shared/MqttE2e.kt`)**
  - Increase MQTT `keepAliveSec` from `30` to `60` (while sending `PINGREQ` every `20s`, 3× margin against mobile Doze jitter).
  - Stop rotating `brokerIdx` unilaterally on mid-session disconnects (reconnect to the same primary broker `emqx.io` so Client and Server never split onto opposite brokers). Only fall back to `hivemq.com` after 2 consecutive connection-open failures (genuine broker outage), and reset `brokerIdx = 0` on fresh `connect()` / successful open.
  - Verify: Unit tests in `MqttAndQrTest.kt` verify `keepAliveSec = 60`, no broker rotation on mid-session drop, and fallback after 2 open failures.

- [x] **2. Make blind UTC failover split-brain-proof (`shared/ru/gsmbridge/shared/TransportProfile.kt`)**
  - In `FailoverScheduler.pickFailoverProfile()`, respect the user's configured priority order (`enabledProfiles`) on even failover cycles (`cycle % 2 == 0`), and sort by canonical type order (`p2p`, `vps`, `cf`, `mqtt`) on odd cycles (`cycle % 2 == 1`).
  - Even if Client and Server ever end up with inverted priority lists (e.g., `[mqtt, p2p]` vs `[p2p, mqtt]`), they are mathematically guaranteed to converge on the same channel instead of bouncing forever.
  - Verify: Unit test in `BridgeLogicTest.kt` / `ClientLogicTest.kt` proves two peers with opposite lists `[mqtt, p2p]` and `[p2p, mqtt]` meet on the same transport within 1 cycle.

- [x] **3. Fix Tone Relay WebRTC audio pre-connect & ICE servers (`ClientService.kt`, `BridgeService.kt`)**
  - Replace fixed `PRE_CONNECT_TIMEOUT_MS = 4_000L` with mode-aware `preConnectTimeoutMs(mode)`: `5_000L` for `p2p`, `12_000L` for `mqtt`/`cf`/`vps`.
  - Expand default STUN list for `mqtt` on both Client and Server to `stun:stun.cloudflare.com:3478`, `stun:stun.l.google.com:19302`, `stun:stun.sipnet.ru:3478` (plus user custom `turnUrl`/`turnUser`/`turnPass` if set).
  - Fix `BridgeService.defaultIceServers()` to only return `dynamicIceServers` when `activeMode == "cf" || activeMode == "vps"` (never stale VPS/CF ICE servers when on `mqtt`).
  - Verify: Unit test for `ClientLogic.preConnectTimeoutMs(mode)` and ICE server selection.

- [x] **4. Add «Приоритет подключений» button and styled priority dialog in Client**
  - Files: `client-app/app/src/main/res/layout/activity_main.xml`, `ClientDialogs.kt`, `MainActivity.kt`, `values/strings.xml`, `values-ru/strings.xml`
  - Add an `OutlinedButton` (`btnConnPriority` — «Приоритет подключений» / «Connection priority») directly beneath `btnConnect` («Сохранить и подключиться»).
  - Implement `ClientDialogs.showConnectionPriorityDialog(...)` in Tone's card/surface style showing only configured profiles (`isValidForClient()`):
    - Numbered priority badge (`1 · Основной`, `2 · Резерв`, `3 · Резерв`),
    - Up/Down (`↑` / `↓`) buttons to reorder,
    - Switch to enable/disable backup participation (keeping at least 1 profile enabled — the primary at position 1 cannot be disabled),
    - Save button that normalizes order, updates `prefs.connectionMode` / `activeProfileId` if primary changed, calls `ClientService.instance?.pushProfilesToServer(updated)` (and `requestManagedSwitch` if primary changed while online), and refreshes Settings UI & backup status line.
  - Verify: Unit tests for priority reordering/toggle helper + visual consistency in light/dark theme.

- [x] **5. Build, test, and package**
  - Run `gradle testDebugUnitTest assembleRelease --no-daemon` in `android-app` and `client-app`.
  - Run `python magisk-module/pack.py` to refresh `dist/tone-server-privapp-v1.0.4.zip` and `dist/tone-client.apk`.

## Done When
- [x] `Tone Relay (E2E)` stays stably connected without broker split-brain or Doze ping drops.
- [x] Blind UTC failover converges even when Client and Server have mismatched priority orders.
- [x] Calls over `Tone Relay (E2E)` use 12s pre-connect timeout, multi-STUN pool, and clean ICE selection.
- [x] «Приоритет подключений» dialog lets the user reorder and toggle configured channels and syncs the priority to Tone Server.
- [x] All unit tests, R8 release builds, and `pack.py` pass with 0 errors.
