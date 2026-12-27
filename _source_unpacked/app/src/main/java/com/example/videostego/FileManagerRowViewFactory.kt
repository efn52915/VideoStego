package com.example.videostego

import android.content.Context
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView

/** Builds the file-manager row hierarchy without owning adapter state or file metadata. */
internal object FileManagerRowViewFactory {
    internal data class Views(
        val row: LinearLayout,
        val icon: ImageView,
        val title: TextView,
        val detail: TextView,
        val date: TextView,
        val more: TextView
    )

    fun create(
        context: Context,
        grid: Boolean,
        compactView: Boolean,
        itemSizeScale: Float,
        fontScale: Float,
        canvasColor: Int,
        surfaceColor: Int,
        inkColor: Int,
        mutedColor: Int,
        gridBackground: Drawable
    ): Views {
        val row = LinearLayout(context).apply {
            orientation = if (grid) LinearLayout.VERTICAL else LinearLayout.HORIZONTAL
            gravity = if (grid) Gravity.CENTER else Gravity.CENTER_VERTICAL
            setPadding(dp(context, 8), dp(context, 1), dp(context, 10), dp(context, 1))
            background = ColorDrawable(canvasColor)
            // TextView textSize is already SP-scaled by Android. Do not scale row height twice.
            minimumHeight = (dp(context, if (grid) 166 else if (compactView) 44 else 64) * itemSizeScale).toInt()
        }
        val icon = ImageView(context).apply {
            scaleType = ImageView.ScaleType.FIT_CENTER
            adjustViewBounds = true
            setPadding(dp(context, 1), dp(context, 1), dp(context, 1), dp(context, 1))
            background = null
        }
        val title = TextView(context).apply {
            textSize = (if (compactView && !grid) 14f else 15f) * fontScale
            setTextColor(inkColor)
            // Never truncate real filenames: wrap the complete name across as many lines as needed.
            maxLines = Int.MAX_VALUE
            isSingleLine = false
            ellipsize = null
            includeFontPadding = false
            setLineSpacing(0f, 1.0f)
            typeface = Typeface.DEFAULT
        }
        val detail = TextView(context).apply {
            textSize = 12.5f * fontScale
            setTextColor(mutedColor)
            maxLines = 1
            isSingleLine = true
            ellipsize = TextUtils.TruncateAt.END
            includeFontPadding = false
        }
        val date = TextView(context).apply {
            textSize = 11.5f * fontScale
            setTextColor(mutedColor)
            maxLines = 1
            gravity = Gravity.CENTER_VERTICAL or Gravity.END
            includeFontPadding = false
        }
        val more = TextView(context).apply {
            text = "⋮"
            visibility = View.GONE
            contentDescription = "更多文件操作"
        }
        if (grid) {
            row.setPadding(dp(context, 7), dp(context, 7), dp(context, 7), dp(context, 7))
            row.background = gridBackground
            row.addView(icon, LinearLayout.LayoutParams(dp(context, 88), dp(context, 76)))
            row.addView(title, LinearLayout.LayoutParams(-1, -2))
            row.addView(detail, LinearLayout.LayoutParams(-1, dp(context, 28)))
            row.addView(date, LinearLayout.LayoutParams(-1, dp(context, 22)))
            date.visibility = View.GONE
        } else {
            val iconSize = if (compactView) dp(context, 36) else dp(context, 48)
            row.addView(icon, LinearLayout.LayoutParams(iconSize, iconSize))
            val texts = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(context, 8), 0, dp(context, 6), 0)
            }
            // Title receives the full row width; detail and date share the second line.
            texts.addView(title, LinearLayout.LayoutParams(-1, -2))
            val bottomRow = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            bottomRow.addView(detail, LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = dp(context, 8) })
            bottomRow.addView(date, LinearLayout.LayoutParams(-2, -2))
            texts.addView(bottomRow, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(context, 2) })
            row.addView(texts, LinearLayout.LayoutParams(0, -2, 1f))
            row.addView(more, LinearLayout.LayoutParams(0, 0))
        }
        // Multi-line filenames must determine the row height. A fixed 44/64dp item
        // clips long names on narrow screens and with larger accessibility fonts.
        // Keep the former size as a minimum, not as a hard height constraint.
        val stableListMinimumHeight = (dp(context, if (compactView) 44 else 64) * itemSizeScale).toInt()
        row.minimumHeight = stableListMinimumHeight
        row.layoutParams = RecyclerView.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply {
            topMargin = 0
            bottomMargin = 0
        }
        if (!grid) detail.maxLines = 1
        return Views(row, icon, title, detail, date, more)
    }

    private fun dp(context: Context, value: Int): Int =
        (value * context.resources.displayMetrics.density + 0.5f).toInt()
}
