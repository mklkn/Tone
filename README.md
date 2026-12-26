<div align="center">

<img src="assets/icons/tone_client_logo.svg" width="96" height="96" alt="Tone Client logo" />

# Tone — Remote SIM (Android ↔ Android)

**🇷🇺 [Русский](#русский) &nbsp;|&nbsp; EN [English](#english)**

![Version](https://img.shields.io/badge/release-v1.0.4-0D7E3C)
![License](https://img.shields.io/badge/license-MIT%20%2B%20Commons%20Clause-blue)
![Server](https://img.shields.io/badge/Tone%20Server-Android%2010%2B%20(Magisk)-182031)
![Client](https://img.shields.io/badge/Tone%20Client-Android%2010%E2%80%9315-182031)

<br /><br />
<img src="assets/screenshots/tone_client_dialer.jpg" width="240" alt="Tone Client dialer" />
&nbsp;&nbsp;
<img src="assets/screenshots/tone_client_call.jpg" width="240" alt="Tone Client active call" />

</div>

---

<a id="русский"></a>

## 🇷🇺 Русский

> [!IMPORTANT]
> **Только для личного использования со своими SIM-картами и устройствами.** Подробнее: [Дисклеймер](DISCLAIMER.md) · [Конфиденциальность](PRIVACY.md) · [Участие в разработке](CONTRIBUTING.md) · [Сторонние компоненты](THIRD_PARTY_NOTICES.md).

**Tone** превращает второй Android-телефон с root (Magisk) в личный сервер для удалённого доступа к своей SIM-карте (**Tone Server**, Удалённая SIM), а ваш основной смартфон без root (**Tone Client**) — в удалённую трубку для звонков, SMS, USSD, контактов и истории вызовов из любой точки мира.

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
| **Tailscale P2P** *(рекомендуется)* | Нет (нужен аккаунт Tailscale) | Прямая приватная P2P-сеть WireGuard (`100.64.0.0/10`) | Прямая приватная P2P-сеть Tailscale между двумя вашими телефонами, поддержка OTA на порт `8766` |
| **Cloudflare Workers + TURN** | **Нет** (деплой из браузера телефона) | E2E `AES-256-GCM` + Cloudflare Realtime TURN (1 000 ГБ/мес бесплатно) | Подробнее: [cf-relay/README.md](cf-relay/README.md) |
| **MQTT + E2E (без Tailscale)** | **Нет** (публичные WSS-брокеры EMQX / HiveMQ) | E2E `AES-256-GCM` + случайный 128-битный топик | Без аккаунтов; публичные тестовые брокеры без SLA (см. предупреждение ниже) |
| **Headless VPS Relay** | Да (свой VPS с Docker/systemd) | E2E `AES-256-GCM` + автообновление динамического TURN (опц. coturn) | Без веб-интерфейса и БД; одноразовый QR (`/ws/bridge/pair`); см. [vps-relay/README.md](vps-relay/README.md) |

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

### Быстрый старт (с нуля)

#### Шаг 1 — Установите `Tone Server` на второй телефон (с Magisk)
1. Скачайте **`tone-server-privapp-vX.Y.Z.zip`** из раздела **[Releases](https://github.com/mklkn/tone/releases/latest)** *(пример прошивки Magisk на Redmi Note 8 Pro: [docs/EXAMPLE_REDMI_NOTE8PRO_RU.md](docs/EXAMPLE_REDMI_NOTE8PRO_RU.md))*.
2. Откройте **Magisk → Модули → Установить из хранилища**, выберите скачанный `.zip` и перезагрузите телефон.
3. Запустите **Tone Server** и пройдите все зелёные кнопки мастера настройки (разрешения, автозапуск, батарея без ограничений, звонилка по умолчанию).
4. На главной вкладке **`Сервер`** убедитесь, что строка **«✓ Аудио звонков: готово»** зелёная.

#### Шаг 2 — Установите `Tone Client` на основной телефон (без root)
1. Скачайте **`tone-client.apk`** из раздела **[Releases](https://github.com/mklkn/tone/releases)** и установите.
2. Откройте приложение и включите все пункты мастера (микрофон, уведомления, Bluetooth, поверх приложений, полноэкранные звонки, батарея без ограничений).

#### Шаг 3 — Выберите и настройте один из 4 способов связи

**3A. Tailscale P2P *(рекомендуется — проще и стабильнее всего)***
1. Установите приложение **Tailscale** (Google Play) на **оба** телефона и войдите в **один и тот же** аккаунт (бесплатно).
2. Включите Tailscale на обоих телефонах, чтобы поднять прямую приватную P2P-сеть между двумя вашими телефонами, и убедитесь, что на обоих появился адрес `100.x.x.x`.
3. На **Tone Server** (режим *Tailscale P2P* выбран по умолчанию) нажмите **«Запустить сервер»**, затем **«Показать QR-код (5 мин)»**.
4. На **Tone Client → Настройки** нажмите **«Сканировать QR-код»** и наведите камеру на экран сервера — всё сохранится и подключится само.

**3B. Cloudflare *(без Tailscale и без ПК)***
1. В **Tone Client → Настройки → Cloudflare** (или на **Tone Server → Настройки → Cloudflare**) нажмите **«1. Сгенерировать секрет (PHONE_TOKEN)»**, затем **«2. Открыть Deploy to Cloudflare»** (подробный гайд в [cf-relay/README.md](cf-relay/README.md)).
2. Войдите в бесплатный аккаунт Cloudflare, на экране **«Set up your application → Clone a repository»** нажмите **`Deploy`**, подключите GitHub (можно выбрать **Private**) → **«Create and Deploy»**.
3. После деплоя в **Worker → Settings → Variables and Secrets** добавьте Secret **`PHONE_TOKEN`** (и при желании **`TURN_KEY_ID`** + **`TURN_KEY_API_TOKEN`** из *Realtime → TURN Server* для 4G-звонков).
4. Вставьте URL Worker (`https://tone-cf-relay.<поддомен>.workers.dev`) в **Tone Client** → **«Проверить / Передать на сервер»** (если связь уже есть по другому каналу) или в **Tone Server** → **«Сохранить и применить»** → **«Показать QR-код (5 мин)»** → отсканируйте в **Tone Client**.

**3C. MQTT + E2E *(без Tailscale, без VPS и без аккаунтов)***
1. На **Tone Server → Настройки** выберите **Без Tailscale (MQTT + E2E)**.
2. Поля брокера и TURN можно оставить **пустыми** (автоматически используются публичные EMQX и резерв HiveMQ; для звонков через строгий 4G можно указать свой TURN).
3. Нажмите **«Сохранить и применить»** → вкладка **`Сервер`** → **«Запустить сервер»** → **«Показать QR-код (5 мин)»**.
4. На **Tone Client → Настройки** нажмите **«Сканировать QR-код»** — готово.

> [!WARNING]
> Публичные MQTT-брокеры (`broker.emqx.io`, `broker.hivemq.com`) — это сторонние тестовые песочницы без SLA, не предназначенные для корпоративных или чувствительных задач. Даже при сквозном шифровании `AES-256-GCM` брокер видит IP-адреса и временные метаданные подключений. Для полной приватности метаданных используйте собственный MQTT-брокер, свой VPS или Cloudflare Workers.

**3D. Свой VPS *(если нужен собственный сервер-посредник)***
1. На вашем Linux VPS с доменом и Docker выполните пошаговую установку из [vps-relay/README.md](vps-relay/README.md) (4 команды: скачать файлы → сгенерировать токены → заполнить `.env` с подсказками → `docker compose up -d --build`).
2. На **Tone Server → Настройки** выберите **Свой VPS**, введите `https://ваш-домен`, раскройте *«Дополнительно: токен доступа вручную»*, вставьте `PHONE_TOKEN` → **«Сохранить и применить»** → **«Запустить сервер»** → **«Показать QR-код (5 мин)»**.
3. На **Tone Client → Настройки** нажмите **«Сканировать QR-код»** (одноразовая привязка через `/ws/bridge/pair` передаст адрес, `BRIDGE_WEB_TOKEN` и E2E-ключ; VPS-релей использует сквозное шифрование **AES-256-GCM** и автообновление динамических TURN-ключей, не видя открытого текста SMS/OTP/SDP). Если связь с сервером уже настроена по другому каналу, VPS также можно настроить удалённо кнопкой **«Проверить / Передать на сервер»**.

#### Шаг 4 — Обновления
- Репозиторий **`mklkn/tone`** уже встроен в **Tone Client → Настройки → Обновления** (поддерживаются `.apk` и Magisk `.zip`).
- При включении тумблера **«Автообновление с GitHub»** приложение проверяет новые релизы **каждые 12 часов** в фоне и присылает push-уведомление. Прогресс скачивания, загрузки и установки также отображается в шторке.
- Обновление `Tone Server` с GitHub работает во **всех 4 режимах**.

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

- **E2E-шифрование (`AES-256-GCM`)** в режимах Cloudflare, VPS и MQTT с gzip-сжатием, привязкой направления (`AAD`: `c2s`/`s2c`), проверкой метки времени (±5 мин) и защитой от повторов (`ReplayGuard`).
- **Одноразовый QR-обмен (5 мин):** QR содержит только временный ключ; постоянный ключ передаётся один раз и сгорает после первого использования.
- **OTA-защита (порт `8766`):** доступ строго из диапазона Tailscale (`100.64.0.0/10`) и loopback, Bearer-токен в постоянном времени, пиннинг разрешённого IP, запрет HTTP-редиректов, проверка `SHA-256`, `packageName` и сертификата подписи (`v1+v2`).
- **Локальное хранилище:** оба приложения используют `android:allowBackup="false"`, `android:dataExtractionRules` (блокируя облачный и D2D-экспорт) и `MODE_PRIVATE` `SharedPreferences` (сознательный выбор вместо устаревшего `EncryptedSharedPreferences`, чтобы бесперебойно подниматься по `BOOT_COMPLETED` после перезагрузки без ручной разблокировки).
- **VPS и Cloudflare:** релеи работают без хранения и никогда не видят открытый текст SMS, OTP, контактов и SDP.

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
| `docs/` | [Пример установки на Redmi Note 8 Pro](docs/EXAMPLE_REDMI_NOTE8PRO_RU.md) |
| `LICENSE` | Лицензия [MIT + Commons Clause v1.0](LICENSE) (продажа запрещена) |
| `DISCLAIMER.md` | [Дисклеймер и допустимое использование](DISCLAIMER.md) |
| `PRIVACY.md` | [Политика конфиденциальности (100% self-hosted)](PRIVACY.md) |
| `CONTRIBUTING.md` | [Правила участия и CLA](CONTRIBUTING.md) |
| `THIRD_PARTY_NOTICES.md` | [Атрибуция сторонних библиотек и ассетов](THIRD_PARTY_NOTICES.md) |

### Поддержка автора

Если **Tone** оказался полезен, поддержать разработку можно криптовалютой — все реквизиты собраны в [DONATE.md](DONATE.md).

---

<a id="english"></a>

## EN English

> [!IMPORTANT]
> **For personal use with your own SIM cards and devices only.** See [Disclaimer](DISCLAIMER.md) · [Privacy Policy](PRIVACY.md) · [Contributing](CONTRIBUTING.md) · [Third-Party Notices](THIRD_PARTY_NOTICES.md).

**Tone** turns a spare rooted Android phone (**Tone Server**, Magisk priv-app) into your personal Remote SIM server for your own SIM cards, and your regular unrooted Android phone (**Tone Client**) into a full-featured handset for calls, SMS, USSD, contacts, and call history from anywhere in the world.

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
| **Tailscale P2P** *(recommended)* | No (Tailscale account) | Direct private WireGuard P2P (`100.64.0.0/10`) | Direct private Tailscale P2P link between your own phones; enables port `8766` OTA |
| **Cloudflare Workers + TURN** | **No** (deploy from phone browser) | E2E `AES-256-GCM` + Cloudflare Realtime TURN (1,000 GB/mo free) | See [cf-relay/README.md](cf-relay/README.md) |
| **MQTT + E2E (no Tailscale)** | **No** (public WSS brokers EMQX / HiveMQ) | E2E `AES-256-GCM` + 128-bit hashed topic | Zero accounts; public test brokers without SLA (see warning below) |
| **Headless VPS Relay** | Yes (Docker / systemd) | E2E `AES-256-GCM` + automatic dynamic TURN refresh (optional coturn) | No web UI or DB; one-time QR (`/ws/bridge/pair`); see [vps-relay/README.md](vps-relay/README.md) |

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

### Quick Start (from scratch)

#### Step 1 — Install `Tone Server` on the spare rooted phone (Magisk)
1. Download **`tone-server-privapp-vX.Y.Z.zip`** from **[Releases](https://github.com/mklkn/tone/releases/latest)** *(Redmi Note 8 Pro example in Russian: [docs/EXAMPLE_REDMI_NOTE8PRO_RU.md](docs/EXAMPLE_REDMI_NOTE8PRO_RU.md))*.
2. Open **Magisk → Modules → Install from storage**, select the `.zip`, and reboot.
3. Open **Tone Server** and complete the setup wizard (permissions, autostart, unrestricted battery, default dialer).
4. On the **`Server`** tab verify the green badge **“✓ Call audio: ready”**.

#### Step 2 — Install `Tone Client` on your main phone (no root)
1. Download and install **`tone-client.apk`** from **[Releases](https://github.com/mklkn/tone/releases)**.
2. Complete the setup wizard (microphone, notifications, Bluetooth, overlays, full-screen calls, unrestricted battery).

#### Step 3 — Pick & set up one transport mode

**3A. Tailscale P2P *(recommended — simplest & most reliable)***
1. Install **Tailscale** (Google Play) on **both** phones and sign into the **same** account.
2. Enable Tailscale on both devices to establish a direct private Tailscale P2P link between your own phones, and confirm each shows a `100.x.x.x` IP.
3. On **Tone Server** (*Tailscale P2P* is default), tap **Start server** → **Show QR code (5 min)**.
4. On **Tone Client → Settings**, tap **Scan QR** and scan the server screen.

**3B. Cloudflare Workers + TURN *(no Tailscale, no PC)***
1. Follow the phone-browser deploy steps in [cf-relay/README.md](cf-relay/README.md) (or tap **Guide ?** in Tone Server).
2. Paste the Worker URL and `PHONE_TOKEN` into **Tone Server** → **Save & apply** → **Start server** → **Show QR code (5 min)** → scan in **Tone Client**.

**3C. MQTT + E2E *(no Tailscale, no VPS, no accounts)***
1. On **Tone Server → Settings**, choose **No Tailscale (MQTT + E2E)** (leave broker/TURN blank for public EMQX + HiveMQ fallback; optionally add your own TURN for strict 4G).
2. Tap **Save & apply** → **`Server`** tab → **Start server** → **Show QR code (5 min)** → scan in **Tone Client**.

> [!WARNING]
> Public MQTT brokers (`broker.emqx.io`, `broker.hivemq.com`) are third-party test sandboxes with no SLA and are not intended for corporate or sensitive workloads. Even with `AES-256-GCM` end-to-end encryption, the broker still observes IP addresses and timing metadata. Use your own MQTT broker, VPS, or Cloudflare Workers for full metadata privacy.

**3D. Self-hosted VPS**
1. Follow the 4-command Docker setup in [vps-relay/README.md](vps-relay/README.md) (download files → generate tokens → edit commented `.env` → `docker compose up -d --build`).
2. Enter `https://your-domain` and `PHONE_TOKEN` on **Tone Server** (under *Advanced: manual access token*), tap **Save & apply** → **Start server** → **Show QR code (5 min)**.
3. Scan the one-time QR code in **Tone Client** (`/ws/bridge/pair`) — which transfers `BRIDGE_WEB_TOKEN` and the E2E key automatically (VPS mode uses **AES-256-GCM** E2E encryption and dynamic TURN refresh, never seeing plaintext SMS, OTPs, or SDP). If you already have an active connection via another transport, you can also configure VPS remotely using **Verify / Send to server**.

#### Step 4 — Updates
- **`mklkn/tone`** is built into **Tone Client → Settings → Updates** (supports `.apk` and Magisk `.zip`).
- With **Auto-check GitHub** enabled, `Tone Client` checks every **12 hours** in the background and sends a push notification when a newer version is available. Download, upload, and install progress also appear in the notification shade.
- Updating `Tone Server` from GitHub works in **all 4 modes**.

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

- **AES-256-GCM E2E encryption** (Cloudflare, VPS & MQTT modes) with gzip compression, directional AAD (`c2s`/`s2c`), ±5-minute timestamp validation, and `ReplayGuard`.
- **One-time 5-minute QR pairing** — permanent keys are never placed in QR codes.
- **Hardened local OTA (port `8766`)** — Tailscale/loopback only, constant-time Bearer token check, resolved-IP pinning, redirects disabled, SHA-256 + package + `v1+v2` certificate match verification.
- **Stateless blind relays** — neither Cloudflare Worker nor VPS relay sees plaintext SMS, OTPs, contacts, or SDP, and neither stores or logs them.
- **Local storage** — `android:allowBackup="false"` and `android:dataExtractionRules` (blocking both cloud backup and D2D transfer) with `MODE_PRIVATE` `SharedPreferences` (chosen intentionally over deprecated `EncryptedSharedPreferences` for reliable unattended `BOOT_COMPLETED` startup after power loss).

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
| `docs/` | [Redmi Note 8 Pro flashing example (RU)](docs/EXAMPLE_REDMI_NOTE8PRO_RU.md) |
| `LICENSE` | [MIT + Commons Clause v1.0](LICENSE) (no commercial sale) |
| `DISCLAIMER.md` | [Disclaimer & acceptable use](DISCLAIMER.md) |
| `PRIVACY.md` | [Privacy policy (100% self-hosted)](PRIVACY.md) |
| `CONTRIBUTING.md` | [Contribution guidelines & CLA](CONTRIBUTING.md) |
| `THIRD_PARTY_NOTICES.md` | [Third-party library & asset attributions](THIRD_PARTY_NOTICES.md) |

### Support

If you find **Tone** useful, you can support development with crypto — all addresses are listed in [DONATE.md](DONATE.md).
