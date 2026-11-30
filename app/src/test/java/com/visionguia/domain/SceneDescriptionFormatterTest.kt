package com.visionguia.domain

import com.visionguia.domain.vision.SceneDescriptionFormatter
import com.visionguia.domain.vision.SceneObservation
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SceneDescriptionFormatterTest {
    private val formatter = SceneDescriptionFormatter()

    @Test fun describesObjectsWithDirectionAndProximity() {
        val result = formatter.describeObservations(listOf(
            SceneObservation(label = "persona", confidence = .92f, left = 105f, top = 20f, right = 220f, bottom = 300f),
            SceneObservation(label = "silla", confidence = .81f, left = 230f, top = 150f, right = 310f, bottom = 310f),
        ))
        assertTrue(result.contains("persona al frente muy cerca"))
        assertTrue(result.contains("silla a la derecha cerca"))
    }

    @Test fun reportsWhenNothingIsRecognized() {
        assertEquals("No he podido identificar objetos con claridad.", formatter.describeObservations(emptyList()))
    }

    @Test fun usesActualFrameDimensionsForPositionAndProximity() {
        val result = formatter.describeObservations(
            listOf(
                SceneObservation(
                    label = "laptop",
                    confidence = .82f,
                    left = 250f,
                    top = 180f,
                    right = 390f,
                    bottom = 380f,
                    frameWidth = 640f,
                    frameHeight = 640f,
                ),
            ),
        )
        assertEquals("Detecto laptop al frente", result)
    }

    @Test fun countsDifferentPeopleButSuppressesDuplicateBoxes() {
        val result = formatter.describeObservations(
            listOf(
                SceneObservation("persona", .96f, 10f, 20f, 90f, 300f),
                SceneObservation("persona", .88f, 12f, 22f, 91f, 299f), // duplicate of first
                SceneObservation("persona", .91f, 115f, 25f, 195f, 300f),
                SceneObservation("persona", .89f, 225f, 30f, 310f, 300f),
            ),
        )

        assertEquals("Veo tres personas", result)
        assertEquals(
            "personas:3",
            formatter.signatureObservations(
                listOf(
                    SceneObservation("persona", .96f, 10f, 20f, 90f, 300f),
                    SceneObservation("persona", .88f, 12f, 22f, 91f, 299f),
                    SceneObservation("persona", .91f, 115f, 25f, 195f, 300f),
                    SceneObservation("persona", .89f, 225f, 30f, 310f, 300f),
                ),
            ),
        )
    }
}
