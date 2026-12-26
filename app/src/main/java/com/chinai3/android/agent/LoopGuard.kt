package com.chinai3.android.agent

/**
 * Replaces the old hard step cap.
 *
 * A fixed "max 40 steps" limit is wrong in both directions: it cuts off
 * legitimately long tasks, and it lets a stuck agent burn 40 rounds of tokens
 * before anyone notices. The failure that actually matters is a LOOP — the same
 * tool called with the same arguments over and over because the screen never
 * changed. That is what this detects.
 *
 * Repetition is judged on a consecutive run, so a task that legitimately taps
 * the same button fifty times with a visible state change in between is fine.
 */
class LoopGuard(
    private val warnAt: Int = 3,
    private val abortAt: Int = 6,
) {
    enum class Decision { PROCEED, WARN, ABORT }

    private var lastSignature: String? = null
    private var repeats = 0

    /** Consecutive identical calls seen so far. Exposed for tests/diagnostics. */
    val consecutive: Int get() = repeats

    fun record(signature: String): Decision {
        repeats = if (signature == lastSignature) repeats + 1 else 1
        lastSignature = signature
        return when {
            repeats >= abortAt -> Decision.ABORT
            repeats >= warnAt -> Decision.WARN
            else -> Decision.PROCEED
        }
    }

    fun reset() {
        lastSignature = null
        repeats = 0
    }
}
