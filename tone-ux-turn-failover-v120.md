# Tone v1.1.1 — Connection Stability, TURN UX, Multi-Select, Calls & Dark Theme

## Overview
Комплексный план исправления 5 критических блоков по итогам тестирования `v1.1.0` и интервью `/grill-me`:
1. **Тёмная тема, массовый выбор и биометрия перезапусков:** более чёткие границы в тёмной теме обоих приложений, режим «Выбрать несколько» в SMS/Звонках/Контактах (верхний счётчик + нижняя плавающая капсула действий вместо навигации), 1-шаговое подтверждение биометрией/PIN для перезапуска Tailscale и Tone Server.
2. **Звук и вибрация входящих звонков:** 2 тумблера с иконками («Звук звонка» и «Вибрация») в разделе «Настройки → Звонки» с системным рингтоном Android по умолчанию и надёжной отработкой при заблокированном экране.
3. **Надёжность переключения и подключения каналов (#3 и #5, Option B):** Make-Before-Break для всех релеев (`cf`/`vps`/`mqtt`), мгновенные независимые тумблеры, фикс таймингов sweep (`14 с`) без ложного бана CF, дежурный локальный P2P-вход `:8765` и перевзводимая гонка на сервере при офлайне, честная диагностика пингов и `ConnectivityManager`-проверка VPN.
4. **TURN UI, живое обновление, лимиты и экран звонка:** бейдж `Встроенный` рядом с `Cloudflare Realtime`, удаление лишней подписи «Общий для Cloudflare и Tone Relay», живое обновление списка TURN и пингов без переоткрытия карточки, статусы `Активен` / `На подхвате` / `Резерв`, точный бар лимита 1 000 ГБ для Cloudflare Realtime через GraphQL API (`Account Analytics: Read`, без локального фолбэка) + необязательный лимит с ежемесячным автосбросом по настраиваемой дате (по умолчанию — сегодняшнее число) и локальным баром WebRTC-трафика для сторонних TURN, вывод названия активного TURN на экране звонка.
5. **Тесты, локализация (RU/EN) и сборка `v1.1.1` (`versionCode = 26`).**

## Project Type
**MOBILE** (Android Native Kotlin: `client-app`, `android-app`, `shared`)

## Locked Decisions (`/grill-me`)
| Вопрос | Зафиксированное решение |
|---|---|
| **Q1 (Связь #3 и #5)** | **Option B:** Make-Before-Break для всех релеев + мгновенные независимые тумблеры + sweep `14 с` без ложного cooldown + дежурный локальный P2P-вход `:8765` при офлайне + перевзводимая офлайн-гонка + `ConnectivityManager` VPN-детектор. |
| **Q2 (Выбрать несколько)** | Верхняя шапка счётчика (`✕ Выбрано: N` + `Все`) + **нижняя плавающая капсула** вместо навбара: красная корзина `Удалить` + `Прочитано` (SMS) / `Копировать` (Звонки, Контакты). |
| **Q3 (Рингтон и вибрация)** | Оставить **системный рингтон Android по умолчанию** (без аудиофайла в APK) + 2 тумблера с иконками (`Звук звонка`, `Вибрация`) в «Настройки → Звонки». |
| **Q4 (Бар Cloudflare 1000 ГБ)** | **П.2:** Только точный расход через Cloudflare GraphQL API (`callsTurnUsageAdaptiveGroups`) + право `Account Analytics: Read` в ссылке создания токена; без этого права — только компактная подсказка (без локального счётчика). |
| **Q5a (Бар сторонних TURN)** | **П.1 + дата сброса:** Необязательное поле «Лимит (ГБ/мес)» + настраиваемый «День сброса (1–31)» (по умолчанию — сегодняшнее число, автосброс каждый месяц с учётом длины месяца) + локальный подсчёт WebRTC-трафика звонков Tone (`bytesSent + bytesReceived`) + бар остатка с датой следующего сброса, пометкой «оценка по звонкам Tone» и кнопкой ручного сброса. |
| **Q5b (Перезапуски)** | **1 шаг:** Сразу системный запрос биометрии/PIN (как в «Терминал сервера») с заголовками «Перезапустить Tailscale?» / «Перезапустить Tone Server?» (если на устройстве нет блокировки экрана — фолбэк на AlertDialog). |

## Success Criteria
- [ ] Переключение `Relay ↔ CF ↔ Tailscale` проходит с **1-й попытки** без отката, без зависания и без ложного cooldown на 150 с.
- [ ] Выключение тумблера неактивного канала (в т.ч. недоступного Tailscale) мгновенно сохраняется и **никогда** не откатывается и не перехватывается чужим каналом; выключение активного канала сразу анимируется и переходит на следующий доступный приоритет.
- [ ] После полного сброса Tone Client ручной ввод данных Tailscale или Tone Relay подключает к серверу в пределах одного цикла (`≤ 15 с`), даже если до сброса сервер был на CF или в офлайне > 3 мин.
- [ ] Пинг канала честно различает: открытый P2P-порт (`open`), только живой туннель (`peer_rst`), выключенный VPN (`VPN выкл`), неверный токен (`401/403`), и релей без сервера (`ожидает сервер`).
- [ ] Добавление TURN, переключение тумблера TURN и завершение пинга TURN отображаются в раскрытой карточке **мгновенно**, без закрытия/открытия карточки.
- [ ] В карточке TURN: `Встроенный` стоит рядом с `Cloudflare Realtime`, нет фразы «Общий для Cloudflare и Tone Relay», видны роли `Активен` / `На подхвате` / `Резерв`, отображается точный бар Cloudflare (при `Account Analytics: Read`) или подсказка, а у сторонних TURN с заданным лимитом — локальный бар.
- [ ] Во время звонка через TURN на экране звонка рядом с каналом отображается название TURN-сервера (например, `Cloudflare · Cloudflare Realtime · 68 ms`).
- [ ] В тёмной теме границы карточек, полей и неактивных каналов чётко различимы; в SMS, Звонках и Контактах работает «Выбрать несколько» с нижней капсулой действий; перезапуски Tailscale и Tone Server защищены биометрией/PIN; тумблеры звука и вибрации звонка управляют `startRinging()`.
- [ ] Все unit-тесты (`shared` / `client-app` / `android-app`), проверка паритета строк RU/EN и релизная сборка проходят с кодом `0`.

## Tech Stack
- **Language / Platform:** Kotlin, Android SDK (Material 3, RecyclerView + DiffUtil, `BiometricPrompt`, `ConnectivityManager`, `VibratorManager`, `RingtoneManager`).
- **Networking / Media:** OkHttp 4, WebRTC (`PeerConnection.getStats()`), Cloudflare GraphQL Analytics API (`POST https://api.cloudflare.com/client/v4/graphql`).
- **Testing & Build:** Gradle Wrapper (`gradlew`), JUnit 4/5, Robolectric/unit test suites.

## File Structure (Planned Changes)
```text
shared/ru/gsmbridge/shared/
  TransportProfile.kt               # CLIENT_SWEEP_SLOT_MS=14s, CF_DEPLOY_URL + account_analytics:read
  ChannelProbes.kt                  # Honest Tailscale open vs peer_rst, Relay status/auth flags
  TurnProfile.kt                    # Optional monthlyLimitGb field + active/standby role helper

android-app/app/src/main/
  java/ru/gsmbridge/app/
    BridgeService.kt                # Make-Before-Break relay switch, passive offline P2P :8765, re-armable race
  res/values-night/colors.xml       # Crisper dark outline (#445676) & capsule borders

client-app/app/src/main/
  java/ru/gsmbridge/client/
    DeviceAuthHelper.kt             # [NEW] Shared BiometricPrompt/PIN helper (Terminal + Restarts)
    CloudflareQuotaClient.kt        # [NEW] GraphQL callsTurnUsageAdaptiveGroups client (1000 GB quota)
    ClientLogic.kt                  # ConnectivityManager VPN check, call metrics with TURN title
    ClientPrefs.kt                  # callSoundEnabled, callVibrateEnabled, cfAccountId, custom TURN byte counters
    ClientService.kt                # MBB client handshake, no false cooldown, offlineSinceMs fix, startRinging toggles, TURN stats/bytes
    ClientWebRtc.kt                 # Extract relay candidate url -> TURN title + delta bytesSent/bytesReceived callback
    ConnectionChannelsController.kt # Independent instant toggles, live in-place TURN refresh, honest ping labels, dark borders
    TurnProfilesSectionView.kt      # Badge next to title, role pills, CF GraphQL bar, custom TURN limit bar, live update()
    CloudflareAutoDeployer.kt       # Save cfAccountId alongside deploy, expose accountId lookup
    ClientAdapters.kt               # Multi-select state, checkbox/highlight styling for Calls, SMS, Contacts
    ClientDialogs.kt                # Add "Select multiple" to Calls & Contacts, new SMS thread long-press sheet
    MainActivity.kt                 # Multi-select controller (top counter bar + bottom floating action capsule), Calls switches, Biometric restarts
    TerminalActivity.kt             # Delegate BiometricPrompt to DeviceAuthHelper
    ClientDb.kt                     # Batch mark-read & batch delete helpers (SMS threads, calls, contacts)
  res/
    layout/activity_main.xml        # Selection top bar, bottom floating action capsule, Calls sound/vibrate switches
    values-night/colors.xml         # Crisper dark outline (#445676) & nav_capsule_border
    values/strings.xml              # EN strings (100% parity)
    values-ru/strings.xml           # RU strings (100% parity)
    drawable/                       # Vector icons (volume, vibrate, check_circle, copy, done_all, delete)
```

---

## Task Breakdown

### Task 1: Shared Transport Timings, Honest Probes & TURN Schema
- **Agent:** `mobile-developer` | **Skills:** `clean-code`, `testing-patterns`
- **Priority:** `P0` | **Dependencies:** None
- **INPUT:** `TransportProfile.kt`, `ChannelProbes.kt`, `TurnProfile.kt`
- **OUTPUT:**
  - `FailoverScheduler.CLIENT_SWEEP_SLOT_MS` увеличен с `7_000L` до `14_000L`; обновлён `CF_DEPLOY_URL` с добавлением `{"key":"account_analytics","type":"read"}`.
  - `ChannelProbes.ChannelProbeResult` дополнен `serverListening: Boolean?` (`probeTailscaleTcp` разделяет `open` (`serverListening=true`) и `peer_rst` (`serverListening=false`)).
  - `TurnProfile` получил `monthlyLimitGb: Int = 0` (`"monthly_limit_gb"`), `resetDayOfMonth: Int = 0` (`"reset_day_of_month"`, `1..31`), расчёт ежемесячного цикла (`currentCycleKey`, `nextResetDateMs`), `matchRelayUrl` и `roleForResolved` (`ACTIVE`, `STANDBY`, `BACKUP`, `DISABLED`).
- **VERIFY:** `.\gradlew :app:testDebugUnitTest` в `client-app` и `android-app` подтверждает новые unit-тесты на `FailoverScheduler`, `ChannelProbes`, `TurnProfile`.
- **Rollback:** `git checkout -- shared/`.

### Task 2: Tone Server — Make-Before-Break Relays, Passive Offline P2P & Re-armable Race
- **Agent:** `mobile-developer` | **Skills:** `clean-code`, `systematic-debugging`
- **Priority:** `P0` | **Dependencies:** Task 1
- **INPUT:** `android-app/.../BridgeService.kt`
- **OUTPUT:**
  - **Make-Before-Break для `cf` / `vps` / `mqtt`:** при `transport.switch` на релей сервер поднимает staging-соединение к целевому релею, не разрывая текущий транспорт; отправляет `transport.switching` ACK только после реального `welcome`/`CONNACK` нового канала и атомарно переключает активный транспорт (при сбое целевого релея отправляет `transport.switch_failed` по старому каналу и остаётся на нём).
  - **Дежурный локальный P2P `:8765` при офлайне:** пока `!clientConnected` и сохранён токен сервера, локальный Tailscale-сокет `:8765` держится открытым в пассивном режиме, даже если до сброса клиента активным был CF/MQTT.
  - **Перевзводимая офлайн-гонка:** вместо вечного `raceCollapsedForOutage = true` после 180 с — цикличный duty-cycle (`180 с` гонки → `60 с` пауза → новый цикл по всем сконфигурированным каналам с валидными ключами).
- **VERIFY:** Unit-тесты логики switch/race в `android-app` (`.\gradlew testDebugUnitTest`) + проверка сценариев «CF↔Relay switch» и «сброс клиента при офлайне > 3 мин».
- **Rollback:** `git checkout -- android-app/app/src/main/java/ru/gsmbridge/app/BridgeService.kt`.

### Task 3: Tone Client — Independent Instant Toggles, VPN Detection & No False Cooldown
- **Agent:** `mobile-developer` | **Skills:** `clean-code`, `systematic-debugging`
- **Priority:** `P0` | **Dependencies:** Task 1, Task 2
- **INPUT:** `ClientLogic.kt`, `ClientService.kt`, `ConnectionChannelsController.kt`
- **OUTPUT:**
  - `ClientLogic.hasLocalTailscaleInterface(context)` переведён на `ConnectivityManager` (`TRANSPORT_VPN` + `LinkProperties` CGNAT `100.64.0.0/10` / `fd7a:115c:a1e0::/48`), без ложного `true` на Android 14/15.
  - В `ClientService.kt`: `offlineSinceMs` инициализируется сразу при старте в офлайне (фиксит зависание после сброса #5); убран ложный `phone_online_timeout` cooldown при обычном sweep (cooldown только на реальные auth/TLS/connect ошибки); добавлена клиентская часть Make-Before-Break для релеев.
  - В `ConnectionChannelsController.kt`: выключение **неактивного** канала сохраняется мгновенно и синхронизируется с сервером без перехвата в `requestManagedSwitch`; выключение **активного** канала сразу анимируется в OFF, переключает на следующий включённый канал и откатывает тумблер только если все фолбэки недоступны; честные подписи пинга (`VPN выкл`, `туннель · сервер не на P2P`, `ошибка токена`, `ожидает сервер`).
- **VERIFY:** Новые unit-тесты в `client-app` на независимое переключение тумблеров, откат только активного канала, VPN-детектор и отсутствие ложного cooldown.
- **Rollback:** `git checkout -- client-app/app/src/main/java/ru/gsmbridge/client/ClientService.kt client-app/app/src/main/java/ru/gsmbridge/client/ConnectionChannelsController.kt client-app/app/src/main/java/ru/gsmbridge/client/ClientLogic.kt`.

### Task 4: TURN Live Refresh, Badge/Role Polish & Quota Bars (CF GraphQL + Custom Local)
- **Agent:** `mobile-developer` | **Skills:** `mobile-design`, `product-ui-ux-craft`, `clean-code`
- **Priority:** `P1` | **Dependencies:** Task 1, Task 3
- **INPUT:** `TurnProfilesSectionView.kt`, `ConnectionChannelsController.kt`, `CloudflareAutoDeployer.kt`, `ClientPrefs.kt`, `ClientWebRtc.kt`
- **OUTPUT:**
  - **Живое обновление TURN:** `ConnectionChannelsController` хранит ссылки на активные `TurnProfilesSectionView` раскрытых карточек и обновляет список профилей, пинги и бары **in-place** без пересоздания полей ввода и без переоткрытия карточки; включение/добавление TURN сразу запускает `TurnProbe` и мгновенно отрисовывает RTT.
  - **Вёрстка TURN:** пилюля `Встроенный` перенесена в `titleRow` справа от `Cloudflare Realtime`; удалена фраза «Общий для Cloudflare и Tone Relay»; добавлены бейджи ролей (`Активен` / `На подхвате` / `Резерв` / `Выкл`).
  - **Cloudflare 1 000 ГБ GraphQL-бар:** новый `CloudflareQuotaClient.kt` (`callsTurnUsageAdaptiveGroups`, кэш 15 мин), сохранение `cfAccountId` в `ClientPrefs`; при наличии `Account Analytics: Read` — прогресс-бар `X.XX / 1000 ГБ · осталось Y.YY ГБ`, без права/токена — только компактная подсказка (п.2).
  - **Сторонний TURN бар:** необязательные поля «Лимит (ГБ/мес)» и «День сброса (1–31)» (по умолчанию сегодняшнее число) в форме добавления/редактирования + ежемесячный счётчик байтов в `ClientPrefs` по `TurnProfile.currentCycleKey()` (автосброс каждый месяц в выбранный день + кнопка ручного сброса) + бар остатка с датой следующего сброса и подписью «оценка по звонкам Tone».
- **VERIFY:** Unit-тесты парсера `CloudflareQuotaClient`, помесячного ролловера счётчика, роли TURN; проверка отсутствия багов с переоткрытием карточки.
- **Rollback:** `git checkout -- client-app/app/src/main/java/ru/gsmbridge/client/TurnProfilesSectionView.kt client-app/app/src/main/java/ru/gsmbridge/client/CloudflareAutoDeployer.kt` и удаление `CloudflareQuotaClient.kt`.

### Task 5: Call Screen TURN Server Name & Relay Traffic Metering
- **Agent:** `mobile-developer` | **Skills:** `clean-code`, `mobile-design`
- **Priority:** `P1` | **Dependencies:** Task 4
- **INPUT:** `ClientWebRtc.kt`, `ClientService.kt`, `ClientLogic.kt`, `IncomingCallActivity.kt`
- **OUTPUT:**
  - В `ClientWebRtc.startStatsLoopOnRtc()` читается `localCandidate.members["url"]` (при `candidateType == "relay"`) и `selectedPair` `bytesSent + bytesReceived`.
  - Сопоставление URL с активным батчем `TurnProfile` возвращает человекочитаемое имя TURN (`Cloudflare Realtime`, имя пользовательского TURN или хост); `formatCallMetrics` выводит `Cloudflare · Cloudflare Realtime · 68 ms · 32 kbps`.
  - Дельта байтов relay-пары инкрементирует локальный помесячный счётчик для стороннего `TurnProfile.id` в `ClientPrefs`.
- **VERIFY:** Unit-тесты `ClientLogic.formatCallMetrics` и сопоставления `relayUrl -> TurnProfile.displayTitle()`.
- **Rollback:** `git checkout -- client-app/app/src/main/java/ru/gsmbridge/client/ClientWebRtc.kt client-app/app/src/main/java/ru/gsmbridge/client/ClientLogic.kt`.

### Task 6: Dark Theme Crisp Borders & Biometric/PIN Server Restarts
- **Agent:** `mobile-developer` | **Skills:** `mobile-design`, `product-ui-ux-craft`, `ui-ux-pro-max`
- **Priority:** `P1` | **Dependencies:** None
- **INPUT:** `client-app/.../values-night/colors.xml`, `android-app/.../values-night/colors.xml`, `ConnectionChannelsController.kt`, `TerminalActivity.kt`, `MainActivity.kt`
- **OUTPUT:**
  - В обоих приложениях тёмный `outline` поднят с `#303E59` до `#445676`, `nav_capsule_border` до `#33FFFFFF`; настроенные неактивные карточки каналов и внутренние карточки TURN в тёмной теме получают явную рамку `1dp` `outline`.
  - Извлечён общий `DeviceAuthHelper.kt` (`BIOMETRIC_WEAK | DEVICE_CREDENTIAL`, с фолбэком на AlertDialog если блокировка экрана не настроена); подключён в `TerminalActivity` и в 1-шаговые кнопки «Перезапустить Tailscale» и «Перезапустить Tone Server» в `MainActivity`.
- **VERIFY:** Проверка XML-ресурсов компиляцией обоих модулей + проверка отмены/успеха биометрии в `DeviceAuthHelper`.
- **Rollback:** `git checkout -- client-app/app/src/main/res/values-night/colors.xml android-app/app/src/main/res/values-night/colors.xml client-app/app/src/main/java/ru/gsmbridge/client/TerminalActivity.kt` и удаление `DeviceAuthHelper.kt`.

### Task 7: Multi-Select ("Выбрать несколько") in SMS, Calls & Contacts
- **Agent:** `mobile-developer` | **Skills:** `mobile-design`, `product-ui-ux-craft`, `icon-design`
- **Priority:** `P1` | **Dependencies:** Task 6
- **INPUT:** `MainActivity.kt`, `ClientAdapters.kt`, `ClientDialogs.kt`, `ClientDb.kt`, `activity_main.xml`
- **OUTPUT:**
  - Long-press меню добавлено в список SMS-диалогов; пункт «Выбрать несколько» добавлен в long-press меню SMS, Звонков и Контактов.
  - В `ClientAdapters.kt` добавлена поддержка `selectionMode` и `selectedKeys: Set<String>` (подсветка строки + галочка на аватаре + тап переключает выбор).
  - В `activity_main.xml` и `MainActivity.kt`: верхняя панель выбора (`✕` + `Выбрано: N` + `Все`) и **нижняя плавающая капсула действий** на месте навбара (красная корзина `Удалить` с подтверждением + `Прочитано` для SMS / `Копировать` для Звонков и Контактов); кнопка «Назад» и смена вкладки корректно выходят из режима выбора.
  - В `ClientDb.kt` и `ClientService.kt`: пакетное удаление выбранных SMS-диалогов, записей звонков, контактов и отметка SMS прочитанными.
- **VERIFY:** Unit-тесты `ClientDb` на пакетное удаление/прочтение + сборка APK без ошибок ресурсов.
- **Rollback:** `git checkout -- client-app/app/src/main/java/ru/gsmbridge/client/ClientAdapters.kt client-app/app/src/main/java/ru/gsmbridge/client/ClientDialogs.kt client-app/app/src/main/java/ru/gsmbridge/client/ClientDb.kt`.

### Task 8: Incoming Call Sound & Vibration Toggles (Settings → Calls)
- **Agent:** `mobile-developer` | **Skills:** `mobile-design`, `icon-design`, `clean-code`
- **Priority:** `P1` | **Dependencies:** None
- **INPUT:** `activity_main.xml`, `ClientPrefs.kt`, `ClientService.kt`, `MainActivity.kt`
- **OUTPUT:**
  - В карточку «Звонки» (`activity_main.xml`) добавлены 2 строки с иконками и `MaterialSwitch` (touch target ≥ 48dp): **Звук звонка** (`ic_volume_up`) и **Вибрация** (`ic_vibration`).
  - В `ClientPrefs.kt`: `callSoundEnabled` (default `true`) и `callVibrateEnabled` (default `true`).
  - В `ClientService.startRinging()`: системный рингтон Android по умолчанию (`TYPE_RINGTONE`, с надёжным зацикливанием и уважением `RINGER_MODE`/DND) проигрывается только при `callSoundEnabled == true`, вибрация (`0, 800, 600`, `USAGE_RINGTONE`) запускается только при `callVibrateEnabled == true`.
- **VERIFY:** Unit-тесты `ClientLogic` / `ClientPrefs` для всех 4 комбинаций `(sound, vibrate)` × `(NORMAL, VIBRATE, SILENT, DND)`.
- **Rollback:** `git checkout -- client-app/app/src/main/res/layout/activity_main.xml client-app/app/src/main/java/ru/gsmbridge/client/ClientPrefs.kt`.

### Task 9: Localization (RU/EN), Docs Alignment, Full Test Suite & v1.1.1 Release Build
- **Agent:** `mobile-developer` | **Skills:** `verify-changes`, `clean-code`
- **Priority:** `P2` | **Dependencies:** Tasks 1–8
- **INPUT:** `strings.xml` (EN/RU), `docs/`, `build.gradle.kts` (`versionCode = 26`, `versionName = "1.1.1"`), `magisk-module/module.prop`
- **OUTPUT:**
  - 100% паритет ключей `values/strings.xml` и `values-ru/strings.xml` в обоих приложениях; обновлена инструкция Cloudflare API-токена (упомянуто право `Account Analytics: Read` для бара 1 000 ГБ).
  - Прогон всех тестов, аудит-скриптов и сборка подписанных релизных артефактов `v1.1.1` (`dist/tone-client.apk`, `dist/tone-server-privapp-v1.1.1.zip`) с заметками релиза.
- **VERIFY:** Все команды Phase X зелёные; оба подписанных файла собраны и проверены.
- **Rollback:** `git checkout -- .` на ветке фичи (перед реализацией создадим отдельную ветку по конвенции проекта).

---

## Phase X: Final Verification Checklist
- [x] **Unit Tests (Client):** `cd client-app; gradle testDebugUnitTest --no-daemon` (`113/113` passed)
- [x] **Unit Tests (Server):** `cd android-app; gradle testDebugUnitTest --no-daemon` (`81/81` passed)
- [x] **CF Relay Tests (smoke check):** `cd cf-relay; npm test` (`ALL PASSED`)
- [x] **String Parity Check (EN ↔ RU):** `client-app` `556/556`, `android-app` `144/144` (`0` missing, `0` duplicates)
- [x] **Security & Mobile Audit Scripts:**
  - `security_scan.py` (`0` critical; `0` findings in modified code; 2 pre-existing `.env.example`/`docker-compose.yml` placeholder templates)
  - `mobile_audit.py` (`STATUS: PASS`)
- [x] **Release Builds (`v1.1.1` / `versionCode = 26`, `--strict-sign`):**
  - `dist/tone-client.apk` (`15.64 MiB`, `SHA256=be76ca8659b1965e7ea5a9def4bc1286d68a0f193fc9505a4960a732f5e92966`)
  - `dist/tone-server-privapp-v1.1.1.zip` (`12.75 MiB`, `SHA256=9feec2c4509523dcdcfaa1bfe6c6148ba75d4d9c8a53b634ea854e98ab2f0419`)
- [ ] **Manual Verification Matrix (post-install on physical devices):**
  1. **Switch #3:** CF #1, Tailscale (VPN выкл) #2, Relay #3 → активный Relay; выключить Tailscale (сразу сохраняется), переключить на CF (с 1-й попытки без отката).
  2. **Reset #5:** Сбросить Tone Client при сервере на CF/офлайне → ввести данные Tailscale или Relay → подключение за ≤ 15 с.
  3. **TURN #4:** Раскрыть карточку канала → добавить TURN с лимитом и днём сброса → виден сразу без переоткрытия → вкл/выкл → пинг появляется сразу → бар CF (с `Account Analytics: Read` / подсказка без права) + бар стороннего TURN с лимитом и датой сброса + имя TURN на экране звонка.
  4. **UI & Security #1:** Тёмная тема (чёткие рамки), долгое нажатие в SMS/Звонках/Контактах → «Выбрать несколько» → нижняя капсула (`Прочитано`/`Копировать`/`Удалить`), биометрия на «Перезапустить Tailscale» и «Перезапустить Tone Server».
  5. **Calls #2:** В «Настройки → Звонки» проверить все 4 комбинации тумблеров «Звук звонка» и «Вибрация» через «Диагностика → Входящий звонок».

## ✅ PHASE X COMPLETE
- Unit Tests: ✅ Pass (Client `113/113`, Server `81/81`, CF Relay smoke pass)
- String Parity: ✅ Pass (Client `556/556`, Server `144/144`)
- Security & Mobile Audits: ✅ Pass (0 new issues)
- Release Build (`v1.1.1`, `versionCode = 26`, `--strict-sign`): ✅ Success (`lintVitalRelease` + R8 + SHA256 verified)
- Date: 2026-12-28
