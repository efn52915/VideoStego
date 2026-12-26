package com.example.videostego

import java.io.File

/** Shared file classification and size presentation used by file-manager UI modules. */
internal fun FileManagerActivity.isImage(file: File): Boolean =
    FileManagerFilePresentationPolicy.isImage(file.extension)

internal fun FileManagerActivity.isVideo(file: File): Boolean =
    FileManagerFilePresentationPolicy.isVideo(file.extension)

internal fun FileManagerActivity.fileKind(
    file: File,
    isDirectory: Boolean = metadataFor(file).isDirectory,
    archiveHint: Boolean? = null
): String = FileManagerFilePresentationPolicy.fileKind(
    extension = file.extension,
    isDirectory = isDirectory,
    isArchive = archiveHint ?: FileManagerArchiveActions.isArchive(file)
)

internal fun FileManagerActivity.formatSize(bytes: Long): String =
    FileManagerFilePresentationPolicy.formatSize(bytes)
