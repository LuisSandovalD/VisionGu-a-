package com.visionguia.domain

import com.visionguia.domain.vision.VisualResultFreshness
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VisualResultFreshnessTest {
    @Test fun pendingRequestsAcceptOnlyInferenceStartedAfterTheRequest() {
        val freshness = VisualResultFreshness()
        freshness.beginRequest(100L)

        assertFalse(freshness.accepts(99L, requestPending = true))
        assertFalse(freshness.accepts(100L, requestPending = true))
        assertTrue(freshness.accepts(101L, requestPending = true))
    }

    @Test fun cancelledRequestsRejectInFlightResultsButAllowLaterFrames() {
        val freshness = VisualResultFreshness()
        freshness.beginRequest(100L)
        freshness.cancel(200L)

        assertFalse(freshness.accepts(150L, requestPending = false))
        assertFalse(freshness.accepts(200L, requestPending = false))
        assertTrue(freshness.accepts(201L, requestPending = false))
    }
}
