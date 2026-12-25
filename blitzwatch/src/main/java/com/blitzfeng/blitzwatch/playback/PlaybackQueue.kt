package com.blitzfeng.blitzwatch.playback

import com.blitzfeng.blitzwatch.data.PlayCount
import com.blitzfeng.blitzwatch.data.WatchSettings
import com.blitzfeng.blitzwatch.data.library.*
import kotlin.random.Random

internal class Selection(
    val revision: HomeRevision,
    val session: Long,
    private val query: VideoQuery,
    val selected: String,
    val point: PlaybackPoint? = null,
    val jump: Boolean = false,
    val cold: Boolean = false,
) {
    val resume get() = point?.takeUnless { jump || it.intent == PlayIntent.ENDED }

    suspend fun resolve(library: MediaLibraryRepository, settings: WatchSettings): PlaybackQueue? {
        if (point != null) {
            if (point.localId != revision.localId) return null
            val round = library.viewing.restore(point, session) ?: return null
            val id = when {
                jump -> selected
                resume != null -> point.videoId
                else -> round.ids.first()
            }
            return PlaybackQueue.restore(round, id, resume?.pass ?: 1, settings.loop)
        }
        val ids = library.orderedIds(revision, query) ?: return null
        if (library.state.value.session != session) return null
        val source = buildList {
            if (query.keyword.isNotBlank()) add("搜索")
            if (query.author != null) add("作者")
            if (query.tags.isNotEmpty()) add("标签")
            if (query.liked) add("喜欢")
            if (query.collected) add("收藏")
            if (query.watched != Watched.ANY) add(if (query.watched == Watched.SEEN) "已看" else "未看")
        }.joinToString(" · ").ifEmpty { "全部短视频" }
        return PlaybackQueue.start(ids, selected, settings.shuffle, settings.loop, source)
    }
}

// 每次自然重播也更换实例。只有对应这一遍的结束事件有权推进队列。
internal class Turn(val index: Int, val id: String, val pass: Long)

internal class PlaybackQueue private constructor(
    initial: Round, index: Int, pass: Long, private var loop: Boolean, private val random: Random,
) {
    var round = initial
        private set
    private val ids get() = round.ids
    var turn = Turn(index, ids[index], pass)
        private set
    var ended = false
        private set
    var wantsPlay = true
        private set
    val size get() = ids.size
    val previous get() = turn.index > 0 || loop
    val next get() = turn.index < ids.lastIndex || loop

    fun modes(shuffle: Boolean, repeat: Boolean) {
        loop = repeat
        if (shuffle == round.shuffled) return
        val prefix = ids.take(turn.index + 1)
        val played = prefix.toHashSet()
        val remaining = round.original.filterNot { it in played }
        round = Round(round.source, round.original, prefix + if (shuffle) remaining.shuffled(random) else remaining, shuffle)
    }

    fun pause() { wantsPlay = false }

    fun play() {
        if (ended) {
            turn = Turn(0, ids.first(), 1)
            ended = false
        }
        wantsPlay = true
    }

    fun move(forward: Boolean): Boolean {
        var target = turn.index + if (forward) 1 else -1
        if (target !in ids.indices && loop) {
            if (forward) {
                val order = round.original.toMutableList()
                if (round.shuffled) order.shuffle(random)
                if (size > 1 && order.first() == turn.id) {
                    java.util.Collections.swap(order, 0, if (round.shuffled) random.nextInt(1, size) else 1)
                }
                round = Round(round.source, round.original, order, round.shuffled)
                target = 0
            } else target = ids.lastIndex
        }
        return select(target)
    }

    fun jump(id: String) = select(ids.indexOf(id))

    private fun select(target: Int): Boolean {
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
        fun start(
            ids: List<String>, selected: String, shuffle: Boolean = false, loop: Boolean = false,
            source: String = "全部短视频", random: Random = Random.Default,
        ): PlaybackQueue? {
            if (selected !in ids) return null
            val original = ids.toList()
            val order = if (shuffle) listOf(selected) + original.filterNot { it == selected }.shuffled(random) else original
            return restore(Round(source, original, order, shuffle), selected, 1, loop, random)
        }

        fun restore(round: Round, id: String, pass: Long, loop: Boolean, random: Random = Random.Default) =
            round.ids.indexOf(id).takeIf { it >= 0 && pass > 0 }?.let { PlaybackQueue(round, it, pass, loop, random) }
    }
}
