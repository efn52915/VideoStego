package com.example.videostego.archive

import java.io.File

/** Test-only replacement for the deprecated kotlin.io.createTempDir. */
internal fun createTestTempDir(prefix: String): File {
    val tempFile = File.createTempFile(prefix, null)
    tempFile.delete()
    val dir = File(tempFile.absolutePath)
    if (!dir.mkdirs()) throw IllegalStateException("cannot create temp dir: $dir")
    return dir
}
