package ru.gsmbridge.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ServerStabilityAndShellTest {

    @Test
    fun detectOemKiller_handlesAllSixRomFamilies() {
        val miui = ServerStabilityHelper.detectOemKiller("MIUI/HyperOS")
        assertNotNull(miui)
        assertEquals(listOf("com.miui.powerkeeper"), miui!!.packages)
        assertEquals("MIUI PowerKeeper", miui.displayName)

        val emui = ServerStabilityHelper.detectOemKiller("EMUI/MagicOS")
        assertNotNull(emui)
        assertEquals(listOf("com.huawei.powergenie"), emui!!.packages)
        assertEquals("Huawei PowerGenie", emui.displayName)

        val colorOs = ServerStabilityHelper.detectOemKiller("ColorOS/OxygenOS")
        assertNotNull(colorOs)
        assertEquals(listOf("com.coloros.athena", "com.oplus.battery"), colorOs!!.packages)
        assertEquals("ColorOS/OPlus Battery Killer", colorOs.displayName)

        val vivo = ServerStabilityHelper.detectOemKiller("OriginOS/Funtouch")
        assertNotNull(vivo)
        assertEquals(listOf("com.vivo.abe"), vivo!!.packages)
        assertEquals("Vivo ABE", vivo.displayName)

        val oneUi = ServerStabilityHelper.detectOemKiller("OneUI")
        assertNotNull(oneUi)
        assertTrue(oneUi!!.packages.isEmpty())
        assertEquals("Samsung Adaptive Battery", oneUi.displayName)
        assertTrue(oneUi.settingsCommandsDisable.contains("settings put global adaptive_battery_management_enabled 0"))
        assertTrue(oneUi.settingsCommandsDisable.contains("settings put global app_standby_enabled 0"))
        assertTrue(oneUi.settingsCommandsEnable.contains("settings put global adaptive_battery_management_enabled 1"))
        assertTrue(oneUi.settingsCommandsEnable.contains("settings put global app_standby_enabled 1"))

        assertNull(ServerStabilityHelper.detectOemKiller("AOSP"))
        assertNull(ServerStabilityHelper.detectOemKiller("UnknownROM"))
    }

    @Test
    fun buildUniversalWhitelistScript_includesDozeAppOpsStandbyPhantomAndOomAdj() {
        val script = ServerStabilityHelper.buildUniversalWhitelistScript()
        assertTrue(script.contains("id -u"))
        assertTrue(script.contains("dumpsys deviceidle whitelist +ru.gsmbridge.app"))
        assertTrue(script.contains("dumpsys deviceidle whitelist +com.tailscale.ipn"))
        assertTrue(script.contains("cmd appops set ru.gsmbridge.app RUN_IN_BACKGROUND allow"))
        assertTrue(script.contains("cmd appops set com.tailscale.ipn RUN_ANY_IN_BACKGROUND allow"))
        assertTrue(script.contains("am set-standby-bucket ru.gsmbridge.app active"))
        assertTrue(script.contains("am set-standby-bucket com.tailscale.ipn active"))
        assertTrue(script.contains("device_config put activity_manager max_phantom_processes 2147483647"))
        assertTrue(script.contains("echo -500 > /proc/\$p/oom_score_adj"))
        assertTrue(script.contains("pidof com.tailscale.ipn"))
        assertTrue(script.endsWith("echo OK"))
    }

    @Test
    fun buildOemKillerToggleScript_generatesDisableAndEnableCommands() {
        val miui = ServerStabilityHelper.detectOemKiller("MIUI/HyperOS")!!
        val disableMiui = ServerStabilityHelper.buildOemKillerToggleScript(miui, disable = true)
        assertTrue(disableMiui.contains("id -u"))
        assertTrue(disableMiui.contains("FAIL=0"))
        assertTrue(disableMiui.contains("if pm path 'com.miui.powerkeeper' >/dev/null 2>&1; then pm disable-user --user 0 'com.miui.powerkeeper' 2>/dev/null || FAIL=1; fi"))
        assertTrue(disableMiui.endsWith("""[ "${'$'}FAIL" = "0" ] && echo OK"""))

        val enableMiui = ServerStabilityHelper.buildOemKillerToggleScript(miui, disable = false)
        assertTrue(enableMiui.contains("if pm path 'com.miui.powerkeeper' >/dev/null 2>&1; then pm enable 'com.miui.powerkeeper' 2>/dev/null || FAIL=1; fi"))
        assertTrue(enableMiui.endsWith("""[ "${'$'}FAIL" = "0" ] && echo OK"""))

        val oneUi = ServerStabilityHelper.detectOemKiller("OneUI")!!
        val disableOneUi = ServerStabilityHelper.buildOemKillerToggleScript(oneUi, disable = true)
        assertTrue(disableOneUi.contains("settings put global adaptive_battery_management_enabled 0 2>/dev/null || FAIL=1"))
        assertTrue(disableOneUi.contains("settings put global app_standby_enabled 0 2>/dev/null || FAIL=1"))
        assertFalse(disableOneUi.contains("pm disable-user"))
        assertTrue(disableOneUi.endsWith("""[ "${'$'}FAIL" = "0" ] && echo OK"""))

        val enableOneUi = ServerStabilityHelper.buildOemKillerToggleScript(oneUi, disable = false)
        assertTrue(enableOneUi.contains("settings put global adaptive_battery_management_enabled 1 2>/dev/null || FAIL=1"))
        assertTrue(enableOneUi.contains("settings put global app_standby_enabled 1 2>/dev/null || FAIL=1"))
        assertTrue(enableOneUi.endsWith("""[ "${'$'}FAIL" = "0" ] && echo OK"""))
    }

    @Test
    fun buildTailscaleReconnectScript_buildsSoftAndHardVariants() {
        val expectedCgnatCheck =
            "ip -4 -o addr show 2>/dev/null | grep -qE ' (tun|tailscale)[0-9]* .* inet 100\\.(6[4-9]|[7-9][0-9]|1[01][0-9]|12[0-7])\\.'"

        val soft = ServerStabilityHelper.buildTailscaleReconnectScript(hardRestart = false)
        assertFalse(soft.contains("force-stop"))
        assertTrue(soft.contains("--include-stopped-packages"))
        assertTrue(soft.contains("com.tailscale.ipn/.IPNReceiver"))
        assertTrue(soft.contains("com.tailscale.ipn.CONNECT_VPN"))
        assertTrue(soft.contains("monkey -p com.tailscale.ipn"))
        assertTrue(soft.contains(expectedCgnatCheck))
        assertFalse(soft.contains("grep -q ' 100\\.'"))
        assertFalse(soft.contains("then;"))
        assertFalse(soft.contains("do;"))

        val hard = ServerStabilityHelper.buildTailscaleReconnectScript(hardRestart = true)
        assertTrue(hard.contains("--include-stopped-packages"))
        assertTrue(hard.contains("am force-stop com.tailscale.ipn"))
        assertTrue(hard.indexOf("force-stop") < hard.indexOf(".CONNECT_VPN"))
        assertTrue(hard.contains("monkey -p com.tailscale.ipn"))
        assertTrue(hard.contains(expectedCgnatCheck))
        assertFalse(hard.contains("grep -q ' 100\\.'"))
        assertFalse(hard.contains("then;"))
        assertFalse(hard.contains("do;"))

        val restartSvc = ServerStabilityHelper.buildRestartServerServiceScript()
        assertTrue(restartSvc.contains("id -u"))
        assertFalse("Restart must not use am force-stop (cancels watchdog alarms)", restartSvc.contains("am force-stop"))
        assertTrue(restartSvc.contains("kill -9"))
        assertTrue(restartSvc.contains("pidof ru.gsmbridge.app"))
        assertTrue(restartSvc.contains("am start-foreground-service --user 0 -n ru.gsmbridge.app/.BridgeService"))
        assertTrue(restartSvc.indexOf("kill -9") < restartSvc.indexOf("start-foreground-service"))
        assertFalse(restartSvc.contains("then;"))
        assertFalse(restartSvc.contains("do;"))
    }

    @Test
    fun alwaysOnVpnAndMagiskBootHook_scriptsAreSafeAndValid() {
        val vpnOn = ServerStabilityHelper.buildAlwaysOnVpnScript()
        assertTrue(vpnOn.contains("pm path com.tailscale.ipn"))
        assertTrue(vpnOn.contains("always_on_vpn_app com.tailscale.ipn"))
        assertTrue(vpnOn.contains("always_on_vpn_lockdown 0"))
        assertFalse(vpnOn.contains("always_on_vpn_lockdown 1"))
        assertFalse(vpnOn.contains("then;"))

        val serviceSh = ServerStabilityHelper.buildMagiskServiceShContent()
        assertTrue(serviceSh.startsWith("#!/system/bin/sh"))
        assertTrue(serviceSh.contains("""mkdir "/dev/.tone-boot-${'$'}BOOT_ID.lock" 2>/dev/null || exit 0"""))
        assertTrue(serviceSh.contains("""LOG="/data/adb/tone-boot.log""""))
        assertTrue(serviceSh.contains("""[ -L "${'$'}LOG" ] && rm -f "${'$'}LOG""""))
        assertTrue(serviceSh.contains("pm path ru.gsmbridge.app"))
        assertFalse(serviceSh.contains("/data/local/tmp/tone-boot"))
        assertTrue(serviceSh.contains("ip -4 -o addr show 2>/dev/null | grep -qE ' (tun|tailscale)[0-9]* .* inet 100\\.(6[4-9]|[7-9][0-9]|1[01][0-9]|12[0-7])\\.'"))
        assertFalse(serviceSh.contains("grep -q ' 100\\.'"))
        assertFalse(serviceSh.contains("\r"))

        val hook = ServerStabilityHelper.buildInstallMagiskServiceHookScript()
        assertTrue(hook.contains("/data/adb/service.d/tone_autostart.sh"))
        assertTrue(hook.contains("rm -f '/data/adb/service.d/tone_autostart.sh'"))
        assertTrue(hook.contains("/data/adb/modules/gsmbridge_privapp/service.sh"))
        assertTrue(hook.contains("chmod 755"))
        assertTrue(hook.contains("/data/adb/tone-boot.log"))
        assertTrue(hook.contains("&quot;type&quot;:&quot;p2p&quot;"))
        assertTrue(hook.contains("&quot;enabled&quot;:true"))
        assertTrue(hook.contains("am start-foreground-service --user 0 -n ru.gsmbridge.app/.BridgeService"))
        assertTrue(hook.contains("always_on_vpn_lockdown 0"))
        assertTrue(hook.contains(serviceSh))
        assertTrue(hook.lines().any { it == "#!/system/bin/sh" })
        assertTrue(hook.lines().any { it == "TONE_BOOT_EOF" })
        assertFalse(hook.contains("then;"))
        assertFalse(hook.contains("do;"))
    }

    @Test
    fun tailscaleWatchdog_followsGraceBackoffAndResetStateMachine() {
        val wd = TailscaleWatchdog(
            softGraceMs = 20_000L,
            hardGraceMs = 25_000L,
            baseBackoffMs = 60_000L,
            maxBackoffMs = 10 * 60_000L
        )

        // No internet -> always NONE
        assertEquals(TailscaleWatchdog.Action.NONE, wd.evaluate(1_000L, hasInternet = false, hasTailscaleIp = false))
        assertEquals(TailscaleWatchdog.Action.NONE, wd.evaluate(100_000L, hasInternet = false, hasTailscaleIp = false))

        // First sample with internet but no Tailscale IP starts the grace clock
        assertEquals(TailscaleWatchdog.Action.NONE, wd.evaluate(1_000L, hasInternet = true, hasTailscaleIp = false))
        assertEquals(TailscaleWatchdog.Action.NONE, wd.evaluate(20_999L, hasInternet = true, hasTailscaleIp = false))
        // After 20s -> soft reconnect
        assertEquals(TailscaleWatchdog.Action.SOFT_RECONNECT, wd.evaluate(21_000L, hasInternet = true, hasTailscaleIp = false))

        // Wait 25s for hard restart
        assertEquals(TailscaleWatchdog.Action.NONE, wd.evaluate(45_999L, hasInternet = true, hasTailscaleIp = false))
        assertEquals(TailscaleWatchdog.Action.HARD_RESTART, wd.evaluate(46_000L, hasInternet = true, hasTailscaleIp = false))

        // Backoff #1 = 60s -> blocked until 106_000
        assertEquals(TailscaleWatchdog.Action.NONE, wd.evaluate(105_999L, hasInternet = true, hasTailscaleIp = false))
        assertEquals(TailscaleWatchdog.Action.SOFT_RECONNECT, wd.evaluate(106_000L, hasInternet = true, hasTailscaleIp = false))
        assertEquals(TailscaleWatchdog.Action.HARD_RESTART, wd.evaluate(131_000L, hasInternet = true, hasTailscaleIp = false))

        // Backoff #2 = 120s -> blocked until 251_000
        assertEquals(TailscaleWatchdog.Action.NONE, wd.evaluate(250_999L, hasInternet = true, hasTailscaleIp = false))
        assertEquals(TailscaleWatchdog.Action.SOFT_RECONNECT, wd.evaluate(251_000L, hasInternet = true, hasTailscaleIp = false))
        assertEquals(TailscaleWatchdog.Action.HARD_RESTART, wd.evaluate(276_000L, hasInternet = true, hasTailscaleIp = false))

        // Backoff #3 = 240s -> blocked until 516_000
        assertEquals(TailscaleWatchdog.Action.NONE, wd.evaluate(515_999L, hasInternet = true, hasTailscaleIp = false))
        assertEquals(TailscaleWatchdog.Action.SOFT_RECONNECT, wd.evaluate(516_000L, hasInternet = true, hasTailscaleIp = false))
        assertEquals(TailscaleWatchdog.Action.HARD_RESTART, wd.evaluate(541_000L, hasInternet = true, hasTailscaleIp = false))

        // Backoff #4 = 480s -> blocked until 1_021_000
        assertEquals(TailscaleWatchdog.Action.NONE, wd.evaluate(1_020_999L, hasInternet = true, hasTailscaleIp = false))
        assertEquals(TailscaleWatchdog.Action.SOFT_RECONNECT, wd.evaluate(1_021_000L, hasInternet = true, hasTailscaleIp = false))
        assertEquals(TailscaleWatchdog.Action.HARD_RESTART, wd.evaluate(1_046_000L, hasInternet = true, hasTailscaleIp = false))

        // Backoff #5 capped at 600s -> blocked until 1_646_000
        assertEquals(TailscaleWatchdog.Action.NONE, wd.evaluate(1_645_999L, hasInternet = true, hasTailscaleIp = false))
        assertEquals(TailscaleWatchdog.Action.SOFT_RECONNECT, wd.evaluate(1_646_000L, hasInternet = true, hasTailscaleIp = false))

        // Recovery resets everything
        assertEquals(TailscaleWatchdog.Action.NONE, wd.evaluate(1_650_000L, hasInternet = true, hasTailscaleIp = true))
        assertEquals(TailscaleWatchdog.Action.NONE, wd.evaluate(1_651_000L, hasInternet = true, hasTailscaleIp = false))
        assertEquals(TailscaleWatchdog.Action.NONE, wd.evaluate(1_670_999L, hasInternet = true, hasTailscaleIp = false))
        assertEquals(TailscaleWatchdog.Action.SOFT_RECONNECT, wd.evaluate(1_671_000L, hasInternet = true, hasTailscaleIp = false))

        // Internet drop resets everything too
        assertEquals(TailscaleWatchdog.Action.NONE, wd.evaluate(1_672_000L, hasInternet = false, hasTailscaleIp = false))
        assertEquals(TailscaleWatchdog.Action.NONE, wd.evaluate(1_673_000L, hasInternet = true, hasTailscaleIp = false))
        assertEquals(TailscaleWatchdog.Action.NONE, wd.evaluate(1_692_999L, hasInternet = true, hasTailscaleIp = false))
        assertEquals(TailscaleWatchdog.Action.SOFT_RECONNECT, wd.evaluate(1_693_000L, hasInternet = true, hasTailscaleIp = false))

        // Backward clock jump does not stall watchdog permanently
        assertEquals(TailscaleWatchdog.Action.NONE, wd.evaluate(500_000L, hasInternet = true, hasTailscaleIp = false))
        assertEquals(TailscaleWatchdog.Action.SOFT_RECONNECT, wd.evaluate(520_000L, hasInternet = true, hasTailscaleIp = false))
    }

    @Test
    fun serverShellRunner_clampsTimeoutAndBuildsExpectedArgv() {
        val runner = ServerShellRunner(defaultTimeoutSec = 30, maxTimeoutSec = 120)
        assertEquals(30, runner.clampTimeoutSec(0))
        assertEquals(30, runner.clampTimeoutSec(-5))
        assertEquals(1, runner.clampTimeoutSec(1))
        assertEquals(45, runner.clampTimeoutSec(45))
        assertEquals(120, runner.clampTimeoutSec(999))

        assertEquals(listOf("/system/bin/sh", "-c", "echo __TONE_PID__\$\$; id"), runner.buildCommandArgv("id", useRoot = false))
        assertEquals(listOf("su", "-c", "echo __TONE_PID__\$\$; id"), runner.buildCommandArgv("id", useRoot = true))
    }

    @Test
    fun resolveSyncedUiMode_syncsFailoverWithoutClobberingUnsavedEdits() {
        assertEquals("mqtt", MainActivity.resolveSyncedUiMode("p2p", "p2p", "mqtt"))
        assertNull(MainActivity.resolveSyncedUiMode("vps", "p2p", "mqtt"))
        assertNull(MainActivity.resolveSyncedUiMode("p2p", "p2p", "p2p"))
        assertNull(MainActivity.resolveSyncedUiMode("p2p", "p2p", ""))
    }
}
