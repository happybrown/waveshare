package com.waveshare.app

import com.waveshare.app.transfer.PairPromptGate
import com.waveshare.app.transfer.PairPromptTiming
import com.waveshare.app.transfer.TransferProtocol
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PairPromptGateTest {

    @Test
    fun onePromptPerSenderAndBoundedQueue() {
        val gate = PairPromptGate(maxConcurrent = 2, cooldownMs = 30_000)
        assertTrue(gate.tryEnter("192.168.0.2", nowMs = 0))
        // Same sender again while its prompt waits: auto-rejected, not queued twice.
        assertFalse(gate.tryEnter("192.168.0.2", nowMs = 1_000))
        assertTrue(gate.tryEnter("192.168.0.3", nowMs = 1_000))
        // Queue full: a third sender waits for a slot instead of evicting anyone.
        assertFalse(gate.tryEnter("192.168.0.4", nowMs = 1_000))

        gate.exit("192.168.0.2", accepted = true, nowMs = 2_000)
        assertTrue(gate.tryEnter("192.168.0.4", nowMs = 2_000))
    }

    @Test
    fun rejectionStartsCooldownAcceptanceDoesNot() {
        val gate = PairPromptGate(maxConcurrent = 4, cooldownMs = 30_000)
        assertTrue(gate.tryEnter("192.168.0.2", nowMs = 0))
        gate.exit("192.168.0.2", accepted = false, nowMs = 5_000)
        // Flooding after a rejection is auto-rejected during the cooldown...
        assertFalse(gate.tryEnter("192.168.0.2", nowMs = 10_000))
        assertFalse(gate.tryEnter("192.168.0.2", nowMs = 34_999))
        // ...but other senders are unaffected, and the cooldown expires.
        assertTrue(gate.tryEnter("192.168.0.3", nowMs = 10_000))
        gate.exit("192.168.0.3", accepted = true, nowMs = 11_000)
        assertTrue("accepted sender may prompt again right away", gate.tryEnter("192.168.0.3", nowMs = 11_000))
        gate.exit("192.168.0.3", accepted = true, nowMs = 12_000)
        assertTrue(gate.tryEnter("192.168.0.2", nowMs = 35_000))
    }

    @Test
    fun totalCapIsDerivedFromSenderWait() {
        // The receiver must answer before the sender's PAIR wait ends, with margin;
        // TOTAL_WAIT_MS is derived from that wait so they cannot drift apart.
        assertTrue(PairPromptTiming.TOTAL_WAIT_MS < TransferProtocol.PAIR_WAIT_TIMEOUT_MS)
        assertEquals(
            TransferProtocol.PAIR_WAIT_TIMEOUT_MS - 5_000L,
            PairPromptTiming.TOTAL_WAIT_MS
        )
    }

    @Test
    fun promptTimerRunsFromHeadPromotionWithinTotalCap() {
        // Shown immediately: the full 60s decision window.
        assertEquals(60_000L, PairPromptTiming.headWaitMs(arrivedAtMs = 0, becameHeadAtMs = 0))
        // Queued 30s behind another prompt: 40s once shown. The timer runs from
        // promotion, but the 70s total cap (sender gives up at 75s) still bounds it;
        // the old arrival-based timer would have left only 30s here.
        assertEquals(40_000L, PairPromptTiming.headWaitMs(arrivedAtMs = 0, becameHeadAtMs = 30_000))
        // Queued only 5s: the full minute fits inside the cap.
        assertEquals(60_000L, PairPromptTiming.headWaitMs(arrivedAtMs = 0, becameHeadAtMs = 5_000))
        // Queued 65s: only the remainder of the total cap is left, so the reply still
        // reaches the sender before its 75s wait ends.
        assertEquals(5_000L, PairPromptTiming.headWaitMs(arrivedAtMs = 0, becameHeadAtMs = 65_000))
        // Never promoted within the cap: no wait left, auto-reject.
        assertEquals(0L, PairPromptTiming.headWaitMs(arrivedAtMs = 0, becameHeadAtMs = 70_000))
        assertEquals(40_000L, PairPromptTiming.queueWaitMs(arrivedAtMs = 0, nowMs = 30_000))
        assertEquals(0L, PairPromptTiming.queueWaitMs(arrivedAtMs = 0, nowMs = 80_000))
    }
}
