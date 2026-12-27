package ru.gsmbridge.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BridgeLogicTest {

    @Test
    fun isTailscaleOrLoopback_acceptsOnlyTailscaleAndLoopback() {
        assertTrue(P2pWsServer.isTailscaleOrLoopback("100.64.0.1"))
        assertTrue(P2pWsServer.isTailscaleOrLoopback("100.127.255.254"))
        assertTrue(P2pWsServer.isTailscaleOrLoopback("::ffff:100.90.12.3"))
        assertTrue(P2pWsServer.isTailscaleOrLoopback("fd7a:115c:a1e0::1"))
        assertTrue(P2pWsServer.isTailscaleOrLoopback("127.0.0.1"))
        assertTrue(P2pWsServer.isTailscaleOrLoopback("::1"))

        assertFalse(P2pWsServer.isTailscaleOrLoopback("100.63.255.255"))
        assertFalse(P2pWsServer.isTailscaleOrLoopback("100.128.0.1"))
        assertFalse(P2pWsServer.isTailscaleOrLoopback("::ffff:192.168.1.5"))
        assertFalse(P2pWsServer.isTailscaleOrLoopback("192.168.1.10"))
        assertFalse(P2pWsServer.isTailscaleOrLoopback("8.8.8.8"))
        assertFalse(P2pWsServer.isTailscaleOrLoopback(""))
    }

    @Test
    fun matchSlotIndex_handlesSubIdPrefixAndIccId() {
        val subs = listOf(
            Triple(0, 1, "8970101234567890"),
            Triple(1, 2, "8970209876543210")
        )
        assertEquals(0, DualSimManager.matchSlotIndex("1", subs))
        assertEquals(1, DualSimManager.matchSlotIndex("2", subs))
        assertEquals(1, DualSimManager.matchSlotIndex("tel:sub=2", subs))
        assertEquals(1, DualSimManager.matchSlotIndex("8970209876543210F", subs))
        assertEquals(0, DualSimManager.matchSlotIndex("unknown", subs))
        assertEquals(0, DualSimManager.matchSlotIndex("", subs))

        val quadSubs = listOf(
            Triple(0, 10, "8970100000000001"),
            Triple(1, 11, "8970100000000002"),
            Triple(2, 12, "8970100000000003"),
            Triple(3, 13, "8970100000000004")
        )
        assertEquals(2, DualSimManager.matchSlotIndex("12", quadSubs))
        assertEquals(3, DualSimManager.matchSlotIndex("tel:sub=13", quadSubs))
        assertEquals(3, DualSimManager.matchSlotIndex("8970100000000004F", quadSubs))
        // Ambiguous truncated 12-char prefix shared by all 4 SIMs must fall back rather than pick wrong match
        assertEquals(0, DualSimManager.matchSlotIndex("897010000000", quadSubs))
        val uniquePrefixSubs = listOf(
            Triple(0, 10, "8970101111110001"),
            Triple(1, 11, "8970202222220002"),
            Triple(2, 12, "8970303333330003")
        )
        assertEquals(2, DualSimManager.matchSlotIndex("897030333333", uniquePrefixSubs))

        // Single SIM physically inserted into slot 2 (index 1) should not fall back to phantom slot 0
        val slot1Only = listOf(Triple(1, 5, "8970100000000005"))
        assertEquals(1, DualSimManager.matchSlotIndex("unknown", slot1Only))
        assertEquals(1, DualSimManager.matchSlotIndex("", slot1Only))
        assertEquals(1, DualSimManager.matchSlotIndex("897010000000", quadSubs.drop(1)))
    }

    @Test
    fun certsMatch_requiresNonEmptyExactSet() {
        assertTrue(BridgeUpdateServer.certsMatch(setOf("abc"), setOf("abc")))
        assertFalse(BridgeUpdateServer.certsMatch(setOf("abc"), setOf("def")))
        assertFalse(BridgeUpdateServer.certsMatch(emptySet(), emptySet()))
    }

    @Test
    fun pickTailscaleIpv4_returnsNullWithoutTailscaleRange() {
        assertEquals(null, BridgeConfig.pickTailscaleIpv4(listOf("192.168.1.42", "10.0.0.5", "100.63.255.1")))
        assertEquals("100.90.12.3", BridgeConfig.pickTailscaleIpv4(listOf("192.168.1.42", "100.90.12.3")))
        assertEquals(null, BridgeConfig.pickTailscaleIpv4(emptyList()))
    }

    @Test
    fun platformDetection_identifiesMediaTekAndRomFamilies() {
        assertTrue(ru.gsmbridge.shared.SharedHelpers.isMediaTekHal("mt6785", "begonia"))
        assertTrue(ru.gsmbridge.shared.SharedHelpers.isMediaTekHal("qcom", "kona", "MediaTek"))
        assertFalse(ru.gsmbridge.shared.SharedHelpers.isMediaTekHal("qcom", "kona", "Qualcomm"))
        assertFalse(ru.gsmbridge.shared.SharedHelpers.isMediaTekHal("exynos9820", "beyond1"))
        assertEquals("MIUI/HyperOS", ru.gsmbridge.shared.SharedHelpers.detectRomFamily("Xiaomi", "V12", ""))
        assertEquals("EMUI/MagicOS", ru.gsmbridge.shared.SharedHelpers.detectRomFamily("HUAWEI", "", "EmotionUI_10"))
        assertEquals("OneUI", ru.gsmbridge.shared.SharedHelpers.detectRomFamily("samsung", "", ""))
        assertEquals("AOSP", ru.gsmbridge.shared.SharedHelpers.detectRomFamily("Google", "", ""))
    }

    @Test
    fun isAllowedGithubAssetUrl_allowsOnlyOfficialReleaseAssets() {
        assertTrue(BridgeUpdateServer.isAllowedGithubAssetUrl("https://github.com/mklkn/tone/releases/download/v1.0.1/tone-server-privapp-v1.0.1.zip"))
        assertTrue(BridgeUpdateServer.isAllowedGithubAssetUrl("https://github.com/mklkn/Tone/releases/download/v1.0.1/tone-server-privapp-v1.0.1.zip"))
        assertFalse(BridgeUpdateServer.isAllowedGithubAssetUrl("http://github.com/mklkn/tone/releases/download/v1.0.1/a.apk"))
        assertFalse(BridgeUpdateServer.isAllowedGithubAssetUrl("https://evil.com/mklkn/tone/releases/download/v1.0.1/a.apk"))
        assertFalse(BridgeUpdateServer.isAllowedGithubAssetUrl("https://github.com@evil.com/mklkn/tone/releases/download/v1.0.1/a.apk"))
        assertFalse(BridgeUpdateServer.isAllowedGithubAssetUrl("https://github.com/other/tone/releases/download/v1.0.1/a.apk"))
        assertFalse(BridgeUpdateServer.isAllowedGithubAssetUrl("https://github.com/mklkn/tone/releases/download/../other/a.apk"))
    }

    @Test
    fun mergeReadSmsIds_filtersDeduplicatesAndCapsNewestFirst() {
        val merged = BridgeConfig.mergeReadSmsIds(
            existing = listOf("android:2", "android:10", "live:ignored", "bad"),
            added = listOf("android:5", "android:10", "client:abc", "android:99"),
            maxSize = 3
        )
        assertEquals(listOf("android:99", "android:10", "android:5"), merged)
    }

    @Test
    fun buildChargeControlScript_ordersPreferredTargetAndRespectsSkipTargets() {
        val disableScript = RootHelper.buildChargeControlScript(enabled = false)
        assertTrue(disableScript.contains("-d"))
        assertTrue(disableScript.contains("echo '1' > '/sys/devices/platform/charger/bypass_charger'"))
        assertTrue(disableScript.contains("echo '0 1' > '/proc/mtk_battery_cmd/current_cmd'"))
        assertTrue(disableScript.indexOf("OK:acc") < disableScript.indexOf("OK:/sys/devices/platform/charger/bypass_charger"))

        val preferred = "/sys/class/power_supply/battery/input_suspend"
        val enablePreferred = RootHelper.buildChargeControlScript(
            enabled = true,
            skipTargets = setOf("acc", "/sys/devices/platform/charger/bypass_charger"),
            preferredTarget = preferred
        )
        assertTrue(enablePreferred.contains("echo '0' > '$preferred'"))
        assertFalse(enablePreferred.contains("OK:acc"))
        assertFalse(enablePreferred.contains("bypass_charger"))
        assertTrue(
            enablePreferred.indexOf("OK:$preferred") <
                enablePreferred.indexOf("OK:/sys/class/power_supply/mtk-master-charger/charging_enabled")
        )
    }

    @Test
    fun buildChargeControlScript_dischargeModeUsesInputSuspendAndSuffixKey() {
        val disableScript = RootHelper.buildChargeControlScript(
            enabled = false,
            mode = ChargeControlMode.DISCHARGE
        )
        val enPowerPathKey = "/proc/mtk_battery_cmd/en_power_path"
        val mtkKey = "/proc/mtk_battery_cmd/current_cmd#discharge"
        assertTrue(disableScript.contains("echo '0' > '$enPowerPathKey'"))
        assertTrue(disableScript.contains("OK:$enPowerPathKey"))
        assertTrue(disableScript.indexOf("OK:$enPowerPathKey") < disableScript.indexOf("OK:$mtkKey"))
        assertTrue(disableScript.contains("echo '1 1' > '/proc/mtk_battery_cmd/current_cmd'"))
        assertTrue(disableScript.contains("OK:$mtkKey"))
        assertTrue(disableScript.contains("echo '1' > '/sys/class/power_supply/battery/input_suspend'"))
        assertTrue(disableScript.contains("echo '1' > '/sys/class/power_supply/usb/input_suspend'"))
        assertTrue(disableScript.contains("echo '1' > '/sys/class/power_supply/mtk-master-charger/input_suspend'"))
        assertTrue(disableScript.contains("echo '1' > '/sys/class/power_supply/main/input_suspend'"))
        assertTrue(disableScript.contains("echo '1' > '/sys/class/power_supply/battery/batt_slate_mode'"))
        assertTrue(disableScript.contains("prioritize_batt_idle_mode=false"))
        assertTrue(disableScript.contains("OK:acc#discharge"))
        assertFalse(disableScript.contains("echo '0 1' > '/proc/mtk_battery_cmd/current_cmd'"))
        assertTrue(
            disableScript.indexOf("OK:$mtkKey") <
                disableScript.indexOf("OK:/sys/class/power_supply/battery/input_suspend")
        )

        val enablePreferred = RootHelper.buildChargeControlScript(
            enabled = true,
            skipTargets = setOf("/sys/class/power_supply/battery/input_suspend"),
            preferredTarget = mtkKey,
            mode = ChargeControlMode.DISCHARGE
        )
        assertTrue(enablePreferred.contains("echo '1' > '$enPowerPathKey'"))
        assertTrue(enablePreferred.contains("echo '0 0' > '/proc/mtk_battery_cmd/current_cmd'"))
        assertTrue(enablePreferred.contains("echo '0' > '/sys/class/power_supply/battery/batt_slate_mode'"))
        assertTrue(enablePreferred.contains("OK:$mtkKey"))
        assertFalse(enablePreferred.contains("battery/input_suspend"))
        assertFalse(enablePreferred.contains("prioritize_batt_idle_mode=false"))
        assertTrue(enablePreferred.contains("OK:acc#discharge"))
        assertTrue(
            enablePreferred.indexOf("OK:$mtkKey") <
                enablePreferred.indexOf("OK:/sys/class/power_supply/usb/input_suspend")
        )

        val skippedMtk = RootHelper.buildChargeControlScript(
            enabled = false,
            skipTargets = setOf(mtkKey),
            mode = ChargeControlMode.DISCHARGE
        )
        assertFalse(skippedMtk.contains(mtkKey))
        assertTrue(skippedMtk.contains("echo '1' > '/sys/class/power_supply/battery/input_suspend'"))

        val crossModeRestore = RootHelper.buildChargeControlScript(
            enabled = true,
            preferredTarget = mtkKey,
            mode = ChargeControlMode.IDLE
        )
        assertTrue(crossModeRestore.indexOf("OK:$mtkKey") < crossModeRestore.indexOf("OK:acc"))
    }

    @Test
    fun constantTimeEquals_rejectsEmptyAndMismatchedTokens() {
        assertTrue(P2pWsServer.constantTimeEquals("secret-token-123", "secret-token-123"))
        assertFalse(P2pWsServer.constantTimeEquals("secret-token-123", "secret-token-124"))
        assertFalse(P2pWsServer.constantTimeEquals("short", "longer-token"))
        assertFalse(P2pWsServer.constantTimeEquals("", ""))
        assertFalse(P2pWsServer.constantTimeEquals("tok", ""))
    }

    @Test
    fun resetHalMutesWith_clearsDownlinkAndUplinkMutes() {
        val sent = mutableListOf<String>()
        BridgeInCallService.resetHalMutesWith { sent.add(it) }
        assertEquals(listOf("Set_SpeechCall_DL_Mute=0", "Set_SpeechCall_UL_Mute=0"), sent)
    }

    @Test
    fun transportProfile_autoMqttBackupAndPrimaryPromotion() {
        val p2p = ru.gsmbridge.shared.TransportProfile(
            id = "p2p",
            type = "p2p",
            addr = "100.64.0.2:8765",
            e2eKey = "shared-key-256"
        )
        val withBackup = ru.gsmbridge.shared.TransportProfile.ensureAutoMqttBackup(listOf(p2p), "shared-key-256")
        assertEquals(2, withBackup.size)
        assertEquals("p2p", withBackup[0].type)
        assertEquals(0, withBackup[0].priority)
        assertEquals("mqtt", withBackup[1].type)
        assertEquals("Tone Relay", withBackup[1].displayTitle())
        assertEquals("shared-key-256", withBackup[1].e2eKey)
        assertTrue(withBackup[1].enabled)

        // Preserves custom broker and never duplicates mqtt entry
        val customMqtt = withBackup[1].copy(mqttBrokerUrl = "wss://broker.example/mqtt")
        val again = ru.gsmbridge.shared.TransportProfile.ensureAutoMqttBackup(listOf(p2p, customMqtt), "other-key")
        assertEquals(2, again.size)
        assertEquals("wss://broker.example/mqtt", again[1].mqttBrokerUrl)
        assertEquals("shared-key-256", again[1].e2eKey)

        // Promoting Tone Relay makes it priority 0 while keeping Tailscale as backup
        val promoted = ru.gsmbridge.shared.TransportProfile.promotePrimary(again, customMqtt)
        assertEquals(listOf("mqtt", "p2p"), promoted.map { it.type })
        assertEquals(listOf(0, 1), promoted.map { it.priority })
        assertTrue(promoted[0].enabled)

        // promotePrimary normalizes unsorted input so backup ordering stays deterministic
        val unsorted = listOf(
            p2p.copy(priority = 5),
            ru.gsmbridge.shared.TransportProfile(id = "cf", type = "cf", priority = 2, addr = "https://c.example", relayPhoneToken = "pt", relayClientToken = "ct", e2eKey = "k"),
            customMqtt.copy(priority = 9)
        )
        val promotedUnsorted = ru.gsmbridge.shared.TransportProfile.promotePrimary(unsorted, customMqtt)
        assertEquals(listOf("mqtt", "cf", "p2p"), promotedUnsorted.map { it.type })
        assertEquals(listOf(0, 1, 2), promotedUnsorted.map { it.priority })
    }

    @Test
    fun failoverScheduler_convergesEvenWithInvertedPriorityOrders() {
        val p2p = ru.gsmbridge.shared.TransportProfile(id = "p2p", type = "p2p", priority = 0, addr = "100.64.0.1:8765", e2eKey = "k")
        val mqtt = ru.gsmbridge.shared.TransportProfile(id = "mqtt", type = "mqtt", priority = 1, e2eKey = "k")
        val serverOrder = listOf(p2p, mqtt)
        val clientOrder = listOf(mqtt.copy(priority = 0), p2p.copy(priority = 1))
        val slotMs = 35_000L
        var met = false
        for (slot in 0 until 6) {
            val nowMs = slot * slotMs + 1_000L
            val sPick = ru.gsmbridge.shared.FailoverScheduler.pickFailoverProfile(
                serverOrder, "p2p", disconnectedSinceMs = 0L, nowMs = nowMs, gracePeriodMs = 0L, slotDurationMs = slotMs
            )
            val cPick = ru.gsmbridge.shared.FailoverScheduler.pickFailoverProfile(
                clientOrder, "mqtt", disconnectedSinceMs = 0L, nowMs = nowMs, gracePeriodMs = 0L, slotDurationMs = slotMs
            )
            if (sPick?.id == cPick?.id) met = true
        }
        assertTrue("Server and Client must converge on odd canonical cycle even with inverted priorities", met)
    }

    @Test
    fun mqttBrokerSelection_staysOnSameBrokerOnMidSessionDropAndRotatesAfterTwoOpenFails() {
        // Mid-session disconnect keeps current broker (prevents client/server broker split-brain)
        assertEquals(0 to 0, ru.gsmbridge.shared.MqttE2eClient.nextBrokerAfterDisconnect(0, 2, hadSessionOpen = true, consecutiveOpenFailures = 0))
        assertEquals(1 to 0, ru.gsmbridge.shared.MqttE2eClient.nextBrokerAfterDisconnect(1, 2, hadSessionOpen = true, consecutiveOpenFailures = 0))
        // First open failure retries same broker
        assertEquals(0 to 1, ru.gsmbridge.shared.MqttE2eClient.nextBrokerAfterDisconnect(0, 2, hadSessionOpen = false, consecutiveOpenFailures = 0))
        // Second consecutive open failure rotates to fallback broker
        assertEquals(1 to 0, ru.gsmbridge.shared.MqttE2eClient.nextBrokerAfterDisconnect(0, 2, hadSessionOpen = false, consecutiveOpenFailures = 1))
    }

    @Test
    fun normalizeBatteryCurrentWithPolarity_enforcesSignAcrossHalsAndIdle() {
        // MediaTek/Redmi inverted HAL (negative when charging, positive when discharging)
        assertEquals(1600, ru.gsmbridge.shared.SharedHelpers.normalizeBatteryCurrentWithPolarity(-1600, chargingCurrentSign = -1, isCharging = true, isDischarging = false))
        assertEquals(-70, ru.gsmbridge.shared.SharedHelpers.normalizeBatteryCurrentWithPolarity(70, chargingCurrentSign = -1, isCharging = false, isDischarging = true))
        // Standard Pixel/Qualcomm HAL (positive when charging, negative when discharging)
        assertEquals(1600, ru.gsmbridge.shared.SharedHelpers.normalizeBatteryCurrentWithPolarity(1600, chargingCurrentSign = 1, isCharging = true, isDischarging = false))
        assertEquals(-70, ru.gsmbridge.shared.SharedHelpers.normalizeBatteryCurrentWithPolarity(-70, chargingCurrentSign = 1, isCharging = false, isDischarging = true))
        // Idle / bypass preserves zero and flips inverted MediaTek sign
        assertEquals(0, ru.gsmbridge.shared.SharedHelpers.normalizeBatteryCurrentWithPolarity(0, chargingCurrentSign = 1, isCharging = false, isDischarging = false))
        assertEquals(-183, ru.gsmbridge.shared.SharedHelpers.normalizeBatteryCurrentWithPolarity(183, chargingCurrentSign = -1, isCharging = false, isDischarging = false))
        assertEquals(50, ru.gsmbridge.shared.SharedHelpers.normalizeBatteryCurrentWithPolarity(-50, chargingCurrentSign = -1, isCharging = false, isDischarging = false))
        assertEquals(-183, ru.gsmbridge.shared.SharedHelpers.normalizeBatteryCurrentWithPolarity(-183, chargingCurrentSign = 1, isCharging = false, isDischarging = false))
    }

    @Test
    fun failoverScheduler_convergesAcrossMismatchedProfileCounts4vs2() {
        val p2p = ru.gsmbridge.shared.TransportProfile(id = "p2p", type = "p2p", priority = 0, addr = "100.64.0.1:8765", e2eKey = "k")
        val vps = ru.gsmbridge.shared.TransportProfile(id = "vps", type = "vps", priority = 1, addr = "https://v.example", relayPhoneToken = "pt", relayClientToken = "ct", e2eKey = "k")
        val cf = ru.gsmbridge.shared.TransportProfile(id = "cf", type = "cf", priority = 2, addr = "https://c.example", relayPhoneToken = "pt", relayClientToken = "ct", e2eKey = "k")
        val mqtt = ru.gsmbridge.shared.TransportProfile(id = "mqtt", type = "mqtt", priority = 3, e2eKey = "k")
        val server4 = listOf(p2p, vps, cf, mqtt)
        val client2 = listOf(vps.copy(priority = 0), cf.copy(priority = 1))
        val slotMs = 35_000L
        val metTypes = mutableSetOf<String>()
        for (slot in 0 until 8) {
            val nowMs = slot * slotMs + 1_000L
            val s = ru.gsmbridge.shared.FailoverScheduler.pickFailoverProfile(server4, "p2p", 0L, nowMs, gracePeriodMs = 0L, slotDurationMs = slotMs)
            val c = ru.gsmbridge.shared.FailoverScheduler.pickFailoverProfile(client2, "vps", 0L, nowMs, gracePeriodMs = 0L, slotDurationMs = slotMs)
            if (s?.type == c?.type && s != null) metTypes.add(s.type)
        }
        assertTrue("Must converge on both shared transports (vps & cf), got $metTypes", metTypes.containsAll(listOf("vps", "cf")))
    }

    @Test
    fun ensureAutoMqttBackup_preservesExplicitDisabledState() {
        val p2p = ru.gsmbridge.shared.TransportProfile(id = "p2p", type = "p2p", priority = 0, addr = "100.64.0.1:8765", e2eKey = "k")
        val disabledMqtt = ru.gsmbridge.shared.TransportProfile(id = "mqtt", type = "mqtt", priority = 1, enabled = false, e2eKey = "k")
        val out = ru.gsmbridge.shared.TransportProfile.ensureAutoMqttBackup(listOf(p2p, disabledMqtt), "k")
        assertFalse("Existing disabled mqtt profile must remain disabled", out.first { it.type == "mqtt" }.enabled)
    }

    @Test
    fun dualSimManager_subMatchDoesNotConfuseSub1WithSub10() {
        val subs = listOf(
            Triple(0, 1, "8970101000000000001"),
            Triple(1, 10, "8970102000000000010")
        )
        assertEquals(1, DualSimManager.matchSlotIndex("com.android.phone:sub=10", subs))
        assertEquals(0, DualSimManager.matchSlotIndex("com.android.phone:sub=1", subs))
    }

    @Test
    fun sharedHelpers_sanitizeTurnUrlAndIdempotentPreferOpusFec() {
        assertEquals("turn:turn.example.com:3478", ru.gsmbridge.shared.SharedHelpers.sanitizeTurnUrl("  turn:turn.example.com:3478 "))
        assertEquals("turns:t.example:5349?transport=tcp", ru.gsmbridge.shared.SharedHelpers.sanitizeTurnUrl("turns:t.example:5349?transport=tcp"))
        assertEquals("turn:[2001:db8::1]:3478", ru.gsmbridge.shared.SharedHelpers.sanitizeTurnUrl("turn:[2001:db8::1]:3478"))
        assertNull(ru.gsmbridge.shared.SharedHelpers.sanitizeTurnUrl("turn.example.com:3478"))
        assertNull(ru.gsmbridge.shared.SharedHelpers.sanitizeTurnUrl("http://bad.example"))
        assertNull(ru.gsmbridge.shared.SharedHelpers.sanitizeTurnUrl("stun:stun.example.com:3478"))
        assertNull(ru.gsmbridge.shared.SharedHelpers.sanitizeTurnUrl("turn://bad.example:3478"))
        assertNull(ru.gsmbridge.shared.SharedHelpers.sanitizeTurnUrl("turn:t.example:99999"))
        assertNull(ru.gsmbridge.shared.SharedHelpers.sanitizeTurnUrl("turn:t.example:0"))
        assertNull(ru.gsmbridge.shared.SharedHelpers.sanitizeTurnUrl("turn:a:3478,turn:b:3478"))

        val sdp = "m=audio 9 UDP/TLS/RTP/SAVPF 111\r\na=rtpmap:111 opus/48000/2\r\na=fmtp:111 minptime=10;useinbandfec=1\r\n"
        val once = ru.gsmbridge.shared.SharedHelpers.preferOpusFec(sdp)
        val twice = ru.gsmbridge.shared.SharedHelpers.preferOpusFec(once)
        assertEquals("preferOpusFec must be idempotent", once, twice)
        assertTrue(once.contains("usedtx=1"))
        assertTrue(once.contains("maxaveragebitrate=32000"))
    }

    @Test
    fun bridgeService_formatDeviceModel_keepsReadableModelNamesClean() {
        assertEquals("Redmi Note 8 Pro", BridgeService.formatDeviceModel("Redmi Note 8 Pro", "begonia", "Xiaomi"))
        assertEquals("Pixel 7", BridgeService.formatDeviceModel("Pixel 7", "panther", "Google"))
        assertEquals("Sony X1", BridgeService.formatDeviceModel("X1", "x1", "Sony"))
        assertEquals("begonia", BridgeService.formatDeviceModel("", "begonia", ""))
    }

    @Test
    fun bridgeConfig_resolveDefaultMode_picksMqttWhenTailscaleAbsent() {
        assertEquals("mqtt", BridgeConfig.resolveDefaultMode(null, null))
        assertEquals("mqtt", BridgeConfig.resolveDefaultMode("", ""))
        assertEquals("p2p", BridgeConfig.resolveDefaultMode(null, "100.81.85.11"))
        assertEquals("cf", BridgeConfig.resolveDefaultMode("cf", null))
        assertEquals("p2p", BridgeConfig.resolveDefaultMode("p2p", null))
    }

    @Test
    fun offlineRaceDecision_lifecycleTriggersCollapsesAndFallsBackCleanly() {
        // Online or single-channel: never start race
        assertEquals(
            BridgeService.OfflineRaceDecision.NONE,
            BridgeService.decideOfflineRaceAction(
                pcOnline = true, enabledCount = 3, offlineDurationMs = 20_000L,
                raceActive = false, raceDurationMs = 0L, raceCollapsed = false, forceImmediate = false
            )
        )
        assertEquals(
            BridgeService.OfflineRaceDecision.NONE,
            BridgeService.decideOfflineRaceAction(
                pcOnline = false, enabledCount = 1, offlineDurationMs = 20_000L,
                raceActive = false, raceDurationMs = 0L, raceCollapsed = false, forceImmediate = true
            )
        )
        // Below 6s grace without forceImmediate: wait
        assertEquals(
            BridgeService.OfflineRaceDecision.NONE,
            BridgeService.decideOfflineRaceAction(
                pcOnline = false, enabledCount = 3, offlineDurationMs = 5_000L,
                raceActive = false, raceDurationMs = 0L, raceCollapsed = false, forceImmediate = false
            )
        )
        // Server Tailscale dropped (forceImmediate=true): start race at 0s
        assertEquals(
            BridgeService.OfflineRaceDecision.START_RACE,
            BridgeService.decideOfflineRaceAction(
                pcOnline = false, enabledCount = 3, offlineDurationMs = 0L,
                raceActive = false, raceDurationMs = 0L, raceCollapsed = false, forceImmediate = true
            )
        )
        // Normal offline >= 6s: start race
        assertEquals(
            BridgeService.OfflineRaceDecision.START_RACE,
            BridgeService.decideOfflineRaceAction(
                pcOnline = false, enabledCount = 3, offlineDurationMs = 6_000L,
                raceActive = false, raceDurationMs = 0L, raceCollapsed = false, forceImmediate = false
            )
        )
        // While race active < 3m: hold steady
        assertEquals(
            BridgeService.OfflineRaceDecision.NONE,
            BridgeService.decideOfflineRaceAction(
                pcOnline = false, enabledCount = 3, offlineDurationMs = 90_000L,
                raceActive = true, raceDurationMs = 84_000L, raceCollapsed = false, forceImmediate = false
            )
        )
        // Race active >= 3m: collapse to battery-saving standby
        assertEquals(
            BridgeService.OfflineRaceDecision.COLLAPSE_TO_STANDBY,
            BridgeService.decideOfflineRaceAction(
                pcOnline = false, enabledCount = 3, offlineDurationMs = 190_000L,
                raceActive = true, raceDurationMs = 180_000L, raceCollapsed = false, forceImmediate = false
            )
        )
        // After collapse: fall back to single-active canonical UTC slots
        assertEquals(
            BridgeService.OfflineRaceDecision.FALLBACK_UTC_SLOT,
            BridgeService.decideOfflineRaceAction(
                pcOnline = false, enabledCount = 3, offlineDurationMs = 210_000L,
                raceActive = false, raceDurationMs = 0L, raceCollapsed = true, forceImmediate = false
            )
        )
    }

    @Test
    fun clientOfflineSweep_skipsDisabledVpnAndDeprioritizesCooldownWithoutFightingPriority() {
        val p2p = ru.gsmbridge.shared.TransportProfile(id = "p2p", type = "p2p", priority = 0, addr = "100.64.0.1:8765", e2eKey = "k")
        val cf = ru.gsmbridge.shared.TransportProfile(id = "cf", type = "cf", priority = 1, addr = "https://c.example", relayClientToken = "ct", e2eKey = "k")
        val mqtt = ru.gsmbridge.shared.TransportProfile(id = "mqtt", type = "mqtt", priority = 2, e2eKey = "k")
        val all = listOf(p2p, cf, mqtt)

        // When p2p is skipped (VPN down), jumps off p2p immediately to cf even at t=0
        val pick1 = ru.gsmbridge.shared.FailoverScheduler.selectClientOfflineSweepProfile(
            enabledProfiles = all,
            currentProfileId = "p2p",
            attemptStartedMs = 10_000L,
            nowMs = 10_500L,
            skippedTypes = setOf("p2p")
        )
        assertEquals("cf", pick1?.id)

        // While on cf for <7s, stays on cf (never fights Auto-Priority!)
        val pick2 = ru.gsmbridge.shared.FailoverScheduler.selectClientOfflineSweepProfile(
            enabledProfiles = all,
            currentProfileId = "cf",
            attemptStartedMs = 10_000L,
            nowMs = 14_000L,
            skippedTypes = setOf("p2p")
        )
        assertEquals("cf", pick2?.id)

        // After 7s on cf, rotates to mqtt (never back to skipped p2p)
        val pick3 = ru.gsmbridge.shared.FailoverScheduler.selectClientOfflineSweepProfile(
            enabledProfiles = all,
            currentProfileId = "cf",
            attemptStartedMs = 10_000L,
            nowMs = 17_500L,
            skippedTypes = setOf("p2p")
        )
        assertEquals("mqtt", pick3?.id)

        // When cf is in cooldown and p2p is skipped, stays exclusively on mqtt
        val pick4 = ru.gsmbridge.shared.FailoverScheduler.selectClientOfflineSweepProfile(
            enabledProfiles = all,
            currentProfileId = "cf",
            attemptStartedMs = 10_000L,
            nowMs = 11_000L,
            skippedTypes = setOf("p2p"),
            cooldownTypes = setOf("cf")
        )
        assertEquals("mqtt", pick4?.id)
    }
}
