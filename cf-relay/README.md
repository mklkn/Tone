# Cloudflare Worker + Realtime TURN (`cf-relay`)

**🇷🇺 Русский** | [EN English](#english)

Каждый пользователь может за ~1–2 минуты развернуть **свой** личный E2E-релей и бесплатный TURN (1 000 ГБ/мес) прямо **из Tone Client** — без ПК, без терминала и **без аккаунта GitHub**. Cloudflare видит только зашифрованный `AES-256-GCM` трафик и сетевые метаданные; SMS, OTP, номера и контакты не читаются и не хранятся.

## Способ 1 (рекомендуется) — автодеплой в 1 касание из Tone Client

1. Откройте **Tone Client → Настройки → Подключение → Cloudflare** и нажмите **«1. Получить API-токен Cloudflare»**.
2. Войдите в бесплатный аккаунт Cloudflare. Ссылка из приложения **автоматически предзаполняет** имя токена `Tone`, область `All accounts` и нужные права:
   - **Account → Workers Scripts: Edit** *(загрузка Worker и секретов)*
   - **Account → Account Settings: Read** *(получение ID аккаунта)*
   - **Account → Account Analytics: Read** *(необязательно: отображение полосы остатка лимита 1 000 ГБ TURN)*
   - **Account → Realtime Admin (или Realtime): Edit** *(опционально — автосоздание бесплатного TURN 1 000 ГБ/мес для 4G/5G; проверьте наличие права на странице создания токена)*
3. Прокрутите вниз → **Continue to summary → Create Token → Copy**.
4. Вставьте API-токен в **Tone Client** и нажмите **«2. Развернуть и добавить в резерв»** (~4 сек). Tone Client автоматически:
   - найдёт или зарегистрирует поддомен `*.workers.dev` *(на совсем новом аккаунте Cloudflare при необходимости откройте «Workers & Pages» один раз в браузере и нажмите «Развернуть» повторно)*;
   - загрузит бандл `tone-cf-relay` с SQLite Durable Object (`ToneRelayDO`);
   - сгенерирует и сохранит секрет `PHONE_TOKEN` *(при повторном деплое поверх существующего Worker текущий `PHONE_TOKEN` сохраняется)*;
   - создаст ключ **Cloudflare Realtime TURN** и запишет секреты `TURN_KEY_ID` и `TURN_KEY_API_TOKEN` (при наличии права Realtime);
   - дождётся готовности `https://tone-cf-relay.<поддомен>.workers.dev/healthz`;
   - проверит канал на **Tone Server** и сохранит его в резерв (если клиент уже подключён по другому каналу, например через Tone Relay), либо скопирует `PHONE_TOKEN` для ручного ввода в **Tone Server** и привязки по одноразовому QR.
5. `CLIENT_TOKEN` и `PHONE_TOKEN_SHA256` вручную создавать **не нужно** — Worker сам генерирует 256-битный `client_token` в хранилище SQLite DO и передаёт его через одноразовый QR или удалённую настройку. API-токен Cloudflare сохраняется **зашифрованным в Android Keystore** на устройстве для удобного обновления Worker в 1 клик (например, чтобы включить новый эндпоинт `/status` без смены `PHONE_TOKEN` и TURN); его можно удалить в любой момент кнопкой **«Очистить токен»** или отозвать в панели Cloudflare.

## Способ 2 — деплой через CLI (`wrangler`)

```bash
cd cf-relay
npx wrangler login
npx wrangler deploy
npx wrangler secret put PHONE_TOKEN
# Опционально, для звонков через строгий 4G/5G (1 000 ГБ/мес бесплатно):
npx wrangler secret put TURN_KEY_ID
npx wrangler secret put TURN_KEY_API_TOKEN
```

*(Для обратной совместимости также поддерживаются секреты `PHONE_TOKEN_SHA256` и `CLIENT_TOKEN`. При желании в Cloudflare Dashboard → Worker → Settings → Domains & Routes можно привязать свой домен.)*

## Эндпоинты и архитектура Worker

- `GET /healthz` — простая проверка доступности edge Worker (`{"ok":true,"mode":"cf-e2e-relay"}`, используется как резерв для старых версий Worker).
- `GET /status` — авторизованная проверка токена (`Authorization: Bearer` / `X-Web-Token`), доступности Durable Object `ToneRelayDO` и реального статуса подключения сервера (`{"ok":true,"mode":"cf-e2e-relay","auth":true,"phone_online":true|false}`, `401` при неверном токене, `Cache-Control: no-store`). Если у вас уже развёрнут старый Worker, просто нажмите **«2. Развернуть и добавить в резерв»** в Tone Client (с сохранённым API-токеном) — Worker обновится на месте без смены `PHONE_TOKEN` и TURN.
- `GET /ice` — выдача кэшируемых временных ICE/TURN-серверов Cloudflare Realtime TURN (авторизация `Authorization: Bearer <PHONE_TOKEN>` или `X-Web-Token: <client_token>`). Полученный TURN автоматически доступен в общих TURN-профилях для Cloudflare и Tone Relay.
- `GET /ws/bridge/phone` и `GET /ws/bridge/web` — «слепой» E2E-релей `AES-256-GCM` на базе **SQLite Durable Objects с WebSocket Hibernation API** (без `setInterval`).
- `GET /ws/pair?room=<32-hex>&role=server|client` — одноразовый канал 5-минутной QR-привязки.

## Локальная проверка и лимиты Cloudflare

```bash
node cf-relay/test_worker.mjs
```

- **Realtime TURN:** 1 000 ГБ/мес бесплатно (`stun.cloudflare.com:3478` без лимита).
- **Workers + SQLite Durable Objects:** 100 000 запросов/день и 13 000 ГБ·с/день с использованием WebSocket Hibernation API.

---

<a id="english"></a>

## English

Deploy your own personal blind **AES-256-GCM** E2E relay and free TURN (1,000 GB/month) directly from **Tone Client** in ~1–2 minutes — no PC, no terminal, and **no GitHub account required**. Cloudflare never reads or stores SMS, OTPs, numbers, or contacts.

### Option 1 (Recommended) — In-app 1-tap Auto-Deploy from Tone Client

1. Open **Tone Client → Settings → Connection → Cloudflare** and tap **1. Get Cloudflare API token**.
2. Sign in to a free Cloudflare account. The link opened by Tone Client **pre-fills** token name `Tone`, `All accounts`, and the required permissions automatically:
   - **Account → Workers Scripts: Edit** *(upload Worker & secrets)*
   - **Account → Account Settings: Read** *(resolve account ID)*
   - **Account → Account Analytics: Read** *(optional: displays the 1,000 GB TURN quota bar)*
   - **Account → Realtime Admin (or Realtime): Edit** *(optional — auto-provisions free 1,000 GB/mo 4G/5G TURN; verify Realtime is listed on the token page)*
3. Scroll down → **Continue to summary → Create Token → Copy**.
4. Paste the token in **Tone Client** and tap **2. Deploy & add to backup** (~4 sec). Tone Client automatically:
   - resolves or registers your `*.workers.dev` subdomain *(on a brand-new Cloudflare account, if subdomain creation requires initialization, open Workers & Pages once in your browser and tap Deploy again)*;
   - uploads `tone-cf-relay` with its SQLite Durable Object (`ToneRelayDO`);
   - generates and writes the `PHONE_TOKEN` secret *(when re-deploying over an existing Worker, the existing `PHONE_TOKEN` is preserved)*;
   - creates a **Cloudflare Realtime TURN** key and saves `TURN_KEY_ID` + `TURN_KEY_API_TOKEN` when Realtime permission is present;
   - verifies `https://tone-cf-relay.<subdomain>.workers.dev/healthz` warmup;
   - verifies and provisions the channel onto **Tone Server** automatically (when already connected via another channel such as Tone Relay), or copies `PHONE_TOKEN` for manual entry into **Tone Server** + 5-minute QR pairing.
5. You do **not** need `CLIENT_TOKEN` or `PHONE_TOKEN_SHA256` — the Worker auto-generates a 256-bit `client_token` in SQLite DO storage and delivers it via one-time QR pairing or remote provisioning. The Cloudflare API token is stored **encrypted in Android Keystore** on-device for 1-tap Worker updates (e.g. upgrading in-place to enable `/status` without rotating `PHONE_TOKEN` or TURN); you can clear it anytime via **Clear saved token** or revoke it in Cloudflare.

### Option 2 — CLI Deploy (`wrangler`)

```bash
cd cf-relay
npx wrangler login
npx wrangler deploy
npx wrangler secret put PHONE_TOKEN
# Optional, for strict 4G/5G voice calls (1,000 GB/mo free):
npx wrangler secret put TURN_KEY_ID
npx wrangler secret put TURN_KEY_API_TOKEN
```

*(Backwards-compatible with `PHONE_TOKEN_SHA256` and `CLIENT_TOKEN`. You can optionally bind a custom domain under Worker → Settings → Domains & Routes.)*

### Endpoints & Architecture

- `GET /healthz` — basic edge Worker reachability probe (`{"ok":true,"mode":"cf-e2e-relay"}`, used as fallback for older Workers).
- `GET /status` — authenticated (`Authorization: Bearer` / `X-Web-Token`) probe verifying token validity, `ToneRelayDO` reachability, and live server presence (`{"ok":true,"mode":"cf-e2e-relay","auth":true,"phone_online":true|false}`, `401` on invalid token, `Cache-Control: no-store`). Existing users can tap **2. Deploy & add to backup** in Tone Client (using the saved API token) to upgrade their Worker in-place without changing `PHONE_TOKEN` or TURN keys.
- `GET /ice` — authenticated (`Authorization: Bearer <PHONE_TOKEN>` or `X-Web-Token: <client_token>`) endpoint returning cached ephemeral Cloudflare Realtime TURN/STUN `ice_servers` (shared across Cloudflare and Tone Relay TURN profiles).
- `GET /ws/bridge/phone` & `GET /ws/bridge/web` — blind `AES-256-GCM` E2E WebSocket relay powered by **SQLite Durable Objects with the WebSocket Hibernation API** (no `setInterval`).
- `GET /ws/pair?room=<32-hex>&role=server|client` — one-time 5-minute QR pairing channel.

### Smoke Test & Free Tier

```bash
node cf-relay/test_worker.mjs
```

Free tier: **1,000 GB/month** Realtime TURN (`stun.cloudflare.com:3478` unmetered) + **100,000 req/day** Workers/SQLite DO using WebSocket Hibernation.
