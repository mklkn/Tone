package ru.gsmbridge.app

import android.Manifest
import android.annotation.SuppressLint
import android.app.PendingIntent
import android.content.ContentProviderOperation
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.CallLog
import android.provider.ContactsContract
import android.provider.Settings
import android.provider.Telephony
import android.telecom.TelecomManager
import android.telephony.SmsManager
import android.telephony.TelephonyManager
import androidx.core.content.ContextCompat
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicBoolean

class TelephonyController(
    private val context: Context,
    private val dualSim: DualSimManager
) {
    private val ussdInFlight = AtomicBoolean(false)

    @SuppressLint("MissingPermission")
    fun placeCall(number: String, simSlot: Int): Boolean {
        val telecom = context.getSystemService(Context.TELECOM_SERVICE) as TelecomManager
        val uri = Uri.fromParts("tel", number, null)
        val extras = Bundle()
        val activeSubs = dualSim.getActiveSubscriptions()
        val handle = dualSim.getPhoneAccountHandleForSlot(simSlot)
        if (activeSubs.isNotEmpty() && handle == null) {
            return false
        }
        if (handle != null) {
            extras.putParcelable(TelecomManager.EXTRA_PHONE_ACCOUNT_HANDLE, handle)
        }
        return try {
            telecom.placeCall(uri, extras)
            true
        } catch (_: Exception) {
            false
        }
    }

    /** Read-only SMS pipeline readiness check (permissions, airplane mode, SmsManager per SIM); sends zero real SMS. */
    fun checkSmsReadiness(): JSONObject {
        val permSend = ContextCompat.checkSelfPermission(context, Manifest.permission.SEND_SMS) == PackageManager.PERMISSION_GRANTED
        val permReceive = ContextCompat.checkSelfPermission(context, Manifest.permission.RECEIVE_SMS) == PackageManager.PERMISSION_GRANTED
        val permRead = ContextCompat.checkSelfPermission(context, Manifest.permission.READ_SMS) == PackageManager.PERMISSION_GRANTED
        val permPhoneState = ContextCompat.checkSelfPermission(context, Manifest.permission.READ_PHONE_STATE) == PackageManager.PERMISSION_GRANTED
        val airplaneMode = runCatching {
            Settings.Global.getInt(context.contentResolver, Settings.Global.AIRPLANE_MODE_ON, 0) != 0
        }.getOrDefault(false)
        val subs = runCatching { dualSim.getActiveSubscriptions() }.getOrDefault(emptyList())
        val simsArr = JSONArray()
        var anySimReady = false
        for (sub in subs) {
            val subId = sub.subscriptionId
            val mgrOk = runCatching {
                @Suppress("DEPRECATION")
                val mgr = (if (android.os.Build.VERSION.SDK_INT >= 31) {
                    context.getSystemService(SmsManager::class.java)?.createForSubscriptionId(subId)
                } else null) ?: SmsManager.getSmsManagerForSubscriptionId(subId)
                mgr != null
            }.getOrDefault(false)
            if (mgrOk) anySimReady = true
            simsArr.put(JSONObject().apply {
                put("sim_slot", sub.simSlotIndex)
                put("sub_id", subId)
                put("carrier", sub.carrierName?.toString()?.trim().orEmpty())
                put("sms_manager_ok", mgrOk)
            })
        }
        val ok = permSend && permReceive && permRead && permPhoneState && !airplaneMode && anySimReady
        return JSONObject().apply {
            put("ok", ok)
            put("perm_send", permSend)
            put("perm_receive", permReceive)
            put("perm_read", permRead)
            put("perm_phone_state", permPhoneState)
            put("airplane_mode", airplaneMode)
            put("sims", simsArr)
        }
    }

    fun sendSms(externalId: String, address: String, body: String, simSlot: Int, onStatus: (String, String?) -> Unit): Int {
        return try {
            val activeSubs = dualSim.getActiveSubscriptions()
            val subId = activeSubs.firstOrNull { it.simSlotIndex == simSlot }?.subscriptionId
            if (activeSubs.isNotEmpty() && subId == null) {
                onStatus("failed", "SIM ${simSlot + 1} unavailable")
                return 0
            }
            @Suppress("DEPRECATION")
            val smsManager = (if (android.os.Build.VERSION.SDK_INT >= 31) {
                context.getSystemService(SmsManager::class.java)?.let { base ->
                    if (subId != null) base.createForSubscriptionId(subId) else base
                }
            } else null) ?: if (subId != null) SmsManager.getSmsManagerForSubscriptionId(subId) else SmsManager.getDefault()
            onStatus("sending", null)
            val parts = smsManager.divideMessage(body)
            val makeSentIntent = { idx: Int ->
                val i = Intent("ru.gsmbridge.app.SMS_SENT")
                    .setPackage(context.packageName)
                    .putExtra("external_id", externalId)
                    .putExtra("parts_total", parts.size)
                PendingIntent.getBroadcast(
                    context,
                    "$externalId:$idx".hashCode(),
                    i,
                    PendingIntent.FLAG_ONE_SHOT or PendingIntent.FLAG_IMMUTABLE
                )
            }
            if (parts.size > 1) {
                val intents = ArrayList<PendingIntent>(parts.size)
                for (idx in parts.indices) intents.add(makeSentIntent(idx))
                smsManager.sendMultipartTextMessage(address, null, parts, intents, null)
            } else {
                smsManager.sendTextMessage(address, null, body, makeSentIntent(0), null)
            }
            // Final "sent"/"failed" arrives asynchronously via SMS_SENT broadcast receiver
            parts.size
        } catch (e: Exception) {
            onStatus("failed", "${e.javaClass.simpleName}: ${e.message}")
            0
        }
    }

    @SuppressLint("MissingPermission")
    fun sendUssd(code: String, simSlot: Int, onResult: (String, String?) -> Unit) {
        val cleanCode = code.replace(Regex("\\s+"), "")
        if (cleanCode.isEmpty()) {
            onResult("error", "Empty USSD code")
            return
        }
        val activeSubs = dualSim.getActiveSubscriptions()
        val subId = activeSubs.firstOrNull { it.simSlotIndex == simSlot }?.subscriptionId
        if (activeSubs.isNotEmpty() && subId == null) {
            onResult("error", "SIM ${simSlot + 1} unavailable")
            return
        }
        if (!ussdInFlight.compareAndSet(false, true)) {
            onResult("error", "USSD busy")
            return
        }
        val tm = context.getSystemService(Context.TELEPHONY_SERVICE) as TelephonyManager
        val subTm = if (subId != null) tm.createForSubscriptionId(subId) else tm
        val handler = Handler(Looper.getMainLooper())
        val completed = AtomicBoolean(false)
        lateinit var timeoutRunnable: Runnable
        fun finish(status: String, response: String?) {
            if (!completed.compareAndSet(false, true)) return
            handler.removeCallbacks(timeoutRunnable)
            ussdInFlight.set(false)
            onResult(status, response)
        }
        timeoutRunnable = Runnable { finish("error", "USSD timeout") }
        handler.postDelayed(timeoutRunnable, 35_000L)
        handler.post {
            try {
                subTm.sendUssdRequest(
                    cleanCode,
                    object : TelephonyManager.UssdResponseCallback() {
                        override fun onReceiveUssdResponse(
                            telephonyManager: TelephonyManager,
                            request: String,
                            response: CharSequence
                        ) {
                            finish("ok", response.toString())
                        }

                        override fun onReceiveUssdResponseFailed(
                            telephonyManager: TelephonyManager,
                            request: String,
                            failureCode: Int
                        ) {
                            finish("error", "USSD failureCode=$failureCode")
                        }
                    },
                    handler
                )
            } catch (e: Exception) {
                finish("error", "${e.javaClass.simpleName}: ${e.message}")
            }
        }
    }

    @SuppressLint("MissingPermission")
    fun readRecentCalls(limit: Int = 200): JSONArray {
        val arr = JSONArray()
        val subs = dualSim.getActiveSubscriptions()
        val projection = arrayOf(
            CallLog.Calls._ID,
            CallLog.Calls.NUMBER,
            CallLog.Calls.TYPE,
            CallLog.Calls.DATE,
            CallLog.Calls.DURATION,
            CallLog.Calls.CACHED_NAME,
            CallLog.Calls.PHONE_ACCOUNT_ID,
            CallLog.Calls.NUMBER_PRESENTATION
        )
        runCatching {
            context.contentResolver.query(
                CallLog.Calls.CONTENT_URI,
                projection,
                null,
                null,
                "${CallLog.Calls.DATE} DESC"
            )?.use { c ->
                var count = 0
                while (c.moveToNext() && count < limit) {
                    val id = c.getLong(0)
                    val presentation = c.getInt(7)
                    val number = if (presentation == CallLog.Calls.PRESENTATION_ALLOWED) (c.getString(1) ?: "") else ""
                    val type = c.getInt(2)
                    val date = c.getLong(3)
                    val duration = c.getInt(4)
                    val name = c.getString(5)
                    val accountId = c.getString(6) ?: ""
                    val direction = if (type == CallLog.Calls.OUTGOING_TYPE) "outgoing" else "incoming"
                    val status = when (type) {
                        CallLog.Calls.MISSED_TYPE -> "missed"
                        CallLog.Calls.REJECTED_TYPE -> "rejected"
                        else -> "ended"
                    }
                    val slot = dualSim.resolveSlotFromAccountId(accountId, subs)
                    arr.put(JSONObject().apply {
                        put("call_id", "android:$id")
                        put("direction", direction)
                        put("sim_slot", slot)
                        put("remote_number", number)
                        if (!name.isNullOrBlank()) put("contact_name", name)
                        put("status", status)
                        put("started_at", date)
                        put("duration_sec", duration)
                    })
                    count++
                }
            }
        }
        return arr
    }

    @SuppressLint("MissingPermission")
    fun readRecentSms(limit: Int = 150): JSONArray {
        val arr = JSONArray()
        val subs = dualSim.getActiveSubscriptions()
        val projection = arrayOf(
            Telephony.Sms._ID,
            Telephony.Sms.ADDRESS,
            Telephony.Sms.BODY,
            Telephony.Sms.DATE,
            Telephony.Sms.TYPE,
            Telephony.Sms.READ,
            Telephony.Sms.SUBSCRIPTION_ID,
            Telephony.Sms.DATE_SENT
        )
        runCatching {
            context.contentResolver.query(
                Telephony.Sms.CONTENT_URI,
                projection,
                "${Telephony.Sms.TYPE} IN (?, ?)",
                arrayOf(Telephony.Sms.MESSAGE_TYPE_INBOX.toString(), Telephony.Sms.MESSAGE_TYPE_SENT.toString()),
                "${Telephony.Sms.DATE} DESC"
            )?.use { c ->
                var count = 0
                while (c.moveToNext() && count < limit) {
                    val id = c.getLong(0)
                    val address = c.getString(1) ?: ""
                    val body = c.getString(2) ?: ""
                    val date = c.getLong(3)
                    val type = c.getInt(4)
                    val read = c.getInt(5) == 1
                    val subId = c.getInt(6)
                    val dateSent = c.getLong(7)
                    val direction = if (type == Telephony.Sms.MESSAGE_TYPE_INBOX) "incoming" else "outgoing"
                    arr.put(JSONObject().apply {
                        put("external_id", "android:$id")
                        put("direction", direction)
                        put("sim_slot", dualSim.getSlotForSubscriptionId(subId, subs))
                        put("subscription_id", subId)
                        put("address", address)
                        put("body", body)
                        put("status", if (direction == "incoming") "received" else "sent")
                        put("is_read", read)
                        put("ts", date)
                        if (dateSent > 0L) put("date_sent", dateSent)
                    })
                    count++
                }
            }
        }
        return arr
    }

    @SuppressLint("MissingPermission")
    fun readContacts(limit: Int = 500): JSONArray {
        val arr = JSONArray()
        val deduped = LinkedHashMap<String, JSONObject>()
        val projection = arrayOf(
            ContactsContract.CommonDataKinds.Phone.CONTACT_ID,
            ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME,
            ContactsContract.CommonDataKinds.Phone.NUMBER,
            ContactsContract.CommonDataKinds.Phone.NORMALIZED_NUMBER
        )
        runCatching {
            context.contentResolver.query(
                ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
                projection,
                null,
                null,
                "${ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME} ASC"
            )?.use { c ->
                while (c.moveToNext()) {
                    val cid = c.getString(0) ?: continue
                    val name = c.getString(1) ?: ""
                    val raw = c.getString(2) ?: continue
                    val normRaw = c.getString(3)?.takeIf { it.isNotBlank() } ?: raw
                    val norm = normalizePhone(normRaw)
                    if (norm.isEmpty()) continue
                    val digitsOnly = norm.removePrefix("+")
                    val phoneKey = if (digitsOnly.length >= 10) digitsOnly.takeLast(10) else norm
                    val dedupeKey = "$cid:$phoneKey"
                    val existing = deduped[dedupeKey]
                    if (existing != null) {
                        if (!existing.optString("phone_norm").startsWith("+") && norm.startsWith("+")) {
                            deduped[dedupeKey] = JSONObject().apply {
                                put("contact_id", cid)
                                put("display_name", name)
                                put("phone_display", raw)
                                put("phone_norm", norm)
                            }
                        }
                        continue
                    }
                    if (deduped.size >= limit) break
                    deduped[dedupeKey] = JSONObject().apply {
                        put("contact_id", cid)
                        put("display_name", name)
                        put("phone_display", raw)
                        put("phone_norm", norm)
                    }
                }
            }
        }
        for (item in deduped.values) arr.put(item)
        return arr
    }

    private fun normalizePhone(raw: String): String {
        val trimmed = raw.trim()
        val hasLeadingPlus = trimmed.startsWith("+")
        val digits = trimmed.filter { it.isDigit() }
        return if (hasLeadingPlus && digits.isNotEmpty()) "+$digits" else digits
    }

    /** Looks up a contact's display name on the server by phone number. */
    @SuppressLint("MissingPermission")
    fun lookupContactName(number: String): String? {
        if (number.isBlank()) return null
        return runCatching {
            val uri = Uri.withAppendedPath(ContactsContract.PhoneLookup.CONTENT_FILTER_URI, Uri.encode(number))
            context.contentResolver.query(
                uri,
                arrayOf(ContactsContract.PhoneLookup.DISPLAY_NAME),
                null,
                null,
                null
            )?.use { c -> if (c.moveToFirst()) c.getString(0)?.takeIf { it.isNotBlank() } else null }
        }.getOrNull()
    }

    /** Creates or updates a contact's display name in the server's Contacts provider. Returns contactId or null. */
    fun upsertContact(name: String, phone: String, contactId: String? = null): String? {
        if (context.checkSelfPermission(android.Manifest.permission.WRITE_CONTACTS) != PackageManager.PERMISSION_GRANTED) {
            return null
        }
        val cleanName = name.trim()
        val cleanPhone = phone.trim()
        if (cleanName.isEmpty() || cleanPhone.isEmpty()) return null
        return runCatching {
            val cr = context.contentResolver
            val existingId = contactId?.takeIf { it.isNotBlank() && it.all(Char::isDigit) }
                ?: run {
                    val uri = Uri.withAppendedPath(ContactsContract.PhoneLookup.CONTENT_FILTER_URI, Uri.encode(cleanPhone))
                    cr.query(uri, arrayOf(ContactsContract.PhoneLookup.CONTACT_ID), null, null, null)?.use { c ->
                        if (c.moveToFirst()) c.getString(0) else null
                    }
                }
            if (existingId != null) {
                val updated = cr.update(
                    ContactsContract.Data.CONTENT_URI,
                    android.content.ContentValues().apply {
                        put(ContactsContract.CommonDataKinds.StructuredName.DISPLAY_NAME, cleanName)
                        putNull(ContactsContract.CommonDataKinds.StructuredName.GIVEN_NAME)
                        putNull(ContactsContract.CommonDataKinds.StructuredName.FAMILY_NAME)
                        putNull(ContactsContract.CommonDataKinds.StructuredName.MIDDLE_NAME)
                        putNull(ContactsContract.CommonDataKinds.StructuredName.PREFIX)
                        putNull(ContactsContract.CommonDataKinds.StructuredName.SUFFIX)
                    },
                    "${ContactsContract.Data.CONTACT_ID} = ? AND ${ContactsContract.Data.MIMETYPE} = ?",
                    arrayOf(existingId, ContactsContract.CommonDataKinds.StructuredName.CONTENT_ITEM_TYPE)
                )
                if (updated > 0) return@runCatching existingId
                val rawId = cr.query(
                    ContactsContract.RawContacts.CONTENT_URI,
                    arrayOf(ContactsContract.RawContacts._ID),
                    "${ContactsContract.RawContacts.CONTACT_ID} = ? AND ${ContactsContract.RawContacts.DELETED} = 0",
                    arrayOf(existingId),
                    null
                )?.use { c -> if (c.moveToFirst()) c.getLong(0) else null }
                if (rawId != null) {
                    val ops = arrayListOf(
                        ContentProviderOperation.newInsert(ContactsContract.Data.CONTENT_URI)
                            .withValue(ContactsContract.Data.RAW_CONTACT_ID, rawId)
                            .withValue(ContactsContract.Data.MIMETYPE, ContactsContract.CommonDataKinds.StructuredName.CONTENT_ITEM_TYPE)
                            .withValue(ContactsContract.CommonDataKinds.StructuredName.DISPLAY_NAME, cleanName)
                            .build()
                    )
                    cr.applyBatch(ContactsContract.AUTHORITY, ops)
                    return@runCatching existingId
                }
            }
            val ops = arrayListOf(
                ContentProviderOperation.newInsert(ContactsContract.RawContacts.CONTENT_URI)
                    .withValue(ContactsContract.RawContacts.ACCOUNT_TYPE, null)
                    .withValue(ContactsContract.RawContacts.ACCOUNT_NAME, null)
                    .build(),
                ContentProviderOperation.newInsert(ContactsContract.Data.CONTENT_URI)
                    .withValueBackReference(ContactsContract.Data.RAW_CONTACT_ID, 0)
                    .withValue(ContactsContract.Data.MIMETYPE, ContactsContract.CommonDataKinds.StructuredName.CONTENT_ITEM_TYPE)
                    .withValue(ContactsContract.CommonDataKinds.StructuredName.DISPLAY_NAME, cleanName)
                    .build(),
                ContentProviderOperation.newInsert(ContactsContract.Data.CONTENT_URI)
                    .withValueBackReference(ContactsContract.Data.RAW_CONTACT_ID, 0)
                    .withValue(ContactsContract.Data.MIMETYPE, ContactsContract.CommonDataKinds.Phone.CONTENT_ITEM_TYPE)
                    .withValue(ContactsContract.CommonDataKinds.Phone.NUMBER, cleanPhone)
                    .withValue(ContactsContract.CommonDataKinds.Phone.TYPE, ContactsContract.CommonDataKinds.Phone.TYPE_MOBILE)
                    .build()
            )
            val res = cr.applyBatch(ContactsContract.AUTHORITY, ops)
            val rawUri = res.firstOrNull()?.uri ?: return@runCatching null
            val rawId = android.content.ContentUris.parseId(rawUri)
            cr.query(
                ContactsContract.RawContacts.CONTENT_URI,
                arrayOf(ContactsContract.RawContacts.CONTACT_ID),
                "${ContactsContract.RawContacts._ID} = ?",
                arrayOf(rawId.toString()),
                null
            )?.use { c -> if (c.moveToFirst()) c.getString(0) else null }
        }.getOrNull()
    }
}
