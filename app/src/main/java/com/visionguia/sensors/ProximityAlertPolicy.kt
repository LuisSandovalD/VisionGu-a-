package com.visionguia.sensors

enum class ProximityAlertLevel {
    WARNING,
    CRITICAL,
}

class ProximityAlertPolicy(private val cooldownMs: Long = 8_000L) {
    private var lastAnnouncedLevel: ProximityAlertLevel? = null
    private var lastAnnouncedAt = 0L

    fun evaluate(distanceCm: Float, now: Long): ProximityAlertLevel? {
        if (!distanceCm.isFinite() || distanceCm <= 0f) return null
        if (distanceCm > 100f) {
            lastAnnouncedLevel = null
            lastAnnouncedAt = 0L
            return null
        }

        val level = if (distanceCm <= 30f) ProximityAlertLevel.CRITICAL else ProximityAlertLevel.WARNING
        val escalated = level == ProximityAlertLevel.CRITICAL && lastAnnouncedLevel != ProximityAlertLevel.CRITICAL
        val cooldownElapsed = lastAnnouncedLevel == null || now - lastAnnouncedAt >= cooldownMs
        if (!escalated && !cooldownElapsed) return null

        lastAnnouncedLevel = level
        lastAnnouncedAt = now
        return level
    }
}
