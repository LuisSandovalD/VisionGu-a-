package com.visionguia.voice

import org.json.JSONObject
import kotlin.math.sqrt

data class SpeakerVectorObservation(
    val transcript: String,
    val vector: FloatArray,
    val frameCount: Int,
)

enum class SpeakerMatch { MATCH, NO_MATCH, UNCERTAIN }

data class SpeakerVerificationResult(
    val match: SpeakerMatch,
    val similarity: Float,
    val reason: String,
)

data class ParsedVoskResult(
    val text: String,
    val speakerVector: FloatArray?,
    val speakerFrames: Int,
) {
    fun speakerObservation(): SpeakerVectorObservation? = speakerVector?.let {
        SpeakerVectorObservation(text, it, speakerFrames)
    }
}

/** Parses transcription and Vosk x-vector independently from the same local recognition result. */
object VoskResultParser {
    fun parse(value: String?): ParsedVoskResult? = value?.let {
        runCatching {
            val json = JSONObject(it)
            val text = json.optString("text").ifBlank { json.optString("partial") }
            val array = json.optJSONArray("spk")
            val vector = array?.takeIf { candidate -> candidate.length() in MIN_VECTOR_SIZE..MAX_VECTOR_SIZE }
                ?.let { candidate -> FloatArray(candidate.length()) { index -> candidate.getDouble(index).toFloat() } }
            ParsedVoskResult(text, vector, json.optInt("spk_frames", 0))
        }.getOrNull()
    }

    private const val MIN_VECTOR_SIZE = 32
    private const val MAX_VECTOR_SIZE = 512
}

/**
 * Compares normalized Vosk x-vectors. The uncertainty band is intentional: this is speaker
 * recognition for personalization, not authentication, and must never gate proximity or SOS.
 */
class LocalSpeakerVerifier {
    fun prepareEnrollment(observation: SpeakerVectorObservation): SpeakerTemplateResult {
        val problem = evidenceProblem(observation)
        if (problem != null) return SpeakerTemplateResult(null, problem)
        return SpeakerTemplateResult(
            SpeakerTemplate(
                algorithmVersion = ALGORITHM_VERSION,
                vector = normalize(observation.vector),
                enrollmentFrames = observation.frameCount,
            ),
            null,
        )
    }

    fun verify(template: SpeakerTemplate, observation: SpeakerVectorObservation): SpeakerVerificationResult {
        val problem = evidenceProblem(observation)
        if (problem != null) return uncertain(problem)
        if (template.algorithmVersion != ALGORITHM_VERSION || template.vector.size != observation.vector.size) {
            return uncertain("La muestra registrada debe repetirse con el modelo actual")
        }
        val normalized = normalize(observation.vector)
        val similarity = cosine(template.vector, normalized).coerceIn(-1f, 1f)
        return when {
            similarity >= MATCH_SIMILARITY -> SpeakerVerificationResult(
                SpeakerMatch.MATCH,
                similarity,
                "La voz es compatible con el perfil local",
            )
            similarity <= NO_MATCH_SIMILARITY -> SpeakerVerificationResult(
                SpeakerMatch.NO_MATCH,
                similarity,
                "La voz no es compatible con el perfil local",
            )
            else -> uncertain("La comparación está cerca del umbral; se necesita otra frase", similarity)
        }
    }

    private fun evidenceProblem(observation: SpeakerVectorObservation): String? = when {
        observation.frameCount < MIN_SPEAKER_FRAMES -> "No hay suficiente voz limpia para comparar"
        observation.vector.size !in 32..512 -> "El vector de hablante no es válido"
        observation.vector.any { !it.isFinite() } -> "El vector de hablante contiene datos no válidos"
        observation.vector.sumOf { (it * it).toDouble() } < 1e-8 -> "El vector de hablante está vacío"
        else -> null
    }

    private fun normalize(vector: FloatArray): FloatArray {
        val norm = sqrt(vector.sumOf { (it * it).toDouble() }).toFloat().coerceAtLeast(1e-8f)
        return FloatArray(vector.size) { vector[it] / norm }
    }

    private fun cosine(first: FloatArray, second: FloatArray): Float {
        var dot = 0f
        for (index in first.indices) dot += first[index] * second[index]
        return dot
    }

    private fun uncertain(reason: String, similarity: Float = 0f) =
        SpeakerVerificationResult(SpeakerMatch.UNCERTAIN, similarity, reason)

    companion object {
        const val ALGORITHM_VERSION = 1
        const val MIN_SPEAKER_FRAMES = 80
        const val MATCH_SIMILARITY = .72f
        const val NO_MATCH_SIMILARITY = .52f
    }
}

data class SpeakerTemplate(
    val algorithmVersion: Int,
    val vector: FloatArray,
    val enrollmentFrames: Int,
)

data class SpeakerTemplateResult(val template: SpeakerTemplate?, val problem: String?)
