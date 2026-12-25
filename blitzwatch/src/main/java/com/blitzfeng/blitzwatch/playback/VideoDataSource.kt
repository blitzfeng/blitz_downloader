@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)

package com.blitzfeng.blitzwatch.playback

import android.net.Uri
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.DataSpec
import com.blitzfeng.blitzwatch.data.connection.VideoStream

internal class VideoDataSource(private val stream: VideoStream) : BaseDataSource(true) {
    private var current: Uri? = null

    override fun open(dataSpec: DataSpec): Long {
        transferInitializing(dataSpec)
        val size = stream.open(dataSpec.position, dataSpec.length)
        current = dataSpec.uri
        transferStarted(dataSpec)
        return size
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int) =
        stream.read(buffer, offset, length).also { if (it > 0) bytesTransferred(it) }

    override fun getUri() = current

    override fun close() {
        stream.close()
        if (current != null) {
            current = null
            transferEnded()
        }
    }
}
