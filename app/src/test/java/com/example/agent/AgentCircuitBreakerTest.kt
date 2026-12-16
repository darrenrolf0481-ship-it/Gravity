package com.example.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

class AgentCircuitBreakerTest {

    @Test
    fun burstLimitTripsAndInvokesCallback() {
        var now = 1_000L
        val tripCount = AtomicInteger(0)
        val breaker = AgentCircuitBreaker(
            maxTurns = 20,
            burstLimit = 3,
            burstWindowSec = 10,
            failureLimit = 5,
            clockMs = { now },
            onTrip = { tripCount.incrementAndGet() }
        )

        repeat(3) {
            breaker.acquireTurn()
            now += 1_000L
        }
        assertFalse(breaker.snapshot().tripped)
        assertEquals(0, tripCount.get())

        try {
            breaker.acquireTurn()
            fail("Expected burst circuit breaker trip")
        } catch (e: AgentError) {
            assertEquals("circuit_breaker_tripped", e.code)
        }
        assertTrue(breaker.snapshot().tripped)
        assertEquals(1, tripCount.get())

        // Reset allows turns again after window clears
        breaker.reset()
        assertFalse(breaker.snapshot().tripped)
        now += 15_000L
        breaker.acquireTurn()
        assertEquals(4, breaker.snapshot().turnsUsed)
    }

    @Test
    fun consecutiveFailuresTripAndSuccessResetsStreak() {
        val tripCount = AtomicInteger(0)
        val breaker = AgentCircuitBreaker(
            maxTurns = 20,
            burstLimit = 20,
            burstWindowSec = 60,
            failureLimit = 2,
            onTrip = { tripCount.incrementAndGet() }
        )

        breaker.acquireTurn()
        breaker.recordOutcome(false)
        assertEquals(1, breaker.snapshot().consecutiveFailures)
        assertFalse(breaker.snapshot().tripped)

        // Success resets streak
        breaker.acquireTurn()
        breaker.recordOutcome(true)
        assertEquals(0, breaker.snapshot().consecutiveFailures)

        // Two consecutive failures trip breaker
        breaker.acquireTurn()
        breaker.recordOutcome(false)
        breaker.acquireTurn()
        breaker.recordOutcome(false)
        assertTrue(breaker.snapshot().tripped)
        assertEquals(1, tripCount.get())

        try {
            breaker.acquireTurn()
            fail("Expected tripped breaker to block further turns")
        } catch (e: AgentError) {
            assertEquals("circuit_breaker_tripped", e.code)
        }
    }

    @Test
    fun sessionBudgetExhaustionTripsAndResetRestores() {
        val breaker = AgentCircuitBreaker(
            maxTurns = 2,
            burstLimit = 10,
            burstWindowSec = 60,
            failureLimit = 5
        )
        breaker.acquireTurn()
        breaker.acquireTurn()
        try {
            breaker.acquireTurn()
            fail("Expected session turn budget trip")
        } catch (e: AgentError) {
            assertEquals("circuit_breaker_tripped", e.code)
        }
        assertTrue(breaker.snapshot().tripped)
        breaker.reset()
        assertFalse(breaker.snapshot().tripped)
        assertEquals(0, breaker.snapshot().turnsUsed)
        breaker.acquireTurn()
        assertEquals(1, breaker.snapshot().turnsUsed)
    }
}
