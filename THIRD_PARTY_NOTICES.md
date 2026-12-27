# Third-Party Notices

Tone incorporates or bundles the following third-party software, libraries, icons, and assets. Each component remains subject to its own license terms.

---

## Android Applications (`android-app`, `client-app`, `shared`)

### Google WebRTC (`libjingle_peerconnection_so.so`)
- **Distribution:** Bundled via `io.getstream:stream-webrtc-android:1.3.10` (and extracted into the Magisk module ZIP for privileged native library loading).
- **License:** BSD-3-Clause + WebRTC Additional IP Rights Grant (Patents)
- **Source:** https://webrtc.googlesource.com/src/
- **Embedded components within WebRTC include:**
  - **BoringSSL** — OpenSSL / ISC License
  - **Opus** — BSD-3-Clause
  - **libvpx** — BSD-3-Clause
  - **Abseil** — Apache-2.0

### Stream WebRTC Android (`io.getstream:stream-webrtc-android:1.3.10`)
- **License:** Apache-2.0
- **Source:** https://github.com/GetStream/webrtc-android

### Java-WebSocket & SLF4J
- **`org.java-websocket:Java-WebSocket:1.6.0`** — MIT License (https://github.com/TooTallNate/Java-WebSocket)
- **`org.slf4j:slf4j-api`** — MIT License (https://www.slf4j.org/)

### OkHttp & Okio
- **`com.squareup.okhttp3:okhttp:4.12.0`** — Apache-2.0 (https://github.com/square/okhttp)
- **`com.squareup.okio:okio`** — Apache-2.0 (https://github.com/square/okio)

### ZXing & ZXing Android Embedded
- **`com.google.zxing:core`** — Apache-2.0 (https://github.com/zxing/zxing)
- **`com.journeyapps:zxing-android-embedded`** — Apache-2.0 (https://github.com/journeyapps/zxing-android-embedded)

### AndroidX, Material Components & Kotlin
- **AndroidX (`androidx.core:core-ktx`, `androidx.appcompat:appcompat`)** — Apache-2.0 (https://developer.android.com/jetpack/androidx)
- **Material Components for Android (`com.google.android.material:material`)** — Apache-2.0 (https://github.com/material-components/material-components-android)
- **Kotlin Standard Library & `kotlinx-coroutines-android`** — Apache-2.0 (https://github.com/JetBrains/kotlin, https://github.com/Kotlin/kotlinx.coroutines)

---

## Headless VPS Relay (`vps-relay`)

- **FastAPI** — MIT License (https://github.com/fastapi/fastapi)
- **Uvicorn** — BSD-3-Clause (https://github.com/encode/uvicorn)
- **websockets** — BSD-3-Clause (https://github.com/python-websockets/websockets)

---

## Icons & Visual Assets

- **Google Material Symbols Rounded & Material Design Icons** — Apache-2.0 (https://fonts.google.com/icons, https://github.com/google/material-design-icons)
- **Feather / Lucide outline icons** — MIT / ISC License (https://feathericons.com/, https://lucide.dev/)
- **GitHub Mark & Simple Icons** — CC0-1.0 / Trademark Notice (https://simpleicons.org/). The GitHub Invertocat mark vector is sourced via Simple Icons (CC0-1.0). GitHub and the Invertocat logo are trademarks of GitHub, Inc., used strictly for nominative identification of GitHub Releases updates with no affiliation or endorsement.

### Cryptocurrency & Network Logos (Nominative Use)
- **Bitcoin (BTC) logo** — CC0 / Public Domain
- **Ethereum (ETH) logo (`logo_eth.png`)** — CC BY 4.0 (Ethereum Foundation, https://ethereum.org/assets/, https://creativecommons.org/licenses/by/4.0/)
- **Other cryptocurrency and blockchain network logos** (USDT, USDC, TRON, TON, BSC, Aptos, Solana, Polygon, Base, Arbitrum) are trademarks or brand assets of their respective owners and are used solely for nominative identification of donation networks in `DONATE.md` and the in-app support screen. Tone is not affiliated with, endorsed by, or sponsored by any of these projects or foundations.

---

## Magisk Module Standalone Installer Script

### `magisk-module/META-INF/com/google/android/update-binary`
- **License:** GPL-3.0-or-later
- **Copyright:** Copyright (C) topjohnwu (`Magisk` `module_installer.sh`)
- **Source:** https://github.com/topjohnwu/Magisk
- **Notice:** `update-binary` is distributed as a separate, standalone Magisk installer script aggregated inside the `tone-server-privapp-*.zip` archive solely to invoke Magisk's `install_module` routine. It is **not** linked with Tone's application code and is **not** subject to the Commons Clause condition in [LICENSE](LICENSE). The full text of the GNU General Public License v3.0 is available at https://www.gnu.org/licenses/gpl-3.0.txt.
