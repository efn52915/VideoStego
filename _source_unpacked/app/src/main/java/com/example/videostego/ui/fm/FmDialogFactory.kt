package com.example.videostego.ui.fm

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.view.View
import android.view.WindowManager
import android.os.Build
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView

/**
 * Unified, theme-aware dialog helper for FileManagerActivity and ui/fm modules.
 * Guarantees readable foreground/background contrast across all ZArchiverTheme palettes
 * without relying on fragile system AlertDialog theme overrides.
 */
internal object FmDialogFactory {

    fun dp(context: Context, value: Int): Int =
        (value * context.resources.displayMetrics.density + 0.5f).toInt()

    fun palette(context: Context): ZArchiverPalette = ZArchiverTheme.current(context)

    fun titleColor(p: ZArchiverPalette): Int =
        ZArchiverTheme.ensureReadableOn(p.ink, p.surface, preferMuted = false)

    fun bodyColor(p: ZArchiverPalette): Int =
        ZArchiverTheme.ensureReadableOn(p.muted, p.surface, preferMuted = true)

    fun applyTheme(dialog: AlertDialog, context: Context, accentNegativeAsDanger: Boolean = false) {
        val p = palette(context)
        val surface = p.surface
        val stroke = p.divider
        val fill = if (p.isGlass) ZArchiverTheme.glassTint(surface) else surface
        dialog.window?.setBackgroundDrawable(ZArchiverTheme.panel(fill, 14f, stroke, dp(context, 1)))
        if (Build.VERSION.SDK_INT >= 31 && p.isGlass) {
            dialog.window?.setBackgroundBlurRadius(dp(context, 22))
            dialog.window?.setDimAmount(0.32f)
        }

        val buttonFg = ZArchiverTheme.ensureReadableOn(p.accent, surface, preferMuted = false)
        val neutralFg = ZArchiverTheme.ensureReadableOn(p.muted, surface, preferMuted = false)
        val negativeFg = if (accentNegativeAsDanger) {
            ZArchiverTheme.ensureReadableOn(p.danger, surface, preferMuted = false)
        } else {
            neutralFg
        }

        dialog.getButton(AlertDialog.BUTTON_POSITIVE)?.setTextColor(buttonFg)
        dialog.getButton(AlertDialog.BUTTON_NEGATIVE)?.setTextColor(negativeFg)
        dialog.getButton(AlertDialog.BUTTON_NEUTRAL)?.setTextColor(neutralFg)
        // Android's platform AlertDialog message/title otherwise inherit a system
        // theme color that may be unreadable on a custom dark/light surface.
        dialog.findViewById<TextView>(android.R.id.message)?.setTextColor(
            ZArchiverTheme.ensureReadableOn(p.ink, fill, preferMuted = false)
        )
        dialog.findViewById<TextView>(android.R.id.title)?.setTextColor(
            ZArchiverTheme.ensureReadableOn(p.ink, fill, preferMuted = false)
        )
        // Platform list dialogs (setItems/setAdapter) use theme-owned row colors.
        // Recolor only their visible TextViews so dark/light custom palettes remain
        // readable without overriding custom dialog content or semantic accent labels.
        dialog.listView?.let { list ->
            list.setBackgroundColor(fill)
            list.divider = android.graphics.drawable.ColorDrawable(stroke)
            list.dividerHeight = dp(context, 1)
            fun styleVisibleRows() {
                for (index in 0 until list.childCount) {
                    styleDialogListText(list.getChildAt(index), context, p)
                }
            }
            styleVisibleRows()
            list.viewTreeObserver.addOnGlobalLayoutListener(object : android.view.ViewTreeObserver.OnGlobalLayoutListener {
                override fun onGlobalLayout() {
                    if (list.viewTreeObserver.isAlive) {
                        list.viewTreeObserver.removeOnGlobalLayoutListener(this)
                    }
                    styleVisibleRows()
                }
            })
        }
        styleAllInputsRecursive(dialog.window?.decorView, context, onLightSurface = false)
    }

    /** AppCompat overload: keep dialog styling consistent without mixing platform dialog types. */
    fun applyTheme(dialog: androidx.appcompat.app.AlertDialog, context: Context, accentNegativeAsDanger: Boolean = false) {
        val p = palette(context)
        val surface = p.surface
        val stroke = p.divider
        val fill = if (p.isGlass) ZArchiverTheme.glassTint(surface) else surface
        dialog.window?.setBackgroundDrawable(ZArchiverTheme.panel(fill, 14f, stroke, dp(context, 1)))
        if (Build.VERSION.SDK_INT >= 31 && p.isGlass) {
            dialog.window?.setBackgroundBlurRadius(dp(context, 22))
            dialog.window?.setDimAmount(0.32f)
        }
        val buttonFg = ZArchiverTheme.ensureReadableOn(p.accent, surface, preferMuted = false)
        val neutralFg = ZArchiverTheme.ensureReadableOn(p.muted, surface, preferMuted = false)
        val negativeFg = if (accentNegativeAsDanger) ZArchiverTheme.ensureReadableOn(p.danger, surface, preferMuted = false) else neutralFg
        dialog.getButton(androidx.appcompat.app.AlertDialog.BUTTON_POSITIVE)?.setTextColor(buttonFg)
        dialog.getButton(androidx.appcompat.app.AlertDialog.BUTTON_NEGATIVE)?.setTextColor(negativeFg)
        dialog.getButton(androidx.appcompat.app.AlertDialog.BUTTON_NEUTRAL)?.setTextColor(neutralFg)
        dialog.findViewById<TextView>(android.R.id.message)?.setTextColor(ZArchiverTheme.ensureReadableOn(p.ink, fill, preferMuted = false))
        dialog.findViewById<TextView>(androidx.appcompat.R.id.alertTitle)?.setTextColor(ZArchiverTheme.ensureReadableOn(p.ink, fill, preferMuted = false))
        dialog.listView?.let { list ->
            list.setBackgroundColor(fill)
            list.divider = android.graphics.drawable.ColorDrawable(stroke)
            list.dividerHeight = dp(context, 1)
            fun styleVisibleRows() {
                for (index in 0 until list.childCount) styleDialogListText(list.getChildAt(index), context, p)
            }
            styleVisibleRows()
            list.viewTreeObserver.addOnGlobalLayoutListener(object : android.view.ViewTreeObserver.OnGlobalLayoutListener {
                override fun onGlobalLayout() {
                    if (list.viewTreeObserver.isAlive) list.viewTreeObserver.removeOnGlobalLayoutListener(this)
                    styleVisibleRows()
                }
            })
        }
        styleAllInputsRecursive(dialog.window?.decorView, context, onLightSurface = false)
    }

    private fun styleDialogListText(view: View, context: Context, p: ZArchiverPalette) {
        if (view is TextView) {
            view.setTextColor(ZArchiverTheme.ensureReadableOn(p.ink, p.surface, preferMuted = false))
        } else if (view is android.view.ViewGroup) {
            for (index in 0 until view.childCount) styleDialogListText(view.getChildAt(index), context, p)
        }
    }


    fun spinnerAdapter(context: Context, entries: Array<String>): ArrayAdapter<String> {
        val p = palette(context)
        return object : ArrayAdapter<String>(context, android.R.layout.simple_spinner_item, entries.toList()) {
            private fun row(position: Int, recycled: View?, dropdown: Boolean): View {
                val view = (recycled as? TextView) ?: TextView(context)
                view.text = getItem(position).orEmpty()
                view.textSize = 15f
                view.setTextColor(
                    ZArchiverTheme.ensureReadableOn(p.ink, if (dropdown) p.surfaceRaised else p.surface)
                )
                view.setPadding(dp(context, 12), dp(context, 10), dp(context, 12), dp(context, 10))
                view.setBackgroundColor(if (dropdown) p.surfaceRaised else p.surface)
                view.maxLines = 2
                return view
            }
            override fun getView(position: Int, convertView: View?, parent: android.view.ViewGroup): View =
                row(position, convertView, false)

            override fun getDropDownView(position: Int, convertView: View?, parent: android.view.ViewGroup): View =
                row(position, convertView, true)
        }
    }

    fun styleEditText(edit: EditText, context: Context) {
        val p = palette(context)
        val bg = p.surfaceRaised
        edit.setTextColor(ZArchiverTheme.ensureReadableOn(p.ink, bg, preferMuted = false))
        edit.setHintTextColor(ZArchiverTheme.ensureReadableOn(p.muted, bg, preferMuted = true))
        edit.background = ZArchiverTheme.panel(bg, 8f, p.divider, dp(context, 1))
    }

    fun styleReadableOnLight(edit: EditText, context: Context) {
        val p = palette(context)
        edit.setTextColor(ZArchiverTheme.ensureReadableOn(p.ink, p.surface, preferMuted = false))
        edit.setHintTextColor(ZArchiverTheme.ensureReadableOn(p.muted, p.surface, preferMuted = true))
    }

    fun styleAllInputsRecursive(root: View?, context: Context, onLightSurface: Boolean = true) {
        if (root == null) return
        if (root is EditText) {
            if (onLightSurface) styleReadableOnLight(root, context) else styleEditText(root, context)
            return
        }
        if (root is android.view.ViewGroup) {
            for (i in 0 until root.childCount) {
                styleAllInputsRecursive(root.getChildAt(i), context, onLightSurface)
            }
        }
    }

    fun themedHeader(context: Context, title: String, subtitle: String? = null): LinearLayout {
        val p = palette(context)
        return LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(context, 20), dp(context, 18), dp(context, 20), dp(context, 6))
            addView(TextView(context).apply {
                text = title
                textSize = 17f
                setTypeface(typeface, android.graphics.Typeface.BOLD)
                setTextColor(titleColor(p))
            })
            if (!subtitle.isNullOrBlank()) {
                addView(TextView(context).apply {
                    text = subtitle
                    textSize = 12.5f
                    setTextColor(bodyColor(p))
                    setPadding(0, dp(context, 4), 0, 0)
                })
            }
        }
    }

    fun themedInput(context: Context, hintText: String, initialValue: String = ""): EditText {
        val p = palette(context)
        val bg = p.surfaceRaised
        val textFg = ZArchiverTheme.ensureReadableOn(p.ink, bg, preferMuted = false)
        val hintFg = ZArchiverTheme.ensureReadableOn(p.muted, bg, preferMuted = true)
        return EditText(context).apply {
            hint = hintText
            setText(initialValue)
            setTextColor(textFg)
            setHintTextColor(hintFg)
            textSize = 14f
            setPadding(dp(context, 12), dp(context, 10), dp(context, 12), dp(context, 10))
            background = ZArchiverTheme.panel(bg, 8f, p.divider, dp(context, 1))
        }
    }

    fun styleButton(button: Button, context: Context, primary: Boolean = false, danger: Boolean = false) {
        val p = palette(context)
        val fg = when {
            danger -> ZArchiverTheme.ensureReadableOn(p.danger, p.surface, preferMuted = false)
            primary -> ZArchiverTheme.ensureReadableOn(p.accent, p.surface, preferMuted = false)
            else -> ZArchiverTheme.ensureReadableOn(p.ink, p.surface, preferMuted = false)
        }
        button.setTextColor(fg)
        button.isAllCaps = false
    }

    fun sanitizeDisplayName(rawPathOrName: String?, fallback: String): String {
        val raw = rawPathOrName?.trim().orEmpty()
        if (raw.isEmpty()) return fallback
        val decoded = runCatching { android.net.Uri.decode(raw) }.getOrDefault(raw)
        val normalized = runCatching {
            java.io.File(decoded).toPath().normalize().fileName?.toString()
        }.getOrNull()
        val candidate = normalized?.takeIf { it.isNotBlank() && it != "." && it != ".." }
            ?: decoded.substringAfterLast('/').substringAfterLast('\\')
                .takeIf { it.isNotBlank() && it != "." && it != ".." }
        return candidate ?: fallback
    }

    fun showConfirm(
        activity: Activity,
        title: String,
        message: String,
        positiveLabel: String = "确定",
        negativeLabel: String = "取消",
        danger: Boolean = false,
        onConfirm: () -> Unit
    ): AlertDialog? {
        if (activity.isFinishing || activity.isDestroyed) return null
        val p = palette(activity)
        val body = TextView(activity).apply {
            text = message
            textSize = 13.5f
            setTextColor(bodyColor(p))
            setPadding(dp(activity, 20), dp(activity, 10), dp(activity, 20), dp(activity, 6))
        }
        val dialog = AlertDialog.Builder(activity)
            .setCustomTitle(themedHeader(activity, title))
            .setView(body)
            .setNegativeButton(negativeLabel, null)
            .setPositiveButton(positiveLabel) { _, _ -> onConfirm() }
            .create()
        dialog.setOnShowListener { applyTheme(dialog, activity, accentNegativeAsDanger = false) }
        dialog.show()
        if (danger) {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE)
                ?.setTextColor(ZArchiverTheme.ensureReadableOn(p.danger, p.surface, preferMuted = false))
        }
        return dialog
    }

    fun attachCustomTitle(builder: AlertDialog.Builder, view: View): AlertDialog.Builder =
        builder.setCustomTitle(view)
}
