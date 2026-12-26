# Priority Drag-and-Drop, Remote Provisioning & Current Sign

## Goal
Upgrade the "Connection priority" dialog with vector arrows, switch left of arrows, and long-press drag-and-drop; add verified remote transport provisioning ("Send to server") for Cloudflare, VPS, Tone Relay, and Tailscale; and normalize battery current sign across devices (`1600 mA` charging, `-70 mA` discharging).

## Tasks

- [x] **1. Upgrade «Приоритет подключений» dialog UI with drag-and-drop & vector chevrons**
  - Files: `client-app/app/src/main/res/drawable/ic_drag_handle.xml`, `ic_chevron_up.xml`, `ic_chevron_down.xml` (new), `client-app/app/src/main/java/ru/gsmbridge/client/ClientDialogs.kt`
  - Replace `ScrollView` + `LinearLayout` rows in `showConnectionPriorityDialog` with `RecyclerView` + `ItemTouchHelper` (drag via long-press on card or immediate drag on `≡` handle, haptic `LONG_PRESS`, subtle `scale=1.02f` & elevation lift while dragging).
  - Row layout left-to-right: `[≡ handle] [Title + «1 · Основной / 2 · Резерв»] [Switch (backup rows only)] [▲][▼ vector buttons]`.
  - Style `▲` / `▼` as clean compact rounded `ImageButton`s (`surface_high` + `outline` stroke, `on_surface` tint, `0.32f` alpha when disabled at edges) with press feedback.
  - Verify: Reordering via drag OR arrows keeps position 0 primary enabled, updates badges immediately, and saves normalized order to prefs + server.

- [x] **2. Add verified remote transport provisioning (`profile.provision` → `profile.provisioned`)**
  - Files: `android-app/app/src/main/java/ru/gsmbridge/app/BridgeService.kt`, `BridgeClients.kt`, `client-app/app/src/main/java/ru/gsmbridge/client/ClientService.kt`, `ClientDialogs.kt`, `MainActivity.kt`, `client-app/app/src/main/res/layout/activity_main.xml`, `strings.xml` (RU + EN)
  - Server (`BridgeService` + `BridgeClients`):
    - Handle `"profile.provision"` (`type`, `addr`, `phone_token`, `p2p_port`, `mqtt_broker`, `turn_url`, `turn_user`, `turn_pass`) WITHOUT dropping the current active connection.
    - For `cf` / `vps`: open a one-shot probe WebSocket (`CfE2eWsClient.probeRelayWelcome(mode, url, phoneToken, timeoutMs = 10_000L)`) to verify credentials and extract `client_token` from `relay.welcome`. Only on success, save the profile + legacy fields on server (`enabled = true`, preserving current primary unless none) and reply `"profile.provisioned"` (`ok=true`, `profile` with `client_token` + `e2e_key = bearerToken`).
    - For `mqtt`: probe broker via `MqttBrokerProbe.probe(broker)`, save `mqttBrokerUrl`/`turnUrl`/`turnUser`/`turnPass` on server, reply `"profile.provisioned"` (`ok=true`).
    - For `p2p`: validate port + check `BridgeConfig.detectTailscaleIp()`, save `p2pPort` & profile, reply `"profile.provisioned"` (`ok=true`, `addr="$ip:$port"`, `e2e_key`).
  - Client (`activity_main.xml`, `MainActivity`, `ClientDialogs`, `ClientService`):
    - Add `btnPushToServer` («Передать на сервер» / «Send to server») below `btnConnect` (visible only when `ClientService.phoneOnline`).
    - For `cf` / `vps`: open a clean dialog prefilled with URL from form + `PHONE_TOKEN` field; sending shows progress toast and waits for `"profile.provisioned"`. On success, Client auto-fills `cfWorkerUrl`/`cfClientToken`/`cfE2eKey` (or VPS equivalents), saves profile as a ready backup (without breaking current connection), refreshes UI, and shows confirmation Toast.
    - For `mqtt` / `p2p`: immediately sends current form values (`Broker/TURN` or `port`) for server verification & save.
    - Also if user taps «Сохранить и подключиться» on unconfigured `cf`/`vps` while server is online, open the same «Передать на сервер» dialog instead of forcing a QR scan.
  - Verify: Unit tests for `profile.provision` payload validation and client merge logic.

- [x] **3. Normalize battery current sign across devices (`1600 mA` charging, `-70 mA` discharging)**
  - Files: `shared/ru/gsmbridge/shared/SharedHelpers.kt`, `client-app/app/src/main/java/ru/gsmbridge/client/MainActivity.kt`, `android-app/app/src/main/java/ru/gsmbridge/app/MainActivity.kt`, unit tests
  - Add pure helper `SharedHelpers.normalizeBatteryCurrentMa(rawMa: Int, isCharging: Boolean, isDischarging: Boolean): Int`:
    - When `isCharging` → `+abs(rawMa)` (e.g. `1600`)
    - When `isDischarging` → `-abs(rawMa)` (e.g. `-70`)
    - Otherwise (idle/bypass) → `rawMa`
  - Apply in both Client (`refreshServerChargeLimitSwitch`) and Server (`refreshStatus`) charge-mode display so Redmi/MediaTek inverted HAL signs display cleanly (`заряд до 80% (1600 mA)` / `разряд до 60% (-70 mA)`).
  - Verify: Unit tests in `BridgeLogicTest.kt` / `ClientLogicTest.kt` cover MediaTek-inverted and standard HAL values for charging, discharging, and idle.

- [x] **4. Build, test, and package**
  - Run `gradle testDebugUnitTest assembleRelease --no-daemon` in `android-app` and `client-app`.
  - Run `python magisk-module/pack.py` to refresh `dist/tone-server-privapp-v1.0.4.zip` and `dist/tone-client.apk`.

## Done When
- [x] «Приоритет подключений» has `[≡] [Title] [Switch] [▲][▼]` layout with crisp vector chevrons and smooth long-press drag-and-drop.
- [x] «Передать на сервер» verifies Cloudflare/VPS/Tone Relay/Tailscale on the server without dropping the active link, auto-populates `CLIENT_TOKEN` + `E2E_KEY` in Client, and adds the channel to «Приоритет подключений».
- [x] Battery current shows positive while charging (`1600 mA`) and negative while discharging (`-70 mA`) on both apps.
- [x] All unit tests, R8 release builds, and `pack.py` pass with 0 errors.
