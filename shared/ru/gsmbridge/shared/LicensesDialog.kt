package ru.gsmbridge.shared

import android.content.Context
import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import java.util.Locale

/**
 * Self-contained Rules of Use, Privacy & Open-Source Licenses dialog shared by Tone Server and Tone Client.
 * Zero external dependencies — callers supply resolved theme colors via [ThemeColors].
 */
object LicensesDialog {

    data class ThemeColors(
        val surfaceHigh: Int,
        val outline: Int,
        val onSurface: Int,
        val onSurfaceMuted: Int,
        val primary: Int
    )

    data class LicenseEntry(
        val name: String,
        val license: String,
        val summaryEn: String,
        val summaryRu: String
    )

    val ENTRIES: List<LicenseEntry> = listOf(
        LicenseEntry(
            name = "Tone",
            license = "MIT + Commons Clause v1.0",
            summaryEn = "Tone Server & Tone Client by mklkn. Free for personal, educational, and internal use under the MIT License with Commons Clause v1.0 (no commercial resale of the software itself).",
            summaryRu = "Tone Server и Tone Client (автор mklkn). Свободно для личного, учебного и внутреннего использования по лицензии MIT с оговоркой Commons Clause v1.0 (запрет коммерческой перепродажи самого ПО)."
        ),
        LicenseEntry(
            name = "Google WebRTC",
            license = "BSD-3-Clause + WebRTC Patent Grant",
            summaryEn = "Native media engine (libjingle_peerconnection_so.so), including Opus and libvpx (BSD-3-Clause), BoringSSL (OpenSSL/ISC), and Abseil (Apache-2.0). Copyright © Google LLC / The WebRTC Project Authors. Includes the WebRTC Additional IP Rights Grant (Patents).",
            summaryRu = "Нативный медиадвижок (libjingle_peerconnection_so.so), включая Opus и libvpx (BSD-3-Clause), BoringSSL (OpenSSL/ISC) и Abseil (Apache-2.0). Copyright © Google LLC / The WebRTC Project Authors. Включает WebRTC Patent Grant."
        ),
        LicenseEntry(
            name = "Stream WebRTC Android",
            license = "Apache-2.0",
            summaryEn = "io.getstream:stream-webrtc-android — prebuilt Android AAR packaging of Google WebRTC. Copyright © Stream.io, Inc. Licensed under the Apache License, Version 2.0.",
            summaryRu = "io.getstream:stream-webrtc-android — сборка Google WebRTC для Android (AAR). Copyright © Stream.io, Inc. Лицензия Apache License 2.0."
        ),
        LicenseEntry(
            name = "OkHttp & Okio",
            license = "Apache-2.0",
            summaryEn = "HTTP/WebSocket client and I/O library by Square, Inc. Used for relay WebSockets, MQTT-over-WebSocket, Cloudflare API deployment, GitHub update checks, HTTP OTA, and channel probes. Licensed under the Apache License, Version 2.0.",
            summaryRu = "HTTP/WebSocket-клиент и библиотека ввода-вывода от Square, Inc. Используются для relay WebSocket, MQTT-over-WebSocket, автодеплоя через Cloudflare API, проверки обновлений на GitHub, HTTP OTA и проб каналов. Лицензия Apache License 2.0."
        ),
        LicenseEntry(
            name = "Java-WebSocket & SLF4J",
            license = "MIT",
            summaryEn = "Embedded WebSocket server and logging facade used in Tone Server for local/Tailscale P2P signaling. Licensed under the MIT License.",
            summaryRu = "Встроенный WebSocket-сервер и фасад логирования в Tone Server для локального/Tailscale P2P-сигналинга. Лицензия MIT."
        ),
        LicenseEntry(
            name = "ZXing & ZXing Android Embedded",
            license = "Apache-2.0",
            summaryEn = "QR code generation and camera scanning for one-time encrypted pairing. Licensed under the Apache License, Version 2.0.",
            summaryRu = "Генерация и сканирование QR-кодов для одноразового зашифрованного сопряжения. Лицензия Apache License 2.0."
        ),
        LicenseEntry(
            name = "AndroidX, Material Components, Kotlin & Coroutines",
            license = "Apache-2.0",
            summaryEn = "Android Jetpack libraries, Material Components for Android (Google), and Kotlin standard library & kotlinx.coroutines (JetBrains). Licensed under the Apache License, Version 2.0.",
            summaryRu = "Библиотеки Android Jetpack, Material Components for Android (Google), а также стандартная библиотека Kotlin и kotlinx.coroutines (JetBrains). Лицензия Apache License 2.0."
        ),
        LicenseEntry(
            name = "Google Material Symbols & Feather / Lucide Icons",
            license = "Apache-2.0 / MIT / ISC",
            summaryEn = "UI vector iconography from Google Material Symbols Rounded & Material Design Icons (Apache-2.0) and Feather / Lucide Icons (MIT / ISC).",
            summaryRu = "Векторные иконки интерфейса из Google Material Symbols Rounded и Material Design Icons (Apache-2.0), а также Feather / Lucide Icons (MIT / ISC)."
        ),
        LicenseEntry(
            name = "GitHub Mark & Simple Icons",
            license = "CC0-1.0 / Trademark Notice",
            summaryEn = "GitHub Invertocat mark vector sourced via Simple Icons (CC0-1.0). GitHub and the Invertocat logo are trademarks of GitHub, Inc., used strictly for nominative identification of GitHub Releases updates with no affiliation or endorsement.",
            summaryRu = "Векторный логотип GitHub из коллекции Simple Icons (CC0-1.0). GitHub и логотип Invertocat являются товарными знаками GitHub, Inc. и используются исключительно для обозначения обновлений с GitHub Releases без какой-либо аффилиации."
        ),
        LicenseEntry(
            name = "Magisk update-binary",
            license = "GPL-3.0-or-later",
            summaryEn = "Standalone Magisk module installer script (topjohnwu/Magisk) bundled in the Tone Server Magisk ZIP package. Licensed under GNU GPL v3.0 or later as an independent installer script.",
            summaryRu = "Автономный скрипт установки модуля Magisk (topjohnwu/Magisk), входящий в Tone Server Magisk ZIP. Лицензия GNU GPL v3.0 или выше как отдельный установочный скрипт."
        ),
        LicenseEntry(
            name = "Ethereum Logo (logo_eth.png)",
            license = "CC BY 4.0",
            summaryEn = "Ethereum diamond logo (logo_eth.png) by the Ethereum Foundation, licensed under Creative Commons Attribution 4.0 International (https://creativecommons.org/licenses/by/4.0/).",
            summaryRu = "Логотип Ethereum (logo_eth.png) от Ethereum Foundation используется по лицензии Creative Commons Attribution 4.0 International (https://creativecommons.org/licenses/by/4.0/)."
        ),
        LicenseEntry(
            name = "Cryptocurrency & Network Logos",
            license = "Trademark Notice",
            summaryEn = "Cryptocurrency and blockchain network logos shown in the support dialog (USDT, USDC, BTC, ETH, SOL, TRON, TON, BSC, Aptos, Polygon, Base, Arbitrum) are trademarks of their respective owners, used strictly for nominative identification with no affiliation or endorsement.",
            summaryRu = "Логотипы криптовалют и блокчейн-сетей в окне поддержки (USDT, USDC, BTC, ETH, SOL, TRON, TON, BSC, Aptos, Polygon, Base, Arbitrum) являются товарными знаками их правообладателей и используются исключительно для обозначения сетей без какой-либо аффилиации."
        )
    )

    fun show(
        context: Context,
        colors: ThemeColors,
        isRussian: Boolean = Locale.getDefault().language.equals("ru", ignoreCase = true)
    ): AlertDialog {
        val d = context.resources.displayMetrics.density
        val pad = (16 * d).toInt()
        val scroll = ScrollView(context)
        val container = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, (10 * d).toInt(), pad, (8 * d).toInt())
        }
        scroll.addView(container)

        container.addView(buildRulesAndPrivacyCard(context, colors, isRussian, d))

        val sectionTitle = TextView(context).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = (16 * d).toInt()
                bottomMargin = (4 * d).toInt()
            }
            text = if (isRussian) "Лицензии и сторонние компоненты" else "Licenses & Third-Party Notices"
            textSize = 13f
            setTypeface(null, Typeface.BOLD)
            setTextColor(colors.primary)
        }
        container.addView(sectionTitle)

        for (entry in ENTRIES) {
            container.addView(buildAccordionCard(context, entry, colors, isRussian, d))
        }

        return AlertDialog.Builder(context)
            .setTitle(if (isRussian) "Лицензии и правила" else "Licenses & Terms")
            .setView(scroll)
            .setPositiveButton(if (isRussian) "Закрыть" else "Close", null)
            .show()
    }

    private fun buildRulesAndPrivacyCard(
        ctx: Context,
        colors: ThemeColors,
        isRussian: Boolean,
        d: Float
    ): View {
        val card = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding((14 * d).toInt(), (12 * d).toInt(), (14 * d).toInt(), (12 * d).toInt())
            background = roundedBox(colors.surfaceHigh, colors.outline, 12f * d, d)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = (4 * d).toInt() }
        }

        val rulesTitle = TextView(ctx).apply {
            text = if (isRussian) "Правила использования (DISCLAIMER)" else "Rules of Use (DISCLAIMER)"
            textSize = 14f
            setTypeface(null, Typeface.BOLD)
            setTextColor(colors.onSurface)
        }
        val rulesBody = TextView(ctx).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = (4 * d).toInt() }
            text = if (isRussian) {
                "• Только личное использование со своими SIM-картами и своими устройствами.\n" +
                    "• Запрещены установка на чужой телефон без ведома владельца, перехват чужих звонков/SMS, транзит чужого трафика, массовые рассылки и SIM-боксы.\n" +
                    "• Пользователь самостоятельно отвечает за соблюдение законов и условий своего оператора связи.\n" +
                    "• ПО предоставляется «как есть» (AS IS), без каких-либо гарантий."
            } else {
                "• Personal use only, exclusively with your own SIM cards and your own devices.\n" +
                    "• Strictly prohibited: installing on another person's phone without their knowledge, intercepting third-party calls/SMS, transiting third-party traffic, bulk messaging, or operating SIM-boxes.\n" +
                    "• You are solely responsible for complying with applicable laws and your mobile carrier's terms of service.\n" +
                    "• Provided \"AS IS\", without warranty of any kind."
            }
            textSize = 12.5f
            setLineSpacing(2f * d, 1.05f)
            setTextColor(colors.onSurfaceMuted)
        }

        val divider = View(ctx).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                d.toInt().coerceAtLeast(1)
            ).apply {
                topMargin = (10 * d).toInt()
                bottomMargin = (10 * d).toInt()
            }
            setBackgroundColor(colors.outline)
        }

        val privacyTitle = TextView(ctx).apply {
            text = if (isRussian) "Приватность (152-ФЗ / GDPR)" else "Privacy (152-FZ / GDPR)"
            textSize = 14f
            setTypeface(null, Typeface.BOLD)
            setTextColor(colors.onSurface)
        }
        val privacyBody = TextView(ctx).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = (4 * d).toInt() }
            text = if (isRussian) {
                "• Проект полностью self-hosted: автор (mklkn) не собирает телеметрию, аналитику и персональные данные.\n" +
                    "• При использовании Cloudflare Workers, Cloudflare Realtime TURN или собственного VPS-релея весь сигналинг и аудио шифруются E2E, однако хостинг-провайдер видит IP-адреса и технические метаданные соединений. API-токен Cloudflare хранится на вашем устройстве в зашифрованном виде (Android Keystore) и отправляется только на api.cloudflare.com при автодеплое.\n" +
                    "• Tailscale (WireGuard P2P / DERP) и пользовательские TURN-серверы обрабатывают сетевые метаданные (IP/порты) в соответствии с политиками выбранных вами операторов; при добавлении TURN выполняется прямой проверочный запрос к его адресу.\n" +
                    "• Канал Tone Relay (публичные MQTT-брокеры EMQX / HiveMQ) также шифрует трафик E2E, но оператор брокера видит IP-адреса и метаданные. Для постоянной работы рекомендуется свой брокер, Cloudflare Worker, Tailscale или VPS.\n" +
                    "• Для обхода NAT в WebRTC используются STUN-серверы (Google, Cloudflare, Sipnet). Автоматическая проверка обновлений в Tone Client (включена по умолчанию, отключается в Настройках) обращается к api.github.com / github.com.\n" +
                    "• Диагностические JSON-отчёты мастеров звука и зарядки не содержат персональных данных (без номеров, SMS и записей), никуда не отправляются и копируются только локально по нажатию пользователя."
            } else {
                "• Fully self-hosted: the author (mklkn) collects no telemetry, analytics, or personal data.\n" +
                    "• When using Cloudflare Workers, Cloudflare Realtime TURN, or a self-hosted VPS relay, all signaling and media are E2E-encrypted, while the hosting provider observes IP addresses and connection metadata. Your Cloudflare API token is stored encrypted on-device (Android Keystore) and sent only to api.cloudflare.com during auto-deploy.\n" +
                    "• Tailscale (WireGuard P2P / DERP) and custom TURN profiles observe network metadata (IP/ports) under your chosen providers' policies; adding a TURN profile performs a direct verification probe to its endpoint.\n" +
                    "• Tone Relay (public EMQX / HiveMQ MQTT brokers) is E2E-encrypted, while broker operators can observe IP addresses and metadata. For regular use, deploy your own broker, Cloudflare Worker, Tailscale, or VPS.\n" +
                    "• WebRTC NAT traversal uses STUN servers (Google, Cloudflare, Sipnet). Automatic update checks in Tone Client (enabled by default, can be disabled in Settings) connect to api.github.com / github.com.\n" +
                    "• Optional Audio & Charge Compatibility JSON reports contain strictly technical hardware flags (no phone numbers, SMS, or recordings), are never sent automatically, and are copied locally only when you tap Copy."
            }
            textSize = 12.5f
            setLineSpacing(2f * d, 1.05f)
            setTextColor(colors.onSurfaceMuted)
        }

        card.addView(rulesTitle)
        card.addView(rulesBody)
        card.addView(divider)
        card.addView(privacyTitle)
        card.addView(privacyBody)
        return card
    }

    private fun buildAccordionCard(
        ctx: Context,
        entry: LicenseEntry,
        colors: ThemeColors,
        isRussian: Boolean,
        d: Float
    ): View {
        val wrapper = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = (8 * d).toInt() }
        }

        val header = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = (48 * d).toInt()
            setPadding((12 * d).toInt(), (9 * d).toInt(), (10 * d).toInt(), (9 * d).toInt())
            background = roundedBox(colors.surfaceHigh, colors.outline, 12f * d, d)
            val ta = ctx.obtainStyledAttributes(intArrayOf(android.R.attr.selectableItemBackground))
            foreground = ta.getDrawable(0)
            ta.recycle()
            isClickable = true
            isFocusable = true
        }
        MotionTokens.attachPressSquash(header, 0.985f)

        val titleCol = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = (8 * d).toInt()
            }
        }
        val titleTv = TextView(ctx).apply {
            text = entry.name
            textSize = 14f
            setTypeface(null, Typeface.BOLD)
            setTextColor(colors.onSurface)
        }
        val badgeTv = TextView(ctx).apply {
            text = entry.license
            textSize = 11.5f
            setTextColor(colors.primary)
        }
        titleCol.addView(titleTv)
        titleCol.addView(badgeTv)

        val chevron = ImageView(ctx).apply {
            val sz = (20 * d).toInt()
            layoutParams = LinearLayout.LayoutParams(sz, sz)
            setImageDrawable(ChevronDrawable(colors.onSurfaceMuted, d))
        }
        header.addView(titleCol)
        header.addView(chevron)

        val body = TextView(ctx).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = (4 * d).toInt()
            }
            setPadding((12 * d).toInt(), (8 * d).toInt(), (12 * d).toInt(), (8 * d).toInt())
            background = roundedBox(colors.surfaceHigh, colors.outline, 10f * d, d)
            text = if (isRussian) entry.summaryRu else entry.summaryEn
            textSize = 12.5f
            setLineSpacing(2f * d, 1.05f)
            setTextColor(colors.onSurfaceMuted)
            visibility = View.GONE
        }

        header.setOnClickListener {
            val expanding = body.visibility != View.VISIBLE
            MotionTokens.animateChevron(chevron, expanding)
            val reduced = MotionTokens.isReducedMotion(ctx)
            if (reduced) {
                body.visibility = if (expanding) View.VISIBLE else View.GONE
                body.alpha = if (expanding) 1f else 0f
            } else {
                body.animate().cancel()
                if (expanding) {
                    body.alpha = 0f
                    body.visibility = View.VISIBLE
                    body.animate()
                        .alpha(1f)
                        .setDuration(MotionTokens.DUR_BASE)
                        .setInterpolator(MotionTokens.EASE_OUT)
                        .start()
                } else {
                    body.animate()
                        .alpha(0f)
                        .setDuration(MotionTokens.DUR_FAST)
                        .setInterpolator(MotionTokens.EASE_IN)
                        .withEndAction { body.visibility = View.GONE }
                        .start()
                }
            }
        }

        wrapper.addView(header)
        wrapper.addView(body)
        return wrapper
    }

    private fun roundedBox(fillColor: Int, strokeColor: Int, radiusPx: Float, d: Float): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = radiusPx
            setColor(fillColor)
            setStroke(d.toInt().coerceAtLeast(1), strokeColor)
        }

    private class ChevronDrawable(color: Int, d: Float) : Drawable() {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            this.color = color
            style = Paint.Style.STROKE
            strokeWidth = 1.8f * d
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }
        private val path = Path()

        override fun draw(canvas: Canvas) {
            val b = bounds
            val w = b.width().toFloat()
            val h = b.height().toFloat()
            path.reset()
            path.moveTo(b.left + w * 0.25f, b.top + h * 0.38f)
            path.lineTo(b.left + w * 0.50f, b.top + h * 0.64f)
            path.lineTo(b.left + w * 0.75f, b.top + h * 0.38f)
            canvas.drawPath(path, paint)
        }

        override fun setAlpha(alpha: Int) {
            paint.alpha = alpha
        }

        override fun setColorFilter(colorFilter: ColorFilter?) {
            paint.colorFilter = colorFilter
        }

        @Deprecated("Deprecated in Java")
        override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
    }
}
