package com.blitz.downloader.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.dp
import com.blitz.downloader.R
import com.blitz.downloader.cloud.VideoPlace

internal val VideoPlaceBadgeSize = 24.dp

/** 封面与存储筛选图例共用同一组图标。形状独立表达含义，无需依赖颜色。 */
@Composable
internal fun VideoPlaceBadge(place: VideoPlace, describe: Boolean = true) {
    val colors = MaterialTheme.colorScheme
    val (drawable,tint) = when (place) {
        VideoPlace.LOCAL -> R.drawable.ic_video_phone to colors.onPrimary
        VideoPlace.BACKED -> R.drawable.ic_video_backed to colors.secondary
        VideoPlace.CLOUD -> R.drawable.ic_video_cloud to colors.primaryContainer
        VideoPlace.PENDING -> R.drawable.ic_video_pending to colors.tertiary
    }
    Box(Modifier.size(VideoPlaceBadgeSize).background(colors.scrim.copy(alpha = 0.72f),CircleShape),
        contentAlignment = Alignment.Center) {
        Icon(painterResource(drawable),if (describe) place.label else null,Modifier.size(14.dp),tint)
    }
}
