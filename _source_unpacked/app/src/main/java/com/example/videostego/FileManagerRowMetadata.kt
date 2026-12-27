package com.example.videostego

import android.graphics.Bitmap

/** Immutable metadata captured during directory enumeration and reused by sorting/binding. */
internal data class FileRowMetadata(
    val isDirectory: Boolean,
    val isRegularFile: Boolean,
    val length: Long,
    val modified: Long
)

internal data class ApkDisplayMetadata(val appName: String, val packageName: String, val versionName: String)
internal data class ApkParsedInfo(val metadata: ApkDisplayMetadata, val icon: Bitmap)
