package com.visionguia.onboarding

import android.content.Context
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Persists each dialogue turn synchronously in app-private storage. `commit` is intentional: there
 * is very little data and the next activity/process must never observe half-completed onboarding.
 */
@Singleton
class OnboardingProfileRepository @Inject constructor(
    @ApplicationContext context: Context,
) {
    private val preferences = context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)
    private val mutableSnapshot = MutableStateFlow(readSnapshot())
    val snapshot: StateFlow<OnboardingSnapshot> = mutableSnapshot.asStateFlow()

    fun save(value: OnboardingSnapshot) {
        preferences.edit()
            .putString(KEY_STAGE, value.stage.name)
            .putString(KEY_GIVEN_NAMES, value.givenNames)
            .putString(KEY_SURNAMES, value.surnames)
            .putString(KEY_VOICE_CHOICE, value.voiceEnrollment.name)
            .putString(KEY_VOICE_VERIFICATION, value.voiceVerification.name)
            .putInt(KEY_RETRY_COUNT, value.retryCount)
            .commit()
        mutableSnapshot.value = value
    }

    /** Completing is only persisted after the user has confirmed their name. */
    fun complete(value: OnboardingSnapshot) {
        require(value.stage == OnboardingStage.COMPLETE) { "Onboarding must be complete" }
        save(value)
    }

    fun reset() {
        preferences.edit().clear().commit()
        mutableSnapshot.value = OnboardingSnapshot()
    }

    private fun readSnapshot(): OnboardingSnapshot {
        val stage = preferences.getString(KEY_STAGE, null)
            ?.let { runCatching { OnboardingStage.valueOf(it) }.getOrNull() }
            ?: OnboardingStage.EXPLAIN_MICROPHONE
        val voiceChoice = preferences.getString(KEY_VOICE_CHOICE, null)
            ?.let { runCatching { VoiceEnrollmentChoice.valueOf(it) }.getOrNull() }
            ?: VoiceEnrollmentChoice.NOT_ASKED
        val voiceVerification = preferences.getString(KEY_VOICE_VERIFICATION, null)
            ?.let { runCatching { VoiceVerificationOutcome.valueOf(it) }.getOrNull() }
            ?: VoiceVerificationOutcome.NOT_RUN
        return OnboardingSnapshot(
            stage = stage,
            givenNames = preferences.getString(KEY_GIVEN_NAMES, "").orEmpty(),
            surnames = preferences.getString(KEY_SURNAMES, "").orEmpty(),
            voiceEnrollment = voiceChoice,
            voiceVerification = voiceVerification,
            retryCount = preferences.getInt(KEY_RETRY_COUNT, 0),
        )
    }

    private companion object {
        const val PREFERENCES = "visionguia_onboarding"
        const val KEY_STAGE = "stage"
        const val KEY_GIVEN_NAMES = "given_names"
        const val KEY_SURNAMES = "surnames"
        const val KEY_VOICE_CHOICE = "voice_choice"
        const val KEY_VOICE_VERIFICATION = "voice_verification"
        const val KEY_RETRY_COUNT = "retry_count"
    }
}
