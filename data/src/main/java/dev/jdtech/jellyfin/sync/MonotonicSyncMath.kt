package dev.jdtech.jellyfin.sync

/**
 * NTP-style monotonic clock-offset estimator shared by Split-A/V (`:fcast:session-ui`) and
 * Local Watch Together (`:localsync`).
 *
 * Fed four monotonic timestamps (`t1` requester send, `t2` responder receive, `t3` responder send,
 * `t4` requester receive); estimates `θ` such that `responder_monotonic ≈ requester_monotonic + θ`:
 *
 * ```
 * θ = ((t2 - t1) + (t3 - t4)) / 2          // clock offset (Long, handles > 2^31 ms uptime delta)
 * δ = (t4 - t1) - (t3 - t2)                // round-trip delay
 * ```
 *
 * Keeps the minimum-`δ` sample over a sliding window to reject asymmetric Wi-Fi latency spikes.
 */
class ClockOffsetEstimator(
    private val windowSize: Int = DEFAULT_WINDOW,
    private val maxDelayMs: Long = DEFAULT_MAX_DELAY_MS,
) {
    private data class Sample(val deltaMs: Long, val thetaMs: Long)

    private val recent = ArrayDeque<Sample>()

    /** Feed one four-timestamp set. Returns true if accepted. */
    fun record(t1: Long, t2: Long, t3: Long, t4: Long): Boolean {
        val delta = (t4 - t1) - (t3 - t2)
        if (delta < 0L || delta > maxDelayMs) return false
        val theta = ((t2 - t1) + (t3 - t4)) / 2
        recent.addLast(Sample(delta, theta))
        while (recent.size > windowSize) recent.removeFirst()
        return true
    }

    /** Best `θ` (ms) from the lowest-delay round trip in the window, or `null` if empty. */
    fun offsetMs(): Long? = recent.minByOrNull { it.deltaMs }?.thetaMs

    /** Lowest observed round-trip delay `δ` (ms) in the current window, or `null` if empty. */
    fun minRttMs(): Long? = recent.minByOrNull { it.deltaMs }?.deltaMs

    fun hasEstimate(): Boolean = recent.isNotEmpty()

    fun reset() = recent.clear()

    companion object {
        const val DEFAULT_WINDOW: Int = 8
        const val DEFAULT_MAX_DELAY_MS: Long = 2_000L
    }
}
