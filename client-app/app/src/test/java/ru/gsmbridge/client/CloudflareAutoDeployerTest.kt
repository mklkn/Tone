package ru.gsmbridge.client

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CloudflareAutoDeployerTest {

    @Test
    fun buildUploadMetadataJson_includesSqliteMigrationAndKeepBindingsOnFirstDeploy() {
        val obj = JSONObject(CloudflareAutoDeployer.buildUploadMetadataJson(includeMigration = true))
        assertEquals("index.js", obj.getString("main_module"))
        assertEquals("2025-05-01", obj.getString("compatibility_date"))

        val bindings = obj.getJSONArray("bindings")
        assertEquals(1, bindings.length())
        val doBinding = bindings.getJSONObject(0)
        assertEquals("durable_object_namespace", doBinding.getString("type"))
        assertEquals("RELAY_DO", doBinding.getString("name"))
        assertEquals("ToneRelayDO", doBinding.getString("class_name"))

        val keep = obj.getJSONArray("keep_bindings")
        assertEquals("secret_text", keep.getString(0))

        val mig = obj.getJSONObject("migrations")
        assertEquals("v1", mig.getString("new_tag"))
        assertEquals("ToneRelayDO", mig.getJSONArray("new_sqlite_classes").getString(0))
    }

    @Test
    fun buildUploadMetadataJson_omitsMigrationOnRedeploy() {
        val obj = JSONObject(CloudflareAutoDeployer.buildUploadMetadataJson(includeMigration = false))
        assertFalse(obj.has("migrations"))
        assertEquals("secret_text", obj.getJSONArray("keep_bindings").getString(0))
    }

    @Test
    fun parseAccountIdAndSubdomain_handleValidAndFailedPayloads() {
        val acctJson = """{"success":true,"result":[{"id":"abc123def456","name":"Personal"}]}"""
        assertEquals("abc123def456", CloudflareAutoDeployer.parseAccountId(acctJson))
        assertNull(CloudflareAutoDeployer.parseAccountId("""{"success":false,"result":[]}"""))

        val subJson = """{"success":true,"result":{"subdomain":"mklkn-dev"}}"""
        assertEquals("mklkn-dev", CloudflareAutoDeployer.parseSubdomain(subJson))
        assertNull(CloudflareAutoDeployer.parseSubdomain("""{"success":true,"result":{"subdomain":""}}"""))
    }

    @Test
    fun extractCfError_prefersCloudflareErrorMessageAndCode() {
        val errJson = """{"success":false,"errors":[{"code":10000,"message":"Authentication error"}]}"""
        assertEquals("Authentication error (10000)", CloudflareAutoDeployer.extractCfError(403, errJson))
        assertEquals("HTTP 502", CloudflareAutoDeployer.extractCfError(502, "bad gateway"))
    }

    @Test
    fun generateSecretHex_returns64HexChars() {
        val s = CloudflareAutoDeployer.generateSecretHex(32)
        assertEquals(64, s.length)
        assertTrue(s.all { it in '0'..'9' || it in 'a'..'f' })
    }

    @Test
    fun parseTurnKey_parsesUidAndSecretOrApiToken() {
        val v1 = """{"success":true,"result":{"uid":"key-123","secret":"sec-abc"}}"""
        assertEquals("key-123" to "sec-abc", CloudflareAutoDeployer.parseTurnKey(v1))
        val v2 = """{"success":true,"result":{"uid":"key-456","apiToken":"tok-xyz"}}"""
        assertEquals("key-456" to "tok-xyz", CloudflareAutoDeployer.parseTurnKey(v2))
        assertNull(CloudflareAutoDeployer.parseTurnKey("""{"success":true,"result":{"uid":"only"}}"""))
    }

    @Test
    fun isPropagationError_detectsTransientAnd10007Errors() {
        assertTrue(CloudflareAutoDeployer.isPropagationError(404, "{}"))
        assertTrue(CloudflareAutoDeployer.isPropagationError(502, "bad gateway"))
        assertTrue(CloudflareAutoDeployer.isPropagationError(400, """{"errors":[{"code":10007,"message":"not found"}]}"""))
        assertFalse(CloudflareAutoDeployer.isPropagationError(403, """{"errors":[{"code":10000,"message":"auth"}]}"""))
    }

    @Test
    fun classifyTurnError_distinguishesPermissionAndBilling() {
        assertEquals(
            CloudflareAutoDeployer.TurnDeployStatus.SKIPPED_PERMISSION,
            CloudflareAutoDeployer.classifyTurnError(403, """{"errors":[{"code":10000,"message":"Authentication error"}]}""")
        )
        assertEquals(
            CloudflareAutoDeployer.TurnDeployStatus.SKIPPED_BILLING,
            CloudflareAutoDeployer.classifyTurnError(402, """{"errors":[{"message":"Add a payment card"}]}""")
        )
        assertEquals(
            CloudflareAutoDeployer.TurnDeployStatus.FAILED,
            CloudflareAutoDeployer.classifyTurnError(500, """{"errors":[{"message":"internal"}]}""")
        )
        // Unrelated text containing "10000" must not be misclassified as auth/permission error
        assertEquals(
            CloudflareAutoDeployer.TurnDeployStatus.FAILED,
            CloudflareAutoDeployer.classifyTurnError(500, """{"errors":[{"code":9999,"message":"limit 10000 exceeded"}]}""")
        )
    }

    @Test
    fun parseSecretNames_extractsExistingWorkerSecretNames() {
        val json = """{"success":true,"result":[{"name":"PHONE_TOKEN","type":"secret_text"},{"name":"TURN_KEY_ID","type":"secret_text"},{"name":"TURN_KEY_API_TOKEN","type":"secret_text"}]}"""
        assertEquals(setOf("PHONE_TOKEN", "TURN_KEY_ID", "TURN_KEY_API_TOKEN"), CloudflareAutoDeployer.parseSecretNames(json))
        assertTrue(CloudflareAutoDeployer.parseSecretNames("""{"success":false,"result":[]}""").isEmpty())
    }
}
