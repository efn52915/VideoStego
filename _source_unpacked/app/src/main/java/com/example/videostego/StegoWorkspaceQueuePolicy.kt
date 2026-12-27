package com.example.videostego

import java.io.File
import java.io.IOException

/** Pure queue policy shared by the hide workspace and its regression tests. */
internal object StegoWorkspaceQueuePolicy {
    const val MAX_PENDING_ITEMS = 64

    data class Candidate(val carrier: File, val payloads: List<File>)

    /** Adds one validated job without silently accepting duplicate inputs or exceeding durable-store limits. */
    @Throws(IOException::class)
    fun append(existing: List<Candidate>, carrier: File, payloads: List<File>): List<Candidate> {
        if (existing.size >= MAX_PENDING_ITEMS) throw IOException("隐藏队列最多允许 $MAX_PENDING_ITEMS 项")
        val validated = StegoWorkspaceInputValidator.validateEmbed(listOf(carrier), payloads)
        val candidate = Candidate(validated.carriers.single(), validated.hiddenFiles)
        val key = identity(candidate)
        if (existing.any { identity(it) == key }) throw IOException("相同的载体和待隐藏文件组合已在队列中")
        return existing + candidate
    }

    fun removeAt(entries: List<Candidate>, index: Int): List<Candidate> {
        if (index !in entries.indices) return entries
        return entries.toMutableList().also { it.removeAt(index) }
    }

    fun move(entries: List<Candidate>, index: Int, offset: Int): List<Candidate> {
        val target = index + offset
        if (index !in entries.indices || target !in entries.indices || offset == 0) return entries
        return entries.toMutableList().also { list ->
            val item = list.removeAt(index)
            list.add(target, item)
        }
    }

    /**
     * Expand one payload selection into one independent job per carrier. The input list is
     * never mutated; if any carrier is invalid, duplicated, or exceeds the queue limit, no
     * partial result is returned to the caller.
     */
    @Throws(IOException::class)
    fun appendCarriers(
        existing: List<Candidate>,
        carriers: List<File>,
        payloads: List<File>
    ): List<Candidate> {
        if (carriers.isEmpty()) throw IOException("至少选择一个 APK/载体")
        if (payloads.isEmpty()) throw IOException("至少选择一个待隐藏文件")

        // 1:1 对应：载体数量与待隐藏文件数量一致时按选择顺序配对；
        // 单边为 1 时保留“单载体多文件”或“单文件多载体”的既有行为。
        val paired = when {
            carriers.size == payloads.size -> carriers.indices.map { index ->
                carriers[index] to listOf(payloads[index])
            }
            carriers.size == 1 -> listOf(carriers.single() to payloads.toList())
            payloads.size == 1 -> carriers.map { it to listOf(payloads.single()) }
            else -> throw IOException(
                "载体数量与待隐藏文件数量不一致：载体 ${carriers.size} 个，待隐藏文件 ${payloads.size} 个。" +
                    "请按 1:1 对应选择（或只选 1 个载体隐藏全部文件，或只选 1 个文件隐藏到全部载体）。"
            )
        }
        var result = existing
        for ((carrier, carrierPayloads) in paired) {
            result = append(result, carrier, carrierPayloads)
        }
        return result
    }


    /**
     * Batch-submit semantics differ from the strict single-item editor: an already pending
     * carrier/payload pair is not a fatal error. Keep the existing item and append only new
     * pairs, so pressing Start again resumes the saved queue instead of aborting at dedupe.
     */
    fun appendCarriersSkippingDuplicates(
        existing: List<Candidate>,
        carriers: List<File>,
        payloads: List<File>
    ): List<Candidate> {
        if (carriers.isEmpty()) throw IOException("至少选择一个 APK/载体")
        if (payloads.isEmpty()) throw IOException("至少选择一个待隐藏文件")
        val paired: List<Pair<File, List<File>>> = when {
            carriers.size == payloads.size -> carriers.indices.map { carriers[it] to listOf(payloads[it]) }
            carriers.size == 1 -> listOf(carriers.single() to payloads)
            payloads.size == 1 -> carriers.map { it to listOf(payloads.single()) }
            else -> throw IOException(
                "载体数量与待隐藏文件数量不一致：载体 ${carriers.size} 个，待隐藏文件 ${payloads.size} 个。" +
                    "请按 1:1 对应选择（或只选 1 个载体隐藏全部文件，或只选 1 个文件隐藏到全部载体）。"
            )
        }
        var result = existing.toList()
        val seen = result.mapTo(HashSet()) { identity(it) }
        for ((carrier, files) in paired) {
            val validated = StegoWorkspaceInputValidator.validateEmbed(listOf(carrier), files)
            val candidate = Candidate(validated.carriers.single(), validated.hiddenFiles)
            if (seen.add(identity(candidate))) {
                if (result.size >= MAX_PENDING_ITEMS) throw IOException("隐藏队列最多允许 $MAX_PENDING_ITEMS 项")
                result = result + candidate
            }
        }
        return result
    }

    /** Revalidates every pending entry and rejects duplicate job identities before execution. */
    @Throws(IOException::class)
    fun validateAll(entries: List<Candidate>): List<Candidate> {
        if (entries.size > MAX_PENDING_ITEMS) throw IOException("隐藏队列超过安全上限")
        val result = ArrayList<Candidate>(entries.size)
        val seen = HashSet<String>(entries.size)
        entries.forEach { entry ->
            val validated = StegoWorkspaceInputValidator.validateEmbed(listOf(entry.carrier), entry.payloads)
            val candidate = Candidate(validated.carriers.single(), validated.hiddenFiles)
            if (!seen.add(identity(candidate))) throw IOException("隐藏队列中存在重复任务")
            result += candidate
        }
        return result
    }

    private fun identity(candidate: Candidate): String {
        val carrier = candidate.carrier.canonicalPath
        val payloads = candidate.payloads.map { it.canonicalPath }.sorted()
        return buildString {
            append(carrier.length).append(':').append(carrier).append('|')
            payloads.forEach { append(it.length).append(':').append(it).append('|') }
        }
    }
}
