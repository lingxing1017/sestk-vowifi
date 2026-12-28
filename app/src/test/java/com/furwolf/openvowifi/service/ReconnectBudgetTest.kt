package com.furwolf.openvowifi.service

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ReconnectBudgetTest {
    @Test fun retriesAreBoundedAndIncreaseDelay() {
        val budget = ReconnectBudget()
        assertFalse(budget.hasRetried)
        val attempts = (1..4).map { budget.disconnected(0L)!! }
        assertEquals(listOf(5_000L, 15_000L, 30_000L, 60_000L), attempts.map { it.delayMs })
        assertEquals((1..4).toList(), attempts.map { it.number })
        assertTrue(budget.hasRetried)
        assertNull(budget.disconnected(0L))
    }

    @Test fun briefOnlineSessionsDoNotAllowEndlessRetry() {
        val budget = ReconnectBudget()
        repeat(4) {
            budget.connected(100L)
            assertEquals(it + 1, budget.disconnected(60_100L)?.number)
        }
        budget.connected(100L)
        assertNull(budget.disconnected(60_100L))
    }

    @Test fun stableOnlineSessionAndExplicitStartResetBudget() {
        val budget = ReconnectBudget()
        budget.disconnected(0L)
        budget.connected(1_000L)
        assertEquals(1, budget.disconnected(301_000L)?.number)
        budget.reset()
        assertFalse(budget.hasRetried)
        assertEquals(1, budget.disconnected(301_000L)?.number)
    }
}
