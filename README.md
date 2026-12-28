<div align="center">

<img src="assets/icons/tone_client_logo.svg" width="96" height="96" alt="Tone Client logo" />

# Tone — Remote SIM (Android ↔ Android)

**🇷🇺 [Русский](#русский) &nbsp;|&nbsp; EN [English](#english)**

![Version](https://img.shields.io/badge/release-v1.1.2-0D7E3C)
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

- **Двусторонние GSM-звонки по WebRTC (Opus FEC/DTX)** с выбором SIM (поддержка 1–4 SIM / eSIM), полноэкранным окном входящего звонка, `Mute`, `Hold`, `DTMF`, автопереключением на **Bluetooth / проводную / USB-гарнитуру** и ручным переключением «Трубка / Динамик / Гарнитура».
- **Полная тишина на серверном телефоне:** режим «Только этот телефон» глушит звонок, динамик и физический микрофон сервера (на MediaTek — через аппаратные параметры `Set_SpeechCall_DL_Mute`/`UL_Mute`, на других SoC — через стандартный AOSP audio mute).
- **Единая карточка «Подключение», «Автоприоритет каналов» и быстрый Offline Parallel Race failover:** настройка, проверка задержки и бесшовное переключение между **Tailscale**, **Cloudflare**, **VPS** и **Tone Relay** в одном месте; мгновенное обнаружение отключения локального Tailscale VPN (`TRANSPORT_VPN`, ≤ 2 с) с автопропуском без отключения тумблера, быстрый 7-секундный перебор с временным cooldown (`150 с`) при сбоях, серверная параллельная гонка каналов при офлайне (`Offline Parallel Race` через 6 с, автосворачивание через 3 мин), авторизованная проверка Cloudflare `GET /status` + серверная телеметрия доступности каналов.
- **Общие TURN-профили с автоприоритетом и параллельным фолбэком (Топ-2):** встроенный **Cloudflare Realtime TURN** (до 1 000 ГБ/мес бесплатно, с графиком остатка через Cloudflare Analytics) и пользовательские TURN-профили (с дробными лимитами ГБ/мес и днём сброса) делятся между Cloudflare и Tone Relay, автоматически ранжируются по доступности, остатку квоты и пингу (`Авто`, по умолчанию включено) и запускаются попарно (Топ-2 включённых) для мгновенного фолбэка при звонках через 4G/5G.
- **Профили, экспорт и импорт (`.tone.json`):** несколько независимых профилей на одном телефоне (все настройки, каналы, TURN, тема, язык и отдельная локальная БД звонков/SMS/контактов), автоимя по модели подключённого сервера (`Redmi Note 8 Pro`, `#1/#2` при дублях), экспорт с шифрованием секретов паролем (`AES-256-GCM + PBKDF2`) или без секретов, импорт в новый или поверх активного профиля.
- **SMS по каждой SIM:** приём и отправка (включая длинные multipart SMS и буквенные имена отправителей), кнопка **«Копировать код»** для 2FA/OTP в пуше и чате, оффлайн-очередь на сервере и автоматическое снятие уведомлений после прочтения/перезвона.
- **USSD, контакты и история вызовов:** синхронизация с сохранением локально добавленных/удалённых контактов, фильтры SIM/пропущенных, нормализация номеров со скобками/пробелами/тире.
- **Быстрая привязка по одноразовому QR (5 минут):** постоянный ключ никогда не попадает в QR.
- **Единая живая диагностика («Проверка связи»):** обновляемая в реальном времени шторка с состоянием активного канала, пингами резервных каналов, готовностью звонков/TURN, правами и SIM/SMS на сервере, статусом аудио Magisk, зарядом батареи и бесплатными тестами входящего/исходящего звонка (эхо) и входящего SMS.
- **Управление сервером и автономность 24/7:**
  - мастер первой настройки (автозапуск под Xiaomi/Samsung/Huawei/Oppo/Vivo/AOSP, отключение экономии батареи, `ROLE_DIALER`, `SYSTEM_ALERT_WINDOW`, `USE_FULL_SCREEN_INTENT`), автопереподключение и тревоги о низком заряде (≤ 15%), перегреве (≥ 42 °C) и отсутствии связи (> 5 мин);
  - **Зарядка до 80% (80% → 60% / обход USB):** защита батареи от вздутия при круглосуточной работе от сети (приоритетный цикл разряда 80% → 60% с автофолбэком на USB bypass/idle, если ядро не поддерживает отключение VBUS; включено по умолчанию);
  - **Отключение системных оптимизаторов OEM** в 1 клик (MIUI PowerKeeper, Huawei PowerGenie, ColorOS/OPlus Battery Killer, Vivo ABE, Samsung Adaptive Battery), универсальный whitelist Doze/AppOps и удалённый перезапуск Tailscale / Tone Server;
  - **Терминал сервера:** удалённый запуск shell-команд на Tone Server с подтверждением биометрией/блокировкой экрана (таймаут 30 с, лимит вывода 256 КБ) и просмотр логов клиента/сервера.
- **Многоканальные OTA-обновления и GitHub Releases:** встроенный проверщик **GitHub Releases** (поддерживает `.apk` и Magisk `.zip`, фоновая проверка каждые 12 ч) + ручная OTA-отправка `Tone Server` с клиента по **любому активному каналу**: быстрый HTTP через Tailscale P2P (порт `8766`), **WebRTC DataChannel** с бинарной дельтой **FastCDC + gzip** через Cloudflare / VPS / Tone Relay (+TURN) или резервный поток **E2E-чанков** — с прогресс-баром, проверкой `SHA-256`, `packageName` и подписи (`v1+v2`).
- **Интерфейс:** светлая, тёмная и системная («Авто») темы оформления, выбор языка (RU/EN) и плавающая адаптивная панель навигации.

### Способы подключения

| Режим | Нужен ПК / свой сервер? | Шифрование / NAT | Особенности |
|---|---|---|---|
| **Tailscale P2P** *(рекомендуется)* | Нет (нужен аккаунт Tailscale) | Прямая приватная P2P-сеть WireGuard (`100.64.0.0/10`) | Самый стабильный прямой канал между двумя вашими телефонами; быстрый локальный HTTP OTA на порт `8766` |
| **Cloudflare Workers + TURN** | **Нет** (автодеплой в 1 касание из Tone Client, без GitHub и ПК) | E2E `AES-256-GCM` + Cloudflare Realtime TURN (1 000 ГБ/мес бесплатно) | Автосоздание Worker, `PHONE_TOKEN` и TURN по API-токену; подробнее: [cf-relay/README.md](cf-relay/README.md) |
| **Tone Relay (MQTT + E2E)** | **Нет** (публичные WSS-брокеры EMQX / HiveMQ) | E2E `AES-256-GCM` + случайный 128-битный топик | Без аккаунтов; SMS и управление сразу, для звонков нужен TURN-профиль (публичные брокеры без SLA — см. ниже) |
| **Headless VPS Relay** | Да (свой VPS с Docker/systemd) | E2E `AES-256-GCM` + автообновление динамического TURN (опц. coturn) | Без веб-интерфейса и БД; одноразовый QR (`/ws/bridge/pair`); см. [vps-relay/README.md](vps-relay/README.md) |

### Совместимость и проверенное железо

- **Tone Server:** **Android 10+ (Android 10–15)**, `arm64-v8a`, **Root / Magisk** (обязательно для `priv-app` прав `CAPTURE_AUDIO_OUTPUT` и `MODIFY_AUDIO_ROUTING`).
- **Tone Client:** **Android 10–15**, `arm64-v8a`, root **не нужен**.

#### Проверено вживую
| Устройство | Чипсет | Android / Оболочка | Magisk | Результат |
|---|---|---|---|---|
| **Xiaomi Redmi Note 8 Pro (`begonia`)** | MediaTek Helio G90T (`mt6785`) | Android 10, MIUI Global `V12.0.2.0.QGGMIXM` | v27.0 | ✅ Dual SIM, WebRTC RX/TX, `DL_Mute`/`UL_Mute` (полная тишина рядом с сервером), лимит заряда 80%→60%, SMS/USSD/OTA |
| **Клиентские смартфоны** | Разные | Android 12–15 | Не нужен | ✅ Звонки, гарнитура/BT, SMS/OTP, QR, автодеплой CF, многоканальный OTA |

#### Как это работает на сервере с Android 11–15 и других моделях
- Сервер собирается с `minSdk = 29`, `targetSdk = 29` и `compileSdk = 34`, чтобы избежать жёстких ограничений Android 14/15 на запуск `foregroundServiceType="phoneCall|microphone"` из фона и сохранить **100% прежнее поведение на Android 10 / MIUI 12**.
- При этом код автоматически адаптирован под новые API Android 11–15: `POST_NOTIFICATIONS` (API 33+), `READ_PHONE_NUMBERS` (API 30+), `SmsManager.createForSubscriptionId` (API 31+), `ConnectivityManager` вместо устаревшего `WifiManager.connectionInfo` и отображение сети `5G`.
- **Автоопределение оболочки и чипсета:** `Tone Server` сам определяет семейство прошивки (`MIUI/HyperOS`, `OneUI`, `EMUI/MagicOS`, `ColorOS/OxygenOS`, `OriginOS/Funtouch`, `AOSP`) и чипсет (**MediaTek** vs прочие). На MediaTek аппаратная заглушка `DL_Mute`/`UL_Mute` включена по умолчанию; на Qualcomm / Exynos / Tensor она выключена по умолчанию (можно включить вручную) и используется стандартное приглушение AOSP.
- **Проверка совместимости новой модели за 10 секунд:** откройте `Tone Server → Настройки → Диагностика и журнал` во время обычного звонка и нажмите кнопки **`Тест RX (3с)`**, **`Тест TX (2/3)`** и **`Тест тишины (DL_Mute)`** — они сразу покажут, доступны ли `VOICE_DOWNLINK` и `TYPE_TELEPHONY` в вашей прошивке.
- *Ограничение:* работа на живом сервере с Android 11–15 и не-MediaTek SoC пока не проверялась на реальном устройстве — на некоторых прошивках вендор ограничивает захват `VOICE_DOWNLINK` или вывод в `TYPE_TELEPHONY`.

### Быстрый старт (с нуля)

#### Шаг 1 — Установите `Tone Server` на второй телефон (с Magisk)
1. Скачайте **`tone-server-privapp-vX.Y.Z.zip`** из раздела **[Releases](https://github.com/mklkn/tone/releases/latest)** *(пример прошивки Magisk на Redmi Note 8 Pro: [docs/EXAMPLE_REDMI_NOTE8PRO_RU.md](docs/EXAMPLE_REDMI_NOTE8PRO_RU.md))*.
2. Откройте **Magisk → Модули → Установить из хранилища**, выберите скачанный `.zip` и перезагрузите телефон.
3. Запустите **Tone Server** и пройдите все зелёные кнопки мастера настройки (разрешения, автозапуск, батарея без ограничений, звонилка по умолчанию).
4. На главной вкладке **`Сервер`** убедитесь, что строка **«✓ Аудио звонков: готово»** зелёная.

#### Шаг 2 — Установите `Tone Client` на основной телефон (без root)
1. Скачайте **`tone-client.apk`** из раздела **[Releases](https://github.com/mklkn/tone/releases/latest)** и установите.
2. Откройте приложение и включите все пункты мастера (микрофон, уведомления, Bluetooth, поверх приложений, полноэкранные звонки, батарея без ограничений).

#### Шаг 3 — Первое подключение (самый простой путь через Tone Relay) и добавление каналов

> [!TIP]
> **Самый быстрый старт с нуля:** на чистой установке **Tone Server** (если Tailscale ещё не запущен) автоматически выбирается **Tone Relay**. Достаточно отсканировать **1 QR-код** — и за 10 секунд у вас уже есть зашифрованная связь, SMS и удалённое управление. После этого **Cloudflare + TURN**, **Tailscale** и **VPS** добавляются прямо с телефона **Tone Client** (сервер настраивается удалённо сам!).

**3A. Быстрый старт через Tone Relay *(1 QR-код без аккаунтов и ПК — SMS и управление сразу)***
1. На **Tone Server** (вкладка **`Сервер`**) нажмите **«Запустить сервер»** → **«Показать QR-код (5 мин)»** *(если ранее был выбран другой режим, переключитесь на **Tone Relay** в Настройках — поля брокера оставьте пустыми для EMQX + резерва HiveMQ)*.
2. На **Tone Client → Настройки → Подключение** нажмите **«Сканировать QR-код с Tone Server»** (или иконку QR-кода в шапке, если другой канал уже настроен).
3. Готово: SMS, контакты и управление сервером уже работают! Для **голосовых звонков** добавьте **Cloudflare + TURN** (шаг 3B, 1 клик) или **Tailscale** (шаг 3C), либо подключите TURN-профиль в **Tone Client → Настройки → Подключение → Tone Relay → TURN-серверы (для звонков)**.

> [!WARNING]
> Публичные MQTT-брокеры (`broker.emqx.io`, `broker.hivemq.com`) — это сторонние тестовые песочницы без SLA, не предназначенные для корпоративных или чувствительных задач. Даже при сквозном шифровании `AES-256-GCM` брокер видит IP-адреса и временные метаданные подключений. Для постоянной работы и голоса используйте Cloudflare Workers, Tailscale, собственный MQTT-брокер или свой VPS.

**3B. Cloudflare Workers + TURN *(рекомендуется для 4G/5G звонков — без Tailscale, GitHub и ПК)***

- **Вариант 1 (рекомендуется) — автодеплой в 1 касание прямо из Tone Client:**
  1. Откройте **Tone Client → Настройки → Подключение → Cloudflare** и нажмите **«1. Получить API-токен Cloudflare»**.
  2. Войдите в бесплатный аккаунт Cloudflare — права (**Account → Workers Scripts: Edit**, **Account Settings: Read**, **Account Analytics: Read**, **Realtime Admin / Realtime: Edit** — проверьте, что Realtime указан для 4G/5G TURN, а Account Analytics — для отображения остатка 1 000 ГБ), имя `Tone` и `All accounts` предзаполняются автоматически. Прокрутите вниз → **Continue to summary → Create Token → Copy**.
  3. Вставьте токен в **Tone Client** и нажмите **«2. Развернуть и добавить в резерв»** (~4 с) — клиент сам создаст Worker `tone-cf-relay`, настроит `PHONE_TOKEN` и бесплатный **Cloudflare Realtime TURN** (1 000 ГБ/мес), проверит канал и передаст настройки на **Tone Server** автоматически (если клиент уже подключён через Tone Relay или Tailscale). Если сервер офлайн — вставьте созданный URL и `PHONE_TOKEN` в **Tone Server**, запустите сервер и отсканируйте одноразовый QR.
- **Вариант 2 (CLI для разработчиков):** `cd cf-relay && npx wrangler deploy` + `npx wrangler secret put PHONE_TOKEN` (и опционально `TURN_KEY_ID` / `TURN_KEY_API_TOKEN`). Подробнее — в [cf-relay/README.md](cf-relay/README.md).

**3C. Tailscale P2P *(самый стабильный прямой канал + локальный HTTP OTA на порт 8766)***
1. Установите приложение **Tailscale** (Google Play) на **оба** телефона, войдите в **один и тот же** аккаунт и включите VPN (у каждого телефона появится адрес `100.x.x.x`).
2. **Если клиент уже подключён (например, через Tone Relay или Cloudflare):** откройте **Tone Client → Настройки → Подключение → Tailscale**, оставьте поля пустыми и нажмите **«Проверить и сохранить в резерв»** — Tone Server сам определит свой `100.x.x.x:8765` и передаст его клиенту.
3. **Если подключаетесь сразу по Tailscale:** на **Tone Server** выберите режим *Tailscale* → **«Запустить сервер»** → **«Показать QR-код (5 мин)»** → отсканируйте в **Tone Client**.

**3D. Свой VPS *(если нужен собственный сервер-посредник)***
1. На вашем Linux VPS с доменом и Docker выполните установку из [vps-relay/README.md](vps-relay/README.md) (скачать файлы → сгенерировать токены → заполнить `.env` → `docker compose up -d --build` → настроить HTTPS/WSS прокси Nginx или Caddy).
2. **Если клиент уже подключён по другому каналу:** откройте **Tone Client → Настройки → Подключение → VPS**, введите `https://ваш-домен` и **`PHONE_TOKEN`** и нажмите **«Проверить и сохранить в резерв»**.
3. **Либо с нуля через QR:** на **Tone Server → Настройки → VPS** введите `https://ваш-домен` и **`PHONE_TOKEN`** в поле *«Токен телефона VPS (PHONE_TOKEN)»* → **«Сохранить и применить»** → **«Запустить сервер»** → **«Показать QR-код (5 мин)»** → отсканируйте в **Tone Client**.

#### Шаг 4 — Обновления
- Репозиторий **`mklkn/tone`** уже встроен в **Tone Client → Настройки → Обновления** (поддерживаются `.apk` и Magisk `.zip`).
- Тумблер **«Автообновление с GitHub»** включён по умолчанию: приложение проверяет новые релизы **каждые 12 часов** в фоне и присылает push-уведомление (можно отключить в Настройках). Прогресс скачивания, загрузки и установки отображается в шторке.
- Как **обновления с GitHub**, так и **ручная OTA-отправка `.apk`/`.zip`** на `Tone Server` работают во **всех 4 режимах**: через прямой HTTP на Tailscale (порт `8766`), через быстрый **WebRTC DataChannel** (бинарная дельта FastCDC + gzip) на Cloudflare / VPS / Tone Relay (+TURN), либо через резервный E2E-поток чанков.

#### Шаг 5 — Профили, экспорт и импорт (перенос на другой телефон или несколько серверов)
- В **Tone Client → Настройки → Профили** (над карточкой «Автор и поддержка») можно создавать, переименовывать, переключать и удалять независимые профили.
- **Полная изоляция:** каждый профиль хранит собственный набор каналов, TURN-серверов, настроек звонков, темы, языка и **отдельную локальную базу звонков, SMS и контактов** (`gsm_client_p_<id>.db`). При обновлении приложения текущие настройки и история без потерь становятся первым профилем.
- **Автоимя и нумерация:** новый профиль стартует как `Профиль`, а после подключения автоматически берёт модель подключённого сервера (например `Redmi Note 8 Pro`), если его не переименовали вручную. Одинаковые имена автоматически нумеруются (`#1`, `#2`); если остаётся один профиль с таким именем — номер снимается.
- **Экспорт (`.tone.json`):** выберите любой профиль и сохраните файл через системный файловый менеджер. Тумблер **«Включить ключи и пароли»** (включён по умолчанию) шифрует все токены и пароли внутри файла с помощью `AES-256-GCM` и `PBKDF2-HMAC-SHA256` (210 000 итераций) по заданному паролю; при выключении секреты в файл не попадают вовсе.
- **Импорт:** выберите `.tone.json` на этом или другом телефоне — можно **создать новый профиль** (не трогая существующие) или **перезаписать активный профиль**. Импорт атомарен («всё или ничего»): повреждённый файл или неверный пароль не меняют текущие настройки, неизвестные поля новых версий пропускаются, а отсутствующие или некорректные значения заменяются значениями по умолчанию только для конкретного поля.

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

Если ключ не указан, `assembleRelease` намеренно завершается ошибкой `GradleException`, чтобы случайно не выпустить релиз на debug-ключе; для локальной тестовой сборки передайте `-PallowDebugReleaseSigning=true` явно. **Обязательно сохраняйте резервную копию вашего release-ключа** — без него Android не позволит обновлять установленные APK поверх.

### Безопасность

- **E2E-шифрование (`AES-256-GCM`)** в режимах Cloudflare, VPS и Tone Relay (MQTT) с gzip-сжатием, привязкой направления (`AAD`: `c2s`/`s2c`), проверкой метки времени (±5 мин) и защитой от повторов (`ReplayGuard`).
- **Одноразовый QR-обмен (5 мин):** QR содержит только временный ключ; постоянный ключ передаётся один раз и сгорает после первого использования.
- **Защита многоканального OTA:** на Tailscale (порт `8766`) — доступ строго из диапазона `100.64.0.0/10` и loopback, постоянновременная проверка Bearer-токена, пиннинг разрешённого IP и запрет HTTP-редиректов; на релеях — шифрованный WebRTC DTLS/SCTP DataChannel или `AES-256-GCM` E2E-чанки. Во всех каналах на сервере проверяются `SHA-256`, `packageName` и сертификат подписи (`v1+v2`).
- **Защита терминала и перезапусков сервера:** доступ к удалённому shell, перезапуск Tailscale и перезагрузка Tone Server в Tone Client защищены системной биометрией / PIN-кодом устройства.
- **Локальное хранилище и экспорт профилей:** оба приложения используют `android:allowBackup="false"`, `android:dataExtractionRules` (блокируя облачный и D2D-экспорт) и `MODE_PRIVATE` `SharedPreferences` (сознательный выбор для бесперебойного запуска по `BOOT_COMPLETED` после перезагрузки без ручной разблокировки). API-токен Cloudflare хранится зашифрованным в **Android Keystore (`AES-256-GCM`)** только локально на устройстве. При экспорте профиля в `.tone.json` пароли и токены никогда не записываются открытым текстом — они либо шифруются `AES-256-GCM + PBKDF2-HMAC-SHA256` (210 000 итераций), либо полностью исключаются из файла.
- **VPS и Cloudflare:** релеи работают без хранения и никогда не видят открытый текст SMS, OTP, контактов и SDP.

### Структура репозитория

| Путь | Назначение |
|---|---|
| `android-app/` | **Tone Server** (`ru.gsmbridge.app`) — Android 10+ (Magisk priv-app) |
| `client-app/` | **Tone Client** (`ru.gsmbridge.client`) — Android 10–15 |
| `shared/` | Общий код (12 модулей): `MqttE2e.kt`, `SharedHelpers.kt`, `TurnProbe.kt`, `TurnProfile.kt`, `TransportProfile.kt`, `ChannelProbes.kt`, `ApkDeltaCodec.kt`, `PairQrShared.kt`, `FluidNavBar.kt`, `MotionTokens.kt`, `SetupUi.kt`, `LicensesDialog.kt` |
| `magisk-module/` | Шаблон Magisk-модуля, `pack.py`, `service.sh` и `privapp-permissions-gsmbridge.xml` ([README](magisk-module/README.md)) |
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

- **Two-way WebRTC GSM calls (Opus FEC/DTX)** with Multi-SIM selection (up to 4 SIMs / eSIM), full-screen incoming call UI, `Mute`, `Hold`, `DTMF`, automatic **Bluetooth / wired / USB headset** routing, and manual Earpiece / Speaker / Headset toggle.
- **Silent server phone:** "This phone only" mode mutes the ringer, speaker, and physical microphone on the server device (hardware `Set_SpeechCall_DL_Mute`/`UL_Mute` on MediaTek; standard AOSP audio mute fallback on other chipsets).
- **Unified Connection, Auto-Priority & fast Offline Parallel Race failover:** manage **Tailscale**, **Cloudflare**, **VPS**, and **Tone Relay** in one place; instant local Tailscale VPN loss detection (`TRANSPORT_VPN`, ≤ 2s) skipping dead P2P without toggling it off, 7s priority sweep with `150s` failure cooldown, server-side **Offline Parallel Race** (triggers after 6s offline / 0s on server Tailscale drop, collapses after 3 min to save battery & CF DO quota), authenticated Cloudflare `GET /status` probes, and server channel health telemetry.
- **Shared TURN profiles with Auto-Priority & Top-2 parallel failover:** built-in **Cloudflare Realtime TURN** (up to 1,000 GB/mo free, with remaining quota via Cloudflare Analytics) and custom TURN profiles (with decimal monthly GB limits and reset day) are shared across Cloudflare and Tone Relay, automatically ranked by availability, remaining quota, and latency (`Auto`, on by default), and executed with Top-2 parallel failover for reliable 4G/5G voice calls.
- **Profiles, Export & Import (`.tone.json`):** multiple isolated profiles on one phone (all settings, channels, TURN, theme, language, and a dedicated local SQLite DB for calls/SMS/contacts), auto-naming from the connected server's model (`Redmi Note 8 Pro`, `#1/#2` on duplicates), password-encrypted (`AES-256-GCM + PBKDF2`) or secret-free export, and import as a new profile or overwriting the active profile.
- **Multi-SIM SMS & OTP:** incoming/outgoing SMS (including multipart and alphanumeric sender IDs), one-tap **Copy code** button for 2FA/OTP codes, server-side offline SMS queue, and automatic notification dismissal on read/callback.
- **USSD, contacts & call history:** sync with preserved local additions/deletions, SIM/missed filters, and flexible phone-number normalization.
- **5-minute one-time QR pairing:** permanent keys are never embedded inside QR codes.
- **Unified live Diagnostics (`Check connection` → `Connection check`):** live-updating Material 3 bottom sheet inspecting active channel status, backup channel latency pings, voice/TURN readiness, server SIM/SMS readiness, Magisk priv-app audio status, server battery, client permissions, plus zero-cost incoming/outgoing echo call tests and test incoming SMS.
- **Server management & 24/7 unattended operation:**
  - first-run setup wizard (OEM autostart for Xiaomi/Samsung/Huawei/Oppo/Vivo + AOSP, battery exemption, `ROLE_DIALER`, overlays, full-screen intents), auto-reconnect, and low-battery (≤ 15%), overheat (≥ 42 °C), and offline (> 5 min) alerts;
  - **Charge Limit 80% → 60% (USB bypass/discharge):** prevents battery swelling on 24/7 plugged-in server phones (prefers 80% → 60% VBUS discharge and falls back to USB bypass/idle on kernels without input-suspend; enabled by default);
  - **One-tap OEM background killer disable** (MIUI PowerKeeper, Huawei PowerGenie, ColorOS/OPlus Battery Killer, Vivo ABE, Samsung Adaptive Battery), universal Doze/AppOps whitelist, and remote Tailscale / Tone Server restart;
  - **Server Terminal:** authenticated remote shell runner on Tone Server protected by device biometrics/PIN (`30s` timeout, `256 KB` cap), plus combined client/server logs viewer.
- **Multi-channel OTA & GitHub Releases:** built-in **GitHub Releases** auto-updater (12-hour background check, supports `.apk` and Magisk `.zip`) plus manual `.apk`/`.zip` server OTA over **any active channel** — direct HTTP over Tailscale P2P (port `8766`), **WebRTC DataChannel** with shift-invariant **FastCDC binary delta + gzip** over Cloudflare / VPS / Tone Relay (+TURN), or flow-controlled **E2E chunk fallback** — with progress notifications, `SHA-256`, `packageName`, and `v1+v2` signing certificate verification.
- **UI & navigation:** Light, Dark, and System Auto themes, RU/EN language switcher, and floating adaptive-pill navigation bar.

### Transport Modes

| Mode | PC / VPS needed? | Encryption / NAT | Notes |
|---|---|---|---|
| **Tailscale P2P** *(recommended)* | No (Tailscale account) | Direct private WireGuard P2P (`100.64.0.0/10`) | Most reliable direct link between your own phones; fast local HTTP OTA on port `8766` |
| **Cloudflare Workers + TURN** | **No** (1-tap in-app auto-deploy from Tone Client, no GitHub or PC) | E2E `AES-256-GCM` + Cloudflare Realtime TURN (1,000 GB/mo free) | Auto-creates Worker, `PHONE_TOKEN` & TURN via API token; see [cf-relay/README.md](cf-relay/README.md) |
| **Tone Relay (MQTT + E2E)** | **No** (public WSS brokers EMQX / HiveMQ) | E2E `AES-256-GCM` + 128-bit hashed topic | Zero accounts; SMS & controls work immediately, voice calls require a TURN profile (public brokers have no SLA — see warning below) |
| **Headless VPS Relay** | Yes (Docker / systemd) | E2E `AES-256-GCM` + automatic dynamic TURN refresh (optional coturn) | No web UI or DB; one-time QR (`/ws/bridge/pair`); see [vps-relay/README.md](vps-relay/README.md) |

### Compatibility & Tested Hardware

- **Tone Server:** **Android 10+ (Android 10–15)**, `arm64-v8a`, **Root / Magisk** (required for privileged `CAPTURE_AUDIO_OUTPUT` and `MODIFY_AUDIO_ROUTING` permissions).
- **Tone Client:** **Android 10–15**, `arm64-v8a`, **no root required**.

#### Verified Hardware
| Device | SoC | Android / ROM | Magisk | Status |
|---|---|---|---|---|
| **Xiaomi Redmi Note 8 Pro (`begonia`)** | MediaTek Helio G90T (`mt6785`) | Android 10, MIUI Global `V12.0.2.0.QGGMIXM` | v27.0 | ✅ Dual SIM, WebRTC RX/TX, `DL_Mute`/`UL_Mute` (fully silent server), 80%→60% charge limit, SMS/USSD/OTA |
| **Client devices** | Various | Android 12–15 | Not needed | ✅ Calls, BT/wired headsets, SMS/OTP, QR, CF auto-deploy, multi-channel OTA |

#### Android 11–15 & Non-MediaTek Devices
- `Tone Server` keeps `minSdk = 29`, `targetSdk = 29`, and `compileSdk = 34` to avoid Android 14/15 background-start restrictions on `phoneCall|microphone` foreground services while keeping **exact existing behavior on Android 10 / MIUI 12**.
- Modern APIs are handled conditionally for Android 11–15: `POST_NOTIFICATIONS` (API 33+), `READ_PHONE_NUMBERS` (API 30+), `SmsManager.createForSubscriptionId` (API 31+), `ConnectivityManager` (replacing deprecated `WifiManager.connectionInfo`), and `5G` network reporting.
- **Automatic ROM & chipset detection:** detects `MIUI/HyperOS`, `OneUI`, `EMUI/MagicOS`, `ColorOS/OxygenOS`, `OriginOS/Funtouch`, and `AOSP`, as well as **MediaTek** vs other SoCs. MediaTek HAL `DL_Mute`/`UL_Mute` defaults to **on** on MediaTek and **off** (still toggleable) on Qualcomm / Exynos / Tensor.
- **Test any phone in 10 seconds:** during a normal cellular call, open `Tone Server → Settings → Diagnostics & log` and use the three built-in buttons — **`Test RX (3s)`**, **`Test TX (2/3)`**, and **`Silence test (DL_Mute)`** — to confirm `VOICE_DOWNLINK` and `TYPE_TELEPHONY` routing work on your firmware.
- *Disclaimer:* server operation on live Android 11–15 and non-MediaTek hardware has not yet been field-tested; some OEM ROMs restrict `VOICE_DOWNLINK` capture or `TYPE_TELEPHONY` playback.

### Quick Start (from scratch)

#### Step 1 — Install `Tone Server` on the spare rooted phone (Magisk)
1. Download **`tone-server-privapp-vX.Y.Z.zip`** from **[Releases](https://github.com/mklkn/tone/releases/latest)** *(Redmi Note 8 Pro example in Russian: [docs/EXAMPLE_REDMI_NOTE8PRO_RU.md](docs/EXAMPLE_REDMI_NOTE8PRO_RU.md))*.
2. Open **Magisk → Modules → Install from storage**, select the `.zip`, and reboot.
3. Open **Tone Server** and complete the setup wizard (permissions, autostart, unrestricted battery, default dialer).
4. On the **`Server`** tab verify the green badge **“✓ Call audio: ready”**.

#### Step 2 — Install `Tone Client` on your main phone (no root)
1. Download and install **`tone-client.apk`** from **[Releases](https://github.com/mklkn/tone/releases/latest)**.
2. Complete the setup wizard (microphone, notifications, Bluetooth, overlays, full-screen calls, unrestricted battery).

#### Step 3 — First Connection (fastest path via Tone Relay) & adding transports

> [!TIP]
> **Fastest onboarding from scratch:** on a fresh install of **Tone Server** (when Tailscale is not running yet), **Tone Relay** is selected automatically. Scan **1 QR code** to get an E2E-encrypted link, SMS, and server control in ~10 seconds — then add **Cloudflare + TURN**, **Tailscale**, or **VPS** in 1 tap from **Tone Client** (Tone Server is provisioned remotely!).

**3A. Fast start via Tone Relay *(1 QR code, zero accounts or PC — SMS & controls immediately)***
1. On **Tone Server** (**`Server`** tab), tap **Start server** → **Show QR code (5 min)** *(if another mode was previously selected, choose **Tone Relay** in Settings and leave broker blank for public EMQX + HiveMQ fallback)*.
2. On **Tone Client → Settings → Connection**, tap **Scan QR code from Tone Server** (or the header QR icon if another channel is already configured).
3. Done — SMS, contacts, and remote controls work immediately! To enable **voice calls**, add **Cloudflare + TURN** (Step 3B, 1 tap) or **Tailscale** (Step 3C), or add a TURN profile under **Tone Client → Settings → Connection → Tone Relay → TURN servers (voice calls)**.

> [!WARNING]
> Public MQTT brokers (`broker.emqx.io`, `broker.hivemq.com`) are third-party test sandboxes with no SLA and are not intended for corporate or sensitive workloads. Even with `AES-256-GCM` end-to-end encryption, the broker still observes IP addresses and timing metadata. Use Cloudflare Workers, Tailscale, your own MQTT broker, or a self-hosted VPS for regular use and voice calls.

**3B. Cloudflare Workers + TURN *(recommended for 4G/5G calls — no Tailscale, no GitHub, no PC)***

- **Option 1 (Recommended) — 1-tap in-app auto-deploy from Tone Client:**
  1. Open **Tone Client → Settings → Connection → Cloudflare** and tap **1. Get Cloudflare API token**.
  2. Sign in to a free Cloudflare account — permissions (**Account → Workers Scripts: Edit**, **Account Settings: Read**, **Account Analytics: Read**, **Realtime Admin / Realtime: Edit** — verify Realtime is listed for 4G/5G TURN and Account Analytics for the 1,000 GB usage bar), token name `Tone`, and `All accounts` are pre-filled automatically. Scroll down → **Continue to summary → Create Token → Copy**.
  3. Paste the token in **Tone Client** and tap **2. Deploy & add to backup** (~4 sec) — Tone Client automatically creates the `tone-cf-relay` Worker + SQLite Durable Object, sets `PHONE_TOKEN`, provisions free **Cloudflare Realtime TURN** (1,000 GB/mo), and pushes the verified config to Tone Server automatically (when already connected via Tone Relay or Tailscale). If configuring while offline, paste the created URL and `PHONE_TOKEN` into **Tone Server**, start the server, and scan the 5-minute QR.
- **Option 2 (CLI deploy):** `cd cf-relay && npx wrangler deploy` + `npx wrangler secret put PHONE_TOKEN` (plus optional `TURN_KEY_ID` / `TURN_KEY_API_TOKEN`). See [cf-relay/README.md](cf-relay/README.md).

**3C. Tailscale P2P *(most reliable direct link + local HTTP OTA on port 8766)***
1. Install **Tailscale** (Google Play) on **both** phones, sign into the **same** account, and enable VPN (confirm each shows a `100.x.x.x` IP).
2. **If already connected (e.g. via Tone Relay or Cloudflare):** open **Tone Client → Settings → Connection → Tailscale**, leave fields empty, and tap **Verify & save to backup** — Tone Server auto-detects its `100.x.x.x:8765` address and pushes it to Tone Client.
3. **Or pair directly over Tailscale:** select *Tailscale* on **Tone Server** → **Start server** → **Show QR code (5 min)** → scan in **Tone Client**.

**3D. Self-hosted VPS**
1. Follow the Docker + HTTPS/WSS reverse-proxy (Nginx/Caddy) setup in [vps-relay/README.md](vps-relay/README.md).
2. **If already connected via another channel:** open **Tone Client → Settings → Connection → VPS**, enter both `https://your-domain` and **`PHONE_TOKEN`**, and tap **Verify & save to backup**.
3. **Or pair via QR:** on **Tone Server → Settings → VPS**, enter `https://your-domain` and paste **`PHONE_TOKEN`** into **VPS phone token (PHONE_TOKEN)** → **Save & apply** → **Start server** → **Show QR code (5 min)** → scan in **Tone Client**.

#### Step 4 — Updates
- **`mklkn/tone`** is built into **Tone Client → Settings → Updates** (supports `.apk` and Magisk `.zip`).
- **Auto-update from GitHub** is enabled by default (`Tone Client` checks every **12 hours** in the background and notifies you; can be toggled off in Settings). Download, upload, and install progress also appear in the notification shade.
- Both **GitHub Releases updates** and **manual `.apk`/`.zip` OTA uploads** to `Tone Server` work across **all 4 modes**: direct HTTP fast path over Tailscale (port `8766`), **WebRTC DataChannel** (FastCDC binary delta + gzip) over Cloudflare / VPS / Tone Relay (+TURN), or flow-controlled E2E chunk fallback.

#### Step 5 — Profiles, Export & Import (multiple servers or switching phones)
- Open **Tone Client → Settings → Profiles** (above the Support card) to create, switch, rename, or delete independent profiles.
- **Complete isolation:** each profile stores its own channels, TURN profiles, call/update settings, theme, language, and a **separate local SQLite database for calls, SMS, and contacts** (`gsm_client_p_<id>.db`). Upgrading an existing installation automatically wraps your current settings and database as Profile 1 without data loss.
- **Auto-naming & numbering:** a new empty profile starts as `Profile` and automatically adopts the connected server's device model (e.g., `Redmi Note 8 Pro`) unless manually renamed. Duplicate names receive `#1`, `#2` suffixes; when only one profile with that base name remains, the suffix is removed.
- **Export (`.tone.json`):** pick any profile and save via the Android file picker (SAF). **Include keys and passwords** (on by default) encrypts all tokens and TURN passwords using `AES-256-GCM` + `PBKDF2-HMAC-SHA256` (210,000 iterations) with your chosen password; turning it off omits all secrets completely.
- **Import:** pick a `.tone.json` file on the same or another phone and choose **Create new profile** (preserving existing ones) or **Overwrite active profile**. Import is atomic (all-or-nothing): corrupted files or wrong passwords never alter existing settings, unknown fields from newer versions are ignored, and missing/invalid fields safely fall back to per-field defaults.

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

To sign release builds, create a gitignored `keystore.properties` in the repo root (or set `TONE_KEYSTORE_PATH`, `TONE_KEYSTORE_PASSWORD`, `TONE_KEY_ALIAS`, `TONE_KEY_PASSWORD`). When no release keystore is provided, `assembleRelease` intentionally fails with `GradleException` unless `-PallowDebugReleaseSigning=true` is passed explicitly for local testing. **Back up your release keystore safely** — Android blocks in-place upgrades if the signing key changes.

### Security Model

- **AES-256-GCM E2E encryption** (Cloudflare, VPS & Tone Relay modes) with gzip compression, directional AAD (`c2s`/`s2c`), ±5-minute timestamp validation, and `ReplayGuard`.
- **One-time 5-minute QR pairing** — permanent keys are never placed in QR codes.
- **Hardened multi-channel OTA** — Tailscale HTTP (port `8766`) enforces Tailscale/loopback CIDR, constant-time Bearer auth, resolved-IP pinning, and disabled redirects; relay OTA streams over encrypted WebRTC DTLS/SCTP DataChannel or `AES-256-GCM` E2E chunks. Every path verifies `SHA-256`, `packageName`, and `v1+v2` signing certificate match before install.
- **Authenticated Server Terminal & Restarts** — remote shell access, Tailscale restart, and Tone Server reboot require device biometric/PIN confirmation.
- **Stateless blind relays** — neither Cloudflare Worker nor VPS relay sees plaintext SMS, OTPs, contacts, or SDP, and neither stores or logs them.
- **Local storage & profile backups** — `android:allowBackup="false"` and `android:dataExtractionRules` (blocking both cloud backup and D2D transfer) with `MODE_PRIVATE` `SharedPreferences` (chosen intentionally for reliable unattended `BOOT_COMPLETED` startup after power loss). Your Cloudflare API token is stored encrypted via **Android Keystore (`AES-256-GCM`)** on-device only. Exported `.tone.json` profile files never contain plaintext secrets — tokens and passwords are either encrypted with `AES-256-GCM + PBKDF2-HMAC-SHA256` (210,000 iterations) or excluded entirely.

### Repository Layout

| Path | Purpose |
|---|---|
| `android-app/` | **Tone Server** (`ru.gsmbridge.app`) — Android 10+ (Magisk priv-app) |
| `client-app/` | **Tone Client** (`ru.gsmbridge.client`) — Android 10–15 |
| `shared/` | Shared Kotlin modules (12): `MqttE2e.kt`, `SharedHelpers.kt`, `TurnProbe.kt`, `TurnProfile.kt`, `TransportProfile.kt`, `ChannelProbes.kt`, `ApkDeltaCodec.kt`, `PairQrShared.kt`, `FluidNavBar.kt`, `MotionTokens.kt`, `SetupUi.kt`, `LicensesDialog.kt` |
| `magisk-module/` | Magisk module template, `pack.py`, `service.sh` & `privapp-permissions-gsmbridge.xml` ([README](magisk-module/README.md)) |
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
