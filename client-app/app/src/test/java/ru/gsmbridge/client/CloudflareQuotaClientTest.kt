package ru.gsmbridge.client

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Calendar
import java.util.TimeZone

class CloudflareQuotaClientTest {

    @Test
    fun parseGraphQlResponse_parsesValidBytesIncludingLargeLongValues() {
        val body = """
            {
              "data": {
                "viewer": {
                  "accounts": [
                    {
                      "callsTurnUsageAdaptiveGroups": [
                        { "sum": { "egressBytes": 123456789012 } }
                      ]
                    }
                  ]
                }
              },
              "errors": null
            }
        """.trimIndent()
        val res = CloudflareQuotaClient.parseGraphQlResponse(200, body, nowMs = 999_000L)
        assertTrue(res is CloudflareQuotaClient.QuotaResult.Ok)
        val ok = res as CloudflareQuotaClient.QuotaResult.Ok
        assertEquals(123_456_789_012L, ok.usedBytes)
        assertEquals(CloudflareQuotaClient.CF_FREE_TIER_BYTES, ok.limitBytes)
        assertEquals(999_000L, ok.fetchedAtMs)
    }

    @Test
    fun parseGraphQlResponse_emptyGroupsReturnsZeroBytes() {
        val body = """
            {
              "data": {
                "viewer": {
                  "accounts": [
                    { "callsTurnUsageAdaptiveGroups": [] }
                  ]
                }
              }
            }
        """.trimIndent()
        val res = CloudflareQuotaClient.parseGraphQlResponse(200, body, nowMs = 500L)
        assertEquals(
            CloudflareQuotaClient.QuotaResult.Ok(0L, CloudflareQuotaClient.CF_FREE_TIER_BYTES, 500L),
            res
        )
    }

    @Test
    fun parseGraphQlResponse_detectsPermissionErrorsAndHttp401Or403() {
        val permErrBody = """
            {
              "data": null,
              "errors": [
                {
                  "message": "does not have permission to access callsTurnUsageAdaptiveGroups",
                  "extensions": { "code": "authz" }
                }
              ]
            }
        """.trimIndent()
        assertEquals(
            CloudflareQuotaClient.QuotaResult.MissingPermission,
            CloudflareQuotaClient.parseGraphQlResponse(200, permErrBody)
        )
        assertEquals(
            CloudflareQuotaClient.QuotaResult.MissingPermission,
            CloudflareQuotaClient.parseGraphQlResponse(403, """{"errors":[{"message":"Forbidden"}]}""")
        )
        assertEquals(
            CloudflareQuotaClient.QuotaResult.MissingPermission,
            CloudflareQuotaClient.parseGraphQlResponse(401, "Unauthorized")
        )
    }

    @Test
    fun parseGraphQlResponse_returnsErrorForOtherFailures() {
        val err = CloudflareQuotaClient.parseGraphQlResponse(
            200,
            """{"data":null,"errors":[{"message":"rate limit exceeded"}]}"""
        )
        assertTrue(err is CloudflareQuotaClient.QuotaResult.Error)
        assertEquals("rate limit exceeded", (err as CloudflareQuotaClient.QuotaResult.Error).detail)

        val http502 = CloudflareQuotaClient.parseGraphQlResponse(502, "Bad Gateway")
        assertEquals(CloudflareQuotaClient.QuotaResult.Error("HTTP 502"), http502)
    }

    @Test
    fun utcMonthDateRange_formatsFirstOfMonthToTodayInUtc() {
        val ts = Calendar.getInstance(TimeZone.getTimeZone("UTC")).apply {
            clear()
            set(2026, Calendar.MARCH, 7, 23, 50, 0)
        }.timeInMillis
        assertEquals(
            "2026-03-01T00:00:00Z" to "2026-03-07T23:59:59Z",
            CloudflareQuotaClient.utcMonthDateRange(ts)
        )
    }
}
