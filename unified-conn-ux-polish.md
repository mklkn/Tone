# Unified Connection Card, Tone Relay Guard, Guided Cloudflare & Final 3 Bug Fixes

## Goal
Close the last 3 remaining edge-case bugs from the full audit, replace the separate Connection + Connection Priority controls with a single drag-to-reorder accordion Connection card (short names: `Tailscale`, `Tone Relay`, `Cloudflare`, `VPS`), add a 3-step guided Cloudflare setup directly on the card (both Client and Server), enforce strict SMS-only guard on `Tone Relay` without TURN, display `Tone Server: <time> · <Phone Model>: <time>` uptime and active transport in the header, make Diagnostics/Logs collapsible, and add a 1-tap connection health check — without removing any functionality or changing the color palette.

## Agreed Decisions
1. **Cloudflare setup:** Built-in **3-step semi-automatic guided wizard** directly accessible in the `Cloudflare` card (1. Generate & copy `PHONE_TOKEN` → 2. Open 1-click *Deploy to Cloudflare* in browser → 3. Paste Worker URL & Verify / Save), keeping manual URL + token entry right alongside it. No Cloudflare API token required.
2. **Tone Relay without TURN:** **Hard block on all calls** (outgoing calls, incoming Answer button, and audio echo diagnostics) — strictly SMS & server management mode until TURN is configured. Incoming call Reject, SMS, USSD, and Server controls continue working normally.
3. **Unified Connection + Priority card:** Remove radio dots, redundant `Активен · Резерв` summary line, `Сохраняется один раз…` hint, and the separate `Приоритет подключений` button/dialog. Dragging any **configured** channel to position #1 immediately triggers safe managed switching (4.5s server ACK + rollback, blocked while a call is active). Unconfigured channels cannot take slot #1 (attempting opens their inline config with a Toast). Tapping a row expands its inline settings accordion (1 row expanded at a time).
4. **Server uptime format:** `Tone Server: %1$s · %2$s: %3$s` using actual server phone `Build.MODEL` from telemetry (e.g., `Tone Server: 2ч · Redmi Note 8 Pro: 5д`, falling back to `Телефон` / `Device` for older servers).
5. **Additional UX polish (all 4 selected):**
   - Show active transport in the Client header (`Онлайн · Tailscale · 78% ♻️`).
   - Collapse Client `Диагностика` and `Логи` sections by default (expand in 1 tap, matching Tone Server).
   - Add 1-tap **«Проверить связь»** (`Check connection`) quick health check in Diagnostics showing channel + RTT/status, TURN readiness, audio priv-app/permissions, and battery/charge-limit status with plain-language cause if calls are blocked.
   - Apply unified short names (`Tailscale`, `Tone Relay`, `Cloudflare`, `VPS`) and the same 3-step Cloudflare guide on **Tone Server** as well.

---

## Tasks

### Phase 1 — Close the Remaining 3 Audit Edge Cases (Wave 1)
- [ ] **Task 1.1 (`vps-relay/relay.py` + `vps-relay/test_relay.py`):** Fix ASGI/Uvicorn `ws.close(code=4400/4401/4410)` before `ws.accept()` by adding a tiny helper `_reject_ws(ws, code, reason)` that calls `await ws.accept()` then `await ws.close(code=code, reason=reason)` so Uvicorn delivers true WebSocket close codes (`4410` expired/used QR, `4401` bad token, `4400` bad params) instead of HTTP `403 Forbidden`. Verify `test_relay.py` stays green.
- [ ] **Task 1.2 (`client-app/.../ClientDb.kt` + `ClientDbTest.kt`):** Fix re-adding a previously deleted remote contact by phone number: in `replaceContacts()`, if an incoming remote contact's `contact_id` is in `deleted_remote_contacts` BUT an active `local:*` placeholder matches its 10-digit tail + `display_name` (meaning the user explicitly re-created it), delete that `contact_id` from `deleted_remote_contacts`, drop the `local:*` placeholder, and accept the synced server contact. Add unit test in `ClientDbTest.kt`.
- [ ] **Task 1.3 (`client-app/.../ClientService.kt` + `ClientDb.kt` + `ClientDbTest.kt`):** Add persistent/bounded offline `sms.mark_read` queue (stored in `ClientDb` table `pending_sms_read` or `ClientPrefs` JSON queue) so reading SMS on Client while Server is offline queues `(ids, sim_slot, address, up_to_ts)` and automatically flushes on reconnect (`applyPhoneOnline(true)`), keeping server system SMS inbox read state in sync. Add unit test.

### Phase 2 — Server Telemetry Model, Unified Short Names & Guided Cloudflare on Server (Wave 2)
- [ ] **Task 2.1 (`android-app/.../BridgeService.kt`, `shared/.../TransportProfile.kt`):**
  - Include `device_model` (`Build.MODEL?.trim().orEmpty()`) and `priv_audio_ready` (`Boolean`, RX+TX priv-app capability check) in `BridgeService.collectTelemetry()` and `phone.welcome`.
  - Update `TransportProfile.displayTitle()` (or add `shortTitle()`): **`Tailscale`**, **`Tone Relay`**, **`Cloudflare`**, **`VPS`** so both Server and Client share clean, identical channel labels across UI, logs, Toasts, and notifications.
- [ ] **Task 2.2 (`android-app/.../res/values*/strings.xml`, `activity_main.xml`, `MainActivity.kt`):**
  - Rename server radio/mode strings to short names (`Tailscale`, `Tone Relay`, `Cloudflare`, `VPS`).
  - Upgrade Server's Cloudflare block into the clear 3-step guided flow right on screen: Step 1 **«Сгенерировать секрет»** → Step 2 **«Открыть Deploy to Cloudflare»** (direct browser launch to `https://deploy.workers.cloudflare.com/?url=https://github.com/mklkn/tone/tree/main/cf-relay` + concise `?` guide) → Step 3 Worker URL + Save & apply.

### Phase 3 — Client Unified Connection + Priority Card, Guided Cloudflare & Tone Relay Hard Guard (Wave 3)
- [ ] **Task 3.1 (Unified Connection + Priority Card — `client-app/.../activity_main.xml`, `MainActivity.kt`, `ClientDialogs.kt`, `ClientAdapters.kt`):**
  - Replace `rgConnMode`, `tvConnBackupStatus`, `settings_conn_hint`, shared `etRedmiAddr`/`etClientToken`, `btnPushToServer`, and `btnConnPriority` inside the Connection card with:
    - Top primary CTA: **«Сканировать QR-код с Tone Server»**
    - Single interactive 4-row `RecyclerView` (`rvConnChannels`, nested scrolling disabled, `ItemTouchHelper` with `parent.requestDisallowInterceptTouchEvent(true)` on drag handle touch so dragging never fights `ScrollView`):
      - Each row: drag handle `≡` (visible/active for configured profiles), short title (`Tailscale` / `Tone Relay` / `Cloudflare` / `VPS`), compact subtitle badge (`Активен`, `Резерв · 85 мс`, `Только SMS (без TURN)`, `Не настроен`, `Выкл`), right-side `MaterialSwitch` (for configured profiles, guarding against disabling the sole active channel), and expand chevron `▾`/`▴`.
      - **Drag-to-reorder:** dragging a configured channel updates failover priority immediately and syncs to Server (`pushProfilesToServer`). Dropping a different configured channel into position #1 (when `callSnapshot.state == "idle"`) automatically enables it and invokes `requestManagedSwitch(target, merged)` (4.5s ACK wait + rollback + Toast). Dragging an unconfigured channel to #1 is snapped back and expands its setup section with a Toast; dragging to #1 during an active call is blocked with a Toast.
      - **Tap to expand (accordion, 1 open at a time):** reveals inline settings for ONLY that channel:
        - `Tailscale`: IP:port + token + «Сохранить и подключиться» + «Проверить / Передать на сервер» (when online on another channel).
        - `Tone Relay`: E2E key + clear status badge (`Только SMS без TURN` vs `Звонки + SMS (TURN)`) + collapsible `Дополнительно (брокер / TURN)` + «Сохранить и подключиться» + «Проверить / Передать на сервер».
        - `Cloudflare`: visible **3-step guided setup** right inside the expanded card (**1. Сгенерировать секрет** → **2. Открыть Deploy to Cloudflare** → **3. URL Worker + PHONE_TOKEN** + **Инструкция ?**), plus **«Проверить / Передать на сервер»** (when online) / **«Подключиться»** (when configured).
        - `VPS`: URL + `PHONE_TOKEN` (with Generate + Guide ?) + **«Проверить / Передать на сервер»** / **«Подключиться»**.
  - Remove now-redundant `showConnectionPriorityDialog` / `showRelayProvisionDialog` clutter if fully superseded inline (keeping clean, minimal helper code per `@clean-code`).
- [ ] **Task 3.2 (Tone Relay Hard Call Guard — `client-app/.../ClientLogic.kt`, `ClientService.kt`, `IncomingCallActivity.kt`, `MainActivity.kt`, `SmsThreadActivity.kt`, `ClientDialogs.kt`):**
  - Add pure helper `ClientLogic.isToneRelayCallBlocked(mode: String, turnUrl: String): Boolean` = `mode == "mqtt" && SharedHelpers.sanitizeTurnUrl(turnUrl) == null`.
  - Enforce in `ClientService.dial()`, `ClientService.answerCurrent()`, `ClientService.startDiagIncomingCall()`, `ClientService.startDiagOutgoingCall()` (return `false` and emit Toast/event with `R.string.toast_tone_relay_no_turn`).
  - In `IncomingCallActivity.kt`: when `isToneRelayCallBlocked` is true while ringing, disable `btnAnswer` (dimmed + hint text `R.string.call_blocked_no_turn`) while keeping `btnHangup` (Reject) active.
  - In `MainActivity.kt`, `SmsThreadActivity.kt`, `ClientDialogs.kt`: surface the exact `toast_tone_relay_no_turn` message when user taps Call / Diagnostic call while on `Tone Relay` without TURN (instead of generic "Server is offline").
- [ ] **Task 3.3 (Header Transport Badge, Model Uptime, Collapsible Engineering Sections & 1-Tap Health Check — `client-app/.../activity_main.xml`, `MainActivity.kt`, `values*/strings.xml`):**
  - Header `tvHeaderStatus`: show `Онлайн · Tailscale · 78% ♻️` (`Online · Tailscale · 78% ♻️`) — active transport name directly visible at a glance.
  - Uptime label: `Tone Server: %1$s · %2$s: %3$s` using `telemetry.optString("device_model")` (fallback `Телефон` / `Device`).
  - Make **«Диагностика»** and **«Логи»** cards in Client Settings collapsible and **collapsed by default** (matching Server's `card_diagnostics`), expanding smoothly in 1 tap.
  - Add **«Проверить связь»** (`Check connection`) button inside Diagnostics: runs an instant (~1–2s) structured check displaying pass/warn/fail lines for:
    1. Active transport + online status + RTT/probe
    2. Voice call readiness (`Tailscale` direct / `Cloudflare`/`VPS` ICE / `Tone Relay` TURN configured vs blocked)
    3. Server audio privileges (`priv_audio_ready` from telemetry)
    4. Server battery, temperature & charge-limit mode (`разряд до 60%` / `заряд до 80%` / `обход USB`)
    5. Client permissions (microphone + notifications)

### Phase 4 — Unit Tests, Full Verification & Release Builds (Wave 4)
- [ ] **Task 4.1:** Add unit tests covering:
  - `ClientLogic.isToneRelayCallBlocked` (empty, invalid, valid `turn:`/`turns:`, non-mqtt modes)
  - `ClientDb` deleted-remote-contact re-add un-tombstoning + offline `pending_sms_read` queue round-trip
  - `TransportProfile.shortTitle()`
  - `BridgeService` telemetry fields & `vps-relay/relay.py` `_reject_ws`
- [ ] **Task 4.2:** Run full verification:
  - `cd android-app; gradle testDebugUnitTest assembleRelease --no-daemon`
  - `cd client-app; gradle testDebugUnitTest assembleRelease --no-daemon`
  - `node cf-relay/test_worker.mjs`
  - `python -m py_compile vps-relay/relay.py vps-relay/test_relay.py`
  - `python magisk-module/pack.py` and verify updated `dist/tone-server-privapp-v1.0.4.zip` + `dist/tone-client.apk`.

---

## Agent Assignments
- **Coordinator / Wave 1:** `vps-relay/relay.py` + `ClientDb.kt` + `ClientService.kt` offline mark-read queue (3 audit edge cases).
- **Worker 1 (Server Engineer):** Phase 2 (`shared/TransportProfile.kt`, `android-app/*`).
- **Worker 2 (Client UI & Guard Engineer):** Phase 3 (`client-app/*` unified connection accordion + drag priority, 3-step Cloudflare, Tone Relay call guard, header badge, model uptime, collapsible Diagnostics/Logs, 1-tap health check).
- **Coordinator / Phase 4:** Cross-module review, unit tests, full R8 builds, `pack.py` verification.

## Verification Checklist (Phase X)
- [ ] All 3 audit edge cases fixed and covered by automated tests.
- [ ] Unified Connection card drags smoothly inside Settings `ScrollView` without scroll conflict; dragging configured channel to #1 triggers ACK-guarded switch (blocked during call); unconfigured channels expand inline instead of breaking link.
- [ ] Cloudflare 3-step guide (Generate → Deploy link → URL + Verify) is directly visible in both Client and Server cards; no hidden token generator.
- [ ] `Tone Relay` without TURN blocks outgoing calls, incoming Answer, and echo tests cleanly while keeping SMS/USSD/Reject working.
- [ ] Header shows active transport + battery badge; uptime shows `Tone Server: X · <Phone Model>: Y`; Diagnostics & Logs start collapsed; 1-tap «Проверить связь» works offline and online.
- [ ] All `android-app` and `client-app` unit tests + `lintVitalRelease` + R8 `assembleRelease` + `cf-relay` smoke tests + `pack.py` pass with 0 failures.
