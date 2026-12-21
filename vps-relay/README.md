# Tone Relay (Headless VPS Relay)

**🇷🇺 Русский** | [EN English](#english)

Лёгкий WSS-посредник **без веб-интерфейса и базы данных** для маршрута `Tone Server ↔ VPS ↔ Tone Client`.
SMS, OTP, контакты и SDP на VPS не сохраняются и не логируются (оффлайн-очередь SMS держит сам **Tone Server**).

## Эндпоинты
- `GET /healthz` — статус процесса (`ok`, `phone_online`, `clients`)
- `WSS /ws/bridge/phone` — вход для **Tone Server** (`Authorization: Bearer <token>`)
- `WSS /ws/bridge/web` — вход для **Tone Client** (`X-Web-Token: <token>` или `Authorization: Bearer <token>`)

## Переменные окружения (`.env`)
```env
HOST=127.0.0.1
PORT=8080
BRIDGE_PHONE_TOKEN_SHA256=<sha256_hex_токена_сервера>
BRIDGE_WEB_TOKEN=<токен_клиента>
BRIDGE_COTURN_URLS=stun:turn.example.com:3478,turn:turn.example.com:3478?transport=udp
BRIDGE_COTURN_STATIC_AUTH_SECRET=<secret_от_coturn>
BRIDGE_COTURN_TTL_SECONDS=3600
```

Генерация токена и его SHA-256:
```bash
python3 -c "import secrets,hashlib; t=secrets.token_urlsafe(32); print('TOKEN=',t); print('SHA256=',hashlib.sha256(t.encode()).hexdigest())"
```

## Запуск
- **Docker Compose:** поместить `.env` рядом с `docker-compose.yml` → `docker compose up -d --build`
- **systemd:** положить файлы в `/opt/tone-relay`, создать `.venv`, поставить `requirements.txt`, установить `tone-relay.service` в `/etc/systemd/system/` → `systemctl enable --now tone-relay`
- **Nginx:** добавить блок из `nginx.conf.example` в HTTPS `server { ... }`

## Проверка
```bash
python3 test_relay.py
```

---

<a id="english"></a>

## English

Lightweight **stateless WSS relay** with no web UI and no database for `Tone Server ↔ VPS ↔ Tone Client`. It never stores or logs SMS, OTPs, contacts, or SDP (Tone Server keeps the offline SMS queue).

- **Endpoints:** `GET /healthz`, `WSS /ws/bridge/phone` (`Authorization: Bearer`), `WSS /ws/bridge/web` (`X-Web-Token` or `Authorization: Bearer`).
- **Deploy:** copy `.env` next to `docker-compose.yml` and run `docker compose up -d --build` (or use `tone-relay.service` + `nginx.conf.example`). Non-loopback binds refuse default dev tokens at startup.
- **Test:** `python3 test_relay.py`.
