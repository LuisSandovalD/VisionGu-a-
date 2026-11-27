package com.visionguia.presentation

import android.content.Context
import android.os.Build
import android.os.SystemClock
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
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
import com.visionguia.domain.assistant.ContactFlowResult
import com.visionguia.domain.assistant.ContactFlowState
import com.visionguia.domain.assistant.IntentRouter
import com.visionguia.domain.assistant.UserIntent
import com.visionguia.domain.assistant.VoiceContactFlow
import com.visionguia.domain.vision.SceneDescriptionFormatter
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
    val readingMode: ReadingMode = ReadingMode.NONE,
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
) : ViewModel() {
    private val router = IntentRouter()
    private val mutable = MutableStateFlow(MainUiState())
    val uiState: StateFlow<MainUiState> = mutable.asStateFlow()
    private val mutableSensorConnectRequests = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
    val sensorConnectRequests = mutableSensorConnectRequests
    private var processing: Job? = null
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

    private val proximityAlertPolicy = ProximityAlertPolicy()
    private var lastSensorReading: SensorReading? = null
    private var modelDownloadJob: Job? = null

    init {
        val models = File(context.filesDir, "models").apply { mkdirs() }
        val llmFile = File(models, "qwen3-0.6b-int4.litertlm")
        llm.configure(llmFile)
        viewModelScope.launch {
            mutable.value = mutable.value.copy(modelStatus = "Preparando modelos locales")
            bundledModels.install().fold(
                onSuccess = { installed ->
                    vosk.configure(installed.voskDirectory)
                    updateModelStatus(models)
                },
                onFailure = { mutable.value = mutable.value.copy(modelStatus = "Error de modelos incluidos: ${it.message}") },
            )
        }
        viewModelScope.launch {
            recognition.state.collectLatest { state ->
                when (state) {
                    SpeechRecognitionState.Idle -> mutable.value = mutable.value.copy(state = AssistantState.IDLE, partialText = "")
                    SpeechRecognitionState.Listening -> mutable.value = mutable.value.copy(state = AssistantState.LISTENING, message = "Escuchando")
                    is SpeechRecognitionState.Partial -> mutable.value = mutable.value.copy(partialText = state.text)
                    is SpeechRecognitionState.Final -> if (state.text.isNotBlank()) process(state.text)
                    is SpeechRecognitionState.Error -> respond(state.message, AssistantState.ERROR)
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
                Log.i("VisionGuiaBLE", "Estado de conexión=${status.phase}; ${status.label}")
                if (sensorConnectFeedbackPending) {
                    when (status.phase) {
                        BleConnectionPhase.CONNECTED_NO_DATA -> {
                            sensorConnectFeedbackPending = false
                            respond("Sensor conectado. Todavía no hay una medición válida.")
                        }
                        BleConnectionPhase.CONNECTED -> {
                            sensorConnectFeedbackPending = false
                            respond("Sensor conectado correctamente. Estoy recibiendo mediciones.")
                        }
                        BleConnectionPhase.ERROR,
                        BleConnectionPhase.BLUETOOTH_DISABLED,
                        BleConnectionPhase.BLUETOOTH_UNAVAILABLE,
                        BleConnectionPhase.PERMISSION_REQUIRED -> {
                            sensorConnectFeedbackPending = false
                            respond(status.label, AssistantState.ERROR)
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
                if (!it.onboardingComplete) {
                    respond("Bienvenida a VisionGuía. Toca el botón grande para hablar. También puedes hacer doble toque en la pantalla. La cámara y el audio se procesan en tu teléfono. VisionGuía complementa, no reemplaza, tu ayuda principal de movilidad.")
                    settings.completeOnboarding()
                }
            }
        }
    }

    fun onBluetoothPermissionChanged(granted: Boolean) {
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
    }

    fun requestSensorConnect() {
        sensorConnectFeedbackPending = true
        mutableSensorConnectRequests.tryEmit(Unit)
    }

    fun connectSensor() {
        if (bleStarted) {
            if (mutable.value.sensorConnected) {
                sensorConnectFeedbackPending = false
                respond(sensorConnectionResponse())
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
        respond(if (wasConnecting) "Búsqueda o conexión cancelada." else "Sensor desconectado.")
    }

    fun onBluetoothPermissionDenied() {
        sensorConnectFeedbackPending = false
        mutable.value = mutable.value.copy(
            sensorConnected = false,
            sensorConnectionStatus = BleConnectionStatus(BleConnectionPhase.PERMISSION_REQUIRED),
        )
        respond("Se necesitan permisos de Bluetooth para buscar el sensor.", AssistantState.ERROR)
    }

    fun onBluetoothDisabled() {
        sensorConnectFeedbackPending = false
        mutable.value = mutable.value.copy(
            sensorConnectionStatus = BleConnectionStatus(BleConnectionPhase.BLUETOOTH_DISABLED),
        )
        respond(BleConnectionPhase.BLUETOOTH_DISABLED.label, AssistantState.ERROR)
    }

    fun onBluetoothUnavailable() {
        sensorConnectFeedbackPending = false
        mutable.value = mutable.value.copy(
            sensorConnectionStatus = BleConnectionStatus(BleConnectionPhase.BLUETOOTH_UNAVAILABLE),
        )
        respond(BleConnectionPhase.BLUETOOTH_UNAVAILABLE.label, AssistantState.ERROR)
    }

    private fun sensorConnectionResponse(): String = when (mutable.value.sensorConnectionStatus.phase) {
        BleConnectionPhase.CONNECTED -> "El sensor está conectado y recibiendo mediciones."
        BleConnectionPhase.CONNECTED_NO_DATA -> "El sensor está conectado, pero no dispongo de una medición válida."
        else -> mutable.value.sensorConnectionStatus.label
    }

    private fun handleSensorReading(reading: SensorReading) {
        if (reading.type.name != "ULTRASONIC") return
        lastSensorReading = reading

        val distance = reading.distanceCm ?: return
        val alert = proximityAlertPolicy.evaluate(distance, System.currentTimeMillis()) ?: return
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
    fun requestSos() {
        pending = PendingAction.Sos
        mutable.value = mutable.value.copy(pendingConfirmation = "SOS")
        respond("Voy a activar el SOS. Di confirmo para continuar o cancelar para detenerlo.", AssistantState.SOS)
    }
    fun onDetections(items: List<DetectedObject>, inferenceStartedAt: Long = SystemClock.elapsedRealtime()) {
        if (!visualResultFreshness.accepts(inferenceStartedAt, describeAheadRequested)) {
            Log.d("VisionGuiaCamera", "Descartando resultado visual anterior a la solicitud")
            return
        }
        mutable.value = mutable.value.copy(detectionCount = items.size)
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
                AssistantState.LISTENING,
                AssistantState.PROCESSING,
                AssistantState.THINKING,
                AssistantState.READING,
                AssistantState.SOS,
            )
        ) return
        if (items.isEmpty()) return
        val signature = sceneFormatter.signature(items)
        if (signature.isBlank()) return
        val now = System.currentTimeMillis()
        if (signature != lastSceneSignature || now - lastSceneAnnouncementAt >= 8_000L) {
            lastSceneSignature = signature
            lastSceneAnnouncementAt = now
            speech.announce(sceneFormatter.describe(items), SpeechPriority.ENVIRONMENT, 2_500L)
        }
    }

    fun onVisualAnalysisError(reason: String) {
        Log.e("VisionGuiaCamera", "Análisis visual fallido: $reason")
        if (!describeAheadRequested) return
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
    fun onCameraUnavailable() {
        if (mutable.value.state in setOf(AssistantState.SEARCHING_OBJECT, AssistantState.READING, AssistantState.ANALYZING_ENVIRONMENT)) {
            describeAheadRequested = false; visualRequest = null; visualTimeout?.cancel()
            mutable.value = mutable.value.copy(readingMode = ReadingMode.NONE)
            respond("La cámara no está disponible. Revisa el permiso de cámara.", AssistantState.ERROR)
        }
    }

    private fun process(text: String) {
        processing?.cancel()
        processing = viewModelScope.launch {
            mutable.value = mutable.value.copy(state = AssistantState.PROCESSING, message = text, partialText = "")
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
                        PendingAction.Sos -> activateSos()
                        PendingAction.DeleteContact -> {
                            dao.deletePrimaryContact()
                            respond("Contacto de emergencia eliminado.")
                        }
                        null -> respond("No hay ninguna acción pendiente por confirmar.")
                    }
                }
                UserIntent.Cancel -> {
                    pending = null; contactFlow.cancel(); emergency.cancel()
                    mutable.value = mutable.value.copy(pendingConfirmation = null)
                    respond("Acción cancelada.")
                }
                UserIntent.Help -> respond("Puedo ayudarte con movilidad, lectura, teléfono, emergencia y configuración. Dime qué categoría quieres conocer.")
                UserIntent.Repeat -> repeat()
                UserIntent.Stop -> stopAll()
                UserIntent.Time -> respond("Son las ${phone.currentTime()}.")
                UserIntent.Date -> respond("Hoy es ${phone.currentDate()}.")
                UserIntent.Battery -> respond(phone.batteryPercent().let { if (it >= 0) "La batería está al $it por ciento." else "No pude consultar la batería." })
                UserIntent.Flashlight -> phone.setFlashlight(!flashOn).fold({ flashOn = !flashOn; respond(if (flashOn) "Linterna encendida." else "Linterna apagada.") }, { respond(it.message ?: "No pude cambiar la linterna.", AssistantState.ERROR) })
                UserIntent.WalkMode -> respond("Modo caminar activo. Mantén también tu ayuda principal de movilidad.", AssistantState.WALKING)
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
                    if (sensor?.distanceCm != null) respond("El sensor mide ${sensor.distanceCm.toInt()} centímetros al frente.")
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
                UserIntent.Sos -> { pending = PendingAction.Sos; mutable.value = mutable.value.copy(pendingConfirmation = "SOS"); respond("Voy a activar el SOS. Di confirmo para continuar o cancelar para detenerlo.", AssistantState.SOS) }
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
        lastSensorReading?.takeIf { now - it.timestamp in 0..2_000L && it.confidence > .25f }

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
                is EmergencyState.Failed -> respond(state.reason, AssistantState.ERROR)
                EmergencyState.Sent -> respond("Mensaje de emergencia enviado.", AssistantState.SOS)
                EmergencyState.Cancelled -> respond("SOS cancelado.")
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
