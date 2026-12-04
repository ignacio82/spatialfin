package dev.spatialfin.beam

import org.junit.Assert.assertEquals
import org.junit.Test

class BeamBackstackTest {
    @Test
    fun `multi-hop detail chain unwinds faithfully on pop`() {
        var stack: List<BeamNavEntry> = listOf(BeamNavEntry.Home)
        stack = pushBeamEntry(stack, BeamNavEntry.Show("show-a"))
        stack = pushBeamEntry(stack, BeamNavEntry.Detail("ep-1"))
        stack = pushBeamEntry(stack, BeamNavEntry.Person("actor-1"))
        stack = pushBeamEntry(stack, BeamNavEntry.Show("show-b", initialSeasonId = "season-2"))

        assertEquals(5, stack.size)
        assertEquals(BeamNavEntry.Show("show-b", initialSeasonId = "season-2"), stack.last())

        stack = popBeamEntry(stack, BeamNavEntry.Home)
        assertEquals(BeamNavEntry.Person("actor-1"), stack.last())

        stack = popBeamEntry(stack, BeamNavEntry.Home)
        assertEquals(BeamNavEntry.Detail("ep-1"), stack.last())

        stack = popBeamEntry(stack, BeamNavEntry.Home)
        assertEquals(BeamNavEntry.Show("show-a"), stack.last())

        stack = popBeamEntry(stack, BeamNavEntry.Home)
        assertEquals(listOf(BeamNavEntry.Home), stack)
    }

    @Test
    fun `SeasonRedirect replaced in place with Show preserves parent backstack`() {
        val stack =
            listOf(
                BeamNavEntry.Home,
                BeamNavEntry.SeasonRedirect("season-3"),
            )
        val replaced = replaceBeamTop(stack, BeamNavEntry.Show("show-9", initialSeasonId = "season-3"))
        assertEquals(
            listOf(BeamNavEntry.Home, BeamNavEntry.Show("show-9", initialSeasonId = "season-3")),
            replaced,
        )
    }

    @Test
    fun `encode and decode round-trips all BeamNavEntry payloads cleanly`() {
        val original =
            listOf(
                BeamNavEntry.Home,
                BeamNavEntry.Library("lib-1", "Movies", "movies"),
                BeamNavEntry.Show("show-1", initialSeasonId = "season-2"),
                BeamNavEntry.Detail("ep-4"),
                BeamNavEntry.Person("person-7"),
            )
        val restored = decodeBeamNavStack(encodeBeamNavStack(original))
        assertEquals(original, restored)
    }
}
