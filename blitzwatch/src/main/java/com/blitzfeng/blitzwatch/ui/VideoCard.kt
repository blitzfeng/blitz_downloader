package com.blitzfeng.blitzwatch.ui

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.blitzfeng.blitzwatch.R
import com.blitzfeng.blitzwatch.data.library.*
import com.blitzfeng.core.designsystem.BlitzSpacing
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

internal fun cardRatio(car: Boolean, wide: Boolean) = when {
    !car -> 2f / 3
    wide -> 0.76f
    else -> 0.58f
}

@Composable
internal fun VideoCard(
    car: Boolean, ratio: Float, video: HomeVideo?, revision: HomeRevision, covers: CoverLoader,
    highlighted: Boolean = false, badge: String? = null, onPlay: ((String) -> Unit)? = null,
) {
    val download = LocalDownload.current
    val offline = LocalOffline.current
    val shape = if (car) MaterialTheme.shapes.large else MaterialTheme.shapes.medium
    val cover = video?.cover
    var image by remember(cover, revision) { mutableStateOf<ImageBitmap?>(null) }
    LaunchedEffect(cover, revision, covers) {
        if (cover != null) image = covers.load(revision, cover)?.asImageBitmap()
    }
    Box(
        Modifier.fillMaxWidth().aspectRatio(ratio)
            .clip(shape).background(MaterialTheme.colorScheme.secondaryContainer)
            .border(if (highlighted) 2.dp else 1.dp,
                if (highlighted) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f), shape)
            .then(if (video != null && onPlay != null) {
                Modifier.combinedClickable(onClickLabel = "播放视频", onLongClickLabel = "离线视频",
                    onLongClick = download?.let { open -> { open(video) } }, onClick = { onPlay(video.videoId) })
            } else Modifier)
            .semantics(mergeDescendants = true) {},
    ) {
        val bitmap = image
        if (bitmap != null) {
            Image(bitmap, null, Modifier.fillMaxSize().testTag("cover"), contentScale = ContentScale.Crop)
        } else {
            Icon(painterResource(R.drawable.ic_all), null,
                Modifier.align(Alignment.Center).size(32.dp), tint = MaterialTheme.colorScheme.secondary)
        }
        if (video != null) {
            if (video.videoId in offline.files) {
                Text(if (video.videoId in offline.updates) listOfNotNull(badge, "有新版").joinToString(" · ") else badge ?: "已离线",
                    Modifier.align(Alignment.TopStart).padding(BlitzSpacing.inline)
                        .background(CoverBadgeScrim, MaterialTheme.shapes.small)
                        .padding(horizontal = BlitzSpacing.cardGap), color = Color.White,
                    style = MaterialTheme.typography.labelMedium)
            }
            if (highlighted) Icon(
                painterResource(R.drawable.ic_play), "刚刚播放",
                Modifier.align(Alignment.TopEnd).padding(BlitzSpacing.inline).size(28.dp)
                    .background(CoverBadgeScrim, androidx.compose.foundation.shape.CircleShape),
                tint = Color.White,
            )
            val date = remember(video.publishedAtSec) {
                video.publishedAtSec?.takeIf { it in 1..253402300799L }?.let {
                    SimpleDateFormat("yyyy-MM-dd", Locale.ROOT).format(Date(it * 1000))
                } ?: "发布日期未知"
            }
            val typography = MaterialTheme.typography
            Column(
                Modifier.align(Alignment.BottomStart).fillMaxWidth()
                    .background(CoverScrim).padding(horizontal = BlitzSpacing.cardGap)
                    .padding(top = if (car) 52.dp else 40.dp, bottom = BlitzSpacing.cardGap),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Text(video.author.ifBlank { "未知作者" }, color = Color.White,
                    style = if (car) typography.titleLarge else typography.titleMedium,
                    fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(video.description.ifBlank { "暂无描述" },
                    color = Color.White, style = if (car) typography.bodyLarge else typography.bodyMedium,
                    maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(date, color = Color.White.copy(alpha = 0.87f),
                    style = if (car) typography.bodyMedium else typography.bodySmall, maxLines = 1)
            }
        }
    }
}

internal val CoverBadgeScrim = Color.Black.copy(alpha = .65f)

private val CoverScrim = Brush.verticalGradient(
    0f to Color.Transparent, 0.36f to Color.Black.copy(alpha = 0.62f), 1f to Color.Black.copy(alpha = 0.9f),
)
