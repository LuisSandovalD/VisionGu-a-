package com.visionguia.domain.vision

import com.visionguia.core.model.DetectedObject
import com.visionguia.core.model.Direction
import java.text.Normalizer
import kotlin.math.max
import kotlin.math.min

data class SceneObservation(
    val label: String,
    val confidence: Float,
    val left: Float,
    val top: Float,
    val right: Float,
    val bottom: Float,
    val frameWidth: Float = 320f,
    val frameHeight: Float = 320f,
) {
    val height: Float get() = bottom - top
    val centerX: Float get() = (left + right) / 2f
}

class SceneDescriptionFormatter {
    private val spatial = SpatialAnalyzer()

    fun describe(items: List<DetectedObject>, maximum: Int = 4): String = describeObservations(
        items.map {
            SceneObservation(
                it.label, it.confidence, it.boundingBox.left, it.boundingBox.top,
                it.boundingBox.right, it.boundingBox.bottom, it.frameWidth, it.frameHeight,
            )
        },
        maximum,
    )

    fun describeObservations(items: List<SceneObservation>, maximum: Int = 4): String {
        val relevant = suppressDuplicateBoxes(items)
            .filter { it.confidence >= 0.45f }
            .sortedWith(compareByDescending<SceneObservation> { it.height }.thenByDescending { it.confidence })
        if (relevant.isEmpty()) return "No he podido identificar objetos con claridad."

        val people = relevant.filter { isPerson(it.label) }
        val otherItems = relevant.filterNot { isPerson(it.label) }
            .distinctBy { it.label to spatial.analyzeCenter(it.centerX, it.frameWidth).direction }
        val parts = buildList {
            if (people.size == 1) add(describeItem(people.first(), article = "una "))
            else if (people.size > 1) add("${spanishNumber(people.size)} personas")
            addAll(otherItems.map { describeItem(it) })
        }.take(maximum)
        val spoken = if (parts.size == 1) parts.first() else parts.dropLast(1).joinToString(", ") + " y " + parts.last()
        return "${if (people.isNotEmpty()) "Veo" else "Detecto"} $spoken"
    }

    private fun describeItem(item: SceneObservation, article: String = ""): String {
            val direction = when (spatial.analyzeCenter(item.centerX, item.frameWidth).direction) {
                Direction.LEFT -> "a la izquierda"
                Direction.FRONT -> "al frente"
                Direction.RIGHT -> "a la derecha"
            }
            val heightRatio = item.height / item.frameHeight
            val proximity = when {
                heightRatio >= 0.65f -> " muy cerca"
                heightRatio >= 0.38f -> " cerca"
                else -> ""
            }
        return "$article${item.label} $direction$proximity"
    }

    fun signature(items: List<DetectedObject>): String = signatureObservations(
        items.map {
            SceneObservation(
                it.label, it.confidence, it.boundingBox.left, it.boundingBox.top,
                it.boundingBox.right, it.boundingBox.bottom, it.frameWidth, it.frameHeight,
            )
        },
    )

    fun signatureObservations(items: List<SceneObservation>): String {
        val relevant = suppressDuplicateBoxes(items).filter { it.confidence >= 0.45f }
        val people = relevant.count { isPerson(it.label) }
        val others = relevant.filterNot { isPerson(it.label) }
            .sortedByDescending { it.height }
            .distinctBy { it.label to spatial.analyzeCenter(it.centerX, it.frameWidth).direction }
            .take(if (people > 0) 3 else 4)
            .map { "${it.label}:${spatial.analyzeCenter(it.centerX, it.frameWidth).direction}" }
        return buildList {
            if (people > 0) add("personas:$people")
            addAll(others)
        }.joinToString("|")
    }

    private fun suppressDuplicateBoxes(items: List<SceneObservation>): List<SceneObservation> {
        val accepted = mutableListOf<SceneObservation>()
        items.sortedByDescending { it.confidence }.forEach { candidate ->
            if (accepted.none { normalize(it.label) == normalize(candidate.label) && iou(it, candidate) >= .55f }) {
                accepted += candidate
            }
        }
        return accepted
    }

    private fun iou(a: SceneObservation, b: SceneObservation): Float {
        val intersection = max(0f, min(a.right, b.right) - max(a.left, b.left)) *
            max(0f, min(a.bottom, b.bottom) - max(a.top, b.top))
        val areaA = max(0f, a.right - a.left) * max(0f, a.bottom - a.top)
        val areaB = max(0f, b.right - b.left) * max(0f, b.bottom - b.top)
        return intersection / (areaA + areaB - intersection).coerceAtLeast(.001f)
    }

    private fun isPerson(label: String): Boolean = normalize(label) in setOf("persona", "person")

    private fun normalize(text: String): String = Normalizer.normalize(text.lowercase(), Normalizer.Form.NFD)
        .replace("\\p{M}+".toRegex(), "")

    private fun spanishNumber(value: Int): String = when (value) {
        2 -> "dos"
        3 -> "tres"
        4 -> "cuatro"
        5 -> "cinco"
        6 -> "seis"
        else -> value.toString()
    }
}
