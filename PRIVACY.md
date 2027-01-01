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

### Потоки данных и внешние сервисы по режимам подключения

- **Tailscale (WireGuard P2P / DERP):** трафик передаётся напрямую между вашими собственными устройствами по зашифрованной приватной P2P-сети WireGuard (либо через релей Tailscale DERP, если прямой NAT-обход недоступен). Tailscale обрабатывает сетевые метаданные (IP-адреса и порты) согласно собственной политике конфиденциальности. Промежуточные релеи Tone в этом режиме не используются; для WebRTC ICE используется встроенный локальный STUN-сервер Tone Server (`:8765`), а публичные STUN-серверы (`stun.cloudflare.com:3478`, `stun.l.google.com:19302`) подключены как резервный фолбэк.
- **Cloudflare Workers, автодеплой (`api.cloudflare.com`) и Cloudflare Realtime TURN (`rtc.live.cloudflare.com`):**
  - Все полезные данные (SMS, OTP, контакты, история вызовов, сигналинг SDP) шифруются сквозным шифрованием **AES-256-GCM**, а голос — **DTLS-SRTP**. Cloudflare видит только IP-адреса и технические метаданные соединений и никогда не получает открытый текст SMS, OTP, контактов или аудио.
  - При автодеплое Worker и TURN в 1 касание **Tone Client** обращается напрямую к **`api.cloudflare.com`** с вашим API-токеном Cloudflare. API-токен **шифруется и хранится только локально на вашем устройстве** (никогда не передаётся разработчику или третьим лицам, кроме `api.cloudflare.com`), и вы можете в любой момент отозвать его в панели Cloudflare.
  - Для звонков через 4G/5G ваш Worker запрашивает временные TURN-ключи у **`rtc.live.cloudflare.com`** (Cloudflare Realtime TURN), который ретранслирует зашифрованные медиапакеты, видя только IP/порты.
- **Свой VPS Relay:** все полезные данные шифруются сквозным шифрованием **AES-256-GCM** на ваших устройствах. Ваш VPS видит только сетевые метаданные подключения (IP-адреса, время, объём пакетов) и не хранит и не логирует открытый текст SMS, OTP или SDP.
- **Пользовательские TURN-профили и прямая проверка:** добавленные вами TURN-серверы обрабатывают сетевые метаданные (IP/порты) и ретранслируют зашифрованный WebRTC-трафик согласно политикам выбранных вами операторов. При добавлении или сохранении TURN-профиля **Tone Client** выполняет прямой проверочный STUN/TURN-запрос к указанному адресу.
- **Резервный канал Tone Relay (публичные MQTT-брокеры EMQX / HiveMQ):** полезные данные также шифруются сквозным шифрованием **AES-256-GCM**, однако сторонние публичные тестовые брокеры (`broker.emqx.io`, `broker.hivemq.com`) видят IP-адреса, время подключений и метаданные пакетов и подчиняются собственным условиям использования (ToS). Для постоянной работы и полной приватности метаданных рекомендуется собственный MQTT-брокер, Cloudflare Workers или свой VPS.
- **WebRTC STUN-серверы:** для определения внешнего NAT-адреса при звонках могут использоваться публичные STUN-серверы (`stun.cloudflare.com:3478`, `stun.l.google.com:19302`, а в Tone Relay также `stun.sipnet.ru:3478`), которые видят только ваш IP-адрес и порт, но не содержимое звонка. В режиме Tailscale P2P первым используется встроенный локальный STUN на Tone Server (`:8765`), а `stun.cloudflare.com:3478` и `stun.l.google.com:19302` служат резервным фолбэком.
- **Проверка обновлений на GitHub:** автопроверка обновлений в **Tone Client** включена по умолчанию (при запуске и раз в 12 часов) и обращается напрямую к `api.github.com` / `github.com` для проверки новых релизов репозитория. Её можно отключить в *Настройки → Обновления → Автообновление с GitHub*.
- **Диагностические отчёты совместимости (аудио и зарядка):** JSON-отчёты, формируемые в мастерах совместимости звука и зарядки, содержат только технические параметры устройства (модель, SoC, оболочка, флаги `audio_policy` и узлов `sysfs`), **не содержат** номеров телефонов, контактов, SMS или аудиозаписей, никогда не отправляются автоматически и копируются исключительно в локальный буфер обмена по нажатию пользователя.

---

<a id="english"></a>

## EN English

### Zero Data Collection (100% Self-Hosted)

**Tone** is 100% self-hosted on your own devices and infrastructure. The developer (**mklkn**):

- **operates no backend servers** for Tone;
- **collects zero** telemetry, analytics, crash reports, phone numbers, SMS messages, OTP codes, contacts, call logs, or audio streams.

Because the developer neither collects nor processes user personal data, Tone is designed from the ground up to align with data-minimization principles under **152-FZ** and **GDPR**. All data remains under your control on your own devices and the transport infrastructure you choose.

### Data Flows & External Endpoints by Connection Mode

- **Tailscale (WireGuard P2P / DERP):** traffic travels directly between your own devices over an encrypted private WireGuard peer-to-peer link (or via Tailscale DERP relays when direct NAT traversal is unavailable). Tailscale handles network metadata (IP addresses and ports) under Tailscale's own privacy policy. No Tone relay is used in Tailscale P2P mode; WebRTC ICE uses Tone Server's built-in local STUN server (`:8765`) first, with public STUN (`stun.cloudflare.com:3478`, `stun.l.google.com:19302`) kept as a fallback.
- **Cloudflare Workers, 1-Tap Auto-Deploy (`api.cloudflare.com`), & Cloudflare Realtime TURN (`rtc.live.cloudflare.com`):**
  - All application payloads (SMS, OTPs, contacts, call logs, WebRTC SDP signaling) are end-to-end encrypted with **AES-256-GCM**, and voice media is encrypted with **DTLS-SRTP**. Cloudflare only observes IP addresses and technical connection metadata and never sees plaintext SMS, OTPs, contacts, or audio.
  - During in-app 1-tap Worker/TURN deployment, **Tone Client** communicates directly with **`api.cloudflare.com`** using your Cloudflare API token. Your API token is **encrypted/stored locally on your device only** (never transmitted to the developer or any third party other than `api.cloudflare.com`), and can be revoked anytime in the Cloudflare dashboard.
  - For 4G/5G calls, your Worker requests ephemeral TURN credentials from **`rtc.live.cloudflare.com`** (Cloudflare Realtime TURN), which relays encrypted media packets while observing IP/port metadata only.
- **Self-Hosted VPS Relay:** all application payloads are end-to-end encrypted with **AES-256-GCM** on your devices. Your VPS only sees connection metadata (IP addresses, timestamps, packet sizes) and never stores or logs plaintext SMS, OTPs, or SDP.
- **Custom TURN Profiles & Direct Verification Probes:** custom TURN servers configured by you process network metadata (IP/ports) and relay encrypted WebRTC media under your chosen providers' policies. Adding or editing a TURN profile performs a direct STUN/TURN verification probe against its endpoint.
- **Tone Relay Backup (Public MQTT Brokers EMQX / HiveMQ):** payloads are likewise end-to-end encrypted with **AES-256-GCM**, while public third-party test brokers (`broker.emqx.io`, `broker.hivemq.com`) still observe IP addresses, connection timing, and packet metadata under their own Terms of Service. For regular use and full metadata privacy, deploy your own MQTT broker, Cloudflare Worker, or VPS.
- **WebRTC STUN Servers:** for NAT discovery during calls, WebRTC may query public STUN servers (`stun.cloudflare.com:3478`, `stun.l.google.com:19302`, plus `stun.sipnet.ru:3478` in Tone Relay mode) solely for IP/port reflection (never call audio). In Tailscale P2P mode, Tone Server's built-in local STUN (`:8765`) is used first, with `stun.cloudflare.com:3478` and `stun.l.google.com:19302` retained as fallback.
- **GitHub Update Checks:** built-in update checking in **Tone Client** is enabled by default (on launch and every 12 hours) and queries `api.github.com` / `github.com` directly for new repository releases. You can disable it anytime under *Settings → Updates → Auto-update from GitHub*.
- **Compatibility Diagnostics Reports (Audio & Charge):** optional JSON reports generated by the Audio and Charge Compatibility Wizards contain strictly technical hardware parameters (device model, SoC, ROM, `audio_policy` and `sysfs` capability flags), contain **zero** phone numbers, contacts, SMS, or audio recordings, are never transmitted automatically, and are only copied to your local clipboard when you explicitly tap Copy.
