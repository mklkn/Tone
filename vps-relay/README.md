# Tone Relay (Headless VPS Relay)

**🇷🇺 Русский** | [EN English](#english)

Лёгкий WSS-посредник **без веб-интерфейса и базы данных** для маршрута `Tone Server ↔ VPS ↔ Tone Client`.
Режим VPS использует то же сквозное шифрование **AES-256-GCM**, что и Cloudflare/MQTT, поддерживает одноразовую QR-привязку (`/ws/bridge/pair`, 5 мин) и автоматическое обновление динамических TURN-ключей. VPS-релей видит только зашифрованный трафик и метаданные подключения — открытый текст SMS, OTP, контактов и SDP никогда не доступен релею, не сохраняется и не логируется (оффлайн-очередь SMS держит сам **Tone Server**).

## Пошаговый запуск через Docker (с нуля)

Требования: любой Linux VPS с **доменом (HTTPS)**, установленным **Docker** (`docker compose`) и **Nginx** (или любым другим HTTPS-прокси).

### Шаг 1 — Скачать файлы релея на VPS
```bash
mkdir -p ~/tone-relay && cd ~/tone-relay
BASE="https://raw.githubusercontent.com/mklkn/tone-remote-sim/main/vps-relay"
for f in Dockerfile docker-compose.yml requirements.txt relay.py .env.example nginx.conf.example; do
  curl -fsSLO "$BASE/$f"
done
```

### Шаг 2 — Сгенерировать два случайных токена
Выполните команду и **сохраните оба токена** (они понадобятся в телефонах):
```bash
python3 -c "import secrets,hashlib; p=secrets.token_urlsafe(32); w=secrets.token_urlsafe(32); print('1) PHONE_TOKEN (в Tone Server):', p); print('2) BRIDGE_PHONE_TOKEN_SHA256 (в .env):', hashlib.sha256(p.encode()).hexdigest()); print('3) BRIDGE_WEB_TOKEN (в Tone Client и .env):', w)"
```

### Шаг 3 — Создать и заполнить `.env`
```bash
cp .env.example .env
nano .env
```

Что означают поля в `.env`:

| Переменная | Что это и откуда взять |
|---|---|
| `HOST` / `PORT` | В `.env.example` по умолчанию задан безопасный `HOST=127.0.0.1` и `PORT=8080` (для запуска через `systemd` за Nginx/Caddy). В `docker-compose.yml` внутри контейнера автоматически выставляется `HOST=0.0.0.0`, а наружу публикуется только `127.0.0.1:8080:8080`. |
| `BRIDGE_PHONE_TOKEN_SHA256` | **Хеш** (64 символа) из строки `2)` выше — сам токен `PHONE_TOKEN` на VPS не хранится. |
| `BRIDGE_WEB_TOKEN` | Токен для **Tone Client** из строки `3)` выше. |
| `BRIDGE_COTURN_URLS` | По умолчанию бесплатный Google STUN (хватает для Wi-Fi). Для строгого 4G укажите свой `coturn`. |
| `BRIDGE_COTURN_STATIC_AUTH_SECRET` | Секрет из настроек `coturn` (оставьте пустым, если используете только STUN). |
| `BRIDGE_COTURN_TTL_SECONDS` | Срок жизни временных TURN-ключей в секундах (`3600` = 1 час). |

Сохраните файл (`Ctrl+O` → `Enter` → `Ctrl+X`).

### Шаг 4 — Запустить Docker
```bash
docker compose up -d --build
curl http://127.0.0.1:8080/healthz
```
В ответе должно быть: `{"ok":true,"mode":"vps-e2e-relay"}`.

### Шаг 5 — Включить HTTPS / WSS через Nginx
Внутри вашего HTTPS `server { ... }` (сертификат можно получить через Certbot) добавьте блоки из `nginx.conf.example`:
```bash
cat nginx.conf.example
```
Затем проверьте и перезагрузите Nginx:
```bash
sudo nginx -t && sudo systemctl reload nginx
```
Проверка снаружи: откройте `https://ваш-домен/healthz` — должно вернуть `{"ok":true,...}`.

#### Доп. вариант: Caddy (авто-HTTPS без Nginx и Certbot)
Если у вас установлен Caddy, просто добавьте 3 строки в `/etc/caddy/Caddyfile` (сертификат Let's Encrypt выпустится автоматически, WebSocket проксируется из коробки):
```caddyfile
ваш-домен {
    reverse_proxy 127.0.0.1:8080
}
```
Затем примените конфиг:
```bash
sudo systemctl reload caddy
```

### Шаг 6 — Подключить телефоны
- **Tone Server** → *Настройки* → *VPS* → введите `https://ваш-домен` и вставьте **`PHONE_TOKEN`** (строка `1)`) в поле **«Токен телефона VPS (PHONE_TOKEN)»** → **«Сохранить и применить»** → **«Запустить сервер»** → **«Показать QR-код (5 мин)»**.
- **Tone Client** → *Настройки → Подключение* → нажмите **«Сканировать QR-код с Tone Server»** (или иконку QR-кода в шапке, если другой канал уже настроен — одноразовая привязка через `/ws/bridge/pair` автоматически передаст адрес, `BRIDGE_WEB_TOKEN` и E2E-ключ). Если связь с сервером уже активна по другому каналу (например, через Tone Relay), откройте карточку *VPS*, введите **`https://ваш-домен`** и **`PHONE_TOKEN`** и нажмите **«Проверить и сохранить в резерв»**.

### Альтернатива: запуск без Docker (systemd)
Скачайте также `tone-relay.service` (`curl -fsSLO "$BASE/tone-relay.service"`), создайте непривилегированного пользователя `sudo useradd -r -s /usr/sbin/nologin tone-relay`, положите файлы в `/opt/tone-relay` (`chown -R tone-relay:tone-relay /opt/tone-relay`), создайте `.venv`, установите `requirements.txt`, скопируйте `.env.example` в `/opt/tone-relay/.env` (оставьте `HOST=127.0.0.1` — релей будет принимать соединения только от локального HTTPS-прокси Nginx/Caddy, без прямого выхода в сеть), положите `tone-relay.service` в `/etc/systemd/system/` и выполните `sudo systemctl enable --now tone-relay`.

---

<a id="english"></a>

## English

Lightweight **stateless WSS relay** with no web UI and no database for `Tone Server ↔ VPS ↔ Tone Client`. VPS mode uses the same **AES-256-GCM** end-to-end encryption as Cloudflare/MQTT, supports one-time 5-minute QR pairing (`/ws/bridge/pair`), and refreshes dynamic TURN credentials automatically. The VPS relay never sees plaintext SMS, OTPs, contacts, or SDP and stores or logs none of them.

### Quick Docker Setup (from scratch)

```bash
# 1. Download relay files
mkdir -p ~/tone-relay && cd ~/tone-relay
BASE="https://raw.githubusercontent.com/mklkn/tone-remote-sim/main/vps-relay"
for f in Dockerfile docker-compose.yml requirements.txt relay.py .env.example nginx.conf.example; do
  curl -fsSLO "$BASE/$f"
done

# 2. Generate random tokens (save PHONE_TOKEN for Tone Server and BRIDGE_WEB_TOKEN for Tone Client)
python3 -c "import secrets,hashlib; p=secrets.token_urlsafe(32); w=secrets.token_urlsafe(32); print('1) PHONE_TOKEN:', p); print('2) BRIDGE_PHONE_TOKEN_SHA256:', hashlib.sha256(p.encode()).hexdigest()); print('3) BRIDGE_WEB_TOKEN:', w)"

# 3. Configure .env (see comments inside .env.example)
cp .env.example .env && nano .env

# 4. Start container and verify locally
docker compose up -d --build
curl http://127.0.0.1:8080/healthz
```

Then add the blocks from `nginx.conf.example` to your HTTPS Nginx `server { ... }`, reload Nginx (`sudo nginx -t && sudo systemctl reload nginx`), verify `https://your-domain/healthz` returns `{"ok":true,"mode":"vps-e2e-relay"}`, configure **Tone Server** (*Settings → VPS*: enter `https://your-domain` and paste `PHONE_TOKEN` into **VPS phone token (PHONE_TOKEN)** → **Save & apply** → **Start server** → **Show QR code (5 min)**), and pair **Tone Client** via **Settings → Connection → Scan QR code from Tone Server** (or the header QR icon if another channel is already configured; `/ws/bridge/pair` transfers `BRIDGE_WEB_TOKEN` and the E2E key automatically). If you are already connected to Tone Server via another channel (e.g. Tone Relay), expand **VPS**, enter both `https://your-domain` and `PHONE_TOKEN`, and tap **Verify & save to backup**.

For systemd (without Docker), also fetch `tone-relay.service` (`curl -fsSLO "$BASE/tone-relay.service"`), create the unprivileged `tone-relay` system user (`sudo useradd -r -s /usr/sbin/nologin tone-relay`), copy `.env.example` to `/opt/tone-relay/.env`, and keep the hardened default `HOST=127.0.0.1` so the relay binds to loopback only behind your Nginx/Caddy TLS reverse proxy (`docker-compose.yml` separately overrides `HOST=0.0.0.0` inside the container while publishing only `127.0.0.1:8080:8080` on the host) before enabling `tone-relay.service`.

**Alternative: Caddy (automatic HTTPS without Nginx/Certbot):** add 3 lines to `/etc/caddy/Caddyfile` and run `sudo systemctl reload caddy` (Caddy proxies WebSockets automatically):
```caddyfile
your-domain {
    reverse_proxy 127.0.0.1:8080
}
```

All binds (including `127.0.0.1` loopback) refuse empty, default, placeholder, or non-64-char-SHA256-hex tokens at startup unless `TONE_ALLOW_DEV_TOKENS=1` is explicitly set on loopback. Smoke test: `python3 test_relay.py`.
