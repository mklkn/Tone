<div align="center">

<img src="assets/icons/tone_client_logo.svg" width="96" height="96" alt="Tone Client logo" />

# Tone — Remote GSM Bridge (Android ↔ Android)

**🇷🇺 [Русский](#русский) &nbsp;|&nbsp; EN [English](#english)**

![Version](https://img.shields.io/badge/release-v1.0.0-0D7E3C)
![License](https://img.shields.io/badge/license-MIT%20%2B%20Commons%20Clause-blue)
![Server](https://img.shields.io/badge/Tone%20Server-Android%2010%2B%20(Magisk)-182031)
![Client](https://img.shields.io/badge/Tone%20Client-Android%2010%E2%80%9315-182031)

</div>

---

<a id="русский"></a>

## 🇷🇺 Русский

**Tone** превращает второй Android-телефон с root (Magisk) в личный телефонный шлюз (**Tone Server**), а ваш основной смартфон без root (**Tone Client**) — в удалённую трубку для звонков, SMS, USSD, контактов и истории вызовов из любой точки мира.

> Приложения используют `applicationId` `ru.gsmbridge.app` / `ru.gsmbridge.client` и Magisk `id=gsmbridge_privapp` для совместимости при обновлении поверх ранних версий.

### Возможности

- **Двусторонние GSM-звонки по WebRTC (Opus FEC/DTX)** с выбором SIM 1 / SIM 2, полноэкранным окном входящего звонка, `Mute`, `Hold`, `DTMF`, автопереключением на **Bluetooth / проводную / USB-гарнитуру** и ручным переключением «Трубка / Динамик / Гарнитура».
- **Полная тишина на серверном телефоне:** режим «Только клиент» глушит звонок, динамик и физический микрофон сервера (на MediaTek — через аппаратные параметры `Set_SpeechCall_DL_Mute`/`UL_Mute`, на других SoC — через стандартный AOSP audio mute).
- **SMS по каждой SIM:** приём и отправка (включая длинные multipart SMS и буквенные имена отправителей), кнопка **«Копировать код»** для 2FA/OTP в пуше и чате, оффлайн-очередь на сервере и автоматическое снятие уведомлений после прочтения/перезвона.
- **USSD, контакты и история вызовов:** синхронизация с сохранением локально добавленных/удалённых контактов, фильтры SIM/пропущенных, нормализация номеров со скобками/пробелами/тире.
- **Быстрая привязка по одноразовому QR (5 минут):** постоянный ключ никогда не попадает в QR.
- **Автономная работа 24/7:** мастер первой настройки (автозапуск под Xiaomi/Samsung/Huawei/Oppo/Vivo/AOSP, отключение экономии батареи, `ROLE_DIALER`, `SYSTEM_ALERT_WINDOW`, `USE_FULL_SCREEN_INTENT`), автопереподключение каждые 5 с, оповещения о низком заряде (≤ 15%), перегреве (≥ 42 °C) и отсутствии связи (> 5 мин), лимит заряда 60–80% (включён по умолчанию).
- **Обновления:** встроенный проверщик **GitHub Releases** (поддерживает `.apk` и Magisk `.zip`) + прямая OTA-отправка `Tone Server` с клиента по Tailscale P2P (порт `8766`) с прогресс-баром, проверкой SHA-256 и подписи.
- **Интерфейс:** светлая, тёмная и системная («Авто») темы оформления.

### Способы подключения

| Режим | Нужен ПК / свой сервер? | Шифрование / NAT | Особенности |
|---|---|---|---|
| **Tailscale P2P** *(рекомендуется)* | Нет (нужен аккаунт Tailscale) | Mesh WireGuard (`100.64.0.0/10`) | Общий переключатель с VPN Tailscale, поддержка OTA на порт `8766` |
| **Cloudflare Workers + TURN** | **Нет** (деплой из браузера телефона) | E2E `AES-256-GCM` + Cloudflare Realtime TURN (1 000 ГБ/мес бесплатно) | Подробнее: [cf-relay/README.md](cf-relay/README.md) |
| **MQTT + E2E (без Tailscale)** | **Нет** (публичные WSS-брокеры EMQX / HiveMQ) | E2E `AES-256-GCM` + случайный 128-битный топик | Без аккаунтов; для строгого 4G можно указать свой TURN |
| **Headless VPS Relay** | Да (свой VPS с Docker/systemd) | WSS + опциональный coturn | Без веб-интерфейса и БД; см. [vps-relay/README.md](vps-relay/README.md) |

### Совместимость и проверенное железо

- **Tone Server:** **Android 10+ (Android 10–15)**, `arm64-v8a`, **Root / Magisk** (обязательно для `priv-app` прав `CAPTURE_AUDIO_OUTPUT` и `MODIFY_AUDIO_ROUTING`).
- **Tone Client:** **Android 10–15**, `arm64-v8a`, root **не нужен**.

#### Проверено вживую
| Устройство | Чипсет | Android / Оболочка | Magisk | Результат |
|---|---|---|---|---|
| **Xiaomi Redmi Note 8 Pro (`begonia`)** | MediaTek Helio G90T (`mt6785`) | Android 10, MIUI Global `V12.0.2.0.QGGMIXM` | v27.0 | ✅ Dual SIM, WebRTC RX/TX, `DL_Mute`/`UL_Mute` (полная тишина рядом с сервером), SMS/USSD/OTA |
| **Клиентские смартфоны** | Разные | Android 12–15 | Не нужен | ✅ Звонки, гарнитура/BT, SMS/OTP, QR, OTA |

#### Как это работает на сервере с Android 11–15 и других моделях
- Сервер собирается с `minSdk = 29`, `targetSdk = 29` и `compileSdk = 34`, чтобы избежать жёстких ограничений Android 14/15 на запуск `foregroundServiceType="phoneCall|microphone"` из фона и сохранить **100% прежнее поведение на Android 10 / MIUI 12**.
- При этом код автоматически адаптирован под новые API Android 11–15: `POST_NOTIFICATIONS` (API 33+), `READ_PHONE_NUMBERS` (API 30+), `SmsManager.createForSubscriptionId` (API 31+), `ConnectivityManager` вместо устаревшего `WifiManager.connectionInfo` и отображение сети `5G`.
- **Автоопределение оболочки и чипсета:** `Tone Server` сам определяет семейство прошивки (`MIUI/HyperOS`, `OneUI`, `EMUI/MagicOS`, `ColorOS/OxygenOS`, `OriginOS/Funtouch`, `AOSP`) и чипсет (**MediaTek** vs прочие). На MediaTek аппаратная заглушка `DL_Mute`/`UL_Mute` включена по умолчанию; на Qualcomm / Exynos / Tensor она выключена по умолчанию (можно включить вручную) и используется стандартное приглушение AOSP.
- **Проверка совместимости новой модели за 10 секунд:** откройте `Tone Server` во время обычного звонка и нажмите кнопки **`Тест RX (3с)`**, **`Тест TX (2/3)`** и **`Тест тишины (DL_Mute)`** — они сразу покажут, доступны ли `VOICE_DOWNLINK` и `TYPE_TELEPHONY` в вашей прошивке.
- *Ограничение:* работа на живом сервере с Android 11–15 и не-MediaTek SoC пока не проверялась на реальном устройстве — на некоторых прошивках вендор ограничивает захват `VOICE_DOWNLINK` или вывод в `TYPE_TELEPHONY`.

### Быстрый старт

1. **Tone Server (серверный телефон):**
   - Скачайте **`tone-server-privapp-v1.0.0.zip`** из раздела **Releases** (пример прошивки Magisk для Redmi Note 8 Pro: [docs/EXAMPLE_REDMI_NOTE8PRO_RU.md](docs/EXAMPLE_REDMI_NOTE8PRO_RU.md)).
   - Прошейте архив в **Magisk → Модули → Установить из хранилища** и перезагрузите телефон.
   - Пройдите мастер настройки (строка **Magisk priv-app** должна быть зелёной), выберите режим подключения, нажмите **«Запустить мост»** → **«Показать QR-код (5 мин)»**.
2. **Tone Client (основной телефон):**
   - Установите **`tone-client.apk`** из **Releases** и пройдите мастер настройки (микрофон, уведомления, Bluetooth, поверх приложений, полноэкранные звонки, батарея без ограничений).
   - На вкладке **Настройки** нажмите **«Сканировать QR-код»** — соединение настроится автоматически.
3. **Обновления с GitHub Releases:**
   - В `Tone Client → Настройки → Обновления` уже подключён репозиторий `mklkn/tone` по умолчанию (при желании можно включить автопроверку). Поддерживаются `.apk` для клиента и `.apk` / Magisk `.zip` для сервера.

### Сборка из исходников и подпись релиза

Требуются **JDK 17**, **Android SDK (API 34)** и **Gradle 8.14+**:

```powershell
# Юнит-тесты и релизная сборка клиента
$env:ANDROID_HOME = "C:\Android"
Set-Location client-app
gradle testDebugUnitTest assembleRelease --no-daemon

# Юнит-тесты и релизная сборка сервера
Set-Location ..\android-app
gradle testDebugUnitTest assembleRelease --no-daemon

# Упаковка Magisk ZIP и копирование APK в dist/ (с LF и правами 0755 для update-binary)
Set-Location ..
python magisk-module/pack.py

# Smoke-тест Cloudflare Worker
node cf-relay/test_worker.mjs

# Тест headless VPS-релея (нужны fastapi и httpx)
python vps-relay/test_relay.py
```

**Релизная подпись:** создайте файл `keystore.properties` в корне репозитория (он уже в `.gitignore`) или задайте переменные окружения `TONE_KEYSTORE_PATH`, `TONE_KEYSTORE_PASSWORD`, `TONE_KEY_ALIAS`, `TONE_KEY_PASSWORD`:

```properties
storeFile=C:/path/to/tone-release.jks
storePassword=your-store-password
keyAlias=tone
keyPassword=your-key-password
```

Если ключ не указан, сборка автоматически использует стандартный `debug`-ключ (удобно для локальной проверки исходников). **Обязательно сохраняйте резервную копию вашего release-ключа** — без него Android не позволит обновлять установленные APK поверх.

### Безопасность

- **E2E-шифрование (`AES-256-GCM`)** в режимах Cloudflare и MQTT с gzip-сжатием, привязкой направления (`AAD`: `c2s`/`s2c`), проверкой метки времени (±5 мин) и защитой от повторов (`ReplayGuard`).
- **Одноразовый QR-обмен (5 мин):** QR содержит только временный ключ; постоянный ключ передаётся один раз и сгорает после первого использования.
- **OTA-защита (порт `8766`):** доступ строго из диапазона Tailscale (`100.64.0.0/10`) и loopback, Bearer-токен в постоянном времени, пиннинг разрешённого IP, запрет HTTP-редиректов, проверка `SHA-256`, `packageName` и сертификата подписи (`v1+v2`).
- **Локальное хранилище:** оба приложения используют `android:allowBackup="false"` и `MODE_PRIVATE` `SharedPreferences` (сознательный выбор вместо устаревшего `EncryptedSharedPreferences`, чтобы бесперебойно подниматься по `BOOT_COMPLETED` после перезагрузки без ручной разблокировки).
- **VPS и Cloudflare:** релеи работают без хранения SMS, OTP, контактов и SDP.

### Структура репозитория

| Путь | Назначение |
|---|---|
| `android-app/` | **Tone Server** (`ru.gsmbridge.app`) — Android 10+ (Magisk priv-app) |
| `client-app/` | **Tone Client** (`ru.gsmbridge.client`) — Android 10–15 |
| `shared/` | Общий код: `MqttE2e`, `PairQrShared`, `SetupUi`, `SharedHelpers` |
| `magisk-module/` | Шаблон Magisk-модуля, `pack.py` и `privapp-permissions-gsmbridge.xml` ([README](magisk-module/README.md)) |
| `cf-relay/` | Cloudflare Worker + SQLite DO + Realtime TURN ([README](cf-relay/README.md)) |
| `vps-relay/` | Headless FastAPI + WSS релей ([README](vps-relay/README.md)) |
| `assets/icons/` | Векторные исходники иконок |
| `docs/` | [Пример установки на Redmi Note 8 Pro](docs/EXAMPLE_REDMI_NOTE8PRO_RU.md), [спецификация VPS-протокола](docs/VPS_INTEGRATION_SPEC.md) |
| `LICENSE` | Лицензия [MIT + Commons Clause v1.0](LICENSE) (продажа запрещена) |

---

<a id="english"></a>

## EN English

**Tone** turns a spare rooted Android phone (**Tone Server**, Magisk priv-app) into your personal remote telephony gateway, and your regular unrooted Android phone (**Tone Client**) into a full-featured handset for calls, SMS, USSD, contacts, and call history from anywhere in the world.

> Application IDs `ru.gsmbridge.app` / `ru.gsmbridge.client` and Magisk module `id=gsmbridge_privapp` are intentionally preserved so existing installs upgrade in place without losing settings or permissions.

### Features

- **Two-way WebRTC GSM calls (Opus FEC/DTX)** with Dual SIM selection, full-screen incoming call UI, `Mute`, `Hold`, `DTMF`, automatic **Bluetooth / wired / USB headset** routing, and manual Earpiece / Speaker / Headset toggle.
- **Silent server phone:** "Client only" mode mutes the ringer, speaker, and physical microphone on the server device (hardware `Set_SpeechCall_DL_Mute`/`UL_Mute` on MediaTek; standard AOSP audio mute fallback on other chipsets).
- **Dual-SIM SMS & OTP:** incoming/outgoing SMS (including multipart and alphanumeric sender IDs), one-tap **Copy code** button for 2FA/OTP codes, server-side offline SMS queue, and automatic notification dismissal on read/callback.
- **USSD, contacts & call history:** sync with preserved local additions/deletions, SIM/missed filters, and flexible phone-number normalization.
- **5-minute one-time QR pairing:** permanent keys are never embedded inside QR codes.
- **24/7 unattended operation:** first-run setup wizard (OEM autostart for Xiaomi/Samsung/Huawei/Oppo/Vivo + AOSP handling, battery exemption, `ROLE_DIALER`, overlays, full-screen intents), 5-second auto-reconnect, low-battery (≤ 15%), overheat (≥ 42 °C), and offline (> 5 min) alerts, plus 60–80% charge limiting (enabled by default).
- **Built-in updates:** **GitHub Releases** checker (supports `.apk` and Magisk `.zip`) plus direct OTA server updates over Tailscale P2P (port `8766`) with progress bar, SHA-256, and signing certificate verification.
- **UI themes:** Light, Dark, and System Auto.

### Transport Modes

| Mode | PC / VPS needed? | Encryption / NAT | Notes |
|---|---|---|---|
| **Tailscale P2P** *(recommended)* | No (Tailscale account) | WireGuard mesh (`100.64.0.0/10`) | Linked Tailscale VPN toggle; enables port `8766` OTA |
| **Cloudflare Workers + TURN** | **No** (deploy from phone browser) | E2E `AES-256-GCM` + Cloudflare Realtime TURN (1,000 GB/mo free) | See [cf-relay/README.md](cf-relay/README.md) |
| **MQTT + E2E (no Tailscale)** | **No** (public WSS brokers EMQX / HiveMQ) | E2E `AES-256-GCM` + 128-bit hashed topic | Zero accounts; optional custom TURN for strict 4G |
| **Headless VPS Relay** | Yes (Docker / systemd) | WSS + optional coturn | No web UI or DB; see [vps-relay/README.md](vps-relay/README.md) |

### Compatibility & Tested Hardware

- **Tone Server:** **Android 10+ (Android 10–15)**, `arm64-v8a`, **Root / Magisk** (required for privileged `CAPTURE_AUDIO_OUTPUT` and `MODIFY_AUDIO_ROUTING` permissions).
- **Tone Client:** **Android 10–15**, `arm64-v8a`, **no root required**.

#### Verified Hardware
| Device | SoC | Android / ROM | Magisk | Status |
|---|---|---|---|---|
| **Xiaomi Redmi Note 8 Pro (`begonia`)** | MediaTek Helio G90T (`mt6785`) | Android 10, MIUI Global `V12.0.2.0.QGGMIXM` | v27.0 | ✅ Dual SIM, WebRTC RX/TX, `DL_Mute`/`UL_Mute` (fully silent server), SMS/USSD/OTA |
| **Client devices** | Various | Android 12–15 | Not needed | ✅ Calls, BT/wired headsets, SMS/OTP, QR, OTA |

#### Android 11–15 & Non-MediaTek Devices
- `Tone Server` keeps `minSdk = 29`, `targetSdk = 29`, and `compileSdk = 34` to avoid Android 14/15 background-start restrictions on `phoneCall|microphone` foreground services while keeping **exact existing behavior on Android 10 / MIUI 12**.
- Modern APIs are handled conditionally for Android 11–15: `POST_NOTIFICATIONS` (API 33+), `READ_PHONE_NUMBERS` (API 30+), `SmsManager.createForSubscriptionId` (API 31+), `ConnectivityManager` (replacing deprecated `WifiManager.connectionInfo`), and `5G` network reporting.
- **Automatic ROM & chipset detection:** detects `MIUI/HyperOS`, `OneUI`, `EMUI/MagicOS`, `ColorOS/OxygenOS`, `OriginOS/Funtouch`, and `AOSP`, as well as **MediaTek** vs other SoCs. MediaTek HAL `DL_Mute`/`UL_Mute` defaults to **on** on MediaTek and **off** (still toggleable) on Qualcomm / Exynos / Tensor.
- **Test any phone in 10 seconds:** during a normal cellular call, use the three built-in buttons in `Tone Server` — **`Тест RX (3с)`**, **`Тест TX (2/3)`**, and **`Тест тишины (DL_Mute)`** — to confirm `VOICE_DOWNLINK` and `TYPE_TELEPHONY` routing work on your firmware.
- *Disclaimer:* server operation on live Android 11–15 and non-MediaTek hardware has not yet been field-tested; some OEM ROMs restrict `VOICE_DOWNLINK` capture or `TYPE_TELEPHONY` playback.

### Quick Start

1. **Tone Server (server phone):**
   - Download **`tone-server-privapp-v1.0.0.zip`** from **Releases** (see [docs/EXAMPLE_REDMI_NOTE8PRO_RU.md](docs/EXAMPLE_REDMI_NOTE8PRO_RU.md) for a Redmi Note 8 Pro flashing example).
   - Flash in **Magisk → Modules → Install from storage** and reboot.
   - Complete the setup wizard (verify **Magisk priv-app** is green), pick a transport mode, tap **Start Bridge** → **Show QR (5 min)**.
2. **Tone Client (main phone):**
   - Install **`tone-client.apk`** from **Releases** and complete the setup wizard.
   - Go to **Settings → Scan QR** to pair in one step.
3. **GitHub Releases auto-update:**
   - **Settings → Updates** checks `mklkn/tone` by default (optional auto-check on launch and every 12 h). Supports `.apk` for Client and `.apk` / Magisk `.zip` for Server.

### Building from Source & Release Signing

Requires **JDK 17**, **Android SDK (API 34)**, and **Gradle 8.14+**:

```powershell
$env:ANDROID_HOME = "C:\Android"
Set-Location client-app; gradle testDebugUnitTest assembleRelease --no-daemon
Set-Location ..\android-app; gradle testDebugUnitTest assembleRelease --no-daemon
Set-Location ..; python magisk-module/pack.py
node cf-relay/test_worker.mjs
python vps-relay/test_relay.py   # requires fastapi and httpx
```

To sign release builds, create a gitignored `keystore.properties` in the repo root (or set `TONE_KEYSTORE_PATH`, `TONE_KEYSTORE_PASSWORD`, `TONE_KEY_ALIAS`, `TONE_KEY_PASSWORD`). When no release keystore is provided, Gradle falls back to the local debug key automatically. **Back up your release keystore safely** — Android blocks in-place upgrades if the signing key changes.

### Security Model

- **AES-256-GCM E2E encryption** (Cloudflare & MQTT modes) with gzip compression, directional AAD (`c2s`/`s2c`), ±5-minute timestamp validation, and `ReplayGuard`.
- **One-time 5-minute QR pairing** — permanent keys are never placed in QR codes.
- **Hardened local OTA (port `8766`)** — Tailscale/loopback only, constant-time Bearer token check, resolved-IP pinning, redirects disabled, SHA-256 + package + `v1+v2` certificate match verification.
- **Stateless relays** — neither Cloudflare Worker nor VPS relay logs or stores SMS, OTPs, contacts, or SDP.
- **Local storage** — `android:allowBackup="false"` with `MODE_PRIVATE` `SharedPreferences` (chosen intentionally over deprecated `EncryptedSharedPreferences` for reliable unattended `BOOT_COMPLETED` startup after power loss).

### Repository Layout

| Path | Purpose |
|---|---|
| `android-app/` | **Tone Server** (`ru.gsmbridge.app`) — Android 10+ (Magisk priv-app) |
| `client-app/` | **Tone Client** (`ru.gsmbridge.client`) — Android 10–15 |
| `shared/` | Shared helpers: `MqttE2e`, `PairQrShared`, `SetupUi`, `SharedHelpers` |
| `magisk-module/` | Magisk module template, `pack.py` & `privapp-permissions-gsmbridge.xml` ([README](magisk-module/README.md)) |
| `cf-relay/` | Cloudflare Worker + SQLite DO + Realtime TURN ([README](cf-relay/README.md)) |
| `vps-relay/` | Headless FastAPI + WSS relay ([README](vps-relay/README.md)) |
| `assets/icons/` | Vector icon SVG sources |
| `docs/` | [Redmi Note 8 Pro flashing example (RU)](docs/EXAMPLE_REDMI_NOTE8PRO_RU.md), [VPS protocol spec (RU)](docs/VPS_INTEGRATION_SPEC.md) |
| `LICENSE` | [MIT + Commons Clause v1.0](LICENSE) (no commercial sale) |
