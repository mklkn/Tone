# Tone — Hardware Compatibility Matrix

**EN English &nbsp;|&nbsp; [README](README.md) &nbsp;|&nbsp; [Русский](README_RU.md)**

Tone Server uses privileged Android audio routing (`CAPTURE_AUDIO_OUTPUT`, `MODIFY_AUDIO_ROUTING`, `TELEPHONY_TX`) and optional root kernel charge-control nodes (`sysfs`/`proc`). Because Android OEMs customize Audio HAL and battery drivers heavily across chipsets, this community matrix tracks real-world tested device pairs and recommended profiles.

> **Have a different Android phone?** You can submit your results in 2 minutes using Tone Client's built-in PII-free JSON report: **[Submit Hardware Compatibility Report →](https://github.com/mklkn/tone-remote-sim/issues/new?template=hardware-compatibility.yml)**

---

## Verified Server Devices (`Tone Server` — Magisk priv-app)

| Device | SoC | Android / ROM | Magisk | Calls (RX/TX) | Silent Server Mute | 60–80% Charge Limit | SMS / USSD / OTA | Recommended Profile / Notes |
|---|---|---|---|---|---|---|---|---|
| **Xiaomi Redmi Note 8 Pro (`begonia`)** | MediaTek Helio G90T (`mt6785`) | Android 10, MIUI Global `V12.0.2.0.QGGMIXM` | v27.0 | ✅ | ✅ (`MTK_HAL` `DL_Mute`/`UL_Mute`) | ✅ (`en_power_path`, `UA / INVERTED`) | ✅ | Default auto-profile (`RX DOWNLINK 16k`, `TX MEDIA 48k Stereo (AA)`, `Mute MTK HAL`). Dual SIM verified. |

*Tested your Samsung, Google Pixel, OnePlus, Poco, Sony, or LineageOS device? Open a [Hardware Compatibility Report](https://github.com/mklkn/tone-remote-sim/issues/new?template=hardware-compatibility.yml) to add it here!*

---

## Verified Client Devices (`Tone Client` — No Root)

| Device | Android / ROM | Calls & WebRTC | BT / Wired Headsets | SMS & 1-Tap OTP | Cloudflare 1-Tap Deploy | Notes |
|---|---|---|---|---|---|---|
| **Google Pixel 7 Pro** | Android 14 / AOSP | ✅ | ✅ | ✅ | ✅ | Primary daily-driver test device (`HW AEC · HW NS`). |

---

## How to Submit Your Device (Zero PII)

1. In **Tone Client → Settings → Diagnostics**, open **Audio compatibility & tuning** (and/or **Charge limit compatibility**).
2. Tap **Copy report** (`Отчёт JSON`) — the exported JSON contains **no phone numbers, SMS content, IP addresses, or tokens** (only device model, SoC family, Android API level, supported `TELEPHONY_TX` rates, active profile, and anonymized call/charge metrics).
3. Paste the JSON into the **[Hardware Compatibility Report](https://github.com/mklkn/tone-remote-sim/issues/new?template=hardware-compatibility.yml)** form.
