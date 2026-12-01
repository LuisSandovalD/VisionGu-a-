package com.visionguia.presentation

import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import com.visionguia.presentation.theme.VisionGuiaTheme
import org.junit.Rule
import org.junit.Test

class AccessibleHomeScreenTest {
    @get:Rule val compose = createComposeRule()

    @Test fun primaryVoiceAndSafetyControlsExposeAccessibleLabels() {
        compose.setContent {
            val state = MainUiState()
            VisionGuiaTheme(state.settings) {
                VisionGuiaContent(
                    state = state,
                    cameraGranted = false,
                    allPermissionsGranted = true,
                    onRequestPermissions = {}, onStop = {}, onRepeat = {}, onSos = {},
                    onScreen = {}, onTheme = {}, onTextScale = {}, onVibration = {}, onSoundFeedback = {},
                    onCameraPreview = {}, onTelemetryConsent = {}, onCameraUnavailable = {},
                    onDetections = { _, _ -> }, onText = {},
                )
            }
        }
        compose.onNodeWithContentDescription("Hablar con VisionGuía").assertIsDisplayed().assertHasClickAction()
        compose.onNodeWithContentDescription("Detener la acción y la voz").assertHasClickAction()
        compose.onNodeWithContentDescription("Repetir la última respuesta").assertHasClickAction()
        compose.onNodeWithContentDescription("Iniciar emergencia SOS. Requiere confirmación").assertHasClickAction()
        compose.onNodeWithText("Asistente disponible").assertIsDisplayed()
    }
}
