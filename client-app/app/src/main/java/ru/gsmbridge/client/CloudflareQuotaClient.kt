package ru.gsmbridge.client

import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.util.Calendar
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.TimeUnit

/**
 * Queries Cloudflare's GraphQL Analytics API (`callsTurnUsageAdaptiveGroups`) for exact
 * monthly Cloudflare Realtime TURN egress against the 1,000 GB free tier.
 */
object CloudflareQuotaClient {

    const val CF_FREE_TIER_BYTES = 1_000_000_000_000L
    const val BYTES_PER_GB_DECIMAL = 1_000_000_000.0

    private const val GRAPHQL_URL = "https://api.cloudflare.com/client/v4/graphql"
    private const val CACHE_TTL_MS = 15 * 60_000L
    private val JSON_MEDIA = "application/json; charset=utf-8".toMediaType()

    private const val GRAPHQL_QUERY = """
        query(${'$'}accountTag: String!, ${'$'}startDatetime: Time!, ${'$'}endDatetime: Time!) {
          viewer {
            accounts(filter: { accountTag: ${'$'}accountTag }) {
              callsTurnUsageAdaptiveGroups(limit: 1, filter: { datetime_geq: ${'$'}startDatetime, datetime_leq: ${'$'}endDatetime }) {
                sum { egressBytes }
              }
            }
          }
        }
    """

    private val http: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .writeTimeout(15, TimeUnit.SECONDS)
        .followRedirects(false)
        .followSslRedirects(false)
        .build()

    sealed class QuotaResult {
        data class Ok(
            val usedBytes: Long,
            val limitBytes: Long = CF_FREE_TIER_BYTES,
            val fetchedAtMs: Long
        ) : QuotaResult()

        object MissingToken : QuotaResult()
        object MissingPermission : QuotaResult()
        data class Error(val detail: String) : QuotaResult()
    }

    private val cacheLock = Any()
    private var cachedOk: QuotaResult.Ok? = null
    private var cachedTokenHash: Int = 0

    fun getCachedResult(): QuotaResult? = synchronized(cacheLock) {
        val ok = cachedOk ?: return@synchronized null
        val age = System.currentTimeMillis() - ok.fetchedAtMs
        if (age in 0 until CACHE_TTL_MS) ok else null
    }

    fun invalidateCache() = synchronized(cacheLock) {
        cachedOk = null
        cachedTokenHash = 0
    }

    internal fun utcMonthDateRange(nowMs: Long = System.currentTimeMillis()): Pair<String, String> {
        val cal = Calendar.getInstance(TimeZone.getTimeZone("UTC")).apply { timeInMillis = nowMs }
        val y = cal.get(Calendar.YEAR)
        val m = cal.get(Calendar.MONTH) + 1
        val d = cal.get(Calendar.DAY_OF_MONTH)
        return String.format(Locale.US, "%04d-%02d-01T00:00:00Z", y, m) to
            String.format(Locale.US, "%04d-%02d-%02dT23:59:59Z", y, m, d)
    }

    internal fun parseGraphQlResponse(
        httpCode: Int,
        body: String,
        nowMs: Long = System.currentTimeMillis()
    ): QuotaResult {
        if (httpCode == 401 || httpCode == 403) return QuotaResult.MissingPermission
        val root = runCatching { JSONObject(body) }.getOrNull()
            ?: return QuotaResult.Error(if (httpCode !in 200..299) "HTTP $httpCode" else "invalid_json")

        val errors = root.optJSONArray("errors")
        if (errors != null && errors.length() > 0) {
            var firstMsg = ""
            for (i in 0 until errors.length()) {
                val err = errors.optJSONObject(i) ?: continue
                val msg = err.optString("message").trim()
                if (firstMsg.isEmpty() && msg.isNotEmpty()) firstMsg = msg
                val extCode = err.optJSONObject("extensions")?.optString("code")?.trim().orEmpty()
                val errCode = err.optInt("code", 0)
                val lower = "$msg $extCode".lowercase(Locale.ROOT)
                val isAuthErr = errCode == 10000 || errCode == 401 || errCode == 403 ||
                    "does not have permission" in lower ||
                    "permission" in lower ||
                    "unauthorized" in lower ||
                    "forbidden" in lower ||
                    "authz" in lower ||
                    "not authorized" in lower ||
                    "authentication" in lower
                if (isAuthErr) return QuotaResult.MissingPermission
            }
            return QuotaResult.Error(firstMsg.ifBlank { "HTTP $httpCode" })
        }

        if (httpCode !in 200..299) return QuotaResult.Error("HTTP $httpCode")

        val accounts = root.optJSONObject("data")
            ?.optJSONObject("viewer")
            ?.optJSONArray("accounts")
            ?: return QuotaResult.Error("missing_data")
        if (accounts.length() == 0) return QuotaResult.Error("no_account_data")

        val groups = accounts.optJSONObject(0)?.optJSONArray("callsTurnUsageAdaptiveGroups")
            ?: return QuotaResult.Error("missing_usage_groups")

        var usedBytes = 0L
        for (i in 0 until groups.length()) {
            val sumObj = groups.optJSONObject(i)?.optJSONObject("sum") ?: continue
            usedBytes += sumObj.optLong("egressBytes", 0L).coerceAtLeast(0L)
        }
        return QuotaResult.Ok(usedBytes = usedBytes, limitBytes = CF_FREE_TIER_BYTES, fetchedAtMs = nowMs)
    }

    /**
     * Fetches current UTC calendar-month Cloudflare Realtime TURN egress synchronously (call on IO thread).
     * Caches successful responses for 15 minutes unless [forceRefresh] is true.
     */
    fun fetchMonthlyQuota(
        apiToken: String,
        cachedAccountId: String,
        forceRefresh: Boolean = false,
        onAccountIdResolved: (String) -> Unit = {}
    ): QuotaResult {
        val cleanToken = ClientLogic.sanitizeToken(apiToken)
        if (cleanToken.isBlank()) {
            invalidateCache()
            return QuotaResult.MissingToken
        }
        val tokenHash = cleanToken.hashCode()
        if (!forceRefresh) {
            synchronized(cacheLock) {
                val ok = cachedOk
                if (ok != null && cachedTokenHash == tokenHash &&
                    (System.currentTimeMillis() - ok.fetchedAtMs) in 0 until CACHE_TTL_MS
                ) {
                    return ok
                }
            }
        }

        var accountId = cachedAccountId.trim()
        if (accountId.isEmpty()) {
            val resolved = CloudflareAutoDeployer.fetchAccountId(cleanToken)
            if (resolved.isNullOrBlank()) {
                return QuotaResult.Error("account_id_unavailable")
            }
            accountId = resolved
            runCatching { onAccountIdResolved(accountId) }
        }

        val (startDatetime, endDatetime) = utcMonthDateRange()
        val payload = JSONObject().apply {
            put("query", GRAPHQL_QUERY.trimIndent())
            put("variables", JSONObject().apply {
                put("accountTag", accountId)
                put("startDatetime", startDatetime)
                put("endDatetime", endDatetime)
            })
        }.toString()

        val req = Request.Builder()
            .url(GRAPHQL_URL)
            .header("Authorization", "Bearer $cleanToken")
            .post(payload.toRequestBody(JSON_MEDIA))
            .build()

        val respPair = runCatching {
            http.newCall(req).execute().use { resp ->
                resp.code to (resp.body?.string().orEmpty())
            }
        }.getOrElse { err ->
            return QuotaResult.Error(err.message?.take(80) ?: err.javaClass.simpleName)
        }

        val parsed = parseGraphQlResponse(respPair.first, respPair.second)
        if (parsed is QuotaResult.Ok) {
            synchronized(cacheLock) {
                cachedOk = parsed
                cachedTokenHash = tokenHash
            }
        }
        return parsed
    }
}
