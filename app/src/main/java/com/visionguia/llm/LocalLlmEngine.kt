package com.visionguia.llm

import com.google.ai.edge.litertlm.Conversation
import com.google.ai.edge.litertlm.ConversationConfig
import com.google.ai.edge.litertlm.Content
import com.google.ai.edge.litertlm.Engine
import com.google.ai.edge.litertlm.EngineConfig
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton

data class LlmRequest(val prompt: String, val recentContext: List<String> = emptyList())
data class LlmChunk(val text: String, val done: Boolean)

interface LocalLlmEngine {
    suspend fun initialize(): Result<Unit>
    fun generate(request: LlmRequest): Flow<LlmChunk>
    suspend fun cancel()
    suspend fun release()
}

@Singleton
class LiteRtLocalLlmEngine @Inject constructor() : LocalLlmEngine {
    private var modelFile: File? = null
    @Volatile private var engine: Engine? = null
    @Volatile private var conversation: Conversation? = null
    private val engineMutex = Mutex()
    private val idleScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var idleUnload: kotlinx.coroutines.Job? = null
    @Volatile private var initializationInProgress = false
    @Volatile private var lastInitializationFailureAt = 0L

    fun configure(file: File) { modelFile = file }

    override suspend fun initialize(): Result<Unit> = withContext(Dispatchers.IO) {
        engineMutex.withLock {
            idleUnload?.cancel()
            idleUnload = null
            if (engine != null) return@withLock Result.success(Unit)
            if (initializationInProgress) return@withLock Result.failure(IllegalStateException("La inicialización ya está en progreso"))
            val now = System.currentTimeMillis()
            if (now - lastInitializationFailureAt in 1..60_000L) {
                return@withLock Result.failure(IllegalStateException("Espera antes de repetir la inicialización"))
            }
            try {
                val model = requireNotNull(modelFile) { "No se configuró el modelo LLM local" }
                require(model.isFile) { "No existe el modelo LLM" }
                initializationInProgress = true
                val localEngine = Engine(EngineConfig(modelPath = model.absolutePath))
                try {
                    localEngine.initialize()
                    engine = localEngine
                    initializationInProgress = false
                    lastInitializationFailureAt = 0L
                } catch (error: Exception) {
                    localEngine.close()
                    throw error
                }
                Result.success(Unit)
            } catch (error: CancellationException) {
                initializationInProgress = false
                lastInitializationFailureAt = System.currentTimeMillis()
                throw error
            } catch (error: Exception) {
                initializationInProgress = false
                lastInitializationFailureAt = System.currentTimeMillis()
                Result.failure(error)
            }
        }
    }

    override fun generate(request: LlmRequest): Flow<LlmChunk> = flow {
        engineMutex.withLock {
            idleUnload?.cancel()
            idleUnload = null
            val localEngine = checkNotNull(engine) { "El LLM local no está cargado" }
            val localConversation = localEngine.createConversation(ConversationConfig(maxOutputToken = 256))
            conversation = localConversation
            val prompt = buildString {
                append(SYSTEM_PROMPT)
                if (request.recentContext.isNotEmpty()) {
                    append("\nContexto reciente:\n")
                    append(request.recentContext.takeLast(6).joinToString("\n"))
                }
                append("\nUsuario: ").append(request.prompt.take(2_000)).append("\nVisionGuía:")
            }
            val complete = StringBuilder()
            var completed = false
            try {
                localConversation.sendMessageAsync(prompt).collect { message ->
                    val text = message.contents.contents
                        .filterIsInstance<Content.Text>()
                        .joinToString(separator = "") { it.text }
                    if (text.isNotEmpty()) {
                        complete.append(text)
                        emit(LlmChunk(text, false))
                    }
                }
                emit(LlmChunk(complete.toString().trim(), true))
                completed = true
            } finally {
                if (!completed) runCatching { localConversation.cancelProcess() }
                runCatching { localConversation.close() }
                if (conversation == localConversation) conversation = null
                idleUnload = idleScope.launch {
                    delay(IDLE_RELEASE_MS)
                    engineMutex.withLock {
                        val unusedEngine = engine
                        if (unusedEngine != null && conversation == null) {
                            engine = null
                            runCatching { unusedEngine.close() }
                        }
                    }
                }
            }
        }
    }.flowOn(Dispatchers.Default)

    override suspend fun cancel() = withContext(Dispatchers.IO) {
        runCatching { conversation?.cancelProcess() }
        Unit
    }

    override suspend fun release() = withContext(Dispatchers.IO) {
        idleUnload?.cancel()
        idleUnload = null
        initializationInProgress = false
        lastInitializationFailureAt = 0L
        engineMutex.withLock {
            runCatching { conversation?.close() }
            conversation = null
            runCatching { engine?.close() }
            engine = null
        }
    }

    companion object {
        private const val IDLE_RELEASE_MS = 5 * 60_000L
        private const val SYSTEM_PROMPT = """Eres VisionGuía, asistente local para una persona ciega. Responde en español peruano y de forma breve. Atiende primero y directamente lo que la persona pidió; no cambies de tema ni añadas consejos no solicitados. Da una advertencia solo cuando sea pertinente, una vez y en pocas palabras. Si te pide parar o cambiar de tema, respétalo. Si falta información, haz una sola pregunta clara. No inventes objetos, textos, distancias ni acciones ejecutadas. Las mediciones visuales son aproximadas. Complementas, no sustituyes, un bastón blanco, perro guía o entrenamiento profesional."""
    }
}
