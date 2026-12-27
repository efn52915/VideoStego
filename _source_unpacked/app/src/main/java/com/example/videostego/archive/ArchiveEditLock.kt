package com.example.videostego.archive

import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.attribute.BasicFileAttributes
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.locks.ReentrantLock

/** Serializes in-process edits targeting the same archive and detects source replacement. */
internal object ArchiveEditLock {
    private class LockRef(val lock: ReentrantLock = ReentrantLock(), var users: Int = 0)
    private val locks = ConcurrentHashMap<String, LockRef>()

    @Throws(InterruptedException::class)
    fun <T> withArchiveLock(archive: File, action: () -> T): T {
        val key = archive.canonicalPath
        val ref = locks.compute(key) { _, current ->
            (current ?: LockRef()).also { it.users++ }
        }!!
        try {
            ref.lock.lockInterruptibly()
        } catch (error: InterruptedException) {
            release(key, ref)
            throw error
        }
        try {
            return action()
        } finally {
            ref.lock.unlock()
            release(key, ref)
        }
    }

    private fun release(key: String, ref: LockRef) {
        locks.computeIfPresent(key) { _, current ->
            if (current !== ref) current
            else {
                current.users--
                if (current.users <= 0) null else current
            }
        }
    }

    data class Snapshot internal constructor(
        val size: Long,
        val modifiedMillis: Long,
        val fileKey: Any?
    ) {
        fun stillMatches(file: File): Boolean {
            return try {
                if (Files.isSymbolicLink(file.toPath())) return false
                val attrs = Files.readAttributes(
                    file.toPath(), BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS
                )
                attrs.isRegularFile && attrs.size() == size &&
                    attrs.lastModifiedTime().toMillis() == modifiedMillis &&
                    (fileKey == null || attrs.fileKey() == fileKey)
            } catch (_: Exception) {
                false
            }
        }
    }

    @Throws(IOException::class)
    fun snapshot(file: File): Snapshot {
        if (Files.isSymbolicLink(file.toPath())) throw IOException("不允许编辑符号链接归档")
        val attrs = Files.readAttributes(
            file.toPath(), BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS
        )
        if (!attrs.isRegularFile) throw IOException("归档源不是普通文件")
        return Snapshot(attrs.size(), attrs.lastModifiedTime().toMillis(), attrs.fileKey())
    }
}
