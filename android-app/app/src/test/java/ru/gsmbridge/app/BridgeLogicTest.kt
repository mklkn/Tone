package ru.gsmbridge.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
}
