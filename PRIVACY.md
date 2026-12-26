# Политика конфиденциальности / Privacy Policy

**🇷🇺 [Русский](#русский) &nbsp;|&nbsp; EN [English](#english)**

---

<a id="русский"></a>

## 🇷🇺 Русский

### Отсутствие сбора данных (100% self-hosted)

**Tone** работает полностью на устройствах и инфраструктуре пользователя. Разработчик проекта (**mklkn**):

- **не управляет никакими серверами** для работы Tone;
- **не собирает и не получает** телеметрию, аналитику, отчёты о сбоях, номера телефонов, тексты SMS, коды OTP, контакты, историю вызовов или аудиопотоки.

Поскольку разработчик не осуществляет сбор, хранение или обработку персональных данных пользователей, проект изначально спроектирован в соответствии с принципами минимизации данных (**152-ФЗ** и **GDPR**). Все данные остаются под вашим контролем на ваших собственных устройствах и выбранной вами инфраструктуре.

### Потоки данных по режимам подключения

- **Tailscale P2P:** трафик передаётся напрямую между вашими собственными устройствами по зашифрованной приватной P2P-сети WireGuard (Tailscale). Промежуточные релеи Tone и публичные STUN-серверы не используются.
- **Cloudflare Workers / Свой VPS Relay:** все полезные данные (SMS, OTP, контакты, история вызовов, сигналинг SDP) шифруются сквозным шифрованием **AES-256-GCM** на ваших устройствах. Релей видит только сетевые метаданные подключения (IP-адреса, время, объём пакетов) и никогда не получает открытый текст SMS, OTP или SDP.
- **Публичные MQTT-брокеры (EMQX / HiveMQ):** полезные данные также шифруются сквозным шифрованием **AES-256-GCM**, однако сторонние публичные тестовые брокеры видят IP-адреса, время подключений и метаданные пакетов и подчиняются собственным условиям использования (ToS). Для полной приватности метаданных используйте собственный MQTT-брокер, свой VPS или Cloudflare Workers.
- **WebRTC STUN/TURN:** в режимах релея и MQTT для определения внешнего NAT-адреса при звонках могут использоваться публичные STUN-серверы (`stun.l.google.com:19302`, `stun1.l.google.com:19302`, `stun.cloudflare.com:3478`), которые видят только ваш IP-адрес и порт, но не содержимое звонка. В режиме Tailscale P2P публичные STUN-серверы не задействуются.

> Автопроверка обновлений в **Tone Client** включена по умолчанию (при запуске и раз в 12 часов) и обращается напрямую к `api.github.com` / `github.com` для проверки новых релизов репозитория. Её можно отключить в *Настройки → Обновления → Автообновление с GitHub*.

---

<a id="english"></a>

## EN English

### Zero Data Collection (100% Self-Hosted)

**Tone** is 100% self-hosted on your own devices and infrastructure. The developer (**mklkn**):

- **operates no backend servers** for Tone;
- **collects zero** telemetry, analytics, crash reports, phone numbers, SMS messages, OTP codes, contacts, call logs, or audio streams.

Because the developer neither collects nor processes user personal data, Tone is designed from the ground up to align with data-minimization principles under **152-FZ** and **GDPR**. All data remains under your control on your own devices and the transport infrastructure you choose.

### Data Flows by Connection Mode

- **Tailscale P2P:** traffic travels directly between your own devices over an encrypted private WireGuard (Tailscale) peer-to-peer link. No Tone relay or public STUN server is involved.
- **Cloudflare Workers / Self-Hosted VPS Relay:** all application payloads (SMS, OTPs, contacts, call logs, WebRTC SDP signaling) are end-to-end encrypted with **AES-256-GCM** on your devices. The relay only sees transport/connection metadata (IP addresses, timestamps, packet sizes) and never sees plaintext SMS, OTPs, or SDP.
- **Public MQTT Brokers (EMQX / HiveMQ):** payloads are likewise end-to-end encrypted with **AES-256-GCM**, but public third-party test brokers still observe IP addresses, connection timing, and packet metadata and are governed by their own Terms of Service. Use your own MQTT broker, VPS, or Cloudflare Workers for full metadata privacy.
- **WebRTC STUN/TURN:** in relay and MQTT modes, voice calls may query public STUN servers (`stun.l.google.com:19302`, `stun1.l.google.com:19302`, `stun.cloudflare.com:3478`) solely for NAT discovery (they see only IP/port metadata, never call media). Public STUN servers are omitted in Tailscale P2P mode.

> Built-in update checking in **Tone Client** is enabled by default (on launch and every 12 hours) and queries `api.github.com` / `github.com` directly for new repository releases. You can disable it anytime under *Settings → Updates → Auto-update from GitHub*.
