package com.visionguia.onboarding

import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.visionguia.voice.PrivateVoiceProfileStore
import com.visionguia.voice.SpeakerTemplate
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class OnboardingPersistenceInstrumentedTest {
    private val context = ApplicationProvider.getApplicationContext<android.content.Context>()
    private val repository = OnboardingProfileRepository(context)
    private val voiceStore = PrivateVoiceProfileStore(context)

    @After
    fun cleanUp() {
        repository.reset()
        voiceStore.delete()
    }

    @Test
    fun progressAndCompletionSurviveRepositoryRecreation() {
        repository.reset()
        repository.save(
            OnboardingSnapshot(
                stage = OnboardingStage.ASK_SURNAMES,
                givenNames = "Luis Enrique",
            ),
        )

        val resumed = OnboardingProfileRepository(context).snapshot.value
        assertEquals(OnboardingStage.ASK_SURNAMES, resumed.stage)
        assertEquals("Luis Enrique", resumed.givenNames)

        repository.complete(
            resumed.copy(
                stage = OnboardingStage.COMPLETE,
                surnames = "Sandoval Carbonel",
                voiceEnrollment = VoiceEnrollmentChoice.SKIPPED,
            ),
        )
        assertTrue(OnboardingProfileRepository(context).snapshot.value.isComplete)
    }

    @Test
    fun derivedVoiceProfileCanBeDeletedWithoutRawAudio() {
        voiceStore.delete()
        val vector = FloatArray(128).also { it[0] = 1f }
        voiceStore.save(SpeakerTemplate(algorithmVersion = 1, vector = vector, enrollmentFrames = 120))

        assertTrue(voiceStore.exists())
        assertEquals(128, voiceStore.load()?.vector?.size)
        assertTrue(voiceStore.delete())
        assertFalse(voiceStore.exists())
    }
}
