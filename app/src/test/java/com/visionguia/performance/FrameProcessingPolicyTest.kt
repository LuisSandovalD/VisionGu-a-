package com.visionguia.performance

import org.junit.Assert.assertEquals
import org.junit.Test

class FrameProcessingPolicyTest {
    @Test fun activeDetectionRunsMoreFrequentlyWhileCool() {
        assertEquals(500L, FrameProcessingPolicy.intervalMs(false, false, true, THERMAL_NONE))
        assertEquals(1_500L, FrameProcessingPolicy.intervalMs(false, false, false, THERMAL_NONE))
    }

    @Test fun thermalThrottlingDoesNotPauseRequestedReadingOrEnvironmentAnalysis() {
        assertEquals(1_500L, FrameProcessingPolicy.intervalMs(true, false, false, THERMAL_MODERATE))
        assertEquals(2_500L, FrameProcessingPolicy.intervalMs(false, true, false, THERMAL_SEVERE))
    }

    @Test fun severeThermalStateReducesNonCriticalObjectDetectionFrequency() {
        assertEquals(2_500L, FrameProcessingPolicy.intervalMs(false, false, true, THERMAL_SEVERE))
    }

    private companion object {
        const val THERMAL_NONE = 0
        const val THERMAL_MODERATE = 2
        const val THERMAL_SEVERE = 3
    }
}
