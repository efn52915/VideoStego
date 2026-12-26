package com.example.videostego.archive

import java.io.File
import java.io.IOException
import java.util.Locale

/** Shared, UI-neutral archive metadata used by archive screens and action menus. */
object ArchiveCatalog {
    enum class Action { BROWSE, CREATE, EXTRACT, ADD, REMOVE, RENAME, TEST, ENCRYPT }

    data class ArchiveInfo(
        val file: File,
        val format: ArchiveFormat,
        val lengthBytes: Long,
        val modifiedAt: Long,
        val canBrowse: Boolean,
        val canCreate: Boolean,
        val canExtract: Boolean,
        val canEditEntries: Boolean,
        val canReadEncrypted: Boolean,
        val canWriteEncrypted: Boolean,
        val canReadMultiVolume: Boolean,
        val canWriteMultiVolume: Boolean,
        val canTestIntegrity: Boolean
    )

    data class EntryInfo(val name: String, val isDirectory: Boolean, val uncompressedBytes: Long, val encrypted: Boolean)

    /** Returns null for ordinary files and rejects malformed ZIP/7Z/RAR signatures. */
    fun inspect(file: File): ArchiveInfo? {
        if (!file.isFile || !file.canRead()) return null
        val format = ArchiveRegistry.detect(file) ?: return null
        val caps = format.capabilities
        return ArchiveInfo(
            file = file,
            format = format,
            lengthBytes = file.length(),
            modifiedAt = file.lastModified(),
            canBrowse = caps.browse,
            canCreate = caps.create,
            canExtract = caps.extract,
            canEditEntries = caps.updateEntries,
            canReadEncrypted = caps.encryptedRead,
            canWriteEncrypted = caps.encryptedWrite,
            canReadMultiVolume = caps.multiVolumeRead,
            canWriteMultiVolume = caps.multiVolumeWrite,
            canTestIntegrity = caps.testIntegrity
        )
    }

    /** Action menus must call this before showing/enabling an operation. */
    fun isActionSupported(info: ArchiveInfo, action: Action): Boolean = when (action) {
        Action.BROWSE -> info.canBrowse
        Action.CREATE -> info.canCreate
        Action.EXTRACT -> info.canExtract
        Action.ADD, Action.REMOVE, Action.RENAME -> info.canEditEntries
        Action.TEST -> info.canTestIntegrity
        Action.ENCRYPT -> info.canWriteEncrypted
    }

    /** ZIP currently has a complete indexed reader; other formats keep their dedicated engines. */
    @Throws(IOException::class)
    fun listEntries(info: ArchiveInfo): List<EntryInfo> {
        if (!info.canBrowse) throw IOException("${info.format.displayName} 暂不支持浏览")
        if (info.format != ArchiveFormat.ZIP) {
            throw IOException("${info.format.displayName} 请使用对应格式的专用浏览/解压引擎")
        }
        return Zip4jArchiveReader.list(info.file).map {
            EntryInfo(it.name, it.directory, it.size, it.encrypted)
        }
    }

    fun formatSize(bytes: Long): String {
        if (bytes < 0L) return "未知大小"
        if (bytes < 1024L) return "$bytes B"
        val units = arrayOf("KB", "MB", "GB", "TB", "PB")
        var value = bytes.toDouble()
        var index = -1
        do { value /= 1024.0; index++ } while (value >= 1024.0 && index < units.lastIndex)
        return String.format(Locale.ROOT, "%.2f %s", value, units[index])
    }
}
