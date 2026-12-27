package com.example.videostego

import android.app.AlertDialog
import android.graphics.Color
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.example.videostego.ui.fm.ZArchiverTheme

/**
 * Builds the single-column ZA-style action sheet independently from the file-manager
 * coordinator. Actions remain supplied by the caller, so navigation and operation
 * ownership stay in FileManagerActivity.
 */
internal fun FileManagerActivity.showZaContextActionSheet(
        title: String,
        groups: List<Pair<String, List<Triple<String, String, () -> Unit>>>>
    ) {
        val palette = runCatching { fmPalette }.getOrNull() ?: ZArchiverTheme.current(this)
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(10), dp(16), dp(12))
            background = android.graphics.drawable.GradientDrawable().apply {
                setColor(palette.surface)
                cornerRadii = floatArrayOf(
                    dp(20).toFloat(), dp(20).toFloat(), dp(20).toFloat(), dp(20).toFloat(),
                    0f, 0f, 0f, 0f
                )
            }
        }
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        header.addView(TextView(this).apply {
            text = title
            textSize = 17f
            setTypeface(null, android.graphics.Typeface.BOLD)
            setTextColor(palette.ink)
            maxLines = Int.MAX_VALUE
            isSingleLine = false
            ellipsize = null
        }, LinearLayout.LayoutParams(0, dp(50), 1f))

        lateinit var dialog: AlertDialog
        header.addView(TextView(this).apply {
            text = "×"
            textSize = 25f
            gravity = Gravity.CENTER
            setTextColor(palette.muted)
            background = panel(palette.surfaceRaised, 22)
            isClickable = true
            isFocusable = true
            setOnClickListener { dialog.dismiss() }
        }, LinearLayout.LayoutParams(dp(42), dp(42)))
        content.addView(header)

        val body = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        groups.filter { it.second.isNotEmpty() }.forEachIndexed { groupIndex, (heading, actions) ->
            if (heading.isNotBlank()) {
                body.addView(TextView(this).apply {
                    text = heading
                    textSize = 12f
                    setTypeface(null, android.graphics.Typeface.BOLD)
                    setTextColor(palette.muted)
                    setPadding(dp(4), dp(if (groupIndex == 0) 4 else 10), 0, dp(3))
                })
            }
            actions.forEachIndexed { actionIndex, (glyph, label, action) ->
                val row = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    minimumHeight = dp(54)
                    setPadding(dp(4), dp(3), dp(6), dp(3))
                    background = android.graphics.drawable.GradientDrawable().apply {
                        setColor(palette.surface)
                        cornerRadius = dp(8).toFloat()
                    }
                    isClickable = true
                    isFocusable = true
                    setOnClickListener {
                        dialog.dismiss()
                        action()
                    }
                }
                row.addView(TextView(this@showZaContextActionSheet).apply {
                    text = glyph
                    textSize = if (glyph.length > 2) 17f else 22f
                    gravity = Gravity.CENTER
                    setTextColor(palette.accent)
                    includeFontPadding = false
                }, LinearLayout.LayoutParams(dp(48), dp(48)))
                row.addView(TextView(this@showZaContextActionSheet).apply {
                    text = label
                    textSize = 15.5f
                    setTextColor(palette.ink)
                    maxLines = 2
                    gravity = Gravity.CENTER_VERTICAL
                }, LinearLayout.LayoutParams(0, -2, 1f))
                body.addView(row, LinearLayout.LayoutParams(-1, -2))
                if (actionIndex != actions.lastIndex) {
                    body.addView(View(this).apply {
                        setBackgroundColor(palette.divider)
                    }, LinearLayout.LayoutParams(-1, dp(1)).apply {
                        leftMargin = dp(50)
                    })
                }
            }
        }

        val scroll = ScrollView(this).apply {
            isFillViewport = true
            overScrollMode = View.OVER_SCROLL_IF_CONTENT_SCROLLS
            addView(body)
        }
        val maxSheetHeight = (resources.displayMetrics.heightPixels * 0.72f).toInt().coerceAtLeast(dp(220))
        content.addView(scroll, LinearLayout.LayoutParams(-1, maxSheetHeight))

        dialog = AlertDialog.Builder(this).setView(content).create()
        dialog.setOnShowListener {
            com.example.videostego.ui.fm.FmDialogFactory.applyTheme(dialog, this)
            dialog.window?.apply {
                setBackgroundDrawable(android.graphics.drawable.ColorDrawable(Color.TRANSPARENT))
                setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                setGravity(Gravity.BOTTOM)
                addFlags(android.view.WindowManager.LayoutParams.FLAG_DIM_BEHIND)
                attributes = attributes.apply { dimAmount = 0.42f }
            }
        }
        dialog.show()
        dialog.window?.apply {
            setBackgroundDrawable(android.graphics.drawable.ColorDrawable(Color.TRANSPARENT))
            setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            setGravity(Gravity.BOTTOM)
        }
    }
