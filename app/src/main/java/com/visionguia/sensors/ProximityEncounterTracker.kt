package com.visionguia.sensors

import com.visionguia.core.model.DetectedObject
import java.text.Normalizer
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

data class ProximityEncounterEvent(
    val encounterId: Long,
    val level: ProximityAlertLevel,
    val distanceCm: Float,
    val objectLabel: String?,
    val phrase: String,
    val playTone: Boolean = true,
)

data class VisualObstacleObservation(
    val id: Long?,
    val label: String,
    val confidence: Float,
    val left: Float,
    val top: Float,
    val right: Float,
    val bottom: Float,
    val frameWidth: Float,
)

/**
 * Keeps obstacle context so an acknowledgement silences the complete encounter.
 * Brief visual losses are tolerated and ultrasonic-only mode rearms after a
 * sustained exit. Without visual evidence or an exit, two objects substituted at
 * the same distance cannot be distinguished; that is a physical prototype limit.
 */
class ProximityEncounterTracker(
    private val warningThresholdCm: Float = 100f,
    private val criticalThresholdCm: Float = 30f,
    private val exitThresholdCm: Float = 120f,
    private val sustainedExitMs: Long = 900L,
    private val visualFreshnessMs: Long = 1_500L,
    private val visualStableFrames: Int = 2,
) {
    init {
        require(criticalThresholdCm < warningThresholdCm)
        require(exitThresholdCm > warningThresholdCm)
        require(sustainedExitMs >= 0)
        require(visualStableFrames >= 1)
    }

    private data class VisualCandidate(
        val id: Long?,
        val label: String,
        val left: Float,
        val top: Float,
        val right: Float,
        val bottom: Float,
        val lastSeen: Long,
        val stableFrames: Int,
    )

    private data class Encounter(
        val id: Long,
        var visual: VisualCandidate?,
        var highestLevel: ProximityAlertLevel,
        var acknowledged: Boolean = false,
    )

    private var nextEncounterId = 1L
    private var visualCandidate: VisualCandidate? = null
    private var stableVisual: VisualCandidate? = null
    private var encounter: Encounter? = null
    private var outsideSince: Long? = null

    @Synchronized
    fun updateVision(detections: List<DetectedObject>, now: Long) {
        updateVisionObservations(
            detections.map {
                VisualObstacleObservation(
                    id = it.id,
                    label = it.label,
                    confidence = it.confidence,
                    left = it.boundingBox.left,
                    top = it.boundingBox.top,
                    right = it.boundingBox.right,
                    bottom = it.boundingBox.bottom,
                    frameWidth = it.frameWidth,
                )
            },
            now,
        )
    }

    @Synchronized
    fun updateVisionObservations(observations: List<VisualObstacleObservation>, now: Long) {
        val nearestFront = observations.asSequence()
            .filter { it.confidence >= .45f && isFront(it) }
            .maxByOrNull { (it.bottom - it.top) * (it.right - it.left) }

        if (nearestFront == null) {
            if (stableVisual != null && now - stableVisual!!.lastSeen > visualFreshnessMs) {
                stableVisual = null
                visualCandidate = null
            }
            return
        }

        val observed = VisualCandidate(
            id = nearestFront.id,
            label = nearestFront.label,
            left = nearestFront.left,
            top = nearestFront.top,
            right = nearestFront.right,
            bottom = nearestFront.bottom,
            lastSeen = now,
            stableFrames = 1,
        )
        val previous = visualCandidate
        visualCandidate = if (previous != null && sameVisualObject(previous, observed)) {
            observed.copy(id = previous.id ?: observed.id, stableFrames = previous.stableFrames + 1)
        } else {
            observed
        }
        if (visualCandidate!!.stableFrames >= visualStableFrames) stableVisual = visualCandidate
    }

    @Synchronized
    fun onDistance(distanceCm: Float, now: Long): ProximityEncounterEvent? {
        if (!distanceCm.isFinite() || distanceCm <= 0f) return null

        if (distanceCm > exitThresholdCm) {
            val since = outsideSince ?: now.also { outsideSince = it }
            if (now - since >= sustainedExitMs) endEncounter()
            return null
        }
        if (distanceCm > warningThresholdCm) return null
        outsideSince = null

        val visual = stableVisual?.takeIf { now - it.lastSeen <= visualFreshnessMs }
        val current = encounter
        if (current == null) return startEncounter(distanceCm, visual)

        if (visual != null) {
            val priorVisual = current.visual
            if (priorVisual == null) {
                // A generic alert already went out; enriching it later must not repeat it.
                current.visual = visual
            } else if (!sameVisualObject(priorVisual, visual)) {
                return startEncounter(distanceCm, visual)
            } else {
                current.visual = visual.copy(id = priorVisual.id ?: visual.id)
            }
        }

        val level = levelFor(distanceCm)
        val escalated = level == ProximityAlertLevel.CRITICAL && current.highestLevel != ProximityAlertLevel.CRITICAL
        if (escalated) {
            current.highestLevel = level
            if (!current.acknowledged) return eventFor(current, distanceCm)
        }
        return null
    }

    /** Call only while the active conversational context is a proximity alert. */
    @Synchronized
    fun acknowledge(utterance: String): Boolean {
        val current = encounter ?: return false
        if (!ProximityAcknowledgementMatcher.matches(utterance)) return false
        current.acknowledged = true
        return true
    }

    @Synchronized
    fun isCurrentEncounterAcknowledged(): Boolean = encounter?.acknowledged == true

    @Synchronized
    fun reset() {
        visualCandidate = null
        stableVisual = null
        endEncounter()
    }

    private fun startEncounter(distanceCm: Float, visual: VisualCandidate?): ProximityEncounterEvent {
        val created = Encounter(nextEncounterId++, visual, levelFor(distanceCm))
        encounter = created
        return eventFor(created, distanceCm)
    }

    private fun eventFor(encounter: Encounter, distanceCm: Float): ProximityEncounterEvent {
        val label = encounter.visual?.label?.takeIf { normalize(it) !in GENERIC_LABELS }
        val rounded = distanceCm.roundToInt()
        val proximity = if (encounter.highestLevel == ProximityAlertLevel.CRITICAL) "muy cerca" else "cerca"
        val phrase = if (label != null) {
            "Cuidado, tienes ${articleFor(label)} $label $proximity, a unos $rounded centímetros"
        } else {
            "Cuidado, hay un obstáculo $proximity, a unos $rounded centímetros"
        }
        return ProximityEncounterEvent(
            encounterId = encounter.id,
            level = encounter.highestLevel,
            distanceCm = distanceCm,
            objectLabel = label,
            phrase = phrase,
        )
    }

    private fun levelFor(distanceCm: Float): ProximityAlertLevel =
        if (distanceCm <= criticalThresholdCm) ProximityAlertLevel.CRITICAL else ProximityAlertLevel.WARNING

    private fun endEncounter() {
        encounter = null
        outsideSince = null
    }

    private fun isFront(item: VisualObstacleObservation): Boolean {
        val width = item.frameWidth.takeIf { it > 0f } ?: return true
        val center = (item.left + item.right) / 2f
        return center in (width * .2f)..(width * .8f)
    }

    private fun sameVisualObject(a: VisualCandidate, b: VisualCandidate): Boolean {
        if (normalize(a.label) != normalize(b.label)) return false
        if (a.id != null && b.id != null && a.id == b.id) return true
        return iou(a, b) >= SAME_OBJECT_IOU
    }

    private fun iou(a: VisualCandidate, b: VisualCandidate): Float {
        val intersection = max(0f, min(a.right, b.right) - max(a.left, b.left)) *
            max(0f, min(a.bottom, b.bottom) - max(a.top, b.top))
        val areaA = max(0f, a.right - a.left) * max(0f, a.bottom - a.top)
        val areaB = max(0f, b.right - b.left) * max(0f, b.bottom - b.top)
        return intersection / (areaA + areaB - intersection).coerceAtLeast(.001f)
    }

    private fun articleFor(label: String): String = if (normalize(label) in FEMININE_LABELS) "una" else "un"

    private fun normalize(text: String): String = Normalizer.normalize(text.lowercase(), Normalizer.Form.NFD)
        .replace("\\p{M}+".toRegex(), "")
        .replace("[^a-z0-9 ]".toRegex(), " ")
        .trim()

    private companion object {
        const val SAME_OBJECT_IOU = .25f
        val GENERIC_LABELS = setOf("objeto", "obstaculo", "desconocido")
        val FEMININE_LABELS = setOf("silla", "mesa", "persona", "bicicleta", "motocicleta", "cama", "planta")
    }
}

object ProximityAcknowledgementMatcher {
    private val accepted = listOf(
        Regex("\\besta bien\\b"),
        Regex("\\bya (lo )?se\\b"),
        Regex("\\b(si|claro) (ahi|aqui) quiero estar\\b"),
        Regex("\\bjusto (ahi|aqui) quiero estar\\b"),
        Regex("\\bquiero estar (ahi|aqui)\\b"),
        Regex("\\bentendido\\b"),
    )

    fun matches(text: String): Boolean {
        val normalized = Normalizer.normalize(text.lowercase(), Normalizer.Form.NFD)
            .replace("\\p{M}+".toRegex(), "")
            .replace("[^a-z0-9 ]".toRegex(), " ")
            .replace("\\s+".toRegex(), " ")
            .trim()
        // A bare "si" belongs to whichever dialogue is active and is never enough.
        if (normalized == "si") return false
        return accepted.any { it.containsMatchIn(normalized) }
    }
}
