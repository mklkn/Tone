package ru.gsmbridge.client

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Bundle
import android.view.Gravity
import android.view.ViewGroup
import android.widget.EditText
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors

class SmsThreadActivity : AppCompatActivity() {

    private lateinit var db: ClientDb
    private lateinit var prefs: ClientPrefs
    private lateinit var rv: RecyclerView
    private lateinit var msgAdapter: MsgAdapter
    private var simSlot = 0
    private var address = ""
    private val dbExec = Executors.newSingleThreadExecutor()
    private val eventListener: (String) -> Unit = { ev ->
        if (ev == "sms") runOnUiThread { reload() }
    }
    private val fmt = SimpleDateFormat("dd.MM HH:mm", Locale.getDefault())

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_sms_thread)

        db = ClientDb(this)
        prefs = ClientPrefs(this)
        simSlot = intent.getIntExtra("sim_slot", prefs.defaultSimSlot)
        address = ClientLogic.normalizeSmsAddress(intent.getStringExtra("address") ?: "")

        findViewById<TextView>(R.id.tvThreadTitle).text = address
        val sub = findViewById<TextView>(R.id.tvThreadSub)
        sub.text = prefs.formatSimShort(simSlot)
        sub.setTextColor(ContextCompat.getColor(this, simColors(simSlot).first))

        findViewById<ImageButton>(R.id.btnThreadBack).setOnClickListener { finish() }
        findViewById<ImageButton>(R.id.btnThreadCall).setOnClickListener {
            if (!ClientService.connected || !ClientService.phoneOnline || ClientService.instance?.dial(address, simSlot) != true) {
                Toast.makeText(this, getString(R.string.toast_server_offline), Toast.LENGTH_SHORT).show()
            }
        }
        findViewById<ImageButton>(R.id.btnThreadClear).setOnClickListener {
            AlertDialog.Builder(this)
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
        }

        rv = findViewById(R.id.rvMessages)
        rv.layoutManager = LinearLayoutManager(this).apply { stackFromEnd = true }
        msgAdapter = MsgAdapter { msg ->
            val body = msg.optString("body")
            val actions = listOf(getString(R.string.sms_copy_text), getString(R.string.sms_delete_msg))
            ClientDialogs.showActionMenu(
                context = this,
                title = getString(R.string.sms_msg_title),
                items = actions,
                destructiveIndices = setOf(1)
            ) { which ->
                if (which == 0) {
                    val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                    cm.setPrimaryClip(ClipData.newPlainText("SMS", body))
                    Toast.makeText(this, getString(R.string.toast_copied), Toast.LENGTH_SHORT).show()
                } else {
                    val extId = msg.optString("external_id")
                    runDb {
                        db.deleteSms(extId)
                        reloadSync()
                    }
                }
            }
        }
        rv.adapter = msgAdapter

        val etReply = findViewById<EditText>(R.id.etReply)
        findViewById<ImageButton>(R.id.btnReplySend).setOnClickListener {
            val text = etReply.text.toString().trim()
            if (text.isNotEmpty() && address.isNotEmpty()) {
                if (!ClientService.connected || !ClientService.phoneOnline) {
                    Toast.makeText(this, getString(R.string.toast_server_offline), Toast.LENGTH_SHORT).show()
                    return@setOnClickListener
                }
                ClientService.instance?.sendSms(address, text, simSlot)
                etReply.setText("")
                reload()
            }
        }

    }

    override fun onResume() {
        super.onResume()
        ClientService.addEventListener(eventListener)
        reload()
    }

    override fun onPause() {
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

    private fun reloadSync() {
        val contactName = db.lookupContactName(address)
        val (readIds, maxTs) = db.markThreadRead(simSlot, address)
        if (maxTs > 0L) {
            ClientService.instance?.markSmsRead(readIds, simSlot, address, maxTs)
        }
        val items = db.listSmsThread(simSlot, address)
        runOnUiThread {
            if (isFinishing || isDestroyed) return@runOnUiThread
            findViewById<TextView>(R.id.tvThreadTitle).text = contactName ?: address
            findViewById<TextView>(R.id.tvThreadSub).text =
                "${if (contactName != null) "$address · " else ""}${prefs.formatSimShort(simSlot)}"
            ClientService.cancelSmsNotification(this, simSlot, address)
            msgAdapter.update(items)
            if (items.isNotEmpty()) rv.scrollToPosition(items.size - 1)
        }
    }

    override fun onDestroy() {
        ClientService.removeEventListener(eventListener)
        dbExec.shutdown()
        super.onDestroy()
    }

    private inner class MsgAdapter(
        private val onLong: (JSONObject) -> Unit
    ) : RecyclerView.Adapter<MsgAdapter.VH>() {

        private var data: List<JSONObject> = emptyList()

        fun update(items: List<JSONObject>) {
            data = items
            notifyDataSetChanged()
        }

        inner class VH(val root: LinearLayout, val bubble: LinearLayout, val tvBody: TextView, val tvMeta: TextView) : RecyclerView.ViewHolder(root)

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
            val root = LinearLayout(parent.context).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                setPadding(0, 6, 0, 6)
            }
            val bubble = LinearLayout(parent.context).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(28, 18, 28, 16)
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            }
            val tvBody = TextView(parent.context).apply {
                textSize = 15f
                setTextColor(ContextCompat.getColor(parent.context, R.color.on_surface))
                maxWidth = (parent.resources.displayMetrics.widthPixels * 0.76).toInt()
            }
            val tvMeta = TextView(parent.context).apply {
                textSize = 11f
                setTextColor(ContextCompat.getColor(parent.context, R.color.on_surface_muted))
            }
            bubble.addView(tvBody)
            bubble.addView(tvMeta)
            root.addView(bubble)
            return VH(root, bubble, tvBody, tvMeta)
        }

        override fun getItemCount(): Int = data.size

        override fun onBindViewHolder(h: VH, pos: Int) {
            val m = data[pos]
            val incoming = m.optString("direction") == "incoming"
            h.root.gravity = if (incoming) Gravity.START else Gravity.END
            h.bubble.setBackgroundResource(if (incoming) R.drawable.bg_bubble_in else R.drawable.bg_bubble_out)
            h.tvBody.setTextColor(ContextCompat.getColor(this@SmsThreadActivity, if (incoming) R.color.on_surface else R.color.on_primary_container))
            val body = m.optString("body")
            val otp = ClientLogic.extractOtpCode(body)
            h.tvBody.text = body
            val time = fmt.format(Date(m.optLong("ts")))
            val meta = if (incoming) time else "$time · ${m.optString("status")}"
            h.tvMeta.text = if (otp != null) "$meta · ${getString(R.string.sms_tap_copy_otp, otp)}" else meta
            h.bubble.setOnClickListener {
                if (otp != null) {
                    val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                    cm.setPrimaryClip(ClipData.newPlainText("OTP Code", otp))
                    Toast.makeText(this@SmsThreadActivity, getString(R.string.toast_otp_copied, otp), Toast.LENGTH_SHORT).show()
                }
            }
            h.bubble.setOnLongClickListener { onLong(m); true }
        }
    }
}
