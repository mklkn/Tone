# Magisk-модуль `gsmbridge_privapp` (Tone Server)

**🇷🇺 Русский** | [EN English](#english)

Модуль устанавливает **Tone Server** (`ru.gsmbridge.app`) как системное привилегированное приложение (`/system/priv-app/GsmBridge`) с XML-разрешениями `privapp-permissions-gsmbridge.xml` (6 прав для захвата и маршрутизации звонков) и нативной библиотекой `libjingle_peerconnection_so.so`.
Модуль **не** подменяет системные библиотеки (`audioserver`, `libaudioflinger.so`) и **не** меняет `sepolicy`.

## Установка (Android 10–15)
1. Скачайте **`tone-server-privapp-vX.Y.Z.zip`** (например, `tone-server-privapp-v1.1.4.zip`) из **[GitHub Releases](https://github.com/mklkn/tone-remote-sim/releases/latest)** (или соберите локально: `gradle assembleRelease` в `android-app/` с вашим release keystore или `-PallowDebugReleaseSigning=true` для локальной отладки, затем `python magisk-module/pack.py` — скрипт сам выставит LF, права `0755` и положит `libjingle_peerconnection_so.so`).
2. Прошейте архив через **Magisk → Модули → Установить из хранилища** и перезагрузите телефон.
3. Дальнейшие обновления (с тем же release-ключом) можно устанавливать прямо из **Tone Client → Настройки → Обновления** — как через **GitHub Releases**, так и ручной OTA-отправкой `.apk`/`.zip` по **любому активному каналу** (быстрый HTTP через Tailscale P2P на порт `8766`, **WebRTC DataChannel** с бинарной дельтой FastCDC+gzip через Cloudflare / VPS / Tone Relay + TURN или резервные E2E-чанки) без повторной прошивки Magisk.

## Откат
1. **Magisk → Модули** → отключить или удалить **Tone Server Priv-App Permissions** → перезагрузить телефон.
2. При бутлупе: Safe Mode (удерживать **Громкость Вниз** при загрузке) или `adb wait-for-device shell magisk --remove-modules`.

---

<a id="english"></a>

## English

Installs **Tone Server** (`ru.gsmbridge.app`) as a privileged system app with `privapp-permissions-gsmbridge.xml` (6 call-audio & telephony permissions) and `libjingle_peerconnection_so.so`. It does **not** replace `audioserver`/`libaudioflinger.so` and does **not** modify `sepolicy`.

- **Install (Android 10–15):** Flash **`tone-server-privapp-vX.Y.Z.zip`** (e.g. `tone-server-privapp-v1.1.4.zip`) from **[GitHub Releases](https://github.com/mklkn/tone-remote-sim/releases/latest)** via **Magisk → Modules → Install from storage** and reboot (or build locally with `gradle assembleRelease` in `android-app/` with your release keystore — or `-PallowDebugReleaseSigning=true` for local testing — followed by `python magisk-module/pack.py`). Subsequent updates signed with the same release key can be installed over-the-air from **Tone Client → Settings → Updates** via **GitHub Releases** or manual `.apk`/`.zip` push over **any active channel** (Tailscale HTTP port `8766`, **WebRTC DataChannel** FastCDC delta+gzip over Cloudflare / VPS / Tone Relay + TURN, or E2E chunk fallback) without re-flashing Magisk.
- **Rollback:** Disable/remove **Tone Server Priv-App Permissions** in Magisk and reboot (or hold Volume Down for Safe Mode / run `adb wait-for-device shell magisk --remove-modules`).
