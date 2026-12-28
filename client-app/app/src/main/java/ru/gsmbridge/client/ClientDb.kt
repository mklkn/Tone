package ru.gsmbridge.client

import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale
import java.util.UUID
import kotlin.math.abs

class ClientDb(
    context: Context,
    val dbName: String = DEFAULT_DB_NAME
) : SQLiteOpenHelper(context, dbName, null, DB_VERSION) {

    companion object {
        const val DEFAULT_DB_NAME = "gsm_client.db"
        private const val DB_VERSION = 6
        private const val MAX_TOMBSTONES = 2000
        private const val SMS_DUP_WINDOW_MS = 90_000L
        private const val CALL_DUP_WINDOW_MS = 120_000L

        data class PendingSmsRead(
            val simSlot: Int,
            val threadKey: String,
            val address: String,
            val ids: List<String>,
            val upToTs: Long
        )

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

        private val instanceLock = Any()
        @Volatile private var singleton: ClientDb? = null

        fun getInstance(context: Context): ClientDb =
            singleton ?: synchronized(instanceLock) {
                singleton ?: ClientDb(
                    context.applicationContext,
                    ClientProfileManager.activeDbFileName(context.applicationContext)
                ).also { singleton = it }
            }

        fun switchDatabase(context: Context, dbName: String): ClientDb {
            val safeName = dbName.trim().ifBlank { DEFAULT_DB_NAME }
            return synchronized(instanceLock) {
                val cur = singleton
                if (cur != null && cur.dbName == safeName) return@synchronized cur
                runCatching { cur?.close() }
                val next = ClientDb(context.applicationContext, safeName)
                singleton = next
                invalidateContactCache()
                next
            }
        }

        fun deleteProfileDatabase(context: Context, dbName: String) {
            val safeName = dbName.trim()
            if (safeName.isEmpty() || safeName == DEFAULT_DB_NAME) return
            synchronized(instanceLock) {
                if (singleton?.dbName == safeName) return
                runCatching { context.applicationContext.deleteDatabase(safeName) }
            }
        }

        // Shared across all ClientDb instances in the process so edits in MainActivity are immediately visible in ClientService.
        private val cacheLock = Any()
        @Volatile private var contactTailCache: Map<String, CachedContact>? = null
        internal fun invalidateContactCache() {
            synchronized(cacheLock) { contactTailCache = null }
        }

        private fun extractIsRead(o: JSONObject, fallback: Int = 1): Int {
            if (!o.has("is_read") || o.isNull("is_read")) return fallback
            return when (val v = o.opt("is_read")) {
                is Boolean -> if (v) 1 else 0
                is Number -> if (v.toInt() != 0) 1 else 0
                is String -> if (v.equals("true", ignoreCase = true) || v == "1") 1 else 0
                else -> fallback
            }
        }

        private fun withinSmsDupWindow(existingTs: Long, incomingTs: Long, incomingDateSent: Long?): Boolean {
            if (abs(existingTs - incomingTs) <= SMS_DUP_WINDOW_MS) return true
            if (incomingDateSent != null && abs(existingTs - incomingDateSent) <= SMS_DUP_WINDOW_MS) return true
            return false
        }

        private fun contactCacheKey(number: String): String? {
            val digits = number.filter { it.isDigit() }
            if (digits.length >= 7) return digits.takeLast(10)
            if (digits.length in 3..6 && !number.any { it.isLetter() }) return digits
            return null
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
                thread_key TEXT NOT NULL DEFAULT '',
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
        db.execSQL("CREATE TABLE IF NOT EXISTS deleted_calls (call_id TEXT PRIMARY KEY, deleted_at INTEGER NOT NULL)")
        db.execSQL("CREATE TABLE IF NOT EXISTS deleted_sms (external_id TEXT PRIMARY KEY, deleted_at INTEGER NOT NULL)")
        db.execSQL("""
            CREATE TABLE IF NOT EXISTS pending_sms_read (
                sim_slot INTEGER NOT NULL,
                thread_key TEXT NOT NULL,
                address TEXT NOT NULL,
                ids_json TEXT NOT NULL,
                up_to_ts INTEGER NOT NULL,
                PRIMARY KEY (sim_slot, thread_key)
            )
        """.trimIndent())
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_sms_sim_thread_ts ON sms(sim_slot, thread_key, ts DESC)")
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_sms_unread ON sms(sim_slot) WHERE is_read = 0")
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
        if (oldVersion < 4) {
            runCatching { db.execSQL("ALTER TABLE sms ADD COLUMN thread_key TEXT NOT NULL DEFAULT ''") }
            val backfill = ArrayList<Pair<Long, String>>()
            db.rawQuery("SELECT rowid, address FROM sms WHERE thread_key = '' OR thread_key IS NULL", null).use { c ->
                while (c.moveToNext()) {
                    backfill.add(c.getLong(0) to ClientLogic.notificationKey(c.getString(1) ?: ""))
                }
            }
            for ((rowId, tk) in backfill) {
                db.update("sms", ContentValues().apply { put("thread_key", tk) }, "rowid = ?", arrayOf(rowId.toString()))
            }
            db.execSQL("CREATE INDEX IF NOT EXISTS idx_sms_sim_thread_ts ON sms(sim_slot, thread_key, ts DESC)")
            db.execSQL("CREATE TABLE IF NOT EXISTS deleted_calls (call_id TEXT PRIMARY KEY, deleted_at INTEGER NOT NULL)")
            db.execSQL("CREATE TABLE IF NOT EXISTS deleted_sms (external_id TEXT PRIMARY KEY, deleted_at INTEGER NOT NULL)")
        }
        if (oldVersion < 5) {
            db.execSQL("""
                CREATE TABLE IF NOT EXISTS pending_sms_read (
                    sim_slot INTEGER NOT NULL,
                    thread_key TEXT NOT NULL,
                    address TEXT NOT NULL,
                    ids_json TEXT NOT NULL,
                    up_to_ts INTEGER NOT NULL,
                    PRIMARY KEY (sim_slot, thread_key)
                )
            """.trimIndent())
        }
        if (oldVersion < 6) {
            db.execSQL("DROP INDEX IF EXISTS idx_sms_sim_addr_ts")
            db.execSQL("CREATE INDEX IF NOT EXISTS idx_sms_unread ON sms(sim_slot) WHERE is_read = 0")
        }
        invalidateContactCache()
    }

    private fun isTombstoned(db: SQLiteDatabase, table: String, col: String, id: String): Boolean =
        db.rawQuery("SELECT 1 FROM $table WHERE $col = ? LIMIT 1", arrayOf(id)).use { it.moveToFirst() }

    private fun insertTombstone(db: SQLiteDatabase, table: String, col: String, id: String, nowMs: Long) {
        if (id.isBlank()) return
        db.insertWithOnConflict(
            table,
            null,
            ContentValues().apply {
                put(col, id)
                put("deleted_at", nowMs)
            },
            SQLiteDatabase.CONFLICT_REPLACE
        )
    }

    private fun pruneTombstones(db: SQLiteDatabase, table: String, col: String) {
        db.execSQL(
            "DELETE FROM $table WHERE $col NOT IN (SELECT $col FROM $table ORDER BY deleted_at DESC LIMIT $MAX_TOMBSTONES)"
        )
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

    fun upsertCall(o: JSONObject) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            upsertCall(db, o)
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    private fun upsertCall(db: SQLiteDatabase, o: JSONObject) {
        val id = o.optString("call_id").ifBlank { return }
        if (isTombstoned(db, "deleted_calls", "call_id", id)) return
        val dir = o.optString("direction", "incoming")
        val slot = o.optInt("sim_slot", 0)
        val remote = o.optString("remote_number", "")
        val startedAt = o.optLong("started_at", System.currentTimeMillis())

        if (id.startsWith("android:")) {
            val incomingKey = ClientLogic.notificationKey(remote)
            val staleIds = ArrayList<String>()
            val minTs = startedAt - CALL_DUP_WINDOW_MS
            val maxTs = startedAt + CALL_DUP_WINDOW_MS
            db.rawQuery(
                """
                SELECT call_id, remote_number FROM calls
                WHERE started_at BETWEEN ? AND ?
                  AND call_id NOT GLOB 'android:*'
                  AND sim_slot = ?
                  AND direction = ?
                """.trimIndent(),
                arrayOf(minTs.toString(), maxTs.toString(), slot.toString(), dir)
            ).use { c ->
                while (c.moveToNext()) {
                    if (ClientLogic.notificationKey(c.getString(1) ?: "") == incomingKey) {
                        staleIds.add(c.getString(0))
                    }
                }
            }
            for (staleId in staleIds) {
                db.delete("calls", "call_id = ?", arrayOf(staleId))
            }
        }

        val cv = ContentValues().apply {
            put("call_id", id)
            put("direction", dir)
            put("sim_slot", slot)
            put("remote_number", remote)
            put("contact_name", if (o.isNull("contact_name")) null else o.optString("contact_name"))
            put("status", o.optString("status", "ended"))
            put("started_at", startedAt)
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
                upsertSms(db, o, defaultRead = extractIsRead(o, 1))
            }
            db.setTransactionSuccessful()
        } finally { db.endTransaction() }
    }

    fun upsertSms(o: JSONObject, isRead: Int = extractIsRead(o, 1)): Boolean {
        val db = writableDatabase
        db.beginTransaction()
        try {
            val inserted = upsertSms(db, o, isRead)
            db.setTransactionSuccessful()
            return inserted
        } finally {
            db.endTransaction()
        }
    }

    private fun upsertSms(db: SQLiteDatabase, o: JSONObject, defaultRead: Int): Boolean {
        val id = o.optString("external_id").ifBlank { return false }
        if (isTombstoned(db, "deleted_sms", "external_id", id)) return false
        val dir = o.optString("direction", "incoming")
        val slot = o.optInt("sim_slot", 0)
        val addr = ClientLogic.normalizeSmsAddress(o.optString("address", ""))
        val threadKey = ClientLogic.notificationKey(addr)
        val body = o.optString("body", "")
        val ts = o.optLong("ts", System.currentTimeMillis())
        val dateSent = o.optLong("date_sent", 0L).takeIf { it > 0L }

        var effectiveRead = defaultRead
        var mergedExisting = false

        if (id.startsWith("android:") && (dir == "outgoing" || dir == "incoming")) {
            val globPattern = if (dir == "outgoing") "client:*" else "live:*"
            val staleIds = ArrayList<String>()
            db.rawQuery(
                """
                SELECT external_id, ts, is_read FROM sms
                WHERE sim_slot = ? AND thread_key = ? AND direction = ? AND body = ? AND external_id GLOB ?
                """.trimIndent(),
                arrayOf(slot.toString(), threadKey, dir, body, globPattern)
            ).use { c ->
                while (c.moveToNext()) {
                    val exId = c.getString(0)
                    val exTs = c.getLong(1)
                    val exRead = c.getInt(2)
                    if (withinSmsDupWindow(exTs, ts, dateSent)) {
                        if (exRead == 1) effectiveRead = 1
                        staleIds.add(exId)
                    }
                }
            }
            for (staleId in staleIds) {
                db.delete("sms", "external_id = ?", arrayOf(staleId))
                mergedExisting = true
            }
        } else if ((id.startsWith("live:") && dir == "incoming") || (id.startsWith("client:") && dir == "outgoing")) {
            db.rawQuery(
                """
                SELECT external_id, ts, is_read FROM sms
                WHERE sim_slot = ? AND thread_key = ? AND direction = ? AND body = ? AND external_id GLOB 'android:*'
                """.trimIndent(),
                arrayOf(slot.toString(), threadKey, dir, body)
            ).use { c ->
                while (c.moveToNext()) {
                    val exId = c.getString(0)
                    val exTs = c.getLong(1)
                    val exRead = c.getInt(2)
                    if (withinSmsDupWindow(exTs, ts, dateSent)) {
                        if (effectiveRead == 1 && exRead == 0) {
                            db.execSQL("UPDATE sms SET is_read = 1 WHERE external_id = ? AND is_read = 0", arrayOf(exId))
                        }
                        return false
                    }
                }
            }
        }

        val cv = ContentValues().apply {
            put("external_id", id)
            put("direction", dir)
            put("sim_slot", slot)
            put("address", addr)
            put("thread_key", threadKey)
            put("body", body)
            put("status", o.optString("status", "received"))
            put("is_read", effectiveRead)
            put("ts", ts)
        }
        val rowId = db.insertWithOnConflict("sms", null, cv, SQLiteDatabase.CONFLICT_IGNORE)
        if (rowId == -1L) {
            if (effectiveRead == 1) {
                db.execSQL("UPDATE sms SET is_read = 1 WHERE external_id = ? AND is_read = 0", arrayOf(id))
            }
            return false
        }
        return !mergedExisting
    }

    fun updateSmsStatus(extId: String, status: String) {
        writableDatabase.update("sms", ContentValues().apply { put("status", status) }, "external_id = ?", arrayOf(extId))
    }

    fun deleteCall(callId: String) {
        if (callId.isBlank()) return
        deleteCallsBatch(listOf(callId))
    }

    fun deleteCallsBatch(callIds: List<String>) {
        val unique = callIds.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        if (unique.isEmpty()) return
        val db = writableDatabase
        db.beginTransaction()
        try {
            val now = System.currentTimeMillis()
            var tombstoned = false
            for (callId in unique) {
                db.delete("calls", "call_id = ?", arrayOf(callId))
                if (callId.startsWith("android:")) {
                    insertTombstone(db, "deleted_calls", "call_id", callId, now)
                    tombstoned = true
                }
            }
            if (tombstoned) pruneTombstones(db, "deleted_calls", "call_id")
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    fun deleteSms(extId: String) {
        if (extId.isBlank()) return
        val db = writableDatabase
        db.beginTransaction()
        try {
            db.delete("sms", "external_id = ?", arrayOf(extId))
            if (extId.startsWith("android:")) {
                insertTombstone(db, "deleted_sms", "external_id", extId, System.currentTimeMillis())
                pruneTombstones(db, "deleted_sms", "external_id")
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    fun deleteSmsThread(simSlot: Int, address: String) {
        deleteSmsThreadsBatch(listOf(simSlot to address))
    }

    fun deleteSmsThreadsBatch(threads: List<Pair<Int, String>>) {
        val normalized = LinkedHashSet<Pair<Int, String>>()
        for ((slot, addr) in threads) {
            val tk = ClientLogic.notificationKey(ClientLogic.normalizeSmsAddress(addr))
            if (tk.isNotEmpty()) normalized.add(slot to tk)
        }
        if (normalized.isEmpty()) return
        val db = writableDatabase
        db.beginTransaction()
        try {
            val androidIds = ArrayList<String>()
            for ((slot, tk) in normalized) {
                val args = arrayOf(slot.toString(), tk)
                db.rawQuery(
                    "SELECT external_id FROM sms WHERE sim_slot = ? AND thread_key = ? AND external_id GLOB 'android:*'",
                    args
                ).use { c ->
                    while (c.moveToNext()) androidIds.add(c.getString(0))
                }
                db.delete("sms", "sim_slot = ? AND thread_key = ?", args)
                db.delete("pending_sms_read", "sim_slot = ? AND thread_key = ?", args)
            }
            if (androidIds.isNotEmpty()) {
                val now = System.currentTimeMillis()
                for (id in androidIds) insertTombstone(db, "deleted_sms", "external_id", id, now)
                pruneTombstones(db, "deleted_sms", "external_id")
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    /** Marks unread SMS in a thread as read locally; returns (canonical android:* IDs, maxTs of newly-read rows). */
    fun markThreadRead(simSlot: Int, address: String): Pair<List<String>, Long> {
        val res = markSmsThreadsReadBatch(listOf(simSlot to address)).firstOrNull()
        return if (res != null) res.ids to res.upToTs else emptyList<String>() to 0L
    }

    /** Marks unread SMS across multiple threads as read in one transaction; returns per-thread read metadata for server sync. */
    fun markSmsThreadsReadBatch(threads: List<Pair<Int, String>>): List<PendingSmsRead> {
        if (threads.isEmpty()) return emptyList()
        val seen = HashSet<Pair<Int, String>>()
        val db = writableDatabase
        val out = ArrayList<PendingSmsRead>()
        db.beginTransaction()
        try {
            for ((slot, address) in threads) {
                val cleanAddr = ClientLogic.normalizeSmsAddress(address)
                val tk = ClientLogic.notificationKey(cleanAddr)
                if (tk.isEmpty() || !seen.add(slot to tk)) continue
                val readIds = mutableListOf<String>()
                var maxTs = 0L
                var hadUnread = false
                db.rawQuery(
                    "SELECT external_id, ts FROM sms WHERE sim_slot = ? AND thread_key = ? AND is_read = 0",
                    arrayOf(slot.toString(), tk)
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
                        "sim_slot = ? AND thread_key = ? AND is_read = 0",
                        arrayOf(slot.toString(), tk)
                    )
                    out.add(PendingSmsRead(slot, tk, cleanAddr, readIds, maxTs))
                }
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        return out
    }

    fun enqueuePendingSmsRead(ids: List<String>, simSlot: Int, address: String, upToTs: Long) {
        if (ids.isEmpty() && upToTs <= 0L) return
        val cleanAddr = ClientLogic.normalizeSmsAddress(address)
        if (cleanAddr.isEmpty()) return
        val tk = ClientLogic.notificationKey(cleanAddr)
        val db = writableDatabase
        db.beginTransaction()
        try {
            val mergedIds = LinkedHashSet<String>()
            var mergedTs = upToTs
            db.rawQuery(
                "SELECT ids_json, up_to_ts FROM pending_sms_read WHERE sim_slot = ? AND thread_key = ?",
                arrayOf(simSlot.toString(), tk)
            ).use { c ->
                if (c.moveToFirst()) {
                    val arr = runCatching { JSONArray(c.getString(0) ?: "[]") }.getOrNull()
                    if (arr != null) {
                        for (i in 0 until arr.length()) {
                            arr.optString(i).takeIf { it.isNotBlank() }?.let { mergedIds.add(it) }
                        }
                    }
                    mergedTs = maxOf(mergedTs, c.getLong(1))
                }
            }
            for (id in ids) {
                if (id.isNotBlank()) mergedIds.add(id)
            }
            val arrOut = JSONArray()
            for (id in mergedIds.take(200)) arrOut.put(id)
            db.insertWithOnConflict(
                "pending_sms_read",
                null,
                ContentValues().apply {
                    put("sim_slot", simSlot)
                    put("thread_key", tk)
                    put("address", cleanAddr)
                    put("ids_json", arrOut.toString())
                    put("up_to_ts", mergedTs)
                },
                SQLiteDatabase.CONFLICT_REPLACE
            )
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    fun listPendingSmsReads(): List<PendingSmsRead> {
        val out = ArrayList<PendingSmsRead>()
        readableDatabase.rawQuery(
            "SELECT sim_slot, thread_key, address, ids_json, up_to_ts FROM pending_sms_read",
            null
        ).use { c ->
            while (c.moveToNext()) {
                val ids = ArrayList<String>()
                val arr = runCatching { JSONArray(c.getString(3) ?: "[]") }.getOrNull()
                if (arr != null) {
                    for (i in 0 until arr.length()) {
                        arr.optString(i).takeIf { it.isNotBlank() }?.let { ids.add(it) }
                    }
                }
                out.add(PendingSmsRead(c.getInt(0), c.getString(1) ?: "", c.getString(2) ?: "", ids, c.getLong(4)))
            }
        }
        return out
    }

    fun deletePendingSmsRead(simSlot: Int, threadKey: String, upToTs: Long? = null) {
        if (upToTs != null) {
            writableDatabase.delete(
                "pending_sms_read",
                "sim_slot = ? AND thread_key = ? AND up_to_ts <= ?",
                arrayOf(simSlot.toString(), threadKey, upToTs.toString())
            )
        } else {
            writableDatabase.delete(
                "pending_sms_read",
                "sim_slot = ? AND thread_key = ?",
                arrayOf(simSlot.toString(), threadKey)
            )
        }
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
        val slotStr = simSlot.toString()
        val rows = queryJson(
            """
            SELECT
                s.address AS address,
                s.thread_key AS thread_key,
                s.body AS last_body,
                s.ts AS last_ts,
                s.direction AS direction,
                s.sim_slot AS sim_slot,
                agg.unread_count AS unread_count,
                agg.e164_address AS e164_address,
                agg.fallback_address AS fallback_address
            FROM (
                SELECT
                    t.thread_key AS thread_key,
                    t.unread_count AS unread_count,
                    t.e164_address AS e164_address,
                    t.fallback_address AS fallback_address,
                    (
                        SELECT s2.rowid FROM sms s2
                        WHERE s2.sim_slot = ? AND s2.thread_key = t.thread_key
                        ORDER BY s2.ts DESC, s2.rowid DESC
                        LIMIT 1
                    ) AS last_rowid
                FROM (
                    SELECT
                        thread_key,
                        SUM(CASE WHEN is_read = 0 THEN 1 ELSE 0 END) AS unread_count,
                        MAX(CASE WHEN address GLOB '+*' THEN address ELSE NULL END) AS e164_address,
                        MAX(CASE WHEN address != '' THEN address ELSE NULL END) AS fallback_address
                    FROM sms
                    WHERE sim_slot = ?
                    GROUP BY thread_key
                ) t
            ) agg
            JOIN sms s ON s.rowid = agg.last_rowid
            ORDER BY s.ts DESC, s.rowid DESC
            LIMIT ?
            """.trimIndent(),
            arrayOf(slotStr, slotStr, limit.toString())
        )
        for (r in rows) {
            val latestAddr = r.optString("address").trim()
            val e164Addr = ClientLogic.optCleanString(r, "e164_address")
            val fallbackAddr = ClientLogic.optCleanString(r, "fallback_address")
            val displayAddr = when {
                latestAddr.startsWith("+") -> latestAddr
                e164Addr != null -> e164Addr
                latestAddr.isNotEmpty() -> latestAddr
                fallbackAddr != null -> fallbackAddr
                else -> latestAddr
            }
            r.put("address", displayAddr)
            r.remove("e164_address")
            r.remove("fallback_address")
            r.put("contact_name", lookupContactName(displayAddr) ?: "")
        }
        return rows
    }

    fun listSmsThread(simSlot: Int, address: String, limit: Int = 200): List<JSONObject> {
        val tk = ClientLogic.notificationKey(ClientLogic.normalizeSmsAddress(address))
        return queryJson(
            """
            SELECT * FROM (
                SELECT * FROM sms
                WHERE sim_slot = ? AND thread_key = ?
                ORDER BY ts DESC, rowid DESC
                LIMIT ?
            ) sub
            ORDER BY ts ASC, rowid ASC
            """.trimIndent(),
            arrayOf(simSlot.toString(), tk, limit.toString())
        )
    }

    fun replaceContacts(items: JSONArray, isPartial: Boolean = false) {
        if (isPartial && items.length() == 0) return
        val db = writableDatabase
        db.beginTransaction()
        try {
            val deletedIds = HashSet<String>()
            db.rawQuery("SELECT contact_id FROM deleted_remote_contacts", null).use { c ->
                while (c.moveToNext()) deletedIds.add(c.getString(0))
            }
            val pendingRemoteEdits = HashMap<String, String>()
            db.rawQuery(
                "SELECT contact_id, display_name FROM contacts WHERE is_local = 1 AND contact_id NOT GLOB 'local:*'",
                null
            ).use { c ->
                while (c.moveToNext()) pendingRemoteEdits[c.getString(0)] = c.getString(1) ?: ""
            }
            // Preserve local contacts (and previously synced remote contacts on partial MQTT syncs)
            if (!isPartial) db.delete("contacts", "is_local = 0", null)
            for (i in 0 until items.length()) {
                val o = items.optJSONObject(i) ?: continue
                val cid = o.optString("contact_id")
                if (cid.isBlank()) continue
                val phoneNorm = o.optString("phone_norm")
                val displayName = o.optString("display_name")
                if (cid in deletedIds) {
                    // If user explicitly re-created a local:* contact with the same phone, un-tombstone this remote contact_id.
                    val reAddedLocal = if (phoneNorm.isNotBlank()) {
                        val digits = phoneNorm.filter { it.isDigit() }
                        val cursor = if (digits.length >= 7) {
                            val tail = digits.takeLast(10)
                            db.rawQuery(
                                "SELECT 1 FROM contacts WHERE is_local = 1 AND contact_id GLOB 'local:*' AND (phone_norm = ? OR phone_norm LIKE ?) LIMIT 1",
                                arrayOf(phoneNorm, "%$tail")
                            )
                        } else {
                            db.rawQuery(
                                "SELECT 1 FROM contacts WHERE is_local = 1 AND contact_id GLOB 'local:*' AND phone_norm = ? LIMIT 1",
                                arrayOf(phoneNorm)
                            )
                        }
                        cursor.use { it.moveToFirst() }
                    } else false
                    if (!reAddedLocal) continue
                    db.delete("deleted_remote_contacts", "contact_id = ?", arrayOf(cid))
                    deletedIds.remove(cid)
                }
                val pendingName = pendingRemoteEdits[cid]
                if (pendingName != null && pendingName != displayName) continue
                if (phoneNorm.isNotBlank() && displayName.isNotBlank()) {
                    // Drop optimistic local:* placeholder once the server echoes back the same number and name.
                    val digits = phoneNorm.filter { it.isDigit() }
                    if (digits.length >= 7) {
                        val tail = digits.takeLast(10)
                        db.delete(
                            "contacts",
                            "is_local = 1 AND contact_id GLOB 'local:*' AND display_name = ? AND (phone_norm = ? OR phone_norm LIKE ?)",
                            arrayOf(displayName, phoneNorm, "%$tail")
                        )
                    } else {
                        db.delete(
                            "contacts",
                            "is_local = 1 AND contact_id GLOB 'local:*' AND phone_norm = ? AND display_name = ?",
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

    fun upsertLocalContact(name: String, phone: String, contactId: String? = null) {
        val cleanName = name.trim()
        val cleanPhone = phone.trim()
        if (cleanName.isEmpty() || cleanPhone.isEmpty()) return
        val norm = ClientLogic.normalizePhone(cleanPhone).ifEmpty { cleanPhone }
        val targetId = contactId?.trim()?.takeIf { it.isNotEmpty() } ?: "local:${UUID.randomUUID()}"
        val db = writableDatabase
        db.beginTransaction()
        try {
            if (!targetId.startsWith("local:")) {
                db.delete("deleted_remote_contacts", "contact_id = ?", arrayOf(targetId))
            }
            val cv = ContentValues().apply {
                put("contact_id", targetId)
                put("phone_norm", norm)
                put("phone_display", cleanPhone)
                put("display_name", cleanName)
                put("is_local", 1)
            }
            db.insertWithOnConflict("contacts", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
            invalidateContactCache()
        }
    }

    fun addLocalContact(name: String, phone: String) = upsertLocalContact(name, phone, null)

    fun updateContactName(contactId: String, newName: String) {
        val cleanName = newName.trim()
        if (contactId.isBlank() || cleanName.isEmpty()) return
        val db = writableDatabase
        db.beginTransaction()
        try {
            db.update(
                "contacts",
                ContentValues().apply {
                    put("display_name", cleanName)
                    put("is_local", 1)
                },
                "contact_id = ?",
                arrayOf(contactId)
            )
            if (!contactId.startsWith("local:")) {
                db.delete("deleted_remote_contacts", "contact_id = ?", arrayOf(contactId))
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
            invalidateContactCache()
        }
    }

    fun lookupContact(number: String): JSONObject? {
        val key = contactCacheKey(number) ?: return null
        return getContactTailCache()[key]?.toJson()
    }

    fun deleteContact(contactId: String) {
        if (contactId.isBlank()) return
        deleteContactsBatch(listOf(contactId))
    }

    fun deleteContactsBatch(contactIds: List<String>) {
        val unique = contactIds.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        if (unique.isEmpty()) return
        val db = writableDatabase
        db.beginTransaction()
        try {
            for (contactId in unique) {
                db.delete("contacts", "contact_id = ?", arrayOf(contactId))
                if (!contactId.startsWith("local:")) {
                    db.insertWithOnConflict(
                        "deleted_remote_contacts",
                        null,
                        ContentValues().apply { put("contact_id", contactId) },
                        SQLiteDatabase.CONFLICT_IGNORE
                    )
                }
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
            invalidateContactCache()
        }
    }

    fun searchContacts(q: String, limit: Int = 200): List<JSONObject> {
        if (q.isBlank()) {
            return queryJson("SELECT * FROM contacts ORDER BY display_name ASC LIMIT ?", arrayOf(limit.toString()))
        }
        val trimmed = q.trim()
        val needle = trimmed.lowercase(Locale.ROOT)
        val needleDigits = trimmed.filter { it.isDigit() }
        val canonicalNeedle = when {
            needleDigits.length == 11 && (needleDigits.startsWith("7") || needleDigits.startsWith("8")) ->
                needleDigits.substring(1)
            needleDigits.length >= 4 && (needleDigits.startsWith("89") || (trimmed.startsWith("+7") && needleDigits.startsWith("7"))) ->
                needleDigits.substring(1)
            else -> needleDigits
        }
        val matched = ArrayList<JSONObject>()
        readableDatabase.rawQuery(
            "SELECT contact_id, phone_norm, phone_display, display_name, is_local FROM contacts ORDER BY display_name ASC",
            emptyArray()
        ).use { c ->
            while (c.moveToNext()) {
                val name = c.getString(3) ?: ""
                val phoneDisplay = c.getString(2) ?: ""
                val phoneNorm = c.getString(1) ?: ""
                var hit = name.lowercase(Locale.ROOT).contains(needle) ||
                    phoneDisplay.lowercase(Locale.ROOT).contains(needle) ||
                    phoneNorm.lowercase(Locale.ROOT).contains(needle)
                if (!hit && needleDigits.isNotEmpty()) {
                    val pDigits = phoneNorm.filter { it.isDigit() }.ifEmpty { phoneDisplay.filter { it.isDigit() } }
                    val pTail = if (pDigits.length >= 10) pDigits.takeLast(10) else pDigits
                    hit = pDigits.contains(needleDigits) || (canonicalNeedle.isNotEmpty() && pTail.contains(canonicalNeedle))
                }
                if (hit) {
                    matched.add(JSONObject().apply {
                        put("contact_id", c.getString(0) ?: "")
                        put("phone_norm", phoneNorm)
                        put("phone_display", phoneDisplay)
                        put("display_name", name)
                        put("is_local", c.getInt(4))
                    })
                    if (matched.size >= limit) break
                }
            }
        }
        return matched
    }

    fun lookupContactName(number: String): String? {
        val key = contactCacheKey(number) ?: return null
        return getContactTailCache()[key]?.displayName?.takeIf { it.isNotBlank() }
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
                if (name.isBlank()) continue
                val key = contactCacheKey(phoneNorm) ?: contactCacheKey(phoneDisplay) ?: continue
                map[key] = CachedContact(cid, phoneNorm, phoneDisplay, name, isLocal)
            }
        }
        return map
    }

    fun hasAnySyncedData(): Boolean {
        val tables = arrayOf("calls", "sms", "contacts")
        for (table in tables) {
            val hasRow = runCatching {
                readableDatabase.rawQuery("SELECT 1 FROM $table LIMIT 1", null).use { it.moveToFirst() }
            }.getOrDefault(false)
            if (hasRow) return true
        }
        return false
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
