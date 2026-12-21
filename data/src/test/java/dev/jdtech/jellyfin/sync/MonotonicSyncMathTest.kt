package dev.jdtech.jellyfin.sync

import dev.jdtech.jellyfin.security.CrockfordPairingAlphabet
import java.security.MessageDigest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MonotonicSyncMathTest {

    @Test
    fun `ClockOffsetEstimator preserves 64-bit Long offsets beyond Int MAX_VALUE and selects min RTT`() {
        val estimator = ClockOffsetEstimator(windowSize = 8)
        val trueOffset = 4_300_000_000L // ~49.7 days > 2^31 ms

        // Noisy asymmetric sample (RTT = 120 ms)
        assertTrue(estimator.record(t1 = 1_000L, t2 = 1_000L + trueOffset + 100L, t3 = 1_000L + trueOffset + 102L, t4 = 1_122L))
        // Clean symmetric sample: 2 ms out + 2 ms host proc + 2 ms return -> delta = 4 ms, theta = trueOffset
        assertTrue(estimator.record(t1 = 2_000L, t2 = 2_000L + trueOffset + 2L, t3 = 2_000L + trueOffset + 4L, t4 = 2_006L))
        // Rejected sample with negative delta
        assertFalse(estimator.record(t1 = 3_000L, t2 = 3_000L, t3 = 3_500L, t4 = 3_100L))
        // Rejected sample exceeding maxDelayMs
        assertFalse(estimator.record(t1 = 4_000L, t2 = 4_000L, t3 = 4_000L, t4 = 7_500L))

        assertEquals(trueOffset, estimator.offsetMs())
        assertEquals(4L, estimator.minRttMs())
        assertTrue(estimator.hasEstimate())
    }

    @Test
    fun `CrockfordPairingAlphabet uses 30 unambiguous chars and derives deterministic 6-char codes`() {
        assertEquals(30, CrockfordPairingAlphabet.ALPHABET.length)
        val digest = MessageDigest.getInstance("SHA-256").digest("spatialfin-test".toByteArray())
        val code1 = CrockfordPairingAlphabet.deriveCode(digest, 6)
        val code2 = CrockfordPairingAlphabet.deriveCode(digest, 6)
        assertEquals(code1, code2)
        assertEquals(6, code1.length)
        assertEquals(code1, CrockfordPairingAlphabet.normalizeCode(CrockfordPairingAlphabet.formatCode(code1)))
        // Ambiguous glyphs rejected
        assertNull(CrockfordPairingAlphabet.normalizeCode("0O1ILU"))
    }
}
