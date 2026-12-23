package dev.jdtech.jellyfin.plugins.ui

import dev.jdtech.jellyfin.plugins.contract.PluginContentRepository
import dev.jdtech.jellyfin.plugins.contract.PluginUrlMatch
import dev.jdtech.jellyfin.plugins.contract.PluginUrlMatchType
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class PluginUrlRouterTest {
    private val dispatcher = StandardTestDispatcher()

    @Before
    fun setUp() {
        Dispatchers.setMain(dispatcher)
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    @Test
    fun `matchUrl resolves matching plugins from PluginContentRepository`() = runTest(dispatcher) {
        val repo = mockk<PluginContentRepository>()
        val expected = listOf(
            PluginUrlMatch(
                pluginId = "demo.federated",
                pluginName = "Federated Demo",
                url = "https://video.example/w/42",
                type = PluginUrlMatchType.CONTENT_DETAILS,
            ),
        )
        coEvery { repo.matchUrl("https://video.example/w/42") } returns expected

        val vm = PluginUrlRouterViewModel(repo)
        vm.matchUrl("  https://video.example/w/42  ")
        advanceUntilIdle()

        assertEquals(expected, vm.matches.value)
    }
}
