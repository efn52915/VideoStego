package com.example.videostego

import android.app.Activity
import android.content.Context
import android.view.WindowManager

/**
 * 隐私防窥与窗口安全策略：
 * 通过 WindowManager.LayoutParams.FLAG_SECURE 防止隐写密码、载体与文件列表在截屏、录屏及最近任务缩略图中泄露。
 */
internal object SecurityPrivacyPolicy {
    private const val PREFS_NAME = "stego_prefs"
    const val KEY_SCREEN_SHIELD_ENABLED = "privacy_screen_shield_enabled"

    fun isScreenShieldEnabled(context: Context): Boolean =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getBoolean(KEY_SCREEN_SHIELD_ENABLED, false)

    fun setScreenShieldEnabled(context: Context, enabled: Boolean) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_SCREEN_SHIELD_ENABLED, enabled)
            .apply()
    }

    fun applyWindowSecurity(activity: Activity) {
        val enabled = isScreenShieldEnabled(activity)
        applyWindowSecurityFlag(activity, enabled)
    }

    fun applyWindowSecurityFlag(activity: Activity, enabled: Boolean) {
        val window = activity.window ?: return
        if (enabled) {
            window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        } else {
            window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
        }
    }

    /** Pure-JVM helper for unit testing policy flag calculation. */
    internal fun computeSecureWindowFlags(currentFlags: Int, enabled: Boolean): Int =
        if (enabled) currentFlags or WindowManager.LayoutParams.FLAG_SECURE
        else currentFlags and WindowManager.LayoutParams.FLAG_SECURE.inv()
}
