package com.visionguia.domain.vision

class VisualResultFreshness {
    private var requestStartedAt: Long? = null
    private var invalidBeforeOrAt = Long.MIN_VALUE

    fun beginRequest(startedAt: Long) {
        requestStartedAt = startedAt
    }

    fun completeRequest() {
        requestStartedAt = null
    }

    fun cancel(at: Long) {
        requestStartedAt = null
        invalidBeforeOrAt = at
    }

    fun accepts(inferenceStartedAt: Long, requestPending: Boolean): Boolean {
        if (inferenceStartedAt <= invalidBeforeOrAt) return false
        val startedAt = requestStartedAt
        return !requestPending || startedAt != null && inferenceStartedAt > startedAt
    }
}
