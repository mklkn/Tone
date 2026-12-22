# Cloudflare Worker + Realtime TURN (`cf-relay`)

**🇷🇺 Русский** | [EN English](#english)

Каждый пользователь может за ~3–5 минут развернуть **свой** личный E2E-релей прямо **из браузера на телефоне** (без ПК, Python и терминала). Cloudflare видит только зашифрованный `AES-256-GCM` трафик; SMS, OTP, номера и контакты не читаются и не хранятся.

## Способ 1 — с телефона в 1 клик

[![Deploy to Cloudflare Workers](https://deploy.workers.cloudflare.com/button)](https://deploy.workers.cloudflare.com/?url=https://github.com/mklkn/tone/tree/main/cf-relay)

*(Для форка замените `mklkn/tone` на свой `username/repo`.)*

1. Откройте **Tone Server** → режим **Cloudflare (E2E + TURN)** → нажмите **«Сгенерировать секрет»** (ключ скопируется в буфер).
2. Нажмите кнопку **Deploy to Cloudflare Workers** в браузере, войдите в бесплатный аккаунт Cloudflare и подтвердите создание Worker.
3. В настройках созданного Worker (**Settings → Variables and Secrets**) добавьте **Secret**:
   - `PHONE_TOKEN` — вставьте скопированный секрет из Tone Server.
   - *(Опционально, для звонков через строгий 4G/NAT)* в Cloudflare Dashboard откройте **Realtime → TURN Server → Create TURN key** и добавьте два Secret: `TURN_KEY_ID` и `TURN_KEY_API_TOKEN`.
   - `CLIENT_TOKEN` и `PHONE_TOKEN_SHA256` создавать **не нужно** — Worker сам сгенерирует 256-битный `client_token` и передаст его на Tone Client через одноразовый QR.
4. Скопируйте URL Worker (`https://tone-cf-relay.<user>.workers.dev`) и проверьте доступность URL в браузере серверного телефона (при необходимости можно привязать свой домен в **Worker → Settings → Domains & Routes**):
   `https://<your-worker>/healthz` → должно вернуть `{"ok":true,"mode":"cf-e2e-relay"}`.
5. В **Tone Server** вставьте URL Worker → **«Запустить сервер»** → дождитесь статуса онлайн → **«Показать QR-код (5 мин)»**.
6. В **Tone Client** нажмите **«Сканировать QR-код»** — адрес Worker, клиентский токен и E2E-ключ сохранятся автоматически, одноразовый QR сгорит.

## Способ 2 — CLI (для разработчиков)

```bash
cd cf-relay
npx wrangler login
npx wrangler deploy
npx wrangler secret put PHONE_TOKEN
# Опционально для TURN:
npx wrangler secret put TURN_KEY_ID
npx wrangler secret put TURN_KEY_API_TOKEN
```

*(Для обратной совместимости также поддерживаются `PHONE_TOKEN_SHA256` и `CLIENT_TOKEN`.)*

## Локальная проверка и лимиты Cloudflare

```bash
node cf-relay/test_worker.mjs
```

- **Realtime TURN:** 1 000 ГБ/мес бесплатно (`stun.cloudflare.com` без лимита).
- **Workers + SQLite Durable Objects:** 100 000 запросов/день и 13 000 ГБ·с/день; используется WebSocket Hibernation API (без `setInterval`).

---

<a id="english"></a>

## English

Deploy your own personal blind **AES-256-GCM** E2E relay directly from a **phone browser** in ~3–5 minutes (no PC, Python, or terminal). Cloudflare never reads or stores SMS, OTPs, numbers, or contacts.

### Option 1 — 1-click browser deploy

[![Deploy to Cloudflare Workers](https://deploy.workers.cloudflare.com/button)](https://deploy.workers.cloudflare.com/?url=https://github.com/mklkn/tone/tree/main/cf-relay)

*(For a fork, replace `mklkn/tone` with your own `username/repo`.)*

1. Open **Tone Server** → **Cloudflare (E2E + TURN)** → tap **Generate Secret** (copies `PHONE_TOKEN`).
2. Tap **Deploy to Cloudflare Workers**, sign in to a free Cloudflare account, and deploy.
3. In **Worker → Settings → Variables and Secrets**, add **Secret**:
   - `PHONE_TOKEN` — paste the copied secret.
   - *(Optional, for strict 4G/NAT voice)* **Realtime → TURN Server → Create TURN key** → add `TURN_KEY_ID` and `TURN_KEY_API_TOKEN`.
   - You do **not** need `CLIENT_TOKEN` or `PHONE_TOKEN_SHA256` — the Worker auto-generates a 256-bit `client_token` and hands it over during one-time QR pairing.
4. Check URL availability in the server phone's browser — `https://<your-worker>/healthz` should return `{"ok":true,"mode":"cf-e2e-relay"}` (if needed, you can attach a custom domain under **Worker → Settings → Domains & Routes**).
5. Paste the Worker URL into **Tone Server**, start the server, open the **5-minute one-time QR**, and scan it in **Tone Client**.

### Option 2 — CLI deploy & smoke test

```bash
cd cf-relay
npx wrangler login
npx wrangler deploy
npx wrangler secret put PHONE_TOKEN
node test_worker.mjs
```

Free tier: **1,000 GB/month** Realtime TURN + **100,000 req/day** Workers/SQLite DO using WebSocket Hibernation.
