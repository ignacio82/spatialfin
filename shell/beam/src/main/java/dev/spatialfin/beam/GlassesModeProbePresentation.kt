package dev.spatialfin.beam

import android.app.Presentation
import android.content.Context
import android.view.Display
import android.view.WindowManager
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.setViewTreeLifecycleOwner
import androidx.savedstate.SavedStateRegistryOwner
import androidx.savedstate.setViewTreeSavedStateRegistryOwner
import dev.spatialfin.glasses.GlassesDisplayMode

/**
 * Static out-of-band `android.app.Presentation` test card mounted during Settings ->
 * `"Test 72 Hz / 120 Hz / 3D modes"`. Displays the target mode label and stereo alignment
 * crosshairs so the user can visually verify the glasses OLED before tapping `"Keep Mode"` on
 * the phone countdown dialog.
 */
class GlassesModeProbePresentation(
    context: Context,
    display: Display,
    private val lifecycleOwner: LifecycleOwner,
    private val savedStateRegistryOwner: SavedStateRegistryOwner,
    private val targetMode: GlassesDisplayMode,
    private val actualModeLabel: String,
) : Presentation(context, display) {

    override fun onCreate(savedInstanceState: android.os.Bundle?) {
        super.onCreate(savedInstanceState)
        window?.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        val composeView = ComposeView(this.context).apply {
            setViewTreeLifecycleOwner(lifecycleOwner)
            setViewTreeSavedStateRegistryOwner(savedStateRegistryOwner)
            setContent {
                ProbeTestCard(
                    targetMode = targetMode,
                    actualModeLabel = actualModeLabel,
                )
            }
        }
        setContentView(composeView)
    }
}

@Composable
private fun ProbeTestCard(
    targetMode: GlassesDisplayMode,
    actualModeLabel: String,
) {
    if (targetMode.is3D) {
        Row(
            modifier = Modifier
                .fillMaxSize()
                .background(Color(0xFF0A0F1A)),
        ) {
            ProbeEyeSlot(
                eyeLabel = "LEFT EYE · 3D FULL-SBS",
                targetLabel = targetMode.label,
                actualLabel = actualModeLabel,
                modifier = Modifier
                    .weight(1f)
                    .fillMaxHeight()
                    .padding(24.dp),
            )
            ProbeEyeSlot(
                eyeLabel = "RIGHT EYE · 3D FULL-SBS",
                targetLabel = targetMode.label,
                actualLabel = actualModeLabel,
                modifier = Modifier
                    .weight(1f)
                    .fillMaxHeight()
                    .padding(24.dp),
            )
        }
    } else {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(Color(0xFF0A0F1A))
                .padding(32.dp),
        ) {
            ProbeEyeSlot(
                eyeLabel = "DISPLAY MODE VERIFICATION",
                targetLabel = targetMode.label,
                actualLabel = actualModeLabel,
                modifier = Modifier.fillMaxSize(),
            )
        }
    }
}

@Composable
private fun ProbeEyeSlot(
    eyeLabel: String,
    targetLabel: String,
    actualLabel: String,
    modifier: Modifier = Modifier,
) {
    Box(
        modifier = modifier
            .border(3.dp, Color(0xFF38BDF8), RoundedCornerShape(16.dp))
            .background(Color(0xFF111827), RoundedCornerShape(16.dp))
            .padding(24.dp),
        contentAlignment = Alignment.Center,
    ) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(
                text = eyeLabel,
                color = Color(0xFF38BDF8),
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold,
            )
            Text(
                text = "Target: $targetLabel",
                color = Color.White,
                style = MaterialTheme.typography.headlineSmall,
                fontWeight = FontWeight.SemiBold,
            )
            Text(
                text = "Active: $actualLabel",
                color = Color(0xFF86EFAC),
                style = MaterialTheme.typography.titleLarge,
            )
            Text(
                text = "If this card looks sharp and aligned, tap \"Keep Mode\" on your phone.",
                color = Color.White.copy(alpha = 0.85f),
                style = MaterialTheme.typography.bodyLarge,
            )
        }
    }
}
