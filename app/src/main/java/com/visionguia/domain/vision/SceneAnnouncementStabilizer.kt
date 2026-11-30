package com.visionguia.domain.vision

import com.visionguia.core.model.DetectedObject
import java.text.Normalizer
import kotlin.math.max
import kotlin.math.min

/** Turns frame-by-frame observations into announcements that do not change mid-sentence. */
class SceneAnnouncementStabilizer(
    private val stableFrames: Int = 3,
    private val windowSize: Int = 5,
    private val clearFrames: Int = 2,
) {
    init {
        require(stableFrames >= 2)
        require(windowSize >= stableFrames)
        require(clearFrames >= 1)
    }

    private data class Candidate(val signature: String, val text: String)

    private val candidates = ArrayDeque<Candidate>()
    private val personCounts = ArrayDeque<Int>()
    private var emptyFrames = 0
    private var lastEmittedSignature: String? = null

    @Synchronized
    fun observe(items: List<DetectedObject>, formatter: SceneDescriptionFormatter): SceneAnnouncement? {
        val people = distinctPeople(items)
        if (people > 0) return observePersonCount(people)

        val signature = formatter.signature(items)
        if (signature.isBlank()) {
            observeEmptyFrame()
            return null
        }
        personCounts.clear()
        emptyFrames = 0
        return observeCandidate(Candidate("scene:$signature", formatter.describe(items)))
    }

    /** Public to test detector sequences without Android camera fixtures. */
    @Synchronized
    fun observePersonCount(count: Int): SceneAnnouncement? {
        require(count >= 0)
        if (count == 0) {
            observeEmptyFrame()
            return null
        }

        emptyFrames = 0
        personCounts.addLast(count)
        while (personCounts.size > windowSize) personCounts.removeFirst()

        val exact = personCounts.size >= stableFrames &&
            personCounts.takeLast(stableFrames).all { it == count }
        val candidate = when {
            exact -> Candidate("people:$count", exactPeopleText(count))
            personCounts.size == windowSize && personCounts.count { it >= 2 } >= stableFrames ->
                Candidate("people:several", "Veo varias personas")
            else -> return null
        }
        candidates.clear()
        return emitIfChanged(candidate)
    }

    @Synchronized
    fun reset() {
        candidates.clear()
        personCounts.clear()
        emptyFrames = 0
        lastEmittedSignature = null
    }

    private fun observeCandidate(candidate: Candidate): SceneAnnouncement? {
        candidates.addLast(candidate)
        while (candidates.size > stableFrames) candidates.removeFirst()
        if (candidates.size < stableFrames || candidates.any { it.signature != candidate.signature }) return null
        return emitIfChanged(candidate)
    }

    private fun emitIfChanged(candidate: Candidate): SceneAnnouncement? {
        if (candidate.signature == lastEmittedSignature) return null
        lastEmittedSignature = candidate.signature
        return SceneAnnouncement(candidate.signature, candidate.text)
    }

    private fun observeEmptyFrame() {
        candidates.clear()
        personCounts.clear()
        emptyFrames++
        if (emptyFrames >= clearFrames) lastEmittedSignature = null
    }

    private fun distinctPeople(items: List<DetectedObject>): Int {
        val people = items.filter { normalize(it.label) in PERSON_LABELS && it.confidence >= .45f }
            .sortedByDescending { it.confidence }
        val accepted = mutableListOf<DetectedObject>()
        for (candidate in people) {
            val duplicate = accepted.any { selected ->
                (candidate.id != null && candidate.id == selected.id) || iou(candidate, selected) >= DUPLICATE_IOU
            }
            if (!duplicate) accepted += candidate
        }
        return accepted.size
    }

    private fun iou(a: DetectedObject, b: DetectedObject): Float {
        val intersection = max(0f, min(a.boundingBox.right, b.boundingBox.right) - max(a.boundingBox.left, b.boundingBox.left)) *
            max(0f, min(a.boundingBox.bottom, b.boundingBox.bottom) - max(a.boundingBox.top, b.boundingBox.top))
        val union = a.boundingBox.width() * a.boundingBox.height() + b.boundingBox.width() * b.boundingBox.height() - intersection
        return intersection / union.coerceAtLeast(.001f)
    }

    private fun normalize(text: String): String = Normalizer.normalize(text.lowercase(), Normalizer.Form.NFD)
        .replace("\\p{M}+".toRegex(), "")

    private fun exactPeopleText(count: Int): String = when (count) {
        1 -> "Veo una persona"
        2 -> "Veo dos personas"
        3 -> "Veo tres personas"
        4 -> "Veo cuatro personas"
        5 -> "Veo cinco personas"
        6 -> "Veo seis personas"
        else -> "Veo $count personas"
    }

    private companion object {
        val PERSON_LABELS = setOf("persona", "person")
        const val DUPLICATE_IOU = .55f
    }
}

data class SceneAnnouncement(val signature: String, val text: String)
