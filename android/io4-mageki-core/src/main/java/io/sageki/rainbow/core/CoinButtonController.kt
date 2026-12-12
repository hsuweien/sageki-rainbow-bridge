package io.sageki.rainbow.core

/**
 * Coordinates physical SERVICE and COIN buttons so:
 * - Physical SERVICE always acts as Mageki Service.
 * - When longPressScanEnabled is true (20-digit Aime code configured):
 *     - Short press COIN (< longPressMs) emits an 80ms Service/credit pulse on release.
 *     - Long press COIN (>= longPressMs) emits an Aime Scan hold (held >= minScanMs) without firing a credit pulse.
 * - When longPressScanEnabled is false:
 *     - COIN acts directly as a Mageki Service/credit button.
 */
class CoinButtonController(
    val longPressScanEnabled: Boolean,
    val longPressMs: Long = DEFAULT_LONG_PRESS_MS,
    val shortPulseMs: Long = DEFAULT_SHORT_PULSE_MS,
    val minScanMs: Long = DEFAULT_MIN_SCAN_MS,
) {
    data class Output(
        val serviceChanged: Boolean,
        val serviceActive: Boolean,
        val scanChanged: Boolean,
        val scanActive: Boolean,
        val scheduleWakeupAfterMs: Long? = null,
    )

    private var coinDown = false
    private var coinDownAtMs = 0L
    private var coinLongTriggered = false
    private var physicalServiceDown = false
    private var shortPulseUntilMs = 0L
    private var manualScanUntilMs = 0L
    private var lastServiceActive = false
    private var lastScanActive = false

    fun reset() {
        coinDown = false
        coinDownAtMs = 0L
        coinLongTriggered = false
        physicalServiceDown = false
        shortPulseUntilMs = 0L
        manualScanUntilMs = 0L
        lastServiceActive = false
        lastScanActive = false
    }

    fun triggerManualScan(nowMs: Long, durationMs: Long): Output {
        val target = nowMs + durationMs
        if (target > manualScanUntilMs) {
            manualScanUntilMs = target
        }
        return computeOutput(nowMs)
    }

    fun update(nowMs: Long, physicalService: Boolean, coinDown: Boolean): Output {
        physicalServiceDown = physicalService
        if (!longPressScanEnabled) {
            this.coinDown = coinDown
            coinLongTriggered = false
            return computeOutput(nowMs)
        }

        if (coinDown && !this.coinDown) {
            this.coinDown = true
            coinDownAtMs = nowMs
            coinLongTriggered = false
        }
        if (this.coinDown && !coinLongTriggered && (nowMs - coinDownAtMs) >= longPressMs) {
            coinLongTriggered = true
            val minUntil = nowMs + minScanMs
            if (minUntil > manualScanUntilMs) {
                manualScanUntilMs = minUntil
            }
        }
        if (!coinDown && this.coinDown) {
            this.coinDown = false
            if (!coinLongTriggered) {
                val pulseUntil = nowMs + shortPulseMs
                if (pulseUntil > shortPulseUntilMs) {
                    shortPulseUntilMs = pulseUntil
                }
            }
            coinLongTriggered = false
        }
        return computeOutput(nowMs)
    }

    fun tick(nowMs: Long): Output = update(nowMs, physicalServiceDown, coinDown)

    private fun computeOutput(nowMs: Long): Output {
        val serviceActive = if (longPressScanEnabled) {
            physicalServiceDown || (nowMs < shortPulseUntilMs)
        } else {
            physicalServiceDown || coinDown
        }
        val scanActive = if (longPressScanEnabled) {
            (coinDown && coinLongTriggered) || (nowMs < manualScanUntilMs)
        } else {
            nowMs < manualScanUntilMs
        }

        val serviceChanged = serviceActive != lastServiceActive
        val scanChanged = scanActive != lastScanActive
        lastServiceActive = serviceActive
        lastScanActive = scanActive

        var nextWakeupAt = Long.MAX_VALUE
        if (longPressScanEnabled && shortPulseUntilMs > nowMs) {
            nextWakeupAt = minOf(nextWakeupAt, shortPulseUntilMs)
        }
        if (manualScanUntilMs > nowMs) {
            nextWakeupAt = minOf(nextWakeupAt, manualScanUntilMs)
        } else if (longPressScanEnabled && coinDown && !coinLongTriggered) {
            nextWakeupAt = minOf(nextWakeupAt, coinDownAtMs + longPressMs)
        }

        val wakeupDelay = if (nextWakeupAt != Long.MAX_VALUE) {
            (nextWakeupAt - nowMs).coerceAtLeast(1L) + 15L
        } else {
            null
        }

        return Output(
            serviceChanged = serviceChanged,
            serviceActive = serviceActive,
            scanChanged = scanChanged,
            scanActive = scanActive,
            scheduleWakeupAfterMs = wakeupDelay,
        )
    }

    companion object {
        const val DEFAULT_LONG_PRESS_MS = 500L
        const val DEFAULT_SHORT_PULSE_MS = 80L
        const val DEFAULT_MIN_SCAN_MS = 1000L
    }
}
