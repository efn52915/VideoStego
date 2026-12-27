package com.example.videostego.security

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.text.InputType
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import java.security.MessageDigest
import java.security.SecureRandom

/**
 * 零新依赖的应用锁管理器（SHA-256 加盐 PIN 哈希，绝不保存明文密码）。
 * 提供 30 秒解锁宽限期，避免调用系统文件选择器或分享后反复弹出。
 */
internal object AppLockManager {
    private const val PREF = "app_security_lock"
    private const val KEY_ENABLED = "lock_enabled"
    private const val KEY_HASH = "pin_hash"
    private const val KEY_SALT = "pin_salt"
    private const val GRACE_MS = 30_000L

    @Volatile
    private var lastUnlockedAtMs: Long = 0L

    fun isEnabled(context: Context): Boolean =
        context.getSharedPreferences(PREF, Context.MODE_PRIVATE).getBoolean(KEY_ENABLED, false) &&
            !context.getSharedPreferences(PREF, Context.MODE_PRIVATE).getString(KEY_HASH, null).isNullOrBlank()

    fun isCurrentlyUnlocked(): Boolean =
        lastUnlockedAtMs > 0L && (System.currentTimeMillis() - lastUnlockedAtMs) < GRACE_MS

    fun markUnlocked() {
        lastUnlockedAtMs = System.currentTimeMillis()
    }

    fun clearUnlockSession() {
        lastUnlockedAtMs = 0L
    }

    fun verifyPin(context: Context, pin: String): Boolean {
        val prefs = context.getSharedPreferences(PREF, Context.MODE_PRIVATE)
        val salt = prefs.getString(KEY_SALT, null) ?: return false
        val expected = prefs.getString(KEY_HASH, null) ?: return false
        val actual = hashPin(pin, salt)
        val ok = MessageDigest.isEqual(actual.toByteArray(), expected.toByteArray())
        if (ok) markUnlocked()
        return ok
    }

    fun setPin(context: Context, pin: String) {
        val saltBytes = ByteArray(16).also { SecureRandom().nextBytes(it) }
        val salt = saltBytes.joinToString("") { "%02x".format(it) }
        val hash = hashPin(pin, salt)
        context.getSharedPreferences(PREF, Context.MODE_PRIVATE).edit()
            .putString(KEY_SALT, salt)
            .putString(KEY_HASH, hash)
            .putBoolean(KEY_ENABLED, true)
            .apply()
        markUnlocked()
    }

    fun disableLock(context: Context) {
        context.getSharedPreferences(PREF, Context.MODE_PRIVATE).edit()
            .putBoolean(KEY_ENABLED, false)
            .remove(KEY_HASH)
            .remove(KEY_SALT)
            .apply()
        clearUnlockSession()
    }

    fun showSetupOrManageDialog(activity: Activity) {
        val enabled = isEnabled(activity)
        val items = if (enabled) arrayOf("修改 PIN 密码", "关闭应用锁") else arrayOf("设置 PIN 密码并启用应用锁")
        AlertDialog.Builder(activity)
            .setTitle("应用锁 · ${if (enabled) "已开启" else "未开启"}")
            .setItems(items) { _, i ->
                if (!enabled || i == 0) {
                    promptSetPin(activity)
                } else {
                    promptVerify(activity, "关闭应用锁需验证当前 PIN") {
                        disableLock(activity)
                        Toast.makeText(activity, "应用锁已关闭", Toast.LENGTH_SHORT).show()
                    }
                }
            }
            .setNegativeButton("取消", null)
            .show().also { com.example.videostego.ui.fm.FmDialogFactory.applyTheme(it, activity) }
    }

    private fun promptSetPin(activity: Activity) {
        val box = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            val pad = (18 * activity.resources.displayMetrics.density).toInt()
            setPadding(pad, pad / 2, pad, 0)
        }
        val p1 = EditText(activity).apply {
            hint = "请输入 4–12 位数字或字符 PIN"
            inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD
        }
        val p2 = EditText(activity).apply {
            hint = "请再次输入确认"
            inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD
        }
        box.addView(p1)
        box.addView(p2)
        AlertDialog.Builder(activity)
            .setTitle("设置应用锁 PIN")
            .setView(box)
            .setPositiveButton("保存并启用") { _, _ ->
                val v1 = p1.text?.toString().orEmpty()
                val v2 = p2.text?.toString().orEmpty()
                when {
                    v1.length < 4 -> Toast.makeText(activity, "PIN 长度至少 4 位", Toast.LENGTH_SHORT).show()
                    v1 != v2 -> Toast.makeText(activity, "两次输入不一致", Toast.LENGTH_SHORT).show()
                    else -> {
                        setPin(activity, v1)
                        Toast.makeText(activity, "应用锁已启用（加盐 SHA-256 存储）", Toast.LENGTH_SHORT).show()
                    }
                }
            }
            .setNegativeButton("取消", null)
            .show().also { com.example.videostego.ui.fm.FmDialogFactory.applyTheme(it, activity) }
    }

    fun promptVerify(activity: Activity, message: String = "请输入 PIN 解锁", onSuccess: () -> Unit) {
        val input = EditText(activity).apply {
            hint = "输入 PIN 密码"
            inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD
        }
        val container = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            val pad = (18 * activity.resources.displayMetrics.density).toInt()
            setPadding(pad, pad / 2, pad, 0)
            addView(TextView(activity).apply { text = message; textSize = 13f })
            addView(input)
        }
        val dlg = AlertDialog.Builder(activity)
            .setTitle("隐私验证")
            .setView(container)
            .setCancelable(false)
            .setPositiveButton("解锁", null)
            .setNegativeButton("退出") { _, _ -> activity.finish() }
            .show().also { com.example.videostego.ui.fm.FmDialogFactory.applyTheme(it, activity) }
        dlg.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            val pin = input.text?.toString().orEmpty()
            if (verifyPin(activity, pin)) {
                dlg.dismiss()
                onSuccess()
            } else {
                input.error = "PIN 错误"
            }
        }
    }

    private fun hashPin(pin: String, salt: String): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val bytes = digest.digest("$salt:$pin".toByteArray(Charsets.UTF_8))
        return bytes.joinToString("") { "%02x".format(it) }
    }
}
