package dev.monet.app.feature.home

import dev.monet.app.core.data.NotebookEntry
import dev.monet.app.core.network.FakeMonetApi
import org.junit.Assert.assertEquals
import org.junit.Test

class NotebookDueCountTest {
    private fun entry(id: String, dueAt: Long) =
        NotebookEntry(id = id, savedAt = 0, annotation = FakeMonetApi.Samples.chengyu, dueAt = dueAt)

    @Test
    fun `counts only entries due now`() {
        val entries = listOf(entry("a", 0), entry("b", 500), entry("c", 5_000))
        assertEquals(2, notebookDueCount(entries, now = 1_000))
    }

    @Test
    fun `is capped like a review session`() {
        val entries = (1..25).map { entry("e$it", 0) }
        assertEquals(10, notebookDueCount(entries, now = 1_000))
    }

    @Test
    fun `empty notebook has nothing due`() {
        assertEquals(0, notebookDueCount(emptyList(), now = 1_000))
    }
}
