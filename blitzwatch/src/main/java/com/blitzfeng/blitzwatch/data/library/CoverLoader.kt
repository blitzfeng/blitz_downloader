@file:OptIn(coil.annotation.ExperimentalCoilApi::class)

package com.blitzfeng.blitzwatch.data.library

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.LruCache
import coil.disk.DiskCache
import com.blitzfeng.blitzwatch.data.connection.LibraryScope
import com.blitzfeng.blitzwatch.data.connection.matches
import com.blitzfeng.blitzwatch.data.connection.homeSource
import com.blitzfeng.blitzwatch.data.connection.checkHome
import com.blitzfeng.blitzwatch.data.connection.validate
import java.io.File
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext

internal object CoverStorage {
    private var disk: DiskCache? = null

    @Synchronized
    fun get(context: Context): DiskCache = disk ?: DiskCache.Builder()
        .directory(File(context.cacheDir, "watch-covers"))
        .maxSizeBytes(256L * 1024 * 1024)
        .build().also { disk = it }
}

internal class CoverLoader(
    private val owner: CoroutineScope,
    private val storage: () -> DiskCache,
    private val fetch: suspend (LibraryScope, Cover) -> ByteArray,
) {
    private val permits = Semaphore(3)
    private val memory = object : LruCache<String, Bitmap>(
        minOf(16 * 1024 * 1024, (Runtime.getRuntime().maxMemory() / 8).toInt()),
    ) {
        override fun sizeOf(key: String, value: Bitmap) = value.allocationByteCount
    }
    private class Flight(val work: Deferred<Bitmap?>, var readers: Int = 0)
    private val flights = mutableMapOf<String, Flight>()

    private val writes = Any()

    fun diskBytes() = storage().size

    fun clear(): Long = synchronized(flights) {
        flights.values.forEach { it.work.cancel() }
        flights.clear()
        synchronized(writes) {
            memory.evictAll()
            val disk = storage()
            val before = disk.size
            disk.clear()
            before - disk.size
        }
    }

    // Coil 对磁盘键做摘要。相同内容跨资料版本复用，不把取址结果放入键。
    suspend fun load(revision: HomeRevision, cover: Cover): Bitmap? = withContext(Dispatchers.IO) {
        try {
            val scope = revision.scope
            scope.homeSource?.let { cover.checkHome(it) } ?: cover.validate()
            val key = "${scope.site}|${scope.accountId}|${scope.libraryId}|cover|${cover.sha256}|${cover.size}" +
                if (scope.homeSource != null) "|${revision.version}" else ""
            val flight = synchronized(flights) {
                flights.getOrPut(key) {
                    Flight(owner.async(Dispatchers.IO) {
                        try {
                            permits.withPermit { read(key, scope, cover) }
                        } catch (e: CancellationException) {
                            throw e
                        } catch (_: Exception) {
                            null
                        }
                    })
                }.also { it.readers++ }
            }
            try {
                flight.work.await()
            } finally {
                synchronized(flights) {
                    if (--flight.readers == 0) {
                        if (flights[key] === flight) flights.remove(key)
                        flight.work.cancel()
                    }
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
    }

    private suspend fun read(key: String, scope: LibraryScope, cover: Cover): Bitmap? {
        memory.get(key)?.let { return it }
        val cached = try {
            val disk = storage()
            disk.openSnapshot(key)?.use { snapshot ->
                val file = snapshot.data.toFile()
                if (file.length() == cover.size) file.readBytes().takeIf { cover.matches(it) } else null
            }
        } catch (_: IOException) {
            null
        }
        currentCoroutineContext().ensureActive()
        val bytes = cached ?: fetch(scope, cover)
        currentCoroutineContext().ensureActive()
        val bitmap = decode(bytes) ?: return null
        val coroutine = currentCoroutineContext()
        synchronized(writes) {
            coroutine.ensureActive()
            save(key, bytes, cached == null)
            memory.put(key, bitmap)
        }
        return bitmap
    }

    private fun save(key: String, bytes: ByteArray, fresh: Boolean) {
        if (fresh) {
            try {
                storage().openEditor(key)?.let { editor ->
                    try {
                        editor.data.toFile().writeBytes(bytes)
                        editor.commit()
                    } catch (e: Exception) {
                        runCatching { editor.abort() }
                        throw e
                    }
                }
            } catch (_: IOException) {
                // 磁盘空间不足时仍可展示已经验证的图片。
            }
        }
    }

    // 先探测尺寸，再按长边和像素预算采样。单张 ARGB_8888 不超过 1.5 MiB。
    private fun decode(bytes: ByteArray): Bitmap? {
        val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
        val w = options.outWidth
        val h = options.outHeight
        if (w !in 1..16384 || h !in 1..16384 || w.toLong() * h > 64_000_000L) return null
        var sample = 1
        while (maxOf(w, h) > 1024 * sample ||
            ((w + sample - 1) / sample) * ((h + sample - 1) / sample) > 384 * 1024
        ) sample *= 2
        options.inJustDecodeBounds = false
        options.inSampleSize = sample
        options.inPreferredConfig = Bitmap.Config.ARGB_8888
        return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
            ?.takeIf { it.allocationByteCount <= 1536 * 1024 }
    }
}
