package ru.gsmbridge.client

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.core.content.ContextCompat

/** Expandable crypto-donation dialog opened from Settings -> "Support the author". */
internal object DonationDialog {

    data class WalletItem(
        val title: String,
        val address: String,
        val networkLogoRes: Int? = null,
        val tintNetworkIcon: Boolean = false
    )

    data class Group(
        val title: String,
        val logoRes: Int,
        val items: List<WalletItem>
    )

    val GROUPS: List<Group> = listOf(
        Group(
            title = "USDT",
            logoRes = R.drawable.logo_usdt,
            items = listOf(
                WalletItem("USDT TRON (TRC-20)", "TXQC3dt5Gp4b58iAzML8zT7C6k7JsFiXeK", R.drawable.logo_tron),
                WalletItem("USDT (TON)", "UQBsqnahv0yqBv1wvCTBmcEsFg_SBPjjAaVxW_PqXE7IMDfo", R.drawable.logo_ton),
                WalletItem("USDT BSC (BEP-20)", "0x607650756416caf9Dd2C9E1d641041F48C0b433a", R.drawable.logo_bsc),
                WalletItem("USDT (APTOS)", "0x23a870116262c25a1b5c1095c7a0f295c47ee9626756b99c152d0be9eb61d62e", R.drawable.logo_aptos, tintNetworkIcon = true)
            )
        ),
        Group(
            title = "USDC",
            logoRes = R.drawable.logo_usdc,
            items = listOf(
                WalletItem("USDC (Solana)", "EfDEy7iP2g1tjzBRDFbBvqEegJaPtgDgDTiQzJxZBzjj", R.drawable.logo_solana_circle),
                WalletItem("USDC Polygon (PoS)", "0x607650756416caf9Dd2C9E1d641041F48C0b433a", R.drawable.logo_polygon),
                WalletItem("USDC (Base)", "0x607650756416caf9Dd2C9E1d641041F48C0b433a", R.drawable.logo_base)
            )
        ),
        Group(
            title = "BTC",
            logoRes = R.drawable.logo_btc,
            items = listOf(
                WalletItem("BTC (Bitcoin)", "bc1q8j3scz3mfxsgmxtrszftmamx7z0dqcqeurq95p")
            )
        ),
        Group(
            title = "ETH",
            logoRes = R.drawable.logo_eth,
            items = listOf(
                WalletItem("ETH (Ethereum)", "0x607650756416caf9Dd2C9E1d641041F48C0b433a"),
                WalletItem("ETH (Base)", "0x607650756416caf9Dd2C9E1d641041F48C0b433a", R.drawable.logo_base),
                WalletItem("ETH (Arbitrum)", "0x607650756416caf9Dd2C9E1d641041F48C0b433a", R.drawable.logo_arbitrum)
            )
        ),
        Group(
            title = "SOL",
            logoRes = R.drawable.logo_sol,
            items = listOf(
                WalletItem("SOL (Solana)", "EfDEy7iP2g1tjzBRDFbBvqEegJaPtgDgDTiQzJxZBzjj")
            )
        )
    )

    internal fun maskAddress(addr: String, edge: Int = 6): String {
        val clean = addr.trim()
        return if (clean.length <= edge * 2 + 3) clean else "${clean.take(edge)}...${clean.takeLast(edge)}"
    }

    fun show(context: Context): AlertDialog {
        val d = context.resources.displayMetrics.density
        val pad = (16 * d).toInt()
        val scroll = ScrollView(context)
        val container = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, (10 * d).toInt(), pad, (6 * d).toInt())
        }
        scroll.addView(container)

        for (group in GROUPS) {
            container.addView(buildGroup(context, group, d))
        }

        return AlertDialog.Builder(context)
            .setTitle(context.getString(R.string.donation_title))
            .setView(scroll)
            .setPositiveButton(context.getString(R.string.btn_close), null)
            .show()
    }

    private fun buildGroup(ctx: Context, group: Group, d: Float): View {
        val wrapper = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = (8 * d).toInt() }
        }
        val header = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = (48 * d).toInt()
            setPadding((12 * d).toInt(), (8 * d).toInt(), (10 * d).toInt(), (8 * d).toInt())
            background = roundedBox(ctx, R.color.surface_high, R.color.outline, 12f * d, d)
            val ta = ctx.obtainStyledAttributes(intArrayOf(android.R.attr.selectableItemBackground))
            foreground = ta.getDrawable(0)
            ta.recycle()
            isClickable = true
            isFocusable = true
        }
        val icon = ImageView(ctx).apply {
            val sz = (24 * d).toInt()
            layoutParams = LinearLayout.LayoutParams(sz, sz).apply { marginEnd = (10 * d).toInt() }
            scaleType = ImageView.ScaleType.FIT_CENTER
            setImageResource(group.logoRes)
        }
        val title = TextView(ctx).apply {
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            text = group.title
            textSize = 15f
            setTypeface(null, Typeface.BOLD)
            setTextColor(ContextCompat.getColor(ctx, R.color.on_surface))
        }
        val chevron = ImageView(ctx).apply {
            val sz = (22 * d).toInt()
            layoutParams = LinearLayout.LayoutParams(sz, sz)
            setImageResource(R.drawable.ic_chevron_down)
            setColorFilter(ContextCompat.getColor(ctx, R.color.on_surface_muted))
        }
        header.addView(icon)
        header.addView(title)
        header.addView(chevron)

        val children = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            setPadding((8 * d).toInt(), (2 * d).toInt(), 0, (4 * d).toInt())
        }
        for (item in group.items) {
            children.addView(buildWalletBlock(ctx, item, d, topMarginDp = 8))
        }

        header.setOnClickListener {
            val expanding = children.visibility != View.VISIBLE
            children.visibility = if (expanding) View.VISIBLE else View.GONE
            chevron.rotation = if (expanding) 180f else 0f
        }

        wrapper.addView(header)
        wrapper.addView(children)
        return wrapper
    }

    private fun buildWalletBlock(ctx: Context, item: WalletItem, d: Float, topMarginDp: Int): View {
        val block = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = (topMarginDp * d).toInt() }
        }
        val titleRow = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val title = TextView(ctx).apply {
            text = item.title
            textSize = 13.5f
            setTypeface(null, Typeface.BOLD)
            setTextColor(ContextCompat.getColor(ctx, R.color.on_surface))
        }
        titleRow.addView(title)
        if (item.networkLogoRes != null) {
            val netIcon = ImageView(ctx).apply {
                val sz = (18 * d).toInt()
                layoutParams = LinearLayout.LayoutParams(sz, sz).apply { marginStart = (6 * d).toInt() }
                scaleType = ImageView.ScaleType.FIT_CENTER
                setImageResource(item.networkLogoRes)
                if (item.tintNetworkIcon) {
                    setColorFilter(ContextCompat.getColor(ctx, R.color.on_surface))
                }
            }
            titleRow.addView(netIcon)
        }

        val valueRow = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = (4 * d).toInt() }
        }
        val copyAction: () -> Unit = {
            val cm = ctx.getSystemService(ClipboardManager::class.java)
            cm?.setPrimaryClip(ClipData.newPlainText(item.title, item.address))
            Toast.makeText(ctx, ctx.getString(R.string.donation_copied, item.title), Toast.LENGTH_SHORT).show()
        }
        val tvAddr = TextView(ctx).apply {
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            minHeight = (40 * d).toInt()
            gravity = Gravity.CENTER_VERTICAL
            setPadding((10 * d).toInt(), (8 * d).toInt(), (10 * d).toInt(), (8 * d).toInt())
            background = roundedBox(ctx, R.color.surface_high, R.color.outline, 10f * d, d)
            typeface = Typeface.MONOSPACE
            textSize = 12.5f
            setTextColor(ContextCompat.getColor(ctx, R.color.on_surface))
            text = maskAddress(item.address)
            setOnClickListener { copyAction() }
        }
        val btnCopy = ImageButton(ctx).apply {
            val sz = (48 * d).toInt()
            layoutParams = LinearLayout.LayoutParams(sz, sz).apply { marginStart = (2 * d).toInt() }
            contentDescription = ctx.getString(R.string.donation_cd_copy, item.title)
            setImageResource(R.drawable.ic_copy)
            setColorFilter(ContextCompat.getColor(ctx, R.color.primary))
            val ta = ctx.obtainStyledAttributes(intArrayOf(android.R.attr.selectableItemBackgroundBorderless))
            background = ta.getDrawable(0)
            ta.recycle()
            setOnClickListener { copyAction() }
        }
        valueRow.addView(tvAddr)
        valueRow.addView(btnCopy)

        block.addView(titleRow)
        block.addView(valueRow)
        return block
    }

    private fun roundedBox(ctx: Context, fillColorRes: Int, strokeColorRes: Int, radiusPx: Float, d: Float): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = radiusPx
            setColor(ContextCompat.getColor(ctx, fillColorRes))
            setStroke(d.toInt().coerceAtLeast(1), ContextCompat.getColor(ctx, strokeColorRes))
        }
}
