package com.visionguia.presentation

import android.content.Context
import android.os.Build
import android.os.SystemClock
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.media.AudioManager
import android.media.ToneGenerator
import android.util.Log
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.visionguia.core.model.AssistantState
import com.visionguia.core.model.DetectedObject
import com.visionguia.core.model.SpeechPriority
import com.visionguia.capabilities.CapabilityDetector
import com.visionguia.data.local.VisionGuiaDao
import com.visionguia.data.local.EmergencyContactEntity
import com.visionguia.data.model.BundledModelInstaller
import com.visionguia.data.model.ModelCatalog
import com.visionguia.data.model.ModelDownloadState
import com.visionguia.data.model.ModelManager
import com.visionguia.data.settings.SettingsRepository
import com.visionguia.data.settings.ThemePreference
import com.visionguia.data.settings.UserSettings
import com.visionguia.data.telemetry.TelemetryRepository
import com.visionguia.domain.assistant.ContactFlowResult
import com.visionguia.domain.assistant.ContactFlowState
import com.visionguia.domain.assistant.IntentRouter
import com.visionguia.domain.assistant.UserIntent
import com.visionguia.domain.assistant.VoiceContactFlow
import com.visionguia.domain.vision.SceneDescriptionFormatter
import com.visionguia.domain.vision.SceneAnnouncementStabilizer
import com.visionguia.domain.vision.VisualResultFreshness
import com.visionguia.emergency.EmergencyManager
import com.visionguia.emergency.EmergencyState
import com.visionguia.llm.LlmRequest
import com.visionguia.llm.LiteRtLocalLlmEngine
import com.visionguia.phonecontrol.PhoneControlManager
import com.visionguia.voice.SpeechOrchestrator
import com.visionguia.voice.SpeechRecognitionEngine
import com.visionguia.voice.SpeechRecognitionState
import com.visionguia.voice.VoskSpeechRecognitionEngine
import com.visionguia.onboarding.OnboardingAction
import com.visionguia.onboarding.OnboardingConversation
import com.visionguia.onboarding.OnboardingProfileRepository
import com.visionguia.onboarding.OnboardingSnapshot
import com.visionguia.onboarding.OnboardingStage
import com.visionguia.onboarding.VoiceEnrollmentChoice
import com.visionguia.onboarding.VoiceVerificationOutcome
import com.visionguia.voice.SpeakerEnrollmentService
import com.visionguia.voice.PrivateVoiceSampleRecorder
import com.visionguia.voice.SpeakerMatch
import com.visionguia.sensors.ProximityEncounterTracker
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Job
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import kotlin.math.roundToInt
import javax.inject.Inject
import com.visionguia.sensors.Esp32BleSource
import com.visionguia.sensors.BleConnectionPhase
import com.visionguia.sensors.BleConnectionStatus
import com.visionguia.sensors.ProximityAlertLevel
import com.visionguia.sensors.ProximityAlertPolicy
import com.visionguia.core.model.SensorReading

data class MainUiState(
    val state: AssistantState = AssistantState.IDLE,
    val message: String = "Lista para ayudarte",
    val partialText: String = "",
    val modelStatus: String = "Comprobando modelos",
    val detectionCount: Int = 0,
    val pendingConfirmation: String? = null,
    val settings: UserSettings = UserSettings(),
    val screen: AppScreen = AppScreen.HOME,
    val sensorConnected: Boolean = false,
    val sensorConnectionStatus: BleConnectionStatus = BleConnectionStatus(),
    val lastDistanceCm: Float? = null,
    val lastDistanceReceivedAt: Long? = null,
    val readingMode: ReadingMode = ReadingMode.NONE,
    val onboardingActive: Boolean = false,
)

enum class AppScreen { HOME, SETTINGS, HELP }
enum class ReadingMode { NONE, TEXT, BARCODE }

private sealed interface PendingAction {
    data object Sos : PendingAction
    data object DeleteContact : PendingAction
}

private enum class VisualRequest { SCENE, OBSTACLE }

@HiltViewModel
class MainViewModel @Inject constructor(
    @ApplicationContext private val context: Context,
    private val recognition: SpeechRecognitionEngine,
    private val vosk: VoskSpeechRecognitionEngine,
    private val speech: SpeechOrchestrator,
    private val esp32Ble: Esp32BleSource,
    private val phone: PhoneControlManager,
    private val emergency: EmergencyManager,
    private val settings: SettingsRepository,
    private val dao: VisionGuiaDao,
    private val llm: LiteRtLocalLlmEngine,
    private val bundledModels: BundledModelInstaller,
    private val modelManager: ModelManager,
    private val capabilities: CapabilityDetector,
    private val onboardingProfiles: OnboardingProfileRepository,
    private val speakerEnrollment: SpeakerEnrollmentService,
    private val voiceSampleRecorder: PrivateVoiceSampleRecorder,
    private val telemetry: TelemetryRepository,
) : ViewModel() {
    private val router = IntentRouter()
    private val mutable = MutableStateFlow(MainUiState())
    val uiState: StateFlow<MainUiState> = mutable.asStateFlow()
    private val mutableSensorConnectRequests = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
    val sensorConnectRequests = mutableSensorConnectRequests
    private var processing: Job? = null
    private var listenRestartJob: Job? = null
    private var pending: PendingAction? = null
    private var flashOn = false
    private val sceneFormatter = SceneDescriptionFormatter()
    private var describeAheadRequested = false
    private var visualRequest: VisualRequest? = null
    private var visualTimeout: Job? = null
    private val visualResultFreshness = VisualResultFreshness()
    private var settleState: Job? = null
    private val contactFlow = VoiceContactFlow()
    private var requestedObject: String? = null
    private var lastSceneSignature = ""
    private var lastSceneAnnouncementAt = 0L

    private var bleStarted = false
    private var sensorConnectFeedbackPending = false
    private var appInForeground = false
    private var homeVisible = false
    private var microphoneGranted = false
    private var bluetoothGranted = false

    private val proximityAlertPolicy = ProximityAlertPolicy()
    private val proximityEncounterTracker = ProximityEncounterTracker()
    private val sceneAnnouncementStabilizer = SceneAnnouncementStabilizer()
    private val onboardingConversation = OnboardingConversation()
    private var onboardingSnapshot = onboardingProfiles.snapshot.value
    private var lastSensorReading: SensorReading? = null
    private var firstMeasurementAnnounced = false
    private var speechFinishedAt = 0L
    private var modelDownloadJob: Job? = null
    private val proximityTone = ToneGenerator(AudioManager.STREAM_ACCESSIBILITY, 70)
    private val voiceTone = ToneGenerator(AudioManager.STREAM_ACCESSIBILITY, 70)
    private var onboardingVoiceCaptureTimeout: Job? = null
    private var voiceRecorderInProgress = false
    private var onboardingCaptureActive = false

    override fun onCleared() {
        proximityTone.release()
        voiceTone.release()
        super.onCleared()
    }

    init {
        mutable.value = mutable.value.copy(onboardingActive = !onboardingProfiles.snapshot.value.isComplete)
        viewModelScope.launch {
            if (onboardingProfiles.snapshot.value.isComplete) settings.completeOnboarding()
            else settings.reopenOnboarding()
        }
        val models = File(context.filesDir, "models").apply { mkdirs() }
        val llmFile = File(models, "qwen3-0.6b-int4.litertlm")
        llm.configure(llmFile)
        viewModelScope.launch {
            mutable.value = mutable.value.copy(modelStatus = "Preparando modelos locales")
            bundledModels.install().fold(
                onSuccess = { installed ->
                    vosk.configure(installed.voskDirectory)
                    updateModelStatus(models)
                    ensureContinuousListening()
                },
                onFailure = { mutable.value = mutable.value.copy(modelStatus = "Error de modelos incluidos: ${it.message}") },
            )
        }
        viewModelScope.launch {
            recognition.state.collectLatest { state ->
                when (state) {
                    SpeechRecognitionState.Idle -> {
                        if (!speech.isSpeaking.value) {
                            if (onboardingSnapshot.isComplete) {
                                mutable.value = mutable.value.copy(state = AssistantState.IDLE, partialText = "")
                            } else {
                                mutable.value = mutable.value.copy(
                                    state = AssistantState.LISTENING,
                                    message = onboardingTurnPrompt(onboardingSnapshot),
                                    partialText = "",
                                )
                            }
                            scheduleListeningRestart(4_000L)
                        } else {
                            scheduleListeningRestart(250L)
                        }
                    }
                    SpeechRecognitionState.Listening -> if (!speech.isSpeaking.value) {
                        mutable.value = mutable.value.copy(
                            state = AssistantState.LISTENING,
                            message = if (onboardingSnapshot.isComplete) "Escuchando" else onboardingTurnPrompt(onboardingSnapshot),
                        )
                    }
                    is SpeechRecognitionState.Partial -> if (!speech.isSpeaking.value) {
                        mutable.value = mutable.value.copy(
                            state = AssistantState.LISTENING,
                            message = if (onboardingSnapshot.isComplete) "Escuchando" else onboardingTurnPrompt(onboardingSnapshot),
                            partialText = state.text,
                        )
                    }
                    is SpeechRecognitionState.Final -> if (state.text.isNotBlank()) {
                        when {
                            speech.isSpeaking.value && onboardingSnapshot.isComplete &&
                                router.route(state.text) == UserIntent.Stop -> speech.stop()
                            speech.isSpeaking.value -> Unit
                            System.currentTimeMillis() - speechFinishedAt < 750L -> scheduleListeningRestart(250L)
                            else -> process(state.text)
                        }
                    }
                    is SpeechRecognitionState.Error -> {
                        if (speech.isSpeaking.value) {
                            scheduleListeningRestart(250L)
                        } else {
                            mutable.value = mutable.value.copy(state = AssistantState.ERROR, message = state.message)
                            scheduleListeningRestart(4_000L)
                        }
                    }
                }
            }
        }
        viewModelScope.launch {
            onboardingProfiles.snapshot.collectLatest { snapshot ->
                onboardingSnapshot = snapshot
                if (snapshot.isComplete) {
                    mutable.value = mutable.value.copy(onboardingActive = false)
                    settings.completeOnboarding()
                } else {
                    mutable.value = mutable.value.copy(onboardingActive = true)
                    settings.reopenOnboarding()
                }
            }
        }
        viewModelScope.launch {
            vosk.speakerObservations.collectLatest { observation ->
                if (onboardingSnapshot.stage == OnboardingStage.RECORD_VOICE) {
                    Log.i(
                        "VisionGuiaVoice",
                        "Muestra de hablante recibida frames=${observation.frameCount} vector=${observation.vector.size}",
                    )
                } else if (onboardingSnapshot.stage == OnboardingStage.VERIFY_VOICE) {
                    val result = speakerEnrollment.verify(observation)
                    onboardingVoiceCaptureTimeout?.cancel()
                    val outcome = when (result.match) {
                        SpeakerMatch.MATCH -> VoiceVerificationOutcome.MATCH
                        SpeakerMatch.NO_MATCH -> VoiceVerificationOutcome.NO_MATCH
                        SpeakerMatch.UNCERTAIN -> VoiceVerificationOutcome.UNCERTAIN
                    }
                    val turn = onboardingConversation.onVoiceVerification(onboardingSnapshot, outcome)
                    onboardingProfiles.save(turn.snapshot)
                    applyOnboardingTurn(turn)
                }
            }
        }
        viewModelScope.launch {
            var wasSpeaking = false
            speech.isSpeaking.collectLatest { speaking ->
                if (speaking) {
                    wasSpeaking = true
                    listenRestartJob?.cancel()
                    if (onboardingSnapshot.isComplete) {
                        ensureContinuousListening()
                    } else {
                        viewModelScope.launch { recognition.cancel() }
                    }
                } else {
                    if (wasSpeaking) speechFinishedAt = System.currentTimeMillis()
                    wasSpeaking = false
                    listenRestartJob?.cancel()
                    listenRestartJob = viewModelScope.launch {
                        delay(if (onboardingSnapshot.isComplete) 500L else 2_500L)
                        ensureContinuousListening()
                    }
                }
            }
        }
        viewModelScope.launch {
            esp32Ble.readings.collectLatest { reading ->
                handleSensorReading(reading)
            }
        }
        viewModelScope.launch {
            esp32Ble.connectionState.collectLatest { status ->
                val previous = mutable.value.sensorConnectionStatus.phase
                bleStarted = status.phase !in setOf(
                    BleConnectionPhase.IDLE,
                    BleConnectionPhase.ERROR,
                    BleConnectionPhase.BLUETOOTH_DISABLED,
                    BleConnectionPhase.BLUETOOTH_UNAVAILABLE,
                    BleConnectionPhase.PERMISSION_REQUIRED,
                )
                mutable.value = mutable.value.copy(
                    sensorConnected = status.isConnected,
                    sensorConnectionStatus = status,
                )
                if (status.phase in setOf(
                        BleConnectionPhase.IDLE,
                        BleConnectionPhase.DISCONNECTED,
                        BleConnectionPhase.ERROR,
                        BleConnectionPhase.BLUETOOTH_DISABLED,
                        BleConnectionPhase.BLUETOOTH_UNAVAILABLE,
                        BleConnectionPhase.PERMISSION_REQUIRED,
                    )
                ) {
                    lastSensorReading = null
                    firstMeasurementAnnounced = false
                    proximityEncounterTracker.reset()
                    sceneAnnouncementStabilizer.reset()
                    mutable.value = mutable.value.copy(
                        lastDistanceCm = null,
                        lastDistanceReceivedAt = null,
                    )
                }
                Log.i("VisionGuiaBLE", "Estado de conexión=${status.phase}; ${status.label}")
                if (previous != status.phase) {
                    viewModelScope.launch { telemetry.recordSensorConnection(status.phase.name.lowercase()) }
                }
                if (sensorConnectFeedbackPending) {
                    when (status.phase) {
                        BleConnectionPhase.CONNECTED_NO_DATA -> {
                            sensorConnectFeedbackPending = false
                            respondSensorStatus("Sensor conectado. Todavía no hay una medición válida.")
                        }
                        BleConnectionPhase.CONNECTED -> {
                            sensorConnectFeedbackPending = false
                            respondSensorStatus("Sensor conectado correctamente. Estoy recibiendo mediciones.")
                        }
                        BleConnectionPhase.ERROR,
                        BleConnectionPhase.BLUETOOTH_DISABLED,
                        BleConnectionPhase.BLUETOOTH_UNAVAILABLE,
                        BleConnectionPhase.PERMISSION_REQUIRED -> {
                            sensorConnectFeedbackPending = false
                            respondSensorStatus(status.label, isError = true)
                        }
                        else -> Unit
                    }
                } else if (previous != status.phase && status.phase == BleConnectionPhase.CONNECTED && previous == BleConnectionPhase.CONNECTED_NO_DATA) {
                    speech.announce("Estoy recibiendo mediciones.", SpeechPriority.ENVIRONMENT, 0)
                }
            }
        }
        viewModelScope.launch {
            settings.settings.collectLatest {
                mutable.value = mutable.value.copy(settings = it)
            }
        }
    }

    fun onBluetoothPermissionChanged(granted: Boolean) {
        bluetoothGranted = granted
        if (!granted) {
            if (bleStarted) {
                bleStarted = false
                viewModelScope.launch {
                    esp32Ble.stop()
                    val status = BleConnectionStatus(BleConnectionPhase.PERMISSION_REQUIRED)
                    mutable.value = mutable.value.copy(sensorConnected = false, sensorConnectionStatus = status)
                }
            }
            if (mutable.value.sensorConnectionStatus.phase != BleConnectionPhase.IDLE) {
                mutable.value = mutable.value.copy(
                    sensorConnected = false,
                    sensorConnectionStatus = BleConnectionStatus(BleConnectionPhase.PERMISSION_REQUIRED),
                )
            }
            return
        }
        if (appInForeground && mutable.value.settings.onboardingComplete) autoConnectSensor()
    }

    /** Mantiene una sola sesión de micrófono y BLE durante el uso, y la recupera al volver. */
    fun onAppSessionChanged(
        foreground: Boolean,
        home: Boolean,
        microphonePermissionGranted: Boolean,
        bluetoothPermissionGranted: Boolean,
    ) {
        appInForeground = foreground
        homeVisible = home
        microphoneGranted = microphonePermissionGranted
        bluetoothGranted = bluetoothPermissionGranted
        if (foreground && (!mutable.value.settings.onboardingComplete || !onboardingSnapshot.isComplete)) {
            if (!onboardingSnapshot.isComplete) {
                if (microphonePermissionGranted) {
                    if (onboardingSnapshot.stage == OnboardingStage.EXPLAIN_MICROPHONE) {
                        applyOnboardingTurn(onboardingConversation.onMicrophonePermission(onboardingSnapshot, true))
                    } else {
                        applyOnboardingTurn(onboardingConversation.resume(onboardingSnapshot))
                    }
                } else if (onboardingSnapshot.stage == OnboardingStage.EXPLAIN_MICROPHONE) {
                    applyOnboardingTurn(onboardingConversation.resume(onboardingSnapshot))
                }
            }
        }
        if (foreground && mutable.value.settings.onboardingComplete) {
            if (bluetoothPermissionGranted) autoConnectSensor()
            ensureContinuousListening()
        } else if (!foreground || !home || (!microphonePermissionGranted && onboardingSnapshot.isComplete)) {
            listenRestartJob?.cancel()
            viewModelScope.launch { recognition.cancel() }
        }
        if (!foreground && bleStarted) {
            bleStarted = false
            viewModelScope.launch { esp32Ble.stop() }
        }
        viewModelScope.launch {
            telemetry.recordDeviceHealth(
                appState = if (foreground) if (home) "foreground_home" else "foreground_settings" else "background",
                sensorConnected = mutable.value.sensorConnected,
            )
        }
    }

    private fun shouldListenContinuously(): Boolean =
        appInForeground && homeVisible && microphoneGranted &&
            !onboardingCaptureActive &&
            (!onboardingSnapshot.isComplete || mutable.value.settings.onboardingComplete)

    private fun ensureContinuousListening() {
        if (!shouldListenContinuously()) return
        if (recognition.state.value is SpeechRecognitionState.Listening ||
            recognition.state.value is SpeechRecognitionState.Partial
        ) return
        listenRestartJob?.cancel()
        listenRestartJob = viewModelScope.launch { recognition.startListening() }
    }

    private fun scheduleListeningRestart(delayMs: Long = 250L) {
        if (!shouldListenContinuously()) return
        listenRestartJob?.cancel()
        listenRestartJob = viewModelScope.launch {
            delay(if (onboardingSnapshot.isComplete) delayMs else 2_500L)
            ensureContinuousListening()
        }
    }

    private fun autoConnectSensor() {
        if (bleStarted || !appInForeground || !bluetoothGranted) return
        viewModelScope.launch {
            esp32Ble.start()
            bleStarted = esp32Ble.connectionState.value.phase !in setOf(
                BleConnectionPhase.ERROR,
                BleConnectionPhase.BLUETOOTH_DISABLED,
                BleConnectionPhase.BLUETOOTH_UNAVAILABLE,
                BleConnectionPhase.PERMISSION_REQUIRED,
            )
        }
    }

    fun requestSensorConnect() {
        sensorConnectFeedbackPending = true
        mutableSensorConnectRequests.tryEmit(Unit)
    }

    fun connectSensor() {
        if (bleStarted) {
            if (mutable.value.sensorConnected) {
                sensorConnectFeedbackPending = false
                respondSensorStatus(sensorConnectionResponse())
            }
            return
        }
        sensorConnectFeedbackPending = true
        viewModelScope.launch {
            esp32Ble.start()
            bleStarted = esp32Ble.connectionState.value.phase !in setOf(
                BleConnectionPhase.ERROR,
                BleConnectionPhase.BLUETOOTH_DISABLED,
                BleConnectionPhase.BLUETOOTH_UNAVAILABLE,
                BleConnectionPhase.PERMISSION_REQUIRED,
            )
        }
    }

    fun disconnectSensor() {
        val wasConnecting = mutable.value.sensorConnectionStatus.phase in setOf(
            BleConnectionPhase.SEARCHING,
            BleConnectionPhase.DEVICE_FOUND,
            BleConnectionPhase.CONNECTING,
            BleConnectionPhase.DISCOVERING_SERVICES,
            BleConnectionPhase.ENABLING_NOTIFICATIONS,
            BleConnectionPhase.RECONNECTING,
        )
        sensorConnectFeedbackPending = false
        bleStarted = false
        viewModelScope.launch { esp32Ble.stop() }
        respondSensorStatus(if (wasConnecting) "Búsqueda o conexión cancelada." else "Sensor desconectado.")
    }

    fun onBluetoothPermissionDenied() {
        sensorConnectFeedbackPending = false
        mutable.value = mutable.value.copy(
            sensorConnected = false,
            sensorConnectionStatus = BleConnectionStatus(BleConnectionPhase.PERMISSION_REQUIRED),
        )
        respondSensorStatus("Se necesitan permisos de Bluetooth para buscar el sensor.", isError = true)
    }

    fun onBluetoothDisabled() {
        sensorConnectFeedbackPending = false
        mutable.value = mutable.value.copy(
            sensorConnectionStatus = BleConnectionStatus(BleConnectionPhase.BLUETOOTH_DISABLED),
        )
        respondSensorStatus(BleConnectionPhase.BLUETOOTH_DISABLED.label, isError = true)
    }

    fun onBluetoothUnavailable() {
        sensorConnectFeedbackPending = false
        mutable.value = mutable.value.copy(
            sensorConnectionStatus = BleConnectionStatus(BleConnectionPhase.BLUETOOTH_UNAVAILABLE),
        )
        respondSensorStatus(BleConnectionPhase.BLUETOOTH_UNAVAILABLE.label, isError = true)
    }

    private fun sensorConnectionResponse(): String = when (mutable.value.sensorConnectionStatus.phase) {
        BleConnectionPhase.CONNECTED -> "El sensor está conectado y recibiendo mediciones."
        BleConnectionPhase.CONNECTED_NO_DATA -> "El sensor está conectado, pero no dispongo de una medición válida."
        BleConnectionPhase.CONNECTED_STALE -> "El sensor está conectado, pero la última lectura ya no es reciente."
        else -> mutable.value.sensorConnectionStatus.label
    }

    private fun handleSensorReading(reading: SensorReading) {
        if (reading.type.name != "ULTRASONIC") return
        lastSensorReading = reading

        val distance = reading.distanceCm ?: return
        viewModelScope.launch {
            telemetry.recordSensor(reading, mutable.value.sensorConnectionStatus.phase.name.lowercase())
        }
        mutable.value = mutable.value.copy(
            lastDistanceCm = distance,
            lastDistanceReceivedAt = reading.timestamp,
        )
        Log.d("VisionGuiaBLE", "Entrega UI: distancia=${distance}cm recibidaEn=${reading.timestamp}")
        val encounter = proximityEncounterTracker.onDistance(distance, System.currentTimeMillis())
        if (encounter != null) {
            viewModelScope.launch { telemetry.recordAlert(encounter.level.name.lowercase(), distance) }
            if (encounter.playTone && mutable.value.settings.soundFeedback) {
                proximityTone.startTone(
                    if (encounter.level == ProximityAlertLevel.CRITICAL)
                        ToneGenerator.TONE_PROP_NACK else ToneGenerator.TONE_PROP_BEEP,
                    180,
                ).let { Unit }
            }
            vibrateForProximity(encounter.level == ProximityAlertLevel.CRITICAL)
            speech.announce(encounter.phrase, if (encounter.level == ProximityAlertLevel.CRITICAL) SpeechPriority.DANGER else SpeechPriority.ENVIRONMENT, 0)
            firstMeasurementAnnounced = true
            return
        }
        val alert = proximityAlertPolicy.evaluate(distance, System.currentTimeMillis())
        if (alert == null) {
            if (!firstMeasurementAnnounced) {
                firstMeasurementAnnounced = true
                speech.announce(
                    "Sensor activo. Primera medición: a unos ${distance.roundToInt()} centímetros.",
                    SpeechPriority.ENVIRONMENT,
                    0,
                )
            }
            return
        }
        firstMeasurementAnnounced = true
        viewModelScope.launch { telemetry.recordAlert(alert.name.lowercase(), distance) }
        vibrateForProximity(alert == ProximityAlertLevel.CRITICAL)

        when (alert) {
            ProximityAlertLevel.WARNING -> speech.announce(
                "Precaución. Obstáculo adelante, a ${distance.toInt()} centímetros.",
                SpeechPriority.ENVIRONMENT,
                0
            )

            ProximityAlertLevel.CRITICAL -> speech.announce(
                "¡Peligro! Obstáculo muy cerca, a ${distance.toInt()} centímetros.",
                SpeechPriority.DANGER,
                0
            )
        }
    }

    @Suppress("DEPRECATION")
    private fun vibrateForProximity(critical: Boolean) {
        if (!mutable.value.settings.vibration) return
        val vibrator = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            context.getSystemService(VibratorManager::class.java)?.defaultVibrator
        } else {
            context.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
        } ?: return
        if (!vibrator.hasVibrator()) return

        val pattern = if (critical) longArrayOf(0, 250, 100, 250, 100, 250) else longArrayOf(0, 160, 140, 160)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            vibrator.vibrate(VibrationEffect.createWaveform(pattern, -1))
        } else {
            vibrator.vibrate(pattern, -1)
        }
    }
    private suspend fun updateModelStatus(models: File) {
        val target = modelManager.modelFile(ModelCatalog.localLlm)
        val partial = File(target.path + ".part")
        mutable.value = mutable.value.copy(modelStatus = buildString {
            append(if (File(models, "vosk-es").isDirectory) "Vosk listo" else "Vosk instalando")
            append(" · ")
            append(if (File(models, "yolov8n.onnx").isFile) "YOLO listo" else "YOLO instalando")
            append(" · ")
            append(when {
                modelManager.isVerified(ModelCatalog.localLlm) -> "LLM listo"
                partial.isFile -> "LLM: descarga incompleta"
                target.isFile -> "LLM: archivo inválido"
                else -> "LLM no instalado"
            })
        })
    }

    fun startListening() {
        processing?.cancel(); speech.stop()
        viewModelScope.launch { recognition.startListening() }
    }
    fun stopAll() {
        processing?.cancel(); modelDownloadJob?.cancel(); visualTimeout?.cancel(); settleState?.cancel(); speech.stop()
        visualResultFreshness.cancel(SystemClock.elapsedRealtime())
        describeAheadRequested = false; visualRequest = null; requestedObject = null
        contactFlow.cancel(); pending = null; emergency.cancel()
        viewModelScope.launch { recognition.cancel() }
        viewModelScope.launch { llm.cancel() }
        mutable.value = mutable.value.copy(state = AssistantState.IDLE, message = "Acción cancelada", pendingConfirmation = null, readingMode = ReadingMode.NONE)
    }
    fun repeat() = speech.repeat()
    fun repeatVoiceEnrollment() {
        val next = onboardingSnapshot.copy(
            stage = OnboardingStage.ASK_VOICE_CONSENT,
            voiceEnrollment = VoiceEnrollmentChoice.NOT_ASKED,
            voiceVerification = VoiceVerificationOutcome.NOT_RUN,
            retryCount = 0,
        )
        onboardingProfiles.save(next)
        val turn = onboardingConversation.resume(next)
        applyOnboardingTurn(turn)
    }
    fun deleteVoiceEnrollment() {
        val deleted = speakerEnrollment.deleteEnrollment()
        val next = onboardingSnapshot.copy(
            voiceEnrollment = VoiceEnrollmentChoice.SKIPPED,
            voiceVerification = VoiceVerificationOutcome.NOT_RUN,
        )
        onboardingProfiles.save(next)
        respond(if (deleted) "Perfil de voz eliminado." else "No había un perfil de voz registrado.")
    }
    private var lastAppliedOnboardingStage: OnboardingStage? = null
    private var lastAppliedOnboardingRetry = -1

    private fun startOnboardingVoiceCapture(isEnrollment: Boolean) {
        onboardingVoiceCaptureTimeout?.cancel()
        onboardingCaptureActive = isEnrollment
        viewModelScope.launch {
            recognition.cancel()
            delay(750L)
            speech.awaitIdle()
            delay(300L)
            Log.i("VisionGuiaVoice", "Tono de inicio de muestra reproducido")
            voiceTone.startTone(ToneGenerator.TONE_PROP_ACK, 450)
            delay(450L)
            if (isEnrollment) {
                if (voiceRecorderInProgress) return@launch
                voiceRecorderInProgress = true
                mutable.value = mutable.value.copy(
                    state = AssistantState.LISTENING,
                    message = "Grabando muestra de voz durante cinco segundos.",
                )
                viewModelScope.launch {
                    recognition.cancel()
                    delay(750L)
                    val result = voiceSampleRecorder.record(5_000)
                    voiceRecorderInProgress = false
                    onboardingCaptureActive = false
                    if (result.isSuccess) {
                        onboardingVoiceCaptureTimeout?.cancel()
                        Log.i("VisionGuiaVoice", "Muestra de voz WAV guardada")
                        val next = onboardingSnapshot.copy(
                            stage = OnboardingStage.VERIFY_VOICE,
                            voiceEnrollment = VoiceEnrollmentChoice.ENROLLED,
                            voiceVerification = VoiceVerificationOutcome.NOT_RUN,
                            retryCount = 0,
                        )
                        val turn = onboardingConversation.resume(next)
                        onboardingProfiles.save(turn.snapshot)
                        applyOnboardingTurn(turn)
                    } else {
                        Log.w("VisionGuiaVoice", "Captura de voz rechazada: ${result.exceptionOrNull()?.message}")
                        val turn = if (onboardingSnapshot.retryCount >= 2) {
                            onboardingConversation.skipVoiceEnrollment(onboardingSnapshot)
                        } else {
                            onboardingConversation.onVoiceEnrollment(onboardingSnapshot, successful = false)
                        }
                        onboardingProfiles.save(turn.snapshot)
                        applyOnboardingTurn(turn)
                    }
                }
            } else {
                ensureContinuousListening()
                onboardingVoiceCaptureTimeout = viewModelScope.launch {
                    delay(12_000L)
                    if (onboardingSnapshot.stage == OnboardingStage.VERIFY_VOICE) {
                        val turn = onboardingConversation.onVoiceVerification(
                            onboardingSnapshot,
                            VoiceVerificationOutcome.UNCERTAIN,
                        )
                        onboardingProfiles.save(turn.snapshot)
                        applyOnboardingTurn(turn)
                    }
                }
            }
        }
    }

    private fun applyOnboardingTurn(turn: com.visionguia.onboarding.OnboardingTurn) {
        onboardingProfiles.save(turn.snapshot)
        onboardingSnapshot = turn.snapshot
        mutable.value = mutable.value.copy(onboardingActive = !turn.snapshot.isComplete)
        val alreadyApplied = lastAppliedOnboardingStage == turn.snapshot.stage &&
            lastAppliedOnboardingRetry == turn.snapshot.retryCount
        lastAppliedOnboardingStage = turn.snapshot.stage
        lastAppliedOnboardingRetry = turn.snapshot.retryCount
        if (alreadyApplied && turn.action == OnboardingAction.LISTEN) return
        when (turn.action) {
            OnboardingAction.REQUEST_MICROPHONE_PERMISSION ->
                respond(turn.prompt)
            OnboardingAction.LISTEN ->
                respond(turn.prompt)
            OnboardingAction.RECORD_VOICE_SAMPLE -> {
                respond(turn.prompt)
                startOnboardingVoiceCapture(isEnrollment = true)
            }
            OnboardingAction.VERIFY_VOICE_SAMPLE -> {
                respond(turn.prompt)
                startOnboardingVoiceCapture(isEnrollment = false)
            }
            OnboardingAction.OPEN_HOME,
            OnboardingAction.NONE -> {
                viewModelScope.launch { settings.completeOnboarding() }
                mutable.value = mutable.value.copy(onboardingActive = false)
                if (turn.prompt.isNotBlank()) respond(turn.prompt)
            }
        }
    }
    fun requestSos() {
        pending = PendingAction.Sos
        mutable.value = mutable.value.copy(pendingConfirmation = "SOS")
        respond("Voy a activar el SOS. Di confirmo para continuar o cancelar para detenerlo.", AssistantState.SOS)
        viewModelScope.launch { telemetry.recordSos("requested") }
    }
    fun onDetections(items: List<DetectedObject>, inferenceStartedAt: Long = SystemClock.elapsedRealtime()) {
        if (!visualResultFreshness.accepts(inferenceStartedAt, describeAheadRequested)) {
            Log.d("VisionGuiaCamera", "Descartando resultado visual anterior a la solicitud")
            return
        }
        mutable.value = mutable.value.copy(detectionCount = items.size)
        viewModelScope.launch { telemetry.recordObstacleDetections(items) }
        proximityEncounterTracker.updateVision(items, System.currentTimeMillis())
        if (describeAheadRequested) {
            describeAheadRequested = false
            requestedObject = null
            visualTimeout?.cancel()
            val result = when (visualRequest) {
                VisualRequest.OBSTACLE -> describeObstacle(items)
                else -> sceneFormatter.describe(items)
            }
            visualRequest = null
            visualResultFreshness.completeRequest()
            respond(result)
            return
        }

        requestedObject?.let { requested ->
            val found = items.firstOrNull { it.label.contains(requested, ignoreCase = true) || requested.contains(it.label, ignoreCase = true) }
            if (found != null) {
                requestedObject = null
                respond(sceneFormatter.describe(listOf(found)), AssistantState.SEARCHING_OBJECT)
                return
            }
        }

        if (mutable.value.state in setOf(
                AssistantState.PROCESSING,
                AssistantState.THINKING,
                AssistantState.READING,
                AssistantState.SOS,
            )
        ) return
        val announcement = sceneAnnouncementStabilizer.observe(items, sceneFormatter)
        if (announcement == null) return
        speech.announce(announcement.text, SpeechPriority.ENVIRONMENT, 2_500L)
    }

    fun onVisualAnalysisError(reason: String) {
        Log.e("VisionGuiaCamera", "Análisis visual fallido: $reason")
        if (!describeAheadRequested) {
            if (mutable.value.state == AssistantState.WALKING) {
                val sensorAvailable = mutable.value.sensorConnected
                respond(
                    if (sensorAvailable) "No puedo identificar objetos con la cámara. El sensor de proximidad sigue activo."
                    else "No puedo identificar objetos. Revisa que la cámara y el modelo visual estén disponibles.",
                    if (sensorAvailable) AssistantState.WALKING else AssistantState.ERROR,
                )
            }
            return
        }
        visualResultFreshness.cancel(SystemClock.elapsedRealtime())
        describeAheadRequested = false
        visualRequest = null
        visualTimeout?.cancel()
        respond(
            if (reason.contains("cámara", ignoreCase = true)) "La cámara todavía no está disponible."
            else "No pude completar el análisis. Comprueba la cámara e inténtalo de nuevo.",
            AssistantState.ERROR,
        )
    }

    fun onOcrText(text: String) {
        if (text.isNotBlank() && mutable.value.state == AssistantState.READING) {
            visualTimeout?.cancel()
            mutable.value = mutable.value.copy(readingMode = ReadingMode.NONE)
            respond(text.take(1_500))
        }
        if (text.isNotBlank() && mutable.value.state == AssistantState.ANALYZING_ENVIRONMENT) {
            visualTimeout?.cancel()
            respond(text)
        }
    }
    fun saveEmergencyContact(name: String, phoneNumber: String) {
        val phone = phoneNumber.filter { it.isDigit() || it == '+' }
        if (name.isBlank() || !phone.matches(Regex("\\+?[0-9]{6,15}"))) {
            respond("El nombre o teléfono de emergencia no es válido.", AssistantState.ERROR); return
        }
        viewModelScope.launch {
            dao.savePrimaryContact(EmergencyContactEntity(name = name.trim(), phone = phone, isPrimary = true))
            respond("Contacto de emergencia guardado.")
        }
    }

    fun showScreen(screen: AppScreen) { mutable.value = mutable.value.copy(screen = screen) }
    fun setTheme(theme: ThemePreference) { viewModelScope.launch { settings.setTheme(theme) } }
    fun setTextScale(scale: Float) { viewModelScope.launch { settings.setTextScale(scale) } }
    fun setVibration(enabled: Boolean) { viewModelScope.launch { settings.setVibration(enabled) } }
    fun setSoundFeedback(enabled: Boolean) { viewModelScope.launch { settings.setSoundFeedback(enabled) } }
    fun setCameraPreview(enabled: Boolean) { viewModelScope.launch { settings.setCameraPreview(enabled) } }
    fun setTelemetryConsent(enabled: Boolean) {
        viewModelScope.launch {
            settings.setTelemetryConsent(enabled)
            telemetry.onConsentChanged(enabled)
        }
    }
    fun onCameraUnavailable() {
        if (mutable.value.state in setOf(
                AssistantState.SEARCHING_OBJECT,
                AssistantState.READING,
                AssistantState.ANALYZING_ENVIRONMENT,
                AssistantState.WALKING,
            )
        ) {
            describeAheadRequested = false; visualRequest = null; visualTimeout?.cancel()
            mutable.value = mutable.value.copy(readingMode = ReadingMode.NONE)
            val sensorAvailable = mutable.value.sensorConnected
            respond(
                if (sensorAvailable) "La cámara no está disponible. El sensor de proximidad seguirá activo."
                else "La cámara no está disponible. Revisa el permiso de cámara.",
                if (mutable.value.state == AssistantState.WALKING && sensorAvailable) {
                    AssistantState.WALKING
                } else {
                    AssistantState.ERROR
                },
            )
        }
    }

    private fun onboardingTurnPrompt(snapshot: OnboardingSnapshot): String =
        onboardingConversation.resume(snapshot).prompt

    private fun isOnboardingSpeechEcho(text: String): Boolean {
        val normalized = java.text.Normalizer.normalize(text.lowercase(), java.text.Normalizer.Form.NFD)
            .replace("\\p{M}+".toRegex(), "")
            .replace("[^a-z0-9 ]".toRegex(), " ")
            .replace("\\s+".toRegex(), " ")
            .trim()
        val promptFragments = listOf(
            "hola soy visionguia",
            "como te llamas",
            "cuales son tus apellidos",
            "es correcto",
            "puedes decir si",
            "opcionalmente puedo registrar",
            "puedes cambiarlo en ajustes",
            "cuando oigas el tono",
            "segunda muestra",
            "abriendo inicio",
        )
        return normalized.isNotEmpty() && promptFragments.any(normalized::contains)
    }

    private fun process(text: String) {
        processing?.cancel()
        processing = viewModelScope.launch {
            mutable.value = mutable.value.copy(state = AssistantState.PROCESSING, message = text, partialText = "")
            if (!onboardingSnapshot.isComplete) {
                if (isOnboardingSpeechEcho(text)) {
                    Log.d("VisionGuiaVoice", "Ignorando posible eco de VisiónGuía durante el registro")
                    mutable.value = mutable.value.copy(
                        state = AssistantState.LISTENING,
                        message = onboardingTurnPrompt(onboardingSnapshot),
                        partialText = "",
                    )
                    scheduleListeningRestart(2_500L)
                    return@launch
                }
                if (onboardingSnapshot.stage != OnboardingStage.RECORD_VOICE &&
                    onboardingSnapshot.stage != OnboardingStage.VERIFY_VOICE
                ) {
                    val turn = onboardingConversation.onSpeech(onboardingSnapshot, text)
                    applyOnboardingTurn(turn)
                }
                return@launch
            }
            if (proximityEncounterTracker.isCurrentEncounterAcknowledged().not() &&
                proximityEncounterTracker.acknowledge(text)
            ) {
                respond("Entendido. Mantendré silencio para este obstáculo.")
                return@launch
            }
            if (contactFlow.state != ContactFlowState.Idle) {
                handleContactFlow(contactFlow.handle(text))
                return@launch
            }
            when (val intent = router.route(text)) {
                UserIntent.Confirm -> {
                    val action = pending
                    pending = null
                    mutable.value = mutable.value.copy(pendingConfirmation = null)
                    when (action) {
                        PendingAction.Sos -> {
                            viewModelScope.launch { telemetry.recordSos("confirmed") }
                            activateSos()
                        }
                        PendingAction.DeleteContact -> {
                            dao.deletePrimaryContact()
                            respond("Contacto de emergencia eliminado.")
                        }
                        null -> respond("No hay ninguna acción pendiente por confirmar.")
                    }
                }
                UserIntent.Cancel -> {
                    val wasSos = pending == PendingAction.Sos || mutable.value.state == AssistantState.SOS
                    pending = null; contactFlow.cancel(); emergency.cancel()
                    mutable.value = mutable.value.copy(pendingConfirmation = null)
                    if (wasSos) viewModelScope.launch { telemetry.recordSos("cancelled") }
                    respond("Acción cancelada.")
                }
                UserIntent.Help -> respond("Puedo ayudarte con movilidad, lectura, teléfono, emergencia y configuración. Dime qué categoría quieres conocer.")
                UserIntent.Repeat -> repeat()
                UserIntent.Stop -> stopAll()
                UserIntent.Time -> respond("Son las ${phone.currentTime()}.")
                UserIntent.Date -> respond("Hoy es ${phone.currentDate()}.")
                UserIntent.Battery -> respond(phone.batteryPercent().let { if (it >= 0) "La batería está al $it por ciento." else "No pude consultar la batería." })
                UserIntent.Flashlight -> phone.setFlashlight(!flashOn).fold({ flashOn = !flashOn; respond(if (flashOn) "Linterna encendida." else "Linterna apagada.") }, { respond(it.message ?: "No pude cambiar la linterna.", AssistantState.ERROR) })
                UserIntent.WalkMode -> activateGuide()
                is UserIntent.DescribeScene -> {
                    Log.i("VisionGuiaCamera", "Intención local: descripción visual")
                    beginVisualRequest(VisualRequest.SCENE, "Estoy analizando lo que tienes delante.")
                }
                UserIntent.AnalyzeObstacle -> {
                    val sensor = freshSensorReading()
                    if (sensor?.distanceCm != null) respond("El sensor detecta un obstáculo a ${sensor.distanceCm.toInt()} centímetros.")
                    else beginVisualRequest(VisualRequest.OBSTACLE, "Buscando obstáculos con la cámara")
                }
                UserIntent.QueryDistance -> {
                    val sensor = freshSensorReading()
                    if (sensor?.distanceCm != null) respond("A unos ${sensor.distanceCm.roundToInt()} centímetros.")
                    else if (lastSensorReading?.distanceCm != null) respond("La última lectura del sensor ya no es reciente.")
                    else respond("No tengo una medición física reciente. La cámara puede detectar objetos, pero no ofrece una distancia exacta.")
                }
                UserIntent.ConnectSensor -> {
                    requestSensorConnect()
                    respond("Buscando el sensor de proximidad.")
                }
                UserIntent.DisconnectSensor -> disconnectSensor()
                UserIntent.SensorConnectionStatus -> respond(sensorConnectionResponse())
                UserIntent.IdentifyColor -> beginCameraOperation(AssistantState.ANALYZING_ENVIRONMENT, ReadingMode.NONE, "Analizando el color y la iluminación al frente.")
                UserIntent.ReadText -> beginCameraOperation(AssistantState.READING, ReadingMode.TEXT, "Apunta la cámara al texto. Intentaré leerlo localmente.")
                UserIntent.ReadBarcode -> beginCameraOperation(AssistantState.READING, ReadingMode.BARCODE, "Apunta la cámara al código. No abriré enlaces automáticamente.")
                UserIntent.EmergencyInfo -> respond("El SOS pide confirmación, realiza una cuenta regresiva de cinco segundos y permite cancelar antes de avisar a tu contacto principal.")
                UserIntent.RegisterEmergencyContact, UserIntent.UpdateEmergencyContact -> handleContactFlow(contactFlow.start())
                UserIntent.DeleteEmergencyContact -> {
                    pending = PendingAction.DeleteContact
                    mutable.value = mutable.value.copy(pendingConfirmation = "Eliminar contacto")
                    respond("Voy a eliminar el contacto principal de emergencia. Di confirmar o cancelar.", AssistantState.SOS)
                }
                UserIntent.OpenSettings -> {
                    mutable.value = mutable.value.copy(screen = AppScreen.SETTINGS)
                    respond("Configuración abierta. Puedes explorar los controles con TalkBack.")
                }
                UserIntent.Diagnostics -> respond("Android ${Build.VERSION.RELEASE}. ${mutable.value.modelStatus}. Batería ${phone.batteryPercent()} por ciento. ${capabilities.spokenSummary()}.")
                UserIntent.ConversationalModelStatus -> reportConversationalModelStatus()
                UserIntent.PrepareConversationalModel -> prepareConversationalModel()
                UserIntent.DownloadConversationalModel -> downloadConversationalModel()
                UserIntent.CancelConversationalModelDownload -> cancelConversationalModelDownload()
                is UserIntent.FindObject -> {
                    requestedObject = intent.name
                    describeAheadRequested = false
                    respond("Buscaré ${intent.name} y te avisaré cuando lo detecte", AssistantState.SEARCHING_OBJECT)
                }
                is UserIntent.ChangeSpeechRate -> { speech.changeRate(intent.faster); respond(if (intent.faster) "Hablaré más rápido." else "Hablaré más lento.") }
                UserIntent.Sos -> requestSos()
                UserIntent.Clarification -> respond("Necesito un poco más de información. Puedes decir, por ejemplo, describe lo que ves, lee este texto o identifica el color.")
                is UserIntent.Conversation -> converse(intent.text)
            }
        }
    }

    private fun handleContactFlow(result: ContactFlowResult) {
        when (result) {
            is ContactFlowResult.Prompt -> respond(result.message)
            is ContactFlowResult.Invalid -> respond(result.message, AssistantState.ERROR)
            ContactFlowResult.Cancelled -> respond("Registro de contacto cancelado.")
            ContactFlowResult.NotHandled -> Unit
            is ContactFlowResult.ReadyToSave -> viewModelScope.launch {
                dao.savePrimaryContact(EmergencyContactEntity(name = result.name, phone = result.phone, isPrimary = true))
                respond(result.message)
            }
        }
    }

    private fun beginVisualRequest(request: VisualRequest, message: String) {
        describeAheadRequested = true
        visualRequest = request
        visualResultFreshness.beginRequest(SystemClock.elapsedRealtime())
        requestedObject = null
        visualTimeout?.cancel()
        respond(message, AssistantState.SEARCHING_OBJECT)
        visualTimeout = viewModelScope.launch {
            delay(12_000)
            if (describeAheadRequested && visualRequest == request) {
                visualResultFreshness.cancel(SystemClock.elapsedRealtime())
                describeAheadRequested = false
                visualRequest = null
                respond("No pude completar el análisis visual a tiempo. Comprueba que la cámara esté libre e inténtalo de nuevo.", AssistantState.ERROR)
            }
        }
    }

    private fun activateGuide() {
        val connectionInProgress = mutable.value.sensorConnectionStatus.phase in setOf(
            BleConnectionPhase.SEARCHING,
            BleConnectionPhase.DEVICE_FOUND,
            BleConnectionPhase.CONNECTING,
            BleConnectionPhase.DISCOVERING_SERVICES,
            BleConnectionPhase.ENABLING_NOTIFICATIONS,
            BleConnectionPhase.RECONNECTING,
        )
        if (!mutable.value.sensorConnected && !connectionInProgress) requestSensorConnect()

        visualResultFreshness.cancel(SystemClock.elapsedRealtime())
        describeAheadRequested = false
        visualRequest = null
        visualTimeout?.cancel()
        requestedObject = null
        firstMeasurementAnnounced = false
        sceneAnnouncementStabilizer.reset()
        mutable.value = mutable.value.copy(readingMode = ReadingMode.NONE)
        respond(
            "Guía activa. Te diré los objetos y obstáculos que detecte a la izquierda, al frente o a la derecha. Mantén tu bastón o perro guía.",
            AssistantState.WALKING,
        )
    }

    private fun respondSensorStatus(text: String, isError: Boolean = false) {
        val guideActive = mutable.value.state == AssistantState.WALKING
        val spoken = if (guideActive && isError) {
            "$text La guía visual continuará si la cámara está disponible."
        } else {
            text
        }
        val state = when {
            guideActive -> AssistantState.WALKING
            isError -> AssistantState.ERROR
            else -> AssistantState.SPEAKING
        }
        respond(spoken, state)
    }

    private fun beginCameraOperation(state: AssistantState, mode: ReadingMode, message: String) {
        visualTimeout?.cancel()
        mutable.value = mutable.value.copy(readingMode = mode)
        respond(message, state)
        visualTimeout = viewModelScope.launch {
            delay(10_000)
            if (mutable.value.state == state && mutable.value.readingMode == mode) {
                mutable.value = mutable.value.copy(readingMode = ReadingMode.NONE)
                respond("No pude obtener un resultado a tiempo. Ajusta la cámara y vuelve a intentarlo.", AssistantState.ERROR)
            }
        }
    }

    private fun describeObstacle(items: List<DetectedObject>): String {
        val nearby = items.filter { it.confidence >= .45f && it.boundingBox.height() / it.frameHeight >= 110f / 320f }
        return if (nearby.isEmpty()) {
            "No he podido identificar obstáculos con claridad. Mantén precaución y usa tu ayuda principal de movilidad."
        } else {
            "Posible obstáculo. ${sceneFormatter.describe(nearby)}. La distancia visual es aproximada."
        }
    }

    private fun freshSensorReading(now: Long = System.currentTimeMillis()): SensorReading? =
        lastSensorReading?.takeIf {
            now - it.timestamp in 0..Esp32BleSource.READING_STALE_AFTER_MS && it.confidence > .25f
        }

    private suspend fun converse(text: String) {
        val startedAt = SystemClock.elapsedRealtime()
        val target = modelManager.modelFile(ModelCatalog.localLlm)
        val partial = File(target.path + ".part")
        if (!target.isFile && partial.isFile) {
            respond("La descarga del asistente conversacional quedó incompleta. Di descarga del modelo conversacional para continuar.")
            return
        }
        if (target.isFile && !modelManager.isVerified(ModelCatalog.localLlm)) {
            Log.w("VisionGuiaPerformance", "El archivo Qwen3 existe pero no supera SHA-256")
            respond("El archivo del asistente está incompleto o no es válido. Puedes descargarlo de nuevo.")
            return
        }
        if (!target.isFile) {
            respond("El asistente conversacional no está instalado. Los comandos locales siguen disponibles. Di descarga del modelo conversacional si deseas instalarlo.")
            return
        }

        val initialized = withTimeoutOrNull(45_000L) { llm.initialize() }
        if (initialized == null) {
            Log.w("VisionGuiaPerformance", "Inicialización LiteRT-LM excedió 45 segundos")
            mutable.value = mutable.value.copy(modelStatus = "LLM con espera agotada")
            respond("La preparación del asistente tardó demasiado. Las funciones locales siguen disponibles.", AssistantState.ERROR)
            return
        }
        if (initialized.isFailure) {
            Log.w("VisionGuiaPerformance", "No se pudo iniciar el LLM local", initialized.exceptionOrNull())
            val technical = initialized.exceptionOrNull()?.message.orEmpty().lowercase()
            val message = when {
                technical.contains("out of memory") || technical.contains("allocation") || technical.contains("memory") ->
                    "El teléfono no tiene memoria suficiente para preparar el asistente. Las funciones locales siguen disponibles."
                technical.contains("unsatisfiedlink") || technical.contains("native") || technical.contains("lib") ->
                    "El asistente no es compatible con una biblioteca nativa de este teléfono."
                technical.contains("unsupported") || technical.contains("architecture") || technical.contains("abi") ->
                    "El modelo no es compatible con la arquitectura de este teléfono."
                else -> "No pude iniciar el asistente conversacional. Las funciones locales siguen disponibles."
            }
            respond(message, AssistantState.ERROR)
            return
        }
        mutable.value = mutable.value.copy(state = AssistantState.THINKING, message = "Procesando tu solicitud")
        try {
            val completed = withTimeoutOrNull(25_000L) {
                llm.generate(LlmRequest(text)).collect {
                    if (it.done) {
                        Log.i("VisionGuiaPerformance", "Respuesta LLM completada en ${SystemClock.elapsedRealtime() - startedAt}ms")
                        respond(it.text)
                    }
                }
            }
            if (completed == null) respond("La respuesta está tardando demasiado. Cancelé la operación; puedes intentarlo de nuevo.", AssistantState.ERROR)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            Log.e("VisionGuiaPerformance", "Error en inferencia LLM", error)
            respond("No pude completar la respuesta local. Los comandos básicos siguen disponibles.", AssistantState.ERROR)
        }
    }

    private fun reportConversationalModelStatus() {
        viewModelScope.launch {
            val target = modelManager.modelFile(ModelCatalog.localLlm)
            val partial = File(target.path + ".part")
            val message = when {
                modelDownloadJob?.isActive == true -> "La descarga del asistente conversacional está en progreso."
                modelManager.isVerified(ModelCatalog.localLlm) -> "El asistente conversacional está disponible y funciona sin Internet."
                partial.isFile -> "La descarga anterior quedó incompleta. Di descarga del modelo conversacional para continuar."
                target.isFile -> "El archivo del asistente no superó la verificación de integridad."
                else -> "El asistente conversacional no está instalado. Puedes descargarlo con autorización."
            }
            mutable.value = mutable.value.copy(modelStatus = message)
            respond(message)
        }
    }

    private fun prepareConversationalModel() {
        viewModelScope.launch {
            if (modelManager.isVerified(ModelCatalog.localLlm)) {
                val result = llm.initialize()
                if (result.isSuccess) respond("El asistente conversacional está preparado y disponible.")
                else {
                    Log.w("VisionGuiaPerformance", "No se pudo preparar LiteRT-LM", result.exceptionOrNull())
                    respond("No pude preparar el asistente. Las funciones locales siguen disponibles.", AssistantState.ERROR)
                }
            } else {
                reportConversationalModelStatus()
            }
        }
    }

    private fun downloadConversationalModel() {
        if (modelDownloadJob?.isActive == true) {
            respond("La descarga ya está en progreso.")
            return
        }
        modelDownloadJob = viewModelScope.launch {
            val spec = ModelCatalog.localLlm
            val target = modelManager.modelFile(spec)
            if (modelManager.isVerified(spec)) {
                mutable.value = mutable.value.copy(modelStatus = "LLM listo")
                respond("El asistente conversacional ya está descargado y listo.")
                return@launch
            }
            val freeBytes = target.parentFile?.usableSpace ?: 0L
            if (freeBytes < spec.minimumFreeBytes) {
                mutable.value = mutable.value.copy(modelStatus = "Memoria insuficiente")
                respond("No hay suficiente espacio disponible. Se necesitan al menos 700 megabytes.")
                return@launch
            }
            respond("Descargaré el asistente conversacional. Necesita Internet la primera vez y requiere unos 329 megabytes.")
            var lastPercent = -1
            try {
                modelManager.download(spec).collect { state ->
                    when (state) {
                        is ModelDownloadState.Progress -> {
                            val percent = if (state.total != null && state.total > 0L) {
                                ((state.bytes * 100L) / state.total).toInt()
                            } else -1
                            if (percent >= 0 && percent / 10 > lastPercent / 10) {
                                lastPercent = percent
                                mutable.value = mutable.value.copy(modelStatus = "Descargando LLM: $percent por ciento")
                                speech.announce("Descarga del asistente al $percent por ciento.", SpeechPriority.CONVERSATION, 0)
                            }
                        }
                        is ModelDownloadState.Ready -> {
                            llm.configure(state.file)
                            mutable.value = mutable.value.copy(modelStatus = "LLM listo")
                            respond("La descarga terminó. El asistente conversacional está disponible sin Internet.")
                        }
                        is ModelDownloadState.Failed -> {
                            Log.w("VisionGuiaPerformance", "Descarga LLM fallida: ${state.reason}")
                            mutable.value = mutable.value.copy(modelStatus = "Descarga fallida")
                            respond("No pude terminar la descarga. Puedes intentarlo de nuevo y se continuará desde el archivo parcial.", AssistantState.ERROR)
                        }
                    }
                }
            } catch (cancelled: CancellationException) {
                mutable.value = mutable.value.copy(modelStatus = "Descarga cancelada")
                respond("Descarga cancelada. El progreso parcial se conservará.")
                throw cancelled
            } catch (error: Exception) {
                Log.w("VisionGuiaPerformance", "Error inesperado al descargar LLM", error)
                mutable.value = mutable.value.copy(modelStatus = "Error de descarga")
                respond("No pude iniciar la descarga. Revisa Internet y vuelve a intentarlo.", AssistantState.ERROR)
            }
        }
    }

    private fun cancelConversationalModelDownload() {
        val active = modelDownloadJob?.isActive == true
        modelDownloadJob?.cancel()
        modelDownloadJob = null
        respond(if (active) "Descarga cancelada. El progreso parcial se conservará." else "No hay una descarga en progreso.")
    }

    private suspend fun activateSos() {
        emergency.activate { state ->
            when (state) {
                is EmergencyState.Countdown -> respond("SOS en ${state.seconds}. Di cancelar para detenerlo.", AssistantState.SOS)
                is EmergencyState.Failed -> {
                    viewModelScope.launch { telemetry.recordSos("failed", "sos_failed") }
                    respond(state.reason, AssistantState.ERROR)
                }
                EmergencyState.Sent -> {
                    viewModelScope.launch { telemetry.recordSos("sent") }
                    respond("Mensaje de emergencia enviado.", AssistantState.SOS)
                }
                EmergencyState.Cancelled -> {
                    viewModelScope.launch { telemetry.recordSos("cancelled") }
                    respond("SOS cancelado.")
                }
                EmergencyState.Idle -> Unit
            }
        }
    }

    private fun respond(text: String, state: AssistantState = AssistantState.SPEAKING) {
        settleState?.cancel()
        mutable.value = mutable.value.copy(state = state, message = text)
        speech.announce(text, if (state == AssistantState.SOS || state == AssistantState.ERROR) SpeechPriority.DANGER else SpeechPriority.CONVERSATION, 0)
        if (state == AssistantState.SPEAKING || state == AssistantState.ERROR) {
            settleState = viewModelScope.launch {
                delay((text.length * 55L).coerceIn(2_000L, 8_000L))
                if (mutable.value.message == text && mutable.value.state == state) {
                    mutable.value = mutable.value.copy(state = AssistantState.IDLE)
                }
            }
        }
    }
}
