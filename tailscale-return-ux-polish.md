# Tailscale Return Reliability & Settings UX Polish

## Goal
Make switching back to Tailscale fast and reliable (with automatic server-side Tailscale wake-up and clean fallback), add strict server-confirmed Toasts for server toggles, fix the Cloudflare/VPS UI glitches, add smooth `/product-ui-ux-craft` expand/collapse transitions, and update the Cloudflare deploy guide.

## Confirmed Decisions
1. **Missing Tailscale IP on switch:** Server attempts automatic Tailscale reconnect (~5–8s); if still unavailable, it rejects the switch cleanly and stays online on the current channel.
2. **Server toggle feedback:** `Зарядка до 80%` and `Отключить MIUI PowerKeeper` lock temporarily (`isEnabled = false`, 10s safety timeout) until the server returns the real execution result, then commit/rollback with a Toast.
3. **Accordion & docs:** Keep single-open accordion for the 4 connection methods (`Tailscale`, `Cloudflare`, `Tone Relay`, `VPS`) and sync the updated Cloudflare «Set up your application» guide across Client, Server, `cf-relay/README.md`, and `README.md`.

## Tasks

### Stage 1 — Fast & Reliable Return to Tailscale (Server + Client)
1. **Server pre-bind & Tailscale wake-up** (`android-app/.../BridgeService.kt`):
   - Preserve custom `p2pPort` in `transport.switch`.
   - When switching to `p2p` and `detectTailscaleIp() == null`: send `transport.switch_preparing`, run `ServerStabilityHelper.triggerTailscaleReconnect(hardRestart = false)`, and poll for up to 7s; if still missing, send `transport.switch_rejected` (`no_tailscale_ip`) without dropping the active channel.
   - Pre-bind `P2pWsServer` and await `onStart()` (up to 3s) *before* sending `transport.switching`; close the previous transport ~250ms after sending `transport.switching` (preserving single-active after handoff). If bind fails, send `transport.switch_rejected` (`p2p_bind_failed`) and keep current channel.
2. **Client fast P2P switch & wake-up** (`client-app/.../ClientService.kt`, `strings.xml`, `values-ru/strings.xml`):
   - Handle `transport.switch_preparing` (extend ACK deadline to 15s + status Toast) and `transport.switch_rejected` (cancel pending switch cleanly, stay on current channel, show error Toast).
   - Before connecting `p2p` on `transport.switching`: send `com.tailscale.ipn.CONNECT_VPN` broadcast and reduce `p2p` handoff delay from `650ms` → `150ms` (server is already bound).
   - Use a shallow-cloned `OkHttpClient` (`connectTimeout = 4s`) for `p2p` during managed switch and retry after `800ms` instead of `5s`, giving 3–4 attempts inside the 18s window instead of 1.

### Stage 2 — Strict Server-Confirmed Toggles & Toasts
3. **Server result contract** (`android-app/.../ChargeLimitController.kt`, `BridgeService.kt`):
   - Return structured `ChargeToggleResult(ok, enabled, state, detail)` from `ChargeLimitController.setEnabled(...)`.
   - On `"settings.updated"` for `charge_limit_enabled` / `oem_killer_disabled`: await actual execution, revert `config` flag if `!ok`, push fresh telemetry/settings, and send `"server.action_result"` (`action = "charge_limit" | "oem_killer"`, `ok`, `enabled`, `state`/`name`, `detail`).
4. **Client strict switch locking & Toasts** (`client-app/.../ClientService.kt`, `MainActivity.kt`, `strings.xml`, `values-ru/strings.xml`):
   - Lock `swServerChargeLimit` / `swServerOemKiller` (`isEnabled = false`, 10s safety timeout) while awaiting `"server.action_result"`.
   - On result, unlock and set switch to the server-confirmed value and show a clear localized Toast (`включена (разряд до 60%)` / `(сработает на 80%)` / `(обход USB)` / `выключена` / error; `<OEM> отключён` / `включён` / error).

### Stage 3 — Settings UI Fixes & `/product-ui-ux-craft` Expand Animations
5. **Fix empty `?` circle & `VPS` clipping** (`client-app/.../NonClippingRecyclerView.kt`, `ConnectionChannelsController.kt`, `activity_main.xml`):
   - Add `NonClippingRecyclerView` (`AT_MOST(Int.MAX_VALUE shr 2)`) for `rvConnChannels` so expanding `Cloudflare` (or any row) never hides or clips `VPS`, while keeping `ItemTouchHelper` drag-and-drop working.
   - Clear horizontal padding (`setPadding(0, 0, 0, 0)`, `gravity = Gravity.CENTER`) on both `?` buttons in `Cloudflare` and `VPS`.
6. **Smooth expand/collapse animations & micro-copy** (`shared/.../MotionTokens.kt`, `ConnectionChannelsController.kt`, `MainActivity.kt`, `android-app/.../MainActivity.kt`, `strings.xml`, `values-ru/strings.xml`):
   - Add `MotionTokens.beginExpandTransition(sceneRoot)` (`TransitionSet`: `ChangeBounds` + `Fade`, `240ms`, `EASE_OUT`, disabled under Reduced Motion).
   - Animate single-open channel cards (targeted `PAYLOAD_EXPAND` rebind + chevron `0° ↔ 180°` + smooth scroll-into-view), `Дополнительно (свой брокер / TURN)`, Client `Диагностика` / `Логи`, and Server `Диагностика и лог`.
   - Switch `p2p` and `mqtt` connect buttons from `btn_save_connect` to `btn_connect_channel` (`Подключиться` / `Connect`).
   - Replace `☰` in `conn_drag_hint` (RU & EN) with bold enlarged `=` (`SpannableString`: `BOLD` + `1.35x`) matching 2-bar `ic_drag_handle.xml`.

### Stage 4 — Cloudflare Guide Update («Set up your application»)
7. **Sync full Cloudflare guide** (`client-app` RU/EN strings, `android-app` RU/EN strings, `cf-relay/README.md`, `README.md`):
   - Document step-by-step: Step 1 generate `PHONE_TOKEN` → Step 2 *Deploy to Cloudflare* + *Connect GitHub* → **«Set up your application»** screen (Git account auto-selected, leave Repository name & Worker name `tone-cf-relay` and build/deploy settings as default → *Create and Deploy*) → **Settings → Variables and Secrets** (`PHONE_TOKEN`, optional `TURN_KEY_ID` + `TURN_KEY_API_TOKEN`, no `CLIENT_TOKEN`) → paste Worker URL & verify.

### Stage 5 — Verification & Release Build
8. **Unit tests, release builds & packaging**:
   - Add/update JVM unit tests in `android-app` (`ChargeLimitControllerTest` / `BridgeLogicTest`) and `client-app` (`ClientLogicTest`).
   - Run `gradle testDebugUnitTest assembleRelease --no-daemon` in `android-app` and `client-app`.
   - Run `python magisk-module/pack.py` and verify updated `dist/tone-server-privapp-v1.0.4.zip` and `dist/tone-client.apk`.
