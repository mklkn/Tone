package ru.gsmbridge.client

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.text.InputType
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import org.json.JSONObject
import ru.gsmbridge.shared.SetupUi
import java.util.concurrent.ExecutorService

/** Owns Tone Client context menus, contact editor, new SMS, and USSD dialogs. */
internal object ClientDialogs {

    private fun runDb(activity: AppCompatActivity, dbExec: ExecutorService, block: () -> Unit) {
        if (activity.isFinishing || activity.isDestroyed || dbExec.isShutdown) return
        runCatching { dbExec.execute(block) }
    }

    fun showActionMenu(
        context: Context,
        title: String,
        items: List<String>,
        destructiveIndices: Set<Int> = emptySet(),
        onSelect: (Int) -> Unit
    ): AlertDialog {
        return SetupUi.showActionMenu(
            context = context,
            title = title,
            items = items,
            surfaceHighColor = ContextCompat.getColor(context, R.color.surface_high),
            outlineColor = ContextCompat.getColor(context, R.color.outline),
            onSurfaceColor = ContextCompat.getColor(context, R.color.on_surface),
            dangerBgColor = ContextCompat.getColor(context, R.color.danger_bg),
            dangerTextColor = ContextCompat.getColor(context, R.color.danger_text),
            destructiveIndices = destructiveIndices,
            onSelect = onSelect
        )
    }

    fun showSmsThreadActions(
        activity: AppCompatActivity,
        title: String,
        subtitle: String?,
        hasUnread: Boolean,
        onOpen: () -> Unit,
        onMarkRead: () -> Unit,
        onCopy: () -> Unit,
        onSelectMultiple: () -> Unit,
        onDelete: () -> Unit
    ): AlertDialog {
        val entries = mutableListOf<Pair<String, () -> Unit>>()
        entries.add(activity.getString(R.string.sms_thread_action_open) to onOpen)
        if (hasUnread) {
            entries.add(activity.getString(R.string.sms_thread_action_mark_read) to onMarkRead)
        }
        entries.add(activity.getString(R.string.sms_thread_action_copy) to onCopy)
        entries.add(activity.getString(R.string.action_select_multiple) to onSelectMultiple)
        val deleteIdx = entries.size
        entries.add(activity.getString(R.string.sms_thread_action_delete) to onDelete)
        val header = if (!subtitle.isNullOrBlank() && subtitle != title) "$title · $subtitle" else title
        return showActionMenu(
            context = activity,
            title = header,
            items = entries.map { it.first },
            destructiveIndices = setOf(deleteIdx)
        ) { which ->
            entries.getOrNull(which)?.second?.invoke()
        }
    }

    fun showHistoryActions(
        activity: AppCompatActivity,
        prefs: ClientPrefs,
        db: ClientDb,
        dbExec: ExecutorService,
        item: JSONObject,
        openSmsThread: (Int, String) -> Unit,
        onContactChanged: () -> Unit,
        onHistoryChanged: () -> Unit,
        onSelectMultiple: () -> Unit = {},
        onDialogShown: ((AlertDialog) -> Unit)? = null
    ) {
        val remote = item.optString("remote_number")
        val rawSlot = item.optInt("sim_slot", 0)
        val slot = ClientLogic.resolveSelectedSim(rawSlot, prefs.activeSimSlots)
        val callId = item.optString("call_id")
        runDb(activity, dbExec) {
            val existing = db.lookupContact(remote)
            activity.runOnUiThread {
                if (activity.isFinishing || activity.isDestroyed) return@runOnUiThread
                val contactActionLabel = activity.getString(
                    if (existing != null) R.string.contact_action_edit else R.string.contact_action_create
                )
                val actions = listOf(
                    activity.getString(R.string.history_action_call, slot + 1),
                    activity.getString(R.string.history_action_sms, slot + 1),
                    contactActionLabel,
                    activity.getString(R.string.history_action_copy),
                    activity.getString(R.string.action_select_multiple),
                    activity.getString(R.string.history_action_delete)
                )
                val title = existing?.optString("display_name")?.takeIf { it.isNotBlank() }
                    ?: ClientLogic.optCleanString(item, "contact_name")
                    ?: remote
                val menuDlg = showActionMenu(activity, title, actions, destructiveIndices = setOf(5)) { which ->
                    when (which) {
                        0 -> {
                            if (ClientService.isToneRelayCallBlocked(prefs)) {
                                Toast.makeText(activity, activity.getString(R.string.toast_tone_relay_no_turn), Toast.LENGTH_LONG).show()
                            } else if (!ClientService.connected || !ClientService.phoneOnline || ClientService.instance?.dial(remote, slot) != true) {
                                Toast.makeText(activity, activity.getString(R.string.toast_server_offline), Toast.LENGTH_SHORT).show()
                            }
                        }
                        1 -> openSmsThread(slot, remote)
                        2 -> if (existing != null) {
                            val dlg = showContactEditor(
                                activity = activity,
                                db = db,
                                dbExec = dbExec,
                                existingId = existing.optString("contact_id"),
                                initialName = existing.optString("display_name"),
                                initialPhone = existing.optString("phone_display").ifBlank { remote },
                                lockPhone = true,
                                onSaved = onContactChanged
                            )
                            onDialogShown?.invoke(dlg)
                        } else {
                            val dlg = showContactEditor(
                                activity = activity,
                                db = db,
                                dbExec = dbExec,
                                existingId = null,
                                initialName = "",
                                initialPhone = remote,
                                lockPhone = false,
                                onSaved = onContactChanged
                            )
                            onDialogShown?.invoke(dlg)
                        }
                        3 -> {
                            val cm = activity.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                            cm.setPrimaryClip(ClipData.newPlainText("Phone", remote))
                            Toast.makeText(activity, activity.getString(R.string.toast_copied_val, remote), Toast.LENGTH_SHORT).show()
                        }
                        4 -> onSelectMultiple()
                        5 -> {
                            runDb(activity, dbExec) {
                                db.deleteCall(callId)
                                activity.runOnUiThread {
                                    if (!activity.isFinishing && !activity.isDestroyed) onHistoryChanged()
                                }
                            }
                        }
                    }
                }
                onDialogShown?.invoke(menuDlg)
            }
        }
    }

    fun showContactEditor(
        activity: AppCompatActivity,
        db: ClientDb,
        dbExec: ExecutorService,
        existingId: String?,
        initialName: String,
        initialPhone: String,
        lockPhone: Boolean,
        onSaved: () -> Unit
    ): AlertDialog {
        val d = activity.resources.displayMetrics.density
        val padH = (20 * d).toInt()
        val padIn = (14 * d).toInt()
        val box = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(padH, (12 * d).toInt(), padH, (4 * d).toInt())
        }
        val etName = EditText(activity).apply {
            hint = activity.getString(R.string.contact_hint_name)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_WORDS
            setText(initialName)
            setSelection(text.length)
            setBackgroundResource(R.drawable.bg_card)
            setPadding(padIn, (12 * d).toInt(), padIn, (12 * d).toInt())
            setTextColor(ContextCompat.getColor(activity, R.color.on_surface))
            setHintTextColor(ContextCompat.getColor(activity, R.color.on_surface_muted))
        }
        val etPhone = EditText(activity).apply {
            hint = activity.getString(R.string.contact_hint_phone)
            inputType = InputType.TYPE_CLASS_PHONE
            setText(initialPhone)
            isEnabled = !lockPhone
            setBackgroundResource(R.drawable.bg_card)
            setPadding(padIn, (12 * d).toInt(), padIn, (12 * d).toInt())
            setTextColor(ContextCompat.getColor(activity, if (lockPhone) R.color.on_surface_muted else R.color.on_surface))
            setHintTextColor(ContextCompat.getColor(activity, R.color.on_surface_muted))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = (10 * d).toInt() }
        }
        box.addView(etName)
        box.addView(etPhone)
        return AlertDialog.Builder(activity)
            .setTitle(activity.getString(if (existingId != null) R.string.contact_edit_title else R.string.contact_new_title))
            .setView(box)
            .setPositiveButton(activity.getString(R.string.btn_save)) { _, _ ->
                val name = etName.text.toString().trim()
                val phone = if (lockPhone) initialPhone.trim() else ClientLogic.normalizePhone(etPhone.text.toString())
                if (name.isEmpty() || phone.isEmpty()) {
                    Toast.makeText(activity, activity.getString(R.string.toast_fill_name_phone), Toast.LENGTH_SHORT).show()
                    return@setPositiveButton
                }
                runDb(activity, dbExec) {
                    if (existingId != null) {
                        db.updateContactName(existingId, name)
                        ClientService.instance?.upsertContactOnServer(name, phone, existingId)
                    } else {
                        db.addLocalContact(name, phone)
                        ClientService.instance?.upsertContactOnServer(name, phone)
                    }
                    activity.runOnUiThread {
                        if (!activity.isFinishing && !activity.isDestroyed) onSaved()
                    }
                }
            }
            .setNegativeButton(activity.getString(R.string.btn_cancel), null)
            .show()
    }

    fun showContactActions(
        activity: AppCompatActivity,
        prefs: ClientPrefs,
        db: ClientDb,
        dbExec: ExecutorService,
        item: JSONObject,
        openSmsThread: (Int, String) -> Unit,
        onContactChanged: () -> Unit,
        onSelectMultiple: () -> Unit = {},
        onDialogShown: ((AlertDialog) -> Unit)? = null
    ) {
        val cid = item.optString("contact_id")
        val name = item.optString("display_name")
        val num = item.optString("phone_display")
        val actions = listOf(
            activity.getString(R.string.contact_action_call),
            activity.getString(R.string.contact_action_sms),
            activity.getString(R.string.contact_action_edit),
            activity.getString(R.string.action_select_multiple),
            activity.getString(R.string.contact_action_delete)
        )
        val menuDlg = showActionMenu(activity, name.ifBlank { num }, actions, destructiveIndices = setOf(4)) { which ->
            when (which) {
                0 -> {
                    val slot = ClientLogic.resolveSelectedSim(prefs.defaultSimSlot, prefs.activeSimSlots)
                    if (ClientService.isToneRelayCallBlocked(prefs)) {
                        Toast.makeText(activity, activity.getString(R.string.toast_tone_relay_no_turn), Toast.LENGTH_LONG).show()
                    } else if (!ClientService.connected || !ClientService.phoneOnline || ClientService.instance?.dial(num, slot) != true) {
                        Toast.makeText(activity, activity.getString(R.string.toast_server_offline), Toast.LENGTH_SHORT).show()
                    }
                }
                1 -> openSmsThread(ClientLogic.resolveSelectedSim(prefs.defaultSimSlot, prefs.activeSimSlots), num)
                2 -> {
                    val dlg = showContactEditor(
                        activity = activity,
                        db = db,
                        dbExec = dbExec,
                        existingId = cid,
                        initialName = name,
                        initialPhone = num,
                        lockPhone = true,
                        onSaved = onContactChanged
                    )
                    onDialogShown?.invoke(dlg)
                }
                3 -> onSelectMultiple()
                4 -> {
                    val dlg = AlertDialog.Builder(activity)
                        .setTitle(activity.getString(R.string.contact_delete_title))
                        .setMessage(activity.getString(R.string.contact_delete_msg, name, num))
                        .setPositiveButton(activity.getString(R.string.btn_delete)) { _, _ ->
                            runDb(activity, dbExec) {
                                db.deleteContact(cid)
                                activity.runOnUiThread {
                                    if (!activity.isFinishing && !activity.isDestroyed) onContactChanged()
                                }
                            }
                        }
                        .setNegativeButton(activity.getString(R.string.btn_cancel), null)
                        .show()
                    onDialogShown?.invoke(dlg)
                }
            }
        }
        onDialogShown?.invoke(menuDlg)
    }

    fun showNewSmsDialog(
        activity: AppCompatActivity,
        prefs: ClientPrefs,
        smsSimSlot: Int,
        openSmsThread: (Int, String) -> Unit
    ): AlertDialog {
        val d = activity.resources.displayMetrics.density
        val padH = (20 * d).toInt()
        val padIn = (14 * d).toInt()
        val box = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(padH, (12 * d).toInt(), padH, (4 * d).toInt())
        }
        val et = EditText(activity).apply {
            hint = activity.getString(R.string.sms_new_hint)
            setBackgroundResource(R.drawable.bg_card)
            setPadding(padIn, (12 * d).toInt(), padIn, (12 * d).toInt())
            setTextColor(ContextCompat.getColor(activity, R.color.on_surface))
            setHintTextColor(ContextCompat.getColor(activity, R.color.on_surface_muted))
        }
        box.addView(et)
        return AlertDialog.Builder(activity)
            .setTitle(activity.getString(R.string.sms_new_title, prefs.formatSimShort(smsSimSlot)))
            .setView(box)
            .setPositiveButton(activity.getString(R.string.btn_open_chat)) { _, _ ->
                val addr = ClientLogic.normalizeSmsAddress(et.text.toString())
                if (addr.isNotEmpty()) openSmsThread(smsSimSlot, addr)
            }
            .setNegativeButton(activity.getString(R.string.btn_cancel), null)
            .show()
    }

    fun showPendingUssdPopup(activity: AppCompatActivity, prefs: ClientPrefs): AlertDialog? {
        val res = ClientService.consumePendingUssdResult() ?: return null
        val code = res.optString("code").trim()
        val slot = res.optInt("sim_slot", 0)
        val rawBody = res.optString("response").trim().takeIf { it.isNotEmpty() && it != "null" }
            ?: res.optString("status").trim().ifBlank { activity.getString(R.string.ussd_empty_response) }
        val body = when {
            rawBody == "USSD failureCode=-1" -> "$rawBody\n\n${activity.getString(R.string.ussd_fail_hint_neg1)}"
            rawBody == "USSD failureCode=-2" -> "$rawBody\n\n${activity.getString(R.string.ussd_fail_hint_neg2)}"
            else -> rawBody
        }
        val title = if (code.isNotEmpty()) {
            "$code (${prefs.formatSimShort(slot)})"
        } else {
            activity.getString(R.string.ussd_result_title)
        }
        return AlertDialog.Builder(activity)
            .setTitle(title)
            .setMessage(body)
            .setPositiveButton(android.R.string.ok, null)
            .show()
    }
}
