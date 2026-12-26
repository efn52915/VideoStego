package com.example.videostego.archive

import com.example.videostego.ArchiveSafetyPolicy
import com.example.videostego.core.AtomicFileCommit
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.PDDocumentNameDictionary
import com.tom_roush.pdfbox.pdmodel.PDEmbeddedFilesNameTreeNode
import com.tom_roush.pdfbox.pdmodel.common.PDNameTreeNode
import com.tom_roush.pdfbox.pdmodel.common.filespecification.PDComplexFileSpecification
import com.tom_roush.pdfbox.pdmodel.common.filespecification.PDEmbeddedFile
import java.io.EOFException
import java.io.FilterInputStream
import java.io.FilterOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.util.ArrayDeque

/** PDF EmbeddedFiles carrier I/O. Encryption/decryption remains owned by the shared payload engine. */
internal object PdfCarrierEngine {
    data class Progress(val percent: Int, val message: String, val completedBytes: Long = 0L, val totalBytes: Long = 0L)

    fun embedPayload(
        carrier: File,
        payload: File,
        output: File,
        attachmentName: String,
        bufferSize: Int,
        isCancelled: () -> Boolean,
        onProgress: (Progress) -> Unit
    ) {
        require(carrier.isFile && carrier.length() > 0L) { "PDF 载体不存在或为空" }
        require(payload.isFile && payload.length() > 0L) { "PDF 隐藏负载不存在或为空" }
        if (payload.length() > ArchiveSafetyPolicy.MAX_CARRIER_PAYLOAD_BYTES) throw IOException("PDF 隐藏负载超过安全处理上限")
        val stagedPdf = File.createTempFile("vdst_pdf_stage_", ".pdf", output.parentFile)
        val stagedOutput = AtomicFileCommit.createSiblingTemp(output, "vdst_pdf_output_")
        try {
            checkCancelled(isCancelled)
            PDDocument.load(carrier).use { document ->
                checkCancelled(isCancelled)
                val catalog = document.documentCatalog
                val nameDictionary = catalog.names ?: PDDocumentNameDictionary(catalog)
                val tree = nameDictionary.embeddedFiles ?: PDEmbeddedFilesNameTreeNode()
                if (findAttachments(tree, attachmentName).isNotEmpty()) {
                    throw IOException("该 PDF 已包含本应用的隐藏附件，请先提取或更换 PDF")
                }
                val embedded = FileInputStream(payload).use { source ->
                    val tracked = object : FilterInputStream(source) {
                        private var copied = 0L
                        private var lastReported = 0L
                        private fun publishProgressIfNeeded() {
                            if (copied - lastReported >= 256L * 1024L || copied >= payload.length()) {
                                reportPayloadProgress(copied, payload.length(), attachmentName, onProgress)
                                lastReported = copied
                            }
                        }
                        override fun read(): Int {
                            checkCancelled(isCancelled)
                            val value = super.read()
                            if (value >= 0) { copied++; publishProgressIfNeeded() }
                            return value
                        }
                        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                            checkCancelled(isCancelled)
                            val count = super.read(buffer, offset, length)
                            if (count > 0) {
                                copied += count.toLong()
                                publishProgressIfNeeded()
                            }
                            return count
                        }
                    }
                    PDEmbeddedFile(document, tracked)
                }
                embedded.subtype = "application/octet-stream"
                if (payload.length() <= Int.MAX_VALUE.toLong()) embedded.size = payload.length().toInt()
                val spec = PDComplexFileSpecification().apply {
                    file = attachmentName
                    fileUnicode = attachmentName
                    embeddedFile = embedded
                    embeddedFileUnicode = embedded
                }
                val kids = tree.kids
                if (!kids.isNullOrEmpty()) {
                    val preserved = kids.toMutableList()
                    val directNames = tree.names
                    if (!directNames.isNullOrEmpty()) {
                        val leaf = PDEmbeddedFilesNameTreeNode()
                        leaf.names = directNames.toMutableMap()
                        preserved.add(leaf)
                    }
                    val newLeaf = PDEmbeddedFilesNameTreeNode()
                    newLeaf.names = mutableMapOf(attachmentName to spec)
                    preserved.add(newLeaf)
                    tree.names = null
                    tree.kids = preserved.sortedWith(compareBy<PDNameTreeNode<PDComplexFileSpecification>> { it.lowerLimit ?: "" })
                } else {
                    val names = tree.names?.toMutableMap() ?: mutableMapOf()
                    names[attachmentName] = spec
                    tree.names = names
                }
                nameDictionary.embeddedFiles = tree
                catalog.names = nameDictionary
                checkCancelled(isCancelled)
                FileOutputStream(stagedPdf).use { raw ->
                    val cancellable = object : FilterOutputStream(raw) {
                        override fun write(value: Int) {
                            checkCancelled(isCancelled)
                            out.write(value)
                        }
                        override fun write(buffer: ByteArray, offset: Int, length: Int) {
                            checkCancelled(isCancelled)
                            out.write(buffer, offset, length)
                        }
                        override fun close() { flush() }
                    }
                    document.save(cancellable)
                    cancellable.flush()
                    raw.fd.sync()
                }
            }
            checkCancelled(isCancelled)
            FileOutputStream(stagedOutput).use { out ->
                FileInputStream(stagedPdf).use { input ->
                    val buffer = ByteArray(bufferSize.coerceIn(16 * 1024, 4 * 1024 * 1024))
                    var copied = 0L
                    try {
                        while (true) {
                            checkCancelled(isCancelled)
                            val n = input.read(buffer)
                            if (n < 0) break
                            if (n > 0) {
                                out.write(buffer, 0, n)
                                copied += n
                                val percent = (80 + copied * 19 / stagedPdf.length().coerceAtLeast(1L)).toInt().coerceIn(80, 99)
                                onProgress(Progress(percent, "正在保存 PDF（${copied / 1048576} / ${(stagedPdf.length() + 1048575) / 1048576} MB）", copied, stagedPdf.length()))
                            }
                        }
                        out.flush()
                        out.fd.sync()
                    } finally { buffer.fill(0) }
                }
            }
            if (stagedOutput.length() <= 0L) throw IOException("PDF 输出为空")
            PDDocument.load(stagedOutput).use { checkCancelled(isCancelled) }
            checkCancelled(isCancelled)
            AtomicFileCommit.commit(stagedOutput, output)
            onProgress(Progress(99, "PDF 隐藏附件写入完成"))
        } finally {
            stagedPdf.delete()
            stagedOutput.delete()
        }
    }

    fun extractPayload(
        pdf: File,
        outputPayload: File,
        attachmentName: String,
        bufferSize: Int,
        isCancelled: () -> Boolean,
        onProgress: (Progress) -> Unit
    ): Boolean {
        if (outputPayload.exists() && !outputPayload.delete()) throw IOException("无法清理上次 PDF 提取暂存文件")
        if (!pdf.isFile || pdf.length() <= 0L) return false
        var found = false
        try {
            checkCancelled(isCancelled)
            PDDocument.load(pdf).use { document ->
                checkCancelled(isCancelled)
                val tree = document.documentCatalog.names?.embeddedFiles ?: return false
                val matches = findAttachments(tree, attachmentName)
                if (matches.size > 1) throw IOException("PDF 中存在重复的应用隐藏附件，已拒绝提取")
                val spec = matches.singleOrNull() ?: return false
                val embedded = spec.embeddedFileUnicode ?: spec.embeddedFile
                    ?: throw IOException("PDF 隐藏附件缺少嵌入文件流")
                val expected = embedded.size.toLong().coerceAtLeast(0L)
                if (expected > ArchiveSafetyPolicy.MAX_CARRIER_PAYLOAD_BYTES) {
                    throw IOException("PDF 隐藏附件超过安全处理上限")
                }
                embedded.createInputStream().use { input ->
                    FileOutputStream(outputPayload).use { output ->
                        val buffer = ByteArray(bufferSize.coerceIn(16 * 1024, 4 * 1024 * 1024))
                        var copied = 0L
                        try {
                            while (true) {
                                checkCancelled(isCancelled)
                                val n = input.read(buffer)
                                if (n < 0) break
                                if (n > 0) {
                                    if (n.toLong() > ArchiveSafetyPolicy.MAX_CARRIER_PAYLOAD_BYTES - copied) {
                                        throw IOException("PDF 隐藏附件实际数据超过安全处理上限")
                                    }
                                    output.write(buffer, 0, n)
                                    copied += n
                                    if (expected > 0L) {
                                        val percent = (5 + copied * 15 / expected).toInt().coerceIn(5, 20)
                                        onProgress(Progress(percent, "正在读取 PDF 隐藏附件（${copied / 1048576} / ${(expected + 1048575) / 1048576} MB）", copied, expected))
                                    }
                                }
                            }
                            output.flush()
                        } finally { buffer.fill(0) }
                        if (copied <= 0L) throw IOException("PDF 隐藏附件为空")
                        if (expected > 0L && copied != expected) throw EOFException("PDF 隐藏附件长度不完整")
                    }
                }
                found = true
            }
            return found
        } catch (error: Exception) {
            outputPayload.delete()
            throw error
        }
    }

    private fun reportPayloadProgress(
        copied: Long,
        total: Long,
        attachmentName: String,
        onProgress: (Progress) -> Unit
    ) {
        val percent = (5L + copied.coerceAtMost(total) * 70L / total.coerceAtLeast(1L)).toInt().coerceIn(5, 75)
        onProgress(Progress(percent, "正在写入 PDF 隐藏附件 $attachmentName（${copied / 1048576} / ${(total + 1048575) / 1048576} MB）", copied, total))
    }

    private fun findAttachments(
        node: PDNameTreeNode<PDComplexFileSpecification>,
        targetName: String
    ): List<PDComplexFileSpecification> {
        val matches = mutableListOf<PDComplexFileSpecification>()
        val pending = ArrayDeque<Pair<PDNameTreeNode<PDComplexFileSpecification>, Int>>()
        pending.addLast(node to 0)
        var visited = 0
        while (pending.isNotEmpty()) {
            val (current, depth) = pending.removeLast()
            if (depth > 64) throw IOException("PDF 附件名称树层级异常")
            visited++
            if (visited > ArchiveSafetyPolicy.MAX_ENTRIES) throw IOException("PDF 附件名称树包含过多节点")
            current.names?.get(targetName)?.let(matches::add)
            current.kids?.forEach { child -> pending.addLast(child to depth + 1) }
        }
        return matches
    }

    private fun checkCancelled(isCancelled: () -> Boolean) {
        if (isCancelled()) throw java.util.concurrent.CancellationException("用户取消 PDF 载体任务")
    }
}
