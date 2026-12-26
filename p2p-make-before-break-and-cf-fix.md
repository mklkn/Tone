# P2P Make-Before-Break, Cloudflare 1-Click Fix & Charge Label Polish

## Goal
Make returning to Tailscale from Tone Relay / Cloudflare / VPS zero-downtime and race-free via a Make-Before-Break verified probe (with zombie-Tailscale auto-recovery), fix the Cloudflare 1-click deploy button (`Invalid repository URL`) using a root `wrangler.toml`, refine the Cloudflare mobile guide, and show `разряд до 60%` honestly when `idle` mode actually discharges the battery.

## Confirmed Decisions
1. **Return to Tailscale:** Option B — **Make-Before-Break** verified P2P probe before dropping the active relay + automatic zombie-Tailscale recovery over the still-live relay; strict single-active transport preserved at rest.
2. **Cloudflare 1-click button:** Option B — root `wrangler.toml` in `mklkn/tone` (`main = "cf-relay/src/index.js"`) with `CF_DEPLOY_URL = https://deploy.workers.cloudflare.com/?url=https://github.com/mklkn/tone`.
3. **Charge status label:** Show `режим: разряд до 60%` whenever a paused `idle` node is actually discharging the battery (while still restoring charging via the exact same `IDLE` sysfs target at ≤60%).

## Tasks

### Stage 1 — Make-Before-Break Tailscale Switch (Server + Client)
1. **Server verified P2P probe & atomic commit** (`android-app/.../BridgeService.kt`, `P2pWsServer.kt`):
   - Add a temporary `probeP2pServer` lifecycle during `transport.switch` → `p2p` while keeping `activeMode` (`mqtt`/`cf`/`vps`) 100% live.
   - If `detectTailscaleIp() == null`, emit `transport.switch_preparing`, wake Tailscale (up to 7s), and reject cleanly if still absent.
   - Bind `probeP2pServer` (`onStart` awaited up to 3.5s) and send `transport.p2p_probe_ready` (`profile_id`, `addr`, `p2p_port`) over the live relay.
   - On authenticated client connect to `probeP2pServer`, send `p2p.probe_ok` directly on that P2P socket.
   - On `transport.p2p_commit` over `probeP2pServer`: atomically promote `probeP2pServer` → `p2pServer`, set `activeMode = "p2p"` & `activeProfileId`, start `updateServer`, disconnect the old relay on a detached uncancellable coroutine (fixing the `delay(250L)` cancellation race completely), and send `phone.welcome` + `phone.telemetry` + queued SMS.
   - On `transport.p2p_probe_retry_wake` (zombie Tailscale: `tun0` IP exists but DERP/WireGuard is dead): keep live relay open, send `transport.switch_preparing`, run `ServerStabilityHelper.triggerTailscaleReconnect(hardRestart = true)`, poll up to 8s for Tailscale IP, and send a second `transport.p2p_probe_ready`.
   - On `transport.p2p_probe_abort` or 25s probe timeout: close `probeP2pServer` cleanly without interrupting the live relay.
2. **Client Make-Before-Break probe & seamless cutover** (`client-app/.../ClientService.kt`, `strings.xml`, `values-ru/strings.xml`):
   - Handle `transport.p2p_probe_ready`: keep current relay connected, wake Client Tailscale (`CONNECT_VPN`), and open a probe WebSocket (`p2pFastHttp`, 4s connect timeout, up to 2 attempts) to the Server's reported `addr`.
   - Wait for `p2p.probe_ok` on the probe socket (never mark P2P online solely on raw TCP `onOpen`).
   - On `p2p.probe_ok`: promote the open probe WebSocket directly into `boundWs`, apply profile, send `transport.p2p_commit` + `pushProfilesToServer` over it, disconnect the old relay cleanly, and show confirmation Toast (`Подключено через Tailscale`).
   - If round 1 probe fails (~8s): send `transport.p2p_probe_retry_wake` over the still-live relay (once) and await round 2 `transport.p2p_probe_ready` (up to 15s).
   - If round 2 fails: send `transport.p2p_probe_abort`, stay 100% online on the current relay, and show a clear error Toast.
   - Preserve backwards compatibility with legacy `transport.switching` servers.

### Stage 2 — Cloudflare 1-Click Deploy Fix & Mobile Guide Update
3. **Root `wrangler.toml` & deploy URL** (`wrangler.toml`, `shared/.../TransportProfile.kt`, `cf-relay/README.md`, `README.md`):
   - Create root `wrangler.toml` pointing `main = "cf-relay/src/index.js"` with the exact same `ToneRelayDO` Durable Object binding and SQLite `v1` migration (leaving `cf-relay/wrangler.toml` intact for local CLI deploys).
   - Update `TransportProfile.CF_DEPLOY_URL` and README deploy buttons to `https://deploy.workers.cloudflare.com/?url=https://github.com/mklkn/tone`.
4. **Mobile Cloudflare guide polish** (`client-app` RU/EN strings, `android-app` RU/EN strings, `cf-relay/README.md`, `README.md`):
   - Document the exact first screen (*«Set up your application → Clone a repository»*: URL is pre-filled, just tap **`Deploy`**) → Connect GitHub / choose repository name & **Private** → **Create and Deploy** → **Settings → Variables and Secrets** (`PHONE_TOKEN`, optional TURN).

### Stage 3 — Honest `разряд до 60%` Label in `idle` Mode
5. **Distinguish sysfs control mode from display discharge status** (`android-app/.../ChargeLimitController.kt`, `BridgeService.kt`):
   - Track the underlying restore control mode (`ChargeControlMode.DISCHARGE` vs `ChargeControlMode.IDLE`) separately from reported discharge state so when an `IDLE` node actually discharges the battery (`isDischargingNow()` or `batteryPct <= 78` while paused), telemetry reports `"discharge"` (`режим: разряд до 60%`) while still restoring charging cleanly via `ChargeControlMode.IDLE` at ≤60%.

### Stage 4 — Verification & Release Packaging
6. **Unit tests, release builds & `dist/`**:
   - Add unit tests for `ChargeLimitController` `idle`-actually-discharging label promotion + restore correctness (`DiagEchoAndChargeTest.kt`), and Make-Before-Break protocol / URL helpers (`BridgeLogicTest.kt`, `ClientLogicTest.kt`).
   - Run `gradle testDebugUnitTest assembleRelease --no-daemon` for `android-app` and `client-app`, `node cf-relay/test_worker.mjs`, and `python magisk-module/pack.py`.
