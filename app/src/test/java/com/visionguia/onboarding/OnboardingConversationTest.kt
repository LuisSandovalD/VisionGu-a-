package com.visionguia.onboarding

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class OnboardingConversationTest {
    private val conversation = OnboardingConversation()

    @Test
    fun `fresh install requests official microphone permission before asking name`() {
        val initial = conversation.resume(OnboardingSnapshot())

        assertEquals(OnboardingAction.REQUEST_MICROPHONE_PERMISSION, initial.action)
        assertTrue(initial.prompt.contains("Android"))

        val permitted = conversation.onMicrophonePermission(initial.snapshot, true)
        assertEquals(OnboardingStage.ASK_GIVEN_NAME, permitted.snapshot.stage)
        assertEquals(OnboardingAction.LISTEN, permitted.action)
        assertTrue(permitted.prompt.contains("¿Cómo te llamas?"))
    }

    @Test
    fun `single given name asks for surnames then confirms`() {
        val askingName = conversation.onMicrophonePermission(OnboardingSnapshot(), true).snapshot
        val name = conversation.onSpeech(askingName, "Luis")

        assertEquals(OnboardingStage.ASK_SURNAMES, name.snapshot.stage)
        assertEquals("Luis", name.snapshot.givenNames)

        val surname = conversation.onSpeech(name.snapshot, "Sandoval Carbonel")
        assertEquals(OnboardingStage.CONFIRM_NAME, surname.snapshot.stage)
        assertEquals("Luis Sandoval Carbonel", surname.snapshot.fullName)
    }

    @Test
    fun `complete natural introduction recognizes compound name and two surnames`() {
        val askingName = conversation.onMicrophonePermission(OnboardingSnapshot(), true).snapshot
        val result = conversation.onSpeech(askingName, "Me llamo Luis Enrique Sandoval Carbonel")

        assertEquals(OnboardingStage.CONFIRM_NAME, result.snapshot.stage)
        assertEquals("Luis Enrique", result.snapshot.givenNames)
        assertEquals("Sandoval Carbonel", result.snapshot.surnames)
        assertTrue(result.prompt.contains("Luis Enrique Sandoval Carbonel"))
    }

    @Test
    fun `correction replaces the complete name before consent`() {
        val wrong = OnboardingSnapshot(
            stage = OnboardingStage.CONFIRM_NAME,
            givenNames = "Luis",
            surnames = "Sandoval Carbón",
        )
        val corrected = conversation.onSpeech(wrong, "No, es Luis Enrique Sandoval Carbonel")

        assertEquals(OnboardingStage.CONFIRM_NAME, corrected.snapshot.stage)
        assertEquals("Luis Enrique Sandoval Carbonel", corrected.snapshot.fullName)

        val confirmed = conversation.onSpeech(corrected.snapshot, "Sí, correcto")
        assertEquals(OnboardingStage.ASK_VOICE_CONSENT, confirmed.snapshot.stage)
    }

    @Test
    fun `silence keeps coherent step and permits retries`() {
        val state = OnboardingSnapshot(stage = OnboardingStage.ASK_SURNAMES, givenNames = "Luis")
        val first = conversation.onSpeech(state, "")
        val second = conversation.onSpeech(first.snapshot, null)

        assertEquals(OnboardingStage.ASK_SURNAMES, second.snapshot.stage)
        assertEquals(2, second.snapshot.retryCount)
        assertEquals(OnboardingAction.LISTEN, second.action)
    }

    @Test
    fun `voice sample can be skipped without blocking home`() {
        val consent = OnboardingSnapshot(
            stage = OnboardingStage.ASK_VOICE_CONSENT,
            givenNames = "Luis",
            surnames = "Sandoval Carbonel",
        )
        val result = conversation.onSpeech(consent, "Ahora no, prefiero omitirla")

        assertEquals(OnboardingStage.COMPLETE, result.snapshot.stage)
        assertEquals(VoiceEnrollmentChoice.SKIPPED, result.snapshot.voiceEnrollment)
        assertEquals(OnboardingAction.OPEN_HOME, result.action)
    }

    @Test
    fun `enrollment requires a separate verification utterance before completion`() {
        val consent = OnboardingSnapshot(
            stage = OnboardingStage.ASK_VOICE_CONSENT,
            givenNames = "Luis",
            surnames = "Sandoval Carbonel",
        )
        val accepted = conversation.onSpeech(consent, "Sí, acepto")
        assertEquals(OnboardingStage.RECORD_VOICE, accepted.snapshot.stage)
        assertEquals(OnboardingAction.RECORD_VOICE_SAMPLE, accepted.action)

        val enrolled = conversation.onVoiceEnrollment(accepted.snapshot, successful = true)
        assertEquals(OnboardingStage.VERIFY_VOICE, enrolled.snapshot.stage)
        assertEquals(OnboardingAction.VERIFY_VOICE_SAMPLE, enrolled.action)

        val verified = conversation.onVoiceVerification(enrolled.snapshot, VoiceVerificationOutcome.UNCERTAIN)
        assertEquals(OnboardingStage.COMPLETE, verified.snapshot.stage)
        assertEquals(VoiceEnrollmentChoice.ENROLLED, verified.snapshot.voiceEnrollment)
        assertEquals(VoiceVerificationOutcome.UNCERTAIN, verified.snapshot.voiceVerification)
        assertEquals(OnboardingAction.OPEN_HOME, verified.action)
    }
}
