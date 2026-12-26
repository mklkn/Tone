package ru.gsmbridge.client

import android.content.Context
import android.util.AttributeSet
import androidx.recyclerview.widget.RecyclerView

/**
 * RecyclerView for small fixed lists (such as the 4 connection channels) inside a ScrollView.
 * Measures with AT_MOST(MAX_SIZE) instead of ScrollView's UNSPECIFIED so dynamically expanding
 * accordion rows never clip or hide trailing items like VPS.
 */
class NonClippingRecyclerView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : RecyclerView(context, attrs, defStyleAttr) {

    override fun onMeasure(widthSpec: Int, heightSpec: Int) {
        val expandedHeightSpec = MeasureSpec.makeMeasureSpec(Int.MAX_VALUE shr 2, MeasureSpec.AT_MOST)
        super.onMeasure(widthSpec, expandedHeightSpec)
    }
}
