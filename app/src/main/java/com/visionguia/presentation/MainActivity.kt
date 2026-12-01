package com.visionguia.presentation

import android.app.Activity
import android.Manifest
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.util.Log
import android.media.AudioManager
import android.media.ToneGenerator
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.Spacer
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Switch
import androidx.compose.material3.TextButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import com.visionguia.core.model.DetectedObject
import com.visionguia.performance.DevicePerformanceMonitor
import com.visionguia.performance.FrameProcessingPolicy
import com.visionguia.vision.YoloObjectDetector
import com.visionguia.vision.OnDeviceOcrEngine
import com.visionguia.vision.OnDeviceBarcodeEngine
import com.visionguia.data.settings.ThemePreference
import com.visionguia.presentation.theme.VisionGuiaTheme
import com.visionguia.sensors.BleConnectionPhase
import dagger.hilt.android.AndroidEntryPoint
import java.io.File
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.Executors

@AndroidEntryPoint
class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent { VisionGuiaScreen() }
    }
}

@Composable
private fun VisionGuiaScreen(viewModel: MainViewModel = hiltViewModel()) {
    val state by viewModel.uiState.collectAsState()
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    var permissionTick by remember { mutableIntStateOf(0) }
    var appInForeground by remember { mutableStateOf(lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) }
    val permissions = remember {
        buildList {
            add(Manifest.permission.CAMERA); add(Manifest.permission.RECORD_AUDIO)
            add(Manifest.permission.ACCESS_FINE_LOCATION)
            if (Build.VERSION.SDK_INT >= 31) { add(Manifest.permission.BLUETOOTH_SCAN); add(Manifest.permission.BLUETOOTH_CONNECT) }
            if (Build.VERSION.SDK_INT >= 33) add(Manifest.permission.POST_NOTIFICATIONS)
            add(Manifest.permission.CALL_PHONE); add(Manifest.permission.SEND_SMS)
        }.toTypedArray()
    }
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { permissionTick++ }
    val blePermissions = remember {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            arrayOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)
        } else {
            arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)
        }
    }
    val bluetoothEnableLauncher = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        if (result.resultCode == Activity.RESULT_OK) viewModel.connectSensor()
        else viewModel.onBluetoothDisabled()
    }
    val bluetoothPermissionLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        if (blePermissions.all { ContextCompat.checkSelfPermission(context, it) == PackageManager.PERMISSION_GRANTED }) {
            continueSensorConnection(context, viewModel, bluetoothEnableLauncher)
        } else {
            viewModel.onBluetoothPermissionDenied()
        }
    }
    @Suppress("UNUSED_VARIABLE")
    val observedPermissionTick = permissionTick
    val microphoneGranted = ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
    val cameraGranted = ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
    val bluetoothGranted = blePermissions.all {
        ContextCompat.checkSelfPermission(context, it) == PackageManager.PERMISSION_GRANTED
    }
    val allPermissionsGranted = permissions.all { ContextCompat.checkSelfPermission(context, it) == PackageManager.PERMISSION_GRANTED }
    VisionGuiaTheme(state.settings) {
        VisionGuiaContent(
            state = state,
            cameraGranted = cameraGranted,
            allPermissionsGranted = allPermissionsGranted,
            onRequestPermissions = { launcher.launch(permissions) },
            onStop = viewModel::stopAll,
            onRepeat = viewModel::repeat,
            onSos = viewModel::requestSos,
            onScreen = viewModel::showScreen,
            onTheme = viewModel::setTheme,
            onTextScale = viewModel::setTextScale,
            onVibration = viewModel::setVibration,
            onSoundFeedback = viewModel::setSoundFeedback,
            onCameraPreview = viewModel::setCameraPreview,
            onTelemetryConsent = viewModel::setTelemetryConsent,
            onRepeatVoiceEnrollment = viewModel::repeatVoiceEnrollment,
            onDeleteVoiceEnrollment = viewModel::deleteVoiceEnrollment,
            onConnectSensor = viewModel::requestSensorConnect,
            onDisconnectSensor = viewModel::disconnectSensor,
            onCameraUnavailable = viewModel::onCameraUnavailable,
            onDetections = { items, inferenceStartedAt -> viewModel.onDetections(items, inferenceStartedAt) },
            onVisualError = viewModel::onVisualAnalysisError,
            onText = viewModel::onOcrText,
        )
    }
    LaunchedEffect(permissionTick) {
        // Actualiza el estado después de responder a los permisos de Android.
    }

    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_RESUME -> appInForeground = true
                Lifecycle.Event.ON_PAUSE, Lifecycle.Event.ON_STOP -> appInForeground = false
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    LaunchedEffect(
        appInForeground,
        state.screen,
        state.settings.onboardingComplete,
        microphoneGranted,
        bluetoothGranted,
    ) {
        viewModel.onAppSessionChanged(
            foreground = appInForeground,
            home = state.screen == AppScreen.HOME,
            microphonePermissionGranted = microphoneGranted,
            bluetoothPermissionGranted = bluetoothGranted,
        )
    }

    LaunchedEffect(bluetoothGranted) {
        viewModel.onBluetoothPermissionChanged(bluetoothGranted)
    }
    LaunchedEffect(Unit) {
        viewModel.sensorConnectRequests.collect {
            val allBlePermissionsGranted = blePermissions.all {
                ContextCompat.checkSelfPermission(context, it) == PackageManager.PERMISSION_GRANTED
            }
            if (allBlePermissionsGranted) continueSensorConnection(context, viewModel, bluetoothEnableLauncher)
            else bluetoothPermissionLauncher.launch(blePermissions)
        }
    }
}

private fun continueSensorConnection(
    context: android.content.Context,
    viewModel: MainViewModel,
    bluetoothEnableLauncher: androidx.activity.result.ActivityResultLauncher<Intent>,
) {
    val adapter = context.getSystemService(BluetoothManager::class.java)?.adapter
    when {
        adapter == null -> viewModel.onBluetoothUnavailable()
        !adapter.isEnabled -> bluetoothEnableLauncher.launch(Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE))
        else -> viewModel.connectSensor()
    }
}

@Composable
internal fun VisionGuiaContent(
    state: MainUiState,
    cameraGranted: Boolean,
    allPermissionsGranted: Boolean,
    onRequestPermissions: () -> Unit,
    onStop: () -> Unit,
    onRepeat: () -> Unit,
    onSos: () -> Unit,
    onScreen: (AppScreen) -> Unit,
    onTheme: (ThemePreference) -> Unit,
    onTextScale: (Float) -> Unit,
    onVibration: (Boolean) -> Unit,
    onSoundFeedback: (Boolean) -> Unit,
    onCameraPreview: (Boolean) -> Unit,
    onTelemetryConsent: (Boolean) -> Unit,
    onCameraUnavailable: () -> Unit,
    onDetections: (List<DetectedObject>, Long) -> Unit,
    onText: (String) -> Unit,
    onVisualError: (String) -> Unit = {},
    onConnectSensor: () -> Unit = {},
    onDisconnectSensor: () -> Unit = {},
    onRepeatVoiceEnrollment: () -> Unit = {},
    onDeleteVoiceEnrollment: () -> Unit = {},
) {
    val haptic = LocalHapticFeedback.current
    val tone = remember { ToneGenerator(AudioManager.STREAM_ACCESSIBILITY, 55) }
    DisposableEffect(tone) { onDispose { tone.release() } }
    fun feedback(danger: Boolean = false) {
        if (state.settings.vibration) haptic.performHapticFeedback(if (danger) HapticFeedbackType.LongPress else HapticFeedbackType.TextHandleMove)
        if (state.settings.soundFeedback) tone.startTone(if (danger) ToneGenerator.TONE_PROP_NACK else ToneGenerator.TONE_PROP_BEEP, 100)
    }

    val visionActive = state.state in setOf(
        com.visionguia.core.model.AssistantState.WALKING,
        com.visionguia.core.model.AssistantState.NAVIGATING,
        com.visionguia.core.model.AssistantState.SEARCHING_OBJECT,
        com.visionguia.core.model.AssistantState.READING,
        com.visionguia.core.model.AssistantState.ANALYZING_ENVIRONMENT,
    ) || (state.screen == AppScreen.HOME && state.settings.onboardingComplete)
    val diagnosticPreview = state.screen == AppScreen.SETTINGS && state.settings.cameraPreview
    LaunchedEffect(visionActive, cameraGranted) { if (visionActive && !cameraGranted) onCameraUnavailable() }

    Surface(modifier = Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
        Box(
            Modifier.fillMaxSize().pointerInput(Unit) {
                detectTapGestures(
                    onLongPress = { feedback(); onRepeat() },
                )
            }.semantics {
                stateDescription = assistantStateLabel(state.state)
            },
        ) {
            if (state.onboardingActive) {
                OnboardingScreen(
                    state = state,
                    permissionsGranted = allPermissionsGranted,
                    onRequestPermissions = { feedback(); onRequestPermissions() },
                    onRepeat = { feedback(); onRepeat() },
                )
            } else when (state.screen) {
                AppScreen.HOME -> HomeScreen(
                    state, allPermissionsGranted,
                    onPermissions = { feedback(); onRequestPermissions() },
                    onStop = { feedback(); onStop() },
                    onRepeat = { feedback(); onRepeat() },
                    onSos = { feedback(true); onSos() },
                    onSettings = { onScreen(AppScreen.SETTINGS) },
                    onHelp = { onScreen(AppScreen.HELP) },
                )
                AppScreen.SETTINGS -> SettingsScreen(
                    state, onScreen, onTheme, onTextScale, onVibration, onSoundFeedback, onCameraPreview, onTelemetryConsent,
                    onConnectSensor, onDisconnectSensor, onRepeatVoiceEnrollment, onDeleteVoiceEnrollment,
                    preview = {
                        if (diagnosticPreview && cameraGranted) {
                            CameraAnalysis(
                                modifier = Modifier.fillMaxWidth().heightIn(min = 160.dp, max = 220.dp),
                                assistantState = state.state,
                                readingMode = state.readingMode,
                                envMode = state.state == com.visionguia.core.model.AssistantState.ANALYZING_ENVIRONMENT,
                                showPreview = true,
                                onDetections = onDetections,
                                onText = onText,
                                onVisualError = onVisualError,
                            )
                        }
                    },
                )
                AppScreen.HELP -> HelpScreen { onScreen(AppScreen.HOME) }
            }
            if (visionActive && cameraGranted && !diagnosticPreview) {
                CameraAnalysis(
                    modifier = Modifier.size(1.dp),
                    assistantState = state.state,
                    readingMode = state.readingMode,
                    envMode = state.state == com.visionguia.core.model.AssistantState.ANALYZING_ENVIRONMENT,
                    showPreview = false,
                    onDetections = onDetections,
                    onText = onText,
                    onVisualError = onVisualError,
                )
            }
        }
    }
}

@Composable
private fun OnboardingScreen(
    state: MainUiState,
    permissionsGranted: Boolean,
    onRequestPermissions: () -> Unit,
    onRepeat: () -> Unit,
) {
    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 24.dp, vertical = 32.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(20.dp),
    ) {
        Text(
            "Bienvenida a VisiónGuía",
            style = MaterialTheme.typography.headlineMedium,
            fontWeight = FontWeight.Bold,
            modifier = Modifier.semantics { heading() },
        )
        Card(
            Modifier.fillMaxWidth(),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.primaryContainer),
        ) {
            Column(Modifier.padding(24.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(
                    "Registro inicial",
                    style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.SemiBold,
                )
                Text(state.message, style = MaterialTheme.typography.titleMedium)
                if (state.partialText.isNotBlank()) {
                    Text("Escuché: ${state.partialText}", style = MaterialTheme.typography.bodyLarge)
                }
            }
        }
        if (!permissionsGranted) {
            Button(
                onClick = onRequestPermissions,
                modifier = Modifier.fillMaxWidth().heightIn(min = 64.dp),
            ) {
                Text("Permitir micrófono y cámara")
            }
        } else {
            OutlinedButton(
                onClick = onRepeat,
                modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp),
            ) {
                Text("Repetir la pregunta")
            }
        }
    }
}

@Composable
private fun HomeScreen(
    state: MainUiState,
    permissionsGranted: Boolean,
    onPermissions: () -> Unit,
    onStop: () -> Unit,
    onRepeat: () -> Unit,
    onSos: () -> Unit,
    onSettings: () -> Unit,
    onHelp: () -> Unit,
) {
    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 24.dp, vertical = 20.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(18.dp),
    ) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
            Text("VisionGuía", style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.Bold, modifier = Modifier.semantics { heading() })
            TextButton(onClick = onSettings, modifier = Modifier.heightIn(min = 48.dp)) { Text("Configuración") }
        }
        Card(
            Modifier.fillMaxWidth().semantics {
                contentDescription = "Estado del asistente: ${assistantStateLabel(state.state)}. ${state.message}"
            },
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.primaryContainer),
        ) {
            Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(assistantStateLabel(state.state), style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold)
                Text(state.message, style = MaterialTheme.typography.bodyLarge)
                if (state.partialText.isNotBlank()) Text("Escuché: ${state.partialText}", style = MaterialTheme.typography.bodyMedium)
                if (state.pendingConfirmation != null) Text("Esperando confirmación: ${state.pendingConfirmation}", style = MaterialTheme.typography.labelLarge)
            }
        }
        if (!permissionsGranted) {
            Button(onClick = onPermissions, modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp).semantics { contentDescription = "Revisar permisos necesarios en Android" }) {
                Text("Revisar permisos")
            }
        }
        Card(
            Modifier.fillMaxWidth().semantics {
                contentDescription = "Asistencia continua. Micrófono y cámara activos mientras estás en Inicio."
            },
        ) {
            Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("Asistencia continua", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold)
                Text("Puedes hablar sin pulsar ningún botón. La cámara analiza el entorno aunque la vista previa esté oculta.")
            }
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            OutlinedButton(onClick = onStop, modifier = Modifier.weight(1f).heightIn(min = 56.dp).semantics { contentDescription = "Detener la acción y la voz" }) { Text("Detener") }
            OutlinedButton(onClick = onRepeat, modifier = Modifier.weight(1f).heightIn(min = 56.dp).semantics { contentDescription = "Repetir la última respuesta" }) { Text("Repetir") }
        }
        Button(
            onClick = onSos,
            modifier = Modifier.fillMaxWidth().heightIn(min = 64.dp).semantics { contentDescription = "Iniciar emergencia SOS. Requiere confirmación" },
            colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error, contentColor = MaterialTheme.colorScheme.onError),
        ) { Text("SOS · Emergencia", style = MaterialTheme.typography.titleMedium) }
        Card(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("Sensor", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold)
                Text(
                    state.sensorConnectionStatus.label,
                    style = MaterialTheme.typography.bodyLarge,
                    modifier = Modifier.semantics {
                        contentDescription = "Estado del sensor: ${state.sensorConnectionStatus.label}"
                    },
                )
                state.lastDistanceCm?.let { distance ->
                    val rounded = kotlin.math.round(distance).toInt()
                    Text(
                        "Última distancia: $rounded centímetros",
                        style = MaterialTheme.typography.headlineSmall,
                        fontWeight = FontWeight.Bold,
                        modifier = Modifier.semantics {
                            contentDescription = "Última distancia disponible: $rounded centímetros"
                        },
                    )
                }
            }
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            TextButton(onClick = onHelp, modifier = Modifier.heightIn(min = 48.dp)) { Text("Ayuda") }
            TextButton(onClick = onSettings, modifier = Modifier.heightIn(min = 48.dp)) { Text("Ajustes") }
        }
    }
}

@Composable
private fun SettingsScreen(
    state: MainUiState,
    onScreen: (AppScreen) -> Unit,
    onTheme: (ThemePreference) -> Unit,
    onTextScale: (Float) -> Unit,
    onVibration: (Boolean) -> Unit,
    onSoundFeedback: (Boolean) -> Unit,
    onCameraPreview: (Boolean) -> Unit,
    onTelemetryConsent: (Boolean) -> Unit,
    onConnectSensor: () -> Unit,
    onDisconnectSensor: () -> Unit,
    onRepeatVoiceEnrollment: () -> Unit,
    onDeleteVoiceEnrollment: () -> Unit,
    preview: @Composable () -> Unit,
) {
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(24.dp), verticalArrangement = Arrangement.spacedBy(18.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            TextButton(onClick = { onScreen(AppScreen.HOME) }, modifier = Modifier.heightIn(min = 48.dp)) { Text("Volver") }
            Text("Configuración accesible", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold, modifier = Modifier.semantics { heading() })
        }
        Text("Apariencia", style = MaterialTheme.typography.titleLarge)
        listOf(
            ThemePreference.SYSTEM to "Usar tema del sistema",
            ThemePreference.LIGHT to "Modo claro",
            ThemePreference.DARK to "Modo oscuro",
            ThemePreference.HIGH_CONTRAST to "Alto contraste",
        ).forEach { (theme, label) ->
            OutlinedButton(
                onClick = { onTheme(theme) },
                modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp).semantics { stateDescription = if (state.settings.theme == theme) "Seleccionado" else "No seleccionado" },
                colors = if (state.settings.theme == theme) ButtonDefaults.outlinedButtonColors(containerColor = MaterialTheme.colorScheme.primaryContainer) else ButtonDefaults.outlinedButtonColors(),
            ) { Text(label) }
        }
        Text("Tamaño del texto", style = MaterialTheme.typography.titleLarge)
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            listOf(1f to "Normal", 1.25f to "Grande", 1.5f to "Muy grande").forEach { (scale, label) ->
                OutlinedButton(onClick = { onTextScale(scale) }, modifier = Modifier.weight(1f).heightIn(min = 52.dp)) { Text(label, textAlign = TextAlign.Center) }
            }
        }
        SettingSwitch("Vibración", "Confirma acciones con respuesta háptica.", state.settings.vibration, onVibration)
        SettingSwitch("Sonidos de interacción", "Emite tonos breves al usar controles.", state.settings.soundFeedback, onSoundFeedback)
        Text("Privacidad y datos", style = MaterialTheme.typography.titleLarge)
        SettingSwitch(
            "Compartir telemetría opcional",
            "Desactivado por defecto. Envía solo eventos de seguridad y funcionamiento; nunca imágenes, audio, conversaciones, contactos ni ubicación.",
            state.settings.telemetryConsent,
            onTelemetryConsent,
        )
        Text("Perfil de voz", style = MaterialTheme.typography.titleLarge)
        Text("Solo se guarda una plantilla acústica privada, nunca el audio grabado.")
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            OutlinedButton(
                onClick = onRepeatVoiceEnrollment,
                modifier = Modifier.weight(1f).heightIn(min = 52.dp),
            ) { Text("Registrar otra vez") }
            OutlinedButton(
                onClick = onDeleteVoiceEnrollment,
                modifier = Modifier.weight(1f).heightIn(min = 52.dp),
            ) { Text("Eliminar perfil") }
        }
        Text("Sensor de proximidad", style = MaterialTheme.typography.titleLarge)
        Text(
            state.sensorConnectionStatus.label,
            style = MaterialTheme.typography.bodyLarge,
            modifier = Modifier.semantics {
                contentDescription = "Estado del sensor: ${state.sensorConnectionStatus.label}"
                stateDescription = state.sensorConnectionStatus.label
            },
        )
        val connectionPending = state.sensorConnectionStatus.phase in setOf(
            BleConnectionPhase.SEARCHING,
            BleConnectionPhase.DEVICE_FOUND,
            BleConnectionPhase.CONNECTING,
            BleConnectionPhase.DISCOVERING_SERVICES,
            BleConnectionPhase.ENABLING_NOTIFICATIONS,
            BleConnectionPhase.RECONNECTING,
        )
        OutlinedButton(
            onClick = {
                if (state.sensorConnected || connectionPending) onDisconnectSensor() else onConnectSensor()
            },
            modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp).semantics {
                contentDescription = if (state.sensorConnected || connectionPending) "Desconectar o cancelar la conexión del sensor" else "Conectar el sensor de proximidad ESP32"
            },
        ) {
            Text(if (state.sensorConnected || connectionPending) "Desconectar sensor" else "Conectar sensor")
        }
        SettingSwitch("Vista previa de diagnóstico", "Muestra la cámara solo en esta pantalla para asistencia técnica.", state.settings.cameraPreview, onCameraPreview)
        Text("La vista previa no es necesaria para el análisis. Se oculta en la pantalla principal.", style = MaterialTheme.typography.bodyMedium)
        preview()
    }
}

@Composable
private fun SettingSwitch(label: String, description: String, checked: Boolean, onChecked: (Boolean) -> Unit) {
    Card(Modifier.fillMaxWidth()) {
        Row(Modifier.fillMaxWidth().padding(16.dp), horizontalArrangement = Arrangement.spacedBy(16.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) { Text(label, style = MaterialTheme.typography.titleMedium); Text(description, style = MaterialTheme.typography.bodyMedium) }
            Switch(checked = checked, onCheckedChange = onChecked, modifier = Modifier.semantics { contentDescription = label })
        }
    }
}

@Composable
private fun HelpScreen(onBack: () -> Unit) {
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(24.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
        TextButton(onClick = onBack, modifier = Modifier.heightIn(min = 48.dp)) { Text("Volver") }
        Text("Ayuda de voz", style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.Bold, modifier = Modifier.semantics { heading() })
        Text("Habla con naturalidad. No necesitas memorizar frases exactas.", style = MaterialTheme.typography.bodyLarge)
        listOf(
            "Percepción" to "¿Qué tengo al frente? · Describe mi entorno · ¿Hay algún obstáculo?",
            "Lectura" to "Lee este texto · Lee el código de barras · ¿Qué color es esto?",
            "Emergencia" to "Registra un contacto de emergencia · Activa el SOS · Cancela",
            "Control" to "Repite lo último · Detente · Habla más lento",
        ).forEach { (title, example) -> Card(Modifier.fillMaxWidth()) { Column(Modifier.padding(18.dp)) { Text(title, style = MaterialTheme.typography.titleMedium); Text(example) } } }
        Text("Las detecciones y distancias pueden contener errores. Usa siempre tu bastón, perro guía u otra ayuda principal de movilidad.", style = MaterialTheme.typography.bodyLarge)
    }
}

private fun assistantStateLabel(state: com.visionguia.core.model.AssistantState): String = when (state) {
    com.visionguia.core.model.AssistantState.IDLE -> "Asistente disponible"
    com.visionguia.core.model.AssistantState.LISTENING -> "Escuchando"
    com.visionguia.core.model.AssistantState.PROCESSING, com.visionguia.core.model.AssistantState.THINKING -> "Procesando tu solicitud"
    com.visionguia.core.model.AssistantState.SPEAKING -> "Respondiendo"
    com.visionguia.core.model.AssistantState.WALKING -> "Modo caminar activo"
    com.visionguia.core.model.AssistantState.NAVIGATING -> "Navegación activa"
    com.visionguia.core.model.AssistantState.READING -> "Leyendo con la cámara"
    com.visionguia.core.model.AssistantState.SEARCHING_OBJECT, com.visionguia.core.model.AssistantState.ANALYZING_ENVIRONMENT -> "Analizando el entorno"
    com.visionguia.core.model.AssistantState.SOS -> "Esperando confirmación de emergencia"
    com.visionguia.core.model.AssistantState.ERROR -> "Necesito tu atención"
}

@Composable
private fun CameraAnalysis(
    modifier: Modifier,
    assistantState: com.visionguia.core.model.AssistantState,
    readingMode: ReadingMode,
    envMode: Boolean,
    showPreview: Boolean,
    onDetections: (List<DetectedObject>, Long) -> Unit,
    onText: (String) -> Unit,
    onVisualError: (String) -> Unit,
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val executor = remember { Executors.newSingleThreadExecutor() }
    val frameConverter = remember { RgbaFrameConverter() }
    val model = remember { File(context.filesDir, "models/yolov8n.onnx") }
    val detector = remember { AtomicReference<YoloObjectDetector?>(null) }
    val detectorInitializationAttempted = remember { AtomicBoolean(false) }
    val detectorErrorReported = remember { AtomicBoolean(false) }
    val performanceMonitor = remember(context) { DevicePerformanceMonitor(context) }
    val ocr = remember { OnDeviceOcrEngine() }
    val barcode = remember { OnDeviceBarcodeEngine() }
    val envAnalyzer = remember { com.visionguia.vision.ColorAndLightAnalyzer() }
    val previewView = remember(context) {
        PreviewView(context).apply { scaleType = PreviewView.ScaleType.FILL_CENTER }
    }
    val isReading = readingMode != ReadingMode.NONE
    val isActiveVision = assistantState in setOf(
        com.visionguia.core.model.AssistantState.WALKING,
        com.visionguia.core.model.AssistantState.NAVIGATING,
        com.visionguia.core.model.AssistantState.SEARCHING_OBJECT,
    )
    val mode = remember { AtomicReference(Triple(readingMode, envMode, isActiveVision)) }
    val detectionsCallback = remember { AtomicReference(onDetections) }
    val textCallback = remember { AtomicReference(onText) }
    SideEffect {
        mode.set(Triple(readingMode, envMode, isActiveVision))
        detectionsCallback.set(onDetections)
        textCallback.set(onText)
    }
    if (showPreview) AndroidView(factory = { previewView }, modifier = modifier)

    DisposableEffect(previewView, lifecycleOwner, executor, showPreview) {
        val active = AtomicBoolean(true)
        var boundProvider: ProcessCameraProvider? = null
        var boundAnalysis: ImageAnalysis? = null
        var boundPreview: Preview? = null
        val providerFuture = ProcessCameraProvider.getInstance(context)
        providerFuture.addListener({
            if (!active.get()) return@addListener
            try {
                val provider = providerFuture.get()
                val preview = if (showPreview) Preview.Builder().build().also { it.surfaceProvider = previewView.surfaceProvider } else null
                val analysis = ImageAnalysis.Builder().setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                    .setTargetResolution(android.util.Size(640, 480))
                    .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_RGBA_8888).build()
                var lastFrame = 0L
                var lastVisualLog = 0L
                val frameLogged = AtomicBoolean(false)
                val readingInFlight = AtomicBoolean(false)
                analysis.setAnalyzer(executor) { image ->
                var frameProcessed = false
                var elapsedMs = 0L
                var releaseReadingSlotOnExit = false
                try {
                    if (!active.get()) return@setAnalyzer
                    if (frameLogged.compareAndSet(false, true)) {
                        Log.i(
                            "VisionGuiaCamera",
                            "Primer frame recibido ${image.width}x${image.height} rotation=${image.imageInfo.rotationDegrees} preview=$showPreview",
                        )
                    }
                    val now = System.currentTimeMillis()
                    val frameElapsed = android.os.SystemClock.elapsedRealtime()
                    val (activeReadingMode, environmentMode, activeMode) = mode.get()
                    val readingActive = activeReadingMode != ReadingMode.NONE
                    val thermalStatus = performanceMonitor.thermalStatus
                    val interval = FrameProcessingPolicy.intervalMs(
                        readingActive,
                        environmentMode,
                        activeMode,
                        thermalStatus,
                    )
                    if (frameElapsed - lastFrame >= interval && (!readingActive || readingInFlight.compareAndSet(false, true))) {
                        releaseReadingSlotOnExit = readingActive
                        lastFrame = frameElapsed
                        val inferenceStartedAt = frameElapsed
                        frameProcessed = true
                        val bitmap = frameConverter.toBitmap(image)
                        if (readingActive) {
                            val finishReading = {
                                performanceMonitor.recordInference(android.os.SystemClock.elapsedRealtime() - inferenceStartedAt)
                                readingInFlight.set(false)
                            }
                            releaseReadingSlotOnExit = false
                            try {
                                when (activeReadingMode) {
                                    ReadingMode.TEXT -> ocr.process(bitmap) { result ->
                                        try { result.getOrNull()?.takeIf(String::isNotBlank)?.let(textCallback.get()) }
                                        finally { bitmap.recycle(); finishReading() }
                                    }
                                    ReadingMode.BARCODE -> barcode.process(bitmap) { result ->
                                        try {
                                            result.getOrNull()?.firstOrNull()?.let { code ->
                                                val warning = if (code.isUrl) "Enlace detectado, no se abrirá automáticamente: " else "Código detectado: "
                                                textCallback.get()(warning + code.displayValue.take(500))
                                            }
                                        } finally { bitmap.recycle(); finishReading() }
                                    }
                                    ReadingMode.NONE -> { bitmap.recycle(); finishReading() }
                                }
                            } catch (error: Exception) {
                                bitmap.recycle(); finishReading(); throw error
                            }
                        } else if (environmentMode) {
                            try {
                                val envResult = envAnalyzer.analyze(bitmap)
                                textCallback.get()(envResult)
                            } finally {
                                bitmap.recycle()
                            }
                        } else {
                            try {
                                if (model.isFile) {
                                    if (detector.get() == null && !detectorInitializationAttempted.get()) {
                                        Log.i("VisionGuiaCamera", "Inicializando detector YOLO")
                                    }
                                    val localDetector = detector.get() ?: if (detectorInitializationAttempted.compareAndSet(false, true)) {
                                        runCatching { YoloObjectDetector(model, COCO_LABELS) }
                                            .onFailure { Log.e("VisionGuiaCamera", "No se pudo inicializar YOLO", it) }
                                            .getOrNull()
                                            ?.also(detector::set)
                                    } else null
                                    if (localDetector == null) {
                                        if (detectorErrorReported.compareAndSet(false, true)) {
                                            onVisualError("No se pudo inicializar el detector YOLO")
                                        }
                                    } else {
                                        val detections = localDetector.detect(bitmap, now)
                                        detectorErrorReported.set(false)
                                        detectionsCallback.get()(detections, inferenceStartedAt)
                                        if (frameElapsed - lastVisualLog >= 2_500L) {
                                            lastVisualLog = frameElapsed
                                            Log.i(
                                                "VisionGuiaCamera",
                                                "YOLO detecciones=${detections.size} " +
                                                    "resultados=${detections.take(5).joinToString { "${it.label}:${"%.2f".format(java.util.Locale.US, it.confidence)}" }} " +
                                                    "infer=${android.os.SystemClock.elapsedRealtime() - inferenceStartedAt}ms thermal=$thermalStatus",
                                            )
                                        }
                                    }
                                } else if (detectorErrorReported.compareAndSet(false, true)) {
                                    Log.e("VisionGuiaCamera", "No existe el modelo YOLO en ${model.absolutePath}")
                                    onVisualError("No está disponible el modelo visual")
                                }
                            } finally {
                                bitmap.recycle()
                            }
                        }
                        elapsedMs = android.os.SystemClock.elapsedRealtime() - inferenceStartedAt
                        if (!readingActive) performanceMonitor.recordInference(elapsedMs)
                        if (elapsedMs >= 1_000L) Log.i("VisionGuiaCamera", "Procesamiento de fotograma: ${elapsedMs}ms")
                    }
                } catch (error: Exception) {
                    Log.e("VisionGuiaCamera", "Error procesando fotograma", error)
                    if (detectorErrorReported.compareAndSet(false, true)) {
                        onVisualError(error.message ?: "Error procesando fotograma")
                    }
                } finally {
                    image.close()
                    if (releaseReadingSlotOnExit) readingInFlight.set(false)
                    performanceMonitor.recordFrame(frameProcessed)
                }
                }
                if (preview != null) provider.bindToLifecycle(lifecycleOwner, CameraSelector.DEFAULT_BACK_CAMERA, preview, analysis)
                else provider.bindToLifecycle(lifecycleOwner, CameraSelector.DEFAULT_BACK_CAMERA, analysis)
                boundProvider = provider
                boundAnalysis = analysis
                boundPreview = preview
                Log.i("VisionGuiaCamera", "CameraX trasera enlazada preview=$showPreview")
            } catch (error: Exception) {
                Log.e("VisionGuiaCamera", "No se pudo enlazar CameraX", error)
                onVisualError("La cámara no está disponible: ${error.message}")
            }
        }, ContextCompat.getMainExecutor(context))

        onDispose {
            active.set(false)
            val provider = boundProvider
            val preview = boundPreview
            val analysis = boundAnalysis
            analysis?.clearAnalyzer()
            if (provider != null && analysis != null) {
                if (preview != null) provider.unbind(preview, analysis) else provider.unbind(analysis)
            }
            performanceMonitor.close()
            executor.execute {
                detector.getAndSet(null)?.close()
                ocr.close()
                barcode.close()
                frameConverter.release()
            }
            executor.shutdown()
        }
    }
}

private class RgbaFrameConverter {
    private var pixels = IntArray(0)

    fun toBitmap(image: androidx.camera.core.ImageProxy): android.graphics.Bitmap {
        val width = image.width
        val height = image.height
        if (pixels.size != width * height) pixels = IntArray(width * height)
        val plane = image.planes[0]
        val buffer = plane.buffer.apply { rewind() }
        for (y in 0 until height) for (x in 0 until width) {
            val sourceIndex = y * plane.rowStride + x * plane.pixelStride
            if (sourceIndex + 3 < buffer.limit()) pixels[y * width + x] = android.graphics.Color.argb(
                buffer.get(sourceIndex + 3).toInt() and 255,
                buffer.get(sourceIndex).toInt() and 255,
                buffer.get(sourceIndex + 1).toInt() and 255,
                buffer.get(sourceIndex + 2).toInt() and 255,
            )
        }
        val source = android.graphics.Bitmap.createBitmap(
            pixels,
            width,
            height,
            android.graphics.Bitmap.Config.ARGB_8888,
        )
        val rotation = image.imageInfo.rotationDegrees
        if (rotation == 0) return source
        val matrix = android.graphics.Matrix().apply { postRotate(rotation.toFloat()) }
        return android.graphics.Bitmap.createBitmap(source, 0, 0, width, height, matrix, true).also {
            source.recycle()
        }
    }

    fun release() {
        pixels = IntArray(0)
    }
}

private val COCO_LABELS = listOf("persona","bicicleta","auto","motocicleta","avión","autobús","tren","camión","bote","semáforo","hidrante","señal de pare","parquímetro","banca","pájaro","gato","perro","caballo","oveja","vaca","elefante","oso","cebra","jirafa","mochila","paraguas","bolso","corbata","maleta","frisbee","esquís","snowboard","pelota","cometa","bate","guante","skateboard","tabla de surf","raqueta","botella","copa","taza","tenedor","cuchillo","cuchara","tazón","plátano","manzana","sándwich","naranja","brócoli","zanahoria","hot dog","pizza","dona","pastel","silla","sofá","planta","cama","mesa","inodoro","televisor","laptop","mouse","control remoto","teclado","celular","microondas","horno","tostadora","lavabo","refrigerador","libro","reloj","florero","tijeras","oso de peluche","secador","cepillo de dientes")
