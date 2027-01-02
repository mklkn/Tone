<div align="center">

<img src="assets/screenshots/tone_hero_banner.jpg" width="1280" height="720" alt="Tone — Remote SIM (Android ↔ Android): Tone Server and Tone Client bridged over WebRTC with AES-256-GCM" />

<h1>Tone — Remote SIM for Android (Calls, SMS, OTP &amp; USSD)</h1>

**EN English &nbsp;|&nbsp; 🇷🇺 [Русский](README_RU.md) &nbsp;|&nbsp; 🌐 [Website](https://mklkn.github.io/tone-remote-sim/)**

![Version](https://img.shields.io/badge/release-v1.1.5-0D7E3C)
[![CI](https://github.com/mklkn/tone-remote-sim/actions/workflows/ci.yml/badge.svg)](https://github.com/mklkn/tone-remote-sim/actions/workflows/ci.yml)
![License](https://img.shields.io/badge/license-Source--Available%20(MIT%20%2B%20Commons%20Clause)-182031)
![Server](https://img.shields.io/badge/Tone%20Server-Android%2010%2B%20(Magisk)-182031)
![Client](https://img.shields.io/badge/Tone%20Client-Android%2010%E2%80%9315-182031)

[Why Tone?](#why-tone) · [Interface](#interface) · [Features](#features) · [Which Channel?](#which-channel-should-i-choose) · [Compatibility](COMPATIBILITY.md) · [Quick Start](#quick-start-from-scratch) · [Security](#security-model) · [Build](#building-from-source--release-signing)

</div>

---

> [!IMPORTANT]
> **Source-available — free for personal use with your own SIM cards and devices only** ([MIT + Commons Clause v1.0](LICENSE)). See [Security Policy](SECURITY.md) · [Disclaimer](DISCLAIMER.md) · [Privacy Policy](PRIVACY.md) · [Contributing](CONTRIBUTING.md) · [Third-Party Notices](THIRD_PARTY_NOTICES.md).

**Tone** turns a spare rooted Android phone (**Tone Server**, Magisk priv-app) into your personal self-hosted Remote SIM server for your own SIM cards, and your everyday unrooted Android phone (**Tone Client**) into a full-featured handset for GSM calls, banking 2FA/OTP SMS, USSD, contacts, and call history from anywhere in the world — with zero roaming charges and zero cloud middlemen.

> Application IDs `ru.gsmbridge.app` / `ru.gsmbridge.client` and Magisk module `id=gsmbridge_privapp` are intentionally preserved so existing installs upgrade in place without losing settings or permissions.

### Why Tone?

- **No Asterisk, SIP servers, GoIP boxes, or USB GSM dongles** — just two Android phones (a spare rooted device at home + your unrooted daily phone).
- **10-second setup & 1-tap Cloudflare deploy** — scan 1 one-time QR code for instant E2E SMS & controls, or deploy a personal Cloudflare Worker + 1,000 GB/mo free Realtime TURN right from Tone Client (~4s).
- **Silent 24/7 home server & battery protection** — hardware/AOSP mute keeps the home phone silent during calls, while customizable charge limits (default `60–80%`) protect plugged-in batteries from swelling.
- **End-to-end encrypted & multi-channel failover** — `AES-256-GCM` E2E encryption across 4 transports (**Tailscale P2P**, **Cloudflare Workers + TURN**, **Self-Hosted VPS**, **Tone Relay MQTT**) with automatic priority switching.

| Capability | Tone (Remote SIM) | GoIP / Yeastar Box | Asterisk + `chan_dongle` USB Modem | Cloud SMS Forwarders |
|---|---|---|---|---|
| **Extra hardware** | $0 (spare rooted Android) | $80–$250+ hardware gateway | USB modem + PC / Raspberry Pi | $0 |
| **4G LTE / VoLTE** | ✅ Native phone modem | ⚠️ Expensive VoLTE models only | ❌ Mostly obsolete 2G/3G dongles | N/A |
| **Two-way GSM voice** | ✅ WebRTC Opus + BT headset | ✅ Manual SIP / NAT config | ⚠️ Complex audio & driver setup | ❌ SMS only |
| **Banking 2FA privacy** | ✅ E2E `AES-256-GCM` (0 cloud) | ✅ Self-hosted (manual TLS) | ✅ Self-hosted | ❌ Plaintext on 3rd-party cloud |
| **Setup time** | ~10 s QR + 4 s Cloudflare | Hours of PBX / SIP setup | Hours / days of Linux setup | Minutes |
| **24/7 battery guard** | ✅ Built-in 60–80% limiter | N/A (AC-powered) | N/A (AC-powered) | ❌ Usually none |

### How It Works

<p align="center">
  <img src="assets/screenshots/tone_how_it_works.jpg" width="1280" height="720" alt="How Tone works: spare home Android running Tone Server (Magisk priv-app) ↔ E2E AES-256-GCM encrypted tunnel with auto-failover (Tailscale P2P, Cloudflare + TURN, Self-Hosted VPS, Tone Relay MQTT) ↔ main unrooted Android running Tone Client" />
</p>

> **Path:** Cellular network (SIM 1–4 / eSIM) ↔ **Tone Server** (spare home Android 10+, Magisk priv-app, silent 24/7, 60–80% charge) ↔ **E2E AES-256-GCM** (Tailscale P2P · Cloudflare + TURN · Self-Hosted VPS · Tone Relay MQTT with auto-priority) ↔ **Tone Client** (main Android 10–15, no root).

### Interface

<div align="center">
<img src="assets/screenshots/tone_client_dialer.jpg" width="195" height="396" alt="Tone Client — Dialer & Dual-SIM" />
&nbsp;
<img src="assets/screenshots/tone_client_call.jpg" width="195" height="396" alt="Tone Client — Active Call & Live Metrics" />
&nbsp;
<img src="assets/screenshots/tone_client_sms.jpg" width="195" height="396" alt="Tone Client — SMS & OTP" />
&nbsp;
<img src="assets/screenshots/tone_client_settings.jpg" width="195" height="396" alt="Tone Client — Connection & Auto-Priority" />
</div>

---

### Features

- **Two-way WebRTC GSM calls (Opus FEC/DTX):** Multi-SIM selection (1–4 SIMs / eSIM), full-screen call UI with live expandable network metrics (latency, packet loss, bitrate, route), `Mute`, `Hold`, `DTMF`, automatic **Bluetooth / wired / USB headset** routing, and manual Earpiece / Speaker / Headset toggle.
- **Silent server phone:** "This phone only" mode mutes the ringer, speaker, and physical microphone on the server device (hardware `Set_SpeechCall_DL_Mute`/`UL_Mute` on MediaTek; standard AOSP audio mute on other chipsets).
- **Unified Connection, Auto-Priority & Offline Parallel Race failover:** manage **Tailscale**, **Cloudflare**, **VPS**, and **Tone Relay** in one place; instant local Tailscale VPN loss detection (`TRANSPORT_VPN`, ≤ 2s) skipping dead P2P without toggling it off, 7s priority sweep with `150s` cooldown, server-side **Offline Parallel Race** (triggers after 6s offline / 0s on server Tailscale drop, collapses after 3 min), and authenticated Cloudflare `GET /status` probes.
- **Shared TURN profiles with Auto-Priority (Top-2):** built-in **Cloudflare Realtime TURN** (up to 1,000 GB/mo free with usage bar) and custom TURN profiles (monthly GB limits & reset day) are shared across Cloudflare and Tone Relay and run with Top-2 parallel failover for reliable 4G/5G calls.
- **Multi-SIM SMS, 2FA/OTP, USSD, contacts & call history:** incoming/outgoing SMS (multipart & alphanumeric senders), one-tap **Copy code** button in notifications and chat, server offline queue, direct long-press multi-select, SIM/missed filters, and contact sync.
- **5-minute one-time QR pairing:** permanent keys are never embedded inside QR codes.
- **Unified Diagnostics & Adaptive Compatibility (any Android pair):**
  - **Connection & audio diagnostics (`Link` | `Audio`):** unified 2-tab sheet combining live transport/TURN/latency/SIM/SMS health checks + test incoming SMS with cross-device audio tuning (`audio_policy` / `TELEPHONY_TX` probe, symptom fixes with 1-tap rollback, and echo test);
  - **Battery Protection (default 60–80%, customizable From/To %):** protects 24/7 plugged-in server batteries from swelling; supports compound MediaTek power-path lock (`current_cmd 0 1` + `en_power_path 0`) and OEM kernel nodes (Qualcomm GKI, Pixel Tensor, Samsung OneUI, OnePlus/OPPO, Huawei, Magisk ACC), runs fast (~4–5s) silent first-enable auto-configuration with live winner adoption, guards 100%-float drift via keep-alive & 2-strike auto-rotation, and self-calibrates `µA`/`mA` & `+/-` polarity.
- **24/7 unattended server management:** first-run setup wizard, one-tap OEM background killer disable (MIUI PowerKeeper, Huawei PowerGenie, ColorOS/OPlus, Vivo ABE, Samsung Adaptive Battery), low-battery (≤ 15%), overheat (≥ 42 °C), and offline (> 5 min) alerts, biometric/PIN-protected Server Terminal, and client/server log viewer.
- **Multi-channel OTA & isolated profiles (`.tone.json`):** built-in **GitHub Releases** auto-updater (`.apk` and Magisk `.zip`) plus manual server OTA over any active channel (Tailscale HTTP `8766`, backpressure-tuned WebRTC DataChannel with **FastCDC binary delta + gzip** and automatic TURN retry, or E2E chunks) verified by `SHA-256` and signing cert (`v1+v2`), plus multiple isolated profiles with encrypted export/import.
- **UI & navigation:** Dark, Light, and System Auto themes, RU/EN language switcher, and floating adaptive-pill navigation bar.

---

### Which Channel Should I Choose?

| Your Scenario | Recommended Channel | Why |
|---|---|---|
| **Try in 10 seconds with zero accounts** | **Tone Relay (MQTT + E2E)** | Default on a fresh server — scan 1 QR code for instant SMS & server controls |
| **4G/5G voice calls without VPN or a VPS** | **Cloudflare Workers + TURN** | 1-tap auto-deploy from Tone Client (~4s), 1,000 GB/mo free TURN, E2E encrypted |
| **Maximum reliability & fast local OTA** | **Tailscale P2P** | Direct private WireGuard tunnel with no relay hop + fast HTTP OTA on port `8766` |

> [!TIP]
> You can enable **multiple channels together** (e.g., **Tailscale** primary + **Cloudflare + TURN** and **Tone Relay** as backups) — **Auto-Priority** switches seamlessly on network changes or VPN drops.

<details>
<summary>Detailed comparison of all 4 transport modes</summary>

| Mode | PC / VPS needed? | Encryption / NAT | Notes |
|---|---|---|---|
| **Tailscale P2P** *(recommended)* | No (Tailscale account) | Direct private WireGuard (`100.64.0.0/10`) | Most reliable direct link; fast local HTTP OTA on port `8766` |
| **Cloudflare Workers + TURN** | **No** (1-tap in-app deploy from Tone Client) | E2E `AES-256-GCM` + Cloudflare Realtime TURN (1,000 GB/mo) | Auto-creates Worker, `PHONE_TOKEN` & TURN via API token; see [cf-relay/README.md](cf-relay/README.md) |
| **Tone Relay (MQTT + E2E)** | **No** (public WSS EMQX / HiveMQ) | E2E `AES-256-GCM` + 128-bit hashed topic | Zero accounts; SMS & controls immediately, voice calls require a TURN profile |
| **Headless VPS Relay** | Yes (Docker / systemd) | E2E `AES-256-GCM` + dynamic TURN (opt. coturn) | No web UI or DB; one-time QR (`/ws/bridge/pair`); see [vps-relay/README.md](vps-relay/README.md) |

</details>

---

### Compatibility & Tested Hardware

- **Tone Server:** **Android 10–15**, `arm64-v8a`, **Root / Magisk** *(required for privileged `CAPTURE_AUDIO_OUTPUT` and `MODIFY_AUDIO_ROUTING` permissions)*.
- **Tone Client:** **Android 10–15**, `arm64-v8a`, **no root required**.

See the full community hardware list in **[COMPATIBILITY.md](COMPATIBILITY.md)** or **[submit your device report](https://github.com/mklkn/tone-remote-sim/issues/new?template=hardware-compatibility.yml)** using the built-in anonymized JSON export!

| Device | SoC | Android / ROM | Magisk | Status |
|---|---|---|---|---|
| **Xiaomi Redmi Note 8 Pro (`begonia`)** | MediaTek Helio G90T (`mt6785`) | Android 10, MIUI Global `V12.0.2.0.QGGMIXM` | v27.0 | ✅ Dual SIM, WebRTC RX/TX, `DL_Mute`/`UL_Mute` (fully silent), 60–80% charge limit, SMS/USSD/OTA |
| **Client devices (Pixel 7 Pro, etc.)** | Various | Android 12–15 | Not needed | ✅ Calls, BT/wired headsets, SMS/OTP, QR, CF auto-deploy, multi-channel OTA |

<details>
<summary>Android 11–15 & non-MediaTek server details</summary>

- `Tone Server` uses `minSdk = 29`, `targetSdk = 29`, `compileSdk = 34` to avoid Android 14/15 background-start restrictions on `phoneCall|microphone` foreground services while keeping exact behavior on Android 10 / MIUI 12.
- Modern APIs (`POST_NOTIFICATIONS`, `READ_PHONE_NUMBERS`, `SmsManager.createForSubscriptionId`, `ConnectivityManager`, `5G`) are handled conditionally by API level.
- **Automatic ROM & chipset detection:** `MIUI/HyperOS`, `OneUI`, `EMUI/MagicOS`, `ColorOS/OxygenOS`, `OriginOS/Funtouch`, `AOSP`; MediaTek HAL `DL_Mute`/`UL_Mute` defaults to on only on MediaTek.
- **Adaptive Compatibility Wizards:** open **Tone Client → Settings → Diagnostics → Connection & audio diagnostics** (`Audio` tab) or **Battery protection** (with fast **Auto-configure charging**) to probe `audio_policy` and kernel charge nodes, switch methods by symptom with 1-tap rollback, and export a PII-free JSON report.
- *Disclaimer:* server operation on live Android 11–15 and non-MediaTek hardware needs community field testing; some OEM ROMs restrict `VOICE_DOWNLINK` capture or `TYPE_TELEPHONY` output.

</details>

---

### Quick Start (from scratch)

#### Step 1 — Install `Tone Server` on the spare rooted phone (Magisk)
1. Download **`tone-server-privapp-vX.Y.Z.zip`** from **[Releases](https://github.com/mklkn/tone-remote-sim/releases/latest)** *(Redmi Note 8 Pro flashing guide in Russian: [docs/EXAMPLE_REDMI_NOTE8PRO_RU.md](docs/EXAMPLE_REDMI_NOTE8PRO_RU.md))*.
2. Open **Magisk → Modules → Install from storage**, select the `.zip`, and reboot.
3. Open **Tone Server**, complete the setup wizard, and verify the green **“✓ Call audio: ready”** badge on the **`Server`** tab.

#### Step 2 — Install `Tone Client` on your main phone (no root)
1. Download and install **`tone-client.apk`** from **[Releases](https://github.com/mklkn/tone-remote-sim/releases/latest)**.
2. Complete the setup wizard (microphone, notifications, Bluetooth, overlays, full-screen calls, unrestricted battery).

#### Step 3 — Connect your phones

> [!TIP]
> On a fresh **Tone Server** install (when Tailscale isn't running yet), **Tone Relay** is selected automatically. Scan **1 QR code** to get encrypted SMS & server control in ~10 seconds — then add **Cloudflare + TURN**, **Tailscale**, or **VPS** in 1 tap from **Tone Client** (Tone Server is provisioned remotely!).

**3A. 10-second start via Tone Relay *(SMS & controls immediately)***
1. On **Tone Server** (**`Server`** tab), tap **Start server** → **Show QR code (5 min)**.
2. On **Tone Client → Settings → Connection**, tap **Scan QR code from Tone Server**.
3. To enable **voice calls**, add **Cloudflare + TURN** (Step 3B) or **Tailscale** (Step 3C), or add a TURN profile under Tone Relay.

> [!WARNING]
> Public MQTT brokers (`broker.emqx.io`, `broker.hivemq.com`) are third-party test sandboxes with no SLA. Even with `AES-256-GCM` E2E encryption, the broker still observes IP addresses and timing metadata. Use Cloudflare Workers, Tailscale, or a self-hosted VPS for regular use and voice calls.

**3B. Cloudflare Workers + TURN *(1-tap deploy from Tone Client — for 4G/5G calls)***
1. Open **Tone Client → Settings → Connection → Cloudflare** → **1. Get Cloudflare API token**.
2. Sign in to a free Cloudflare account (`Workers Scripts: Edit`, `Account Settings: Read`, `Account Analytics: Read`, `Realtime Admin / Realtime: Edit`, and token name `Tone` are pre-filled) → **Continue to summary → Create Token → Copy**.
3. Paste the token into **Tone Client** and tap **2. Deploy & add to backup** (~4s) — Tone Client creates the Worker, `PHONE_TOKEN`, and free TURN (1,000 GB/mo), and pushes the verified config to Tone Server automatically.

<details>
<summary>Alternative CLI deploy via wrangler</summary>

Run `cd cf-relay && npx wrangler deploy` + `npx wrangler secret put PHONE_TOKEN` (plus optional `TURN_KEY_ID` / `TURN_KEY_API_TOKEN`). See [cf-relay/README.md](cf-relay/README.md).

</details>

**3C. Tailscale P2P *(direct link + fast HTTP OTA on port 8766)***
1. Install **Tailscale** on both phones, sign into the same account, and enable VPN (`100.x.x.x`).
2. If already connected (via Tone Relay or Cloudflare): open **Tone Client → Settings → Connection → Tailscale**, leave fields empty, and tap **Verify & save to backup** — Tone Server auto-detects and pushes its `100.x.x.x:8765` address.
3. Or pair directly via QR: select *Tailscale* on **Tone Server** → **Start server** → **Show QR code (5 min)**.

**3D. Self-hosted VPS**
1. Follow the Docker + HTTPS/WSS reverse-proxy setup in [vps-relay/README.md](vps-relay/README.md).
2. Add `https://your-domain` and `PHONE_TOKEN` under **Tone Client → Settings → Connection → VPS** (when already connected) or on **Tone Server → Settings → VPS** and scan the QR.

<details>
<summary>Updates (GitHub Releases / OTA) & Profiles (.tone.json)</summary>

#### Updates
- **`mklkn/tone-remote-sim`** is built into **Tone Client → Settings → Updates** (background check every 12h, supports `.apk` and Magisk `.zip`).
- Both GitHub Releases updates and manual server OTA uploads work across all 4 modes: Tailscale HTTP (`8766`), WebRTC DataChannel (FastCDC binary delta + gzip), or E2E chunk fallback.

#### Profiles, Export & Import (`.tone.json`)
- Open **Tone Client → Settings → Profiles** to manage multiple isolated profiles (separate channels, TURN, settings, theme, language, and dedicated SQLite DB `gsm_client_p_<id>.db`).
- New profiles auto-adopt the connected server's model name (`Redmi Note 8 Pro`, `#1/#2` on duplicates).
- Export encrypts secrets with your password (`AES-256-GCM + PBKDF2-HMAC-SHA256`, 210,000 iterations) or excludes them entirely; import is atomic and can create a new profile or overwrite the active one.

</details>

---

### Security Model

> Full threat model, exact Magisk `priv-app` / `su` permission inventory, and build verification instructions: **[SECURITY.md](SECURITY.md)**.

```mermaid
flowchart LR
  S["Tone Server (Dedicated Spare Phone)<br/>Holds SIMs only · No personal/banking apps<br/>Magisk priv-app for call audio + battery guard"]
  R["Blind Stateless Relay / Tunnel<br/>Tailscale WireGuard · Cloudflare · VPS · MQTT<br/>Zero plaintext access (E2E AES-256-GCM + DTLS-SRTP)"]
  C["Tone Client (Your Daily Phone)<br/>0 Root · Standard Android Sandbox<br/>Safe alongside banking & personal apps"]
  S <-->|"E2E AES-256-GCM + WebRTC DTLS-SRTP"| R <-->|"E2E AES-256-GCM + WebRTC DTLS-SRTP"| C
```

- **Two-phone privilege isolation:** **Tone Client** on your everyday phone requires **zero root** and runs inside the standard Android 10–15 sandbox. **Tone Server** runs on a dedicated spare home phone with no banking or personal apps; Magisk is used solely for AOSP `priv-app` telephony audio routing (`CAPTURE_AUDIO_OUTPUT`, `MODIFY_AUDIO_ROUTING`) and kernel battery charge protection — zero Xposed/Frida hooks, zero reading of other apps, and zero analytics/telemetry SDKs.
- **Mandatory AES-256-GCM E2E encryption & WebRTC DTLS-SRTP** across **all** relay modes (Cloudflare, VPS, and Tone Relay MQTT) with gzip compression, directional AAD (`c2s`/`s2c`), ±5-minute timestamp validation, and `ReplayGuard`. Relays and TURN servers are blind and stateless — they never see plaintext SMS, OTPs, contacts, SDP, or voice audio.
- **One-time 5-minute QR pairing:** permanent keys are never placed inside QR codes and are consumed on first claim.
- **Hardened multi-channel OTA:** Tailscale HTTP (`8766`) enforces Tailscale/loopback CIDR, constant-time Bearer auth, resolved-IP pinning, and disabled redirects; relay OTA uses encrypted WebRTC DTLS/SCTP or E2E chunks. Every path verifies `SHA-256`, `packageName`, and `v1+v2` signing cert match.
- **Biometric / PIN protection:** guards Server Terminal, Tailscale restart, and Tone Server reboot.
- **Local storage:** `android:allowBackup="false"`, `android:dataExtractionRules` (blocks cloud & D2D transfer), and `MODE_PRIVATE` `SharedPreferences` (for reliable unattended `BOOT_COMPLETED` startup). Cloudflare API tokens are stored in **Android Keystore (`AES-256-GCM`)** on-device only.

---

### Building from Source & Release Signing

<details>
<summary>Build instructions (JDK 17, Android SDK 34, Gradle 8.14+) & release signing</summary>

```powershell
$env:ANDROID_HOME = "C:\Android"
Set-Location client-app; gradle testReleaseUnitTest assembleRelease --no-daemon
Set-Location ..\android-app; gradle testReleaseUnitTest assembleRelease --no-daemon
Set-Location ..; python magisk-module/pack.py
node cf-relay/test_worker.mjs
python vps-relay/test_relay.py   # requires fastapi and httpx
```

To sign release builds, create a gitignored `keystore.properties` in the repo root (or set `TONE_KEYSTORE_PATH`, `TONE_KEYSTORE_PASSWORD`, `TONE_KEY_ALIAS`, `TONE_KEY_PASSWORD`). Without a keystore, `assembleRelease` intentionally fails with `GradleException` unless `-PallowDebugReleaseSigning=true` is passed explicitly. **Back up your release keystore safely** — Android blocks in-place upgrades if the signing key changes.

</details>

<details>
<summary>Repository layout</summary>

| Path | Purpose |
|---|---|
| `android-app/` | **Tone Server** (`ru.gsmbridge.app`) — Android 10–15 (Magisk priv-app) |
| `client-app/` | **Tone Client** (`ru.gsmbridge.client`) — Android 10–15 |
| `shared/` | Shared Kotlin modules (14): `MqttE2e`, `SharedHelpers`, `TurnProbe`, `TurnProfile`, `TransportProfile`, `ChannelProbes`, `ApkDeltaCodec`, `PairQrShared`, `AudioCompat`, `ChargeCompat`, `FluidNavBar`, `MotionTokens`, `SetupUi`, `LicensesDialog` |
| `magisk-module/` | Magisk module template, `pack.py`, `service.sh` & `privapp-permissions-gsmbridge.xml` ([README](magisk-module/README.md)) |
| `cf-relay/` | Cloudflare Worker + SQLite DO + Realtime TURN ([README](cf-relay/README.md)) |
| `vps-relay/` | Headless FastAPI + WSS relay ([README](vps-relay/README.md)) |
| `site/` | Static bilingual GitHub Pages site (`robots.txt`, `sitemap.xml`, `llms.txt`, JSON-LD) |
| `assets/` | Vector icons (`assets/icons/`) & screenshots (`assets/screenshots/`) |
| `docs/` | [Redmi Note 8 Pro flashing guide (RU)](docs/EXAMPLE_REDMI_NOTE8PRO_RU.md) |
| `COMPATIBILITY.md` | Community device compatibility matrix & JSON report guide |
| `SECURITY.md` | Security policy, two-phone threat model, exact `priv-app`/`su` scope & build verification |
| `LICENSE` · `DISCLAIMER.md` · `PRIVACY.md` · `CONTRIBUTING.md` · `THIRD_PARTY_NOTICES.md` | [MIT + Commons Clause v1.0](LICENSE) (source-available) & legal docs |

</details>

### Support

If you find **Tone** useful, you can support development with crypto — all addresses are listed in [DONATE.md](DONATE.md).
