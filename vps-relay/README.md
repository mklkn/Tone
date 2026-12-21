# Tone Relay (Headless VPS Relay)

**🇷🇺 Русский** | [EN English](#english)

Лёгкий WSS-посредник **без веб-интерфейса и базы данных** для маршрута `Tone Server ↔ VPS ↔ Tone Client`.
SMS, OTP, контакты и SDP на VPS не сохраняются и не логируются (оффлайн-очередь SMS держит сам **Tone Server**).

## Пошаговый запуск через Docker (с нуля)

Требования: любой Linux VPS с **доменом (HTTPS)**, установленным **Docker** (`docker compose`) и **Nginx** (или любым другим HTTPS-прокси).

### Шаг 1 — Скачать файлы релея на VPS
```bash
mkdir -p ~/tone-relay && cd ~/tone-relay
BASE="https://raw.githubusercontent.com/mklkn/tone/main/vps-relay"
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
| `HOST` / `PORT` | Оставьте `0.0.0.0` и `8080` (снаружи порт закрыт на `127.0.0.1:8080`). |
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
В ответе должно быть: `{"ok":true,"phone_online":false,"clients":0}`.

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
- **Tone Server** → *Настройки* → *Свой VPS* → введите `https://ваш-домен` → раскройте *«Дополнительно: токен доступа вручную»* → вставьте **`PHONE_TOKEN`** (строка `1)`) → **Сохранить и применить** → **Запустить сервер**.
- **Tone Client** → *Настройки* → *VPS* → введите `https://ваш-домен` (или отсканируйте QR с сервера) и вставьте **`BRIDGE_WEB_TOKEN`** (строка `3)`) → **Сохранить и подключить**.

### Альтернатива: запуск без Docker (systemd)
Положите файлы в `/opt/tone-relay`, создайте `.venv`, установите `requirements.txt`, положите `tone-relay.service` в `/etc/systemd/system/` и выполните `sudo systemctl enable --now tone-relay`.

---

<a id="english"></a>

## English

Lightweight **stateless WSS relay** with no web UI and no database for `Tone Server ↔ VPS ↔ Tone Client`. SMS, OTPs, contacts, and SDP are never stored or logged on the VPS.

### Quick Docker Setup (from scratch)

```bash
# 1. Download relay files
mkdir -p ~/tone-relay && cd ~/tone-relay
BASE="https://raw.githubusercontent.com/mklkn/tone/main/vps-relay"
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

Then add the blocks from `nginx.conf.example` to your HTTPS Nginx `server { ... }`, reload Nginx (`sudo nginx -t && sudo systemctl reload nginx`), verify `https://your-domain/healthz`, and enter the URL + tokens into **Tone Server** (`PHONE_TOKEN`) and **Tone Client** (`BRIDGE_WEB_TOKEN`).

**Alternative: Caddy (automatic HTTPS without Nginx/Certbot):** add 3 lines to `/etc/caddy/Caddyfile` and run `sudo systemctl reload caddy` (Caddy proxies WebSockets automatically):
```caddyfile
your-domain {
    reverse_proxy 127.0.0.1:8080
}
```

Non-loopback binds refuse empty or default dev tokens at startup. Smoke test: `python3 test_relay.py`.
