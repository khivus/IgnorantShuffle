package dev.ignorantshuffle.companion

import org.junit.Assert.assertTrue
import org.junit.Test

class AimpSessionReportTest {
    private val first = AimpSessionReport("A", listOf("p/0", "p/1", "p/2"), "p/2", 2, 146000, "sample")
    @Test fun shuffleKeepsIdentityButMovesRows() {
        val report = first.compare(first.copy(ids = first.ids.reversed(), activeRow = 0))
        assertTrue(report.contains("Shared unique IDs: 3 · Moved: 2"))
        assertTrue(report.contains("Active media ID unchanged"))
    }
    @Test fun reimportAndAmbiguousIdsAreDistinctFromShuffle() {
        val report = first.compare(first.copy(ids = listOf("p/1", "p/1", null), activeId = "q/2"))
        assertTrue(report.contains("Shared unique IDs: 0"))
        assertTrue(report.contains("Active media ID changed"))
        assertTrue(first.compare(first.copy(duration = 125000)).contains("different duration"))
    }
}
