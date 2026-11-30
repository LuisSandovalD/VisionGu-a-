package com.visionguia.vision

import android.graphics.RectF
import com.visionguia.core.model.DetectedObject
import kotlin.math.max
import kotlin.math.min

class ObjectTracker(
    private val maxAgeMs: Long = 1_500,
    private val matchIou: Float = .3f,
    private val duplicateIou: Float = .65f,
) {
    private data class Track(val id: Long, val label: String, val box: RectF, val lastSeen: Long)
    private val tracks = mutableListOf<Track>()
    private var nextId = 1L

    @Synchronized
    fun update(detections: List<DetectedObject>, now: Long): List<DetectedObject> {
        tracks.removeAll { now - it.lastSeen > maxAgeMs }
        val previous = tracks.toList()
        val usedTrackIds = mutableSetOf<Long>()
        val accepted = mutableListOf<Pair<Int, DetectedObject>>()

        // A second defensive NMS avoids counting duplicate boxes if a model export
        // bypasses, or slightly disagrees with, detector-level NMS.
        detections.withIndex().sortedByDescending { it.value.confidence }.forEach { indexed ->
            val duplicate = accepted.any { (_, selected) ->
                selected.label == indexed.value.label &&
                    iou(selected.boundingBox, indexed.value.boundingBox) >= duplicateIou
            }
            if (!duplicate) accepted += indexed.index to indexed.value
        }

        val results = accepted.map { (originalIndex, detection) ->
            val match = previous.asSequence()
                .filter { it.id !in usedTrackIds && it.label == detection.label }
                .map { it to iou(it.box, detection.boundingBox) }
                .filter { it.second >= matchIou }
                .maxByOrNull { it.second }
                ?.first
            val id = match?.id ?: nextId++
            usedTrackIds += id
            originalIndex to detection.copy(id = id)
        }

        tracks.removeAll { it.id in usedTrackIds }
        results.forEach { (_, detection) ->
            tracks += Track(detection.id!!, detection.label, RectF(detection.boundingBox), now)
        }
        return results.sortedBy { it.first }.map { it.second }
    }
    private fun iou(a: RectF, b: RectF): Float {
        val area = max(0f, min(a.right, b.right) - max(a.left, b.left)) * max(0f, min(a.bottom, b.bottom) - max(a.top, b.top))
        return area / (a.width() * a.height() + b.width() * b.height() - area).coerceAtLeast(.001f)
    }
}
