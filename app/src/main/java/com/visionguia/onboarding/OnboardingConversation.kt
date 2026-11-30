package com.visionguia.onboarding

import java.text.Normalizer
import java.util.Locale

/**
 * Serializable state for the first-run conversation. The UI persists this value after every turn,
 * so killing the process never marks onboarding as complete prematurely.
 */
data class OnboardingSnapshot(
    val stage: OnboardingStage = OnboardingStage.EXPLAIN_MICROPHONE,
    val givenNames: String = "",
    val surnames: String = "",
    val voiceEnrollment: VoiceEnrollmentChoice = VoiceEnrollmentChoice.NOT_ASKED,
    val voiceVerification: VoiceVerificationOutcome = VoiceVerificationOutcome.NOT_RUN,
    val retryCount: Int = 0,
) {
    val fullName: String
        get() = listOf(givenNames, surnames).filter(String::isNotBlank).joinToString(" ")

    val preferredName: String
        get() = givenNames.substringBefore(' ').ifBlank { fullName.substringBefore(' ') }

    val isComplete: Boolean get() = stage == OnboardingStage.COMPLETE
}

enum class OnboardingStage {
    EXPLAIN_MICROPHONE,
    ASK_GIVEN_NAME,
    ASK_SURNAMES,
    CONFIRM_NAME,
    ASK_VOICE_CONSENT,
    RECORD_VOICE,
    VERIFY_VOICE,
    COMPLETE,
}

enum class VoiceEnrollmentChoice { NOT_ASKED, ACCEPTED, SKIPPED, ENROLLED }
enum class VoiceVerificationOutcome { NOT_RUN, MATCH, NO_MATCH, UNCERTAIN }

enum class OnboardingAction {
    NONE,
    REQUEST_MICROPHONE_PERMISSION,
    LISTEN,
    RECORD_VOICE_SAMPLE,
    VERIFY_VOICE_SAMPLE,
    OPEN_HOME,
}

data class OnboardingTurn(
    val snapshot: OnboardingSnapshot,
    val prompt: String,
    val action: OnboardingAction,
)

/** Pure dialogue reducer. Speech-to-text and TTS are deliberately separate concerns. */
class OnboardingConversation {
    fun resume(snapshot: OnboardingSnapshot): OnboardingTurn = when (snapshot.stage) {
        OnboardingStage.EXPLAIN_MICROPHONE -> OnboardingTurn(
            snapshot,
            "Para escucharte y registrar tu nombre, VisiónGuía necesita usar el micrófono. " +
                "El audio se procesa en este teléfono. A continuación Android te pedirá permiso.",
            OnboardingAction.REQUEST_MICROPHONE_PERMISSION,
        )
        OnboardingStage.ASK_GIVEN_NAME -> listen(snapshot, "Hola, soy VisiónGuía. ¿Cómo te llamas?")
        OnboardingStage.ASK_SURNAMES -> listen(snapshot, "Gracias, ${snapshot.givenNames}. ¿Cuáles son tus apellidos?")
        OnboardingStage.CONFIRM_NAME -> listen(snapshot, confirmationPrompt(snapshot))
        OnboardingStage.ASK_VOICE_CONSENT -> listen(snapshot, voiceConsentPrompt())
        OnboardingStage.RECORD_VOICE -> OnboardingTurn(
            snapshot,
            "Cuando oigas el tono, di una frase durante unos segundos. Conservaré solamente una " +
                "plantilla acústica privada para comparar quién habla; puedes borrarla o repetirla en Ajustes.",
            OnboardingAction.RECORD_VOICE_SAMPLE,
        )
        OnboardingStage.VERIFY_VOICE -> OnboardingTurn(
            snapshot,
            "La muestra quedó registrada. Ahora di una frase diferente para comprobarla sin reutilizar el audio anterior.",
            OnboardingAction.VERIFY_VOICE_SAMPLE,
        )
        OnboardingStage.COMPLETE -> OnboardingTurn(snapshot, "", OnboardingAction.OPEN_HOME)
    }

    fun onMicrophonePermission(snapshot: OnboardingSnapshot, granted: Boolean): OnboardingTurn {
        if (snapshot.stage != OnboardingStage.EXPLAIN_MICROPHONE) return resume(snapshot)
        return if (granted) {
            val next = snapshot.copy(stage = OnboardingStage.ASK_GIVEN_NAME, retryCount = 0)
            listen(next, "Hola, soy VisiónGuía. ¿Cómo te llamas?")
        } else {
            OnboardingTurn(
                snapshot,
                "Sin permiso de micrófono no puedo registrar el nombre por voz. Puedes concederlo para continuar.",
                OnboardingAction.REQUEST_MICROPHONE_PERMISSION,
            )
        }
    }

    fun onSpeech(snapshot: OnboardingSnapshot, transcript: String?): OnboardingTurn {
        val raw = transcript.orEmpty().trim()
        if (raw.isBlank()) return retry(snapshot, "No te escuché con claridad. Tómate tu tiempo y repítelo.")
        return when (snapshot.stage) {
            OnboardingStage.ASK_GIVEN_NAME -> acceptGivenName(snapshot, raw)
            OnboardingStage.ASK_SURNAMES -> acceptSurnames(snapshot, raw)
            OnboardingStage.CONFIRM_NAME -> confirmName(snapshot, raw)
            OnboardingStage.ASK_VOICE_CONSENT -> acceptVoiceConsent(snapshot, raw)
            else -> resume(snapshot)
        }
    }

    fun onVoiceEnrollment(snapshot: OnboardingSnapshot, successful: Boolean): OnboardingTurn {
        if (snapshot.stage != OnboardingStage.RECORD_VOICE) return resume(snapshot)
        return if (successful) {
            resume(
                snapshot.copy(
                    stage = OnboardingStage.VERIFY_VOICE,
                    voiceEnrollment = VoiceEnrollmentChoice.ENROLLED,
                    retryCount = 0,
                ),
            )
        } else {
            OnboardingTurn(
                snapshot.copy(retryCount = snapshot.retryCount + 1),
                "No obtuve suficiente voz limpia. Puedes intentarlo otra vez o decir omitir muestra.",
                OnboardingAction.RECORD_VOICE_SAMPLE,
            )
        }
    }

    fun onVoiceVerification(
        snapshot: OnboardingSnapshot,
        outcome: VoiceVerificationOutcome,
    ): OnboardingTurn {
        if (snapshot.stage != OnboardingStage.VERIFY_VOICE) return resume(snapshot)
        require(outcome != VoiceVerificationOutcome.NOT_RUN)
        val message = when (outcome) {
            VoiceVerificationOutcome.MATCH -> "La segunda muestra coincide con tu perfil de voz. Abriendo Inicio."
            VoiceVerificationOutcome.NO_MATCH -> "La segunda muestra no coincide. Podrás repetir el registro en Ajustes. Abriendo Inicio."
            VoiceVerificationOutcome.UNCERTAIN -> "No hubo evidencia suficiente para comparar. Podrás repetirlo en Ajustes. Abriendo Inicio."
            VoiceVerificationOutcome.NOT_RUN -> error("NOT_RUN is not a verification result")
        }
        val complete = snapshot.copy(
            stage = OnboardingStage.COMPLETE,
            voiceVerification = outcome,
            retryCount = 0,
        )
        return OnboardingTurn(complete, message, OnboardingAction.OPEN_HOME)
    }

    fun skipVoiceEnrollment(snapshot: OnboardingSnapshot): OnboardingTurn =
        finish(snapshot.copy(voiceEnrollment = VoiceEnrollmentChoice.SKIPPED))

    private fun acceptGivenName(snapshot: OnboardingSnapshot, raw: String): OnboardingTurn {
        val tokens = extractName(raw)
        if (tokens.isEmpty()) return retry(snapshot, "No pude reconocer tu nombre. Por favor, repítelo.")
        if (looksLikeCompleteName(raw, tokens)) {
            val (given, surnames) = splitCompleteName(tokens)
            val next = snapshot.copy(
                stage = OnboardingStage.CONFIRM_NAME,
                givenNames = titleName(given),
                surnames = titleName(surnames),
                retryCount = 0,
            )
            return listen(next, confirmationPrompt(next))
        }
        val next = snapshot.copy(
            stage = OnboardingStage.ASK_SURNAMES,
            givenNames = titleName(tokens.joinToString(" ")),
            surnames = "",
            retryCount = 0,
        )
        return listen(next, "Gracias, ${next.givenNames}. ¿Cuáles son tus apellidos?")
    }

    private fun acceptSurnames(snapshot: OnboardingSnapshot, raw: String): OnboardingTurn {
        val tokens = extractName(raw)
        if (tokens.isEmpty()) return retry(snapshot, "No pude reconocer tus apellidos. Repítelos cuando estés listo.")
        val next = if (looksLikeCompleteName(raw, tokens)) {
            val (given, surnames) = splitCompleteName(tokens)
            snapshot.copy(givenNames = titleName(given), surnames = titleName(surnames))
        } else {
            snapshot.copy(surnames = titleName(tokens.joinToString(" ")))
        }.copy(stage = OnboardingStage.CONFIRM_NAME, retryCount = 0)
        return listen(next, confirmationPrompt(next))
    }

    private fun confirmName(snapshot: OnboardingSnapshot, raw: String): OnboardingTurn {
        val normalized = normalize(raw)
        if (isAffirmative(normalized)) {
            val next = snapshot.copy(stage = OnboardingStage.ASK_VOICE_CONSENT, retryCount = 0)
            return listen(next, voiceConsentPrompt())
        }
        if (isNegative(normalized) || normalized.startsWith("corrige") || normalized.startsWith("correccion")) {
            val corrected = correctionText(raw)
            if (corrected.isNotBlank()) {
                val tokens = extractName(corrected)
                if (tokens.size >= 3) {
                    val (given, surnames) = splitCompleteName(tokens)
                    val next = snapshot.copy(
                        givenNames = titleName(given),
                        surnames = titleName(surnames),
                        retryCount = 0,
                    )
                    return listen(next, confirmationPrompt(next))
                }
            }
            val next = snapshot.copy(
                stage = OnboardingStage.ASK_GIVEN_NAME,
                givenNames = "",
                surnames = "",
                retryCount = 0,
            )
            return listen(next, "De acuerdo. Dime de nuevo tu nombre y apellidos completos.")
        }
        return retry(snapshot, "Responde sí para guardar ${snapshot.fullName}, o di no y corrígelo.")
    }

    private fun acceptVoiceConsent(snapshot: OnboardingSnapshot, raw: String): OnboardingTurn {
        val normalized = normalize(raw)
        return when {
            isAffirmative(normalized) -> {
                val next = snapshot.copy(
                    stage = OnboardingStage.RECORD_VOICE,
                    voiceEnrollment = VoiceEnrollmentChoice.ACCEPTED,
                    voiceVerification = VoiceVerificationOutcome.NOT_RUN,
                    retryCount = 0,
                )
                resume(next)
            }
            isNegative(normalized) || normalized.contains("omitir") || normalized.contains("ahora no") ->
                finish(snapshot.copy(voiceEnrollment = VoiceEnrollmentChoice.SKIPPED))
            else -> retry(snapshot, "Di sí para registrar la muestra o no para omitirla. Podrás cambiarlo en Ajustes.")
        }
    }

    private fun retry(snapshot: OnboardingSnapshot, prompt: String): OnboardingTurn =
        listen(snapshot.copy(retryCount = snapshot.retryCount + 1), prompt)

    private fun listen(snapshot: OnboardingSnapshot, prompt: String) =
        OnboardingTurn(snapshot, prompt, OnboardingAction.LISTEN)

    private fun finish(snapshot: OnboardingSnapshot): OnboardingTurn {
        val complete = snapshot.copy(stage = OnboardingStage.COMPLETE, retryCount = 0)
        return OnboardingTurn(complete, "Perfil guardado. Abriendo Inicio.", OnboardingAction.OPEN_HOME)
    }

    private fun confirmationPrompt(snapshot: OnboardingSnapshot) =
        "He entendido ${snapshot.fullName}. ¿Es correcto? Puedes decir sí o corregirme."

    private fun voiceConsentPrompt() =
        "Opcionalmente puedo registrar una muestra para comparar localmente quién habla. " +
            "Guardaré una plantilla acústica en el almacenamiento privado de la app. " +
            "Una duda sobre el hablante nunca bloqueará alertas ni SOS. ¿Aceptas?"

    private fun looksLikeCompleteName(raw: String, tokens: List<String>): Boolean {
        val normalized = normalize(raw)
        return tokens.size >= 3 && (
            normalized.contains("me llamo") ||
                normalized.startsWith("mi nombre es") ||
                normalized.startsWith("soy ") ||
                tokens.size >= 4
            )
    }

    private fun splitCompleteName(tokens: List<String>): Pair<String, String> {
        val surnameTokenCount = if (tokens.size >= 3) 2 else 1
        val split = (tokens.size - surnameTokenCount).coerceAtLeast(1)
        return tokens.take(split).joinToString(" ") to tokens.drop(split).joinToString(" ")
    }

    private fun extractName(raw: String): List<String> {
        var value = raw.trim()
        val prefixes = listOf(
            "me llamo", "mi nombre es", "yo soy", "soy", "mis apellidos son",
            "mis apellidos", "los apellidos son", "el nombre correcto es", "es",
        )
        val normalized = normalize(value)
        val prefix = prefixes.firstOrNull { normalized == it || normalized.startsWith("$it ") }
        if (prefix != null) {
            val normalizedPrefixWords = prefix.split(' ').size
            value = value.trim().split(Regex("\\s+")).drop(normalizedPrefixWords).joinToString(" ")
        }
        value = value.replace(Regex("^[,.:;\\-\\s]+|[,.:;!?\\-\\s]+$"), "")
        return value.split(Regex("\\s+"))
            .filter { it.matches(Regex("[\\p{L}'’-]+")) }
            .filterNot { normalize(it) in FILLER_WORDS }
            .take(8)
    }

    private fun correctionText(raw: String): String {
        val normalized = normalize(raw)
        val markers = listOf("no es ", "es ", "corrige a ", "correccion ", "quise decir ")
        val marker = markers.firstOrNull { normalized.contains(it) } ?: return ""
        val start = normalized.indexOf(marker) + marker.length
        val originalWords = raw.trim().split(Regex("\\s+"))
        val normalizedWordsBefore = normalized.substring(0, start).trim().split(Regex("\\s+")).size
        return originalWords.drop(normalizedWordsBefore).joinToString(" ").ifBlank {
            normalized.substring(start)
        }
    }

    private fun isAffirmative(value: String): Boolean = AFFIRMATIVE.any { value == it || value.startsWith("$it ") }
    private fun isNegative(value: String): Boolean = NEGATIVE.any { value == it || value.startsWith("$it ") }

    private fun titleName(value: String): String = value.trim().split(Regex("\\s+")).joinToString(" ") { word ->
        val lower = word.lowercase(SPANISH)
        if (lower in LOWERCASE_NAME_PARTS) lower
        else lower.replaceFirstChar { if (it.isLowerCase()) it.titlecase(SPANISH) else it.toString() }
    }

    private fun normalize(value: String): String = Normalizer.normalize(value, Normalizer.Form.NFD)
        .replace(Regex("\\p{Mn}+"), "")
        .lowercase(SPANISH)
        .replace(Regex("[^a-zñ' ]"), " ")
        .replace(Regex("\\s+"), " ")
        .trim()

    companion object {
        private val SPANISH = Locale.forLanguageTag("es")
        private val AFFIRMATIVE = setOf("si", "correcto", "asi es", "esta bien", "de acuerdo", "confirmo")
        private val NEGATIVE = setOf("no", "incorrecto", "eso no", "corrige", "correccion")
        private val FILLER_WORDS = setOf("eh", "em", "este", "pues")
        private val LOWERCASE_NAME_PARTS = setOf("de", "del", "la", "las", "los", "y")
    }
}
