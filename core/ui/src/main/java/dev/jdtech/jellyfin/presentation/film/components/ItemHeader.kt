package dev.jdtech.jellyfin.presentation.film.components

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.painter.ColorPainter
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.unit.dp
import coil3.compose.AsyncImage
import dev.jdtech.jellyfin.models.SpatialFinEpisode
import dev.jdtech.jellyfin.models.SpatialFinItem
import dev.jdtech.jellyfin.models.SpatialFinSeason
import dev.spatialfin.presentation.theme.spacings
import dev.jdtech.jellyfin.presentation.utils.parallaxLayoutModifier

@Composable
fun ItemHeader(
    item: SpatialFinItem,
    scrollState: ScrollState,
    showLogo: Boolean = false,
    content: @Composable (BoxScope.() -> Unit) = {},
) {
    val backdropUri =
        when (item) {
            is SpatialFinEpisode ->
                item.images.primary ?: item.images.showBackdrop ?: item.images.backdrop
            else -> item.images.backdrop ?: item.images.primary
        }
    val backdropRequest =
        rememberSizedImageRequest(uri = backdropUri, slot = ImageSlotSize.HERO_BACKDROP)

    ItemHeaderBase(
        item = item,
        showLogo = showLogo,
        backdropImage = {
            AsyncImage(
                model = backdropRequest,
                contentDescription = null,
                modifier =
                    Modifier.fillMaxSize()
                        .parallaxLayoutModifier(scrollState = scrollState, rate = 2),
                placeholder = ColorPainter(MaterialTheme.colorScheme.surfaceContainer),
                contentScale = ContentScale.Crop,
            )
        },
        content = content,
    )
}

@Composable
fun ItemHeader(
    item: SpatialFinItem,
    lazyListState: LazyListState,
    showLogo: Boolean = false,
    content: @Composable (BoxScope.() -> Unit) = {},
) {
    val backdropUri =
        when (item) {
            is SpatialFinEpisode ->
                item.images.primary ?: item.images.showBackdrop ?: item.images.backdrop
            is SpatialFinSeason -> item.images.showBackdrop ?: item.images.backdrop
            else -> item.images.backdrop ?: item.images.primary
        }
    val backdropRequest =
        rememberSizedImageRequest(uri = backdropUri, slot = ImageSlotSize.HERO_BACKDROP)

    ItemHeaderBase(
        item = item,
        showLogo = showLogo,
        backdropImage = {
            AsyncImage(
                model = backdropRequest,
                contentDescription = null,
                modifier =
                    Modifier.fillMaxSize()
                        .parallaxLayoutModifier(lazyListState = lazyListState, rate = 2),
                placeholder = ColorPainter(MaterialTheme.colorScheme.surfaceContainer),
                contentScale = ContentScale.Crop,
            )
        },
        content = content,
    )
}

@Composable
private fun ItemHeaderBase(
    item: SpatialFinItem,
    showLogo: Boolean = false,
    backdropImage: @Composable (() -> Unit),
    content: @Composable (BoxScope.() -> Unit) = {},
) {
    val backgroundColor = MaterialTheme.colorScheme.background

    val logoUri =
        when (item) {
            is SpatialFinEpisode -> item.images.showLogo ?: item.images.logo
            else -> item.images.logo ?: item.images.showLogo
        }
    val logoTitle =
        when (item) {
            is SpatialFinEpisode -> item.seriesName.ifBlank { item.name }
            else -> item.name
        }

    Box(modifier = Modifier.height(288.dp).clipToBounds()) {
        backdropImage()
        Canvas(modifier = Modifier.fillMaxSize()) {
            drawRect(Color.Black.copy(alpha = 0.1f))
            drawRect(
                brush =
                    Brush.verticalGradient(
                        colors = listOf(Color.Transparent, backgroundColor),
                        startY = 0f,
                    )
            )
        }
        content()
        if (showLogo) {
            MediaLogoOrTitle(
                logoUri = logoUri,
                title = logoTitle,
                maxHeight = 80.dp,
                maxWidth = 360.dp,
                textStyle = MaterialTheme.typography.displaySmall.copy(color = Color.White),
                modifier =
                    Modifier.align(Alignment.TopStart)
                        .padding(MaterialTheme.spacings.default),
            )
        }
    }
}
