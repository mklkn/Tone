package ru.gsmbridge.app

import ru.gsmbridge.shared.SharedHelpers

data class OemKillerInfo(
    val romFamily: String,
    val packages: List<String>,
    val settingsCommandsEnable: List<String> = emptyList(),
    val settingsCommandsDisable: List<String> = emptyList(),
    val displayName: String
)

object ServerStabilityHelper {
    private val safePackageRegex = Regex("^[A-Za-z0-9._]+$")
    private const val TAILSCALE_IP_CHECK_CMD =
        "ip -4 -o addr show 2>/dev/null | grep -qE ' (tun|tailscale)[0-9]* .* inet 100\\.(6[4-9]|[7-9][0-9]|1[01][0-9]|12[0-7])\\.'"

    private fun requireSafePackage(pkg: String): String {
        require(safePackageRegex.matches(pkg)) { "Invalid package name: $pkg" }
        return pkg
    }

    fun detectOemKiller(romFamily: String = SharedHelpers.detectRomFamily()): OemKillerInfo? = when (romFamily) {
        "MIUI/HyperOS" -> OemKillerInfo(
            romFamily = romFamily,
            packages = listOf("com.miui.powerkeeper"),
            settingsCommandsEnable = emptyList(),
            settingsCommandsDisable = emptyList(),
            displayName = "MIUI PowerKeeper"
        )
        "EMUI/MagicOS" -> OemKillerInfo(
            romFamily = romFamily,
            packages = listOf("com.huawei.powergenie"),
            settingsCommandsEnable = emptyList(),
            settingsCommandsDisable = emptyList(),
            displayName = "Huawei PowerGenie"
        )
        "ColorOS/OxygenOS" -> OemKillerInfo(
            romFamily = romFamily,
            packages = listOf("com.coloros.athena", "com.oplus.battery"),
            settingsCommandsEnable = emptyList(),
            settingsCommandsDisable = emptyList(),
            displayName = "ColorOS/OPlus Battery Killer"
        )
        "OriginOS/Funtouch" -> OemKillerInfo(
            romFamily = romFamily,
            packages = listOf("com.vivo.abe"),
            settingsCommandsEnable = emptyList(),
            settingsCommandsDisable = emptyList(),
            displayName = "Vivo ABE"
        )
        "OneUI" -> OemKillerInfo(
            romFamily = romFamily,
            packages = emptyList(),
            settingsCommandsEnable = listOf(
                "settings put global adaptive_battery_management_enabled 1",
                "settings put global app_standby_enabled 1"
            ),
            settingsCommandsDisable = listOf(
                "settings put global adaptive_battery_management_enabled 0",
                "settings put global app_standby_enabled 0"
            ),
            displayName = "Samsung Adaptive Battery"
        )
        else -> null
    }

    internal fun buildUniversalWhitelistScript(
        serverPkg: String = "ru.gsmbridge.app",
        tailscalePkg: String = "com.tailscale.ipn"
    ): String {
        val safeServer = requireSafePackage(serverPkg)
        val safeTailscale = requireSafePackage(tailscalePkg)
        val steps = mutableListOf(
            """[ "$(id -u)" = "0" ] || { echo "NO_ROOT"; exit 1; }"""
        )
        for (pkg in listOf(safeServer, safeTailscale).distinct()) {
            steps.add("dumpsys deviceidle whitelist +$pkg 2>/dev/null || true")
            steps.add("cmd appops set $pkg RUN_IN_BACKGROUND allow 2>/dev/null || true")
            steps.add("cmd appops set $pkg RUN_ANY_IN_BACKGROUND allow 2>/dev/null || true")
            steps.add("am set-standby-bucket $pkg active 2>/dev/null || true")
        }
        steps.add("device_config put activity_manager max_phantom_processes 2147483647 2>/dev/null || true")
        steps.add("for p in \$(pidof $safeTailscale 2>/dev/null); do echo -500 > /proc/\$p/oom_score_adj 2>/dev/null || true; done")
        steps.add("echo OK")
        return steps.joinToString("; ")
    }

    internal fun buildOemKillerToggleScript(info: OemKillerInfo, disable: Boolean): String {
        val steps = mutableListOf(
            """[ "$(id -u)" = "0" ] || { echo "NO_ROOT"; exit 1; }""",
            "FAIL=0"
        )
        for (pkg in info.packages) {
            val safePkg = requireSafePackage(pkg)
            if (disable) {
                steps.add("if pm path '$safePkg' >/dev/null 2>&1; then pm disable-user --user 0 '$safePkg' 2>/dev/null || FAIL=1; fi")
            } else {
                steps.add("if pm path '$safePkg' >/dev/null 2>&1; then pm enable '$safePkg' 2>/dev/null || FAIL=1; fi")
            }
        }
        val settingsCmds = if (disable) info.settingsCommandsDisable else info.settingsCommandsEnable
        for (cmd in settingsCmds) {
            steps.add("$cmd 2>/dev/null || FAIL=1")
        }
        steps.add("""[ "${'$'}FAIL" = "0" ] && echo OK""")
        return steps.joinToString("; ")
    }

    fun applyUniversalWhitelist(
        serverPkg: String = "ru.gsmbridge.app",
        tailscalePkg: String = "com.tailscale.ipn"
    ): Pair<Boolean, String> {
        val script = buildUniversalWhitelistScript(serverPkg, tailscalePkg)
        val (code, out) = RootHelper.exec(script, 15)
        return if (code == 0 && out.contains("OK")) {
            true to "applied"
        } else {
            false to out.ifBlank { "root command failed (code=$code)" }
        }
    }

    fun setOemKillerDisabled(
        disable: Boolean,
        romFamily: String = SharedHelpers.detectRomFamily()
    ): Pair<Boolean, String> {
        val info = detectOemKiller(romFamily) ?: return false to "not applicable on $romFamily"
        val script = buildOemKillerToggleScript(info, disable)
        val (code, out) = RootHelper.exec(script, 15)
        val action = if (disable) "disabled" else "enabled"
        return if (code == 0 && out.lineSequence().any { it.trim() == "OK" }) {
            true to "${info.displayName} $action"
        } else {
            false to out.ifBlank { "root command failed (code=$code)" }
        }
    }

    internal fun buildTailscaleReconnectScript(hardRestart: Boolean): String = if (hardRestart) {
        """
        [ "$(id -u)" = "0" ] || { echo "NO_ROOT"; exit 1; }
        am broadcast --include-stopped-packages -n com.tailscale.ipn/.IPNReceiver -a com.tailscale.ipn.DISCONNECT_VPN >/dev/null 2>&1 || true
        sleep 1
        am force-stop com.tailscale.ipn 2>/dev/null || true
        sleep 1
        am broadcast --include-stopped-packages -n com.tailscale.ipn/.IPNReceiver -a com.tailscale.ipn.CONNECT_VPN >/dev/null 2>&1 || true
        sleep 2
        if ! pidof com.tailscale.ipn >/dev/null 2>&1 || ! $TAILSCALE_IP_CHECK_CMD; then
            monkey -p com.tailscale.ipn -c android.intent.category.LAUNCHER 1 >/dev/null 2>&1 || true
            sleep 3
            am broadcast --include-stopped-packages -n com.tailscale.ipn/.IPNReceiver -a com.tailscale.ipn.CONNECT_VPN >/dev/null 2>&1 || true
        fi
        echo "OK"
        """.trimIndent()
    } else {
        """
        [ "$(id -u)" = "0" ] || { echo "NO_ROOT"; exit 1; }
        am broadcast --include-stopped-packages -n com.tailscale.ipn/.IPNReceiver -a com.tailscale.ipn.CONNECT_VPN >/dev/null 2>&1 || true
        sleep 2
        if ! pidof com.tailscale.ipn >/dev/null 2>&1 || ! $TAILSCALE_IP_CHECK_CMD; then
            monkey -p com.tailscale.ipn -c android.intent.category.LAUNCHER 1 >/dev/null 2>&1 || true
            sleep 3
            am broadcast --include-stopped-packages -n com.tailscale.ipn/.IPNReceiver -a com.tailscale.ipn.CONNECT_VPN >/dev/null 2>&1 || true
        fi
        echo "OK"
        """.trimIndent()
    }

    internal fun buildRestartServerServiceScript(
        serverPkg: String = "ru.gsmbridge.app"
    ): String {
        val safePkg = requireSafePackage(serverPkg)
        return listOf(
            """[ "$(id -u)" = "0" ] || { echo "NO_ROOT"; exit 1; }""",
            // Use kill -9 $(pidof ...) instead of am force-stop so Android never puts the app in STOPPED state
            // and ServiceWatchdogReceiver AlarmManager timers stay intact even if OEM blocks immediate restart.
            """nohup sh -c 'sleep 1; P=$(pidof $safePkg 2>/dev/null); [ -n "${'$'}P" ] && kill -9 ${'$'}P 2>/dev/null || true; sleep 1; am start-foreground-service --user 0 -n $safePkg/.BridgeService >/dev/null 2>&1 || am startservice --user 0 -n $safePkg/.BridgeService >/dev/null 2>&1 || true; sleep 3; pidof $safePkg >/dev/null 2>&1 || am start-foreground-service --user 0 -n $safePkg/.BridgeService >/dev/null 2>&1 || true' </dev/null >/dev/null 2>&1 &""",
            """echo "OK""""
        ).joinToString("\n")
    }

    internal fun buildAlwaysOnVpnScript(
        tailscalePkg: String = "com.tailscale.ipn"
    ): String {
        val safePkg = requireSafePackage(tailscalePkg)
        return """
            [ "$(id -u)" = "0" ] || { echo "NO_ROOT"; exit 1; }
            pm path $safePkg >/dev/null 2>&1 || { echo "NOT_INSTALLED"; exit 1; }
            settings put secure always_on_vpn_app $safePkg 2>/dev/null || true
            settings put secure always_on_vpn_lockdown 0 2>/dev/null || true
            echo "OK"
            """.trimIndent()
    }

    internal fun buildMagiskServiceShContent(): String {
        val stream = requireNotNull(
            ServerStabilityHelper::class.java.classLoader?.getResourceAsStream("tone_service.sh")
        ) { "Missing bundled tone_service.sh resource" }
        return stream.bufferedReader(Charsets.UTF_8).use { it.readText() }
            .replace("\r\n", "\n")
            .trimEnd()
    }

    internal fun buildInstallMagiskServiceHookScript(
        moduleDir: String = "/data/adb/modules/gsmbridge_privapp",
        serviceDDir: String = "/data/adb/service.d"
    ): String {
        val body = buildMagiskServiceShContent()
        return listOf(
            """[ "$(id -u)" = "0" ] || { echo "NO_ROOT"; exit 1; }""",
            """INSTALLED=0""",
            """if [ -d '$moduleDir' ]; then""",
            """    cat <<'TONE_BOOT_EOF' > '$moduleDir/service.sh'""",
            body,
            "TONE_BOOT_EOF",
            """    chmod 755 '$moduleDir/service.sh'""",
            """    rm -f '$serviceDDir/tone_autostart.sh' 2>/dev/null || true""",
            """    INSTALLED=1""",
            """fi""",
            """if [ ! -d '$moduleDir' ] && [ -d /data/adb ]; then""",
            """    mkdir -p '$serviceDDir' 2>/dev/null || true""",
            """    if [ -d '$serviceDDir' ]; then""",
            """        cat <<'TONE_BOOT_EOF' > '$serviceDDir/tone_autostart.sh'""",
            body,
            "TONE_BOOT_EOF",
            """        chmod 755 '$serviceDDir/tone_autostart.sh'""",
            """        INSTALLED=1""",
            """    fi""",
            """fi""",
            """if [ "${'$'}INSTALLED" = "1" ]; then echo "OK"; else echo "NO_MODULE_DIR"; fi"""
        ).joinToString("\n")
    }

    fun enableTailscaleAlwaysOnVpn(
        tailscalePkg: String = "com.tailscale.ipn"
    ): Pair<Boolean, String> {
        val (code, out) = RootHelper.exec(buildAlwaysOnVpnScript(tailscalePkg), 10)
        return if (code == 0 && out.contains("OK")) {
            true to "always_on_vpn enabled"
        } else {
            false to out.ifBlank { "root command failed (code=$code)" }
        }
    }

    fun installMagiskServiceHook(): Pair<Boolean, String> {
        val (code, out) = RootHelper.exec(buildInstallMagiskServiceHookScript(), 10)
        return when {
            code == 0 && out.contains("OK") -> true to "service.sh installed"
            code == 0 && out.contains("NO_MODULE_DIR") -> true to "module dir absent (skipped)"
            else -> false to out.ifBlank { "root command failed (code=$code)" }
        }
    }

    fun triggerTailscaleReconnect(hardRestart: Boolean): Pair<Boolean, String> {
        val script = buildTailscaleReconnectScript(hardRestart)
        val (code, out) = RootHelper.exec(script, 20)
        val label = if (hardRestart) "hard restart" else "soft reconnect"
        return if (code == 0 && out.contains("OK")) {
            true to "tailscale $label triggered"
        } else {
            false to out.ifBlank { "root command failed (code=$code)" }
        }
    }
}

class TailscaleWatchdog(
    private val softGraceMs: Long = 20_000L,
    private val hardGraceMs: Long = 25_000L,
    private val baseBackoffMs: Long = 60_000L,
    private val maxBackoffMs: Long = 10 * 60_000L
) {
    enum class Action { NONE, SOFT_RECONNECT, HARD_RESTART }

    private var downSinceMs: Long = 0L
    private var softSentAtMs: Long = 0L
    private var hardAttempts: Int = 0
    private var nextRetryAtMs: Long = 0L

    fun reset() {
        downSinceMs = 0L
        softSentAtMs = 0L
        hardAttempts = 0
        nextRetryAtMs = 0L
    }

    fun evaluate(nowMs: Long, hasInternet: Boolean, hasTailscaleIp: Boolean): Action {
        if (!hasInternet || hasTailscaleIp) {
            reset()
            return Action.NONE
        }
        if (downSinceMs == 0L || nowMs < downSinceMs) {
            downSinceMs = nowMs
            if (softSentAtMs > nowMs) softSentAtMs = 0L
            if (nextRetryAtMs > nowMs + maxBackoffMs) nextRetryAtMs = 0L
            return Action.NONE
        }
        if (softSentAtMs > 0L && nowMs < softSentAtMs) {
            softSentAtMs = nowMs
        }
        if (nextRetryAtMs > 0L && nowMs < nextRetryAtMs) {
            return Action.NONE
        }
        return if (softSentAtMs == 0L) {
            if (nowMs - downSinceMs >= softGraceMs) {
                softSentAtMs = nowMs
                Action.SOFT_RECONNECT
            } else {
                Action.NONE
            }
        } else {
            if (nowMs - softSentAtMs >= hardGraceMs) {
                hardAttempts++
                val backoff = minOf(maxBackoffMs, baseBackoffMs * (1L shl (hardAttempts - 1).coerceAtMost(4)))
                nextRetryAtMs = nowMs + backoff
                softSentAtMs = 0L
                downSinceMs = nowMs
                Action.HARD_RESTART
            } else {
                Action.NONE
            }
        }
    }
}
