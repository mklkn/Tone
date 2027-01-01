package ru.gsmbridge.client

import android.content.Context
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.InsetDrawable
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
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.RecyclerView
import org.json.JSONObject

internal class RowViews(
    val root: LinearLayout,
    val selectedBg: Drawable,
    val padH: Int,
    val padV: Int,
    val avatarBox: FrameLayout,
    val avatar: TextView,
    val avatarIcon: ImageView,
    val title: TextView,
    val subRow: LinearLayout,
    val simChip: TextView,
    val sub: TextView,
    val meta: TextView,
    val metaSub: TextView,
    val unreadBadge: TextView,
    val actionBtn: ImageButton
) {
    fun applySelectionVisual(ctx: Context, selectionMode: Boolean, isSelected: Boolean) {
        val d = ctx.resources.displayMetrics.density
        val normalIconPx = (22 * d).toInt()
        val checkIconPx = (28 * d).toInt()
        if (selectionMode) {
            actionBtn.visibility = View.GONE
        }
        if (selectionMode && isSelected) {
            val wasSelected = root.background === selectedBg
            root.background = selectedBg
            avatarBox.backgroundTintList = ContextCompat.getColorStateList(ctx, R.color.primary)
            avatar.visibility = View.GONE
            avatarIcon.visibility = View.VISIBLE
            avatarIcon.setImageResource(R.drawable.ic_check)
            avatarIcon.setColorFilter(ContextCompat.getColor(ctx, R.color.on_primary))
            if (avatarIcon.layoutParams.width != checkIconPx) {
                avatarIcon.layoutParams.width = checkIconPx
                avatarIcon.layoutParams.height = checkIconPx
                avatarIcon.requestLayout()
            }
            if (!wasSelected && !ru.gsmbridge.shared.MotionTokens.isReducedMotion(ctx)) {
                avatarIcon.animate().cancel()
                avatarIcon.scaleX = 0.72f
                avatarIcon.scaleY = 0.72f
                avatarIcon.alpha = 0.6f
                avatarIcon.animate()
                    .scaleX(1f)
                    .scaleY(1f)
                    .alpha(1f)
                    .setDuration(150L)
                    .setInterpolator(ru.gsmbridge.shared.MotionTokens.EASE_OUT)
                    .start()
            } else {
                avatarIcon.scaleX = 1f
                avatarIcon.scaleY = 1f
                avatarIcon.alpha = 1f
            }
        } else {
            root.background = null
            if (avatarIcon.layoutParams.width != normalIconPx) {
                avatarIcon.layoutParams.width = normalIconPx
                avatarIcon.layoutParams.height = normalIconPx
                avatarIcon.requestLayout()
            }
            avatarIcon.animate().cancel()
            avatarIcon.scaleX = 1f
            avatarIcon.scaleY = 1f
            avatarIcon.alpha = 1f
        }
        // InsetDrawable overrides View padding when assigned as background; restore exact row padding always.
        root.setPadding(padH, padV, padH, padV)
    }
}

internal fun simColors(slot: Int): Pair<Int, Int> = when (slot.mod(ClientLogic.MAX_SIM_SLOTS)) {
    1 -> R.color.sim2 to R.color.sim2_bg
    2 -> R.color.sim3 to R.color.sim3_bg
    3 -> R.color.sim4 to R.color.sim4_bg
    else -> R.color.sim1 to R.color.sim1_bg
}

internal sealed class HistoryEntry {
    data class Header(val title: String) : HistoryEntry()
    data class Row(val obj: JSONObject, val key: String, val snapshot: String) : HistoryEntry()
}

internal fun buildRowViews(ctx: Context): RowViews {
    val d = ctx.resources.displayMetrics.density
    val padV = (11 * d).toInt()
    val padH = (12 * d).toInt()
    val selectedBg = InsetDrawable(
        GradientDrawable().apply {
            setColor(ContextCompat.getColor(ctx, R.color.primary_container))
            cornerRadius = 12 * d
        },
        0, (2 * d).toInt(), 0, (2 * d).toInt()
    )
    val root = LinearLayout(ctx).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        layoutParams = ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        setPadding(padH, padV, padH, padV)
        isClickable = true
        isFocusable = true
        val ta = ctx.obtainStyledAttributes(intArrayOf(android.R.attr.selectableItemBackground))
        foreground = ta.getDrawable(0)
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
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        setTextColor(ContextCompat.getColor(ctx, R.color.on_primary_container))
    }
    val avatarIcon = ImageView(ctx).apply {
        val iconSz = (22 * d).toInt()
        layoutParams = FrameLayout.LayoutParams(iconSz, iconSz, Gravity.CENTER)
        visibility = View.GONE
    }
    avatarBox.addView(avatar)
    avatarBox.addView(avatarIcon)

    val mid = LinearLayout(ctx).apply {
        orientation = LinearLayout.VERTICAL
        layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
            marginStart = (12 * d).toInt()
        }
    }
    val topRow = LinearLayout(ctx).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        isBaselineAligned = true
        layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        )
    }
    val title = TextView(ctx).apply {
        layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        textSize = 15.5f
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        setTextColor(ContextCompat.getColor(ctx, R.color.on_surface))
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
    }
    val meta = TextView(ctx).apply {
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            marginStart = (10 * d).toInt()
        }
        textSize = 12f
        gravity = Gravity.END
        maxLines = 1
        isSingleLine = true
        setTextColor(ContextCompat.getColor(ctx, R.color.on_surface_muted))
        fontFeatureSettings = "tnum"
    }
    topRow.addView(title)
    topRow.addView(meta)

    val bottomRow = LinearLayout(ctx).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.TOP
        layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = (3 * d).toInt() }
    }
    val subRow = LinearLayout(ctx).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
    }
    val simChip = TextView(ctx).apply {
        textSize = 10.5f
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        setPadding((6 * d).toInt(), (1 * d).toInt(), (6 * d).toInt(), (1 * d).toInt())
        layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { marginEnd = (6 * d).toInt() }
        visibility = View.GONE
    }
    val sub = TextView(ctx).apply {
        layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        textSize = 12.5f
        setTextColor(ContextCompat.getColor(ctx, R.color.on_surface_muted))
        maxLines = 2
        ellipsize = TextUtils.TruncateAt.END
        fontFeatureSettings = "tnum"
    }
    subRow.addView(simChip)
    subRow.addView(sub)

    val metaSub = TextView(ctx).apply {
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            marginStart = (10 * d).toInt()
        }
        textSize = 11.5f
        gravity = Gravity.END
        maxLines = 1
        isSingleLine = true
        alpha = 0.72f
        setTextColor(ContextCompat.getColor(ctx, R.color.on_surface_muted))
        fontFeatureSettings = "tnum"
        visibility = View.GONE
    }
    val unreadBadge = TextView(ctx).apply {
        val minSz = (20 * d).toInt()
        minWidth = minSz
        height = minSz
        gravity = Gravity.CENTER
        textSize = 11f
        setTypeface(null, Typeface.BOLD)
        fontFeatureSettings = "tnum"
        setPadding((6 * d).toInt(), 0, (6 * d).toInt(), 0)
        setBackgroundResource(R.drawable.bg_unread_badge)
        setTextColor(ContextCompat.getColor(ctx, R.color.on_primary))
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, minSz).apply {
            marginStart = (10 * d).toInt()
        }
        visibility = View.GONE
    }
    bottomRow.addView(subRow)
    bottomRow.addView(metaSub)
    bottomRow.addView(unreadBadge)

    val actionBtn = ImageButton(ctx).apply {
        val sz = (48 * d).toInt()
        layoutParams = LinearLayout.LayoutParams(sz, sz).apply {
            marginStart = (4 * d).toInt()
        }
        contentDescription = ctx.getString(R.string.cd_write_sms)
        setImageResource(R.drawable.ic_sms)
        setColorFilter(ContextCompat.getColor(ctx, R.color.on_surface_muted))
        val ta = ctx.obtainStyledAttributes(intArrayOf(android.R.attr.selectableItemBackgroundBorderless))
        background = ta.getDrawable(0)
        ta.recycle()
        visibility = View.GONE
    }
    mid.addView(topRow)
    mid.addView(bottomRow)
    root.addView(avatarBox)
    root.addView(mid)
    root.addView(actionBtn)
    return RowViews(root, selectedBg, padH, padV, avatarBox, avatar, avatarIcon, title, subRow, simChip, sub, meta, metaSub, unreadBadge, actionBtn).also { root.tag = it }
}

internal class HistoryAdapter(
    private val context: Context,
    private val onTap: (JSONObject) -> Unit,
    private val onLongPress: (JSONObject) -> Unit,
    private val onToggleSelection: (String) -> Unit = {}
) : RecyclerView.Adapter<RecyclerView.ViewHolder>() {

    @Volatile private var entries: List<HistoryEntry> = emptyList()
    var selectionMode: Boolean = false
        private set
    private var selectedKeys: Set<String> = emptySet()

    fun setSelectionState(mode: Boolean, keys: Set<String>) {
        val modeChanged = selectionMode != mode
        val prev = selectedKeys
        selectionMode = mode
        selectedKeys = keys.toSet()
        if (modeChanged) {
            notifyDataSetChanged()
        } else {
            val changed = (prev - selectedKeys) + (selectedKeys - prev)
            if (changed.isEmpty()) return
            for (i in entries.indices) {
                val e = entries[i]
                if (e is HistoryEntry.Row && e.key in changed) notifyItemChanged(i)
            }
        }
    }

    fun allSelectableKeys(): List<String> =
        entries.mapNotNull { (it as? HistoryEntry.Row)?.key?.takeIf { k -> k.isNotEmpty() } }

    fun selectedItems(keys: Set<String>): List<JSONObject> =
        entries.mapNotNull { (it as? HistoryEntry.Row)?.takeIf { r -> r.key in keys }?.obj }

    fun currentEntriesSnapshot(): List<HistoryEntry> = entries

    fun computeUpdateOnWorker(calls: List<JSONObject>, old: List<HistoryEntry>): Pair<List<HistoryEntry>, DiffUtil.DiffResult> {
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
            out.add(HistoryEntry.Row(c, c.optString("call_id"), c.toString()))
        }
        val diff = calculateHistoryDiff(old, out)
        return out to diff
    }

    fun applyPrecomputed(expectedOld: List<HistoryEntry>, newEntries: List<HistoryEntry>, precomputedDiff: DiffUtil.DiffResult) {
        val diff = if (entries === expectedOld) precomputedDiff else calculateHistoryDiff(entries, newEntries)
        entries = newEntries
        diff.dispatchUpdatesTo(this)
    }

    private fun calculateHistoryDiff(old: List<HistoryEntry>, out: List<HistoryEntry>): DiffUtil.DiffResult =
        DiffUtil.calculateDiff(object : DiffUtil.Callback() {
            override fun getOldListSize(): Int = old.size
            override fun getNewListSize(): Int = out.size
            override fun areItemsTheSame(o: Int, n: Int): Boolean {
                val a = old[o]; val b = out[n]
                return when {
                    a is HistoryEntry.Header && b is HistoryEntry.Header -> a.title == b.title
                    a is HistoryEntry.Row && b is HistoryEntry.Row -> a.key == b.key
                    else -> false
                }
            }
            override fun areContentsTheSame(o: Int, n: Int): Boolean {
                val a = old[o]; val b = out[n]
                return when {
                    a is HistoryEntry.Header && b is HistoryEntry.Header -> a.title == b.title
                    a is HistoryEntry.Row && b is HistoryEntry.Row -> a.snapshot == b.snapshot
                    else -> false
                }
            }
        })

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
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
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
                val remote = item.optString("remote_number").trim()
                val contactName = ClientLogic.optCleanString(item, "contact_name")
                val name = contactName ?: remote.ifBlank { context.getString(R.string.call_unknown) }
                val isMissed = status == "missed" || status == "rejected"
                val (simFg, simBg) = simColors(slot)
                val d = context.resources.displayMetrics.density

                v.title.text = name
                v.title.setTextColor(ContextCompat.getColor(context, if (isMissed) R.color.danger_text else R.color.on_surface))
                v.simChip.visibility = View.VISIBLE
                v.simChip.text = "SIM ${slot + 1}"
                v.simChip.setTextColor(ContextCompat.getColor(context, simFg))
                v.simChip.background = GradientDrawable().apply {
                    setColor(ContextCompat.getColor(context, simBg))
                    cornerRadius = 7 * d
                }
                val dirWord = context.getString(if (dir == "incoming") R.string.history_dir_in else R.string.history_dir_out)
                v.sub.text = if (contactName != null && remote.isNotEmpty()) "$dirWord · $remote" else dirWord
                val locale = context.resources.configuration.locales.get(0)
                v.meta.visibility = View.VISIBLE
                v.meta.text = ClientLogic.formatCallTime(item.optLong("started_at"), locale)
                val dur = item.optInt("duration_sec", 0)
                if (dur > 0) {
                    v.metaSub.visibility = View.VISIBLE
                    v.metaSub.text = "${dur / 60}:${"%02d".format(dur % 60)}"
                } else {
                    v.metaSub.visibility = View.GONE
                }
                v.unreadBadge.visibility = View.GONE
                v.avatar.visibility = View.GONE
                v.avatarIcon.visibility = View.VISIBLE
                v.avatarIcon.setImageResource(
                    when {
                        isMissed -> R.drawable.ic_call_missed
                        dir == "incoming" -> R.drawable.ic_call_in
                        else -> R.drawable.ic_call_out
                    }
                )
                val fg = if (isMissed) R.color.danger_text else simFg
                val bg = if (isMissed) R.color.danger_bg else simBg
                v.avatarIcon.setColorFilter(ContextCompat.getColor(context, fg))
                v.avatarBox.backgroundTintList = ContextCompat.getColorStateList(context, bg)
                v.actionBtn.visibility = View.GONE
                val isSelected = selectionMode && e.key in selectedKeys
                v.applySelectionVisual(context, selectionMode, isSelected)
                if (selectionMode) {
                    v.root.setOnClickListener { onToggleSelection(e.key) }
                    v.root.setOnLongClickListener(null)
                } else {
                    v.root.setOnClickListener { onTap(item) }
                    v.root.setOnLongClickListener { onLongPress(item); true }
                }
            }
        }
    }
}

internal class SimpleRowAdapter(
    private val context: Context,
    private val keyExtractor: (JSONObject) -> String = { it.toString() },
    private val selectionKeyExtractor: (JSONObject) -> String = keyExtractor,
    private val onToggleSelection: (String) -> Unit = {},
    private val bind: (RowViews, JSONObject) -> Unit
) : RecyclerView.Adapter<SimpleRowAdapter.VH>() {

    internal data class Snapshot(val data: List<JSONObject>, val keys: List<String>, val snaps: List<String>)

    @Volatile private var current: Snapshot = Snapshot(emptyList(), emptyList(), emptyList())
    var selectionMode: Boolean = false
        private set
    private var selectedKeys: Set<String> = emptySet()

    fun setSelectionState(mode: Boolean, keys: Set<String>) {
        val modeChanged = selectionMode != mode
        val prev = selectedKeys
        selectionMode = mode
        selectedKeys = keys.toSet()
        if (modeChanged) {
            notifyDataSetChanged()
        } else {
            val changed = (prev - selectedKeys) + (selectedKeys - prev)
            if (changed.isEmpty()) return
            for (i in current.data.indices) {
                if (selectionKeyExtractor(current.data[i]) in changed) notifyItemChanged(i)
            }
        }
    }

    fun allSelectableKeys(): List<String> =
        current.data.map { selectionKeyExtractor(it) }.filter { it.isNotEmpty() }.distinct()

    fun selectedItems(keys: Set<String>): List<JSONObject> =
        current.data.filter { selectionKeyExtractor(it) in keys }

    fun currentSnapshot(): Snapshot = current

    fun computeUpdateOnWorker(newData: List<JSONObject>, old: Snapshot): Pair<Snapshot, DiffUtil.DiffResult> {
        val next = Snapshot(newData, newData.map { keyExtractor(it) }, newData.map { it.toString() })
        return next to calculateSimpleDiff(old, next)
    }

    fun applyPrecomputed(expectedOld: Snapshot, next: Snapshot, precomputedDiff: DiffUtil.DiffResult) {
        val diff = if (current === expectedOld) precomputedDiff else calculateSimpleDiff(current, next)
        current = next
        diff.dispatchUpdatesTo(this)
    }

    private fun calculateSimpleDiff(old: Snapshot, next: Snapshot): DiffUtil.DiffResult =
        DiffUtil.calculateDiff(object : DiffUtil.Callback() {
            override fun getOldListSize(): Int = old.data.size
            override fun getNewListSize(): Int = next.data.size
            override fun areItemsTheSame(o: Int, n: Int): Boolean = old.keys[o] == next.keys[n]
            override fun areContentsTheSame(o: Int, n: Int): Boolean = old.snaps[o] == next.snaps[n]
        })

    inner class VH(val views: RowViews) : RecyclerView.ViewHolder(views.root)

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH =
        VH(buildRowViews(parent.context))

    override fun getItemCount(): Int = current.data.size

    override fun onBindViewHolder(h: VH, pos: Int) {
        h.views.title.setTextColor(ContextCompat.getColor(context, R.color.on_surface))
        h.views.title.typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        h.views.sub.setTextColor(ContextCompat.getColor(context, R.color.on_surface_muted))
        h.views.sub.setTypeface(null, Typeface.NORMAL)
        h.views.meta.visibility = View.VISIBLE
        h.views.meta.setTextColor(ContextCompat.getColor(context, R.color.on_surface_muted))
        h.views.meta.setTypeface(null, Typeface.NORMAL)
        h.views.metaSub.visibility = View.GONE
        h.views.simChip.visibility = View.GONE
        h.views.unreadBadge.visibility = View.GONE
        h.views.avatarBox.backgroundTintList = ContextCompat.getColorStateList(context, R.color.primary_container)
        h.views.avatar.visibility = View.VISIBLE
        h.views.avatarIcon.visibility = View.GONE
        h.views.avatar.setTextColor(ContextCompat.getColor(context, R.color.on_primary_container))
        h.views.actionBtn.visibility = View.GONE
        val item = current.data[pos]
        bind(h.views, item)
        val selKey = selectionKeyExtractor(item)
        val isSelected = selectionMode && selKey in selectedKeys
        h.views.applySelectionVisual(context, selectionMode, isSelected)
        if (selectionMode) {
            h.views.root.setOnClickListener { onToggleSelection(selKey) }
            h.views.root.setOnLongClickListener(null)
        }
    }
}
