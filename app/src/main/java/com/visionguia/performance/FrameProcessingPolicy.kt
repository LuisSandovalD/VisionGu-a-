package com.visionguia.performance

object FrameProcessingPolicy {
    fun intervalMs(
        readingMode: Boolean,
        environmentMode: Boolean,
        activeMode: Boolean,
        thermalStatus: Int,
    ): Long {
        val baseInterval = when {
            readingMode || environmentMode -> READING_INTERVAL_MS
            activeMode -> ACTIVE_INTERVAL_MS
            else -> IDLE_INTERVAL_MS
        }
        return when {
            thermalStatus >= THERMAL_STATUS_SEVERE -> maxOf(baseInterval, HOT_INTERVAL_MS)
            thermalStatus >= THERMAL_STATUS_MODERATE -> maxOf(baseInterval, WARM_INTERVAL_MS)
            else -> baseInterval
        }
    }

    private const val ACTIVE_INTERVAL_MS = 500L
    private const val IDLE_INTERVAL_MS = 1_500L
    private const val READING_INTERVAL_MS = 1_500L
    private const val WARM_INTERVAL_MS = 1_500L
    private const val HOT_INTERVAL_MS = 2_500L
    private const val THERMAL_STATUS_MODERATE = 2
    private const val THERMAL_STATUS_SEVERE = 3
}
