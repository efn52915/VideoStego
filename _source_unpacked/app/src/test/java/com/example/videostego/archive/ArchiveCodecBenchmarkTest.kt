package com.example.videostego.archive

import java.io.File
import java.lang.management.ManagementFactory
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Host-JVM regression benchmark; results are not Android-device measurements. */
class ArchiveCodecBenchmarkTest {
    private data class Measurement(
        val name: String,
        val createSamples: List<Long>,
        val extractSamples: List<Long>,
        val archiveBytes: Long,
        val sampledPeakHeapBytes: Long,
        val heapDeltaBytes: Long,
        val currentThreadCpuSamples: List<Long>
    )

    @Test
    fun recordsRepeatedComparableCreateExtractMeasurementsForTheSameDataset() {
        val root = createTestTempDir("archive-codec-benchmark-")
        try {
            val source = File(root, "benchmark-data").apply { mkdirs() }
            val nested = File(source, "nested").apply { mkdirs() }
            File(nested, "empty").mkdirs()
            // Deterministic mixed data: compressible runs plus less-compressible bytes.
            val large = ByteArray(8 * 1024 * 1024) { index ->
                if (index % 4096 < 3072) ((index / 13) % 23).toByte()
                else ((index * 73 + index / 101 + (index ushr 7)) and 0xff).toByte()
            }
            File(nested, "mixed.bin").writeBytes(large)
            repeat(128) { index ->
                val directory = File(source, "small/${index / 16}").apply { mkdirs() }
                File(directory, "item-$index.txt").writeText(
                    "archive benchmark fixture $index\n".repeat(12), Charsets.UTF_8
                )
            }
            val expected = source.walkTopDown().filter { it.isFile }
                .associate { it.relativeTo(source).invariantSeparatorsPath to sha256(it) }
            val inputBytes = source.walkTopDown().filter { it.isFile }.sumOf { it.length() }
            val archives = File(root, "archives").apply { mkdirs() }
            val outputRoot = File(root, "outputs").apply { mkdirs() }
            val measurements = mutableListOf<Measurement>()

            fun measure(name: String, archive: File, create: () -> Unit, extract: (File) -> Unit) {
                fun oneIteration(label: String): Pair<Long, Long> {
                    if (archive.exists() && !archive.delete()) {
                        throw AssertionError("Unable to clear previous benchmark archive: ${archive.name}")
                    }
                    val createStart = System.nanoTime()
                    create()
                    val createMillis = (System.nanoTime() - createStart) / 1_000_000L
                    val destination = File(outputRoot, label).apply {
                        if (exists() && !deleteRecursively()) {
                            throw AssertionError("Unable to clear benchmark output: ${name}")
                        }
                    }
                    val extractStart = System.nanoTime()
                    extract(destination)
                    val extractMillis = (System.nanoTime() - extractStart) / 1_000_000L
                    assertTreeHashes(File(destination, source.name), expected)
                    return createMillis to extractMillis
                }

                // One complete warm-up per format reduces first-use/JIT effects.
                oneIteration("$name-warmup")
                val runtime = Runtime.getRuntime()
                System.gc()
                Thread.sleep(100)
                val baselineHeap = runtime.totalMemory() - runtime.freeMemory()
                val peakHeap = AtomicLong(baselineHeap)
                val sampling = AtomicBoolean(true)
                val sampler = Thread({
                    while (sampling.get()) {
                        val used = runtime.totalMemory() - runtime.freeMemory()
                        peakHeap.accumulateAndGet(used) { current, sample -> maxOf(current, sample) }
                        try { Thread.sleep(5) } catch (_: InterruptedException) { break }
                    }
                }, "archive-benchmark-heap-sampler")
                val bean = ManagementFactory.getThreadMXBean()
                val threadId = Thread.currentThread().id
                val createSamples = ArrayList<Long>(MEASURED_ITERATIONS)
                val extractSamples = ArrayList<Long>(MEASURED_ITERATIONS)
                val cpuSamples = ArrayList<Long>(MEASURED_ITERATIONS)
                val cpuStart = if (bean.isCurrentThreadCpuTimeSupported) bean.getThreadCpuTime(threadId) else -1L
                sampler.start()
                try {
                    repeat(MEASURED_ITERATIONS) { iteration ->
                        val beforeCpu = if (bean.isCurrentThreadCpuTimeSupported) bean.getThreadCpuTime(threadId) else -1L
                        val (createMillis, extractMillis) = oneIteration("$name-run-$iteration")
                        createSamples += createMillis
                        extractSamples += extractMillis
                        val afterCpu = if (beforeCpu >= 0L) bean.getThreadCpuTime(threadId) else -1L
                        cpuSamples += if (beforeCpu >= 0L && afterCpu >= beforeCpu) {
                            (afterCpu - beforeCpu) / 1_000_000L
                        } else -1L
                    }
                    val usedPeak = peakHeap.get().coerceAtLeast(runtime.totalMemory() - runtime.freeMemory())
                    measurements += Measurement(
                        name = name,
                        createSamples = createSamples.toList(),
                        extractSamples = extractSamples.toList(),
                        archiveBytes = archive.length(),
                        sampledPeakHeapBytes = usedPeak,
                        heapDeltaBytes = (usedPeak - baselineHeap).coerceAtLeast(0L),
                        currentThreadCpuSamples = cpuSamples.toList()
                    )
                } finally {
                    sampling.set(false)
                    sampler.interrupt()
                    sampler.join(2_000L)
                    assertTrue("heap sampler must stop", !sampler.isAlive)
                }
                // Keep the total CPU sample scope explicit; it is not process-wide CPU.
                if (cpuStart >= 0L) assertTrue(bean.getThreadCpuTime(threadId) >= cpuStart)
            }

            val zip = File(archives, "plain.zip")
            measure("ZIP", zip, { Zip4jArchiveCreator.create(zip, listOf(source), 1, null) }) {
                Zip4jArchiveReader.extract(zip, it, null)
            }
            val aesZip = File(archives, "aes256.zip")
            measure("ZIP-AES256", aesZip, {
                Zip4jArchiveCreator.create(aesZip, listOf(source), 1, "benchmark-password".toCharArray())
            }) { Zip4jArchiveReader.extract(aesZip, it, "benchmark-password".toCharArray()) }

            val sevenZip = File(archives, "archive.7z")
            measure("7Z", sevenZip, { SevenZipArchiveCreator.create(listOf(source), sevenZip, null, null) }) {
                SevenZipArchiveExtractor.extract(sevenZip, it, null)
            }

            listOf(
                "TAR" to "tar",
                "TAR.GZ" to "tar.gz",
                "TAR.BZ2" to "tar.bz2",
                "TAR.XZ" to "tar.xz"
            ).forEach { (label, format) ->
                val archive = File(archives, "archive.$format")
                measure(label, archive, { TarArchiveCreator.create(listOf(source), archive, format) }) {
                    TarArchiveExtractor.extract(archive, it)
                }
            }

            val reportDirectory = File("build/test-results/testDebugUnitTest").apply { mkdirs() }
            val report = File(reportDirectory, "archive-codec-benchmark.json")
            val json = buildString {
                appendLine("{")
                appendLine("  \"schemaVersion\": 2,")
                appendLine("  \"measurementScope\": \"host_jvm_not_android_device\",")
                appendLine("  \"warmupIterations\": 1,")
                appendLine("  \"measuredIterations\": $MEASURED_ITERATIONS,")
                appendLine("  \"timeStatistic\": \"median_and_raw_samples\",")
                appendLine("  \"heapNote\": \"sampled host JVM heap; affected by GC and sampling interval; diagnostic only\",")
                appendLine("  \"cpuNote\": \"current test thread CPU only; excludes codec worker threads and is not process CPU\",")
                appendLine("  \"zip64Note\": \"synthetic ZIP64 end-record compatibility is tested separately; this is not a >4GiB throughput run\",")
                appendLine("  \"javaVersion\": \"${System.getProperty("java.version")}\",")
                appendLine("  \"availableProcessors\": ${Runtime.getRuntime().availableProcessors()},")
                appendLine("  \"maxHeapBytes\": ${Runtime.getRuntime().maxMemory()},")
                appendLine("  \"heapSamplingIntervalMs\": 5,")
                appendLine("  \"dataset\": {\"fileCount\": ${expected.size}, \"inputBytes\": $inputBytes},")
                appendLine("  \"results\": [")
                measurements.forEachIndexed { index, item ->
                    append("    {\"format\": \"${item.name}\", ")
                    append("\"createMillisMedian\": ${median(item.createSamples)}, ")
                    append("\"createMillisSamples\": ${item.createSamples.joinToString(prefix = "[", postfix = "]")}, ")
                    append("\"extractMillisMedian\": ${median(item.extractSamples)}, ")
                    append("\"extractMillisSamples\": ${item.extractSamples.joinToString(prefix = "[", postfix = "]")}, ")
                    append("\"archiveBytes\": ${item.archiveBytes}, ")
                    append("\"sampledPeakHeapBytes\": ${item.sampledPeakHeapBytes}, ")
                    append("\"heapDeltaBytes\": ${item.heapDeltaBytes}, ")
                    append("\"currentThreadCpuMillisMedian\": ${median(item.currentThreadCpuSamples)}, ")
                    append("\"currentThreadCpuMillisSamples\": ${item.currentThreadCpuSamples.joinToString(prefix = "[", postfix = "]")}}")
                    appendLine(if (index == measurements.lastIndex) "" else ",")
                }
                appendLine("  ]")
                appendLine("}")
            }
            report.writeText(json, Charsets.UTF_8)
            assertTrue("benchmark JSON report must be generated", report.isFile && report.length() > 0L)
            assertEquals("all comparable formats must be measured", 7, measurements.size)
        } finally {
            root.deleteRecursively()
        }
    }

    private fun median(values: List<Long>): Long {
        require(values.isNotEmpty())
        val sorted = values.sorted()
        return sorted[sorted.size / 2]
    }

    private fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().buffered().use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                digest.update(buffer, 0, count)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    private fun assertTreeHashes(root: File, expected: Map<String, String>) {
        assertTrue("extracted root missing: ${root.absolutePath}", root.isDirectory)
        val actual = root.walkTopDown().filter { it.isFile }
            .associate { it.relativeTo(root).invariantSeparatorsPath to sha256(it) }
        assertEquals("extracted file set must match", expected.keys, actual.keys)
        expected.forEach { (name, digest) -> assertEquals("SHA-256 mismatch: $name", digest, actual[name]) }
    }

    private companion object {
        const val MEASURED_ITERATIONS = 3
    }
}
