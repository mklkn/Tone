# Security Policy & Threat Model — Tone (`mklkn/tone-remote-sim`)

Tone is a self-hosted, zero-backend Remote SIM bridge between **two Android devices owned by the same user**. Because it handles sensitive telecom data (GSM voice calls, banking SMS/OTP codes, and USSD), its architecture enforces **physical two-phone privilege separation**, **mandatory end-to-end encryption across every relay transport**, and **full source auditability**.

---

## 1. Two-Phone Privilege Separation (Why Your Daily Phone Stays Safe)

Tone deliberately splits responsibilities across **two separate physical phones**:

| Role | Device | Root Required? | Sandboxing & Recommended Hygiene |
|---|---|---|---|
| **Tone Client** (`tone-client.apk`) | Your everyday main smartphone (Android 10–15) | **No (0 root)** | Runs strictly inside the standard unrooted Android app sandbox. Cannot read other apps, banking apps, or OS files. |
| **Tone Server** (`tone-server-privapp-*.zip`) | A dedicated spare Android phone left at home (Android 10–15) | **Yes (Magisk priv-app)** | Treated as a single-purpose SIM appliance holding your SIM card(s). **Do not install banking apps, personal messengers, or primary accounts on the spare server phone.** |

---

## 2. Exact Scope of Magisk `priv-app` and `su` on Tone Server

### Why Magisk is required on the home server phone
Stock Android blocks normal apps from capturing cellular downlink audio (`VOICE_DOWNLINK`) and injecting microphone audio into an active cellular uplink (`TYPE_TELEPHONY` / `incall_music`). Tone Server installs as a privileged system app (`/system/priv-app/GsmBridge`) with a strictly minimal AOSP permission whitelist (`magisk-module/system/etc/permissions/privapp-permissions-gsmbridge.xml`):

- `CAPTURE_AUDIO_OUTPUT` — capture remote caller voice from the modem downlink
- `MODIFY_AUDIO_ROUTING` — route client WebRTC audio to the modem uplink (`TELEPHONY_TX`)
- `CONTROL_INCALL_EXPERIENCE`, `MODIFY_PHONE_STATE`, `CALL_PRIVILEGED`, `READ_PRIVILEGED_PHONE_STATE` — answer, dial, hold, mute, and read SIM metadata cleanly via Android Telecom (`InCallService`)

### Complete inventory of `su` (`RootHelper.exec`) operations
Tone contains **zero** Xposed/LSPosed/Frida hooks, **zero** kernel exploits, **zero** access to other apps' `/data/data/*` directories, and **zero** telemetry/analytics SDKs (no Firebase, Crashlytics, or ad libraries).

In the entire `android-app/` codebase, `su` is invoked only for:
1. **Battery charge protection (default 60–80%):** writing to OEM kernel `sysfs`/`proc` charger switches (`/proc/mtk_battery_cmd/*`, `/sys/class/power_supply/*`, or Magisk ACC) so a phone plugged in 24/7 does not swell.
2. **Read-only audio diagnostics:** inspecting `audio_policy` XML and `dumpsys media.audio_policy` / `audio` / `media.audio_flinger` during the optional Audio Compatibility Wizard.
3. **Optional 24/7 stability helpers (explicitly toggled by the user):** disabling OEM background killers (e.g., MIUI PowerKeeper / Huawei PowerGenie), restarting Tailscale or Tone Server (guarded by device Biometric / PIN on Tone Client), and installing verified OTA updates (`pm install` only after verifying `SHA-256`, `packageName`, and `v1+v2` signing certificate match).
4. **Biometric / PIN-locked Server Terminal:** disabled unless unlocked interactively with Android BiometricPrompt / device PIN on Tone Client.

---

## 3. Mandatory End-to-End Encryption Across All 4 Transports

Relays are **blind and stateless** — they never see plaintext SMS, OTP codes, contacts, call history, or WebRTC session descriptions:

| Transport Channel | Control, SMS & Signaling Encryption | Voice Media Encryption | What Third Parties Can Observe |
|---|---|---|---|
| **Tailscale P2P** *(Recommended)* | Direct WireGuard E2E (`100.64.0.0/10`) | Direct WebRTC `DTLS-SRTP` (P2P) | Zero content; Tailscale coordination plane sees only standard mesh metadata |
| **Cloudflare Workers + TURN** | Client ↔ Server **E2E `AES-256-GCM`** inside TLS | WebRTC **`DTLS-SRTP` E2E** (TURN relays encrypted UDP only) | Only your own Cloudflare account sees IP/timing; zero plaintext content |
| **Self-Hosted VPS Relay** | Client ↔ Server **E2E `AES-256-GCM`** inside TLS | WebRTC **`DTLS-SRTP` E2E** (optional self-hosted coturn) | Zero third parties; VPS relay never holds E2E decryption keys |
| **Tone Relay (MQTT + E2E)** | Client ↔ Server **E2E `AES-256-GCM`** + 128-bit hashed topic | WebRTC **`DTLS-SRTP` E2E** (requires TURN profile) | Public test broker (`emqx`/`hivemq`) sees IP addresses & packet timing only; **zero plaintext SMS/OTP/voice**, no SLA |

### Protocol hardening details
- **AEAD framing (`shared/ru/gsmbridge/shared/MqttE2e.kt`):** `AES-256-GCM` with directional Associated Data (`c2s` / `s2c` preventing reflection attacks), `±5 min` timestamp skew checks, and bounded `ReplayGuard`.
- **One-time 5-minute QR pairing (`PairQrShared.kt`):** permanent secrets are **never** embedded inside QR codes. Pairing tokens expire in 5 minutes and are atomically consumed on first claim.
- **On-device secret protection:** `android:allowBackup="false"`, `android:dataExtractionRules` (blocks Google Cloud Backup and D2D transfer), and **Android Keystore (`AES-256-GCM`)** encryption for saved Cloudflare API tokens.
- **Encrypted profile backups (`.tone.json`):** password-protected with `PBKDF2-HMAC-SHA256` (210,000 iterations) + `AES-256-GCM`, or exported without secrets.
- **Hardened OTA verification:** every update checks `SHA-256`, exact `applicationId`, and `v1+v2` signing certificate match against the installed APK (`SharedHelpers.verifyApkMatchesInstalled`); Tailscale HTTP OTA (`8766`) enforces Tailscale CIDR (`100.64.0.0/10`), constant-time Bearer comparison, resolved-IP pinning, and disabled redirects.

---

## 4. Verifying Builds & Compiling from Source

Users who prefer zero trust in prebuilt binaries can inspect the full source code and build/sign their own APKs locally with their own keystore:

1. **Automated public CI verification:** Every push runs automated unit tests (`android-app`, `client-app`, `cf-relay`, `vps-relay`) and compiles both apps from public source via [`.github/workflows/ci.yml`](.github/workflows/ci.yml).
2. **Verify official release checksums & signing certificate:**
   ```bash
   sha256sum tone-client.apk tone-server-privapp-v*.zip
   keytool -printcert -jarfile tone-client.apk
   ```
   Official releases are signed with `CN=Tone Release`.
3. **Self-build from source:** follow the Gradle build instructions in [README.md](README.md#building-from-source--release-signing) using your own `keystore.properties`.

---

## 5. Reporting a Vulnerability

If you discover a security vulnerability in Tone, **please do not open a public issue with exploit details**:

1. Use **GitHub Private Vulnerability Reporting** under this repository's **Security → Advisories → Report a vulnerability** tab (`https://github.com/mklkn/tone-remote-sim/security/advisories/new`).
2. Include affected version(s), component (`android-app`, `client-app`, `shared`, `cf-relay`, or `vps-relay`), reproduction steps, and impact.
3. Confirmed security fixes are prioritized, covered by regression tests, and credited in release notes unless you prefer anonymity.
