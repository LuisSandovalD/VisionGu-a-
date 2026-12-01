package com.visionguia.data.settings

import android.content.Context
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.floatPreferencesKey
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import javax.inject.Inject
import javax.inject.Singleton

private val Context.settingsDataStore by preferencesDataStore("visionguia_settings")
enum class ThemePreference { SYSTEM, LIGHT, DARK, HIGH_CONTRAST }

data class UserSettings(
    val speechRate: Float = 1f,
    val vibration: Boolean = true,
    val detailLevel: Int = 1,
    val onboardingComplete: Boolean = false,
    val theme: ThemePreference = ThemePreference.SYSTEM,
    val textScale: Float = 1f,
    val soundFeedback: Boolean = true,
    val cameraPreview: Boolean = false,
    val telemetryConsent: Boolean = false,
    val telemetryConsentedAt: Long? = null,
)

@Singleton
class SettingsRepository @Inject constructor(@ApplicationContext private val context: Context) {
    private object Keys {
        val speechRate = floatPreferencesKey("speech_rate")
        val vibration = booleanPreferencesKey("vibration")
        val detail = intPreferencesKey("detail_level")
        val onboarding = booleanPreferencesKey("onboarding_complete")
        val theme = stringPreferencesKey("theme")
        val textScale = floatPreferencesKey("text_scale")
        val soundFeedback = booleanPreferencesKey("sound_feedback")
        val cameraPreview = booleanPreferencesKey("camera_preview")
        val telemetryConsent = booleanPreferencesKey("telemetry_consent")
        val telemetryConsentedAt = longPreferencesKey("telemetry_consented_at")
    }
    val settings: Flow<UserSettings> = context.settingsDataStore.data.map {
        UserSettings(
            speechRate = it[Keys.speechRate] ?: 1f,
            vibration = it[Keys.vibration] ?: true,
            detailLevel = it[Keys.detail] ?: 1,
            onboardingComplete = it[Keys.onboarding] ?: false,
            theme = runCatching { ThemePreference.valueOf(it[Keys.theme] ?: ThemePreference.SYSTEM.name) }.getOrDefault(ThemePreference.SYSTEM),
            textScale = it[Keys.textScale] ?: 1f,
            soundFeedback = it[Keys.soundFeedback] ?: true,
            cameraPreview = it[Keys.cameraPreview] ?: false,
            telemetryConsent = it[Keys.telemetryConsent] ?: false,
            telemetryConsentedAt = it[Keys.telemetryConsentedAt],
        )
    }
    suspend fun setSpeechRate(value: Float) = context.settingsDataStore.edit { it[Keys.speechRate] = value.coerceIn(.5f, 2f) }
    suspend fun setVibration(value: Boolean) = context.settingsDataStore.edit { it[Keys.vibration] = value }
    suspend fun setTheme(value: ThemePreference) = context.settingsDataStore.edit { it[Keys.theme] = value.name }
    suspend fun setTextScale(value: Float) = context.settingsDataStore.edit { it[Keys.textScale] = value.coerceIn(1f, 1.5f) }
    suspend fun setSoundFeedback(value: Boolean) = context.settingsDataStore.edit { it[Keys.soundFeedback] = value }
    suspend fun setCameraPreview(value: Boolean) = context.settingsDataStore.edit { it[Keys.cameraPreview] = value }
    suspend fun setTelemetryConsent(value: Boolean) = context.settingsDataStore.edit {
        it[Keys.telemetryConsent] = value
        if (value) it[Keys.telemetryConsentedAt] = System.currentTimeMillis()
        else it.remove(Keys.telemetryConsentedAt)
    }
    suspend fun completeOnboarding() = context.settingsDataStore.edit { it[Keys.onboarding] = true }
    suspend fun reopenOnboarding() = context.settingsDataStore.edit { it[Keys.onboarding] = false }
}
