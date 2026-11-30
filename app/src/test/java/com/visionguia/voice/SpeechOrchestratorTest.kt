package com.visionguia.voice

import com.visionguia.core.model.SpeechPriority
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class SpeechOrchestratorTest {
    @Before
    fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    @Test
    fun environmentalDescriptionFinishesAndOnlyLatestChangeRemains() = runTest {
        val engine = ControllableSpeechEngine()
        val speech = SpeechOrchestrator(engine)

        speech.announce("Veo una persona", SpeechPriority.ENVIRONMENT, 0)
        speech.announce("Veo dos personas", SpeechPriority.ENVIRONMENT, 0)
        speech.announce("Veo tres personas", SpeechPriority.ENVIRONMENT, 0)

        assertEquals(listOf("Veo una persona"), engine.started)
        assertTrue(speech.isSpeaking.value)
        engine.finish("Veo una persona")
        assertEquals(listOf("Veo una persona", "Veo tres personas"), engine.started)
        engine.finish("Veo tres personas")
        assertFalse(speech.isSpeaking.value)
        assertEquals(0, engine.stopCalls)
        speech.stop()
    }

    @Test
    fun criticalAlertInterruptsEnvironmentalDescription() = runTest {
        val engine = ControllableSpeechEngine()
        val speech = SpeechOrchestrator(engine)

        speech.announce("Veo tres personas", SpeechPriority.ENVIRONMENT, 0)
        speech.announce("Cuidado, obstáculo muy cerca", SpeechPriority.DANGER, 0)

        assertEquals(
            listOf("Veo tres personas", "Cuidado, obstáculo muy cerca"),
            engine.started,
        )
        assertEquals(1, engine.stopCalls)
        assertTrue(speech.isSpeaking.value)
        engine.finish("Cuidado, obstáculo muy cerca")
        assertFalse(speech.isSpeaking.value)
        speech.stop()
    }

    @Test
    fun awaitableAnnouncementCompletesOnlyAfterTtsFinishes() = runTest {
        val engine = ControllableSpeechEngine()
        val speech = SpeechOrchestrator(engine)

        val result = async(start = CoroutineStart.UNDISPATCHED) {
            speech.announceAndAwait("¿Cómo te llamas?", SpeechPriority.CONVERSATION, 0)
        }
        assertTrue(speech.isSpeaking.value)
        assertFalse(result.isCompleted)
        engine.finish("¿Cómo te llamas?")

        assertTrue(result.await())
        assertFalse(speech.isSpeaking.value)
        speech.stop()
    }

    private class ControllableSpeechEngine : SpeechSynthesisEngine {
        val started = mutableListOf<String>()
        private val gates = linkedMapOf<String, CompletableDeferred<Unit>>()
        var stopCalls = 0

        override suspend fun speak(text: String, interrupt: Boolean): Result<Unit> {
            started += text
            val gate = CompletableDeferred<Unit>()
            gates[text] = gate
            gate.await()
            return Result.success(Unit)
        }

        fun finish(text: String) {
            gates.getValue(text).complete(Unit)
        }

        override fun stop() {
            stopCalls++
        }

        override fun setRate(rate: Float) = Unit
        override fun setPitch(pitch: Float) = Unit
    }
}
