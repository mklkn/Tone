package ru.gsmbridge.client

import android.content.Context
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import ru.gsmbridge.shared.TransportProfile
import java.security.SecureRandom
import java.util.concurrent.TimeUnit

/**
 * Direct Cloudflare Workers API deployer so users can deploy Tone's zero-knowledge E2E relay
 * right from Tone Client with only a one-time Cloudflare API Token ("Edit Cloudflare Workers"),
 * requiring no GitHub account and no PC. Also auto-provisions Cloudflare Realtime TURN when permitted.
 */
object CloudflareAutoDeployer {

    const val API_TOKENS_URL = TransportProfile.CF_DEPLOY_URL
    const val WORKERS_DASHBOARD_URL = "https://dash.cloudflare.com/?to=/:account/workers-and-pages"
    const val DEFAULT_SCRIPT_NAME = "tone-cf-relay"
    private const val API_BASE = "https://api.cloudflare.com/client/v4"
    private const val WORKER_ASSET_NAME = "cf-relay-worker.js"

    private val JSON_MEDIA = "application/json; charset=utf-8".toMediaType()
    private val JS_MODULE_MEDIA = "application/javascript+module".toMediaType()
    private val RETRY_BACKOFF_MS = longArrayOf(1_000L, 2_000L, 3_000L)

    private val http: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .writeTimeout(30, TimeUnit.SECONDS)
        .followRedirects(false)
        .followSslRedirects(false)
        .build()

    enum class TurnDeployStatus {
        CREATED,
        SKIPPED_PERMISSION,
        SKIPPED_BILLING,
        FAILED
    }

    data class DeployResult(
        val ok: Boolean,
        val workerUrl: String = "",
        val phoneToken: String = "",
        val detail: String = "",
        val needsSubdomainInit: Boolean = false,
        val turnStatus: TurnDeployStatus = TurnDeployStatus.SKIPPED_PERMISSION,
        val turnDetail: String = "",
        val accountId: String = ""
    )

    /** Resolves the Cloudflare account ID for [apiToken] via `/accounts?per_page=5`, or null on error. */
    fun fetchAccountId(apiToken: String): String? {
        val clean = ClientLogic.sanitizeToken(apiToken)
        if (clean.length < 20) return null
        val resp = cfRequest("GET", "$API_BASE/accounts?per_page=5", clean) ?: return null
        if (resp.first !in 200..299) return null
        return parseAccountId(resp.second)
    }

    fun generateSecretHex(bytesLen: Int = 32): String {
        val bytes = ByteArray(bytesLen)
        SecureRandom().nextBytes(bytes)
        return bytes.joinToString("") { "%02x".format(it) }
    }

    /**
     * Builds the Cloudflare Workers multipart `metadata` JSON for Tone's SQLite Durable Object relay.
     * Preserves existing secrets via `keep_bindings` so optional TURN keys are never wiped on re-deploy.
     */
    internal fun buildUploadMetadataJson(includeMigration: Boolean): String = JSONObject().apply {
        put("main_module", "index.js")
        put("compatibility_date", "2025-05-01")
        put("bindings", JSONArray().put(JSONObject().apply {
            put("type", "durable_object_namespace")
            put("name", "RELAY_DO")
            put("class_name", "ToneRelayDO")
        }))
        put("keep_bindings", JSONArray().put("secret_text"))
        if (includeMigration) {
            put("migrations", JSONObject().apply {
                put("new_tag", "v1")
                put("new_sqlite_classes", JSONArray().put("ToneRelayDO"))
            })
        }
    }.toString()

    internal fun parseAccountId(json: String): String? {
        val root = runCatching { JSONObject(json) }.getOrNull() ?: return null
        if (!root.optBoolean("success", false)) return null
        val arr = root.optJSONArray("result") ?: return null
        for (i in 0 until arr.length()) {
            val id = arr.optJSONObject(i)?.optString("id")?.trim().orEmpty()
            if (id.isNotEmpty()) return id
        }
        return null
    }

    internal fun parseSubdomain(json: String): String? {
        val root = runCatching { JSONObject(json) }.getOrNull() ?: return null
        if (!root.optBoolean("success", false)) return null
        val sub = root.optJSONObject("result")?.optString("subdomain")?.trim().orEmpty()
        return sub.ifEmpty { null }
    }

    internal fun parseTurnKey(json: String): Pair<String, String>? {
        val root = runCatching { JSONObject(json) }.getOrNull() ?: return null
        if (!root.optBoolean("success", false)) return null
        val res = root.optJSONObject("result") ?: return null
        val uid = res.optString("uid").trim()
        val secret = res.optString("secret").trim().ifEmpty { res.optString("apiToken").trim() }
        return if (uid.isNotEmpty() && secret.isNotEmpty()) uid to secret else null
    }

    internal fun extractCfError(code: Int, body: String): String {
        val root = runCatching { JSONObject(body) }.getOrNull()
        val errs = root?.optJSONArray("errors")
        if (errs != null && errs.length() > 0) {
            val first = errs.optJSONObject(0)
            val errCode = first?.optInt("code", 0) ?: 0
            val msg = first?.optString("message")?.trim().orEmpty()
            if (msg.isNotEmpty()) return if (errCode > 0) "$msg ($errCode)" else msg
        }
        return "HTTP $code"
    }

    internal fun isPropagationError(code: Int, body: String): Boolean {
        if (code == 404 || code == 409 || code == 429 || code in 500..599) return true
        val root = runCatching { JSONObject(body) }.getOrNull()
        val errs = root?.optJSONArray("errors") ?: return false
        for (i in 0 until errs.length()) {
            val c = errs.optJSONObject(i)?.optInt("code", 0) ?: 0
            if (c == 10007 || c == 10021) return true
        }
        return false
    }

    internal fun parseSecretNames(json: String): Set<String> {
        val root = runCatching { JSONObject(json) }.getOrNull() ?: return emptySet()
        if (!root.optBoolean("success", false)) return emptySet()
        val arr = root.optJSONArray("result") ?: return emptySet()
        val out = LinkedHashSet<String>()
        for (i in 0 until arr.length()) {
            val name = arr.optJSONObject(i)?.optString("name")?.trim().orEmpty()
            if (name.isNotEmpty()) out.add(name)
        }
        return out
    }

    internal fun classifyTurnError(code: Int, body: String): TurnDeployStatus {
        val lower = body.lowercase()
        val errCodes = runCatching {
            val arr = JSONObject(body).optJSONArray("errors")
            if (arr == null) emptySet()
            else (0 until arr.length()).mapNotNull { arr.optJSONObject(it)?.optInt("code", 0) }.toSet()
        }.getOrDefault(emptySet())
        return when {
            code == 402 || lower.contains("billing") || lower.contains("payment") ||
                lower.contains("card") || lower.contains("subscription") || lower.contains("not enabled") ->
                TurnDeployStatus.SKIPPED_BILLING
            code == 401 || code == 403 || 10000 in errCodes || lower.contains("authentication") ||
                lower.contains("permission") || lower.contains("unauthorized") ->
                TurnDeployStatus.SKIPPED_PERMISSION
            else -> TurnDeployStatus.FAILED
        }
    }

    /**
     * Runs the full deploy synchronously (call on IO dispatcher).
     * Never persists or logs [rawApiToken] or generated secrets.
     */
    fun deploy(
        context: Context,
        rawApiToken: String,
        existingPhoneToken: String = "",
        scriptName: String = DEFAULT_SCRIPT_NAME,
        preserveExistingPhoneSecret: Boolean = true,
        onStep: (String) -> Unit = {},
        onLog: (String) -> Unit = {}
    ): DeployResult {
        val apiToken = ClientLogic.sanitizeToken(rawApiToken)
        if (apiToken.length < 20) {
            return DeployResult(false, detail = "invalid_api_token")
        }
        val providedPhoneToken = ClientLogic.sanitizeToken(existingPhoneToken)
        val workerJs = runCatching {
            context.assets.open(WORKER_ASSET_NAME).bufferedReader(Charsets.UTF_8).use { it.readText() }
        }.getOrNull()
        if (workerJs.isNullOrBlank()) {
            onLog("CF deploy: missing bundled worker asset")
            return DeployResult(false, detail = "missing_worker_asset")
        }

        // 1. Resolve Cloudflare account_id
        onStep("account")
        onLog("CF deploy: resolving Cloudflare account...")
        val acctResp = cfRequest("GET", "$API_BASE/accounts?per_page=10", apiToken)
            ?: return DeployResult(false, detail = "network_error").also { onLog("CF deploy: network_error on /accounts") }
        if (acctResp.first == 401 || acctResp.first == 403) {
            val err = extractCfError(acctResp.first, acctResp.second)
            onLog("CF deploy: auth denied ($err)")
            return DeployResult(false, detail = "auth_denied: $err")
        }
        val accountId = parseAccountId(acctResp.second)
            ?: return DeployResult(false, detail = extractCfError(acctResp.first, acctResp.second)).also {
                onLog("CF deploy: account parse failed (${it.detail})")
            }

        // 2. Resolve or auto-create *.workers.dev subdomain
        onStep("subdomain")
        onLog("CF deploy: checking workers.dev subdomain...")
        var subdomain: String? = null
        var subdomainJustCreated = false
        val subResp = cfRequest("GET", "$API_BASE/accounts/$accountId/workers/subdomain", apiToken)
            ?: return DeployResult(false, detail = "network_error").also { onLog("CF deploy: network_error on /subdomain") }
        if (subResp.first in 200..299) {
            subdomain = parseSubdomain(subResp.second)
        }
        if (subdomain == null) {
            val candidate = "tone-${generateSecretHex(4)}"
            onLog("CF deploy: registering workers.dev subdomain ($candidate)...")
            val putSub = cfRequest(
                "PUT",
                "$API_BASE/accounts/$accountId/workers/subdomain",
                apiToken,
                JSONObject().put("subdomain", candidate).toString().toRequestBody(JSON_MEDIA)
            ) ?: return DeployResult(false, detail = "network_error").also { onLog("CF deploy: network_error on PUT /subdomain") }
            if (putSub.first in 200..299) {
                subdomain = parseSubdomain(putSub.second) ?: candidate
                subdomainJustCreated = true
                runCatching { Thread.sleep(1_500L) }
            } else {
                val err = extractCfError(putSub.first, putSub.second)
                onLog("CF deploy: subdomain init failed ($err)")
                return DeployResult(false, detail = "subdomain: $err", needsSubdomainInit = true)
            }
        }
        onLog("CF deploy: subdomain=$subdomain.workers.dev${if (subdomainJustCreated) " (new)" else ""}")

        // 3. Check whether script already exists to decide migration flag
        onStep("upload")
        val probeScript = cfRequest("GET", "$API_BASE/accounts/$accountId/workers/scripts/$scriptName", apiToken)
        val alreadyExists = probeScript != null && probeScript.first in 200..299
        onLog("CF deploy: uploading Worker $scriptName (existing=$alreadyExists)...")

        var uploadResp = requestWithRetry("upload", onLog) {
            uploadScript(accountId, scriptName, apiToken, workerJs, includeMigration = !alreadyExists)
        } ?: return DeployResult(false, detail = "network_error").also { onLog("CF deploy: network_error on upload") }
        if (uploadResp.first !in 200..299) {
            val errLower = uploadResp.second.lowercase()
            val retryFlip = errLower.contains("migration") || errLower.contains("tag") || errLower.contains("durable")
            if (retryFlip) {
                onLog("CF deploy: retrying upload with flipped migration flag...")
                uploadResp = requestWithRetry("upload-flip", onLog) {
                    uploadScript(accountId, scriptName, apiToken, workerJs, includeMigration = alreadyExists)
                } ?: return DeployResult(false, detail = "network_error")
            }
        }
        if (uploadResp.first !in 200..299) {
            val err = extractCfError(uploadResp.first, uploadResp.second)
            onLog("CF deploy: upload failed ($err)")
            return DeployResult(false, detail = "upload: $err")
        }

        // 3b. Inspect existing secrets on re-deploy to avoid overwriting live PHONE_TOKEN or creating duplicate TURN keys
        val existingSecrets = if (alreadyExists) {
            listWorkerSecrets(accountId, scriptName, apiToken)
        } else {
            emptySet()
        }

        // 4. Write PHONE_TOKEN secret (preserve live server's secret only when caller already has a configured CF profile)
        onStep("secret")
        val phoneToken: String
        if (preserveExistingPhoneSecret && providedPhoneToken.isEmpty() && alreadyExists && "PHONE_TOKEN" in existingSecrets) {
            onLog("CF deploy: preserving existing PHONE_TOKEN secret on live Worker")
            phoneToken = ""
        } else {
            phoneToken = providedPhoneToken.ifBlank { generateSecretHex(32) }
            onLog("CF deploy: saving PHONE_TOKEN secret...")
            val secretResp = putWorkerSecretWithRetry(accountId, scriptName, apiToken, "PHONE_TOKEN", phoneToken, onLog)
                ?: return DeployResult(false, detail = "network_error").also { onLog("CF deploy: network_error on PHONE_TOKEN") }
            if (secretResp.first !in 200..299) {
                val err = extractCfError(secretResp.first, secretResp.second)
                onLog("CF deploy: PHONE_TOKEN secret failed ($err)")
                return DeployResult(false, detail = "secret: $err")
            }
        }

        // 5. Best-effort Auto-TURN via Cloudflare Realtime API (1,000 GB/mo free; skip if already configured)
        onStep("turn")
        val (turnStatus, turnDetail) = if ("TURN_KEY_ID" in existingSecrets && "TURN_KEY_API_TOKEN" in existingSecrets) {
            onLog("CF deploy: preserving existing Cloudflare Realtime TURN secrets")
            TurnDeployStatus.CREATED to "existing"
        } else {
            tryAutoProvisionTurn(accountId, scriptName, apiToken, onLog)
        }

        // 6. Enable workers.dev route with propagation retry
        onStep("enable")
        onLog("CF deploy: enabling workers.dev route...")
        val enableResp = requestWithRetry("enable", onLog) {
            cfRequest(
                "POST",
                "$API_BASE/accounts/$accountId/workers/scripts/$scriptName/subdomain",
                apiToken,
                JSONObject().put("enabled", true).toString().toRequestBody(JSON_MEDIA)
            )
        } ?: return DeployResult(false, detail = "network_error").also { onLog("CF deploy: network_error on enable") }
        if (enableResp.first !in 200..299) {
            val err = extractCfError(enableResp.first, enableResp.second)
            onLog("CF deploy: enable subdomain failed ($err)")
            return DeployResult(false, detail = "enable: $err")
        }

        val workerUrl = "https://$scriptName.$subdomain.workers.dev"

        // 7. Wait until edge route + newly written PHONE_TOKEN secret propagate (prevents 1st-try 401 on server probe)
        onStep("warmup")
        waitForWorkerHealth(workerUrl, phoneToken, onLog)

        onLog("CF deploy: DONE ($workerUrl, turn=$turnStatus)")
        return DeployResult(
            ok = true,
            workerUrl = workerUrl,
            phoneToken = phoneToken,
            detail = "ok",
            turnStatus = turnStatus,
            turnDetail = turnDetail,
            accountId = accountId
        )
    }

    private fun tryAutoProvisionTurn(
        accountId: String,
        scriptName: String,
        apiToken: String,
        onLog: (String) -> Unit
    ): Pair<TurnDeployStatus, String> {
        onLog("CF deploy: trying auto-TURN via Cloudflare Realtime API...")
        val body = JSONObject().put("name", "tone-cf-turn").toString().toRequestBody(JSON_MEDIA)
        val resp = cfRequest("POST", "$API_BASE/accounts/$accountId/realtime/turn_keys", apiToken, body)
            ?: return TurnDeployStatus.FAILED to "network_error"
        if (resp.first !in 200..299) {
            val status = classifyTurnError(resp.first, resp.second)
            val err = extractCfError(resp.first, resp.second)
            onLog("CF deploy: auto-TURN skipped ($status: $err)")
            return status to err
        }
        val parsed = parseTurnKey(resp.second)
        if (parsed == null) {
            onLog("CF deploy: auto-TURN response missing uid/secret")
            return TurnDeployStatus.FAILED to "invalid_turn_response"
        }
        val (uid, secret) = parsed
        val r1 = putWorkerSecretWithRetry(accountId, scriptName, apiToken, "TURN_KEY_ID", uid, onLog)
        if (r1 == null || r1.first !in 200..299) {
            val err = if (r1 == null) "network_error" else extractCfError(r1.first, r1.second)
            onLog("CF deploy: TURN_KEY_ID write failed ($err) — cleaning up orphan TURN key")
            cfRequest("DELETE", "$API_BASE/accounts/$accountId/realtime/turn_keys/$uid", apiToken)
            return TurnDeployStatus.FAILED to err
        }
        val r2 = putWorkerSecretWithRetry(accountId, scriptName, apiToken, "TURN_KEY_API_TOKEN", secret, onLog)
        if (r2 != null && r2.first in 200..299) {
            onLog("CF deploy: Cloudflare Realtime TURN configured automatically!")
            return TurnDeployStatus.CREATED to "ok"
        }
        val err = if (r2 == null) "network_error" else extractCfError(r2.first, r2.second)
        onLog("CF deploy: TURN_KEY_API_TOKEN write failed ($err) — rolling back partial TURN key")
        cfRequest("DELETE", "$API_BASE/accounts/$accountId/workers/scripts/$scriptName/secrets/TURN_KEY_ID", apiToken)
        cfRequest("DELETE", "$API_BASE/accounts/$accountId/realtime/turn_keys/$uid", apiToken)
        return TurnDeployStatus.FAILED to err
    }

    private fun listWorkerSecrets(accountId: String, scriptName: String, apiToken: String): Set<String> {
        val resp = cfRequest("GET", "$API_BASE/accounts/$accountId/workers/scripts/$scriptName/secrets", apiToken)
            ?: return emptySet()
        return if (resp.first in 200..299) parseSecretNames(resp.second) else emptySet()
    }

    private fun putWorkerSecretWithRetry(
        accountId: String,
        scriptName: String,
        apiToken: String,
        name: String,
        value: String,
        onLog: (String) -> Unit
    ): Pair<Int, String>? = requestWithRetry("secret-$name", onLog) {
        val secretBody = JSONObject().apply {
            put("name", name)
            put("text", value)
            put("type", "secret_text")
        }.toString().toRequestBody(JSON_MEDIA)
        cfRequest(
            "PUT",
            "$API_BASE/accounts/$accountId/workers/scripts/$scriptName/secrets",
            apiToken,
            secretBody
        )
    }

    private fun waitForWorkerHealth(workerUrl: String, phoneToken: String, onLog: (String) -> Unit) {
        val checkSecret = phoneToken.isNotBlank()
        val targetUrl = if (checkSecret) "$workerUrl/status" else "$workerUrl/healthz"
        val maxAttempts = if (checkSecret) 8 else 5
        for (attempt in 1..maxAttempts) {
            val code = runCatching {
                val req = Request.Builder().url(targetUrl).apply {
                    if (checkSecret) header("Authorization", "Bearer $phoneToken")
                }.get().build()
                http.newCall(req).execute().use { it.code }
            }.getOrDefault(-1)
            if (code == 200) {
                onLog("CF deploy: edge ${if (checkSecret) "/status (secret propagated)" else "/healthz"} ready (attempt $attempt)")
                return
            }
            if (checkSecret && code == 404) {
                waitForWorkerHealth(workerUrl, "", onLog)
                return
            }
            if (attempt < maxAttempts) runCatching { Thread.sleep(1_200L) }
        }
        onLog("CF deploy: edge still warming up, proceeding to server verification")
    }

    private fun requestWithRetry(
        tag: String,
        onLog: (String) -> Unit,
        call: () -> Pair<Int, String>?
    ): Pair<Int, String>? {
        var last: Pair<Int, String>? = null
        for (i in 0..RETRY_BACKOFF_MS.size) {
            val res = call()
            last = res
            if (res != null && res.first in 200..299) return res
            val retryable = res == null || isPropagationError(res.first, res.second)
            if (!retryable || i >= RETRY_BACKOFF_MS.size) return res
            val waitMs = RETRY_BACKOFF_MS[i]
            val reason = if (res == null) "network" else extractCfError(res.first, res.second)
            onLog("CF deploy: $tag retry ${i + 1} in ${waitMs}ms ($reason)")
            runCatching { Thread.sleep(waitMs) }
        }
        return last
    }

    private fun uploadScript(
        accountId: String,
        scriptName: String,
        apiToken: String,
        workerJs: String,
        includeMigration: Boolean
    ): Pair<Int, String>? {
        val metadata = buildUploadMetadataJson(includeMigration)
        val multipart = MultipartBody.Builder()
            .setType(MultipartBody.FORM)
            .addFormDataPart("metadata", null, metadata.toRequestBody(JSON_MEDIA))
            .addFormDataPart("index.js", "index.js", workerJs.toRequestBody(JS_MODULE_MEDIA))
            .build()
        return cfRequest("PUT", "$API_BASE/accounts/$accountId/workers/scripts/$scriptName", apiToken, multipart)
    }

    private fun cfRequest(
        method: String,
        url: String,
        apiToken: String,
        body: okhttp3.RequestBody? = null
    ): Pair<Int, String>? = runCatching {
        val builder = Request.Builder()
            .url(url)
            .header("Authorization", "Bearer $apiToken")
        when (method) {
            "GET" -> builder.get()
            "DELETE" -> builder.delete()
            "PUT" -> builder.put(body ?: ByteArray(0).toRequestBody(null))
            "POST" -> builder.post(body ?: ByteArray(0).toRequestBody(null))
            else -> builder.method(method, body)
        }
        http.newCall(builder.build()).execute().use { resp ->
            resp.code to (resp.body?.string().orEmpty())
        }
    }.getOrNull()
}
