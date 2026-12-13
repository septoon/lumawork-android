package ru.lumastack.lumawork.ui.analytics

import org.junit.Assert.*
import org.junit.Test

class LeaderboardLayoutTest {
    @Test fun stackNarrowRowsAndLargeText() {
        assertFalse(leaderboardStacksRows(361f, 1f))
        assertTrue(leaderboardStacksRows(288f, 1f))
        assertTrue(leaderboardStacksRows(361f, 1.5f))
        assertFalse(leaderboardStacksRows(800f, 1.5f))
    }
}
