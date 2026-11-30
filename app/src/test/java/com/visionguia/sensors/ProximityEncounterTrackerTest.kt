package com.visionguia.sensors

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ProximityEncounterTrackerTest {
    @Test
    fun chairAlertAcknowledgementSilencesSameChairAndNewChairAlertsAgain() {
        val tracker = ProximityEncounterTracker()
        tracker.see(chair(id = 1, left = 100f, right = 210f), 0L)
        tracker.see(chair(id = 1, left = 102f, right = 212f), 100L)

        val first = tracker.onDistance(14.6f, 110L)!!
        assertEquals("silla", first.objectLabel)
        assertEquals(
            "Cuidado, tienes una silla muy cerca, a unos 15 centímetros",
            first.phrase,
        )
        assertTrue(first.playTone)
        assertTrue(tracker.acknowledge("está bien"))
        assertTrue(tracker.isCurrentEncounterAcknowledged())
        assertNull(tracker.onDistance(14.4f, 200L))

        tracker.see(chair(id = 2, left = 180f, right = 300f), 300L)
        tracker.see(chair(id = 2, left = 182f, right = 302f), 400L)
        val second = tracker.onDistance(15f, 410L)!!
        assertNotEquals(first.encounterId, second.encounterId)
        assertEquals("silla", second.objectLabel)
    }

    @Test
    fun ultrasonicOnlyNeedsSustainedExitBeforeRearming() {
        val tracker = ProximityEncounterTracker(sustainedExitMs = 900L)
        val first = tracker.onDistance(20f, 0L)!!
        assertNull(tracker.onDistance(130f, 100L))
        assertNull(tracker.onDistance(20f, 500L))

        assertNull(tracker.onDistance(130f, 1_000L))
        assertNull(tracker.onDistance(130f, 1_900L))
        val reentry = tracker.onDistance(20f, 2_000L)!!
        assertNotEquals(first.encounterId, reentry.encounterId)
    }

    @Test
    fun acknowledgementRequiresNaturalContextualPhrase() {
        val tracker = ProximityEncounterTracker()
        tracker.onDistance(50f, 0L)

        assertFalse(tracker.acknowledge("sí"))
        assertTrue(tracker.acknowledge("sí, ahí quiero estar"))
        assertTrue(ProximityAcknowledgementMatcher.matches("Ya sé"))
        assertTrue(ProximityAcknowledgementMatcher.matches("justo ahí quiero estar"))
        assertFalse(ProximityAcknowledgementMatcher.matches("confirmo el SOS"))
    }

    private fun ProximityEncounterTracker.see(observation: VisualObstacleObservation, now: Long) {
        updateVisionObservations(listOf(observation), now)
    }

    private fun chair(id: Long, left: Float, right: Float) = VisualObstacleObservation(
        id = id,
        label = "silla",
        confidence = .9f,
        left = left,
        top = 80f,
        right = right,
        bottom = 310f,
        frameWidth = 320f,
    )
}
