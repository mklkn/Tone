package ru.gsmbridge.client

import android.content.Context
import android.util.AttributeSet
import androidx.appcompat.widget.AppCompatTextView

/**
 * Selectable TextView that never yanks its parent ScrollView back into view when text updates.
 * Preserves normal long-press text selection and copy handles.
 */
class NoAutoScrollTextView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = android.R.attr.textViewStyle
) : AppCompatTextView(context, attrs, defStyleAttr) {

    override fun bringPointIntoView(offset: Int): Boolean {
        return if (hasSelection()) super.bringPointIntoView(offset) else false
    }
}
