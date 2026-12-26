package com.example.videostego

import android.content.ClipData
import android.content.Intent
import android.net.Uri

/** Shared SAF picker contract used by the file manager and the stego workspace. */
internal object UnifiedPickerIntents {
    fun openDocuments(allowMultiple: Boolean, mimeType: String = "*/*"): Intent =
        Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = mimeType
            putExtra(Intent.EXTRA_ALLOW_MULTIPLE, allowMultiple)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION)
        }

    fun openDirectory(): Intent = Intent(Intent.ACTION_OPEN_DOCUMENT_TREE).apply {
        addFlags(
            Intent.FLAG_GRANT_READ_URI_PERMISSION or
                Intent.FLAG_GRANT_WRITE_URI_PERMISSION or
                Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION
        )
    }

    data class Selection(val uris: List<Uri>, val grantedFlags: Int)

    fun selection(data: Intent?): Selection {
        if (data == null) return Selection(emptyList(), 0)
        val uris = LinkedHashSet<Uri>()
        data.data?.let(uris::add)
        data.clipData?.let { clip: ClipData ->
            for (index in 0 until clip.itemCount) clip.getItemAt(index).uri?.let(uris::add)
        }
        return Selection(uris.toList(), data.flags)
    }
}
