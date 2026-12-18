package com.blitz.downloader.data

import android.content.Context
import com.blitz.downloader.data.db.TagThresholdDao
import com.blitz.downloader.util.DownloadedMediaFileManager
import java.io.File
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** 仅检查本机登记的云端副本。清理和模型读取共用锁，避免删除正在读取的主样例。 */
internal object ThresholdVideoCleanup {
    val serial = Mutex()
    private val revision = MutableStateFlow(0L)
    fun refresh() { revision.update { it + 1 } }

    private val frameChanges = MutableStateFlow(0L)
    fun framesChanged() { frameChanges.update { it + 1 } }

    suspend fun watch(c: Context, dao: TagThresholdDao) = coroutineScope {
        launch(Dispatchers.IO) {
            // 主图、推荐或样例发生变化时仅回收已同步的旧图片。上传始终需要另行确认。
            dao.observeMainSources().distinctUntilChanged().combine(frameChanges) { rows, _ -> rows }
                .retryWhen { _, _ -> delay(60_000); true }
                .collectLatest { rows ->
                    delay(1200)
                    try {
                        val key = VideoSettings.key(c)
                        if (key.isBlank()) return@collectLatest
                        val assets = OpenAiAssets.get(c)
                        if (!assets.vault.hasReferences(key)) return@collectLatest
                        if (rows.any { !DownloadedMediaFileManager.resolveFile(it.filePath).canRead() }) return@collectLatest
                        assets.panel(cleanup = true)
                    } catch (e: CancellationException) { throw e }
                    catch (_: Exception) { /* 保留待清理状态，下次打开资料管理重试。 */ }
                }
        }
        watch(dao,{ VideoSettings.key(c) },{ OpenAiAssets.get(c).vault })
    }

    internal suspend fun watch(dao: TagThresholdDao, credential: () -> String, files: () -> OpenAiFileVault) {
        val hashes = mutableMapOf<String,String>()
        dao.observeMainSources().distinctUntilChanged().combine(revision) { _, epoch -> epoch }
            .retryWhen { _, _ -> delay(60_000); true }
            .collectLatest {
                var backoff = 60_000L
                while (currentCoroutineContext().isActive) {
                    val retry = try {
                        serial.withLock {
                            val key = credential()
                            if (key.isBlank()) return@withLock false
                            val vault = files()
                            if (!vault.hasVideos(key)) return@withLock false
                            reconcile(dao,vault,key,hashes) { key == credential() }
                        }
                    } catch (e: CancellationException) { throw e }
                    catch (_: Exception) { true }
                    if (!retry) break
                    delay(backoff)
                    backoff = (backoff * 2).coerceAtMost(3_600_000L)
                }
            }
    }

    suspend fun reconcile(dao: TagThresholdDao, vault: OpenAiFileVault, key: String,
        hashes: MutableMap<String,String> = mutableMapOf(), authorized: () -> Boolean = { true }): Boolean {
        val rows = dao.mainSources()
        val versions = mutableSetOf<String>()
        val live = rows.associate { source ->
            currentCoroutineContext().ensureActive()
            val digest = try {
                val file = DownloadedMediaFileManager.resolveFile(source.filePath)
                if (file.isFile && file.canRead() && file.length() > 0) {
                    val stamp = stamp(file)
                    versions += stamp
                    val hash = hashes[stamp] ?: OpenAiMedia.mp4(file,FileUse.THRESHOLD).hash
                    hash.takeIf { stamp == stamp(file) }?.also { hashes[stamp] = it }
                } else null
            } catch (_: java.io.IOException) { null }
              catch (_: SecurityException) { null }
            source.awemeId to digest
        }
        hashes.keys.retainAll(versions)
        // 计算摘要期间可能完成另一次保存，过时快照不发删除请求。
        if (rows != dao.mainSources() || !authorized()) return true
        return vault.reconcileVideos(key,live)
    }

    private fun stamp(file: File) = "${file.absolutePath}:${file.length()}:${file.lastModified()}"
}
