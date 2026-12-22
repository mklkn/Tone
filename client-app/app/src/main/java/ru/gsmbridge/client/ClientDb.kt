package ru.gsmbridge.client

import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

class ClientDb(context: Context) : SQLiteOpenHelper(context, "gsm_client.db", null, 3) {

    companion object {
        private data class CachedContact(
            val contactId: String,
            val phoneNorm: String,
            val phoneDisplay: String,
            val displayName: String,
            val isLocal: Int
        ) {
            fun toJson(): JSONObject = JSONObject().apply {
                put("contact_id", contactId)
                put("phone_norm", phoneNorm)
                put("phone_display", phoneDisplay)
                put("display_name", displayName)
                put("is_local", isLocal)
            }
        }

        // Shared across all ClientDb instances in the process so edits in MainActivity are immediately visible in ClientService.
        private val cacheLock = Any()
        @Volatile private var contactTailCache: Map<String, CachedContact>? = null
        internal fun invalidateContactCache() {
            synchronized(cacheLock) { contactTailCache = null }
        }
    }

    override fun onConfigure(db: SQLiteDatabase) {
        super.onConfigure(db)
        db.enableWriteAheadLogging()
    }

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("""
            CREATE TABLE IF NOT EXISTS calls (
                call_id TEXT PRIMARY KEY,
                direction TEXT NOT NULL,
                sim_slot INTEGER NOT NULL,
                remote_number TEXT NOT NULL,
                contact_name TEXT,
                status TEXT NOT NULL,
                started_at INTEGER NOT NULL,
                duration_sec INTEGER NOT NULL DEFAULT 0
            )
        """.trimIndent())
        db.execSQL("""
            CREATE TABLE IF NOT EXISTS sms (
                external_id TEXT PRIMARY KEY,
                direction TEXT NOT NULL,
                sim_slot INTEGER NOT NULL,
                address TEXT NOT NULL,
                body TEXT NOT NULL,
                status TEXT NOT NULL,
                is_read INTEGER NOT NULL DEFAULT 1,
                ts INTEGER NOT NULL
            )
        """.trimIndent())
        db.execSQL("""
            CREATE TABLE IF NOT EXISTS ussd (
                request_id TEXT PRIMARY KEY,
                sim_slot INTEGER NOT NULL,
                code TEXT NOT NULL,
                status TEXT NOT NULL,
                response TEXT,
                created_at INTEGER NOT NULL
            )
        """.trimIndent())
        db.execSQL("""
            CREATE TABLE IF NOT EXISTS contacts (
                contact_id TEXT NOT NULL,
                phone_norm TEXT NOT NULL,
                phone_display TEXT NOT NULL,
                display_name TEXT NOT NULL,
                is_local INTEGER NOT NULL DEFAULT 0,
                PRIMARY KEY (contact_id, phone_norm)
            )
        """.trimIndent())
        db.execSQL("CREATE TABLE IF NOT EXISTS deleted_remote_contacts (contact_id TEXT PRIMARY KEY)")
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_sms_sim_addr_ts ON sms(sim_slot, address, ts DESC)")
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_calls_started ON calls(started_at DESC)")
        invalidateContactCache()
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        if (oldVersion < 2) {
            runCatching { db.execSQL("ALTER TABLE sms ADD COLUMN is_read INTEGER NOT NULL DEFAULT 1") }
            db.execSQL("CREATE INDEX IF NOT EXISTS idx_sms_sim_addr_ts ON sms(sim_slot, address, ts DESC)")
            db.execSQL("CREATE INDEX IF NOT EXISTS idx_calls_started ON calls(started_at DESC)")
        }
        if (oldVersion < 3) {
            runCatching { db.execSQL("ALTER TABLE contacts ADD COLUMN is_local INTEGER NOT NULL DEFAULT 0") }
            db.execSQL("CREATE TABLE IF NOT EXISTS deleted_remote_contacts (contact_id TEXT PRIMARY KEY)")
        }
        invalidateContactCache()
    }

    fun upsertCalls(items: JSONArray) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            for (i in 0 until items.length()) {
                val o = items.optJSONObject(i) ?: continue
                upsertCall(db, o)
            }
            db.setTransactionSuccessful()
        } finally { db.endTransaction() }
    }

    fun upsertCall(o: JSONObject) = upsertCall(writableDatabase, o)

    private fun upsertCall(db: SQLiteDatabase, o: JSONObject) {
        val id = o.optString("call_id").ifBlank { return }
        val cv = ContentValues().apply {
            put("call_id", id)
            put("direction", o.optString("direction", "incoming"))
            put("sim_slot", o.optInt("sim_slot", 0))
            put("remote_number", o.optString("remote_number", ""))
            put("contact_name", if (o.isNull("contact_name")) null else o.optString("contact_name"))
            put("status", o.optString("status", "ended"))
            put("started_at", o.optLong("started_at", System.currentTimeMillis()))
            put("duration_sec", o.optInt("duration_sec", 0))
        }
        db.insertWithOnConflict("calls", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
    }

    fun listCallsFiltered(simSlot: Int? = null, missedOnly: Boolean = false, limit: Int = 120): List<JSONObject> {
        val clauses = mutableListOf("1=1")
        val args = mutableListOf<String>()
        if (simSlot != null) {
            clauses.add("sim_slot = ?")
            args.add(simSlot.toString())
        }
        if (missedOnly) clauses.add("status IN ('missed','rejected')")
        args.add(limit.toString())
        val rows = queryJson(
            "SELECT * FROM calls WHERE ${clauses.joinToString(" AND ")} ORDER BY started_at DESC LIMIT ?",
            args.toTypedArray()
        )
        for (r in rows) {
            val found = lookupContactName(r.optString("remote_number"))
            if (found != null) {
                r.put("contact_name", found)
            } else if (ClientLogic.optCleanString(r, "contact_name") == null) {
                r.remove("contact_name")
            }
        }
        return rows
    }

    fun upsertSmsBatch(items: JSONArray) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            for (i in 0 until items.length()) {
                val o = items.optJSONObject(i) ?: continue
                upsertSms(db, o, defaultRead = if (o.optBoolean("is_read", true)) 1 else 0)
            }
            db.setTransactionSuccessful()
        } finally { db.endTransaction() }
    }

    fun upsertSms(o: JSONObject, isRead: Int = 1) = upsertSms(writableDatabase, o, isRead)

    private fun upsertSms(db: SQLiteDatabase, o: JSONObject, defaultRead: Int) {
        val id = o.optString("external_id").ifBlank { return }
        val dir = o.optString("direction", "incoming")
        val slot = o.optInt("sim_slot", 0)
        val addr = ClientLogic.normalizeSmsAddress(o.optString("address", ""))
        val body = o.optString("body", "")
        val ts = o.optLong("ts", System.currentTimeMillis())

        // Remove matching optimistic "client:*" or "live:*" row when the server syncs the canonical "android:*" copy
        var effectiveRead = defaultRead
        if (id.startsWith("android:") && (dir == "outgoing" || dir == "incoming")) {
            val prefix = if (dir == "outgoing") "client:%" else "live:%"
            db.rawQuery(
                "SELECT external_id, direction, sim_slot, address, body, ts, is_read FROM sms WHERE external_id LIKE ? AND direction = ? AND sim_slot = ? AND body = ?",
                arrayOf(prefix, dir, slot.toString(), body)
            ).use { c ->
                while (c.moveToNext()) {
                    val exId = c.getString(0)
                    if (ClientLogic.isDuplicateSyncedSms(exId, c.getString(1), c.getInt(2), c.getString(3), c.getString(4), c.getLong(5), id, dir, slot, addr, body, ts)) {
                        if (c.getInt(6) == 1) effectiveRead = 1
                        db.delete("sms", "external_id = ?", arrayOf(exId))
                    }
                }
            }
        }

        val cv = ContentValues().apply {
            put("external_id", id)
            put("direction", dir)
            put("sim_slot", slot)
            put("address", addr)
            put("body", body)
            put("status", o.optString("status", "received"))
            put("is_read", effectiveRead)
            put("ts", ts)
        }
        db.insertWithOnConflict("sms", null, cv, SQLiteDatabase.CONFLICT_IGNORE)
    }

    fun updateSmsStatus(extId: String, status: String) {
        writableDatabase.update("sms", ContentValues().apply { put("status", status) }, "external_id = ?", arrayOf(extId))
    }

    fun deleteCall(callId: String) {
        writableDatabase.delete("calls", "call_id = ?", arrayOf(callId))
    }

    fun deleteSms(extId: String) {
        writableDatabase.delete("sms", "external_id = ?", arrayOf(extId))
    }

    fun deleteSmsThread(simSlot: Int, address: String) {
        val cleanAddr = ClientLogic.normalizeSmsAddress(address)
        writableDatabase.delete("sms", "sim_slot = ? AND address = ?", arrayOf(simSlot.toString(), cleanAddr))
    }

    /** Marks unread SMS in a thread as read locally; returns (canonical android:* IDs, maxTs of newly-read rows). */
    fun markThreadRead(simSlot: Int, address: String): Pair<List<String>, Long> {
        val cleanAddr = ClientLogic.normalizeSmsAddress(address)
        val db = writableDatabase
        val readIds = mutableListOf<String>()
        var maxTs = 0L
        var hadUnread = false
        db.beginTransaction()
        try {
            db.rawQuery(
                "SELECT external_id, ts FROM sms WHERE sim_slot = ? AND address = ? AND is_read = 0",
                arrayOf(simSlot.toString(), cleanAddr)
            ).use { c ->
                while (c.moveToNext()) {
                    hadUnread = true
                    val id = c.getString(0)
                    val ts = c.getLong(1)
                    if (id.startsWith("android:")) readIds.add(id)
                    if (ts > maxTs) maxTs = ts
                }
            }
            if (hadUnread) {
                db.update(
                    "sms",
                    ContentValues().apply { put("is_read", 1) },
                    "sim_slot = ? AND address = ? AND is_read = 0",
                    arrayOf(simSlot.toString(), cleanAddr)
                )
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        return readIds to maxTs
    }

    fun countUnreadSms(simSlot: Int? = null): Int {
        val sql = if (simSlot != null) {
            "SELECT COUNT(*) FROM sms WHERE sim_slot = ? AND is_read = 0"
        } else {
            "SELECT COUNT(*) FROM sms WHERE is_read = 0"
        }
        val args = if (simSlot != null) arrayOf(simSlot.toString()) else emptyArray()
        return readableDatabase.rawQuery(sql, args).use { c -> if (c.moveToFirst()) c.getInt(0) else 0 }
    }

    fun countUnreadSmsBySlot(): Map<Int, Int> {
        val out = mutableMapOf<Int, Int>()
        readableDatabase.rawQuery(
            "SELECT sim_slot, COUNT(*) FROM sms WHERE is_read = 0 GROUP BY sim_slot",
            emptyArray()
        ).use { c ->
            while (c.moveToNext()) out[c.getInt(0)] = c.getInt(1)
        }
        return out
    }

    fun listSmsSimSlots(): List<Int> = listDistinctSimSlots("sms")

    fun listCallSimSlots(): List<Int> = listDistinctSimSlots("calls")

    private fun listDistinctSimSlots(table: String): List<Int> {
        val out = mutableListOf<Int>()
        readableDatabase.rawQuery("SELECT DISTINCT sim_slot FROM $table ORDER BY sim_slot", emptyArray()).use { c ->
            while (c.moveToNext()) out.add(c.getInt(0))
        }
        return out
    }

    fun listSmsThreads(simSlot: Int, limit: Int = 100): List<JSONObject> {
        val rows = queryJson(
            """
            SELECT s.address, s.body AS last_body, s.ts AS last_ts, s.direction, s.sim_slot, agg.unread_count
            FROM (
                SELECT address,
                       MAX(ts) AS max_ts,
                       rowid AS last_rowid,
                       SUM(CASE WHEN is_read = 0 THEN 1 ELSE 0 END) AS unread_count
                FROM sms
                WHERE sim_slot = ?
                GROUP BY address
            ) agg
            JOIN sms s ON s.rowid = agg.last_rowid
            ORDER BY s.ts DESC, s.rowid DESC LIMIT ?
            """.trimIndent(),
            arrayOf(simSlot.toString(), limit.toString())
        )
        for (r in rows) {
            r.put("contact_name", lookupContactName(r.optString("address")) ?: "")
        }
        return rows
    }

    fun listSmsThread(simSlot: Int, address: String, limit: Int = 200): List<JSONObject> = queryJson(
        "SELECT * FROM sms WHERE sim_slot = ? AND address = ? ORDER BY ts ASC LIMIT ?",
        arrayOf(simSlot.toString(), ClientLogic.normalizeSmsAddress(address), limit.toString())
    )

    fun replaceContacts(items: JSONArray, isPartial: Boolean = false) {
        if (items.length() == 0) return
        val db = writableDatabase
        val deletedIds = HashSet<String>()
        db.rawQuery("SELECT contact_id FROM deleted_remote_contacts", null).use { c ->
            while (c.moveToNext()) deletedIds.add(c.getString(0))
        }
        db.beginTransaction()
        try {
            // Preserve local contacts (and previously synced remote contacts on partial MQTT syncs)
            if (!isPartial) db.delete("contacts", "is_local = 0", null)
            for (i in 0 until items.length()) {
                val o = items.optJSONObject(i) ?: continue
                val cid = o.optString("contact_id")
                if (cid.isBlank() || cid in deletedIds) continue
                val phoneNorm = o.optString("phone_norm")
                val displayName = o.optString("display_name")
                if (phoneNorm.isNotBlank() && displayName.isNotBlank()) {
                    // Drop optimistic local:* placeholder only once the server echoes back the same number (10-digit tail) and name.
                    val digits = phoneNorm.filter { it.isDigit() }
                    if (digits.length >= 7) {
                        val tail = digits.takeLast(10)
                        db.delete(
                            "contacts",
                            "is_local = 1 AND display_name = ? AND (phone_norm = ? OR phone_norm LIKE ?)",
                            arrayOf(displayName, phoneNorm, "%$tail")
                        )
                    } else {
                        db.delete(
                            "contacts",
                            "is_local = 1 AND phone_norm = ? AND display_name = ?",
                            arrayOf(phoneNorm, displayName)
                        )
                    }
                }
                val cv = ContentValues().apply {
                    put("contact_id", cid)
                    put("phone_norm", phoneNorm)
                    put("phone_display", o.optString("phone_display"))
                    put("display_name", displayName)
                    put("is_local", 0)
                }
                db.insertWithOnConflict("contacts", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
            invalidateContactCache()
        }
    }

    fun addLocalContact(name: String, phone: String) {
        val cleanName = name.trim()
        val cleanPhone = phone.trim()
        if (cleanName.isEmpty() || cleanPhone.isEmpty()) return
        val norm = ClientLogic.normalizePhone(cleanPhone)
        val cv = ContentValues().apply {
            put("contact_id", "local:${UUID.randomUUID()}")
            put("phone_norm", norm.ifEmpty { cleanPhone })
            put("phone_display", cleanPhone)
            put("display_name", cleanName)
            put("is_local", 1)
        }
        writableDatabase.insertWithOnConflict("contacts", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
        invalidateContactCache()
    }

    fun updateContactName(contactId: String, newName: String) {
        val cleanName = newName.trim()
        if (contactId.isBlank() || cleanName.isEmpty()) return
        writableDatabase.update(
            "contacts",
            ContentValues().apply { put("display_name", cleanName) },
            "contact_id = ?",
            arrayOf(contactId)
        )
        invalidateContactCache()
    }

    fun lookupContact(number: String): JSONObject? {
        val digits = number.filter { it.isDigit() }
        if (digits.length < 7) return null
        return getContactTailCache()[digits.takeLast(10)]?.toJson()
    }

    fun deleteContact(contactId: String) {
        if (contactId.isBlank()) return
        val db = writableDatabase
        db.beginTransaction()
        try {
            db.delete("contacts", "contact_id = ?", arrayOf(contactId))
            if (!contactId.startsWith("local:")) {
                db.insertWithOnConflict(
                    "deleted_remote_contacts",
                    null,
                    ContentValues().apply { put("contact_id", contactId) },
                    SQLiteDatabase.CONFLICT_IGNORE
                )
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
            invalidateContactCache()
        }
    }

    fun searchContacts(q: String, limit: Int = 200): List<JSONObject> {
        return if (q.isBlank()) {
            queryJson("SELECT * FROM contacts ORDER BY display_name ASC LIMIT ?", arrayOf(limit.toString()))
        } else {
            val like = "%$q%"
            queryJson(
                "SELECT * FROM contacts WHERE display_name LIKE ? OR phone_norm LIKE ? OR phone_display LIKE ? ORDER BY display_name ASC LIMIT ?",
                arrayOf(like, like, like, limit.toString())
            )
        }
    }

    fun lookupContactName(number: String): String? {
        val digits = number.filter { it.isDigit() }
        if (digits.length < 7) return null
        return getContactTailCache()[digits.takeLast(10)]?.displayName?.takeIf { it.isNotBlank() }
    }

    private fun getContactTailCache(): Map<String, CachedContact> =
        contactTailCache ?: synchronized(cacheLock) {
            contactTailCache ?: buildContactTailCache().also { contactTailCache = it }
        }

    private fun buildContactTailCache(): Map<String, CachedContact> {
        val map = HashMap<String, CachedContact>()
        // Ordered is_local ASC so local edits (is_local=1) overwrite synced remote rows (is_local=0).
        readableDatabase.rawQuery(
            "SELECT contact_id, phone_norm, phone_display, display_name, is_local FROM contacts ORDER BY is_local ASC",
            null
        ).use { c ->
            while (c.moveToNext()) {
                val cid = c.getString(0) ?: ""
                val phoneNorm = c.getString(1) ?: ""
                val phoneDisplay = c.getString(2) ?: ""
                val name = c.getString(3) ?: ""
                val isLocal = c.getInt(4)
                val normDigits = phoneNorm.filter { it.isDigit() }
                if (normDigits.length >= 7) {
                    map[normDigits.takeLast(10)] = CachedContact(cid, phoneNorm, phoneDisplay, name, isLocal)
                }
            }
        }
        return map
    }

    private fun queryJson(sql: String, args: Array<String>): List<JSONObject> {
        val out = ArrayList<JSONObject>()
        readableDatabase.rawQuery(sql, args).use { c ->
            while (c.moveToNext()) {
                val o = JSONObject()
                for (i in 0 until c.columnCount) {
                    val col = c.getColumnName(i)
                    when (c.getType(i)) {
                        Cursor.FIELD_TYPE_INTEGER -> o.put(col, c.getLong(i))
                        Cursor.FIELD_TYPE_FLOAT -> o.put(col, c.getDouble(i))
                        Cursor.FIELD_TYPE_STRING -> o.put(col, c.getString(i))
                        else -> Unit // omit SQL NULL so optString() returns "" instead of literal "null"
                    }
                }
                out.add(o)
            }
        }
        return out
    }
}
