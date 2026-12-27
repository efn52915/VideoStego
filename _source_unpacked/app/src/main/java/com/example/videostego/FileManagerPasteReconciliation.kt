package com.example.videostego

import java.io.File
import org.json.JSONObject

internal fun FileManagerActivity.reconcilePendingPasteBatchContent(
        manifest: org.json.JSONObject,
        expected: Map<String, String>,
        infos: List<androidx.work.WorkInfo>
    ) {
        val wasMoving = manifest.optBoolean("moving", manifest.optBoolean("originalClipboardCut", false))
        val successfulIds = infos.filter {
            it.state == androidx.work.WorkInfo.State.SUCCEEDED && !isPersistentTaskFailure(it)
        }.mapTo(HashSet()) { it.id.toString() }
        // Reconcile cache state from the task manifest, not from whichever directory the
        // user happens to be browsing when WorkManager eventually reaches a terminal state.
        // Version-1 manifests did not store a destination/target, so retain a safe current-path
        // fallback for batches created by an older app build.
        val destinationPath = manifest.optString("destination").takeIf { it.isNotBlank() }
            ?: current.absolutePath
        val successfulTargets = LinkedHashMap<String, Boolean>()
        val successfulSources = LinkedHashMap<String, Boolean>()
        manifest.optJSONArray("tasks")?.let { tasks ->
            for (index in 0 until tasks.length()) {
                val task = tasks.optJSONObject(index) ?: continue
                if (task.optString("id") !in successfulIds) continue
                val isDirectory = task.optBoolean("directory", false)
                task.optString("target").takeIf { it.isNotBlank() }?.let {
                    successfulTargets[it] = isDirectory
                }
                task.optString("source").takeIf { it.isNotBlank() }?.let {
                    successfulSources[it] = isDirectory
                }
            }
        }
        val changedDirectories = LinkedHashMap<String, File>()
        val refreshExactPathSet = LinkedHashSet<String>()
        val refreshSubtreePathSet = LinkedHashSet<String>()
        if (successfulIds.isNotEmpty()) {
            // New manifests record exact resolved targets (including conflict-renamed
            // destinations) and source type. Invalidate each parent only once for batches
            // of files; directory targets additionally invalidate their own child snapshot.
            if (successfulTargets.isEmpty()) successfulTargets[destinationPath] = true
            successfulTargets.forEach { (targetPath, isDirectory) ->
                val target = File(targetPath)
                target.parentFile?.let { parent ->
                    changedDirectories[parent.absolutePath] = parent
                    refreshExactPathSet.add(parent.absolutePath)
                }
                if (isDirectory) {
                    changedDirectories[target.absolutePath] = target
                    refreshSubtreePathSet.add(target.absolutePath)
                }
            }
            if (wasMoving) {
                if (successfulSources.isEmpty()) {
                    expected.filterKeys { it in successfulIds }.values.forEach { sourcePath ->
                        val source = File(sourcePath)
                        source.parentFile?.let { parent ->
                            changedDirectories[parent.absolutePath] = parent
                            refreshExactPathSet.add(parent.absolutePath)
                        }
                        changedDirectories[source.absolutePath] = source
                        // Legacy manifests do not carry source type. A subtree refresh is
                        // harmless for files and protects a moved directory's current path.
                        refreshSubtreePathSet.add(source.absolutePath)
                    }
                } else {
                    successfulSources.forEach { (sourcePath, isDirectory) ->
                        val source = File(sourcePath)
                        source.parentFile?.let { parent ->
                            changedDirectories[parent.absolutePath] = parent
                            refreshExactPathSet.add(parent.absolutePath)
                        }
                        if (isDirectory) {
                            changedDirectories[source.absolutePath] = source
                            refreshSubtreePathSet.add(source.absolutePath)
                        }
                    }
                }
            }
        }
        changedDirectories.values.forEach(::invalidateFolderSizeCache)

        val currentRaw = prefs.getString("clipboard_paths", "").orEmpty()
        val originalRaw = manifest.optString("originalClipboardRaw")
        if (currentRaw == originalRaw) {
            val remaining = LinkedHashSet<String>()
            val rejected = manifest.optJSONArray("rejected")
            if (rejected != null) for (i in 0 until rejected.length()) {
                rejected.optString(i).takeIf { it.isNotBlank() }?.let(remaining::add)
            }
            expected.forEach { (id, source) -> if (id !in successfulIds && source.isNotBlank()) remaining.add(source) }
            clipboard = remaining.map(::File).filter { it.exists() && it.canRead() }
            cutMode = wasMoving
            if (clipboard.isEmpty()) clearClipboard() else { persistClipboard(); updateClipboardBar() }
            val failedCount = expected.size - successfulIds.size
            toast(if (failedCount == 0) "${if (wasMoving) "移动" else "复制"}完成：${successfulIds.size} 项" else "粘贴任务结束：成功 ${successfulIds.size} 项，失败/取消 $failedCount 项；失败项已保留在剪贴板")
        }
        // If the user replaced the clipboard while this batch was running, never
        // overwrite that newer selection with results from the older batch.
        prefs.edit().remove(pendingPasteBatchPreferenceKey).commit()

        val currentPath = current.absolutePath
        val currentWasAffected = currentPath in refreshExactPathSet || refreshSubtreePathSet.any { changedPath ->
            currentPath == changedPath || currentPath.startsWith(changedPath.trimEnd(File.separatorChar) + File.separator)
        }
        if (currentWasAffected) loadDirectory()
    }

