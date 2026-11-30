package com.visionguia.domain

import com.visionguia.domain.vision.SceneAnnouncementStabilizer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SceneAnnouncementStabilizerTest {
    @Test
    fun fluctuatingPersonCountProducesOneStableCompletePhrase() {
        val stabilizer = SceneAnnouncementStabilizer()

        assertNull(stabilizer.observePersonCount(1))
        assertNull(stabilizer.observePersonCount(2))
        assertNull(stabilizer.observePersonCount(3))
        assertNull(stabilizer.observePersonCount(3))
        assertEquals("Veo tres personas", stabilizer.observePersonCount(3)?.text)
        assertNull(stabilizer.observePersonCount(3))
    }

    @Test
    fun uncertainPluralUsesSeveralPeopleAndCanLaterBecomeExact() {
        val stabilizer = SceneAnnouncementStabilizer(stableFrames = 3, windowSize = 5)

        listOf(2, 3, 2, 3).forEach { assertNull(stabilizer.observePersonCount(it)) }
        assertEquals("Veo varias personas", stabilizer.observePersonCount(2)?.text)
        assertNull(stabilizer.observePersonCount(4))
        assertNull(stabilizer.observePersonCount(4))
        assertEquals("Veo cuatro personas", stabilizer.observePersonCount(4)?.text)
    }

    @Test
    fun sustainedEmptySceneRearmsSameAnnouncement() {
        val stabilizer = SceneAnnouncementStabilizer()
        repeat(2) { assertNull(stabilizer.observePersonCount(2)) }
        assertEquals("Veo dos personas", stabilizer.observePersonCount(2)?.text)

        assertNull(stabilizer.observePersonCount(0))
        assertNull(stabilizer.observePersonCount(0))
        repeat(2) { assertNull(stabilizer.observePersonCount(2)) }
        assertEquals("Veo dos personas", stabilizer.observePersonCount(2)?.text)
    }
}
