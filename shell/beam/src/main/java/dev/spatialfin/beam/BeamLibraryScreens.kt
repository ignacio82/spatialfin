package dev.spatialfin.beam

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.jdtech.jellyfin.models.CollectionType
import dev.jdtech.jellyfin.models.SpatialFinItem
import dev.jdtech.jellyfin.player.beam.LocalBeamWidth
import dev.jdtech.jellyfin.player.beam.isCompact
import java.util.UUID

@Composable
fun BeamLibraryScreen(
    contentPadding: PaddingValues,
    parentId: UUID,
    title: String,
    type: CollectionType,
    onBack: () -> Unit,
    onOpenLibrary: (UUID, String, CollectionType) -> Unit,
    onOpenShow: (UUID) -> Unit,
    onOpenSeason: (UUID) -> Unit,
    onOpenItem: (UUID) -> Unit,
    viewModel: BeamLibraryViewModel = hiltViewModel(),
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val context = LocalContext.current

    LaunchedEffect(parentId, title, type) {
        viewModel.load(parentId, title, type)
    }

    val cardShape =
        when (type) {
            CollectionType.Music,
            CollectionType.Books,
            CollectionType.Playlists -> BeamCardShape.SQUARE
            CollectionType.HomeVideos,
            CollectionType.MusicVideos -> BeamCardShape.LANDSCAPE
            else -> BeamCardShape.PORTRAIT
        }

    Column(
        modifier = Modifier.fillMaxSize().padding(contentPadding).padding(horizontal = 10.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(top = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            BeamBackAction(onClick = onBack)
            Text(
                text = state.title.ifBlank { title },
                style = MaterialTheme.typography.headlineSmall,
                fontWeight = FontWeight.SemiBold,
            )
        }
        when {
            state.isLoading -> LoadingCard("Loading library...")
            state.error != null ->
                ErrorCard(
                    title = "Couldn't load this library",
                    body = state.error?.localizedMessage ?: "Unknown error",
                    onRetry = { viewModel.load(parentId, title, type) },
                )
            state.items.isEmpty() -> BeamEmptyCard("No items found in this library.")
            else ->
                BeamPosterGrid(
                    items = state.items,
                    shape = cardShape,
                    onItemClick = {
                        openServerItem(context, it, onOpenLibrary, onOpenShow, onOpenSeason, onOpenItem)
                    },
                    modifier = Modifier.weight(1f).fillMaxWidth(),
                )
        }
    }
}

@Composable
internal fun BeamPosterGrid(
    items: List<SpatialFinItem>,
    onItemClick: (SpatialFinItem) -> Unit,
    shape: BeamCardShape = BeamCardShape.PORTRAIT,
    modifier: Modifier = Modifier,
) {
    val isCompact = LocalBeamWidth.current.isCompact
    val minCellWidth =
        when (shape) {
            BeamCardShape.LANDSCAPE -> if (isCompact) 164.dp else 220.dp
            else -> if (isCompact) 116.dp else 144.dp
        }
    LazyVerticalGrid(
        columns = GridCells.Adaptive(minSize = minCellWidth),
        modifier = modifier,
        contentPadding = PaddingValues(bottom = 24.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        items(items, key = { it.id }) { item ->
            BeamPosterCard(
                item = item,
                onClick = { onItemClick(item) },
                shape = shape,
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}
