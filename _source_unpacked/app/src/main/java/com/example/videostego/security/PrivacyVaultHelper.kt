package com.example.videostego.security

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.os.Environment
import android.text.format.Formatter
import android.widget.Toast
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.StandardCopyOption
import java.security.KeyStore
import java.security.MessageDigest
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.spec.GCMParameterSpec
import kotlin.concurrent.thread

/** Encrypted private-file vault. Existing plaintext entries are upgraded when the vault is opened. */
internal object PrivacyVaultHelper {
    fun vaultDir(context: Context): File =
        File(context.noBackupFilesDir, "privacy_vault").apply { if (!exists()) mkdirs() }

    fun moveIntoVault(activity: Activity, file: File, onDone: () -> Unit) {
        if (!file.exists() || !file.isFile || java.nio.file.Files.isSymbolicLink(file.toPath())) {
            Toast.makeText(activity, "目前支持将单个普通文件移入隐私保险箱", Toast.LENGTH_SHORT).show()
            return
        }
        val destDir = vaultDir(activity)
        val target = uniqueFile(destDir, file.name)
        val temp = File(destDir, ".vault-tmp-${UUID.randomUUID()}")
        val dlg = AlertDialog.Builder(activity)
            .setTitle("正在加密并移入隐私保险箱...")
            .setMessage(file.name)
            .setCancelable(false)
            .show().also { com.example.videostego.ui.fm.FmDialogFactory.applyTheme(it, activity) }
        thread(name = "fm-vault-in") {
            val sourceLength = file.length()
            val sourceModified = file.lastModified()
            val result = runCatching {
                PrivacyVaultCrypto.encrypt(file, temp)
                check(file.isFile && file.length() == sourceLength && file.lastModified() == sourceModified) {
                    "Source file changed while it was being encrypted"
                }
                PrivacyVaultCrypto.replaceAtomically(temp, target)
                check(file.delete()) { "Encrypted copy saved, but original file could not be removed" }
                true
            }
            if (result.isFailure) {
                temp.delete()
                target.delete()
            }
            activity.runOnUiThread {
                if (dlg.isShowing) dlg.dismiss()
                Toast.makeText(
                    activity,
                    if (result.isSuccess) "已加密移入隐私保险箱" else "移入失败，原文件已保留",
                    Toast.LENGTH_LONG
                ).show()
                if (result.isSuccess) onDone()
            }
        }
    }

    fun showVaultBrowser(activity: Activity) {
        if (AppLockManager.isEnabled(activity) && !AppLockManager.isCurrentlyUnlocked()) {
            AppLockManager.promptVerify(activity, "访问隐私保险箱需验证 PIN") { loadVaultBrowser(activity) }
        } else {
            loadVaultBrowser(activity)
        }
    }

    private fun loadVaultBrowser(activity: Activity) {
        val dir = vaultDir(activity)
        thread(name = "fm-vault-open") {
            val migration = runCatching {
                dir.listFiles()?.filter { it.isFile && it.name.startsWith(".vault-tmp-") }?.forEach { it.delete() }
                dir.listFiles()?.filter { it.isFile && !it.name.startsWith(".vault-tmp-") }?.forEach {
                    PrivacyVaultCrypto.encryptLegacyInPlace(it)
                }
            }
            val files = if (migration.isSuccess) {
                dir.listFiles()?.filter { it.isFile && !it.name.startsWith(".vault-tmp-") }
                    ?.sortedByDescending { it.lastModified() }.orEmpty()
            } else emptyList()
            activity.runOnUiThread {
                if (migration.isFailure) {
                    Toast.makeText(activity, "保险箱加密升级失败，原文件未主动删除，请检查设备存储与安全服务", Toast.LENGTH_LONG).show()
                } else if (files.isEmpty()) {
                    Toast.makeText(activity, "隐私保险箱为空（长按文件可移入）", Toast.LENGTH_SHORT).show()
                } else {
                    val labels = files.map {
                        "${it.name}\n${Formatter.formatFileSize(activity, it.length())}"
                    }.toTypedArray()
                    AlertDialog.Builder(activity)
                        .setTitle("隐私保险箱（${files.size} 项，已加密）")
                        .setItems(labels) { _, idx ->
                            val chosen = files[idx]
                            val ops = arrayOf("还原到 Download 目录", "覆写后删除（闪存无法保证彻底清除）")
                            AlertDialog.Builder(activity)
                                .setTitle(chosen.name)
                                .setItems(ops) { _, op ->
                                    when (op) {
                                        0 -> restoreToDownload(activity, chosen)
                                        1 -> thread(name = "fm-vault-shred") {
                                            val ok = AppSecurityExtras.shredFile(chosen, 1)
                                            activity.runOnUiThread {
                                                Toast.makeText(activity, if (ok) "已覆写并删除（无法保证底层数据彻底清除）" else "删除失败", Toast.LENGTH_SHORT).show()
                                                loadVaultBrowser(activity)
                                            }
                                        }
                                    }
                                }
                                .setNegativeButton("取消", null)
                                .show().also { com.example.videostego.ui.fm.FmDialogFactory.applyTheme(it, activity, accentNegativeAsDanger = true) }
                        }
                        .setNegativeButton("关闭", null)
                        .show().also { com.example.videostego.ui.fm.FmDialogFactory.applyTheme(it, activity) }
                }
            }
        }
    }

    private fun restoreToDownload(activity: Activity, vaultFile: File) {
        val dl = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
        if (!dl.exists()) dl.mkdirs()
        val dest = uniqueFile(dl, vaultFile.name)
        val temp = File(dl, ".vault-restore-${UUID.randomUUID()}")
        thread(name = "fm-vault-out") {
            val result = runCatching {
                if (PrivacyVaultCrypto.isEncrypted(vaultFile)) {
                    PrivacyVaultCrypto.decrypt(vaultFile, temp)
                } else {
                    copyFile(vaultFile, temp)
                }
                PrivacyVaultCrypto.replaceAtomically(temp, dest)
                check(vaultFile.delete()) { "Restored, but vault copy could not be removed" }
                true
            }
            if (result.isFailure) temp.delete()
            activity.runOnUiThread {
                Toast.makeText(
                    activity,
                    if (result.isSuccess) "已解密还原至 Download/${dest.name}" else "还原失败，保险箱原文件已保留",
                    Toast.LENGTH_LONG
                ).show()
            }
        }
    }

    private fun uniqueFile(dir: File, name: String): File {
        var candidate = File(dir, name)
        if (!candidate.exists()) return candidate
        val dot = name.lastIndexOf('.')
        val base = if (dot > 0) name.substring(0, dot) else name
        val ext = if (dot > 0) name.substring(dot) else ""
        var i = 1
        while (candidate.exists()) {
            candidate = File(dir, "${base}_$i$ext")
            i++
        }
        return candidate
    }

    private fun copyFile(src: File, dst: File) {
        val buf = ByteArray(256 * 1024)
        FileInputStream(src).use { input ->
            FileOutputStream(dst).use { out ->
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    if (n > 0) out.write(buf, 0, n)
                }
                out.flush()
                out.fd.sync()
            }
        }
    }
}

/** Encrypts privacy-vault files at rest with an Android Keystore AES-256-GCM key. */
internal object PrivacyVaultCrypto {
    private const val KEYSTORE = "AndroidKeyStore"
    private const val KEY_ALIAS = "videostego_privacy_vault_aes_gcm_v1"
    private const val TRANSFORMATION = "AES/GCM/NoPadding"
    private const val TAG_BITS = 128
    private const val IV_BYTES = 12
    private const val BUFFER_BYTES = 256 * 1024
    private val MAGIC = "VLTENC01".toByteArray(Charsets.US_ASCII)

    fun isEncrypted(file: File): Boolean {
        if (!file.isFile || file.length() < (MAGIC.size + IV_BYTES + 16)) return false
        return runCatching {
            FileInputStream(file).use { input ->
                val header = ByteArray(MAGIC.size)
                readFully(input, header)
                MessageDigest.isEqual(header, MAGIC)
            }
        }.getOrDefault(false)
    }

    fun encrypt(source: File, destination: File) =
        encrypt(source, destination, getOrCreateKey())

    internal fun encrypt(source: File, destination: File, key: java.security.Key) {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, key)
        val iv = cipher.iv ?: error("Encryption IV unavailable")
        require(iv.size == IV_BYTES) { "Unexpected encryption IV size" }
        destination.parentFile?.let { check(it.exists() || it.mkdirs()) }
        try {
            FileInputStream(source).use { input ->
                FileOutputStream(destination).use { output ->
                    output.write(MAGIC)
                    output.write(iv)
                    val buffer = ByteArray(BUFFER_BYTES)
                    while (true) {
                        val count = input.read(buffer)
                        if (count < 0) break
                        if (count > 0) cipher.update(buffer, 0, count)?.let(output::write)
                    }
                    output.write(cipher.doFinal())
                    output.flush()
                    output.fd.sync()
                }
            }
        } catch (error: Exception) {
            destination.delete()
            throw error
        }
    }

    fun decrypt(source: File, destination: File) =
        decrypt(source, destination, getOrCreateKey())

    internal fun decrypt(source: File, destination: File, key: java.security.Key) {
        require(isEncrypted(source)) { "Not an encrypted privacy-vault file" }
        destination.parentFile?.let { check(it.exists() || it.mkdirs()) }
        try {
            FileInputStream(source).use { input ->
                val header = ByteArray(MAGIC.size)
                readFully(input, header)
                check(MessageDigest.isEqual(header, MAGIC)) { "Invalid privacy-vault header" }
                val iv = ByteArray(IV_BYTES)
                readFully(input, iv)
                val cipher = Cipher.getInstance(TRANSFORMATION)
                cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(TAG_BITS, iv))
                FileOutputStream(destination).use { output ->
                    val buffer = ByteArray(BUFFER_BYTES)
                    while (true) {
                        val count = input.read(buffer)
                        if (count < 0) break
                        if (count > 0) cipher.update(buffer, 0, count)?.let(output::write)
                    }
                    output.write(cipher.doFinal())
                    output.flush()
                    output.fd.sync()
                }
            }
        } catch (error: Exception) {
            destination.delete()
            throw error
        }
    }

    fun encryptLegacyInPlace(file: File) {
        if (isEncrypted(file)) return
        val parent = file.parentFile ?: error("Vault file has no parent")
        val encryptedTemp = File(parent, ".vault-tmp-${UUID.randomUUID()}")
        try {
            encrypt(file, encryptedTemp)
            val verificationTemp = File(parent, ".vault-tmp-${UUID.randomUUID()}")
            try {
                decrypt(encryptedTemp, verificationTemp)
                check(verificationTemp.length() == file.length()) { "Legacy vault migration size mismatch" }
                check(
                    MessageDigest.isEqual(sha256(file), sha256(verificationTemp))
                ) { "Legacy vault migration content mismatch" }
            } finally {
                verificationTemp.delete()
            }
            replaceAtomically(encryptedTemp, file)
        } finally {
            encryptedTemp.delete()
        }
    }

    fun replaceAtomically(source: File, destination: File) {
        try {
            java.nio.file.Files.move(
                source.toPath(), destination.toPath(),
                StandardCopyOption.ATOMIC_MOVE,
                StandardCopyOption.REPLACE_EXISTING
            )
        } catch (_: AtomicMoveNotSupportedException) {
            java.nio.file.Files.move(source.toPath(), destination.toPath(), StandardCopyOption.REPLACE_EXISTING)
        }
    }

    private fun sha256(file: File): ByteArray {
        val digest = MessageDigest.getInstance("SHA-256")
        FileInputStream(file).use { input ->
            val buffer = ByteArray(BUFFER_BYTES)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                if (count > 0) digest.update(buffer, 0, count)
            }
        }
        return digest.digest()
    }

    private fun getOrCreateKey(): java.security.Key {
        val store = KeyStore.getInstance(KEYSTORE).apply { load(null) }
        store.getKey(KEY_ALIAS, null)?.let { return it }
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE)
        generator.init(
            KeyGenParameterSpec.Builder(
                KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
            )
                .setKeySize(256)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setRandomizedEncryptionRequired(true)
                .build()
        )
        return generator.generateKey()
    }

    private fun readFully(input: FileInputStream, target: ByteArray) {
        var offset = 0
        while (offset < target.size) {
            val count = input.read(target, offset, target.size - offset)
            if (count < 0) throw java.io.EOFException("Truncated privacy-vault file")
            offset += count
        }
    }
}