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
        assertFalse(BridgeUpdateServer.isAllowedGithubAssetUrl("http://github.com/mklkn/tone/releases/download/v1.0.1/a.apk"))
        assertFalse(BridgeUpdateServer.isAllowedGithubAssetUrl("https://evil.com/mklkn/tone/releases/download/v1.0.1/a.apk"))
        assertFalse(BridgeUpdateServer.isAllowedGithubAssetUrl("https://github.com@evil.com/mklkn/tone/releases/download/v1.0.1/a.apk"))
        assertFalse(BridgeUpdateServer.isAllowedGithubAssetUrl("https://github.com/other/tone/releases/download/v1.0.1/a.apk"))
        assertFalse(BridgeUpdateServer.isAllowedGithubAssetUrl("https://github.com/mklkn/tone/releases/download/../other/a.apk"))
    }
}
