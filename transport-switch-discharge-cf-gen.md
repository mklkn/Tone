# Reliable Transport Switch, MediaTek Discharge Fix & Relay Provision UX

## Goal
Fix Tone Relay drops, blind transport switching, stale callback races, backup toggle resets, phantom Tailscale profile for non-Tailscale users, server pre-connect leaks, QR error freeze, MediaTek battery polarity & stuck-idle bugs, and upgrade Client relay provisioning + Toast feedback — keeping a clean single-active transport architecture for all users.

## Tasks
- [ ] Task 1: Fix bidirectional liveness, MQTT socket stall, stale callback races & server pre-connect TTL (`android-app/.../BridgeService.kt`, `client-app/.../ClientService.kt`, `shared/.../MqttE2e.kt`):
  - Handle `"ping"` → reply `"pong"` in `BridgeService.handlePeerMessage` for all transports (`mqtt`, `cf`, `vps`, `p2p`).
  - In `MqttE2eClient`, ping every 15s with 35s timeout and force immediate reconnect when `socket.send(PINGREQ)` returns `false`.
  - Guard `onMessage` / `onControl` / `onStateChange` callbacks with instance identity checks (`mqttClient === c`, `relayClient === c`) on both Server and Client so late close events from a replaced transport never clobber `connected` / `phoneOnline` / `pcOnline`.
  - Avoid tearing down an already-connected `mqttClient` in `ClientService.connect()` when `cfgKey` is unchanged (`existing.isConnected`), and add a 15s server-side TTL (`preConnectExpireJob`) for `pendingPreConnect` / `diagEcho` in `BridgeService.kt` so lost `call.preconnect_cancel` packets can never trigger ghost dials or leak WebRTC.
  → Verify: unit tests in `MqttAndQrTest.kt` / `BridgeLogicTest.kt`.
- [ ] Task 2: Fix managed transport switching, non-Tailscale profile hygiene, backup toggle persistence, TURN sync & Toast feedback (`android-app/.../BridgeService.kt`, `BridgeConfig.kt`, `magisk-module/service.sh`, `client-app/.../ClientService.kt`, `MainActivity.kt`, `ClientPrefs.kt`, `PairClaimer.kt`, `shared/.../TransportProfile.kt`, `values-ru/strings.xml`, `values/strings.xml`):
  - Only auto-seed `"p2p"` in `BridgeConfig.buildProfilesFromLegacyFields()` when `activeType == "p2p" || detectTailscaleIp() != null`; gate `BridgeService` Tailscale watchdog/always-on VPN and `magisk-module/service.sh` so users without Tailscale (or with `p2p` disabled) never get `always_on_vpn_app` forced or failover wasted on P2P.
  - Preserve user's `enabled = false` choice on existing profiles in `TransportProfile.ensureAutoMqttBackup()` and `ClientPrefs.mergeRemoteBackupProfiles()`.
  - Route BOTH `btnConnect` and `btnConnPriority` through safe deferred commit when online: do NOT overwrite `connectionMode` / `activeProfileId` / primary priority until server confirms the switch.
  - Wait up to 4.5s for server `transport.switching` ACK (1 retry at 1.5s) instead of jumping blind at 1.2s; deduplicate repeated `transport.switch` on Server; use 400ms Server flush delay and 650ms Client post-ACK connect delay; guard `applyPhoneOnline(true)` so `transport.confirm` only fires when `activeProfileId == pendingSwitchTargetProfile?.id`.
  - Apply updated TURN/broker fields to `config` inside Server's `profiles.sync`, and skip `probeRelayWelcome` in `handleProfileProvision` if the exact same `cf`/`vps` URL + `PHONE_TOKEN` is already live (`activeRelayClientToken.isNotBlank()`).
  - Propagate rotated `bearerToken` into `e2eKey` across all saved Server profiles (`android-app/MainActivity.kt`) so failover never restores a revoked key, and add `ACTION_RELOAD_TRANSPORT` in `BridgeService.onStartCommand` so `startOrRestartService()` can never be skipped by Android coalescing `stopService` + `startForegroundService`.
  - Fix missing `done.countDown()` in `PairClaimer.kt` `onClosed` / `onFailure` so QR pairing errors surface immediately instead of stalling 18s.
  - Emit Toast notices (also drained in `MainActivity.onResume()`) for switch start, confirmation (`Подключено через …`), ACK timeout (`Сервер не ответил на переключение — остался на …`), rollback (`Не удалось подключиться к … — возврат на …`), server actions, and provisioning results.
  - Add honest RU/EN note under `Tone Relay (E2E)` that LTE calls require a TURN server in «Дополнительно».
  → Verify: unit tests for switch ACK/timeout/premature-confirm/rollback, `ensureAutoMqttBackup` disabled preservation, non-Tailscale profile seeding, and RU/EN strings check.
- [ ] Task 3: Fix MediaTek battery polarity, stuck-`idle` recovery & node revert (`android-app/.../CallAudioBackend.kt`, `ChargeLimitController.kt`, `BridgeService.kt`, `shared/.../SharedHelpers.kt`, `client-app/.../MainActivity.kt`):
  - Track HAL charging polarity (`chargingCurrentSign`, auto-learned while `BATTERY_STATUS_CHARGING`, defaulting to `-1` on MediaTek HAL / `+1` elsewhere), add pure testable `RootHelper.isCurrentDischarging(...)`, and apply polarity-aware sign normalization in `BridgeService` even in `idle` mode.
  - In `ChargeLimitController`: revert any rejected `DISCHARGE` target (`setCharging(true, ..., disTarget, DISCHARGE)`) before falling back to `IDLE` so resuming charge at 60% can never be blocked by a leftover node.
  - In `ChargeLimitController`: auto-upgrade a previously persisted `paused=true, mode="idle"` at `65..80%` once per boot (when `ineffectiveDischargeTargets.isEmpty()`) into true `discharge` so Redmi exits stuck `обход USB` immediately after updating.
  - In `android-app/MainActivity.kt`: when turning off charge limit while `BridgeService` is stopped, restore `ChargeControlMode.DISCHARGE` (using `lastChargeTargetState`) before `IDLE` and reset persisted paused/mode state.
  → Verify: unit tests in `DiagEchoAndChargeTest.kt` and `BridgeLogicTest.kt` covering MediaTek polarity, node revert on fallback, and idle→discharge upgrade at 79%.
- [ ] Task 4: Upgrade Client relay provisioning & copy (`client-app/.../ClientDialogs.kt`, `values-ru/strings.xml`, `values/strings.xml`):
  - Rename `btn_push_to_server` to «Проверить / Передать на сервер» (`Verify / Send to server`).
  - Add **«Сгенерировать»** (32-byte `SecureRandom` hex `PHONE_TOKEN` + copy to clipboard + Toast) and **«?»** step-by-step setup guide dialog inside `showRelayProvisionDialog()`.
  - Clarify `server_uptime_fmt` as `Tone Server: %1$s · Android сервера: %2$s` (`Tone Server: %1$s · Server OS: %2$s`).
  - Fix `TerminalActivity` getting permanently stuck in «Выполняется…» when the server disconnects or when the app is backgrounded while a command exits.
  → Verify: build & inspect RU/EN strings.
- [ ] Task 5: Full verification & package builds (`android-app` and `client-app` `testDebugUnitTest assembleRelease`, `python magisk-module/pack.py`). → Verify: all unit tests + `lintVitalRelease` + R8 pass; updated `dist/tone-server-privapp-v1.0.4.zip` and `dist/tone-client.apk` produced.

## Done When
- [ ] Single-active transport architecture preserved cleanly; users without Tailscale never get phantom P2P profiles, watchdog restarts, or forced `always_on_vpn_app`.
- [ ] Tone Relay stays stable (`ping`/`pong` + fast stalled-socket recovery + stale callback guards + no unnecessary MQTT reconnects); backup toggles stay disabled when turned off; switching waits for server ACK and shows clear Toast feedback; server pre-connect auto-expires at 15s; QR errors report immediately.
- [ ] MediaTek Redmi auto-upgrades out of stuck `обход USB` at 79% into true `разряд до 60% (-XXX mA)` and cleanly reverts sysfs nodes on fallback.
- [ ] Client Cloudflare/VPS dialog can generate+copy `PHONE_TOKEN`, shows `?` instructions, never kicks an already-active Worker session during re-check, and button reads «Проверить / Передать на сервер».
- [ ] All unit tests and release builds pass cleanly.
