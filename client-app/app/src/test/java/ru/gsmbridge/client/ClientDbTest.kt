package ru.gsmbridge.client

import android.app.Application
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class ClientDbTest {

    private lateinit var ctx: Context
    private lateinit var db: ClientDb

    @Before
    fun setUp() {
        ctx = RuntimeEnvironment.getApplication()
        ctx.deleteDatabase("gsm_client.db")
    }

    @After
    fun tearDown() {
        if (::db.isInitialized) db.close()
        ctx.deleteDatabase("gsm_client.db")
    }

    @Test
    fun upgradeFromV2ToV3_preservesContactsAndProtectsLocalAndDeletedAcrossSync() {
        // Seed a realistic v2 schema without is_local or deleted_remote_contacts
        val v2 = object : SQLiteOpenHelper(ctx, "gsm_client.db", null, 2) {
            override fun onCreate(s: SQLiteDatabase) {
                s.execSQL(
                    """
                    CREATE TABLE calls (
                        call_id TEXT PRIMARY KEY,
                        direction TEXT NOT NULL,
                        sim_slot INTEGER NOT NULL,
                        remote_number TEXT NOT NULL,
                        contact_name TEXT,
                        status TEXT NOT NULL,
                        started_at INTEGER NOT NULL,
                        duration_sec INTEGER NOT NULL DEFAULT 0
                    )
                    """.trimIndent()
                )
                s.execSQL(
                    """
                    CREATE TABLE sms (
                        external_id TEXT PRIMARY KEY,
                        direction TEXT NOT NULL,
                        sim_slot INTEGER NOT NULL,
                        address TEXT NOT NULL,
                        body TEXT NOT NULL,
                        status TEXT NOT NULL,
                        is_read INTEGER NOT NULL DEFAULT 1,
                        ts INTEGER NOT NULL
                    )
                    """.trimIndent()
                )
                s.execSQL(
                    """
                    CREATE TABLE ussd (
                        request_id TEXT PRIMARY KEY,
                        sim_slot INTEGER NOT NULL,
                        code TEXT NOT NULL,
                        status TEXT NOT NULL,
                        response TEXT,
                        created_at INTEGER NOT NULL
                    )
                    """.trimIndent()
                )
                s.execSQL(
                    """
                    CREATE TABLE contacts (
                        contact_id TEXT NOT NULL,
                        phone_norm TEXT NOT NULL,
                        phone_display TEXT NOT NULL,
                        display_name TEXT NOT NULL,
                        PRIMARY KEY (contact_id, phone_norm)
                    )
                    """.trimIndent()
                )
                s.execSQL(
                    "INSERT INTO contacts (contact_id, phone_norm, phone_display, display_name) VALUES ('1', '+79991112233', '+7 999 111-22-33', 'Старое имя')"
                )
            }

            override fun onUpgrade(s: SQLiteDatabase, oldV: Int, newV: Int) {}
        }
        v2.writableDatabase.close()
        v2.close()

        // Trigger real v2 -> v3 upgrade
        db = ClientDb(ctx)
        assertEquals("Старое имя", db.lookupContactName("+79991112233"))

        // Add local contact sharing the same number -> local must win in lookupContactName cache
        db.addLocalContact("Моё имя", "+7 (999) 111-22-33")
        assertEquals("Моё имя", db.lookupContactName("89991112233"))

        // Sync remote contacts (id=1 stays, id=2 added) -> local contact must survive
        val remote = JSONArray()
            .put(JSONObject().put("contact_id", "1").put("phone_norm", "+79991112233").put("phone_display", "+79991112233").put("display_name", "С сервера"))
            .put(JSONObject().put("contact_id", "2").put("phone_norm", "+79994445566").put("phone_display", "+79994445566").put("display_name", "Иван"))
        db.replaceContacts(remote)

        val afterSync = db.searchContacts("").map { it.getString("contact_id") }
        assertTrue(afterSync.contains("1"))
        assertTrue(afterSync.contains("2"))
        assertTrue(afterSync.any { it.startsWith("local:") })
        assertEquals("Моё имя", db.lookupContactName("+79991112233"))

        // Delete remote id=2 -> re-sync must NOT resurrect it
        db.deleteContact("2")
        db.replaceContacts(remote)
        val afterDeleteSync = db.searchContacts("").map { it.getString("contact_id") }
        assertFalse(afterDeleteSync.contains("2"))
        assertTrue(afterDeleteSync.any { it.startsWith("local:") })
    }

    @Test
    fun upsertSms_deduplicatesLiveIncomingAgainstAndroidAndPreservesReadState() {
        db = ClientDb(ctx)
        val t0 = 1_766_000_000_000L
        db.upsertSms(
            JSONObject()
                .put("external_id", "live:abc")
                .put("direction", "incoming")
                .put("sim_slot", 0)
                .put("address", "900")
                .put("body", "Код 4821")
                .put("status", "received")
                .put("ts", t0),
            isRead = 0
        )
        assertEquals(1, db.countUnreadSms(0))

        db.markThreadRead(0, "900")
        assertEquals(0, db.countUnreadSms(0))

        // Canonical copy arrives from server sync marked unread -> must collapse to 1 row and keep read=1
        db.upsertSmsBatch(
            JSONArray().put(
                JSONObject()
                    .put("external_id", "android:99")
                    .put("direction", "incoming")
                    .put("sim_slot", 0)
                    .put("address", "900")
                    .put("body", "Код 4821")
                    .put("status", "received")
                    .put("is_read", false)
                    .put("ts", t0 + 5_000L)
            )
        )
        val thread = db.listSmsThread(0, "900")
        assertEquals(1, thread.size)
        assertEquals("android:99", thread[0].getString("external_id"))
        assertEquals(0, db.countUnreadSms(0))
    }

    @Test
    fun replaceContacts_partialSyncKeepsPreviousRemoteContacts() {
        db = ClientDb(ctx)
        val full = JSONArray()
            .put(JSONObject().put("contact_id", "1").put("phone_norm", "+79990000001").put("phone_display", "+79990000001").put("display_name", "Один"))
            .put(JSONObject().put("contact_id", "2").put("phone_norm", "+79990000002").put("phone_display", "+79990000002").put("display_name", "Два"))
        db.replaceContacts(full, isPartial = false)

        val partial = JSONArray()
            .put(JSONObject().put("contact_id", "2").put("phone_norm", "+79990000002").put("phone_display", "+79990000002").put("display_name", "Два обновл."))
            .put(JSONObject().put("contact_id", "3").put("phone_norm", "+79990000003").put("phone_display", "+79990000003").put("display_name", "Три"))
        db.replaceContacts(partial, isPartial = true)

        val ids = db.searchContacts("").map { it.getString("contact_id") }.toSet()
        assertEquals(setOf("1", "2", "3"), ids)
        assertEquals("Два обновл.", db.lookupContactName("+79990000002"))
    }

    @Test
    fun multiSimDbAndPrefs_trackFourSimsLegacyMigrationAndUnreadCounts() {
        ctx.getSharedPreferences("gsm_client_prefs", Context.MODE_PRIVATE).edit().clear().commit()
        val prefs = ClientPrefs(ctx)
        assertEquals(listOf(0), prefs.activeSimSlots)

        // Legacy dual-SIM install (sim1_carrier present before active_sim_slots existed)
        ctx.getSharedPreferences("gsm_client_prefs", Context.MODE_PRIVATE).edit()
            .putString("sim1_carrier", "MegaFon")
            .commit()
        assertEquals(listOf(0, 1), prefs.activeSimSlots)

        val telemetry = JSONObject().put(
            "sims",
            JSONArray()
                .put(JSONObject().put("sim_slot", 0).put("carrier_name", "MTS"))
                .put(JSONObject().put("sim_slot", 1).put("carrier_name", "MegaFon"))
                .put(JSONObject().put("sim_slot", 2).put("carrier_name", "Tele2"))
                .put(JSONObject().put("sim_slot", 3).put("carrier_name", "Yota"))
                .put(JSONObject().put("sim_slot", -1).put("carrier_name", "Bad"))
                .put(JSONObject().put("sim_slot", 4).put("carrier_name", "Bad2"))
        )
        prefs.updateFromTelemetry(telemetry)
        assertEquals(listOf(0, 1, 2, 3), prefs.activeSimSlots)
        assertEquals("Tele2", prefs.simCarrier(2))
        assertEquals("Yota", prefs.simCarrier(3))
        prefs.defaultSimSlot = 3
        assertEquals(3, prefs.defaultSimSlot)

        db = ClientDb(ctx)
        val t0 = 1_766_000_000_000L
        for (slot in listOf(0, 2, 3)) {
            db.upsertSms(
                JSONObject()
                    .put("external_id", "s:$slot")
                    .put("direction", "incoming")
                    .put("sim_slot", slot)
                    .put("address", "900")
                    .put("body", "msg $slot")
                    .put("status", "received")
                    .put("ts", t0 + slot),
                isRead = 0
            )
            db.upsertCall(
                JSONObject()
                    .put("call_id", "c:$slot")
                    .put("direction", "incoming")
                    .put("sim_slot", slot)
                    .put("remote_number", "+7999000000$slot")
                    .put("status", "ended")
                    .put("started_at", t0 + slot)
            )
        }
        assertEquals(listOf(0, 2, 3), db.listSmsSimSlots())
        assertEquals(listOf(0, 2, 3), db.listCallSimSlots())
        assertEquals(mapOf(0 to 1, 2 to 1, 3 to 1), db.countUnreadSmsBySlot())
        assertEquals(3, db.countUnreadSms(null))

        db.upsertSms(
            JSONObject()
                .put("external_id", "android:55")
                .put("direction", "incoming")
                .put("sim_slot", 2)
                .put("address", "900")
                .put("body", "canonical")
                .put("status", "received")
                .put("ts", t0 + 99),
            isRead = 0
        )
        val (readIds, maxTs) = db.markThreadRead(2, "900")
        assertEquals(listOf("android:55"), readIds)
        assertEquals(t0 + 99, maxTs)
        val (secondIds, secondMaxTs) = db.markThreadRead(2, "900")
        assertTrue(secondIds.isEmpty())
        assertEquals(0L, secondMaxTs)
    }

    @Test
    fun notifyUpdateAvailableIfNew_deduplicatesByReleaseAndTargets() {
        ctx.getSharedPreferences("gsm_client_prefs", Context.MODE_PRIVATE).edit().clear().commit()
        val prefs = ClientPrefs(ctx)
        assertTrue(AppUpdater.NOTIF_UPDATE_AVAILABLE != AppUpdater.NOTIF_UPDATE)
        AppUpdater.notifyUpdateAvailableIfNew(ctx, prefs, "v1.0.2", clientNew = true, serverNew = false)
        assertEquals("v1.0.2:true:false", prefs.lastNotifiedUpdateKey)
        // Calling again with identical args is a no-op; adding serverNew updates the key
        AppUpdater.notifyUpdateAvailableIfNew(ctx, prefs, "v1.0.2", clientNew = true, serverNew = false)
        assertEquals("v1.0.2:true:false", prefs.lastNotifiedUpdateKey)
        AppUpdater.notifyUpdateAvailableIfNew(ctx, prefs, "v1.0.2", clientNew = true, serverNew = true)
        assertEquals("v1.0.2:true:true", prefs.lastNotifiedUpdateKey)
    }

    @Test
    fun contactCache_isSharedAcrossInstancesAndReflectsEditAndServerDedup() {
        db = ClientDb(ctx)
        val otherDb = ClientDb(ctx)
        try {
            // Prime cache on second instance while DB is empty
            assertEquals(null, otherDb.lookupContactName("+79995556677"))

            db.addLocalContact("Алексей", "+79995556677")
            // Second instance must see the new contact immediately (shared companion cache)
            assertEquals("Алексей", otherDb.lookupContactName("8 (999) 555-66-77"))

            val found = db.lookupContact("89995556677")
            assertTrue(found != null)
            val localId = found!!.getString("contact_id")
            db.updateContactName(localId, "Алексей Работа")
            assertEquals("Алексей Работа", otherDb.lookupContactName("+79995556677"))

            // History call row with stale contact_name should display the updated contact name
            db.upsertCall(
                JSONObject()
                    .put("call_id", "h:1")
                    .put("direction", "incoming")
                    .put("sim_slot", 0)
                    .put("remote_number", "+79995556677")
                    .put("contact_name", "Старое")
                    .put("status", "ended")
                    .put("started_at", 1_766_000_000_000L)
            )
            assertEquals("Алексей Работа", db.listCallsFiltered().first().getString("contact_name"))

            // Server echoes the saved contact back -> local:* row is replaced without duplicates
            db.replaceContacts(
                JSONArray().put(
                    JSONObject()
                        .put("contact_id", "42")
                        .put("phone_norm", "+79995556677")
                        .put("phone_display", "+79995556677")
                        .put("display_name", "Алексей Работа")
                ),
                isPartial = true
            )
            val matches = db.searchContacts("9995556677")
            assertEquals(1, matches.size)
            assertEquals("42", matches[0].getString("contact_id"))
        } finally {
            otherDb.close()
        }
    }

    @Test
    fun lookupContact_usesCacheAcrossLocalOverridesAndDeletes() {
        db = ClientDb(ctx)
        assertEquals(null, db.lookupContact("+79998887766"))

        db.replaceContacts(
            JSONArray().put(
                JSONObject()
                    .put("contact_id", "remote-7")
                    .put("phone_norm", "+79998887766")
                    .put("phone_display", "+7 999 888-77-66")
                    .put("display_name", "Удалённый")
            )
        )
        val remoteHit = db.lookupContact("8 (999) 888-77-66")
        assertEquals("remote-7", remoteHit?.getString("contact_id"))
        assertEquals("Удалённый", remoteHit?.getString("display_name"))
        assertEquals("+7 999 888-77-66", remoteHit?.getString("phone_display"))

        db.addLocalContact("Локальный", "+79998887766")
        val localHit = db.lookupContact("+79998887766")
        assertTrue(localHit?.getString("contact_id")?.startsWith("local:") == true)
        assertEquals("Локальный", localHit?.getString("display_name"))

        // Deleting local override restores remote entry in cache
        db.deleteContact(localHit!!.getString("contact_id"))
        val restored = db.lookupContact("+79998887766")
        assertEquals("remote-7", restored?.getString("contact_id"))
        assertEquals("Удалённый", restored?.getString("display_name"))

        // Deleting remote leaves cache returning null
        db.deleteContact("remote-7")
        assertEquals(null, db.lookupContact("+79998887766"))
    }

    @Test
    fun smsNormalization_and_listSmsThreads_mergeFormattedNumbersAndCountUnread() {
        db = ClientDb(ctx)
        val t0 = 1_766_000_000_000L
        // Two messages for the same phone number with different formatting
        db.upsertSms(
            JSONObject()
                .put("external_id", "m:1")
                .put("direction", "incoming")
                .put("sim_slot", 0)
                .put("address", "+7 (999) 111-22-33")
                .put("body", "Привет")
                .put("status", "received")
                .put("ts", t0),
            isRead = 0
        )
        db.upsertSms(
            JSONObject()
                .put("external_id", "m:2")
                .put("direction", "incoming")
                .put("sim_slot", 0)
                .put("address", "+79991112233")
                .put("body", "Как дела?")
                .put("status", "received")
                .put("ts", t0 + 5_000L),
            isRead = 0
        )
        // Alphanumeric sender must stay untouched
        db.upsertSms(
            JSONObject()
                .put("external_id", "m:3")
                .put("direction", "incoming")
                .put("sim_slot", 0)
                .put("address", " T-Bank ")
                .put("body", "Код 1234")
                .put("status", "received")
                .put("ts", t0 + 10_000L),
            isRead = 1
        )

        val threads = db.listSmsThreads(0)
        assertEquals(2, threads.size)
        // Newest thread first: T-Bank (0 unread), then +79991112233 (2 unread, latest body "Как дела?")
        assertEquals("T-Bank", threads[0].getString("address"))
        assertEquals(0, threads[0].getInt("unread_count"))
        assertEquals("+79991112233", threads[1].getString("address"))
        assertEquals("Как дела?", threads[1].getString("last_body"))
        assertEquals(2, threads[1].getInt("unread_count"))

        // Querying, marking read, and deleting with formatted address all hit the normalized thread
        assertEquals(2, db.listSmsThread(0, "+7 (999) 111-22-33").size)
        db.markThreadRead(0, "+7 (999) 111-22-33")
        assertEquals(0, db.countUnreadSms(0))
        db.deleteSmsThread(0, "+7 (999) 111-22-33")
        assertEquals(0, db.listSmsThread(0, "+79991112233").size)
        assertEquals(1, db.listSmsThreads(0).size)
    }

    @Test
    fun replaceContacts_dropsLocalPlaceholderByTenDigitTailAndName() {
        db = ClientDb(ctx)
        db.addLocalContact("Мария", "+7 (999) 777-88-99")
        db.replaceContacts(
            JSONArray().put(
                JSONObject()
                    .put("contact_id", "remote-99")
                    .put("phone_norm", "89997778899")
                    .put("phone_display", "8 999 777-88-99")
                    .put("display_name", "Мария")
            ),
            isPartial = true
        )
        val rows = db.searchContacts("Мария")
        assertEquals(1, rows.size)
        assertEquals("remote-99", rows[0].getString("contact_id"))
    }

    @Test
    fun listSmsThread_returnsNewest200InChronologicalOrder() {
        db = ClientDb(ctx)
        val t0 = 1_766_000_000_000L
        val arr = JSONArray()
        for (i in 1..210) {
            arr.put(
                JSONObject()
                    .put("external_id", "android:$i")
                    .put("direction", "incoming")
                    .put("sim_slot", 0)
                    .put("address", "+79991112233")
                    .put("body", "msg-$i")
                    .put("status", "received")
                    .put("ts", t0 + i * 1_000L)
            )
        }
        db.upsertSmsBatch(arr)
        val rows = db.listSmsThread(0, "89991112233", limit = 200)
        assertEquals(200, rows.size)
        assertEquals("msg-11", rows.first().getString("body"))
        assertEquals("msg-210", rows.last().getString("body"))
    }

    @Test
    fun listSmsThreads_mergesPlus7And8AndAlphaCase() {
        db = ClientDb(ctx)
        val t0 = 1_766_000_000_000L
        db.upsertSms(
            JSONObject()
                .put("external_id", "a:1")
                .put("direction", "incoming")
                .put("sim_slot", 0)
                .put("address", "89991234567")
                .put("body", "first")
                .put("ts", t0),
            isRead = 0
        )
        db.upsertSms(
            JSONObject()
                .put("external_id", "a:2")
                .put("direction", "outgoing")
                .put("sim_slot", 0)
                .put("address", "+79991234567")
                .put("body", "second")
                .put("ts", t0 + 2_000L),
            isRead = 1
        )
        db.upsertSms(
            JSONObject()
                .put("external_id", "b:1")
                .put("direction", "incoming")
                .put("sim_slot", 0)
                .put("address", "MTS")
                .put("body", "one")
                .put("ts", t0 + 3_000L),
            isRead = 0
        )
        db.upsertSms(
            JSONObject()
                .put("external_id", "b:2")
                .put("direction", "incoming")
                .put("sim_slot", 0)
                .put("address", "mts")
                .put("body", "two")
                .put("ts", t0 + 4_000L),
            isRead = 0
        )
        val threads = db.listSmsThreads(0)
        assertEquals(2, threads.size)
        assertEquals("two", threads[0].getString("last_body"))
        assertEquals(2, threads[0].getInt("unread_count"))
        assertEquals("+79991234567", threads[1].getString("address"))
        assertEquals("second", threads[1].getString("last_body"))
        assertEquals(1, threads[1].getInt("unread_count"))
    }

    @Test
    fun upsertSms_symmetricDedupBlocksLateLiveAfterAndroidAndPropagatesRead() {
        db = ClientDb(ctx)
        val t0 = 1_766_000_000_000L
        assertTrue(
            db.upsertSms(
                JSONObject()
                    .put("external_id", "android:501")
                    .put("direction", "incoming")
                    .put("sim_slot", 0)
                    .put("address", "900")
                    .put("body", "Код 1234")
                    .put("ts", t0),
                isRead = 0
            )
        )
        // Late live:* event for same SMS must be ignored and not notify again
        assertFalse(
            db.upsertSms(
                JSONObject()
                    .put("external_id", "live:dup501")
                    .put("direction", "incoming")
                    .put("sim_slot", 0)
                    .put("address", "900")
                    .put("body", "Код 1234")
                    .put("ts", t0 + 3_000L),
                isRead = 0
            )
        )
        assertEquals(1, db.listSmsThread(0, "900").size)
        assertEquals(1, db.countUnreadSms(0))

        // Sync marks the existing android:501 as read -> must propagate 0 -> 1
        assertFalse(
            db.upsertSms(
                JSONObject()
                    .put("external_id", "android:501")
                    .put("direction", "incoming")
                    .put("sim_slot", 0)
                    .put("address", "900")
                    .put("body", "Код 1234")
                    .put("ts", t0),
                isRead = 1
            )
        )
        assertEquals(0, db.countUnreadSms(0))
    }

    @Test
    fun tombstonesAndCallDedup_preventDuplicatesAndSyncResurrection() {
        db = ClientDb(ctx)
        val t0 = 1_766_000_000_000L
        db.upsertCall(
            JSONObject()
                .put("call_id", "uuid-live-1")
                .put("direction", "outgoing")
                .put("sim_slot", 0)
                .put("remote_number", "+79991112233")
                .put("status", "ended")
                .put("started_at", t0)
                .put("duration_sec", 20)
        )
        db.upsertCall(
            JSONObject()
                .put("call_id", "android:77")
                .put("direction", "outgoing")
                .put("sim_slot", 0)
                .put("remote_number", "89991112233")
                .put("status", "ended")
                .put("started_at", t0 + 3_000L)
                .put("duration_sec", 20)
        )
        val calls = db.listCallsFiltered()
        assertEquals(1, calls.size)
        assertEquals("android:77", calls[0].getString("call_id"))

        // Deleting android:77 tombstones it so re-sync won't resurrect it
        db.deleteCall("android:77")
        db.upsertCall(
            JSONObject()
                .put("call_id", "android:77")
                .put("direction", "outgoing")
                .put("sim_slot", 0)
                .put("remote_number", "89991112233")
                .put("status", "ended")
                .put("started_at", t0 + 3_000L)
        )
        assertEquals(0, db.listCallsFiltered().size)

        // Same tombstone guarantee for SMS
        db.upsertSms(
            JSONObject()
                .put("external_id", "android:88")
                .put("direction", "incoming")
                .put("sim_slot", 0)
                .put("address", "900")
                .put("body", "delete me")
                .put("ts", t0),
            isRead = 1
        )
        db.deleteSms("android:88")
        assertFalse(
            db.upsertSms(
                JSONObject()
                    .put("external_id", "android:88")
                    .put("direction", "incoming")
                    .put("sim_slot", 0)
                    .put("address", "900")
                    .put("body", "delete me")
                    .put("ts", t0),
                isRead = 1
            )
        )
        assertEquals(0, db.listSmsThread(0, "900").size)
    }

    @Test
    fun searchContacts_handlesCyrillicCase8VsPlus7ShortCodesAndEmptyFullSync() {
        db = ClientDb(ctx)
        db.replaceContacts(
            JSONArray()
                .put(JSONObject().put("contact_id", "1").put("phone_norm", "+79991112233").put("phone_display", "+7 999 111-22-33").put("display_name", "Иван Петров"))
                .put(JSONObject().put("contact_id", "2").put("phone_norm", "900").put("phone_display", "900").put("display_name", "Сбербанк"))
                .put(JSONObject().put("contact_id", "3").put("phone_norm", "+79990001122").put("phone_display", "+79990001122").put("display_name", "   ")),
            isPartial = false
        )
        assertEquals(1, db.searchContacts("иван").size)
        assertEquals(1, db.searchContacts("89991112233").size)
        assertEquals("Сбербанк", db.lookupContactName("900"))
        assertEquals(null, db.lookupContactName("+79990001122"))

        db.addLocalContact("Локальный", "+79995554433")
        // Empty full sync clears remote contacts while preserving local ones
        db.replaceContacts(JSONArray(), isPartial = false)
        val remaining = db.searchContacts("")
        assertEquals(1, remaining.size)
        assertEquals("Локальный", remaining[0].getString("display_name"))
    }

    @Test
    fun clientPrefs_mergeRemoteBackupProfiles_preservesUserDisabledFlag() {
        ctx.getSharedPreferences("gsm_client_prefs", Context.MODE_PRIVATE).edit().clear().commit()
        val prefs = ClientPrefs(ctx)
        val p2p = ru.gsmbridge.shared.TransportProfile(id = "p2p", type = "p2p", enabled = true, priority = 0, addr = "100.64.1.2:8765", e2eKey = "k1")
        val mqttDisabled = ru.gsmbridge.shared.TransportProfile(id = "mqtt", type = "mqtt", enabled = false, priority = 1, e2eKey = "old-k")
        prefs.saveTransportProfiles(listOf(p2p, mqttDisabled))

        val remote = JSONArray().put(
            ru.gsmbridge.shared.TransportProfile(
                id = "mqtt", type = "mqtt", enabled = true, priority = 1, e2eKey = "fresh-k", mqttBrokerUrl = "wss://my.broker/mqtt"
            ).toJson(includeServerSecrets = false)
        )
        prefs.mergeRemoteBackupProfiles(remote, "fresh-k")
        val mqtt = prefs.getTransportProfiles().first { it.type == "mqtt" }
        assertFalse("User-disabled backup must stay disabled", mqtt.enabled)
        assertEquals("fresh-k", mqtt.e2eKey)
        assertEquals("wss://my.broker/mqtt", mqtt.mqttBrokerUrl)
    }

    @Test
    fun replaceContacts_unTombstonesDeletedRemoteWhenUserReAddsByPhone() {
        db = ClientDb(ctx)
        val remote = JSONArray().put(
            JSONObject()
                .put("contact_id", "42")
                .put("phone_norm", "+79991112233")
                .put("phone_display", "+7 999 111-22-33")
                .put("display_name", "Олег")
        )
        db.replaceContacts(remote, isPartial = false)
        db.deleteContact("42")
        // Re-sync still suppresses deleted contact
        db.replaceContacts(remote, isPartial = false)
        assertTrue(db.searchContacts("Олег").isEmpty())

        // User explicitly re-creates the contact manually -> next sync must un-tombstone id=42 and replace local:*
        db.addLocalContact("Олег", "8 (999) 111-22-33")
        db.replaceContacts(remote, isPartial = true)
        val found = db.searchContacts("Олег")
        assertEquals(1, found.size)
        assertEquals("42", found[0].getString("contact_id"))
    }

    @Test
    fun pendingSmsReadQueue_mergesAndDeletesCleanly() {
        db = ClientDb(ctx)
        db.enqueuePendingSmsRead(listOf("android:10", "android:11"), simSlot = 0, address = "+7 (999) 111-22-33", upToTs = 1000L)
        db.enqueuePendingSmsRead(listOf("android:11", "android:12"), simSlot = 0, address = "89991112233", upToTs = 2000L)
        val items = db.listPendingSmsReads()
        assertEquals(1, items.size)
        assertEquals(listOf("android:10", "android:11", "android:12"), items[0].ids)
        assertEquals(2000L, items[0].upToTs)
        // Deleting with an older upToTs must preserve the newer queued read
        db.deletePendingSmsRead(items[0].simSlot, items[0].threadKey, upToTs = 1000L)
        assertEquals(1, db.listPendingSmsReads().size)
        db.deletePendingSmsRead(items[0].simSlot, items[0].threadKey, upToTs = 2000L)
        assertTrue(db.listPendingSmsReads().isEmpty())
    }

    @Test
    fun upgradeFromV3ToV6_backfillsThreadKeyAndCreatesUnreadPartialIndex() {
        val v3 = object : SQLiteOpenHelper(ctx, "gsm_client.db", null, 3) {
            override fun onCreate(s: SQLiteDatabase) {
                s.execSQL(
                    """
                    CREATE TABLE calls (
                        call_id TEXT PRIMARY KEY, direction TEXT NOT NULL, sim_slot INTEGER NOT NULL,
                        remote_number TEXT NOT NULL, contact_name TEXT, status TEXT NOT NULL,
                        started_at INTEGER NOT NULL, duration_sec INTEGER NOT NULL DEFAULT 0
                    )
                    """.trimIndent()
                )
                s.execSQL(
                    """
                    CREATE TABLE sms (
                        external_id TEXT PRIMARY KEY, direction TEXT NOT NULL, sim_slot INTEGER NOT NULL,
                        address TEXT NOT NULL, body TEXT NOT NULL, status TEXT NOT NULL,
                        is_read INTEGER NOT NULL DEFAULT 1, ts INTEGER NOT NULL
                    )
                    """.trimIndent()
                )
                s.execSQL("CREATE INDEX idx_sms_sim_addr_ts ON sms(sim_slot, address, ts DESC)")
                s.execSQL(
                    """
                    CREATE TABLE ussd (
                        request_id TEXT PRIMARY KEY, sim_slot INTEGER NOT NULL, code TEXT NOT NULL,
                        status TEXT NOT NULL, response TEXT, created_at INTEGER NOT NULL
                    )
                    """.trimIndent()
                )
                s.execSQL(
                    """
                    CREATE TABLE contacts (
                        contact_id TEXT NOT NULL, phone_norm TEXT NOT NULL, phone_display TEXT NOT NULL,
                        display_name TEXT NOT NULL, is_local INTEGER NOT NULL DEFAULT 0,
                        PRIMARY KEY (contact_id, phone_norm)
                    )
                    """.trimIndent()
                )
                s.execSQL("CREATE TABLE deleted_remote_contacts (contact_id TEXT PRIMARY KEY)")
                s.execSQL(
                    "INSERT INTO sms (external_id, direction, sim_slot, address, body, status, is_read, ts) VALUES ('android:1', 'incoming', 0, '+7 (999) 111-22-33', 'hello', 'received', 0, 1766000000000)"
                )
            }

            override fun onUpgrade(s: SQLiteDatabase, oldV: Int, newV: Int) {}
        }
        v3.writableDatabase.close()
        v3.close()

        db = ClientDb(ctx)
        assertEquals(1, db.countUnreadSms(0))
        val threads = db.listSmsThreads(0)
        assertEquals(1, threads.size)
        assertEquals("9991112233", threads[0].getString("thread_key"))

        val indexes = mutableSetOf<String>()
        db.readableDatabase.rawQuery("SELECT name FROM sqlite_master WHERE type='index'", null).use { c ->
            while (c.moveToNext()) indexes.add(c.getString(0))
        }
        assertTrue(indexes.contains("idx_sms_unread"))
        assertFalse(indexes.contains("idx_sms_sim_addr_ts"))
    }

    @Test
    fun clientPrefs_clearsLegacyRelayPhoneTokensAndPersistsClientInstanceId() {
        val rawSp = ctx.getSharedPreferences("gsm_client_prefs", Context.MODE_PRIVATE)
        rawSp.edit()
            .clear()
            .putString("cf_phone_token", "legacy-cf-secret")
            .putString("vps_phone_token", "legacy-vps-secret")
            .commit()
        val prefs = ClientPrefs(ctx)
        prefs.clearLegacyRelayPhoneTokens()
        assertFalse(rawSp.contains("cf_phone_token"))
        assertFalse(rawSp.contains("vps_phone_token"))
        val cid1 = prefs.clientInstanceId
        val cid2 = prefs.clientInstanceId
        assertEquals(12, cid1.length)
        assertEquals(cid1, cid2)
    }

    @Test
    fun clientPrefs_ringingFlagsCfAccountIdAndMonthlyTurnUsageRollover() {
        ctx.getSharedPreferences("gsm_client_prefs", Context.MODE_PRIVATE).edit().clear().commit()
        val prefs = ClientPrefs(ctx)
        assertTrue(prefs.callSoundEnabled)
        assertTrue(prefs.callVibrateEnabled)
        assertEquals("", prefs.cfAccountId)

        prefs.callSoundEnabled = false
        prefs.callVibrateEnabled = false
        prefs.cfAccountId = " acct-123 "
        assertFalse(prefs.callSoundEnabled)
        assertFalse(prefs.callVibrateEnabled)
        assertEquals("acct-123", prefs.cfAccountId)

        val tz = java.util.TimeZone.getDefault()
        fun localMs(y: Int, m1: Int, d: Int): Long = java.util.Calendar.getInstance(tz).apply {
            clear()
            set(y, m1 - 1, d, 12, 0, 0)
        }.timeInMillis

        val march10 = localMs(2026, 3, 10)
        val march14 = localMs(2026, 3, 14)
        val march15 = localMs(2026, 3, 15)

        assertEquals(0L, prefs.getTurnCycleBytes("turn1", resetDayOfMonth = 15, nowMs = march10))
        assertEquals(1_000L, prefs.addTurnCycleBytes("turn1", 15, 1_000L, nowMs = march10))
        assertEquals(2_500L, prefs.addTurnCycleBytes("turn1", 15, 1_500L, nowMs = march14))
        assertEquals(2_500L, prefs.getTurnCycleBytes("turn1", 15, nowMs = march14))

        // Cycle rolls over automatically on March 15
        assertEquals(0L, prefs.getTurnCycleBytes("turn1", 15, nowMs = march15))
        assertEquals(500L, prefs.addTurnCycleBytes("turn1", 15, 500L, nowMs = march15))
        prefs.resetTurnCycleBytes("turn1", 15, nowMs = march15)
        assertEquals(0L, prefs.getTurnCycleBytes("turn1", 15, nowMs = march15))
    }

    @Test
    fun clientDb_batchDeleteAndMarkReadHelpersAreTransactionalAndTombstone() {
        db = ClientDb(ctx)
        val t0 = 1_766_000_000_000L
        db.upsertSms(JSONObject().put("external_id", "android:1").put("direction", "incoming").put("sim_slot", 0).put("address", "900").put("body", "a").put("ts", t0), isRead = 0)
        db.upsertSms(JSONObject().put("external_id", "android:2").put("direction", "incoming").put("sim_slot", 0).put("address", "+79991112233").put("body", "b").put("ts", t0 + 1_000L), isRead = 0)
        db.upsertSms(JSONObject().put("external_id", "android:3").put("direction", "incoming").put("sim_slot", 0).put("address", "MTS").put("body", "c").put("ts", t0 + 2_000L), isRead = 0)

        val readRes = db.markSmsThreadsReadBatch(listOf(0 to "900", 0 to "+79991112233"))
        assertEquals(2, readRes.size)
        assertEquals(1, db.countUnreadSms(0))

        db.deleteSmsThreadsBatch(listOf(0 to "900", 0 to "MTS"))
        assertEquals(1, db.listSmsThreads(0).size)
        // Tombstoned android:1 must not resurrect
        assertFalse(db.upsertSms(JSONObject().put("external_id", "android:1").put("direction", "incoming").put("sim_slot", 0).put("address", "900").put("body", "a").put("ts", t0), isRead = 1))

        db.upsertCall(JSONObject().put("call_id", "android:c1").put("direction", "incoming").put("sim_slot", 0).put("remote_number", "+79990001111").put("status", "ended").put("started_at", t0))
        db.upsertCall(JSONObject().put("call_id", "android:c2").put("direction", "outgoing").put("sim_slot", 0).put("remote_number", "+79990002222").put("status", "ended").put("started_at", t0 + 1_000L))
        db.deleteCallsBatch(listOf("android:c1", "android:c2"))
        assertTrue(db.listCallsFiltered().isEmpty())

        db.replaceContacts(
            JSONArray()
                .put(JSONObject().put("contact_id", "10").put("phone_norm", "+79990000010").put("phone_display", "+79990000010").put("display_name", "Alice"))
                .put(JSONObject().put("contact_id", "11").put("phone_norm", "+79990000011").put("phone_display", "+79990000011").put("display_name", "Bob"))
        )
        db.deleteContactsBatch(listOf("10", "11"))
        assertTrue(db.searchContacts("").isEmpty())
        assertEquals(null, db.lookupContactName("+79990000010"))
    }

    @Test
    fun transportProfiles_areImmediatelyVisibleAcrossClientPrefsInstances() {
        ctx.getSharedPreferences("gsm_client_prefs", Context.MODE_PRIVATE).edit().clear().commit()
        val uiPrefs = ClientPrefs(ctx)
        val svcPrefs = ClientPrefs(ctx)
        val p2p = ru.gsmbridge.shared.TransportProfile(id = "p2p", type = "p2p", enabled = true, priority = 0, addr = "100.81.85.11:8765", e2eKey = "k1")
        val cf = ru.gsmbridge.shared.TransportProfile(id = "cf", type = "cf", enabled = true, priority = 1, addr = "https://w.workers.dev", relayClientToken = "c1", e2eKey = "k1")
        val mqtt = ru.gsmbridge.shared.TransportProfile(id = "mqtt", type = "mqtt", enabled = false, priority = 2, e2eKey = "k1")
        uiPrefs.saveTransportProfiles(listOf(p2p, cf, mqtt))
        assertEquals(listOf(true, true, false), uiPrefs.getTransportProfiles().map { it.enabled })

        // Service disables p2p and enables mqtt; UI instance must see updated state immediately without stale cache.
        svcPrefs.saveTransportProfiles(listOf(p2p.copy(enabled = false), cf, mqtt.copy(enabled = true)))
        assertEquals(listOf(false, true, true), uiPrefs.getTransportProfiles().map { it.enabled })
    }
}
