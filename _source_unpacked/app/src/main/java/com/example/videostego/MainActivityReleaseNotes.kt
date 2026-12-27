package com.example.videostego

import android.app.AlertDialog
import android.text.InputType
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import java.io.IOException
import kotlin.concurrent.thread

    /** Online release-note dialog. The JSON endpoint is user-configurable and must be HTTPS. */
    internal fun MainActivity.showOnlineReleaseNotesDialog() {
        val input = EditText(this).apply {
            hint = "HTTPS 更新说明 JSON 地址"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            setText(prefs.getString("release_notes_url", "") ?: "")
            textSize = 14f
        }
        val result = TextView(this).apply {
            text = "当前版本：1.0\n填写在线更新说明地址后，点击“获取说明”。\n\nJSON 格式示例：{\"version\":\"1.1\",\"title\":\"版本更新\",\"content\":\"更新内容\",\"url\":\"https://...\"}"
            textSize = 13f
            setTextColor(com.example.videostego.ui.fm.ZArchiverTheme.current(this@showOnlineReleaseNotesDialog).ink)
            setPadding(0, dp2px(10f), 0, dp2px(8f))
        }
        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp2px(20f), dp2px(8f), dp2px(20f), dp2px(4f))
            addView(input)
            addView(result)
        }
        val dialog = AlertDialog.Builder(this)
            .setTitle("在线版本更新说明")
            .setView(panel)
            .setPositiveButton("获取说明", null)
            .setNeutralButton("保存地址", null)
            .setNegativeButton("关闭", null)
            .create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener {
                val url = input.text.toString().trim()
                if (!url.startsWith("https://", true)) {
                    result.text = "地址必须以 https:// 开头。"
                } else {
                    prefs.edit().putString("release_notes_url", url).apply()
                    result.text = "更新说明地址已保存。"
                    toast("在线更新说明地址已保存")
                }
            }
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val url = input.text.toString().trim()
                if (!url.startsWith("https://", true)) {
                    result.text = "请先填写有效的 HTTPS JSON 地址。"
                    return@setOnClickListener
                }
                prefs.edit().putString("release_notes_url", url).apply()
                result.text = "正在连接更新说明服务器…"
                dialog.getButton(AlertDialog.BUTTON_POSITIVE).isEnabled = false
                thread(name = "release-notes-fetch") {
                    val fetched = runCatching {
                        val connection = java.net.URL(url).openConnection() as java.net.HttpURLConnection
                        connection.connectTimeout = 8000
                        connection.readTimeout = 10000
                        connection.instanceFollowRedirects = false
                        connection.requestMethod = "GET"
                        connection.setRequestProperty("Accept", "application/json")
                        try {
                            val code = connection.responseCode
                            if (!connection.url.protocol.equals("https", true)) throw IOException("服务器重定向到非 HTTPS 地址，已拒绝")
                            if (code !in 200..299) throw IOException("服务器返回 HTTP $code")
                            val body = connection.inputStream.use { stream ->
                                val out = java.io.ByteArrayOutputStream()
                                val buffer = ByteArray(8192)
                                var total = 0
                                while (true) {
                                    val n = stream.read(buffer)
                                    if (n < 0) break
                                    total += n
                                    if (total > 256 * 1024) throw IOException("更新说明内容超过 256 KiB 限制")
                                    out.write(buffer, 0, n)
                                }
                                out.toString(Charsets.UTF_8.name())
                            }
                            val json = org.json.JSONObject(body)
                            val version = json.optString("version", "未知版本")
                            val title = json.optString("title", "版本更新说明")
                            val content = json.optString("content", "暂无更新内容")
                            val link = json.optString("url", "")
                            "$title\n远程版本：$version\n当前版本：1.0\n\n$content" + if (link.startsWith("https://")) "\n\n详情：$link" else ""
                        } finally { connection.disconnect() }
                    }.fold({ it }, { "获取失败：${it.message ?: it.javaClass.simpleName}\n请检查网络和 JSON 地址。" })
                    runOnUiThread {
                        if (!isFinishing && !isDestroyed && dialog.isShowing) {
                            result.text = fetched
                            dialog.getButton(AlertDialog.BUTTON_POSITIVE).isEnabled = true
                        }
                    }
                }
            }
        }
        dialog.show()
    }

