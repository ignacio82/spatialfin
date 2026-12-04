package dev.spatialfin.tv

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.border
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.unit.dp
import androidx.tv.material3.Border
import androidx.tv.material3.CardDefaults
import androidx.tv.material3.MaterialTheme
import timber.log.Timber

internal const val TV_FOCUS_SCALE = 1.06f
internal val TV_FOCUS_RING = 2.dp
internal val TV_RADIUS_CARD = 16.dp
internal val TV_RADIUS_PANEL = 32.dp
internal val TV_CANVAS_DARK = Color(0xFF06111B)
internal val TvFocusTween = tween<Float>(durationMillis = 120)

/**
 * Focus treatment for non-Card TV focusables: fast 120ms scale (`1.06f`) plus crisp `2.dp`
 * border ring — zero GPU shadow/glow passes (Mali-G31 budget).
 */
@Composable
internal fun Modifier.tvFocus(
    focused: Boolean,
    shape: Shape,
    scaleOnFocus: Boolean = true,
): Modifier {
    val target = if (focused && scaleOnFocus) TV_FOCUS_SCALE else 1f
    val scale by animateFloatAsState(target, TvFocusTween, label = "tvFocusScale")
    val primary = MaterialTheme.colorScheme.primary
    return this
        .graphicsLayer {
            scaleX = scale
            scaleY = scale
        }
        .border(
            width = if (focused) TV_FOCUS_RING else 0.dp,
            color = if (focused) primary else Color.Transparent,
            shape = shape,
        )
}

@Composable
internal fun tvCardScale() = CardDefaults.scale(focusedScale = TV_FOCUS_SCALE)

@Composable
internal fun tvCardBorder(shape: Shape) =
    CardDefaults.border(
        focusedBorder =
            Border(
                BorderStroke(TV_FOCUS_RING, MaterialTheme.colorScheme.primary),
                shape = shape,
            ),
    )

/**
 * Replaces silent `runCatching { requestFocus() }` calls with structured `TvFocus` logging.
 */
internal fun requestFocusLogged(
    requester: FocusRequester,
    targetName: String,
    route: String,
): Boolean {
    return try {
        requester.requestFocus()
        Timber.tag("TvFocus").d("Focused %s on route=%s", targetName, route)
        true
    } catch (e: Exception) {
        Timber.tag("TvFocus").w(e, "Failed to focus %s on route=%s", targetName, route)
        false
    }
}
