<div align="center">

<img src="assets/screenshots/tone_hero_banner.jpg" width="1280" height="720" alt="Tone — Remote SIM (Android ↔ Android): Tone Server и Tone Client через WebRTC и AES-256-GCM" />

<h1>Tone — Удалённая SIM для Android (Звонки, SMS, OTP и USSD)</h1>

**🇷🇺 Русский &nbsp;|&nbsp; EN [English](README.md) &nbsp;|&nbsp; 🌐 [Сайт](https://mklkn.github.io/tone-remote-sim/ru/)**

![Version](https://img.shields.io/badge/release-v1.1.5-0D7E3C)
[![CI](https://github.com/mklkn/tone-remote-sim/actions/workflows/ci.yml/badge.svg)](https://github.com/mklkn/tone-remote-sim/actions/workflows/ci.yml)
![License](https://img.shields.io/badge/license-Source--Available%20(MIT%20%2B%20Commons%20Clause)-182031)
![Server](https://img.shields.io/badge/Tone%20Server-Android%2010%2B%20(Magisk)-182031)
![Client](https://img.shields.io/badge/Tone%20Client-Android%2010%E2%80%9315-182031)

[Почему Tone?](#почему-tone) · [Интерфейс](#интерфейс) · [Возможности](#возможности) · [Какой канал выбрать](#какой-канал-выбрать) · [Совместимость](COMPATIBILITY.md) · [Быстрый старт](#быстрый-старт-с-нуля) · [Безопасность](#безопасность) · [Сборка](#сборка-из-исходников-и-подпись-релиза)

</div>

---

> [!IMPORTANT]
> **Открытый исходный код (source-available) — бесплатно только для личного использования со своими SIM-картами и устройствами** ([MIT + Commons Clause v1.0](LICENSE)). Подробнее: [Безопасность (SECURITY.md)](SECURITY.md) · [Дисклеймер](DISCLAIMER.md) · [Конфиденциальность](PRIVACY.md) · [Участие в разработке](CONTRIBUTING.md) · [Сторонние компоненты](THIRD_PARTY_NOTICES.md).

**Tone** превращает второй Android-телефон с root (Magisk) в личный self-hosted сервер для удалённого доступа к своей SIM-карте (**Tone Server**, Удалённая SIM), а ваш основной смартфон без root (**Tone Client**) — в полноценную трубку для звонков, банковских SMS/2FA-кодов, USSD, контактов и истории вызовов из любой точки мира без платы за роуминг и без облачных посредников.

> Приложения используют `applicationId` `ru.gsmbridge.app` / `ru.gsmbridge.client` и Magisk `id=gsmbridge_privapp` для совместимости при обновлении поверх ранних версий.

### Почему Tone?

- **Без Asterisk, SIP-серверов, GoIP-шлюзов и USB-модемов** — достаточно двух смартфонов на Android (запасной с Magisk дома + ваш основной без root).
- **Старт за 10 секунд и деплой Cloudflare в 1 касание** — один QR-код для мгновенных SMS и управления, либо автосоздание Cloudflare Worker + 1 000 ГБ бесплатного TURN прямо из Tone Client (~4 с).
- **Полная тишина и защита батареи 24/7** — домашний телефон молчит во время звонков, а настраиваемый лимит заряда (`60–80%` по умолчанию) бережёт батарею от вздутия.
- **Сквозное шифрование и 4 канала с автоприоритетом** — `AES-256-GCM` поверх **Tailscale P2P**, **Cloudflare Workers + TURN**, **своего VPS** и **Tone Relay (MQTT)** с автоматическим переключением при обрыве.

| Параметр | Tone (Удалённая SIM) | Шлюз GoIP / Yeastar | Asterisk + USB-модем (`chan_dongle`) | Облачные SMS-форвардеры |
|---|---|---|---|---|
| **Покупка железа** | 0 ₽ (запасной Android с root) | $80–$250+ за отдельный шлюз | USB-модем + ПК / Raspberry Pi | 0 ₽ |
| **4G LTE / VoLTE** | ✅ Штатный модем телефона | ⚠️ Только дорогие VoLTE-модели | ❌ В основном устаревшие 2G/3G | Неприменимо |
| **Двусторонние GSM-звонки** | ✅ WebRTC Opus + Bluetooth | ✅ Ручная настройка SIP / NAT | ⚠️ Сложная настройка звука и драйверов | ❌ Только SMS |
| **Приватность банковских 2FA** | ✅ E2E `AES-256-GCM` (0 облаков) | ✅ Self-hosted (ручной TLS) | ✅ Self-hosted | ❌ Открытый текст в чужом облаке |
| **Время запуска** | ~10 с QR + 4 с Cloudflare | Часы настройки PBX / SIP | Часы / дни настройки Linux | Несколько минут |
| **Защита батареи 24/7** | ✅ Встроенный лимит 60–80% | Не требуется (от сети) | Не требуется (от сети) | ❌ Обычно отсутствует |

### Как это работает

<p align="center">
  <img src="assets/screenshots/tone_how_it_works.jpg" width="1280" height="720" alt="Схема работы Tone: Tone Server дома с SIM-картами (Magisk priv-app) ↔ зашифрованный туннель E2E AES-256-GCM с автоприоритетом (Tailscale P2P, Cloudflare + TURN, свой VPS, Tone Relay MQTT) ↔ Tone Client на основном Android без root" />
</p>

> **Маршрут:** Сотовая сеть (SIM 1–4 / eSIM) ↔ **Tone Server** (запасной Android 10+, Magisk priv-app, тихий режим 24/7, заряд 60–80%) ↔ **E2E AES-256-GCM** (Tailscale P2P · Cloudflare + TURN · свой VPS · Tone Relay MQTT с автоприоритетом) ↔ **Tone Client** (основной Android 10–15 без root).

### Интерфейс

<div align="center">
<img src="assets/screenshots/tone_client_dialer.jpg" width="195" height="396" alt="Tone Client — Номеронабиратель и Dual-SIM" />
&nbsp;
<img src="assets/screenshots/tone_client_call.jpg" width="195" height="396" alt="Tone Client — Активный звонок и метрики связи" />
&nbsp;
<img src="assets/screenshots/tone_client_sms.jpg" width="195" height="396" alt="Tone Client — SMS и 2FA-коды" />
&nbsp;
<img src="assets/screenshots/tone_client_settings.jpg" width="195" height="396" alt="Tone Client — Каналы и автоприоритет" />
</div>

---

### Возможности

- **Двусторонние GSM-звонки по WebRTC (Opus FEC/DTX):** выбор SIM (1–4 SIM / eSIM), полноэкранный экран звонка с живыми метриками качества (задержка, потери, битрейт, маршрут), `Mute`, `Hold`, `DTMF`, автопереключение на **Bluetooth / проводную / USB-гарнитуру** и ручной выбор «Трубка / Динамик / Гарнитура».
- **Полная тишина на серверном телефоне:** режим «Только этот телефон» глушит звонок, динамик и физический микрофон сервера (на MediaTek — через аппаратные параметры `Set_SpeechCall_DL_Mute`/`UL_Mute`, на других SoC — через стандартный AOSP audio mute).
- **Единая карточка «Подключение», «Автоприоритет каналов» и Offline Parallel Race:** управление **Tailscale**, **Cloudflare**, **VPS** и **Tone Relay** в одном месте; обнаружение обрыва локального Tailscale VPN (`TRANSPORT_VPN`, ≤ 2 с) без выключения тумблера, 7-секундный перебор с cooldown (`150 с`), серверная параллельная гонка при офлайне (`Offline Parallel Race` через 6 с, сворачивание через 3 мин) и авторизованная проверка Cloudflare `GET /status`.
- **Общие TURN-профили с автоприоритетом (Топ-2):** встроенный **Cloudflare Realtime TURN** (до 1 000 ГБ/мес бесплатно с графиком остатка) и пользовательские TURN-профили (лимиты ГБ/мес и день сброса) делятся между Cloudflare и Tone Relay и запускаются попарно для надёжных звонков через 4G/5G.
- **SMS, 2FA-коды, USSD, контакты и история:** приём и отправка SMS по каждой SIM (включая длинные multipart и буквенных отправителей), кнопка **«Копировать код»** для 2FA/OTP в пуше и чате, оффлайн-очередь, быстрый мультивыбор по долгому нажатию, фильтры SIM/пропущенных и синхронизация контактов.
- **Быстрая привязка по одноразовому QR (5 минут):** постоянный ключ никогда не попадает в QR.
- **Единая диагностика и адаптивная совместимость (любые пары Android):**
  - **Диагностика связи и звука (`Связь` | `Звук`):** единая панель с двумя вкладками — живая сводка канала, пингов, TURN, SIM/SMS и тестовое SMS + сканирование `audio_policy` / `TELEPHONY_TX`, подбор методов RX/TX/глушения с откатом в 1 касание и эхо-тест;
  - **Защита батареи (по умолчанию 60–80%, настраиваемый диапазон «От % — До %»):** бережёт аккумулятор сервера 24/7 от вздутия; поддерживает комбинированную блокировку MediaTek (`current_cmd 0 1` + `en_power_path 0`) и OEM-узлы ядра (`sysfs`/`proc` для Qualcomm GKI, Pixel Tensor, Samsung OneUI, OnePlus/OPPO, Huawei, Magisk ACC), запускает быструю (~4–5 с) тихую автонастройку в фоне без перезапуска VBUS, удерживает разряд на 100% через keep-alive и авторотацию и сам калибрует `µA`/`mA` и знак `+/-`.
- **Автономность сервера 24/7:** мастер первой настройки, отключение системных оптимизаторов OEM в 1 клик (MIUI PowerKeeper, Huawei PowerGenie, ColorOS/OPlus, Vivo ABE, Samsung Adaptive Battery), тревоги о разряде (≤ 15%), перегреве (≥ 42 °C) и офлайне (> 5 мин), удалённый терминал с защитой биометрией/PIN и просмотр логов.
- **Многоканальные OTA-обновления и профили (`.tone.json`):** автообновление с **GitHub Releases** (`.apk` и Magisk `.zip`) + ручная OTA-отправка на сервер по любому каналу (HTTP Tailscale `8766`, адаптивный WebRTC DataChannel с бинарной дельтой **FastCDC + gzip** и автоповтором через запасной TURN или E2E-чанки) с проверкой `SHA-256` и подписи (`v1+v2`), а также несколько изолированных профилей с шифрованным экспортом.
- **Интерфейс:** тёмная, светлая и системная («Авто») темы, выбор языка (RU/EN) и плавающая адаптивная панель навигации.

---

### Какой канал выбрать?

| Ваш сценарий | Рекомендуемый канал | Почему |
|---|---|---|
| **Попробовать за 10 секунд без аккаунтов** | **Tone Relay (MQTT + E2E)** | Включён по умолчанию на чистом сервере — 1 QR-код, и SMS + управление сразу работают |
| **Звонки по 4G/5G без VPN и своего VPS** | **Cloudflare Workers + TURN** | Автодеплой в 1 касание из Tone Client (~4 с), 1 000 ГБ/мес TURN бесплатно, сквозное шифрование |
| **Максимальная стабильность и быстрый OTA** | **Tailscale P2P** | Прямой приватный WireGuard-туннель без посредников + локальный HTTP OTA на порт `8766` |

> [!TIP]
> Каналы можно включить **вместе**: например, **Tailscale** как основной + **Cloudflare + TURN** и **Tone Relay** в резерве — **Автоприоритет** сам переключит связь при смене сети или обрыве VPN.

<details>
<summary>Подробное сравнение всех 4 режимов подключения</summary>

| Режим | Нужен ПК / свой сервер? | Шифрование / NAT | Особенности |
|---|---|---|---|
| **Tailscale P2P** *(рекомендуется)* | Нет (аккаунт Tailscale) | Прямой приватный WireGuard (`100.64.0.0/10`) | Самый стабильный прямой канал; быстрый HTTP OTA на порт `8766` |
| **Cloudflare Workers + TURN** | **Нет** (автодеплой в 1 клик из Tone Client) | E2E `AES-256-GCM` + Cloudflare Realtime TURN (1 000 ГБ/мес) | Автосоздание Worker, `PHONE_TOKEN` и TURN по API-токену; см. [cf-relay/README.md](cf-relay/README.md) |
| **Tone Relay (MQTT + E2E)** | **Нет** (публичные WSS EMQX / HiveMQ) | E2E `AES-256-GCM` + 128-битный топик | Без аккаунтов; SMS и управление сразу, для голоса нужен TURN-профиль |
| **Headless VPS Relay** | Да (свой VPS с Docker/systemd) | E2E `AES-256-GCM` + динамический TURN (опц. coturn) | Без веб-UI и БД; одноразовый QR (`/ws/bridge/pair`); см. [vps-relay/README.md](vps-relay/README.md) |

</details>

---

### Совместимость и проверенное железо

- **Tone Server:** **Android 10–15**, `arm64-v8a`, **Root / Magisk** *(нужен для `priv-app` прав `CAPTURE_AUDIO_OUTPUT` и `MODIFY_AUDIO_ROUTING`)*.
- **Tone Client:** **Android 10–15**, `arm64-v8a`, **root не нужен**.

Полная таблица устройств сообщества — в **[COMPATIBILITY.md](COMPATIBILITY.md)**; вы также можете **[отправить отчёт о своём устройстве](https://github.com/mklkn/tone-remote-sim/issues/new?template=hardware-compatibility.yml)** с помощью встроенного экспорта обезличенного JSON.

| Устройство | Чипсет | Android / Оболочка | Magisk | Результат |
|---|---|---|---|---|
| **Xiaomi Redmi Note 8 Pro (`begonia`)** | MediaTek Helio G90T (`mt6785`) | Android 10, MIUI Global `V12.0.2.0.QGGMIXM` | v27.0 | ✅ Dual SIM, WebRTC RX/TX, `DL_Mute`/`UL_Mute` (полная тишина), лимит заряда 60–80%, SMS/USSD/OTA |
| **Клиентские смартфоны (Pixel 7 Pro и др.)** | Разные | Android 12–15 | Не нужен | ✅ Звонки, BT/проводные гарнитуры, SMS/OTP, QR, автодеплой CF, многоканальный OTA |

<details>
<summary>Особенности работы сервера на Android 11–15 и не-MediaTek устройствах</summary>

- `Tone Server` собирается с `minSdk = 29`, `targetSdk = 29`, `compileSdk = 34`, чтобы избежать ограничений Android 14/15 на запуск `foregroundServiceType="phoneCall|microphone"` из фона и сохранить прежнее поведение на Android 10 / MIUI 12.
- Современные API (`POST_NOTIFICATIONS`, `READ_PHONE_NUMBERS`, `SmsManager.createForSubscriptionId`, `ConnectivityManager`, `5G`) подключаются автоматически по версии ОС.
- **Автоопределение SoC и оболочки:** `MIUI/HyperOS`, `OneUI`, `EMUI/MagicOS`, `ColorOS/OxygenOS`, `OriginOS/Funtouch`, `AOSP`; аппаратная заглушка MediaTek включается по умолчанию только на MediaTek.
- **Мастера совместимости звука и батареи:** откройте **Tone Client → Настройки → Диагностика → Диагностика связи и звука** (вкладка «Звук») или **Защита батареи** (кнопка **«Настроить автоматически»**) — приложение просканирует `audio_policy` и узлы ядра, подберёт методы с откатом в 1 клик и соберёт обезличенный JSON-отчёт.
- *Ограничение:* работа сервера на живом железе с Android 11–15 и не-MediaTek SoC ждёт полевых тестов сообщества; на части OEM-прошивок вендор ограничивает `VOICE_DOWNLINK` или `TYPE_TELEPHONY`.

</details>

---

### Быстрый старт (с нуля)

#### Шаг 1 — Установите `Tone Server` на запасной телефон (с Magisk)
1. Скачайте **`tone-server-privapp-vX.Y.Z.zip`** из **[Releases](https://github.com/mklkn/tone-remote-sim/releases/latest)** *(пошаговый пример для Redmi Note 8 Pro: [docs/EXAMPLE_REDMI_NOTE8PRO_RU.md](docs/EXAMPLE_REDMI_NOTE8PRO_RU.md))*.
2. В **Magisk → Модули → Установить из хранилища** выберите `.zip` и перезагрузите телефон.
3. Откройте **Tone Server**, пройдите все кнопки мастера настройки и на вкладке **`Сервер`** убедитесь, что строка **«✓ Аудио звонков: готово»** зелёная.

#### Шаг 2 — Установите `Tone Client` на основной телефон (без root)
1. Скачайте и установите **`tone-client.apk`** из **[Releases](https://github.com/mklkn/tone-remote-sim/releases/latest)**.
2. Пройдите мастер разрешений (микрофон, уведомления, Bluetooth, поверх приложений, полноэкранные звонки, батарея без ограничений).

#### Шаг 3 — Подключите телефоны

> [!TIP]
> На чистой установке **Tone Server** (если Tailscale ещё не запущен) по умолчанию выбран **Tone Relay**. Отсканируйте **1 QR-код** — за 10 секунд заработают SMS и удалённое управление, а **Cloudflare + TURN**, **Tailscale** и **VPS** добавятся потом прямо с **Tone Client** (сервер подхватит настройки сам!).

**3A. Старт за 10 секунд через Tone Relay *(SMS и управление сразу)***
1. На **Tone Server** (`Сервер`) нажмите **«Запустить сервер»** → **«Показать QR-код (5 мин)»**.
2. В **Tone Client → Настройки → Подключение** нажмите **«Сканировать QR-код с Tone Server»**.
3. Для **голосовых звонков** добавьте **Cloudflare + TURN** (шаг 3B) или **Tailscale** (шаг 3C), либо подключите свой TURN в настройках Tone Relay.

> [!WARNING]
> Публичные MQTT-брокеры (`broker.emqx.io`, `broker.hivemq.com`) — сторонние тестовые песочницы без SLA. Даже при сквозном `AES-256-GCM` брокер видит IP-адреса и временные метаданные. Для постоянной работы и голоса используйте Cloudflare Workers, Tailscale или собственный VPS.

**3B. Cloudflare Workers + TURN *(1 касание из Tone Client — для звонков в 4G/5G)***
1. Откройте **Tone Client → Настройки → Подключение → Cloudflare** → **«1. Получить API-токен Cloudflare»**.
2. Войдите в бесплатный аккаунт Cloudflare (права `Workers Scripts: Edit`, `Account Settings: Read`, `Account Analytics: Read`, `Realtime Admin / Realtime: Edit` и имя `Tone` предзаполнятся сами) → **Continue to summary → Create Token → Copy**.
3. Вставьте токен в **Tone Client** и нажмите **«2. Развернуть и добавить в резерв»** (~4 с) — клиент сам создаст Worker, `PHONE_TOKEN` и бесплатный TURN (1 000 ГБ/мес) и передаст настройки на сервер.

<details>
<summary>Альтернативный деплой Cloudflare через CLI (wrangler)</summary>

Выполните `cd cf-relay && npx wrangler deploy` + `npx wrangler secret put PHONE_TOKEN` (и опционально `TURN_KEY_ID` / `TURN_KEY_API_TOKEN`). Подробнее — в [cf-relay/README.md](cf-relay/README.md).

</details>

**3C. Tailscale P2P *(прямой канал + быстрый HTTP OTA на порт 8766)***
1. Установите **Tailscale** на оба телефона, войдите в один аккаунт и включите VPN (`100.x.x.x`).
2. Если клиент уже подключён (через Tone Relay или Cloudflare): откройте **Tone Client → Настройки → Подключение → Tailscale**, оставьте поля пустыми и нажмите **«Проверить и сохранить в резерв»** — сервер сам передаст свой `100.x.x.x:8765`.
3. Либо с нуля через QR: выберите *Tailscale* на **Tone Server** → **«Запустить сервер»** → **«Показать QR-код (5 мин)»**.

**3D. Свой VPS**
1. Разверните релей по инструкции [vps-relay/README.md](vps-relay/README.md) (Docker + HTTPS/WSS прокси Nginx/Caddy).
2. Добавьте `https://ваш-домен` и `PHONE_TOKEN` в **Tone Client → Настройки → Подключение → VPS** (если уже подключены) либо на **Tone Server → Настройки → VPS** и подключитесь по QR.

<details>
<summary>Обновления (GitHub Releases / OTA) и Профили (.tone.json)</summary>

#### Обновления
- Репозиторий **`mklkn/tone-remote-sim`** встроен в **Tone Client → Настройки → Обновления** (проверка каждые 12 ч, поддержка `.apk` и Magisk `.zip`).
- И обновления с GitHub, и ручная OTA-отправка на `Tone Server` работают во всех 4 режимах: HTTP Tailscale (`8766`), WebRTC DataChannel (FastCDC дельта + gzip) или резервные E2E-чанки.

#### Профили, экспорт и импорт (`.tone.json`)
- В **Tone Client → Настройки → Профили** можно вести несколько полностью изолированных профилей (отдельные каналы, TURN, настройки, тема, язык и собственная SQLite БД `gsm_client_p_<id>.db`).
- Новый профиль автоматически берёт имя по модели подключённого сервера (`Redmi Note 8 Pro`, `#1/#2` при дублях).
- Экспорт шифрует секреты паролем (`AES-256-GCM + PBKDF2-HMAC-SHA256`, 210 000 итераций) или полностью исключает их из файла; импорт атомарен и позволяет создать новый профиль или перезаписать активный.

</details>

---

### Безопасность

> Полная модель угроз, точный список прав Magisk `priv-app` / `su` и инструкции проверки сборок — в **[SECURITY.md](SECURITY.md)**.

```mermaid
flowchart LR
  S["Tone Server (Запасной телефон дома)<br/>Только SIM-карты · Без банков и личных аккаунтов<br/>Magisk priv-app для звука звонков и лимита батареи"]
  R["Слепой stateless-релей / туннель<br/>Tailscale WireGuard · Cloudflare · VPS · MQTT<br/>Без доступа к данным (E2E AES-256-GCM + DTLS-SRTP)"]
  C["Tone Client (Основной телефон)<br/>0 Root · Стандартная песочница Android<br/>Безопасно рядом с банковскими приложениями"]
  S <-->|"E2E AES-256-GCM + WebRTC DTLS-SRTP"| R <-->|"E2E AES-256-GCM + WebRTC DTLS-SRTP"| C
```

- **Физическое разделение на два телефона:** **Tone Client** на вашем основном смартфоне работает **без root** строго внутри стандартной песочницы Android 10–15. **Tone Server** рассчитан на отдельный запасной телефон дома без банков и личных приложений; Magisk нужен только для системных прав AOSP (`CAPTURE_AUDIO_OUTPUT`, `MODIFY_AUDIO_ROUTING`) и контроля заряда — без Xposed/Frida, без чтения других приложений и без телеметрии.
- **Обязательное сквозное шифрование (`AES-256-GCM`) и WebRTC `DTLS-SRTP`** во всех релейных режимах (Cloudflare, VPS и Tone Relay MQTT) с gzip, привязкой направления `AAD` (`c2s`/`s2c`), окном ±5 мин и `ReplayGuard`. Релеи и TURN-серверы не хранят и не видят открытый текст SMS, OTP, контактов, SDP и голос.
- **Одноразовый QR-обмен (5 мин):** постоянный ключ никогда не попадает в QR и сгорает после первого обмена.
- **Защита OTA:** на Tailscale (`8766`) — CIDR `100.64.0.0/10` + loopback, constant-time Bearer, пиннинг IP, запрет редиректов; на релеях — шифрованный WebRTC DTLS/SCTP или E2E-чанки. На сервере всегда проверяются `SHA-256`, `packageName` и подпись (`v1+v2`).
- **Биометрия / PIN устройства:** защищают удалённый терминал, перезапуск Tailscale и перезагрузку Tone Server.
- **Локальные данные:** `android:allowBackup="false"`, `android:dataExtractionRules` (блокировка облака и D2D), `MODE_PRIVATE` `SharedPreferences` (для надёжного автозапуска по `BOOT_COMPLETED` без разблокировки). API-токен Cloudflare хранится только в **Android Keystore (`AES-256-GCM`)**.

---

### Сборка из исходников и подпись релиза

<details>
<summary>Инструкция по сборке (JDK 17, Android SDK 34, Gradle 8.14+) и подписи</summary>

```powershell
$env:ANDROID_HOME = "C:\Android"

# Клиент: тесты и релиз
Set-Location client-app; gradle testReleaseUnitTest assembleRelease --no-daemon

# Сервер: тесты и релиз
Set-Location ..\android-app; gradle testReleaseUnitTest assembleRelease --no-daemon

# Упаковка Magisk ZIP и копирование APK в dist/
Set-Location ..; python magisk-module/pack.py

# Smoke-тесты релеев
node cf-relay/test_worker.mjs
python vps-relay/test_relay.py   # нужны fastapi и httpx
```

**Релизная подпись:** создайте `keystore.properties` в корне (в `.gitignore`) или задайте `TONE_KEYSTORE_PATH`, `TONE_KEYSTORE_PASSWORD`, `TONE_KEY_ALIAS`, `TONE_KEY_PASSWORD`:

```properties
storeFile=C:/path/to/tone-release.jks
storePassword=your-store-password
keyAlias=tone
keyPassword=your-key-password
```

Без ключа `assembleRelease` намеренно завершается ошибкой `GradleException` (для локального теста передайте `-PallowDebugReleaseSigning=true`). **Храните резервную копию release-ключа** — без него Android не позволит обновлять приложения поверх.

</details>

<details>
<summary>Структура репозитория</summary>

| Путь | Назначение |
|---|---|
| `android-app/` | **Tone Server** (`ru.gsmbridge.app`) — Android 10–15 (Magisk priv-app) |
| `client-app/` | **Tone Client** (`ru.gsmbridge.client`) — Android 10–15 |
| `shared/` | Общие Kotlin-модули (14): `MqttE2e`, `SharedHelpers`, `TurnProbe`, `TurnProfile`, `TransportProfile`, `ChannelProbes`, `ApkDeltaCodec`, `PairQrShared`, `AudioCompat`, `ChargeCompat`, `FluidNavBar`, `MotionTokens`, `SetupUi`, `LicensesDialog` |
| `magisk-module/` | Шаблон Magisk-модуля, `pack.py`, `service.sh` и `privapp-permissions-gsmbridge.xml` ([README](magisk-module/README.md)) |
| `cf-relay/` | Cloudflare Worker + SQLite DO + Realtime TURN ([README](cf-relay/README.md)) |
| `vps-relay/` | Headless FastAPI + WSS релей ([README](vps-relay/README.md)) |
| `site/` | Двуязычный статический сайт GitHub Pages (`robots.txt`, `sitemap.xml`, `llms.txt`, JSON-LD) |
| `assets/` | Иконки (`assets/icons/`) и скриншоты (`assets/screenshots/`) |
| `docs/` | [Пример установки на Redmi Note 8 Pro](docs/EXAMPLE_REDMI_NOTE8PRO_RU.md) |
| `COMPATIBILITY.md` | Таблица совместимости устройств сообщества и инструкция по JSON-отчёту |
| `SECURITY.md` | Модель угроз, разделение прав на двух телефонах, список `priv-app`/`su` и проверка сборок |
| `LICENSE` · `DISCLAIMER.md` · `PRIVACY.md` · `CONTRIBUTING.md` · `THIRD_PARTY_NOTICES.md` | Лицензия [MIT + Commons Clause v1.0](LICENSE) (source-available) и правовые документы |

</details>

### Поддержка автора

Если **Tone** оказался полезен, поддержать разработку можно криптовалютой — все реквизиты собраны в [DONATE.md](DONATE.md).
