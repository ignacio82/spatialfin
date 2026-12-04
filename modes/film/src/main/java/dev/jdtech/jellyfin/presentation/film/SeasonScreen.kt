package dev.jdtech.jellyfin.presentation.film

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.jdtech.jellyfin.film.presentation.season.SeasonViewModel
import dev.jdtech.jellyfin.presentation.film.components.ItemTopBar
import java.util.UUID

/**
 * Compatibility redirect for legacy `SeasonRoute(seasonId)` deep links: resolves the parent
 * show and replaces itself with `ShowRoute(showId, initialSeasonId = seasonId)`.
 */
@Composable
fun SeasonRedirectScreen(
    seasonId: UUID,
    onResolvedShow: (showId: UUID, initialSeasonId: UUID) -> Unit,
    onBack: () -> Unit,
    viewModel: SeasonViewModel = hiltViewModel(),
) {
    val state by viewModel.state.collectAsStateWithLifecycle()

    LaunchedEffect(seasonId) {
        viewModel.resolveShowId(seasonId)
    }

    LaunchedEffect(seasonId, state.resolvedShowId) {
        val showId = state.resolvedShowId ?: return@LaunchedEffect
        onResolvedShow(showId, seasonId)
    }

    Box(modifier = Modifier.fillMaxSize()) {
        when {
            state.isLoading || state.resolvedShowId != null -> {
                CircularProgressIndicator(modifier = Modifier.align(Alignment.Center))
            }
            else -> {
                Column(
                    modifier = Modifier.align(Alignment.Center).padding(24.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Text(
                        text = state.error?.localizedMessage ?: "Couldn't open this season.",
                        style = MaterialTheme.typography.bodyLarge,
                    )
                    Spacer(Modifier.height(4.dp))
                    Button(onClick = onBack) {
                        Text("Back")
                    }
                }
            }
        }
        ItemTopBar(
            hasBackButton = true,
            hasHomeButton = false,
            onBackClick = onBack,
            onHomeClick = {},
        )
    }
}
