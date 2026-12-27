package com.example.videostego.archive

import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

/**
 * Cross-tool compatibility tests. The application creates archives that independent
 * command-line tools must inspect/extract, and independent tools create archives that
 * the application readers must extract. CI installs 7-Zip and GNU tar before JVM tests.
 */
class ArchiveCodecInteropTest {
    @Test
    fun applicationAndIndependentToolsExchangeZipAesSevenZipAndTarFamilyArchives() {
        val sevenZip = listOf("7zz", "7z").firstOrNull(::commandAvailable) ?: run {
            assumeTrue("7-Zip CLI is required for archive interoperability tests", false)
            return
        }
        assumeTrue("GNU tar is required for archive interoperability tests", commandAvailable("tar"))

        val root = createTestTempDir("archive-codec-interop-")
        try {
            val source = File(root, "源目录").apply { mkdirs() }
            File(source, "说明.txt").writeText("跨工具归档互操作\nZIP AES / 7Z / TAR family\n", Charsets.UTF_8)
            File(source, "empty").mkdirs()
            val payload = ByteArray(384 * 1024 + 37) { index ->
                ((index * 31 + index / 97 + (index ushr 4)) and 0xff).toByte()
            }
            File(source, "nested").mkdirs()
            File(source, "nested/data.bin").writeBytes(payload)
            val expected = mapOf(
                "说明.txt" to sha256(File(source, "说明.txt")),
                "nested/data.bin" to sha256(File(source, "nested/data.bin"))
            )
            val password = "interop-password-256"

            // App -> independent 7-Zip: ordinary ZIP, WinZip AES-256 ZIP and 7Z.
            val appZip = File(root, "app.zip")
            Zip4jArchiveCreator.create(appZip, listOf(source), 1, null)
            assertExternalSevenZipExtracts(sevenZip, appZip, File(root, "external-app-zip"), null, expected, source.name)

            val appAesZip = File(root, "app-aes.zip")
            Zip4jArchiveCreator.create(appAesZip, listOf(source), 1, password.toCharArray())
            assertExternalSevenZipExtracts(sevenZip, appAesZip, File(root, "external-app-aes"), password, expected, source.name)

            val app7z = File(root, "app.7z")
            SevenZipArchiveCreator.create(listOf(source), app7z, password.toCharArray(), null)
            assertExternalSevenZipExtracts(sevenZip, app7z, File(root, "external-app-7z"), password, expected, source.name)

            // App -> independent GNU tar: all four TAR stream variants.
            val tarVariants = listOf(
                Triple("tar", "app.tar", listOf("-xf")),
                Triple("tar.gz", "app.tar.gz", listOf("-xzf")),
                Triple("tar.bz2", "app.tar.bz2", listOf("-xjf")),
                Triple("tar.xz", "app.tar.xz", listOf("-xJf"))
            )
            tarVariants.forEachIndexed { index, (format, name, extractFlags) ->
                val archive = File(root, name)
                TarArchiveCreator.create(listOf(source), archive, format)
                val listing = runCommand(listOf("tar", "-tf", archive.absolutePath), root)
                assertTrue("GNU tar must list app-created $format", listing.contains("nested/data.bin"))
                val destination = File(root, "external-tar-$index").apply { mkdirs() }
                runCommand(listOf("tar") + extractFlags + listOf(archive.absolutePath, "-C", destination.absolutePath), root)
                assertTreeHashes(File(destination, source.name), expected)
            }

            // Independent 7-Zip -> app: plain/AES ZIP and encrypted 7Z.
            val externalZip = File(root, "external.zip")
            runCommand(listOf(sevenZip, "a", "-tzip", externalZip.absolutePath, source.name), root)
            val appZipOut = File(root, "app-read-external-zip")
            Zip4jArchiveReader.extract(externalZip, appZipOut, null)
            assertTreeHashes(File(appZipOut, source.name), expected)

            val externalAesZip = File(root, "external-aes.zip")
            runCommand(listOf(sevenZip, "a", "-tzip", "-mem=AES256", "-p$password", externalAesZip.absolutePath, source.name), root)
            val appAesOut = File(root, "app-read-external-aes")
            Zip4jArchiveReader.extract(externalAesZip, appAesOut, password.toCharArray())
            assertTreeHashes(File(appAesOut, source.name), expected)

            val external7z = File(root, "external.7z")
            runCommand(listOf(sevenZip, "a", "-t7z", "-p$password", "-mhe=on", external7z.absolutePath, source.name), root)
            val app7zOut = File(root, "app-read-external-7z")
            SevenZipArchiveExtractor.extract(external7z, app7zOut, password.toCharArray())
            assertTreeHashes(File(app7zOut, source.name), expected)

            // Independent GNU tar -> app: TAR, GZIP, BZIP2 and XZ streams.
            val externalTarCommands = listOf(
                "tar" to listOf("-cf"),
                "tar.gz" to listOf("-czf"),
                "tar.bz2" to listOf("-cjf"),
                "tar.xz" to listOf("-cJf")
            )
            externalTarCommands.forEachIndexed { index, (format, flags) ->
                val suffix = when (format) {
                    "tar" -> ".tar"
                    "tar.gz" -> ".tar.gz"
                    "tar.bz2" -> ".tar.bz2"
                    else -> ".tar.xz"
                }
                val archive = File(root, "external-$index$suffix")
                runCommand(listOf("tar") + flags + listOf(archive.absolutePath, "-C", root.absolutePath, source.name), root)
                val destination = File(root, "app-read-tar-$index")
                TarArchiveExtractor.extract(archive, destination)
                assertTreeHashes(File(destination, source.name), expected)
            }
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun realZip64EntryCountBeyondClassicLimitIsReadableByAppAndSevenZip() {
        val sevenZip = listOf("7zz", "7z").firstOrNull(::commandAvailable) ?: run {
            assumeTrue("7-Zip CLI is required for ZIP64 interoperability test", false)
            return
        }
        val root = createTestTempDir("zip64-entry-count-")
        try {
            val archive = File(root, "many-entries.zip")
            ZipOutputStream(archive.outputStream().buffered()).use { output ->
                repeat(65_536) { index ->
                    output.putNextEntry(ZipEntry("entry-%05d.txt".format(index)))
                    output.closeEntry()
                }
            }

            val entries = Zip4jArchiveReader.list(archive)
            assertEquals("ZIP64 entry count must exceed the classic ZIP limit", 65_536, entries.size)
            runCommand(listOf(sevenZip, "t", archive.absolutePath), root)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun syntheticZip64EndRecordsAreAcceptedByApplicationAndIndependentSevenZip() {
        val sevenZip = listOf("7zz", "7z").firstOrNull(::commandAvailable) ?: run {
            assumeTrue("7-Zip CLI is required for ZIP64 interoperability test", false)
            return
        }
        val root = createTestTempDir("zip64-interop-")
        try {
            val source = File(root, "zip64.txt").apply { writeText("ZIP64 end-record interoperability") }
            val archive = File(root, "zip64.zip")
            Zip4jArchiveCreator.create(archive, listOf(source), 1, null)
            promoteEndRecordsToZip64(archive)

            val entries = Zip4jArchiveReader.list(archive)
            assertTrue(entries.any { !it.directory && it.name.endsWith("zip64.txt") })
            val appOutput = File(root, "app-output")
            Zip4jArchiveReader.extract(archive, appOutput, null)
            assertEquals(source.readText(), File(appOutput, source.name).readText())

            runCommand(listOf(sevenZip, "t", archive.absolutePath), root)
            val externalOutput = File(root, "external-output").apply { mkdirs() }
            runCommand(listOf(sevenZip, "x", "-y", "-o${externalOutput.absolutePath}", archive.absolutePath), root)
            assertEquals(source.readText(), File(externalOutput, source.name).readText())
        } finally {
            root.deleteRecursively()
        }
    }

    private fun assertExternalSevenZipExtracts(
        sevenZip: String,
        archive: File,
        destination: File,
        password: String?,
        expected: Map<String, String>,
        rootName: String
    ) {
        val args = mutableListOf(sevenZip, "t")
        if (password != null) args += "-p$password"
        args += archive.absolutePath
        runCommand(args, archive.parentFile)
        destination.mkdirs()
        val extract = mutableListOf(sevenZip, "x", "-y", "-o${destination.absolutePath}")
        if (password != null) extract += "-p$password"
        extract += archive.absolutePath
        runCommand(extract, archive.parentFile)
        assertTreeHashes(File(destination, rootName), expected)
    }

    private fun commandAvailable(command: String): Boolean = runCatching {
        val process = ProcessBuilder("sh", "-c", "command -v '$command'").start()
        process.waitFor(10, TimeUnit.SECONDS) && process.exitValue() == 0
    }.getOrDefault(false)

    private fun runCommand(command: List<String>, workingDirectory: File): String {
        val log = File.createTempFile("archive-interop-", ".log", workingDirectory)
        try {
            val process = ProcessBuilder(command)
                .directory(workingDirectory)
                .redirectErrorStream(true)
                .redirectOutput(log)
                .start()
            if (!process.waitFor(90, TimeUnit.SECONDS)) {
                process.destroyForcibly()
                throw AssertionError("Command timed out: ${command.joinToString(" ")}")
            }
            val output = log.readText(Charsets.UTF_8)
            assertEquals("Command failed: ${command.joinToString(" ")}\n$output", 0, process.exitValue())
            return output
        } finally {
            log.delete()
        }
    }

    private fun sha256(file: File): String = MessageDigest.getInstance("SHA-256")
        .digest(file.readBytes()).joinToString("") { "%02x".format(it) }

    private fun assertTreeHashes(root: File, expected: Map<String, String>) {
        assertTrue("extracted root missing: ${root.absolutePath}", root.isDirectory)
        expected.forEach { (relative, digest) ->
            val actual = File(root, relative)
            assertTrue("missing extracted entry: $relative", actual.isFile)
            assertEquals("SHA-256 mismatch: $relative", digest, sha256(actual))
        }
    }

    /** Rewrites a small valid ZIP's end records to ZIP64 sentinels without a multi-GB fixture. */
    private fun promoteEndRecordsToZip64(file: File) {
        val bytes = file.readBytes()
        val minimum = maxOf(0, bytes.size - 65_557)
        var endOffset = -1
        for (index in bytes.size - 22 downTo minimum) {
            if (readUInt(bytes, index) == 0x06054b50L) {
                val commentLength = readUShort(bytes, index + 20)
                if (index + 22 + commentLength == bytes.size) {
                    endOffset = index
                    break
                }
            }
        }
        check(endOffset >= 0) { "ZIP end record not found" }
        val disk = readUShort(bytes, endOffset + 4)
        val centralDisk = readUShort(bytes, endOffset + 6)
        val diskEntries = readUShort(bytes, endOffset + 8)
        val totalEntries = readUShort(bytes, endOffset + 10)
        val centralSize = readUInt(bytes, endOffset + 12)
        val centralOffset = readUInt(bytes, endOffset + 16)
        val zip64End = ByteBuffer.allocate(56).order(ByteOrder.LITTLE_ENDIAN).apply {
            putInt(0x06064b50); putLong(44L); putShort(45); putShort(45)
            putInt(disk); putInt(centralDisk); putLong(diskEntries.toLong()); putLong(totalEntries.toLong())
            putLong(centralSize); putLong(centralOffset)
        }.array()
        val locator = ByteBuffer.allocate(20).order(ByteOrder.LITTLE_ENDIAN).apply {
            putInt(0x07064b50); putInt(0); putLong(endOffset.toLong()); putInt(1)
        }.array()
        val classicEnd = bytes.copyOfRange(endOffset, bytes.size).apply {
            ByteBuffer.wrap(this).order(ByteOrder.LITTLE_ENDIAN).apply {
                putShort(8, 0xffff.toShort()); putShort(10, 0xffff.toShort())
                putInt(12, -1); putInt(16, -1)
            }
        }
        file.outputStream().use { output ->
            output.write(bytes, 0, endOffset)
            output.write(zip64End)
            output.write(locator)
            output.write(classicEnd)
        }
    }

    private fun readUShort(bytes: ByteArray, offset: Int): Int =
        (bytes[offset].toInt() and 0xff) or ((bytes[offset + 1].toInt() and 0xff) shl 8)

    private fun readUInt(bytes: ByteArray, offset: Int): Long =
        readUShort(bytes, offset).toLong() or (readUShort(bytes, offset + 2).toLong() shl 16)
}
