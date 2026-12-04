package dev.jdtech.jellyfin.presentation.film.components

import android.net.Uri
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import coil3.ColorImage
import coil3.ImageLoader
import coil3.SingletonImageLoader
import coil3.intercept.Interceptor
import coil3.request.ErrorResult
import coil3.request.ImageResult
import coil3.request.SuccessResult
import java.io.IOException
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class MediaLogoOrTitleTest {
    @get:Rule val compose = createComposeRule()

    @Before
    fun setUp() {
        val context = RuntimeEnvironment.getApplication()
        val testLoader =
            ImageLoader.Builder(context)
                .components {
                    add(
                        Interceptor { chain ->
                            val data = chain.request.data.toString()
                            if (data.contains("ok.local")) {
                                SuccessResult(
                                    image = ColorImage(color = 0xFFFFFFFF.toInt(), width = 120, height = 40),
                                    request = chain.request,
                                )
                            } else {
                                ErrorResult(
                                    image = null,
                                    request = chain.request,
                                    throwable = IOException("Simulated HTTP 404"),
                                )
                            }
                        }
                    )
                }
                .build()
        SingletonImageLoader.setUnsafe(testLoader)
    }

    @After
    fun tearDown() {
        SingletonImageLoader.reset()
    }

    @Test
    fun `null logoUri renders typographic title fallback`() {
        compose.setContent {
            MediaLogoOrTitle(
                logoUri = null,
                title = "Blade Runner 2049",
            )
        }

        compose.onNodeWithText("Blade Runner 2049").assertIsDisplayed()
    }

    @Test
    fun `failed logoUri falls back to typographic title`() {
        compose.setContent {
            MediaLogoOrTitle(
                logoUri = Uri.parse("https://broken.local/items/1/Images/Logo?tag=missing"),
                title = "Dune: Part Two",
            )
        }

        compose.waitUntil(timeoutMillis = 5_000L) {
            runCatching {
                compose.onNodeWithText("Dune: Part Two").assertIsDisplayed()
                true
            }.getOrDefault(false)
        }
    }

    @Test
    fun `valid logoUri renders logo node and resets cleanly when logoUri changes`() {
        var logoUri by mutableStateOf<Uri?>(
            Uri.parse("https://ok.local/items/1/Images/Logo?tag=valid")
        )

        compose.setContent {
            MediaLogoOrTitle(
                logoUri = logoUri,
                title = "Arrival",
            )
        }

        compose.waitUntil(timeoutMillis = 5_000L) {
            runCatching {
                compose.onNodeWithContentDescription("Arrival").assertIsDisplayed()
                true
            }.getOrDefault(false)
        }

        // Switching to a broken URI resets logoFailed and falls back to title text.
        compose.runOnUiThread {
            logoUri = Uri.parse("https://broken.local/items/2/Images/Logo?tag=missing")
        }
        compose.waitUntil(timeoutMillis = 5_000L) {
            runCatching {
                compose.onNodeWithText("Arrival").assertIsDisplayed()
                true
            }.getOrDefault(false)
        }

        // Switching back to a valid URI resets logoFailed and renders the logo again.
        compose.runOnUiThread {
            logoUri = Uri.parse("https://ok.local/items/3/Images/Logo?tag=valid2")
        }
        compose.waitUntil(timeoutMillis = 5_000L) {
            runCatching {
                compose.onNodeWithContentDescription("Arrival").assertIsDisplayed()
                true
            }.getOrDefault(false)
        }
    }
}
