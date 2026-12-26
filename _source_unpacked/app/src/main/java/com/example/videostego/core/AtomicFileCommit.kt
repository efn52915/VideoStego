package com.example.videostego.core

import java.io.File
import java.io.IOException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/**
 * Writes generated artifacts beside their destination and publishes only a completed file.
 * A failed/cancelled operation therefore cannot truncate an existing destination.
 */
object AtomicFileCommit {
    fun createSiblingTemp(destination: File, prefix: String = "vdst_stage_"): File {
        val parent = destination.absoluteFile.parentFile
            ?: throw IOException("输出文件缺少父目录")
        if (!parent.exists() && !parent.mkdirs()) throw IOException("无法创建输出目录：${parent.absolutePath}")
        if (!parent.isDirectory) throw IOException("输出路径不是目录：${parent.absolutePath}")
        return File.createTempFile(prefix, ".partial", parent)
    }

    @Throws(IOException::class)
    fun commit(staged: File, destination: File) {
        if (!staged.isFile || staged.length() <= 0L) throw IOException("待提交文件不存在或为空")
        val parent = destination.absoluteFile.parentFile
            ?: throw IOException("输出文件缺少父目录")
        if (staged.absoluteFile.parentFile != parent) {
            throw IOException("临时文件必须与目标文件位于同一目录")
        }
        try {
            Files.move(
                staged.toPath(), destination.toPath(),
                StandardCopyOption.ATOMIC_MOVE,
                StandardCopyOption.REPLACE_EXISTING
            )
        } catch (_: AtomicMoveNotSupportedException) {
            // Same-directory rename is the fallback on filesystems without ATOMIC_MOVE.
            Files.move(staged.toPath(), destination.toPath(), StandardCopyOption.REPLACE_EXISTING)
        }
        if (!destination.isFile || destination.length() <= 0L) {
            throw IOException("输出文件提交后校验失败")
        }
    }
    /**
     * Remove only old, app-owned output staging artifacts from the supplied directory.
     * The caller should pass cacheDir, never a user-selected folder. A seven-day grace
     * period avoids touching work that may still be active or awaiting system reschedule.
     */
    fun cleanupExpiredTemps(
        directory: File,
        nowMs: Long = System.currentTimeMillis(),
        maxAgeMs: Long = 7L * 24L * 60L * 60L * 1000L
    ): Int {
        if (maxAgeMs <= 0L) return 0
        val canonicalRoot = runCatching { directory.canonicalFile }.getOrNull() ?: return 0
        if (!canonicalRoot.isDirectory) return 0
        val cutoff = nowMs - maxAgeMs
        val ownedPrefixes = listOf(
            "vdst_vst_output_", "zip_output_", "mp4_output_", "vdst_pdf_output_",
            "vdst_vst_payload_", "zip_payload_", "mp4_payload_", "pdf_worker_payload_",
            "pdf_service_payload_", "pdf_payload_", "vdst_vst_extract_", "vdst_zip_extract_",
            "vdst_mp4_extract_", "vdst_pdf_extract_", "stego_service_", "vst_worker_",
            "vdst_pdf_stage_"
        )
        val ownedSuffixes = listOf(".partial", ".tmp", ".pending", ".pdf")
        var deleted = 0
        // Stream the cache directory: cleanup may run after a large batch and must not
        // allocate a File[] proportional to every unrelated cache entry.
        try {
            Files.newDirectoryStream(canonicalRoot.toPath()).use { entries ->
                for (entry in entries) {
                    val candidate = entry.toFile()
                    val canonical = runCatching { candidate.canonicalFile }.getOrNull() ?: continue
                    if (canonical.parentFile != canonicalRoot || !canonical.isFile) continue
                    if (runCatching { Files.isSymbolicLink(entry) }.getOrDefault(true)) continue
                    if (ownedSuffixes.none { candidate.name.endsWith(it) } || ownedPrefixes.none { candidate.name.startsWith(it) }) continue
                    if (canonical.lastModified() !in 1 until cutoff) continue
                    if (runCatching { Files.deleteIfExists(entry) }.getOrDefault(false)) deleted++
                }
            }
        } catch (_: Exception) {
            // Best-effort cleanup: an unreadable directory must not fail the task that
            // produced the artifact, and files not reached remain eligible next run.
        }
        return deleted
    }

}
