package com.example.videostego.ui.fm

import android.app.Activity
import android.app.AlertDialog
import android.os.Environment
import android.view.Gravity
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.nio.file.AtomicMoveNotSupportedException
import java.util.UUID
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Lightweight app-level soft recycle bin stored inside primary external storage.
 * Provides safe move-to-trash, one-tap restore to original path, and full purge.
 */
internal object RecycleBinHelper {

    private const val BIN_DIR_NAME = ".隐匿文件管家_回收站"
    private const val INDEX_NAME = "index.json"

    data class BinEntry(
        val trashedName: String,
        val originalPath: String,
        val deletedAtMs: Long
    )

    private fun binDir(): File {
        val dir = File(Environment.getExternalStorageDirectory(), BIN_DIR_NAME)
        if (!dir.exists() && !dir.mkdirs() && !dir.isDirectory) {
            throw IOException("无法创建回收站目录")
        }
        if (Files.isSymbolicLink(dir.toPath()) || !dir.isDirectory ||
            dir.absoluteFile.path != dir.canonicalFile.path) {
            throw IOException("回收站目录不安全")
        }
        return dir
    }

    private fun indexFile(): File = File(binDir(), INDEX_NAME)

    /** A corrupt index must never be treated as empty and overwritten by a later delete. */
    private fun readIndexStrict(): MutableList<BinEntry> {
        val file = indexFile()
        if (!Files.exists(file.toPath(), java.nio.file.LinkOption.NOFOLLOW_LINKS)) return ArrayList()
        if (!file.isFile || Files.isSymbolicLink(file.toPath())) throw IOException("回收站索引不是安全的普通文件")
        val arr = try {
            JSONArray(file.readText(Charsets.UTF_8))
        } catch (error: Exception) {
            throw IOException("回收站索引损坏；为避免丢失恢复记录，已停止修改回收站", error)
        }
        val list = ArrayList<BinEntry>(arr.length())
        val names = HashSet<String>()
        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i) ?: throw IOException("回收站索引包含无效项目")
            val trashed = obj.optString("trashedName")
            val original = obj.optString("originalPath")
            val ts = obj.optLong("deletedAtMs", 0L)
            if (trashed.isBlank() || trashed == "." || trashed == ".." ||
                trashed.contains('/') || trashed.contains('\\') || original.isBlank() ||
                !File(original).isAbsolute || !names.add(trashed)) {
                throw IOException("回收站索引包含无效或重复路径")
            }
            list.add(BinEntry(trashed, original, ts))
        }
        return list
    }

    /** Write-through atomic index replacement; failures are propagated to the transaction. */
    private fun writeIndex(entries: List<BinEntry>) {
        val destination = indexFile()
        if (Files.isSymbolicLink(destination.toPath())) throw IOException("回收站索引是符号链接；拒绝覆盖")
        val temporary = File(destination.parentFile, ".${INDEX_NAME}.${UUID.randomUUID()}.tmp")
        val arr = JSONArray()
        entries.forEach { entry ->
            arr.put(JSONObject().apply {
                put("trashedName", entry.trashedName)
                put("originalPath", entry.originalPath)
                put("deletedAtMs", entry.deletedAtMs)
            })
        }
        try {
            FileOutputStream(temporary).use { output ->
                output.write(arr.toString().toByteArray(Charsets.UTF_8))
                output.flush()
                output.fd.sync()
            }
            try {
                Files.move(temporary.toPath(), destination.toPath(),
                    StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(temporary.toPath(), destination.toPath(), StandardCopyOption.REPLACE_EXISTING)
            }
        } catch (error: Exception) {
            runCatching { Files.deleteIfExists(temporary.toPath()) }
            throw IOException("回收站索引写入失败；原索引已保留", error)
        }
    }

    private fun moveNoReplace(source: File, destination: File) {
        if (destination.exists() || Files.isSymbolicLink(destination.toPath())) {
            throw IOException("回收站目标名称冲突")
        }
        try {
            Files.move(source.toPath(), destination.toPath())
        } catch (error: Exception) {
            throw IOException("文件移动失败", error)
        }
        // Files.move returning normally is the commit signal. Do not second-guess it
        // with File.exists(), which can be stale on emulated/shared storage.
    }

    fun moveToBin(targets: List<File>): Pair<Int, Int> {
        val dir = binDir()
        val index = readIndexStrict()
        var ok = 0
        var fail = 0
        targets.forEach { source ->
            try {
                if (!source.exists() || Files.isSymbolicLink(source.toPath()) ||
                    source.absoluteFile.path != source.canonicalFile.path ||
                    source.canonicalFile.path == dir.canonicalFile.path ||
                    source.canonicalFile.path.startsWith(dir.canonicalPath + File.separator)) {
                    throw IOException("源文件不存在或路径不安全")
                }
                val safeName = "${System.currentTimeMillis()}_${UUID.randomUUID()}_${source.name}"
                val dest = File(dir, safeName)
                val entry = BinEntry(safeName, source.absolutePath, System.currentTimeMillis())

                // Persist the recovery mapping before moving. A crash before the move leaves
                // only a harmless stale row; a crash after the move remains recoverable.
                index.add(entry)
                try {
                    writeIndex(index)
                } catch (error: Exception) {
                    index.remove(entry)
                    throw error
                }
                try {
                    moveNoReplace(source, dest)
                    ok++
                } catch (moveError: Exception) {
                    val destinationMayContainMovedData =
                        Files.exists(dest.toPath(), java.nio.file.LinkOption.NOFOLLOW_LINKS)
                    if (destinationMayContainMovedData) {
                        // The provider/filesystem may report an error after the move took
                        // effect. Keep the recovery mapping rather than risk orphaning data.
                        fail++
                    } else {
                        index.remove(entry)
                        // If this rollback write fails, the stale row is safe: the UI filters
                        // entries whose trashed object does not exist, and the source is intact.
                        runCatching { writeIndex(index) }
                        fail++
                    }
                }
            } catch (_: Exception) {
                fail++
            }
        }
        return ok to fail
    }

    fun showDialog(activity: Activity, onChanged: () -> Unit = {}) {
        if (activity.isFinishing || activity.isDestroyed) return
        val p = FmDialogFactory.palette(activity)
        val dp = { v: Int -> FmDialogFactory.dp(activity, v) }
        val sdf = SimpleDateFormat("MM-dd HH:mm", Locale.getDefault())

        val listCol = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(8), dp(16), dp(8))
        }
        lateinit var dialog: AlertDialog

        fun refresh() {
            listCol.removeAllViews()
            val loaded = runCatching {
                val dir = binDir()
                dir to readIndexStrict().filter { File(dir, it.trashedName).exists() }.asReversed()
            }
            if (loaded.isFailure) {
                listCol.addView(TextView(activity).apply {
                    text = "回收站索引或目录不可用，已停止修改以保护现有文件。\n${loaded.exceptionOrNull()?.message.orEmpty()}"
                    textSize = 13f
                    setTextColor(FmDialogFactory.bodyColor(p))
                    gravity = Gravity.CENTER
                    setPadding(dp(12), dp(24), dp(12), dp(24))
                })
                return
            }
            val (dir, entries) = loaded.getOrThrow()
            if (entries.isEmpty()) {
                listCol.addView(TextView(activity).apply {
                    text = "回收站为空"
                    textSize = 13.5f
                    setTextColor(FmDialogFactory.bodyColor(p))
                    gravity = Gravity.CENTER
                    setPadding(dp(12), dp(24), dp(12), dp(24))
                })
                return
            }
            entries.forEach { entry ->
                val trashed = File(dir, entry.trashedName)
                val orig = File(entry.originalPath)
                val row = LinearLayout(activity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(dp(10), dp(8), dp(10), dp(8))
                    background = ZArchiverTheme.panel(p.surfaceRaised, 8f, p.divider, dp(1))
                }
                val info = LinearLayout(activity).apply {
                    orientation = LinearLayout.VERTICAL
                    addView(TextView(activity).apply {
                        text = FmDialogFactory.sanitizeDisplayName(entry.originalPath, entry.trashedName)
                        textSize = 13f
                        setTypeface(typeface, android.graphics.Typeface.BOLD)
                        setTextColor(FmDialogFactory.titleColor(p))
                    })
                    addView(TextView(activity).apply {
                        text = "原路径：${orig.parent.orEmpty()} · ${sdf.format(Date(entry.deletedAtMs))}"
                        textSize = 11f
                        setTextColor(FmDialogFactory.bodyColor(p))
                    })
                }
                val restoreBtn = Button(activity).apply {
                    text = "恢复"
                    textSize = 12f
                    FmDialogFactory.styleButton(this, activity, primary = true)
                    setOnClickListener {
                        val restored = runCatching {
                            val safeBin = binDir().canonicalFile
                            if (trashed.canonicalFile.parentFile != safeBin || Files.isSymbolicLink(trashed.toPath())) {
                                throw IOException("回收站项目路径无效")
                            }
                            val parent = orig.parentFile ?: throw IOException("原文件夹路径无效")
                            if (!parent.exists() && !parent.mkdirs() && !parent.isDirectory) {
                                throw IOException("无法创建原文件夹")
                            }
                            if (Files.isSymbolicLink(parent.toPath()) ||
                                parent.absoluteFile.path != parent.canonicalFile.path ||
                                orig.exists() || Files.isSymbolicLink(orig.toPath())) {
                                throw IOException("原路径已存在或不安全")
                            }
                            moveNoReplace(trashed, orig)
                            true
                        }.getOrDefault(false)
                        if (restored) {
                            val indexUpdated = runCatching {
                                val latest = readIndexStrict()
                                writeIndex(latest.filterNot { it.trashedName == entry.trashedName })
                            }.isSuccess
                            Toast.makeText(activity,
                                if (indexUpdated) "已恢复：${orig.name}" else "文件已恢复，但回收站索引未同步；该条目会因文件不存在而隐藏",
                                Toast.LENGTH_LONG).show()
                            onChanged()
                            refresh()
                        } else {
                            Toast.makeText(activity, "恢复失败（原文件未被覆盖）", Toast.LENGTH_SHORT).show()
                        }
                    }
                }
                row.addView(info, LinearLayout.LayoutParams(0, -2, 1f))
                row.addView(restoreBtn, LinearLayout.LayoutParams(-2, -2))
                listCol.addView(row, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(6) })
            }
        }

        refresh()
        val scroll = ScrollView(activity).apply { addView(listCol) }
        dialog = AlertDialog.Builder(activity)
            .setCustomTitle(FmDialogFactory.themedHeader(activity, "应用内回收站"))
            .setView(scroll)
            .setNegativeButton("关闭", null)
            .setNeutralButton("清空回收站") { _, _ ->
                FmDialogFactory.showConfirm(
                    activity = activity,
                    title = "清空回收站？",
                    message = "回收站内所有项目将被永久删除，无法恢复。",
                    positiveLabel = "清空",
                    negativeLabel = "取消",
                    danger = true
                ) {
                    val result = runCatching {
                        val dir = binDir()
                        val entries = readIndexStrict()
                        var removed = 0
                        var failed = 0
                        entries.forEach { entry ->
                            val item = File(dir, entry.trashedName)
                            val safe = item.canonicalFile.parentFile == dir.canonicalFile &&
                                !Files.isSymbolicLink(item.toPath())
                            val deleted = safe && (!item.exists() || item.deleteRecursively() && !item.exists())
                            if (deleted) removed++ else failed++
                        }
                        val remaining = entries.filter { File(dir, it.trashedName).exists() }
                        writeIndex(remaining)
                        removed to failed
                    }
                    val message = result.fold(
                        { (removed, failed) -> "已删除 $removed 项" + if (failed > 0) "，$failed 项删除失败并保留记录" else "" },
                        { "清理失败：${it.message ?: "回收站索引或目录不可用"}" }
                    )
                    Toast.makeText(activity, message, Toast.LENGTH_LONG).show()
                    onChanged()
                    refresh()
                }
            }
            .create()
        dialog.setOnShowListener { FmDialogFactory.applyTheme(dialog, activity) }
        dialog.show()
    }
}
