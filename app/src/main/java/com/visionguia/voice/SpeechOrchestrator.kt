package com.visionguia.voice

import com.visionguia.core.model.SpeechPriority
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import java.util.LinkedHashMap
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class SpeechOrchestrator @Inject constructor(private val synthesis: SpeechSynthesisEngine) {
    private data class Announcement(
        val text: String,
        val priority: SpeechPriority,
        val completion: CompletableDeferred<Boolean>? = null,
    )

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val lastAnnouncements = LinkedHashMap<String, Long>()
    private val mutableIsSpeaking = MutableStateFlow(false)
    val isSpeaking: StateFlow<Boolean> = mutableIsSpeaking.asStateFlow()

    private var active: Job? = null
    private var activePriority = SpeechPriority.ENVIRONMENT
    private var pendingEnvironment: Announcement? = null

    @Volatile
    var lastMessage: String = ""
        private set

    /**
     * Queues speech without blocking the caller. Environmental speech is never cut
     * by another environmental update; only the newest still-relevant update waits.
     */
    fun announce(text: String, priority: SpeechPriority, cooldownMs: Long = 4_000) {
        submit(text, priority, cooldownMs, completion = null)
    }

    /** Returns after this utterance finishes, or false if it was suppressed/replaced. */
    suspend fun announceAndAwait(
        text: String,
        priority: SpeechPriority,
        cooldownMs: Long = 4_000,
    ): Boolean {
        val completion = CompletableDeferred<Boolean>()
        submit(text, priority, cooldownMs, completion)
        return completion.await()
    }

    /** Waits for the currently active and queued speech to finish. */
    suspend fun awaitIdle() {
        if (active?.isActive != true && pendingEnvironment == null) return
        isSpeaking.first { !it && active?.isActive != true && pendingEnvironment == null }
    }

    fun stop() {
        pendingEnvironment?.completion?.complete(false)
        pendingEnvironment = null
        val previous = active
        active = null
        previous?.cancel()
        synthesis.stop()
        mutableIsSpeaking.value = false
    }

    fun repeat() {
        if (lastMessage.isNotBlank()) announce(lastMessage, SpeechPriority.CONVERSATION, 0)
    }

    fun changeRate(faster: Boolean) {
        synthesis.setRate(if (faster) 1.25f else 0.8f)
    }

    private fun submit(
        text: String,
        priority: SpeechPriority,
        cooldownMs: Long,
        completion: CompletableDeferred<Boolean>?,
    ) {
        if (text.isBlank() || !passesCooldown(text, cooldownMs)) {
            completion?.complete(false)
            return
        }
        scope.launch { enqueue(Announcement(text, priority, completion)) }
    }

    private fun passesCooldown(text: String, cooldownMs: Long): Boolean {
        val now = System.currentTimeMillis()
        synchronized(lastAnnouncements) {
            if (now - (lastAnnouncements[text] ?: 0L) < cooldownMs) return false
            lastAnnouncements.remove(text)
            lastAnnouncements[text] = now
            while (lastAnnouncements.size > MAX_REMEMBERED_ANNOUNCEMENTS) {
                lastAnnouncements.remove(lastAnnouncements.keys.first())
            }
        }
        return true
    }

    private fun enqueue(request: Announcement) {
        if (active?.isActive == true) {
            if (request.priority == SpeechPriority.ENVIRONMENT) {
                pendingEnvironment?.completion?.complete(false)
                pendingEnvironment = request
                return
            }
            if (request.priority.rank < activePriority.rank) {
                request.completion?.complete(false)
                return
            }

            // Explicit/urgent speech may preempt lower or equal priority speech.
            // Danger also discards scene text that would be stale afterwards.
            if (request.priority == SpeechPriority.DANGER) {
                pendingEnvironment?.completion?.complete(false)
                pendingEnvironment = null
            }
            synthesis.stop()
            val previous = active
            active = null
            previous?.cancel()
        }
        start(request)
    }

    private fun start(request: Announcement) {
        activePriority = request.priority
        lastMessage = request.text
        val job = scope.launch(start = CoroutineStart.LAZY) {
            val ownJob = currentCoroutineContext()[Job]
            mutableIsSpeaking.value = true
            var completed = false
            try {
                completed = synthesis.speak(request.text, interrupt = true).isSuccess
            } finally {
                request.completion?.complete(completed)
                if (active === ownJob) {
                    active = null
                    val next = pendingEnvironment
                    pendingEnvironment = null
                    if (next != null) start(next) else mutableIsSpeaking.value = false
                }
            }
        }
        active = job
        job.start()
    }

    private companion object {
        const val MAX_REMEMBERED_ANNOUNCEMENTS = 32
    }
}
