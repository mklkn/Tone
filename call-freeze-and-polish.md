# Call Freeze Deadlock Fix, Charge Resume Safeguard & UI/CF Polish

## Goal
Eliminate the Main-Thread ANR/deadlock when placing or answering calls on `Tone Client`, harden charge-limit resume at ≤60% across MediaTek sysfs nodes, fix drag-card border clipping, add root `package.json` for Cloudflare 1-click deploy, and sanitize token inputs against accidental newlines.

## Tasks

### Stage 1 — Eliminate Main-Thread Deadlock on Call Start (`ClientWebRtc` + `ClientService`)
1. **Move WebRTC off the Main Thread** (`client-app/.../ClientService.kt`, `ClientWebRtc.kt`):
   - Add a dedicated single-thread `rtcExecutor` / `rtcDispatcher` in `ClientService` (matching `BridgeService`'s proven pattern) and serialize `startOffer`, `handleAnswer`, `addIceCandidate`, `setMuted`, `updateIceServers`, `cycleAudioRoute`, `close`, and `release` onto it.
   - In `dial()`, `answerCurrent()`, and `startDiagOutgoingCall()`: update `callSnapshot` and call `openCallScreen()` immediately on the caller thread, then launch `webRtc.startOffer(...)` asynchronously on `rtcDispatcher`.
   - Remove the AB-BA `synchronized(rtcLock)` deadlock in `ClientWebRtc` between native WebRTC Signaling callbacks (`onCreateSuccess` / `onSetSuccess`) and `PeerConnection` / `AudioManager` calls; keep `currentRoute`, `currentDeviceName`, `isBluetoothActive` as lock-free `@Volatile` snapshots for UI rendering.

### Stage 2 — Fix MediaTek Charge Control Polarity, Verification & Multi-Node Resume
2. **Real-current discharge detection & safe polarity learning** (`android-app/.../CallAudioBackend.kt`, `BridgeService.kt`):
   - On MediaTek (`begonia` / `mt6785`), setting `/proc/mtk_battery_cmd/en_power_path = 0` genuinely discharges the battery (`current_now = +317300 uA` = `-317 mA`), while the kernel keeps reporting `BATTERY_STATUS_CHARGING` because USB is physically plugged in.
   - Update `RootHelper.isCurrentDischarging(...)` so a valid `current_now` reading (`abs(currentNowUa) > 50_000`) takes precedence over `BATTERY_STATUS_CHARGING` using the known `chargingCurrentSign` (only trusting `status == CHARGING` when `current_now` is unavailable/near zero).
   - Guard `RootHelper.observeChargingSign(...)` so it NEVER flips `observedChargingSign` while `chargeLimit.paused == true` or on small currents (`< 500 mA`) when `status == CHARGING` (and learn reliably from `BATTERY_STATUS_DISCHARGING` or high-current unpaused charging `>= 500 mA`).
   - Compute `actuallyDischarging` in `BridgeService.buildTelemetry(...)` from real current polarity so `is_charging` (⚡ icon) and `battery_current_ma` sign (`-317 mA` vs `+1600 mA`) are always truthful.
3. **Multi-node resume safeguard at ≤60%** (`android-app/.../ChargeLimitController.kt`, `CallAudioBackend.kt`):
   - Add `RootHelper.restoreAllChargingNodes()` that resets ALL existing charge-gating nodes in one `su` call (`en_power_path=1`, `current_cmd="0 0"`, `input_suspend=0`, `charging_enabled=1`, `bypass_charger=0`, `acc -e`).
   - Invoke `restoreAllChargingNodes()` on resume at `<= 60%`, on disable, and whenever `plugged && batteryPct <= 58 && isDischargingNow()` so a leftover latched node (`en_power_path = 0`) can never drain the server phone below 60%.

### Stage 3 — UI Polish, Token Sanitization & Cloudflare Root `package.json`
3. **Fix drag-card left/right clipping** (`client-app/.../activity_main.xml`, `ConnectionChannelsController.kt`):
   - Set `android:clipChildren="false"` and `android:clipToPadding="false"` on `rvConnChannels` and its parent Connection card `LinearLayout`, and tune drag lift scale to `1.015f` so all 4 rounded borders and elevation shadow remain cleanly visible.
4. **Token input sanitization & local Tailscale hint** (`client-app/.../ConnectionChannelsController.kt`, `ClientPrefs.kt`, `ClientService.kt`, `strings.xml`, `values-ru/strings.xml`):
   - Strip all whitespace/newlines (`Regex("\\s+")`) when saving/connecting tokens and set `isSingleLine = true` on token `EditText`s to prevent `Unexpected char 0x0a in Authorization value` and mismatched MQTT topics.
   - Warn the user clearly if connecting to `Tailscale` when no local `100.64.0.0/10` interface is active on the client device.
5. **Cloudflare 1-click deploy root `package.json`** (`package.json`):
   - Add minimal root `package.json` (`"name": "tone-cf-relay"`, `"private": true`, `"type": "module"`, `"scripts": { "deploy": "wrangler deploy" }`) next to root `wrangler.toml` so Cloudflare's *Clone a repository* check passes cleanly.

### Stage 4 — Verification & Release Build
6. **Tests & packaging**:
   - Add unit tests for token newline sanitization (`ClientLogicTest.kt`) and multi-node ≤58% charge recovery (`DiagEchoAndChargeTest.kt`).
   - Run `node cf-relay/test_worker.mjs`, `gradle testDebugUnitTest assembleRelease --no-daemon` for both `android-app` and `client-app`, and `python magisk-module/pack.py`.
