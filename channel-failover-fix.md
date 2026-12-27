# Tone v1.1.0 — Channel Failover, Tone Relay Fast Onboarding & Full Docs/Guides Overhaul (`channel-failover-fix`)

## Overview
Комплексный релиз **v1.1.0** (`versionCode = 25`), закрывающий четыре задачи:
1. **Надёжный failover между каналами (Случай 1):** устранение борьбы между автоприоритетом и `FailoverScheduler`, 15-секундных зависаний на выключенном Tailscale и 140-секундного split-brain UTC-слотов при рассинхроне профилей в офлайне.
2. **Честная диагностика Cloudflare (Случай 2):** замена «слепого» `/healthz` на обратно совместимый `GET /status` + failure cooldown + серверная телеметрия доступности каналов.
3. **Упрощённый первый вход через Tone Relay:** умный дефолт Tone Relay на чистой установке без Tailscale, чтобы новичок подключался по 1 QR-коду за 10 секунд, а дальше настраивал Cloudflare + TURN, Tailscale и VPS в 1 клик прямо с телефона клиента.
4. **Полная актуализация всех инструкций, локализации и юридических текстов:** исправление всех расхождений, найденных аудитом в документации репозитория и встроенных строках RU/EN, пересборка `v1.1.0` и подготовка двуязычного описания релиза (RU + EN).

### Утверждённые архитектурные решения (`/grill-me`)
1. **Серверный failover — Вариант B (Offline Parallel Race):** в онлайне Tone Server держит 1 активный транспорт. При потере клиента `> 6 с` (или `0 с` при падении серверного Tailscale) сервер временно поднимает все включённые каналы параллельно, атомарно фиксируется на победителе после E2E-рукопожатия и сразу закрывает проигравшие сокеты; через `3 мин` офлайна сворачивается в экономный режим.
2. **Клиентский failover — Мгновенный пропуск мёртвого VPN + быстрый перебор (6–8 с):** отслеживание `TRANSPORT_VPN` и `ClientLogic.hasLocalTailscaleInterface()` (`100.64.0.0/10`); при отсутствии локального VPN немедленная отмена P2P (тумблер пользователя остаётся ВКЛ), последовательный перебор остальных включённых каналов (`7 с` на канал) и автоматический возврат при включении VPN.
3. **Проверка Cloudflare — Гибрид с обратной совместимостью:** авторизованный `GET /status` в `cf-relay/src/index.js` (`CLIENT_TOKEN` + `ToneRelayDO` + `phone_online`) с мягким fallback на `/healthz` при `404` + сразу работающий cooldown (`150 с`) при `401`/WSS-сбое/`phone_online=false` + серверная телеметрия доступности CF.
4. **Первый запуск — Вариант A (умный дефолт Tone Relay):** на чистой установке сервера (когда `mode` ещё не сохранялся) без Tailscale стартуем в `mqtt` (Tone Relay), с Tailscale — в `p2p`; существующие установки не затрагиваются; клиент подсказывает добавить Cloudflare / Tailscale для звонков в 1 клик.
5. **Публичные STUN в Tailscale P2P:** оставляем `stun.cloudflare.com:3478` и `stun.l.google.com:19302` как резерв к локальному `P2pStunServer :8765` и честно документируем это в `PRIVACY.md`.
6. **Объём аудита и релиз:** полный пакет правок (все инструкции, локализация QR/уведомлений/терминала, `LicensesDialog`, чистка мёртвых строк), бамп до **`v1.1.0` (`versionCode = 25`)**, двуязычное описание релиза (**Русский + English**).

---

## Project Type
**MOBILE** (Android / Kotlin: Tone Client + Tone Server + `shared` + сопутствующие `cf-relay`, `vps-relay`, `magisk-module`).
- Основной агент реализации: `mobile-developer`.

---

## Success Criteria
1. **Случай 1 (выключение Tailscale на клиенте, тумблер ВКЛ):** отмена P2P за **`≤ 2 с`**, ноль возвратов на мёртвый P2P, схождение клиента и сервера на CF/резерве за **`≤ 12–15 с`** без ручных действий; плавный возврат при включении Tailscale.
2. **Случай 2 (Tailscale выкл, CF сломан, Relay жив):** обновлённый Worker сразу отдаёт `401` / `phone_online=false` по `/status` (старый Worker откатывается на `/healthz` без падений); клиент уходит на Tone Relay за **`≤ 8–10 с`** и держит cooldown `150 с`; серверная телеметрия сообщает, если CF недоступен со стороны сервера.
3. **Экономичность:** 1 активный сокет в онлайне; автосворачивание `offlineRace` через `3 мин` при длительном офлайне.
4. **Первый вход:** на чистой установке Tone Server без Tailscale кнопка «Показать QR-код (5 мин)» работает сразу через Tone Relay без ошибок и лишних переключений.
5. **Инструкции и локализация:** 0 расхождений в `README.md`, `PRIVACY.md`, `vps-relay/README.md`, `cf-relay/README.md`, `EXAMPLE_REDMI_NOTE8PRO_RU.md`, `magisk-module/README.md`, `CONTRIBUTING.md`, `strings.xml` (RU/EN) и `LicensesDialog.kt`.
6. **Релиз v1.1.0:** `node cf-relay/test_worker.mjs`, `gradle testDebugUnitTest` (`client-app` и `android-app`) — 100% pass; собраны `dist/tone-client.apk` и `dist/tone-server-privapp-v1.1.0.zip`; готово двуязычное описание релиза `v1.1.0`.

---

## Tech Stack
- **Android / Kotlin:** Coroutines, OkHttp, Android `ConnectivityManager.NetworkCallback` (`TRANSPORT_VPN`), Android Keystore, JUnit 4 + Robolectric, `gradle` (без `gradlew.bat`).
- **Cloudflare Worker (`cf-relay`):** ES Modules JS, Durable Object `ToneRelayDO`, тест-скрипт `node cf-relay/test_worker.mjs` (автоматически копируется в `client-app` при сборке через `syncCfWorkerAsset`).

---

## File Structure (затрагиваемые файлы)
```text
cf-relay/
├── src/index.js                                                # [T1] GET /status в fetch() и ToneRelayDO
├── test_worker.mjs                                             # [T1, T8] Юнит-тесты /status
└── README.md                                                   # [T12] Keystore API-токен, /status, передеплой в 1 клик

shared/ru/gsmbridge/shared/
├── ChannelProbes.kt                                            # [T2] probeRelayStatus() + fallback /healthz + authOk/phoneOnline
├── TransportProfile.kt                                         # [T2, T11] Константы Offline Race, selectClientOfflineSweepProfile(), CF_DEPLOY_URL (realtime_admin)
├── PairQrShared.kt                                             # [T11] Структурированные коды ошибок без hardcoded EN / v0.5.1+
└── LicensesDialog.kt                                           # [T11] Паритет заголовка, Keystore, GitHub default-on, VPS, лицензии

android-app/
├── app/build.gradle.kts                                        # [T13] versionCode=25, versionName="1.1.0"
├── app/src/main/java/ru/gsmbridge/app/
│   ├── BridgeConfig.kt                                         # [T10] Умный дефолт Tone Relay на чистой установке без Tailscale
│   ├── BridgeClients.kt                                        # [T3] CfE2eWsClient принимает явный TransportProfile
│   ├── P2pWsServer.kt                                          # [T4] connectionLostTimeout 10s -> 5s
│   ├── BridgeService.kt                                        # [T4, T7, T11] Offline Parallel Race + server_channel_health + локализованные уведомления
│   └── MainActivity.kt                                         # [T11] Починка CF-кнопок (Workers Dashboard вместо API Tokens)
├── app/src/main/res/values{,-ru}/strings.xml                   # [T11] cf_help_msg, CF-кнопки, hint_turn_url, уведомления, setup_perms/tip, чистка 7 мёртвых строк
└── app/src/test/java/ru/gsmbridge/app/                         # [T8] Тесты Offline Race, BridgeConfig smart default, CfE2eWsClient isolation

client-app/
├── app/build.gradle.kts                                        # [T13] versionCode=25, versionName="1.1.0"
├── app/src/main/java/ru/gsmbridge/client/
│   ├── ClientLogic.kt                                          # [T5, T7] P2P heartbeat (6s/10s), cooldown & serverHealth в scoreChannelForAutoPriority()
│   ├── ClientService.kt                                        # [T5, T6, T7, T11] VPN callback, fast P2P 4s, priority sweep, cooldown, vpsDynamicHasTurn, логи
│   ├── ConnectionChannelsController.kt                         # [T6, T10, T11] Отмена in-flight, онбординг-баннер Tone Relay, точные cf_deploy_ok_* тосты
│   ├── HealthCheckSheet.kt                                     # [T11] Честная проверка vpsDynamicHasTurn
│   ├── MainActivity.kt                                         # [T11] toast_configure_connection_first, shortTitle в QR-тосте, локализация ошибок QR
│   ├── PairClaimer.kt                                          # [T11] Локализованные ошибки + Tone Relay вместо MQTT
│   ├── ClientWebRtc.kt                                         # [T11] Локализованные метки аудиомаршрутов
│   └── TerminalActivity.kt                                     # [T11] Локализованные статусы терминала
├── app/src/main/res/values{,-ru}/strings.xml                   # [T10, T11] Все правки инструкций, TURN-аккордеонов, тостов и RU/EN паритет
└── app/src/test/java/ru/gsmbridge/client/ClientLogicTest.kt    # [T8] Тесты failover, VPN skip, P2P heartbeat, cooldown, serverHealth

magisk-module/
├── module.prop                                                 # [T13] v1.1.0 / versionCode=25
└── README.md                                                   # [T12, T13] v1.1.0 + -PallowDebugReleaseSigning=true

vps-relay/
├── README.md                                                   # [T12] Починка PHONE_TOKEN поля, кнопок, loopback-валидации, tone-relay.service
└── .env.example                                                # [T12] Починка комментария про поле PHONE_TOKEN

README.md, PRIVACY.md, CONTRIBUTING.md, docs/EXAMPLE_REDMI_NOTE8PRO_RU.md # [T12, T13] Полная актуализация под v1.1.0
```

---

## Task Breakdown

### T1 — Авторизованный `GET /status` в Cloudflare Worker (`cf-relay`)
- **Priority:** P0 | **Agent:** `mobile-developer` | **Skills:** `clean-code`, `security-audit`
- **Dependencies:** нет
- **INPUT:** [`cf-relay/src/index.js`](file:///c:/Users/Maxim/remote_call_antigrav/cf-relay/src/index.js#L110-L455) (`ToneRelayDO`, `fetch`).
- **OUTPUT:**
  - Новый `GET /status` в `fetch()` и `ToneRelayDO.handleStatusRequest()`: проверяет `CLIENT_TOKEN` тем же путём, что и `/ice` (`extractClientToken` + `sha256Hex`/`timingSafeEqualStr` против `env.CLIENT_TOKEN` или `ctx.storage.get("client_token")`), отвечает `200 OK` (`Cache-Control: no-store`) `{ ok: true, mode: "cf-e2e-relay", auth: true, phone_online: this.openSockets("phone").length > 0 }`, или `401` при неверном токене.
  - `/healthz` остаётся нетронутым для обратной совместимости.
- **VERIFY:** `node cf-relay/test_worker.mjs` проверяет `401` и `200` (`phone_online: false` и `true`).
- **Rollback:** удалить ветку `/status`.

### T2 — Общие пробы и алгоритм клиентского перебора (`shared`)
- **Priority:** P0 | **Agent:** `mobile-developer` | **Skills:** `clean-code`, `testing-patterns`
- **Dependencies:** T1
- **INPUT:** [`ChannelProbes.kt`](file:///c:/Users/Maxim/remote_call_antigrav/shared/ru/gsmbridge/shared/ChannelProbes.kt), [`TransportProfile.kt`](file:///c:/Users/Maxim/remote_call_antigrav/shared/ru/gsmbridge/shared/TransportProfile.kt#L198-L243).
- **OUTPUT:**
  - Расширить `ChannelProbeResult` полями `authOk: Boolean? = null`, `phoneOnline: Boolean? = null`.
  - Добавить `ChannelProbes.probeRelayStatus(baseUrl, clientToken, timeoutMs)`: запрашивает `GET /status` с `Authorization: Bearer` и `X-Web-Token`; на `401`/`403` возвращает `ok = false, authOk = false, detail = "auth_$code"`; на `404` (старый Worker) мягко откатывается на `probeHttpHealth(baseUrl)`.
  - Добавить в `FailoverScheduler` константы `OFFLINE_RACE_TRIGGER_MS = 6_000L`, `OFFLINE_RACE_MAX_DURATION_MS = 180_000L`, `CLIENT_SWEEP_SLOT_MS = 7_000L`, `CHANNEL_COOLDOWN_MS = 150_000L` и чистую функцию `selectClientOfflineSweepProfile(...)` (перебор по приоритету с пропуском `skippedTypes` и обходом `cooldownTypes`).
- **VERIFY:** юнит-тесты `probeRelayStatus` и `selectClientOfflineSweepProfile`.
- **Rollback:** вернуть прежние методы `shared/`.

### T3 — Изоляция профиля в `CfE2eWsClient` (`android-app`)
- **Priority:** P0 | **Agent:** `mobile-developer` | **Skills:** `clean-code`, `refactor`
- **Dependencies:** нет
- **INPUT:** [`BridgeClients.kt`](file:///c:/Users/Maxim/remote_call_antigrav/android-app/app/src/main/java/ru/gsmbridge/app/BridgeClients.kt#L17-L95).
- **OUTPUT:**
  - Добавить необязательный параметр `profile: TransportProfile? = null` в `CfE2eWsClient`: при его наличии URL (`profile.addr`), phone token (`profile.relayPhoneToken`), E2E-ключ (`profile.e2eKey`) и `mode` (`profile.type`) читаются из `profile` без мутации глобального `BridgeConfig`.
- **VERIFY:** компиляция `android-app` + юнит-тест изоляции двух инстансов (`cf` и `vps`).
- **Rollback:** убрать параметр `profile`.

### T4 — Offline Parallel Race в Tone Server (`BridgeService.kt` + `P2pWsServer.kt`)
- **Priority:** P0 | **Agent:** `mobile-developer` | **Skills:** `clean-code`, `backend-web-real-time`
- **Dependencies:** T2, T3
- **INPUT:** [`BridgeService.kt`](file:///c:/Users/Maxim/remote_call_antigrav/android-app/app/src/main/java/ru/gsmbridge/app/BridgeService.kt#L517-L705), [`P2pWsServer.kt`](file:///c:/Users/Maxim/remote_call_antigrav/android-app/app/src/main/java/ru/gsmbridge/app/P2pWsServer.kt#L36).
- **OUTPUT:**
  - В `P2pWsServer.kt`: снизить `connectionLostTimeout` с `10` до `5` с.
  - В `BridgeService.kt`: реализовать `OfflineRaceHandles` под `transportLock`:
    - В онлайне — строго 1 транспорт.
    - В `startFailoverWatcher()`: при `pcOnline == false` в течение `>= 6 с` (или `0 с` при падении серверного Tailscale IP) и `enabled.size > 1` (вне звонка / pairing / managed switch) запускается `startOfflineRaceLocked(enabled)` — параллельно открываются остальные включённые профили (`p2p`, `cf`, `vps`, `mqtt`).
    - Первое валидное E2E-сообщение клиента (`sync.request` и др.) на любом транспорте вызывает `promoteOfflineRaceWinnerLocked()`: победитель становится активным (`config.applyProfile(winner)`), проигравшие race-сокеты немедленно закрываются, отправляется `phone.welcome` + `phone.telemetry`, сбрасывается очередь SMS.
    - Через `3 мин` офлайна (`OFFLINE_RACE_MAX_DURATION_MS`) — `collapseOfflineRaceToStandbyLocked()` закрывает лишние сокеты и переходит в экономный одиночный режим (защита батареи и лимита Cloudflare DO).
    - Полная очистка `stopOfflineRaceLocked()` при `stopCurrentTransportLocked()`, `reloadTransportFromConfig()`, `onDestroy()`, `transport.switch` и pairing.
- **VERIFY:** юнит-тесты конечного автомата `OfflineRace`.
- **Rollback:** возврат к одиночному `FailoverScheduler`.

### T5 — Детектор `TRANSPORT_VPN`, быстрый P2P `4s` и P2P heartbeat на клиенте
- **Priority:** P0 | **Agent:** `mobile-developer` | **Skills:** `clean-code`, `mobile-design`
- **Dependencies:** T2
- **INPUT:** [`ClientLogic.kt`](file:///c:/Users/Maxim/remote_call_antigrav/client-app/app/src/main/java/ru/gsmbridge/client/ClientLogic.kt#L276), [`L518-L537`](file:///c:/Users/Maxim/remote_call_antigrav/client-app/app/src/main/java/ru/gsmbridge/client/ClientLogic.kt#L518-L537), [`ClientService.kt`](file:///c:/Users/Maxim/remote_call_antigrav/client-app/app/src/main/java/ru/gsmbridge/client/ClientService.kt#L286-L305), [`L565-L625`](file:///c:/Users/Maxim/remote_call_antigrav/client-app/app/src/main/java/ru/gsmbridge/client/ClientService.kt#L565-L625), [`L1010-L1055`](file:///c:/Users/Maxim/remote_call_antigrav/client-app/app/src/main/java/ru/gsmbridge/client/ClientService.kt#L1010-L1055), [`L1232-L1270`](file:///c:/Users/Maxim/remote_call_antigrav/client-app/app/src/main/java/ru/gsmbridge/client/ClientService.kt#L1232-L1270).
- **OUTPUT:**
  - В `ClientLogic.kt`: включить `evaluatePeerHeartbeat()` для `"p2p"` (`SEND_PING` на `6 с`, `TIMEOUT` на `10 с`); переиспользовать существующий `ClientLogic.hasLocalTailscaleInterface()`.
  - В `ClientService.kt`:
    - Всегда использовать `p2pFastHttp` (`connectTimeout = 4s`) для `mode == "p2p"`.
    - Зарегистрировать `vpnNetworkCallback` (`NetworkRequest.Builder().addTransportType(TRANSPORT_VPN).removeCapability(NET_CAPABILITY_NOT_VPN)`) с корректным `unregisterNetworkCallback` в `onDestroy()`.
    - При `onLost` VPN (и `!ClientLogic.hasLocalTailscaleInterface()`): мгновенно отменить P2P-сокет/реконнект, залогировать `Tailscale VPN down — skipping P2P` и сразу перейти на следующий включённый канал (тумблер `p2p.enabled` остаётся ВКЛ!).
    - В `connect()` при `mode == "p2p"` и `!hasLocalTailscaleInterface()` (если есть другие включённые каналы) сразу переключаться на следующий доступный канал.
    - При `onAvailable` VPN (когда `hasLocalTailscaleInterface()` стал `true`): запустить `evaluateAutoPriorityAsync(forceProbe = true)` / failback-проверку.
- **VERIFY:** юнит-тесты `evaluatePeerHeartbeat("p2p")` и сценарий VPN-переключения.
- **Rollback:** снять `vpnNetworkCallback` и вернуть 15s timeout.

### T6 — Унифицированный клиентский перебор без конфликта с автоприоритетом
- **Priority:** P0 | **Agent:** `mobile-developer` | **Skills:** `clean-code`
- **Dependencies:** T2, T5
- **INPUT:** [`ClientService.kt`](file:///c:/Users/Maxim/remote_call_antigrav/client-app/app/src/main/java/ru/gsmbridge/client/ClientService.kt#L3567-L3629), [`L3934-L3960`](file:///c:/Users/Maxim/remote_call_antigrav/client-app/app/src/main/java/ru/gsmbridge/client/ClientService.kt#L3934-L3960), [`ConnectionChannelsController.kt`](file:///c:/Users/Maxim/remote_call_antigrav/client-app/app/src/main/java/ru/gsmbridge/client/ConnectionChannelsController.kt#L298-L358).
- **OUTPUT:**
  - В `startOfflineWatchdog()`: заменить `FailoverScheduler.pickFailoverProfile` на `selectClientOfflineSweepProfile(...)` (`7 с` на канал, с учётом `skippedTypes` и `cooldownTypes`).
  - Трекать `currentAttemptStartedMonoMs` при каждом `connect()`, отменять предыдущую in-flight попытку при смене приоритета (автоприоритетом или вручную из UI).
  - При `recordChannelDrop("p2p")` с `!hasLocalTailscaleInterface()` триггерить автоприоритет на 1-м дропе.
  - После подключения на резервном канале после офлайн-правок приоритета автоматически вызывать `pushProfilesToServer(...)`.
- **VERIFY:** юнит-тесты + отсутствие возвратов на `p2p` после переключения.
- **Rollback:** вернуть `pickFailoverProfile`.

### T7 — Случай 2: умная проба CF, failure cooldown и серверная телеметрия каналов
- **Priority:** P1 | **Agent:** `mobile-developer` | **Skills:** `clean-code`, `backend-web-real-time`
- **Dependencies:** T1, T2, T4, T6
- **INPUT:** [`ClientService.kt`](file:///c:/Users/Maxim/remote_call_antigrav/client-app/app/src/main/java/ru/gsmbridge/client/ClientService.kt#L3557-L3615), [`ClientLogic.kt`](file:///c:/Users/Maxim/remote_call_antigrav/client-app/app/src/main/java/ru/gsmbridge/client/ClientLogic.kt#L630-L746), [`BridgeService.kt`](file:///c:/Users/Maxim/remote_call_antigrav/android-app/app/src/main/java/ru/gsmbridge/app/BridgeService.kt#L2930-L3010) (`buildTelemetry`).
- **OUTPUT:**
  - В `ClientService.probeSingleProfile()`: для `cf`/`vps` вызывать `ChannelProbes.probeRelayStatus(prof.addr, prof.relayClientToken)`.
  - Добавить `channelCooldownUntilMonoMs` (`150 с`): штраф при `401`/`403`, 2 подряд WSS-ошибках или таймауте `phone_online=false` (когда другой канал при этом подключился); сброс при успешном онлайне или ручном нажатии «Подключиться» / «Обновить пробы».
  - В `ClientLogic.scoreChannelForAutoPriority()`: штрафы за `inCooldown` (`+8000`) и `serverChannelReachable == false` (`+9000`).
  - В `BridgeService.kt`: ленивая проверка резервного CF/VPS со стороны сервера (кэш 5 мин + мгновенная отметка при ошибке `CfE2eWsClient`) → поле `server_channel_health` в `buildTelemetry()`.
  - Информативные причины отказов в логах (`vpn_down`, `auth_401`, `phone_online=false (7s)`, `cooldown=150s`, `offline_race_winner=...`).
- **VERIFY:** юнит-тесты `scoreChannelForAutoPriority` + проверка логов.
- **Rollback:** отключить штрафы и вернуть `probeHttpHealth`.

### T8 — Юнит-тесты failover, проб и умного старта
- **Priority:** P1 | **Agent:** `mobile-developer` | **Skills:** `testing-patterns`, `verify-changes`
- **Dependencies:** T1–T7, T10
- **INPUT:** `cf-relay/test_worker.mjs`, `ClientLogicTest.kt`, серверные тесты `android-app`.
- **OUTPUT:**
  - `cf-relay/test_worker.mjs`: тесты `GET /status` (`401`, `200 phone_online=false`, `200 phone_online=true`).
  - `ClientLogicTest.kt`: тесты `evaluatePeerHeartbeat("p2p")`, `selectClientOfflineSweepProfile` (VPN down, cooldown, рассинхрон `N=2` vs `N=3`), `scoreChannelForAutoPriority` (cooldown + `serverChannelReachable=false`), `probeRelayStatus` fallback.
  - Серверные тесты (`android-app`): тесты `OfflineRace` (6 с задержка, 0 с при падении серверного Tailscale, winner promotion, 3-мин collapse), изоляция `CfE2eWsClient`, умный дефолт `BridgeConfig.resolveDefaultMode()`.
- **VERIFY:** все 3 набора тестов проходят на 100%.

### T9 — (объединено с T13: Phase X сборка и проверка)
*(Вынесено в финальную задачу T13.)*

### T10 — Умный первый вход через Tone Relay (Option A)
- **Priority:** P1 | **Agent:** `mobile-developer` | **Skills:** `clean-code`, `mobile-design`
- **Dependencies:** нет
- **INPUT:** [`BridgeConfig.kt`](file:///c:/Users/Maxim/remote_call_antigrav/android-app/app/src/main/java/ru/gsmbridge/app/BridgeConfig.kt#L15-L18), [`ConnectionChannelsController.kt`](file:///c:/Users/Maxim/remote_call_antigrav/client-app/app/src/main/java/ru/gsmbridge/client/ConnectionChannelsController.kt), `strings.xml` (RU/EN).
- **OUTPUT:**
  - В `BridgeConfig.kt`: если ключ `"mode"` ещё отсутствует в `prefs` (чистая установка), проверять `detectTailscaleIp()`: при отсутствии Tailscale автоматически выбирать `"mqtt"` (Tone Relay) и сохранять, иначе `"p2p"`; существующие установки с сохранённым `"mode"` не меняются.
  - На клиенте в блоке подключения: когда активен голый Tone Relay без TURN и не настроены CF/Tailscale/VPS — показывать понятную подсказку (RU/EN), что SMS и управление уже работают, а для звонков достаточно добавить **Cloudflare (бесплатно, 1 клик)** или **Tailscale** — сервер настроится автоматически.
- **VERIFY:** юнит-тест `resolveDefaultMode(savedMode, tailscaleIp)` + проверка чистой установки (QR готов сразу).
- **Rollback:** вернуть дефолт `"p2p"` в `BridgeConfig.kt`.

### T11 — Полный пакет правок встроенных инструкций, UI-точности, локализации и `LicensesDialog`
- **Priority:** P1 | **Agent:** `mobile-developer` | **Skills:** `clean-code`, `i18n-localization`, `mobile-design`
- **Dependencies:** T10
- **INPUT:** результаты аудита `In-App Guides & Strings Auditor`.
- **OUTPUT:**
  - **Tone Server (`android-app`):**
    - Обновить `cf_help_msg` (RU/EN): хранение API-токена в Android Keystore, точный путь `Настройки → Подключение → Cloudflare`, `Показать QR-код (5 мин)`, точные названия прав Cloudflare (`Workers Scripts: Edit`, `Account Settings: Read`, `Realtime Admin / Realtime: Edit`).
    - Починить Cloudflare-блок в настройках сервера (`MainActivity.kt:321-338`, `strings.xml` L45–47, 96): убрать сбивающую нумерацию 1-2-3, направить кнопку на Cloudflare Workers Dashboard (`https://dash.cloudflare.com/?to=/:account/workers-and-pages`), уточнить тост `toast_cf_token_copied`.
    - Исправить `hint_turn_url` и `mode_hint_mqtt`, `setup_perms` (добавить контакты), `setup_tip` (сделать RU независимым от MIUI).
    - Локализовать фоновые уведомления `BridgeService.kt` (RU/EN, `"Tailscale"` вместо `"P2P"`).
    - Удалить 7 неиспользуемых строк (`btn_manage_profiles`, `profiles_*`).
  - **Tone Client (`client-app`):**
    - Исправить `cf_settings_collapsed/expanded`, `provision_cf_help_msg` (Шаг 3 про TURN и точные названия прав CF), `mqtt_advanced_collapsed/expanded` (убрать `/ TURN`), `cf_turn_missing_note`, `provision_vps_help_msg` (`BRIDGE_WEB_TOKEN` + офлайн-оговорка).
    - Добавить точные тосты `cf_deploy_ok_*` для `SKIPPED_BILLING`, `FAILED` и передеплоя существующего Worker (не писать про копирование `PHONE_TOKEN` / сохранение в резерв, когда этого не было).
    - Заменить `toast_enter_addr_token` при включении тумблера на не настроенном клиенте на `toast_configure_connection_first`.
    - Передавать `TransportProfile.shortTitle(p.mode)` в `toast_qr_exchanging`.
    - Отслеживать `vpsDynamicHasTurn` в `ClientService` и честно проверять его в `HealthCheckSheet.kt`.
    - Локализовать ошибки `PairQrShared` (убрать `(v0.5.1+)`), `PairClaimer` (`Tone Relay` вместо `MQTT`), `ClientService`/`ClientWebRtc` (аудиомаршруты и `Connecting…`), `TerminalActivity` (статусы сессии).
    - Исправить русские кавычки `«…»` в 7 EN-строках, выровнять `status_vps_wait` и `toast_tone_relay_no_turn`.
  - **Shared:**
    - `TransportProfile.kt:64` (`CF_DEPLOY_URL`): добавить `{"key":"realtime_admin","type":"edit"}` и убрать опечатку `cloud_flare_realtime`.
    - `LicensesDialog.kt`: согласовать EN-заголовок (`Licenses & Terms`), уточнить Keystore для CF API-токена, default-on автообновление GitHub, упомянуть VPS в блоке приватности и дополнить описания OkHttp/WebRTC.
- **VERIFY:** `gradle testDebugUnitTest` в обоих проектах + проверка 100% паритета ключей/плейсхолдеров EN/RU.

### T12 — Полная актуализация документации репозитория
- **Priority:** P1 | **Agent:** `mobile-developer` | **Skills:** `documentation-templates`, `clean-code`
- **Dependencies:** T1–T11
- **INPUT:** результаты аудита `Repo Docs Auditor` + новые возможности `v1.1.0`.
- **OUTPUT:**
  - **`PRIVACY.md` (RU & EN):** честно указать, что в режиме Tailscale P2P используется встроенный локальный STUN `:8765`, а `stun.cloudflare.com:3478` и `stun.l.google.com:19302` могут использоваться как резервный STUN-фолбэк.
  - **`vps-relay/README.md` + `vps-relay/.env.example`:** исправить поле `PHONE_TOKEN` (отдельное видимое поле, не «Дополнительно»), название радиокнопки `VPS`, кнопку `Проверить и сохранить в резерв` (+ обязательность `PHONE_TOKEN`), валидацию токенов на loopback (`TONE_ALLOW_DEV_TOKENS=1`) и загрузку `tone-relay.service`.
  - **`cf-relay/README.md`:** описать `GET /status`, хранение API-токена в Android Keystore + кнопку «Очистить токен» и обновление Worker-а в 1 клик без смены `PHONE_TOKEN`/TURN.
  - **`README.md` (RU & EN):** обновить версию до `v1.1.0`, перестроить Быстрый старт вокруг **Tone Relay (1 QR-код → автонастройка CF/Tailscale из клиента)**, описать новый Offline Parallel Race failover и `TRANSPORT_VPN` fast-skip, исправить `-PallowDebugReleaseSigning=true`, EN-кнопки диагностики сервера, порядок режимов зарядки, Multi-SIM 1–4, кнопку QR на чистой установке, default-on GitHub auto-update, Nginx/Caddy в сводке VPS.
  - **`docs/EXAMPLE_REDMI_NOTE8PRO_RU.md`, `magisk-module/README.md`, `CONTRIBUTING.md`:** исправить пути `Настройки → ...`, кнопку `«Проверить связь»`, версию `v1.1.0`, `-PallowDebugReleaseSigning=true` и запуск `gradle testDebugUnitTest` из подкаталогов.
- **VERIFY:** перекрёстная проверка всех ссылок, версий, команд и названий кнопок против кода.

### T13 — Версия `v1.1.0`, финальная сборка и описание релиза (Phase X)
- **Priority:** P2 | **Agent:** `mobile-developer` | **Skills:** `verify-changes`, `lint-and-validate`
- **Dependencies:** T1–T12
- **INPUT:** завершённый код и документация.
- **OUTPUT:**
  - Бамп версий: `versionCode = 25`, `versionName = "1.1.0"` в `client-app/app/build.gradle.kts`, `android-app/app/build.gradle.kts`, `magisk-module/module.prop`.
  - Прогон всех тестов (`node cf-relay/test_worker.mjs`, `gradle testDebugUnitTest` в `client-app/` и `android-app/`).
  - Релизная сборка `dist/tone-client.apk` и `dist/tone-server-privapp-v1.1.0.zip` (с проверкой, что встроенный `cf-relay-worker.js` содержит `/status`).
  - Двуязычное описание релиза **v1.1.0 (Русский + English)** для GitHub Releases.
- **VERIFY:** см. Phase X ниже.

---

## Phase X: Verification Checklist

### Автоматические проверки (запустить после реализации)
- [x] `node cf-relay/test_worker.mjs` — 100% pass (17/17, включая новые тесты `GET /status`).
- [x] `gradle testDebugUnitTest` в `client-app/` — 100% pass.
- [x] `gradle testDebugUnitTest` в `android-app/` — 100% pass.
- [x] Проверка паритета ключей и плейсхолдеров EN/RU в `android-app` (144/144) и `client-app` (504/504).
- [x] Сборка `dist/tone-client.apk` (v1.1.0, `versionCode=25`) и `dist/tone-server-privapp-v1.1.0.zip` (`syncCfWorkerAsset` содержит `/status`).

### Ручные E2E-сценарии (на реальных устройствах после установки v1.1.0)
- [ ] **Случай 1A (выключение Tailscale на клиенте):** связь по Tailscale → выключить приложение Tailscale на клиенте (тумблер в Tone оставить ВКЛ) → за `≤ 2 с` P2P отменяется, ноль возвратов на P2P, за `≤ 15 с` клиент и сервер сходятся на Cloudflare.
- [ ] **Случай 1B (возврат Tailscale):** включить Tailscale обратно → плавный возврат связи на Tailscale.
- [ ] **Случай 2A (битый CF / недоступный CF при выкл Tailscale):** клиент за `≤ 10 с` уходит на Tone Relay, в логах явная причина (`auth_401` / `wss_error` / `phone_online=false`), cooldown `150 с` не даёт прыгать обратно на сломанный CF.
- [ ] **Случай 2B (обновление Worker в 1 клик + обратная совместимость):** старый Worker работает через `404` fallback на `/healthz`, обновлённый Worker отвечает на `GET /status`.
- [ ] **Экономия батареи:** > 3.5 мин офлайна → в `server.log` сервер свернул `offlineRace` в экономный режим.
- [ ] **Чистая установка (Tone Relay fast onboarding):** без Tailscale сервер стартует в Tone Relay, QR-код сканируется сразу, дальше CF/Tailscale добавляются из клиента.

## ✅ PHASE X COMPLETE
- Tests: ✅ `cf-relay` 17/17 + `android-app` 100% pass + `client-app` 100% pass
- Strings EN/RU parity: ✅ 144/144 (`android-app`), 504/504 (`client-app`), 0 placeholder mismatches
- Release Build (`v1.1.0`, `versionCode=25`): ✅ `dist/tone-client.apk` & `dist/tone-server-privapp-v1.1.0.zip` (`cf-relay-worker.js` contains `/status`)
- Date: 2026-12-28
