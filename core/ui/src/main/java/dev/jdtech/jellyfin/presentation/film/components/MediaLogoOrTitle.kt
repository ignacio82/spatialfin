package dev.jdtech.jellyfin.presentation.film.components

import android.net.Uri
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import coil3.compose.AsyncImage

/**
 * Foundation-only ClearLogo renderer with automatic typographic fallback.
 *
 * Intentionally uses `BasicText`, `AsyncImage`, and `Box` with zero `material3` or
 * `tv.material3` imports so XR, Beam, and Android TV share one consistent logo/title slot.
 */
@Composable
fun MediaLogoOrTitle(
    logoUri: Uri?,
    title: String,
    modifier: Modifier = Modifier,
    maxHeight: Dp = 72.dp,
    maxWidth: Dp = 360.dp,
    textStyle: TextStyle = TextStyle(color = Color.White),
    showBackingScrim: Boolean = true,
    isTv: Boolean? = null,
    isXr: Boolean? = null,
) {
    var logoFailed by remember(logoUri) { mutableStateOf(false) }
    val request =
        if (logoUri != null && !logoFailed) {
            rememberSizedImageRequest(
                uri = logoUri,
                slot = ImageSlotSize.CLEAR_LOGO,
                isTv = isTv,
                isXr = isXr,
            )
        } else {
            null
        }

    if (request != null) {
        val scrimModifier =
            if (showBackingScrim) {
                Modifier.background(
                    brush =
                        Brush.radialGradient(
                            colors = listOf(Color.Black.copy(alpha = 0.45f), Color.Transparent)
                        )
                )
                    .padding(horizontal = 8.dp, vertical = 4.dp)
            } else {
                Modifier
            }
        Box(
            modifier =
                modifier
                    .heightIn(max = maxHeight)
                    .widthIn(max = maxWidth)
                    .then(scrimModifier),
            contentAlignment = Alignment.CenterStart,
        ) {
            AsyncImage(
                model = request,
                contentDescription = title,
                contentScale = ContentScale.Fit,
                alignment = Alignment.CenterStart,
                modifier = Modifier.heightIn(max = maxHeight).widthIn(max = maxWidth),
                onError = { logoFailed = true },
            )
        }
    } else {
        Box(
            modifier = modifier.heightIn(max = maxHeight),
            contentAlignment = Alignment.CenterStart,
        ) {
            BasicText(
                text = title,
                style = textStyle,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}
