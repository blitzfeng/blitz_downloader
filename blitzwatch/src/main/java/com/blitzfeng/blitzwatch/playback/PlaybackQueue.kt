package com.blitzfeng.blitzwatch.playback

import com.blitzfeng.blitzwatch.data.PlayCount
import com.blitzfeng.blitzwatch.data.library.HomeRevision
import com.blitzfeng.blitzwatch.data.library.MediaLibraryRepository
import com.blitzfeng.blitzwatch.data.library.VideoQuery

internal class Selection(
    val revision: HomeRevision,
    val session: Long,
    private val query: VideoQuery,
    val selected: String,
) {
    suspend fun resolve(library: MediaLibraryRepository): PlaybackQueue? {
        val ids = library.orderedIds(revision, query) ?: return null
        if (library.state.value.session != session) return null
        return PlaybackQueue.start(ids, selected)
    }
}

// 每次自然重播也更换实例。只有对应这一遍的结束事件有权推进队列。
internal class Turn(val index: Int, val id: String, val pass: Long)

internal class PlaybackQueue private constructor(private val ids: List<String>, index: Int) {
    var turn = Turn(index, ids[index], 1)
        private set
    var ended = false
        private set
    var wantsPlay = true
        private set
    val size get() = ids.size
    val previous get() = turn.index > 0
    val next get() = turn.index < ids.lastIndex

    fun pause() { wantsPlay = false }

    fun play() {
        if (ended) {
            turn = Turn(turn.index, turn.id, 1)
            ended = false
        }
        wantsPlay = true
    }

    fun move(forward: Boolean): Boolean {
        val target = turn.index + if (forward) 1 else -1
        if (target !in ids.indices) return false
        turn = Turn(target, ids[target], 1)
        if (ended) {
            ended = false
            wantsPlay = true
        }
        return true
    }

    fun complete(source: Turn, count: PlayCount): Boolean {
        if (source !== turn || ended || !wantsPlay) return false
        if (count.times == null || turn.pass < count.times) {
            turn = Turn(turn.index, turn.id, turn.pass + 1)
        } else if (!move(true)) {
            ended = true
            pause()
        }
        return true
    }

    companion object {
        fun start(ids: List<String>, selected: String): PlaybackQueue? {
            val index = ids.indexOf(selected)
            return if (index < 0) null else PlaybackQueue(ids.toList(), index)
        }
    }
}
