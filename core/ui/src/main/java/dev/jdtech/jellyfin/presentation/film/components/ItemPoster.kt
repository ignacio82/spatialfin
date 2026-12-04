package dev.jdtech.jellyfin.presentation.film.components

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.unit.dp
import coil3.compose.AsyncImage
import dev.jdtech.jellyfin.core.presentation.components.FloatingProgressBar
import dev.jdtech.jellyfin.models.SpatialFinEpisode
import dev.jdtech.jellyfin.models.SpatialFinItem
import dev.jdtech.jellyfin.models.SpatialFinMovie

enum class Direction {
    HORIZONTAL,
    VERTICAL,
    SQUARE,
}

@Composable
fun ItemPoster(item: SpatialFinItem, direction: Direction, modifier: Modifier = Modifier) {
    val imageUri =
        when (direction) {
            Direction.HORIZONTAL ->
                when (item) {
                    is SpatialFinMovie -> item.images.backdrop ?: item.images.primary
                    is SpatialFinEpisode ->
                        item.images.primary ?: item.images.showBackdrop ?: item.images.backdrop
                    else -> item.images.backdrop ?: item.images.primary
                }
            Direction.VERTICAL ->
                when (item) {
                    is SpatialFinEpisode -> item.images.showPrimary ?: item.images.primary
                    else -> item.images.primary
                }
            Direction.SQUARE -> item.images.primary ?: item.images.backdrop
        }

    val slot =
        when (direction) {
            Direction.HORIZONTAL -> ImageSlotSize.CARD_LANDSCAPE
            Direction.VERTICAL -> ImageSlotSize.CARD_PORTRAIT
            Direction.SQUARE -> ImageSlotSize.CARD_SQUARE
        }
    val aspectRatio =
        when (direction) {
            Direction.HORIZONTAL -> 1.77f
            Direction.VERTICAL -> 0.66f
            Direction.SQUARE -> 1f
        }
    val imageRequest = rememberSizedImageRequest(uri = imageUri, slot = slot)

    Box(
        modifier =
            modifier
                .aspectRatio(aspectRatio)
                .background(MaterialTheme.colorScheme.surfaceContainer)
    ) {
        AsyncImage(
            model = imageRequest,
            contentDescription = null,
            contentScale = ContentScale.Crop,
            modifier = Modifier.fillMaxWidth(),
        )
        item.playbackFraction()?.let { progress ->
            FloatingProgressBar(
                progress = progress,
                modifier =
                    Modifier.align(Alignment.BottomCenter)
                        .padding(horizontal = 8.dp, vertical = 6.dp)
                        .fillMaxWidth(),
            )
        }
    }
}

private fun SpatialFinItem.playbackFraction(): Float? {
    val runtime = runtimeTicks
    val position = playbackPositionTicks
    if (runtime <= 0L || position <= 0L) return null
    return (position.toFloat() / runtime.toFloat()).coerceIn(0f, 1f)
}
