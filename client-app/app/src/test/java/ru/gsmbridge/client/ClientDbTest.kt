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
}
