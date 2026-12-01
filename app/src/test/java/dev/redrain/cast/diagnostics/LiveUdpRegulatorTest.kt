package dev.redrain.cast.diagnostics

import org.junit.Assert.*
import org.junit.Test

class LiveUdpRegulatorTest {
    private fun assignment(number: Int = 1, generation: Long = 1) = LiveInterfaceAssignment(
        "interface-$number", number, 0x0a000000L + number, generation)

    @Test fun discoveryInitialSilenceAndExactRefillBoundary() {
        val regulator = LiveUdpRegulator(27186, "fake-process", 0)
        val local = assignment()
        assertTrue(regulator.configure(listOf(local), 0))
        assertFalse(regulator.consume(local, 249_999_999))
        assertTrue(regulator.consume(local, 250_000_000))
        assertFalse(regulator.consume(local, 250_000_000))
        assertTrue(regulator.configure(listOf(local), 250_000_000))
        assertFalse(regulator.consume(local, 250_000_000))
        val changed = assignment(generation = 2)
        assertTrue(regulator.configure(listOf(changed), 250_000_000))
        assertFalse(regulator.consume(changed, 499_999_999))
        assertTrue(regulator.consume(changed, 500_000_000))
    }

    @Test fun offerAllOrNeitherDebitAndIdenticalAssignmentChurn() {
        val regulator = LiveUdpRegulator(27185, "fake-process", 0)
        val local = assignment()
        assertTrue(regulator.configure(listOf(local), 0))
        assertTrue(regulator.consume(local, 0))
        repeat(10) {
            assertFalse(regulator.consume(local, 0))
            assertTrue(regulator.configure(listOf(local), 0))
        }
        assertFalse(regulator.consume(local, 249_999_999))
        assertTrue(regulator.consume(local, 250_000_000))
        // The denied packet did not spend a global token.
        repeat(30) { index ->
            val changed = assignment(generation = index + 2L)
            assertTrue(regulator.configure(listOf(changed), 250_000_000))
            assertTrue(regulator.consume(changed, 250_000_000))
        }
        val changed = assignment(generation = 99)
        assertTrue(regulator.configure(listOf(changed), 250_000_000))
        // Four global tokens refilled during the initial 250 ms; the bucket was saturated.
        assertTrue(regulator.consume(changed, 250_000_000))
    }

    @Test fun processBudgetCannotBeResetByReassignmentOrComponentChurn() {
        val regulator = LiveUdpRegulator(27185, "fake-process", 0)
        repeat(32) { index ->
            val local = assignment(generation = index.toLong())
            assertTrue(regulator.configure(listOf(local), 0))
            assertTrue(regulator.consume(local, 0))
        }
        val local = assignment(generation = 100)
        assertTrue(regulator.configure(listOf(local), 0))
        assertFalse(regulator.consume(local, 0))
        assertTrue(regulator.configure(emptyList(), 0))
        assertTrue(regulator.configure(listOf(local), 0))
        assertFalse(regulator.consume(local, 0))
        // Inactive time is refill, not a fresh global burst.
        assertTrue(regulator.consume(local, 62_500_000))
        assertFalse(regulator.consume(local, 62_500_000))
        val separatePort = LiveUdpRegulator(27186, "fake-process", 0)
        assertTrue(separatePort.configure(listOf(local), 0))
        assertTrue(separatePort.consume(local, 250_000_000))
    }

    @Test fun deterministicFourSlotsAndSaturationDoNotGrowWithSources() {
        val regulator = LiveUdpRegulator(27185, "fake-process", 0)
        val entries = (1..5).map { assignment(it) }
        assertTrue(regulator.configure(entries.reversed(), 0))
        assertFalse(regulator.consume(entries.last(), 2_000_000_000))
        for (entry in entries.take(4)) repeat(8) { assertTrue(regulator.consume(entry, 2_000_000_000)) }
        for (entry in entries) assertFalse(regulator.consume(entry, 2_000_000_000))
        assertTrue(regulator.consume(entries.first(), 2_250_000_000))
    }

    @Test fun uncertainInterfaceAndClockFailureRemainSilentThroughChurn() {
        val regulator = LiveUdpRegulator(27185, "fake-process", 10)
        val local = assignment()
        assertTrue(regulator.configure(listOf(local, local.copy(index = 2, address = 0x0a00000f)), 10))
        assertFalse(regulator.consume(local, 10))
        assertTrue(regulator.configure(listOf(local), 10))
        assertFalse(regulator.consume(local, 9))
        assertTrue(regulator.isFailed())
        assertFalse(regulator.configure(emptyList(), 11))
        assertFalse(regulator.configure(listOf(local.copy(networkGeneration = 2)), Long.MAX_VALUE))
        assertFalse(regulator.consume(local, Long.MAX_VALUE))
        val overflow = LiveUdpRegulator(27185, "fake-process", Long.MIN_VALUE)
        assertFalse(overflow.configure(listOf(local), Long.MAX_VALUE))
        assertTrue(overflow.isFailed())
    }

    @Test fun lowestNumericAddressIsChosenPerVerifiedInterface() {
        val regulator = LiveUdpRegulator(27185, "fake-process", 0)
        val lower = assignment()
        val higher = lower.copy(address = 0x0a000010)
        assertTrue(regulator.configure(listOf(higher, lower), 0))
        assertFalse(regulator.consume(higher, 0))
        assertTrue(regulator.consume(lower, 0))
        assertTrue(regulator.configure(listOf(lower, higher), 0))
        assertFalse(regulator.consume(lower, 0))
    }
}
