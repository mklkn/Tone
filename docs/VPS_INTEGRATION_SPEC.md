# ТЗ на интеграцию VPS: Tone Server ↔ VPS ↔ Tone Client / Веб-UI

> [!NOTE]
> Начиная с **v0.4.0**, старый `mock-vps/` (с БД и заготовкой веб-UI) заменён на минимальный headless-релей [vps-relay/](../vps-relay/README.md) (только stateless FastAPI + WSS посредник Tone Client ↔ VPS ↔ Tone Server, без «морды» и базы данных). Данное ТЗ сохранено как справочный контракт протокола `/ws/bridge/*`.

> Документ предназначен для разработчика VPS.  
> Приложения переименованы в **Tone Server** (серверный Android-телефон, `ru.gsmbridge.app`) и **Tone Client** (клиентский Android, `ru.gsmbridge.client`); префиксы URL `/api/bridge/*` и `/ws/bridge/*` сохранены.  
> Мы **не** вносим изменения в репозиторий VPS — вся серверная и веб-часть реализуется по этому контракту.

---

## 1. Контекст и границы задачи

### Существующий стек VPS (домен + HTTPS)
- Frontend: vanilla JavaScript, HTML, CSS
- Backend: Python 3.13 + FastAPI
- Messaging: Prosody XMPP (**не трогаем**)
- Calls: WebRTC + `coturn` (**переиспользуем**)
- Reverse proxy: Nginx
- Database: SQLite
- Deployment: Docker Compose

### Что нужно добавить
1. Изолированный модуль/роутер FastAPI (`/api/bridge/*` и `/ws/bridge/*`) для **1 личного пользователя (`owner_id`)** и **1 Android-телефона (2 активные SIM-карты)**.
2. Таблицы в SQLite (с режимом `WAL`, `STRICT`-таблицами и **шифрованием тел SMS** ключом из `.env`).
3. Релей WebSocket-сигналинга и событий между Android APK и браузером ПК + выдача временных HMAC-учётных данных `coturn`.
4. Минимальные настройки Nginx (WSS-заголовки, таймауты, отключение логирования чувствительных тел/параметров).
5. Веб-раздел в существующем фронтенде (vanilla JS/HTML/CSS): статус телефона, звонилка с выбором SIM и DTMF, входящий звонок с Web Notifications/рингтоном/мигающим `title`, выбор аудиоустройств, качество WebRTC, SMS, USSD, контакты, история вызовов.

> **Важно:** Проксировать или транскодировать аудио через FastAPI **не нужно**. Голос идёт напрямую WebRTC (SRTP/Opus) между APK и браузером через ваш существующий `coturn`.

---

## 2. Переменные окружения (`.env`)

Добавить в конфигурацию Docker Compose / `.env` (секреты не коммитить):

```env
# Включает модуль моста
BRIDGE_ENABLED=true

# ID единственного владельца (аккаунта в вашей существующей системе auth)
BRIDGE_OWNER_ID=<ваш_user_id>

# SHA-256 хеш Bearer-токена для Android APK (в БД/env хранить только хеш!)
# Генерация токена: python -c "import secrets,hashlib; t=secrets.token_urlsafe(32); print('TOKEN=',t); print('HASH=',hashlib.sha256(t.encode()).hexdigest())"
BRIDGE_PHONE_TOKEN_SHA256=<hex_sha256>

# Ключ шифрования тел SMS в SQLite (32 байта base64, AES-256-GCM)
# Генерация: python -c "import os,base64; print(base64.b64encode(os.urandom(32)).decode())"
BRIDGE_SMS_ENC_KEY_B64=<base64_32_bytes>

# Параметры coturn (переиспользуйте ваши существующие!)
BRIDGE_COTURN_URLS=stun:turn.example.com:3478,turn:turn.example.com:3478?transport=udp,turn:turn.example.com:3478?transport=tcp
BRIDGE_COTURN_STATIC_AUTH_SECRET=<ваш_static_auth_secret>
BRIDGE_COTURN_TTL_SECONDS=3600
# Опционально, если включён TLS 5349/443:
# turns:turn.example.com:5349?transport=tcp

# Таймаут ожидания ответа ПК на входящий звонок (сек)
BRIDGE_RING_TIMEOUT_SECONDS=45

# Каталог для загруженных с телефона диагностических zip-архивов (не отдавать статикой!)
BRIDGE_DIAG_DIR=/data/bridge_diag
```

---

## 3. Модель безопасности

1. **Авторизация веб-клиента (`/api/bridge/web/*`, `/ws/bridge/web`)**:
   - Используется ваша существующая сессия / JWT / cookie авторизация.
   - **Обязательная проверка** на каждом REST- и WS-эндпоинте: `current_user.id == BRIDGE_OWNER_ID` (иначе `403 Forbidden` / WS close `4403`).
   - Для защиты от CSWSH на `/ws/bridge/web` проверять заголовок `Origin` (только ваш домен).
2. **Авторизация телефона (`/api/bridge/phone/*`, `/ws/bridge/phone`)**:
   - Заголовок `Authorization: Bearer <token>`.
   - **Запрещено** передавать Bearer-токен в query string (чтобы не попадал в логи Nginx).
   - Сравнение через `hmac.compare_digest(sha256(token), BRIDGE_PHONE_TOKEN_SHA256)`.
   - Для ротации токена достаточно обновить `BRIDGE_PHONE_TOKEN_SHA256` и перезапустить контейнер (опционально можно добавить хранение токена в SQLite для мгновенной ротации без рестарта).
3. **Шифрование SMS at rest**:
   - Поле текста SMS (`body`) и опционально `ussd_response` шифруются **AES-256-GCM** (`cryptography.hazmat.primitives.ciphers.aead.AESGCM`) ключом `BRIDGE_SMS_ENC_KEY_B64`.
   - В БД хранятся `body_enc BLOB` (ciphertext+tag) и `body_nonce BLOB` (12 байт).
   - Associated Data (`aad`): `f"{external_id}:{address}"` (защищает от подстановки шифротекста между строками).
   - Поиск по открытому тексту SMS на сервере делать не требуется (клиент ищет по номеру/имени контакта или по расшифрованным данным текущей страницы).
4. **Запрет утечки секретов и OTP в логи**:
   - Не логировать тела SMS, ответы USSD, SDP-содержимое (может содержать локальные IP), `Authorization`-заголовок и OTP-коды.
   - В структурированных логах допускаются только: `event_type`, `call_id`, `sim_slot`, `direction`, `duration_s`, `error_code`, `ts`.
5. **Ограничения размеров и rate limiting**:
   - Максимальный размер одного WS-сообщения: `64 KiB`.
   - Rate limit на `/api/bridge/phone/*` и `/api/bridge/web/*` (например, 60 req/min на обычные запросы, 5 req/min на диагностические загрузки).
   - Временные учётные данные `coturn` генерируются по RFC/coturn `use-auth-secret`: `username = f"{unix_exp}:{role}"`, `credential = base64(hmac_sha1(secret, username))`, TTL ≤ 1 час (макс. 24 ч).

---

## 4. Схема SQLite (`WAL` + `STRICT`)

Рекомендуемые PRAGMA при открытии соединения:

```sql
PRAGMA journal_mode = WAL;
PRAGMA busy_timeout = 5000;
PRAGMA synchronous = NORMAL;
PRAGMA foreign_keys = ON;
```

Таблицы (с префиксом `bridge_`, чтобы не конфликтовать с вашим проектом):

```sql
-- Настройки моста (1 строка: id = 1)
CREATE TABLE IF NOT EXISTS bridge_settings (
    id INTEGER PRIMARY KEY CHECK (id = 1),
    routing_mode TEXT NOT NULL DEFAULT 'pc_only_silent'
        CHECK (routing_mode IN ('pc_only_silent', 'phone_and_pc', 'reject_if_pc_offline')),
    ring_timeout_sec INTEGER NOT NULL DEFAULT 45 CHECK (ring_timeout_sec BETWEEN 10 AND 120),
    default_sim_slot INTEGER NOT NULL DEFAULT 0 CHECK (default_sim_slot IN (0, 1)),
    updated_at INTEGER NOT NULL
) STRICT;

INSERT OR IGNORE INTO bridge_settings (id, updated_at) VALUES (1, unixepoch());

-- Последнее состояние телефона и двух SIM
CREATE TABLE IF NOT EXISTS bridge_device_state (
    id INTEGER PRIMARY KEY CHECK (id = 1),
    online INTEGER NOT NULL DEFAULT 0,
    last_seen_at INTEGER NOT NULL DEFAULT 0,
    app_version TEXT,
    audio_backend TEXT,
    battery_pct INTEGER,
    is_charging INTEGER,
    battery_temp_c REAL,
    wifi_connected INTEGER,
    wifi_rssi INTEGER,
    sim_info_json TEXT, -- JSON массив объектов для slot 0 и 1 (carrier, sub_id, signal_dbm, level, net_type, roaming, volte)
    raw_updated_at INTEGER NOT NULL DEFAULT 0
) STRICT;

-- История звонков
CREATE TABLE IF NOT EXISTS bridge_calls (
    call_id TEXT PRIMARY KEY,              -- UUID от телефона (или от сервера при исходящем)
    direction TEXT NOT NULL CHECK (direction IN ('incoming', 'outgoing')),
    sim_slot INTEGER NOT NULL CHECK (sim_slot IN (0, 1)),
    subscription_id INTEGER,
    carrier_name TEXT,
    remote_number TEXT NOT NULL,
    contact_name TEXT,
    status TEXT NOT NULL CHECK (status IN (
        'ringing', 'dialing', 'connecting', 'active',
        'ended', 'missed', 'rejected', 'failed'
    )),
    routing_mode_used TEXT,
    started_at INTEGER NOT NULL,           -- unix ms
    answered_at INTEGER,                   -- unix ms
    ended_at INTEGER,                      -- unix ms
    duration_sec INTEGER NOT NULL DEFAULT 0,
    end_reason TEXT,
    -- Необязательные итоговые метрики WebRTC (из getStats)
    avg_rtt_ms REAL,
    packet_loss_pct REAL,
    source TEXT NOT NULL DEFAULT 'live' CHECK (source IN ('live', 'sync'))
) STRICT;

CREATE INDEX IF NOT EXISTS idx_bridge_calls_started ON bridge_calls(started_at DESC);
CREATE INDEX IF NOT EXISTS idx_bridge_calls_number ON bridge_calls(remote_number);

-- SMS (тела зашифрованы AES-256-GCM)
CREATE TABLE IF NOT EXISTS bridge_sms (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    external_id TEXT NOT NULL UNIQUE,      -- идемпотентный ключ с телефона (напр. "android:<id>" или UUID для исходящих)
    direction TEXT NOT NULL CHECK (direction IN ('incoming', 'outgoing')),
    sim_slot INTEGER NOT NULL CHECK (sim_slot IN (0, 1)),
    subscription_id INTEGER,
    carrier_name TEXT,
    address TEXT NOT NULL,                 -- номер или буквенный отправитель (напр. "900", "T-Bank")
    contact_name TEXT,
    body_enc BLOB NOT NULL,                -- AES-256-GCM ciphertext+tag
    body_nonce BLOB NOT NULL,              -- 12 bytes
    status TEXT NOT NULL DEFAULT 'received'
        CHECK (status IN ('queued', 'sending', 'sent', 'delivered', 'failed', 'received')),
    is_read INTEGER NOT NULL DEFAULT 0,
    ts INTEGER NOT NULL,                   -- unix ms
    error_text TEXT
) STRICT;

CREATE INDEX IF NOT EXISTS idx_bridge_sms_ts ON bridge_sms(ts DESC);
CREATE INDEX IF NOT EXISTS idx_bridge_sms_address_ts ON bridge_sms(address, ts DESC);
CREATE INDEX IF NOT EXISTS idx_bridge_sms_unread ON bridge_sms(is_read) WHERE is_read = 0;

-- USSD-журнал (ответ тоже шифруется)
CREATE TABLE IF NOT EXISTS bridge_ussd (
    request_id TEXT PRIMARY KEY,
    sim_slot INTEGER NOT NULL CHECK (sim_slot IN (0, 1)),
    subscription_id INTEGER,
    code TEXT NOT NULL,
    response_enc BLOB,
    response_nonce BLOB,
    status TEXT NOT NULL CHECK (status IN ('pending', 'ok', 'error', 'timeout')),
    created_at INTEGER NOT NULL,
    completed_at INTEGER
) STRICT;

CREATE INDEX IF NOT EXISTS idx_bridge_ussd_created ON bridge_ussd(created_at DESC);

-- Контакты (кэш с телефона)
CREATE TABLE IF NOT EXISTS bridge_contacts (
    contact_id TEXT NOT NULL,              -- Android ContactsContract._ID
    phone_norm TEXT NOT NULL,              -- нормализованный номер (+79991234567)
    phone_display TEXT NOT NULL,
    display_name TEXT NOT NULL,
    photo_hash TEXT,
    updated_at INTEGER NOT NULL,
    PRIMARY KEY (contact_id, phone_norm)
) STRICT;

CREATE INDEX IF NOT EXISTS idx_bridge_contacts_name ON bridge_contacts(display_name);
CREATE INDEX IF NOT EXISTS idx_bridge_contacts_phone ON bridge_contacts(phone_norm);

-- Диагностические архивы, присланные с телефона
CREATE TABLE IF NOT EXISTS bridge_diagnostics (
    id TEXT PRIMARY KEY,
    filename TEXT NOT NULL,
    size_bytes INTEGER NOT NULL,
    app_version TEXT,
    created_at INTEGER NOT NULL
) STRICT;
```

---

## 5. REST API контракт (FastAPI)

Общие правила:
- Все эндпоинты используют `Annotated` + Pydantic v2 модели + явный return type (`response_model` там, где публичная схема отличается).
- Все даты/таймстемпы — `int` (Unix epoch в **миллисекундах**, кроме `updated_at`/`created_at`/`ttl` где явно указаны секунды — либо унифицируйте в ms).
- При `device_offline` команды, требующие немедленной доставки, возвращают `503 Service Unavailable` с `{"code": "phone_offline", "message": "Телефон не в сети"}`.

### 5.1. Для веб-клиента (`/api/bridge/web/*`, auth: session/JWT + `owner_id`)

| Метод | Путь | Назначение |
|---|---|---|
| `GET` | `/api/bridge/web/bootstrap` | Первоначальная загрузка: `settings`, `device_state`, `active_call` (если есть), `pc_connections`, `unread_sms_count`, `ice_servers` (coturn HMAC) |
| `GET` | `/api/bridge/web/ice-servers` | Свежие временные STUN/TURN-учётные данные (TTL 1 ч) |
| `PATCH` | `/api/bridge/web/settings` | Обновить `routing_mode`, `ring_timeout_sec`, `default_sim_slot` (рассылает обновлённые настройки телефону по WSS) |
| `GET` | `/api/bridge/web/calls?limit=50&before_ts=...&q=...` | История звонков (пагинация по курсору `before_ts`) |
| `GET` | `/api/bridge/web/sms/threads?limit=50` | Список диалогов (последнее расшифрованное сообщение, `unread_count`, `last_sim_slot`) |
| `GET` | `/api/bridge/web/sms/messages?address=...&sim_slot=0&limit=50&before_ts=...` | Сообщения диалога (расшифровываются в памяти на лету; `sim_slot` опционален для разделения SIM 1 / SIM 2) |
| `POST` | `/api/bridge/web/sms/send` | Отправить SMS: `{ "address": "+7...", "body": "...", "sim_slot": 0 }` → создаёт запись `queued`, ставит команду телефону по WSS, возвращает созданный объект |
| `POST` | `/api/bridge/web/sms/mark-read` | `{ "address": "...", "sim_slot": 0 }` (или `{"ids": [...]}`) |
| `DELETE` | `/api/bridge/web/sms/{id}` | Удалить SMS из кэша VPS (полезно для удаления OTP) |
| `GET` | `/api/bridge/web/contacts?q=...&limit=100` | Поиск контактов по имени/номеру |
| `POST` | `/api/bridge/web/contacts/sync` | Запросить внеочередную синхронизацию контактов с телефона |
| `GET` | `/api/bridge/web/ussd?limit=20` | История USSD-запросов |
| `POST` | `/api/bridge/web/ussd/send` | `{ "code": "*100#", "sim_slot": 0 }` → создаёт `pending`, шлёт команду на телефон |
| `GET` | `/api/bridge/web/diagnostics` | Список диагностических архивов |
| `POST` | `/api/bridge/web/diagnostics/request` | Попросить телефон собрать свежий `logcat` + системный отчёт и загрузить на VPS |
| `GET` | `/api/bridge/web/diagnostics/{id}/download` | Скачать диагностический `.zip` (`Content-Disposition: attachment`) |

### 5.2. Для Android APK (`/api/bridge/phone/*`, auth: `Authorization: Bearer <token>`)

| Метод | Путь | Назначение |
|---|---|---|
| `GET` | `/api/bridge/phone/config` | Текущие настройки (`routing_mode`, `ring_timeout_sec`, `default_sim_slot`) + свежие `ice_servers` |
| `POST` | `/api/bridge/phone/sync/calls` | Пакетная идемпотентная синхронизация истории звонков (`INSERT OR IGNORE` / upsert по `call_id`, до 500 записей) |
| `POST` | `/api/bridge/phone/sync/sms` | Пакетная идемпотентная синхронизация SMS (до 200 записей, сервер шифрует `body` перед записью) |
| `POST` | `/api/bridge/phone/sync/contacts` | Полный или инкрементальный синк контактов (до 1000 записей за батч + флаг `is_final`) |
| `POST` | `/api/bridge/phone/diagnostics` | `multipart/form-data` загрузка диагностического `.zip` (лимит 25 МБ, проверка расширения/magic bytes `PK\x03\x04`) |

---

## 6. WebSocket протокол сигналинга и событий

Два отдельных эндпоинта:
- Телефон: `wss://<domain>/ws/bridge/phone` (auth: заголовок `Authorization: Bearer <token>` при handshake)
- Веб-клиент: `wss://<domain>/ws/bridge/web` (auth: существующая cookie/сессия + проверка `Origin` и `owner_id`)

> **Замечание по одновременным вкладкам:** разрешить несколько открытых вкладок веб-клиента. При входящем звонке уведомляются **все** открытые вкладки; та вкладка, которая первой пришлёт `call.answer`, получает эксклюзивный `owner_web_client_id` для этого `call_id`, остальным вкладкам уходит `call.answered_elsewhere` (чтобы перестали звонить).

### 6.1. Единый конверт сообщения

```json
{
  "type": "call.incoming",
  "id": "uuid-msg-id",
  "ts": 1766080000000,
  "payload": {}
}
```

### 6.2. Системные сообщения и keepalive
- `ping` / `pong` каждые **20 секунд** (и на уровне WS frames, и/или JSON).
- Если от телефона нет сообщений > **50 секунд** → помечать `online = 0` и рассылать веб-клиентам `phone.status` (`online: false`).
- `phone.telemetry` (телефон → сервер → веб, каждые 30–60 с и при изменении):
  ```json
  {
    "app_version": "0.1.0",
    "audio_backend": "hal_mixer",
    "battery_pct": 84,
    "is_charging": true,
    "battery_temp_c": 31.2,
    "wifi_connected": true,
    "wifi_rssi": -54,
    "routing_mode": "pc_only_silent",
    "sims": [
      {
        "sim_slot": 0,
        "subscription_id": 1,
        "carrier_name": "MTS",
        "signal_dbm": -81,
        "signal_level": 4,
        "network_type": "LTE",
        "is_roaming": false,
        "volte_enabled": true
      },
      {
        "sim_slot": 1,
        "subscription_id": 2,
        "carrier_name": "Megafon",
        "signal_dbm": -93,
        "signal_level": 3,
        "network_type": "LTE",
        "is_roaming": false,
        "volte_enabled": true
      }
    ]
  }
  ```

### 6.3. Жизненный цикл звонка и WebRTC-сигналинг

| `type` | Направление | Описание и ключевые поля `payload` |
|---|---|---|
| `call.incoming` | Телефон → Сервер → Все веб | `{ call_id, sim_slot, subscription_id, carrier_name, remote_number, contact_name, routing_mode_used, phone_mic_muted }` |
| `call.dial` | Веб → Сервер → Телефон | `{ call_id, sim_slot, remote_number }` |
| `call.state` | Телефон → Сервер → Все веб | `{ call_id, state: "ringing"|"dialing"|"connecting"|"active"|"ended"|"missed"|"rejected"|"failed", sim_slot, phone_mic_muted?, end_reason?, duration_sec? }` |
| `call.answer` | Веб → Сервер → Телефон | `{ call_id }` (сервер фиксирует `active_web_client_id`, остальным вкладкам шлёт `call.answered_elsewhere`) |
| `call.answered_elsewhere` | Сервер → Прочие веб | `{ call_id }` |
| `call.reject` | Веб → Сервер → Телефон | `{ call_id }` |
| `call.hangup` | Двунаправленно | `{ call_id, reason? }` |
| `call.mute` | Веб → Сервер → Телефон | `{ call_id, muted: true|false }` |
| `call.mute_phone_mic` | Веб → Сервер → Телефон | `{ call_id, muted: true|false }` (включение/выключение физического микрофона серверного телефона) |
| `call.hold` | Веб → Сервер → Телефон | `{ call_id, held: true|false }` |
| `call.dtmf` | Веб → Сервер → Телефон | `{ call_id, digit: "0".."9"| "*" | "#" }` |
| `webrtc.offer` | Веб ↔ Сервер ↔ Телефон | `{ call_id, sdp }` (**инициатор offer по умолчанию — веб-клиент** после `call.answer` или `call.state: dialing/active`, чтобы проще переиспользовать `setSinkId` и ICE) |
| `webrtc.answer` | Телефон ↔ Сервер ↔ Веб | `{ call_id, sdp }` |
| `webrtc.ice` | Веб ↔ Сервер ↔ Телефон | `{ call_id, candidate, sdp_mid, sdp_m_line_index }` |
| `webrtc.ice_restart` | Веб/Телефон → Сервер → Пир | `{ call_id }` (при смене Wi-Fi ↔ LTE или `iceConnectionState: failed`) |
| `webrtc.stats` | Телефон/Веб → Сервер | `{ call_id, rtt_ms, packet_loss_pct, jitter_ms, selected_candidate_type }` |

**Обработка `reject_if_pc_offline`:** сервер сообщает телефону в `phone.welcome` и событиях `pc.presence` (`{ online: true|false, active_tabs: N }`), чтобы телефон мог принять решение **мгновенно и без задержки**, даже если запрос на VPS займёт лишние 200 ms.

### 6.4. SMS, USSD и команды

| `type` | Направление | Описание и `payload` |
|---|---|---|
| `sms.incoming` | Телефон → Сервер → Все веб | `{ external_id, sim_slot, subscription_id, carrier_name, address, body, ts }` (сервер шифрует, сохраняет, рассылает расшифрованный JSON по WSS аутентифицированному `owner_id`) |
| `sms.send` | Веб / Сервер → Телефон | `{ external_id, sim_slot, address, body }` (поддерживается как через REST, так и напрямую по `/ws/bridge/web`) |
| `sms.status` | Телефон → Сервер → Все веб | `{ external_id, status: "sending"|"sent"|"delivered"|"failed", error_text? }` |
| `ussd.send` | Веб / Сервер → Телефон | `{ request_id, sim_slot, code }` (REST или `/ws/bridge/web`) |
| `ussd.result` | Телефон → Сервер → Все веб | `{ request_id, status: "ok"|"error"|"timeout", response }` |
| `settings.updated` | Двунаправленно | `{ routing_mode, ring_timeout_sec, default_sim_slot }` (REST `PATCH` или `/ws/bridge/web`) |
| `sync.request` | Веб → Сервер | `{}` (`Tone Client` вызывает при подключении; сервер отвечает пакетами `sync.calls`, `sync.sms`, `sync.contacts`) |
| `sync.calls` | Сервер → Веб | `{ items: [...] }` (последние до 100 звонков) |
| `sync.sms` | Сервер → Веб | `{ items: [...] }` (последние до 100 расшифрованных SMS) |
| `sync.contacts` | Сервер → Веб | `{ items: [...] }` (до 500 контактов) |
| `contacts.sync_request` | Сервер → Телефон | `{}` |
| `diagnostics.request` | Сервер → Телефон | `{ request_id }` |
| `diagnostics.ready` | Телефон → Сервер → Все веб | `{ id, filename, size_bytes }` |

---

## 7. Настройка `coturn` (проверка)

Убедитесь, что существующий `coturn`:
1. Работает с `--use-auth-secret` и тем же `static-auth-secret`, что и в `.env` FastAPI.
2. Слушает `3478/udp` и `3478/tcp` (и желательно `5349/tcp` TLS как резерв для строгих отельных Wi-Fi).
3. Проброшен диапазон UDP relay портов (например, `49152-65535/udp` или ваш суженный диапазон) и задан `--external-ip=<PUBLIC_IP>`.
4. Запрещает релей на приватные/loopback IP (защита от SSRF через TURN): `--no-loopback-peers`, `--no-multicast-peers`, `denied-peer-ip=10.0.0.0-10.255.255.255`, `172.16.0.0-172.31.255.255`, `192.168.0.0-192.255.255.255`.
5. Оптимальный аудио-кодек на стороне клиентов: `Opus` (in-band FEC `useinbandfec=1`, `usedtx=1`, mono). Серверу для этого ничего перекодировать не нужно.

---

## 8. Пример конфигурации Nginx

Добавить внутрь существующего `server { ... }` с HTTPS:

```nginx
# WebSocket сигналинг (длительное соединение)
location /ws/bridge/ {
    proxy_pass http://backend:8000;
    proxy_http_version 1.1;
    proxy_set_header Upgrade $http_upgrade;
    proxy_set_header Connection "upgrade";
    proxy_set_header Host $host;
    proxy_set_header X-Real-IP $remote_addr;
    proxy_set_header X-Forwarded-For $proxy_add_x_forwarded_for;
    proxy_set_header X-Forwarded-Proto $scheme;
    proxy_read_timeout 120s;
    proxy_send_timeout 120s;
    proxy_buffering off;
    access_log off; # не логировать детали WS-сессий
}

# Загрузка диагностических архивов (до 25 МБ)
location = /api/bridge/phone/diagnostics {
    proxy_pass http://backend:8000;
    client_max_body_size 25m;
    proxy_set_header Host $host;
    proxy_set_header X-Real-IP $remote_addr;
    proxy_set_header X-Forwarded-Proto $scheme;
}

# REST API моста
location /api/bridge/ {
    proxy_pass http://backend:8000;
    client_max_body_size 5m;
    proxy_set_header Host $host;
    proxy_set_header X-Real-IP $remote_addr;
    proxy_set_header X-Forwarded-Proto $scheme;
    # Не логировать тела/SMS; при необходимости использовать отдельный лог без query string
}
```

---

## 9. ТЗ для фронтенда (vanilla JS / HTML / CSS)

Новый раздел внутри существующего веб-приложения (например, `/phone` или вкладка «Телефон»):

1. **Виджет состояния телефона в шапке (всегда видим в разделе):**
   - Онлайн/оффлайн индикатор (и время последнего контакта).
   - Заряд батареи + иконка зарядки + температура.
   - Wi-Fi / мобильный интернет (RSSI / тип сети).
   - Две карточки SIM (`SIM 1` / `SIM 2`): оператор, уровень сигнала (шкала/dBm), тип сети (`LTE/3G`), статус VoLTE.
   - Переключатель режима входящих звонков: `Только ПК (тихо)` / `Телефон + ПК` / `Сброс, если ПК оффлайн`.
2. **Звонилка (Dialer):**
   - Переключатель `SIM 1` / `SIM 2` (по умолчанию из `settings.default_sim_slot`).
   - Поле номера (поддержка вставки и поиска по контактам) + цифровая клавиатура + кнопка вызова.
3. **Входящий / активный звонок:**
   - **Web Notifications API** (запрос разрешения по кнопке «Включить уведомления») + звуковой рингтон (через HTMLAudioElement / Web Audio API; учесть политику autoplay браузера — разблокировать звук первым кликом).
   - Мигающий `document.title` при входящем звонке и новом непрочитанном SMS (например, `(1) Входящий звонок...`).
   - Карточка входящего вызова: имя контакта / номер, **бейдж SIM 1 / SIM 2 + оператор**, кнопки «Ответить» / «Сбросить».
   - Экран активного звонка: таймер, `Mute`, `Hold`, **DTMF-клавиатура**, завершение звонка.
4. **Аудиоустройства и качество WebRTC:**
   - Выбор микрофона и динамиков/гарнитуры через `navigator.mediaDevices.enumerateDevices()` + `audioEl.setSinkId(deviceId)` (сохранять выбор в `localStorage`) + ползунок громкости.
   - Кнопка «Проверить звук» (короткий тест-тон на выбранный динамик).
   - Компактный индикатор качества связи во время звонка из `pc.getStats()` (каждые 2 с): RTT (ms), packet loss (%), jitter (ms), тип соединения (`Direct` / `TURN UDP` / `TURN TCP`).
5. **SMS:**
   - Список диалогов с бейджем непрочитанных, временем и последней SIM.
   - Внутри диалога: бейдж SIM на каждом сообщении, статус отправки (`queued/sent/delivered/failed`), выбор SIM для ответа, кнопка «Удалить» (для удаления старых OTP-кодов).
6. **USSD:**
   - Поле ввода кода (например, `*100#`), выбор SIM, кнопка «Выполнить», история запросов и ответов.
7. **Контакты и история вызовов:**
   - Поиск контактов, кнопка «Позвонить» / «SMS» рядом с контактом, кнопка «Синхронизировать с телефона».
   - История вызовов: направление, SIM-бейдж, длительность, статус, быстрый перезвон / открыть SMS.
8. **Диагностика (вкладка/модалка «Обслуживание»):**
   - Кнопка «Запросить свежий лог с телефона» и список `.zip`-отчётов со ссылкой на скачивание.

---

## 10. Чеклист приёмки (Definition of Done для VPS-разработчика)

- [ ] SQLite-таблицы созданы в режиме `WAL` + `STRICT`, `body` SMS и `response` USSD реально зашифрованы в файле БД (проверить через `sqlite3` CLI — открытого текста нет).
- [ ] Доступ к `/api/bridge/web/*` и `/ws/bridge/web` закрыт для любых пользователей кроме `BRIDGE_OWNER_ID` (`403`/`4403`).
- [ ] Доступ к `/api/bridge/phone/*` и `/ws/bridge/phone` закрыт без валидного Bearer-токена (`401`/`4401`).
- [ ] В логах Nginx и FastAPI не попадают `Authorization`, тела SMS, OTP-коды и SDP.
- [ ] `GET /api/bridge/web/ice-servers` возвращает временные HMAC-учётные данные `coturn`, проверено соединение через TURN.
- [ ] WSS-соединение стабильно держит `ping/pong` > 10 минут без обрывов по таймауту Nginx.
- [ ] При отключении телефона от WSS `device_state.online` переходит в `0` за ~50 с и веб-UI обновляется без перезагрузки страницы.
- [ ] Веб-клиент корректно отправляет `webrtc.offer`, принимает `answer`/ICE, позволяет сменить микрофон и динамик (`setSinkId`), показывает RTT/loss/jitter.

---

## 11. Что передать нам после завершения (или для совместного теста)

1. Базовый HTTPS-адрес (например, `https://example.com`) — отсюда APK сформирует `https://example.com/api/bridge/phone/*` и `wss://example.com/ws/bridge/phone`.
2. Сгенерированный **тестовый Bearer-токен** для телефона (передать безопасным каналом, не в git).
3. Подтверждение, какие `BRIDGE_COTURN_URLS` настроены (включён ли `tcp`/`tls` fallback).
4. Подтверждение, что все названия полей JSON-сообщений соответствуют разделу 6 (или список согласованных правок).
