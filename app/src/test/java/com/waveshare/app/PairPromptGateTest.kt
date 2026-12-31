package com.waveshare.app

import com.waveshare.app.transfer.PairPromptGate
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
}
