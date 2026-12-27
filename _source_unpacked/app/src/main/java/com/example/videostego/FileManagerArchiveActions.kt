package com.example.videostego

import java.io.File

/** Cheap archive classification helpers shared by browser rows and archive actions. */
internal object FileManagerArchiveActions {
    fun isTarArchive(file: File): Boolean = FileManagerFileTypeIndex.isTarArchiveName(file.name)

    /** Numbered 7Z volumes are recognized by filename; only the first part is opened. */
    fun isSevenZipVolume(file: File): Boolean =
        FileManagerFileTypeIndex.isNumberedSevenZipVolumeName(file.name)

    /** Detects an existing numbered volume set for the proposed archive name. */
    fun hasSevenZipVolumeFiles(baseArchive: File): Boolean =
        FileManagerFileTypeIndex.hasNumberedSevenZipVolumeFiles(baseArchive)

    fun isArchive(file: File): Boolean = isArchiveByDisplayName(file)

    /** Never opens a file or queries metadata; safe to use while binding a list row. */
    fun isArchiveByDisplayName(file: File): Boolean =
        FileManagerFileTypeIndex.isArchiveName(file.name)

    fun isGzipArchive(file: File): Boolean = FileManagerFileTypeIndex.isGzipArchiveName(file.name)

    fun isBzip2Archive(file: File): Boolean = FileManagerFileTypeIndex.isBzip2ArchiveName(file.name)

    fun isXzArchive(file: File): Boolean = FileManagerFileTypeIndex.isXzArchiveName(file.name)
}
