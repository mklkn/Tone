package ru.gsmbridge.app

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
import android.provider.Telephony
import android.telecom.TelecomManager
import android.telephony.SmsManager
import android.telephony.TelephonyManager
import org.json.JSONArray
import org.json.JSONObject

class TelephonyController(
    private val context: Context,
    private val dualSim: DualSimManager
) {

    @SuppressLint("MissingPermission")
    fun placeCall(number: String, simSlot: Int): Boolean {
        val telecom = context.getSystemService(Context.TELECOM_SERVICE) as TelecomManager
        val uri = Uri.fromParts("tel", number, null)
        val extras = Bundle()
        val handle = dualSim.getPhoneAccountHandleForSlot(simSlot)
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

    fun sendSms(externalId: String, address: String, body: String, simSlot: Int, onStatus: (String, String?) -> Unit): Int {
        return try {
            val subId = dualSim.getSubscriptionIdForSlot(simSlot)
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
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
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
        val tm = context.getSystemService(Context.TELEPHONY_SERVICE) as TelephonyManager
        val subId = dualSim.getSubscriptionIdForSlot(simSlot)
        val subTm = if (subId != null) tm.createForSubscriptionId(subId) else tm
        val handler = Handler(Looper.getMainLooper())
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
                            onResult("ok", response.toString())
                        }

                        override fun onReceiveUssdResponseFailed(
                            telephonyManager: TelephonyManager,
                            request: String,
                            failureCode: Int
                        ) {
                            onResult("error", "USSD failureCode=$failureCode")
                        }
                    },
                    handler
                )
            } catch (e: Exception) {
                onResult("error", "${e.javaClass.simpleName}: ${e.message}")
            }
        }
    }

    @SuppressLint("MissingPermission")
    fun readRecentCalls(limit: Int = 200): JSONArray {
        val arr = JSONArray()
        val projection = arrayOf(
            CallLog.Calls._ID,
            CallLog.Calls.NUMBER,
            CallLog.Calls.TYPE,
            CallLog.Calls.DATE,
            CallLog.Calls.DURATION,
            CallLog.Calls.CACHED_NAME,
            CallLog.Calls.PHONE_ACCOUNT_ID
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
                    val number = c.getString(1) ?: ""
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
                    val slot = dualSim.resolveSlotFromAccountId(accountId)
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
        val projection = arrayOf(
            Telephony.Sms._ID,
            Telephony.Sms.ADDRESS,
            Telephony.Sms.BODY,
            Telephony.Sms.DATE,
            Telephony.Sms.TYPE,
            Telephony.Sms.READ,
            Telephony.Sms.SUBSCRIPTION_ID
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
                    val direction = if (type == Telephony.Sms.MESSAGE_TYPE_INBOX) "incoming" else "outgoing"
                    arr.put(JSONObject().apply {
                        put("external_id", "android:$id")
                        put("direction", direction)
                        put("sim_slot", dualSim.getSlotForSubscriptionId(subId))
                        put("subscription_id", subId)
                        put("address", address)
                        put("body", body)
                        put("status", if (direction == "incoming") "received" else "sent")
                        put("is_read", read)
                        put("ts", date)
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
                var count = 0
                while (c.moveToNext() && count < limit) {
                    val cid = c.getString(0) ?: continue
                    val name = c.getString(1) ?: ""
                    val raw = c.getString(2) ?: continue
                    val norm = c.getString(3) ?: raw.replace(Regex("[^+0-9]"), "")
                    arr.put(JSONObject().apply {
                        put("contact_id", cid)
                        put("display_name", name)
                        put("phone_display", raw)
                        put("phone_norm", norm)
                    })
                    count++
                }
            }
        }
        return arr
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
                    },
                    "${ContactsContract.Data.CONTACT_ID} = ? AND ${ContactsContract.Data.MIMETYPE} = ?",
                    arrayOf(existingId, ContactsContract.CommonDataKinds.StructuredName.CONTENT_ITEM_TYPE)
                )
                if (updated == 0) {
                    val rawId = cr.query(
                        ContactsContract.RawContacts.CONTENT_URI,
                        arrayOf(ContactsContract.RawContacts._ID),
                        "${ContactsContract.RawContacts.CONTACT_ID} = ?",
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
                    }
                }
                existingId
            } else {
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
            }
        }.getOrNull()
    }
}
