package ru.gsmbridge.client

import android.content.Intent
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.button.MaterialButton
import org.json.JSONObject
import ru.gsmbridge.shared.MotionTokens
import ru.gsmbridge.shared.SharedHelpers
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors

class SmsThreadActivity : AppCompatActivity() {

    private lateinit var db: ClientDb
    private lateinit var prefs: ClientPrefs
    private lateinit var rv: RecyclerView
    private lateinit var msgAdapter: MsgAdapter
    @Volatile private var simSlot = 0
    @Volatile private var address = ""
    private var activeDialog: AlertDialog? = null
    private var hasLoadedInitial = false
    private var lastSeenBottomId: String? = null
    private var pendingScrollToBottom = false
    private val dbExec = Executors.newSingleThreadExecutor()
    private val eventListener: (String) -> Unit = { ev ->
        if (ev == "sms") runOnUiThread {
            if (!isFinishing && !isDestroyed) reload()
        }
    }
    private val fmt = SimpleDateFormat("dd.MM HH:mm", Locale.getDefault())

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_sms_thread)

        db = ClientDb.getInstance(this)
        prefs = ClientPrefs(this)
        applyThreadFromIntent(intent)

        findViewById<ImageButton>(R.id.btnThreadBack).setOnClickListener { finish() }
        findViewById<ImageButton>(R.id.btnThreadCall).setOnClickListener {
            if (!ClientLogic.isDialablePhone(address)) return@setOnClickListener
            if (ClientService.isToneRelayCallBlocked(prefs)) {
                Toast.makeText(this, getString(R.string.toast_tone_relay_no_turn), Toast.LENGTH_LONG).show()
                return@setOnClickListener
            }
            if (!ClientService.connected || !ClientService.phoneOnline || ClientService.instance?.dial(address, simSlot) != true) {
                Toast.makeText(this, getString(R.string.toast_server_offline), Toast.LENGTH_SHORT).show()
            }
        }
        findViewById<ImageButton>(R.id.btnThreadClear).setOnClickListener {
            activeDialog?.dismiss()
            val dlg = AlertDialog.Builder(this)
                .setTitle(getString(R.string.sms_clear_title))
                .setMessage(getString(R.string.sms_clear_msg, address, simSlot + 1))
                .setPositiveButton(getString(R.string.btn_clear)) { _, _ ->
                    runDb {
                        db.deleteSmsThread(simSlot, address)
                        reloadSync()
                    }
                }
                .setNegativeButton(getString(R.string.btn_cancel), null)
                .show()
            activeDialog = dlg
            dlg.setOnDismissListener { if (activeDialog === dlg) activeDialog = null }
        }

        rv = findViewById(R.id.rvMessages)
        rv.layoutManager = LinearLayoutManager(this).apply { stackFromEnd = true }
        msgAdapter = MsgAdapter { msg ->
            val body = msg.optString("body")
            val actions = listOf(getString(R.string.sms_copy_text), getString(R.string.sms_delete_msg))
            activeDialog?.dismiss()
            val menuDlg = ClientDialogs.showActionMenu(
                context = this,
                title = getString(R.string.sms_msg_title),
                items = actions,
                destructiveIndices = setOf(1)
            ) { which ->
                if (which == 0) {
                    SharedHelpers.copySensitiveToClipboard(this, "SMS", body)
                    Toast.makeText(this, getString(R.string.toast_copied), Toast.LENGTH_SHORT).show()
                } else {
                    val extId = msg.optString("external_id")
                    runDb {
                        db.deleteSms(extId)
                        reloadSync()
                    }
                }
            }
            activeDialog = menuDlg
            menuDlg.setOnDismissListener { if (activeDialog === menuDlg) activeDialog = null }
        }
        rv.adapter = msgAdapter

        val etReply = findViewById<EditText>(R.id.etReply)
        findViewById<ImageButton>(R.id.btnReplySend).setOnClickListener {
            val text = etReply.text.toString().trim()
            if (text.isNotEmpty() && address.isNotEmpty()) {
                val svc = ClientService.instance
                if (svc == null || !ClientService.connected || !ClientService.phoneOnline) {
                    Toast.makeText(this, getString(R.string.toast_server_offline), Toast.LENGTH_SHORT).show()
                    return@setOnClickListener
                }
                svc.sendSms(address, text, simSlot)
                etReply.setText("")
                pendingScrollToBottom = true
                reload()
            }
        }

    }

    private fun applyThreadFromIntent(intent: Intent) {
        simSlot = intent.getIntExtra("sim_slot", prefs.defaultSimSlot)
        address = ClientLogic.normalizeSmsAddress(intent.getStringExtra("address") ?: "")
        hasLoadedInitial = false
        lastSeenBottomId = null
        pendingScrollToBottom = true
        findViewById<TextView>(R.id.tvThreadTitle).text = address
        val sub = findViewById<TextView>(R.id.tvThreadSub)
        sub.text = prefs.formatSimShort(simSlot)
        sub.setTextColor(ContextCompat.getColor(this, simColors(simSlot).first))
        findViewById<ImageButton>(R.id.btnThreadCall).visibility =
            if (ClientLogic.isDialablePhone(address)) View.VISIBLE else View.GONE
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        applyThreadFromIntent(intent)
        ClientNotifications.setActiveSmsThread(simSlot, address)
        reload()
    }

    override fun onResume() {
        super.onResume()
        ClientNotifications.setActiveSmsThread(simSlot, address)
        ClientService.addEventListener(eventListener)
        reload()
    }

    override fun onPause() {
        ClientNotifications.setActiveSmsThread(null, null)
        ClientService.removeEventListener(eventListener)
        super.onPause()
    }

    private fun runDb(block: () -> Unit) {
        if (isFinishing || isDestroyed || dbExec.isShutdown) return
        runCatching { dbExec.execute(block) }
    }

    private fun reload() {
        runDb { reloadSync() }
    }

    private data class MsgItem(
        val raw: JSONObject,
        val key: String,
        val snapshot: String,
        val incoming: Boolean,
        val body: String,
        val otp: String?,
        val meta: String
    )

    private fun buildMsgItems(items: List<JSONObject>): List<MsgItem> = items.map { m ->
        val incoming = m.optString("direction") == "incoming"
        val body = m.optString("body")
        val time = fmt.format(Date(m.optLong("ts")))
        val rawStatus = m.optString("status")
        val statusMark = when (rawStatus) {
            "queued", "sending" -> "⏳"
            "sent", "delivered" -> "✓"
            "failed" -> "⚠"
            else -> rawStatus
        }
        MsgItem(
            raw = m,
            key = m.optString("external_id").ifBlank { "${m.optLong("ts")}:${m.optString("direction")}" },
            snapshot = m.toString(),
            incoming = incoming,
            body = body,
            otp = ClientLogic.extractOtpCode(body),
            meta = if (incoming) time else "$time · $statusMark"
        )
    }

    private fun computeMsgDiff(oldItems: List<MsgItem>, newItems: List<MsgItem>): DiffUtil.DiffResult =
        DiffUtil.calculateDiff(object : DiffUtil.Callback() {
            override fun getOldListSize(): Int = oldItems.size
            override fun getNewListSize(): Int = newItems.size
            override fun areItemsTheSame(o: Int, n: Int): Boolean = oldItems[o].key == newItems[n].key
            override fun areContentsTheSame(o: Int, n: Int): Boolean = oldItems[o].snapshot == newItems[n].snapshot
        })

    private fun reloadSync() {
        val targetSlot = simSlot
        val targetAddr = address
        val contactName = db.lookupContactName(targetAddr)
        val (readIds, maxTs) = db.markThreadRead(targetSlot, targetAddr)
        if (maxTs > 0L) {
            ClientService.instance?.markSmsRead(readIds, targetSlot, targetAddr, maxTs)
        }
        val rawItems = db.listSmsThread(targetSlot, targetAddr)
        val newItems = buildMsgItems(rawItems)
        val prevItems = msgAdapter.currentSnapshot()
        val diff = computeMsgDiff(prevItems, newItems)
        val newLastId = rawItems.lastOrNull()?.optString("external_id")
        runOnUiThread {
            if (isFinishing || isDestroyed) return@runOnUiThread
            if (targetSlot != simSlot || targetAddr != address) return@runOnUiThread
            findViewById<TextView>(R.id.tvThreadTitle).text = contactName ?: targetAddr
            findViewById<TextView>(R.id.tvThreadSub).text =
                "${if (contactName != null) "$targetAddr · " else ""}${prefs.formatSimShort(targetSlot)}"
            ClientService.cancelSmsNotification(this, targetSlot, targetAddr)
            val lm = rv.layoutManager as? LinearLayoutManager
            val prevCount = msgAdapter.itemCount
            val lastVisible = lm?.findLastVisibleItemPosition() ?: RecyclerView.NO_POSITION
            val nearBottom = prevCount == 0 || lastVisible >= prevCount - 2
            val newMessageArrived = newLastId != null && newLastId != lastSeenBottomId
            msgAdapter.applyPrecomputed(prevItems, newItems, diff)
            val shouldScroll = !hasLoadedInitial || pendingScrollToBottom || (newMessageArrived && nearBottom)
            hasLoadedInitial = true
            pendingScrollToBottom = false
            lastSeenBottomId = newLastId
            if (shouldScroll && newItems.isNotEmpty()) rv.scrollToPosition(newItems.size - 1)
        }
    }

    override fun onDestroy() {
        activeDialog?.dismiss()
        activeDialog = null
        ClientService.removeEventListener(eventListener)
        dbExec.shutdown()
        super.onDestroy()
    }

    private inner class MsgAdapter(
        private val onLong: (JSONObject) -> Unit
    ) : RecyclerView.Adapter<MsgAdapter.VH>() {

        @Volatile private var data: List<MsgItem> = emptyList()

        fun currentSnapshot(): List<MsgItem> = data

        fun applyPrecomputed(expectedOld: List<MsgItem>, newItems: List<MsgItem>, diff: DiffUtil.DiffResult) {
            val effectiveDiff = if (data === expectedOld) diff else computeMsgDiff(data, newItems)
            data = newItems
            effectiveDiff.dispatchUpdatesTo(this)
        }

        inner class VH(
            val root: LinearLayout,
            val bubble: LinearLayout,
            val tvBody: TextView,
            val btnOtpChip: MaterialButton,
            val tvMeta: TextView
        ) : RecyclerView.ViewHolder(root)

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
            val d = parent.resources.displayMetrics.density
            val root = LinearLayout(parent.context).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                setPadding(0, (4 * d).toInt(), 0, (4 * d).toInt())
            }
            val bubble = LinearLayout(parent.context).apply {
                orientation = LinearLayout.VERTICAL
                setPadding((14 * d).toInt(), (10 * d).toInt(), (14 * d).toInt(), (9 * d).toInt())
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            }
            val tvBody = TextView(parent.context).apply {
                textSize = 15f
                setLineSpacing(0f, 1.15f)
                setTextColor(ContextCompat.getColor(parent.context, R.color.on_surface))
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                )
                maxWidth = (parent.resources.displayMetrics.widthPixels * 0.78).toInt()
            }
            val btnOtpChip = MaterialButton(parent.context).apply {
                textSize = 12.5f
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                fontFeatureSettings = "tnum"
                isAllCaps = false
                insetTop = 0
                insetBottom = 0
                minHeight = (36 * d).toInt()
                minimumHeight = minHeight
                cornerRadius = (10 * d).toInt()
                elevation = 0f
                stateListAnimator = null
                setPadding((12 * d).toInt(), 0, (12 * d).toInt(), 0)
                setIconResource(R.drawable.ic_copy)
                iconGravity = MaterialButton.ICON_GRAVITY_TEXT_START
                iconSize = (15 * d).toInt()
                iconPadding = (6 * d).toInt()
                iconTint = ContextCompat.getColorStateList(parent.context, R.color.on_primary)
                backgroundTintList = ContextCompat.getColorStateList(parent.context, R.color.primary)
                setTextColor(ContextCompat.getColor(parent.context, R.color.on_primary))
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    (36 * d).toInt()
                ).apply { topMargin = (8 * d).toInt() }
                MotionTokens.attachPressSquash(this, 0.95f)
                visibility = View.GONE
            }
            val tvMeta = TextView(parent.context).apply {
                textSize = 11f
                fontFeatureSettings = "tnum"
                setTextColor(ContextCompat.getColor(parent.context, R.color.on_surface_muted))
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = (4 * d).toInt() }
            }
            bubble.addView(tvBody)
            bubble.addView(btnOtpChip)
            bubble.addView(tvMeta)
            root.addView(bubble)
            return VH(root, bubble, tvBody, btnOtpChip, tvMeta)
        }

        override fun getItemCount(): Int = data.size

        override fun onBindViewHolder(h: VH, pos: Int) {
            val m = data[pos]
            val incoming = m.incoming
            val d = resources.displayMetrics.density
            h.root.gravity = if (incoming) Gravity.START else Gravity.END
            val r = 18 * d
            val tail = 4 * d
            h.bubble.background = GradientDrawable().apply {
                setColor(ContextCompat.getColor(this@SmsThreadActivity, if (incoming) R.color.surface_high else R.color.primary_container))
                cornerRadii = if (incoming) {
                    floatArrayOf(r, r, r, r, r, r, tail, tail)
                } else {
                    floatArrayOf(r, r, r, r, tail, tail, r, r)
                }
            }
            h.tvBody.setTextColor(ContextCompat.getColor(this@SmsThreadActivity, if (incoming) R.color.on_surface else R.color.on_primary_container))
            h.tvBody.text = m.body
            h.tvMeta.text = m.meta
            val otp = m.otp
            if (otp != null) {
                h.btnOtpChip.visibility = View.VISIBLE
                h.btnOtpChip.text = otp
                h.btnOtpChip.setOnClickListener {
                    SharedHelpers.copySensitiveToClipboard(this@SmsThreadActivity, "OTP Code", otp)
                    Toast.makeText(this@SmsThreadActivity, getString(R.string.toast_otp_copied_generic), Toast.LENGTH_SHORT).show()
                }
            } else {
                h.btnOtpChip.visibility = View.GONE
            }
            h.bubble.setOnClickListener {
                if (otp != null) {
                    SharedHelpers.copySensitiveToClipboard(this@SmsThreadActivity, "OTP Code", otp)
                    Toast.makeText(this@SmsThreadActivity, getString(R.string.toast_otp_copied_generic), Toast.LENGTH_SHORT).show()
                }
            }
            h.bubble.setOnLongClickListener { onLong(m.raw); true }
        }
    }
}
