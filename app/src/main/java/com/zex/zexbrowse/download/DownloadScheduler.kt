/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

package com.zex.zexbrowse.download

import android.content.Context
import android.net.Uri
import androidx.documentfile.provider.DocumentFile
import androidx.room.withTransaction
import androidx.work.Data
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import com.zex.zexbrowse.R
import com.zex.zexbrowse.util.clearStorageDirectory
import com.zex.zexbrowse.data.BrowserDatabase
import com.zex.zexbrowse.data.DownloadEntity
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.util.UUID

class DownloadScheduler(private val context: Context) {
    private val retryMutex = Mutex()
    private val database = BrowserDatabase.create(context)
    private val workManager = WorkManager.getInstance(context)

    /**
     * 入队一次下载。
     *
     * 整个流程必须跑在 IO 线程：其中包含目标文件创建、
     * Room 写入与 WorkManager 入队，放在调用方（如界面层的 Main 协程）执行
     * 会卡住主线程，表现为“点下载后界面顿一下”。
     */
    suspend fun enqueue(
        url: String,
        fileName: String,
        expectedHash: String,
        useExternalDirectory: Boolean,
        externalTreeUri: String,
        replacing: DownloadEntity? = null
    ): String = withContext(Dispatchers.IO) {
        InternalDownloadFiles.mutex.withLock {
            enqueueLocked(url, fileName, expectedHash, useExternalDirectory, externalTreeUri, replacing)
        }
    }

    private suspend fun enqueueLocked(
        url: String,
        fileName: String,
        expectedHash: String,
        useExternalDirectory: Boolean,
        externalTreeUri: String,
        replacing: DownloadEntity?
    ): String {
        // The caller supplies the name approved by the user. Do not resolve it again here.
        val finalName = fileName
        val id = UUID.randomUUID().toString()
        val (target, targetName) = createTargetUri(finalName, id, useExternalDirectory, externalTreeUri)
        val entity = DownloadEntity(
            id = id,
            fileName = targetName,
            sourceUrl = url,
            targetUri = target.toString(),
            expectedSha256 = expectedHash.trim(),
            ownsTarget = true
        )
        try {
            if (replacing != null) {
                // 删旧与插新必须在同一个事务里：分两次写的话，列表会先出现
                // 「旧记录 + 新记录」两条同名下载，再掉回一条，用户看到的就是闪一下的重复记录。
                database.withTransaction {
                    database.downloadDao().delete(replacing.id)
                    database.downloadDao().save(entity)
                }
            } else {
                database.downloadDao().save(entity)
            }
            val input = Data.Builder()
                .putString(BrowserDownloadWorker.KEY_ID, id)
                .putString(BrowserDownloadWorker.KEY_URL, url)
                .putString(BrowserDownloadWorker.KEY_URI, target.toString())
                .putString(BrowserDownloadWorker.KEY_FILE_NAME, targetName)
                .putString(BrowserDownloadWorker.KEY_EXPECTED_HASH, expectedHash.trim())
                .build()
            workManager.enqueue(OneTimeWorkRequestBuilder<BrowserDownloadWorker>().setInputData(input).addTag(id).build()).result.get()
        } catch (failure: Exception) {
            // Registration must succeed before a retry may discard the original download.
            withContext(NonCancellable) {
                try {
                    database.downloadDao().delete(id)
                    // 入队失败要把旧记录补回去，否则用户连重试入口都没了
                    if (replacing != null) database.downloadDao().save(replacing)
                } catch (cleanupFailure: Exception) {
                    failure.addSuppressed(cleanupFailure)
                } finally {
                    deleteTarget(target)
                }
            }
            throw failure
        }
        return id
    }

    /**
     * 暂停：先把状态置为 paused（Worker 据此与「取消」区分），
     * 再取消任务。Worker 收到停止信号后会保留已下载字节数与文件，供后续续传。
     */
    suspend fun pause(id: String) {
        database.downloadDao().pause(id)
        workManager.cancelAllWorkByTag(id)
    }

    /**
     * 继续：带已有字节数与 ETag 重新入队，Worker 以 Range 请求从断点接着下。
     * 无法读取记录时（已被删除）直接返回 false，由界面提示用户重新下载。
     */
    suspend fun resume(id: String): Boolean = withContext(Dispatchers.IO) {
        InternalDownloadFiles.mutex.withLock { resumeLocked(id) }
    }

    private suspend fun resumeLocked(id: String): Boolean {
        val record = database.downloadDao().find(id) ?: return false
        if (!record.ownsTarget) return false
        val target = Uri.parse(record.targetUri)
        if (target.scheme == "file" && runCatching { internalTarget(target) }.isFailure) return false
        // 续传起点以「目标文件当前实际长度」为准，而不是数据库里的下载字节数：
        // 记录是 500ms 节流写回的，进程被杀时必然落后于磁盘，直接用记录值会漏掉那部分数据。
        // SAF（外部目录）同样能读到已有长度，只是写入方式不同（见 Worker 中的 "wa" 模式）。
        val onDisk = runCatching { existingSize(target) }.getOrDefault(0L)
        // 只信磁盘：记录里的字节数是 500ms 节流写回的，进程被杀时必然落后于文件长度，
        // 而 Worker 用追加模式写文件，追加位置等于文件长度。
        // 若这里取两者的最小值，Worker 就会从过期的偏移继续请求，却把数据追加到文件末尾，
        // 同一个区间写两遍，最终得到一个哈希不匹配、打不开的文件。
        val offset = if (onDisk > 0L) onDisk else 0L
        database.downloadDao().resume(id, offset, record.totalBytes, record.etag)
        val input = Data.Builder()
            .putString(BrowserDownloadWorker.KEY_ID, id)
            .putString(BrowserDownloadWorker.KEY_URL, record.sourceUrl)
            .putString(BrowserDownloadWorker.KEY_URI, record.targetUri)
            .putString(BrowserDownloadWorker.KEY_FILE_NAME, record.fileName)
            .putString(BrowserDownloadWorker.KEY_EXPECTED_HASH, record.expectedSha256)
            .build()
        workManager.enqueue(OneTimeWorkRequestBuilder<BrowserDownloadWorker>().setInputData(input).addTag(id).build())
        return true
    }

    /**
     * 取消：先标记取消，再取消任务并删除已写入的数据。
     * Worker 收到停止信号时若看到状态不是 paused，会按取消处理。
     */
    suspend fun cancel(id: String) {
        val target = runCatching { database.downloadDao().find(id)?.takeIf { it.ownsTarget }?.targetUri?.let(Uri::parse) }.getOrNull()
        database.downloadDao().finishWithMessage(id, "cancelled", context.getString(R.string.dl_err_cancelled))
        workManager.cancelAllWorkByTag(id)
        if (target != null) withContext(Dispatchers.IO) { deleteTarget(target) }
    }

    /**
     * 删除一条下载记录。
     *
     * 必须先取消后台任务：WorkManager 里的任务和界面上的记录是两条独立的线，
     * 只删数据库行的话 Worker 会继续下载——通知栏/流体云里还能看到它在跑，
     * 而且记录没了，暂停按钮也失去了作用对象。
     */
    suspend fun delete(id: String, uri: String, deleteFile: Boolean) {
        workManager.cancelAllWorkByTag(id)
        if (deleteFile) withContext(Dispatchers.IO) { deleteTarget(Uri.parse(uri)) }
        database.downloadDao().delete(id)
    }

    /**
     * 重试一条已取消或已失败的下载。
     *
     * 走「重新下一遍」而不是续传：取消时文件已被删、失败时内容不完整，
     * 拼起来比从头下风险还高。
     * 顺序上是「先入队新任务，成功后才删旧记录与旧文件」：
     * 反过来的话入队一报错，用户就同时失去记录和文件，连再点一次都不行。
     */
    suspend fun retry(id: String, useExternalDirectory: Boolean, externalTreeUri: String): Boolean = withContext(Dispatchers.IO) {
        retryMutex.withLock {
            // A queued duplicate retry is already satisfied once the original is gone.
            val record = database.downloadDao().find(id) ?: return@withLock true
            workManager.cancelAllWorkByTag(id)
            val created = runCatching {
                enqueue(
                    record.sourceUrl,
                    originalFileName(record.fileName, id),
                    record.expectedSha256,
                    useExternalDirectory,
                    externalTreeUri,
                    replacing = record
                )
            }.getOrNull() ?: return@withLock false
            // 旧记录已在入队时随新记录一起原子替换掉，这里只剩旧文件要清
            if (record.ownsTarget) deleteTarget(Uri.parse(record.targetUri))
            created.isNotBlank()
        }
    }

    internal suspend fun clearInactiveFiles() = withContext(Dispatchers.IO) {
        InternalDownloadFiles.mutex.withLock {
            val directory = File(context.filesDir, "downloads")
            val protectedTargets = try {
                database.downloadDao().pendingTargets().mapNotNull { value ->
                    val uri = Uri.parse(value)
                    if (uri.scheme == "file") internalTarget(uri) else null
                }.toSet() + InternalDownloadFiles.activeTargets()
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                android.util.Log.w("StorageCleanup", "Could not identify active downloads", error)
                // If we cannot determine what is active, leave all files alone.
                null
            }
            // Workers use canonical paths, but filesDir may be reached through an Android path alias.
            val keepNames = protectedTargets.orEmpty().mapTo(mutableSetOf()) { it.name }
            clearStorageDirectory(directory, keepNames, delete = protectedTargets != null) { error ->
                android.util.Log.w("StorageCleanup", "Could not clean or measure downloads", error)
            }
        }
    }

    /** 目标文件当前已写入的字节数；不存在或读不到时返回 0 */
    private fun existingSize(target: Uri): Long = if (target.scheme == "file") {
        internalTarget(target).length()
    } else {
        runCatching {
            context.contentResolver.openFileDescriptor(target, "r")?.use { it.statSize } ?: 0L
        }.getOrDefault(0L)
    }

    private fun deleteTarget(target: Uri) = runCatching { DownloadTarget.delete(context, target) }

    private fun internalTarget(target: Uri): File =
        DownloadTarget.checkedFile(File(context.filesDir, "downloads"), File(target.path.orEmpty()))

    private fun createTargetUri(fileName: String, id: String, useExternalDirectory: Boolean, externalTreeUri: String): Pair<Uri, String> {
        require(DownloadTarget.isValidName(fileName)) { "Invalid download filename" }
        val targetName = downloadTargetName(fileName, id)
        if (useExternalDirectory) {
            val treeUri = Uri.parse(externalTreeUri)
            val directory = DocumentFile.fromTreeUri(context, treeUri) ?: error(context.getString(R.string.dl_err_dir_unavailable))
            val target = directory.createFile(mimeType(targetName), targetName) ?: error(context.getString(R.string.dl_err_cannot_create_ext))
            return target.uri to (target.name ?: targetName)
        }
        val directory = File(context.filesDir, "downloads")
        check(directory.exists() || directory.mkdirs()) { context.getString(R.string.dl_err_cannot_create_int) }
        val target = createInternalTarget(directory, targetName)
        return Uri.fromFile(target) to targetName
    }

    private fun mimeType(fileName: String): String = when {
        fileName.endsWith(".apk", true) -> "application/vnd.android.package-archive"
        fileName.endsWith(".pdf", true) -> "application/pdf"
        fileName.endsWith(".zip", true) -> "application/zip"
        else -> "application/octet-stream"
    }
}

internal fun createInternalTarget(directory: File, targetName: String): File {
    DownloadTarget.create(directory, targetName)
    val target = File(directory, targetName)
    check(target.createNewFile()) { "Download destination already exists" }
    return target
}

// A per-task suffix prevents a cancelled worker from deleting a later download
// that happens to have the same suggested name.
internal fun downloadTargetName(fileName: String, id: String): String {
    val base = fileName.substringAfterLast('/').substringAfterLast('\\')
        .takeUnless { it.isBlank() || it == "." || it == ".." } ?: "download"
    val dot = base.lastIndexOf('.')
    return if (dot > 0) "${base.substring(0, dot)}-$id${base.substring(dot)}" else "$base-$id"
}

/**
 * [downloadTargetName] 的逆运算：从落盘名还原用户看到的文件名，
 * `name-<id>.apk` → `name.apk`。
 * 重试时用它重新入队，否则文件名会一层层叠上任务后缀。
 */
internal fun originalFileName(targetName: String, id: String): String {
    val dot = targetName.lastIndexOf('.')
    val stem = if (dot > 0) targetName.substring(0, dot) else targetName
    val ext = if (dot > 0) targetName.substring(dot) else ""
    val cleaned = stem.removeSuffix("-$id")
    return if (cleaned.isBlank()) "download$ext" else cleaned + ext
}
