package com.visionguia.voice

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONObject
import org.vosk.Model
import org.vosk.Recognizer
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
    private var model: Model? = null
    @Volatile private var service: SpeechService? = null
    private val serviceMutex = Mutex()

    fun configure(path: File) { modelPath = path.absolutePath }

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
                val recognizer = Recognizer(localModel, 16_000f)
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

    override fun onPartialResult(hypothesis: String?) { jsonText(hypothesis)?.let { mutable.value = SpeechRecognitionState.Partial(it) } }
    override fun onResult(hypothesis: String?) { jsonText(hypothesis)?.takeIf(String::isNotBlank)?.let { mutable.value = SpeechRecognitionState.Final(it) } }
    override fun onFinalResult(hypothesis: String?) { onResult(hypothesis); service = null }
    override fun onError(exception: Exception?) { service = null; mutable.value = SpeechRecognitionState.Error(exception?.message ?: "Error de reconocimiento") }
    override fun onTimeout() { service = null; mutable.value = SpeechRecognitionState.Idle }
    private fun jsonText(value: String?): String? = value?.let { runCatching { JSONObject(it).optString("text").ifBlank { JSONObject(it).optString("partial") } }.getOrNull() }
}
