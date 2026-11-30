package com.visionguia.voice

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.vosk.Model
import org.vosk.Recognizer
import org.vosk.SpeakerModel
import org.vosk.android.RecognitionListener
import org.vosk.android.SpeechService
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class VoskSpeechRecognitionEngine @Inject constructor() : SpeechRecognitionEngine, RecognitionListener {
    private val mutable = MutableStateFlow<SpeechRecognitionState>(SpeechRecognitionState.Idle)
    override val state: StateFlow<SpeechRecognitionState> = mutable
    @Volatile private var modelPath: String? = null
    @Volatile private var speakerModelPath: String? = null
    private var model: Model? = null
    private var speakerModel: SpeakerModel? = null
    @Volatile private var service: SpeechService? = null
    private val serviceMutex = Mutex()
    private val mutableSpeakerObservations = MutableSharedFlow<SpeakerVectorObservation>(extraBufferCapacity = 4)
    val speakerObservations: SharedFlow<SpeakerVectorObservation> = mutableSpeakerObservations.asSharedFlow()

    fun configure(path: File, speakerPath: File? = path.parentFile?.let { File(it, "vosk-spk") }) {
        modelPath = path.absolutePath
        speakerModelPath = speakerPath?.takeIf(File::isDirectory)?.absolutePath
    }

    override suspend fun startListening() = withContext(Dispatchers.IO) {
        serviceMutex.withLock {
            val path = modelPath
            if (path == null || !File(path).isDirectory) {
                mutable.value = SpeechRecognitionState.Error("Falta el modelo Vosk en el dispositivo")
                return@withLock
            }
            try {
                service?.also { service = null; it.stop() }
                val localModel = model ?: Model(path).also { model = it }
                val speakerPath = speakerModelPath
                val localSpeakerModel = if (speakerPath != null && File(speakerPath).isDirectory) {
                    speakerModel ?: SpeakerModel(speakerPath).also { speakerModel = it }
                } else null
                val recognizer = if (localSpeakerModel != null) {
                    Recognizer(localModel, 16_000f, localSpeakerModel)
                } else {
                    Recognizer(localModel, 16_000f)
                }
                val localService = SpeechService(recognizer, 16_000f)
                service = localService
                localService.startListening(this@VoskSpeechRecognitionEngine)
                mutable.value = SpeechRecognitionState.Listening
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                service?.cancel()
                service = null
                mutable.value = SpeechRecognitionState.Error(error.message ?: "No se pudo iniciar Vosk")
            }
        }
        Unit
    }

    override suspend fun stopListening() = withContext(Dispatchers.IO) {
        serviceMutex.withLock {
            service?.also { service = null; it.stop() }
            if (mutable.value is SpeechRecognitionState.Listening) mutable.value = SpeechRecognitionState.Idle
        }
    }

    override suspend fun cancel() = withContext(Dispatchers.IO) {
        serviceMutex.withLock {
            service?.also { service = null; it.cancel() }
            mutable.value = SpeechRecognitionState.Idle
        }
    }

    override fun onPartialResult(hypothesis: String?) {
        VoskResultParser.parse(hypothesis)?.text?.let { mutable.value = SpeechRecognitionState.Partial(it) }
    }
    override fun onResult(hypothesis: String?) {
        val result = VoskResultParser.parse(hypothesis) ?: return
        result.speakerObservation()?.let(mutableSpeakerObservations::tryEmit)
        result.text.takeIf(String::isNotBlank)?.let { mutable.value = SpeechRecognitionState.Final(it) }
    }
    override fun onFinalResult(hypothesis: String?) { onResult(hypothesis); service = null }
    override fun onError(exception: Exception?) { service = null; mutable.value = SpeechRecognitionState.Error(exception?.message ?: "Error de reconocimiento") }
    override fun onTimeout() { service = null; mutable.value = SpeechRecognitionState.Idle }
}
