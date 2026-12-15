package dev.spatialfin.unified

import android.content.Context
import android.content.SharedPreferences
import androidx.test.core.app.ApplicationProvider
import androidx.xr.runtime.Session
import androidx.xr.scenecore.Scene
import dev.jdtech.jellyfin.settings.domain.AppPreferences
import dev.spatialfin.test.SpatialFinTestApplication
import io.mockk.mockk
import io.mockk.verify
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = SpatialFinTestApplication::class)
class XrSpaceControllerTest {

    private lateinit var sharedPrefs: SharedPreferences
    private lateinit var appPreferences: AppPreferences
    private lateinit var session: Session
    private lateinit var scene: Scene

    @Before
    fun setUp() {
        val app = ApplicationProvider.getApplicationContext<Context>()
        sharedPrefs = app.getSharedPreferences("xr_space_controller_test_prefs", Context.MODE_PRIVATE)
        sharedPrefs.edit().clear().commit()
        appPreferences = AppPreferences(sharedPrefs)
        session = mockk(relaxed = true)
        scene = mockk(relaxed = true)
    }

    @After
    fun tearDown() {
        sharedPrefs.edit().clear().commit()
    }

    @Test
    fun `embedded host suppresses all space transitions and preserves xrLastUsedMode`() {
        appPreferences.setValue(appPreferences.xrLaunchMode, "full")
        appPreferences.setValue(appPreferences.xrLastUsedMode, "full")

        val controller = XrSpaceController(
            session = session,
            appPreferences = appPreferences,
            isEmbeddedHost = true,
            sceneProvider = { scene },
        )

        controller.applyLaunchPreference()
        controller.enterFullSpace()
        controller.enterHomeSpace()
        controller.toggleSpace()

        verify(exactly = 0) { scene.requestFullSpace() }
        verify(exactly = 0) { scene.requestHomeSpace() }
        assertEquals(XrSpaceMode.HOME, controller.uiState.value.mode)
        assertEquals("full", appPreferences.getValue(appPreferences.xrLastUsedMode))
    }

    @Test
    fun `standalone enterFullSpace requests Full Space and updates uiState and preference`() {
        appPreferences.setValue(appPreferences.xrLaunchMode, "home")
        appPreferences.setValue(appPreferences.xrLastUsedMode, "home")

        val controller = XrSpaceController(
            session = session,
            appPreferences = appPreferences,
            isEmbeddedHost = false,
            sceneProvider = { scene },
        )

        controller.enterFullSpace()

        verify(exactly = 1) { scene.requestFullSpace() }
        assertEquals(XrSpaceMode.FULL, controller.uiState.value.mode)
        assertEquals("full", appPreferences.getValue(appPreferences.xrLastUsedMode))
    }
}
