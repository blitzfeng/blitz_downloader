package com.blitzfeng.blitzwatch.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import com.blitzfeng.blitzwatch.data.library.*
import com.blitzfeng.core.designsystem.BlitzSpacing
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged

// 放在两种布局外。只记录已加载的首项，避免重建、空库或跳页占位覆盖锚点。
internal class HomePosition(
    var library: String = "",
    var video: String = "",
    var index: Int = 0,
    var offset: Int = 0,
    var rowHeight: Int = 0,
) {
    companion object {
        fun saver(libraryId: String?, session: Long, query: VideoQuery) = listSaver<HomePosition, Any>(
            save = { listOf(it.library, it.video, it.index, it.offset, it.rowHeight, session, query.order.name) },
            restore = {
                if (it[0] != libraryId || it[5] != session || it[6] != query.order.name) null
                else HomePosition(it[0] as String, it[1] as String, it[2] as Int, it[3] as Int, it[4] as Int)
            },
        )
    }
}

@Composable
internal fun VideoGrid(
    car: Boolean, revision: HomeRevision, repository: MediaLibraryRepository,
    covers: CoverLoader, position: HomePosition, query: VideoQuery, highlighted: String?,
    onPlay: ((String) -> Unit)?, onCount: (Int) -> Unit,
) {
    BoxWithConstraints(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        val columns = (maxWidth / (144.dp * LocalDensity.current.fontScale.coerceAtLeast(1f)))
            .toInt().coerceIn(1, if (car) 3 else 2)
        val ratio = cardRatio(car, maxWidth > maxHeight * 1.5f)
        val rowHeight = with(LocalDensity.current) {
            ((maxWidth - BlitzSpacing.cardGap * (columns - 1)) / columns / ratio).roundToPx()
        }
        key(revision, query, columns, rowHeight) {
            var window by remember { mutableStateOf<HomeWindow?>(null) }
            var failed by remember { mutableStateOf(false) }
            var attempt by remember { mutableIntStateOf(0) }
            val saved = remember { position.takeIf { it.library == revision.localId } }
            LaunchedEffect(attempt) {
                failed = false
                try {
                    window = repository.window(revision, saved?.index ?: 0, saved?.video, query)
                    window?.let { onCount(it.total) }
                    failed = window == null
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    failed = true
                }
            }
            val current = window
            when {
                failed -> androidx.compose.material3.TextButton(onClick = { attempt++ }) { Text("重新读取本机视频") }
                current == null -> CircularProgressIndicator()
                current.total == 0 -> Unit
                else -> {
                    val grid = remember {
                        LazyGridState(current.position, saved?.takeIf { it.rowHeight == rowHeight }?.offset ?: 0)
                    }
                    LaunchedEffect(grid) {
                        snapshotFlow { grid.firstVisibleItemIndex / HOME_PAGE_SIZE }
                            .distinctUntilChanged().collectLatest { page ->
                                if (window?.position?.div(HOME_PAGE_SIZE) == page) return@collectLatest
                                try {
                                    val next = repository.window(revision, page * HOME_PAGE_SIZE, null, query)
                                    if (next != null) window = next else failed = true
                                } catch (e: CancellationException) {
                                    throw e
                                } catch (_: Exception) {
                                    failed = true
                                }
                            }
                    }
                    LaunchedEffect(grid) {
                        snapshotFlow {
                            val i = grid.firstVisibleItemIndex
                            Triple(i, grid.firstVisibleItemScrollOffset, window?.get(i)?.videoId)
                        }.collect { (i, offset, id) ->
                            if (id != null) {
                                position.library = revision.localId
                                position.video = id
                                position.index = i
                                position.offset = offset
                                position.rowHeight = rowHeight
                            }
                        }
                    }
                    LazyVerticalGrid(
                        columns = GridCells.Fixed(columns), state = grid,
                        modifier = Modifier.fillMaxSize().testTag("home-grid"),
                        horizontalArrangement = Arrangement.spacedBy(BlitzSpacing.cardGap),
                        verticalArrangement = Arrangement.spacedBy(BlitzSpacing.cardGap),
                        contentPadding = PaddingValues(bottom = BlitzSpacing.content),
                    ) {
                        items(current.total) { index ->
                            VideoCard(car, ratio, current[index], revision, covers,
                                highlighted == current[index]?.videoId, onPlay = onPlay)
                        }
                    }
                }
            }
        }
    }
}
