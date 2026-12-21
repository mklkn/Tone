package ru.gsmbridge.client

import android.content.Context
import android.graphics.Typeface
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.RecyclerView
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date

internal class RowViews(
    val root: LinearLayout,
    val avatarBox: FrameLayout,
    val avatar: TextView,
    val avatarIcon: ImageView,
    val title: TextView,
    val sub: TextView,
    val meta: TextView,
    val unreadBadge: TextView,
    val actionBtn: ImageButton
)

internal fun simColors(slot: Int): Pair<Int, Int> = when (slot.mod(ClientLogic.MAX_SIM_SLOTS)) {
    1 -> R.color.sim2 to R.color.sim2_bg
    2 -> R.color.sim3 to R.color.sim3_bg
    3 -> R.color.sim4 to R.color.sim4_bg
    else -> R.color.sim1 to R.color.sim1_bg
}

internal sealed class HistoryEntry {
    data class Header(val title: String) : HistoryEntry()
    data class Row(val obj: JSONObject) : HistoryEntry()
}

internal fun buildRowViews(ctx: Context): RowViews {
    val d = ctx.resources.displayMetrics.density
    val root = LinearLayout(ctx).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        layoutParams = ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        setPadding((10 * d).toInt(), (10 * d).toInt(), (10 * d).toInt(), (10 * d).toInt())
        isClickable = true
        isFocusable = true
        val ta = ctx.obtainStyledAttributes(intArrayOf(android.R.attr.selectableItemBackground))
        background = ta.getDrawable(0)
        ta.recycle()
    }
    val avatarBox = FrameLayout(ctx).apply {
        val sz = (44 * d).toInt()
        layoutParams = LinearLayout.LayoutParams(sz, sz)
        setBackgroundResource(R.drawable.bg_avatar)
    }
    val avatar = TextView(ctx).apply {
        layoutParams = FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        gravity = Gravity.CENTER
        textSize = 16f
        setTextColor(ContextCompat.getColor(ctx, R.color.on_primary_container))
    }
    val avatarIcon = ImageView(ctx).apply {
        val iconSz = (24 * d).toInt()
        layoutParams = FrameLayout.LayoutParams(iconSz, iconSz, Gravity.CENTER)
        visibility = View.GONE
    }
    avatarBox.addView(avatar)
    avatarBox.addView(avatarIcon)

    val mid = LinearLayout(ctx).apply {
        orientation = LinearLayout.VERTICAL
        layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
            marginStart = (12 * d).toInt()
            marginEnd = (8 * d).toInt()
        }
    }
    val title = TextView(ctx).apply {
        textSize = 15f
        setTextColor(ContextCompat.getColor(ctx, R.color.on_surface))
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
    }
    val sub = TextView(ctx).apply {
        textSize = 12f
        setTextColor(ContextCompat.getColor(ctx, R.color.on_surface_muted))
        maxLines = 2
        ellipsize = TextUtils.TruncateAt.END
    }
    val metaCol = LinearLayout(ctx).apply {
        orientation = LinearLayout.VERTICAL
        gravity = Gravity.END
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
    }
    val meta = TextView(ctx).apply {
        textSize = 11f
        gravity = Gravity.END
        setTextColor(ContextCompat.getColor(ctx, R.color.on_surface_muted))
    }
    val unreadBadge = TextView(ctx).apply {
        val minSz = (20 * d).toInt()
        minWidth = minSz
        height = minSz
        gravity = Gravity.CENTER
        textSize = 11f
        setTypeface(null, Typeface.BOLD)
        setPadding((6 * d).toInt(), 0, (6 * d).toInt(), 0)
        setBackgroundResource(R.drawable.bg_unread_badge)
        setTextColor(ContextCompat.getColor(ctx, R.color.on_primary))
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, minSz).apply {
            topMargin = (4 * d).toInt()
        }
        visibility = View.GONE
    }
    metaCol.addView(meta)
    metaCol.addView(unreadBadge)
    val actionBtn = ImageButton(ctx).apply {
        val sz = (48 * d).toInt()
        layoutParams = LinearLayout.LayoutParams(sz, sz)
        contentDescription = ctx.getString(R.string.cd_write_sms)
        setImageResource(R.drawable.ic_sms)
        setColorFilter(ContextCompat.getColor(ctx, R.color.on_surface_muted))
        val ta = ctx.obtainStyledAttributes(intArrayOf(android.R.attr.selectableItemBackgroundBorderless))
        background = ta.getDrawable(0)
        ta.recycle()
        visibility = View.GONE
    }
    mid.addView(title)
    mid.addView(sub)
    root.addView(avatarBox)
    root.addView(mid)
    root.addView(metaCol)
    root.addView(actionBtn)
    return RowViews(root, avatarBox, avatar, avatarIcon, title, sub, meta, unreadBadge, actionBtn).also { root.tag = it }
}

internal class HistoryAdapter(
    private val context: Context,
    private val prefs: ClientPrefs,
    private val fmt: SimpleDateFormat,
    private val onTap: (JSONObject) -> Unit,
    private val onLongPress: (JSONObject) -> Unit
) : RecyclerView.Adapter<RecyclerView.ViewHolder>() {

    private var entries: List<HistoryEntry> = emptyList()

    fun updateWithHeaders(calls: List<JSONObject>) {
        val out = mutableListOf<HistoryEntry>()
        var lastHeader = ""
        val now = System.currentTimeMillis()
        val today = context.getString(R.string.date_today)
        val yesterday = context.getString(R.string.date_yesterday)
        val locale = context.resources.configuration.locales.get(0)
        for (c in calls) {
            val h = ClientLogic.formatDateHeader(c.optLong("started_at"), now, today, yesterday, locale)
            if (h != lastHeader) {
                out.add(HistoryEntry.Header(h))
                lastHeader = h
            }
            out.add(HistoryEntry.Row(c))
        }
        entries = out
        notifyDataSetChanged()
    }

    override fun getItemViewType(position: Int): Int = if (entries[position] is HistoryEntry.Header) 0 else 1
    override fun getItemCount(): Int = entries.size

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
        val ctx = parent.context
        val d = ctx.resources.displayMetrics.density
        if (viewType == 0) {
            val tv = TextView(ctx).apply {
                layoutParams = ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                setPadding((12 * d).toInt(), (14 * d).toInt(), (12 * d).toInt(), (4 * d).toInt())
                textSize = 12f
                setTextColor(ContextCompat.getColor(ctx, R.color.on_surface_muted))
            }
            return object : RecyclerView.ViewHolder(tv) {}
        }
        val row = buildRowViews(ctx)
        return object : RecyclerView.ViewHolder(row.root) {}
    }

    override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
        when (val e = entries[position]) {
            is HistoryEntry.Header -> (holder.itemView as TextView).text = e.title
            is HistoryEntry.Row -> {
                val item = e.obj
                val v = holder.itemView.tag as RowViews
                val slot = item.optInt("sim_slot", 0)
                val dir = item.optString("direction")
                val status = item.optString("status")
                val remote = item.optString("remote_number")
                val name = ClientLogic.optCleanString(item, "contact_name") ?: remote
                val simEndpoint = prefs.formatSimEndpoint(slot)
                val isMissed = status == "missed" || status == "rejected"

                v.title.text = name
                v.title.setTextColor(ContextCompat.getColor(context, if (isMissed) R.color.danger_text else R.color.on_surface))
                v.sub.text = if (dir == "incoming") "${context.getString(R.string.history_dir_in)} · $remote → $simEndpoint" else "${context.getString(R.string.history_dir_out)} · $simEndpoint → $remote"
                val dur = item.optInt("duration_sec", 0)
                val durTxt = if (dur > 0) "\n${dur / 60}:${"%02d".format(dur % 60)}" else ""
                v.meta.text = "${fmt.format(Date(item.optLong("started_at")))}$durTxt"
                v.avatar.visibility = View.GONE
                v.avatarIcon.visibility = View.VISIBLE
                v.avatarIcon.setImageResource(
                    when {
                        isMissed -> R.drawable.ic_call_missed
                        dir == "incoming" -> R.drawable.ic_call_in
                        else -> R.drawable.ic_call_out
                    }
                )
                val (simFg, simBg) = simColors(slot)
                val fg = if (isMissed) R.color.danger_text else simFg
                val bg = if (isMissed) R.color.danger_bg else simBg
                v.avatarIcon.setColorFilter(ContextCompat.getColor(context, fg))
                v.avatarBox.backgroundTintList = ContextCompat.getColorStateList(context, bg)
                v.actionBtn.visibility = View.GONE
                v.root.setOnClickListener { onTap(item) }
                v.root.setOnLongClickListener { onLongPress(item); true }
            }
        }
    }
}

internal class SimpleRowAdapter(
    private val context: Context,
    private val bind: (RowViews, JSONObject) -> Unit
) : RecyclerView.Adapter<SimpleRowAdapter.VH>() {

    private var data: List<JSONObject> = emptyList()

    fun update(newData: List<JSONObject>) {
        data = newData
        notifyDataSetChanged()
    }

    inner class VH(val views: RowViews) : RecyclerView.ViewHolder(views.root)

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH = VH(buildRowViews(parent.context))

    override fun getItemCount(): Int = data.size

    override fun onBindViewHolder(h: VH, pos: Int) {
        h.views.title.setTextColor(ContextCompat.getColor(context, R.color.on_surface))
        h.views.title.setTypeface(null, Typeface.NORMAL)
        h.views.sub.setTextColor(ContextCompat.getColor(context, R.color.on_surface_muted))
        h.views.sub.setTypeface(null, Typeface.NORMAL)
        h.views.meta.setTextColor(ContextCompat.getColor(context, R.color.on_surface_muted))
        h.views.meta.setTypeface(null, Typeface.NORMAL)
        h.views.unreadBadge.visibility = View.GONE
        h.views.avatarBox.backgroundTintList = ContextCompat.getColorStateList(context, R.color.primary_container)
        h.views.avatar.visibility = View.VISIBLE
        h.views.avatarIcon.visibility = View.GONE
        h.views.avatar.setTextColor(ContextCompat.getColor(context, R.color.on_primary_container))
        h.views.actionBtn.visibility = View.GONE
        bind(h.views, data[pos])
    }
}
