package com.visionguia.voice

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SpeakerVerificationTest {
    private val verifier = LocalSpeakerVerifier()

    @Test
    fun `Vosk result keeps transcription and speaker vector separate`() {
        val vector = (0 until 128).joinToString(",") { index -> (index / 128.0).toString() }
        val parsed = VoskResultParser.parse("""{"text":"hola visión guía","spk":[$vector],"spk_frames":126}""")

        assertNotNull(parsed)
        assertEquals("hola visión guía", parsed?.text)
        assertEquals(128, parsed?.speakerVector?.size)
        assertEquals(126, parsed?.speakerFrames)
    }

    @Test
    fun `malformed or partial result never invents speaker evidence`() {
        assertNull(VoskResultParser.parse("not json"))
        val partial = VoskResultParser.parse("""{"partial":"hola"}""")
        assertEquals("hola", partial?.text)
        assertNull(partial?.speakerVector)
    }

    @Test
    fun `different utterance from compatible x-vector matches enrollment`() {
        val enrollmentVector = FloatArray(128).also { it[0] = 1f; it[1] = .1f }
        val secondUtterance = FloatArray(128).also { it[0] = .97f; it[1] = .14f; it[2] = .02f }
        val template = verifier.prepareEnrollment(observation(enrollmentVector)).template!!

        val result = verifier.verify(template, observation(secondUtterance, transcript = "una frase diferente"))

        assertEquals(SpeakerMatch.MATCH, result.match)
        assertTrue(result.similarity >= LocalSpeakerVerifier.MATCH_SIMILARITY)
    }

    @Test
    fun `orthogonal speaker vector does not match`() {
        val enrollmentVector = FloatArray(128).also { it[0] = 1f }
        val otherSpeaker = FloatArray(128).also { it[1] = 1f }
        val template = verifier.prepareEnrollment(observation(enrollmentVector)).template!!

        val result = verifier.verify(template, observation(otherSpeaker))

        assertEquals(SpeakerMatch.NO_MATCH, result.match)
    }

    @Test
    fun `borderline comparison is explicitly uncertain`() {
        val enrollmentVector = FloatArray(128).also { it[0] = 1f }
        val borderline = FloatArray(128).also { it[0] = .62f; it[1] = .78f }
        val template = verifier.prepareEnrollment(observation(enrollmentVector)).template!!

        val result = verifier.verify(template, observation(borderline))

        assertEquals(SpeakerMatch.UNCERTAIN, result.match)
    }

    @Test
    fun `too little speech is uncertain even with identical vectors`() {
        val vector = FloatArray(128).also { it[0] = 1f }
        val template = verifier.prepareEnrollment(observation(vector)).template!!

        val result = verifier.verify(template, observation(vector, frames = 20))

        assertEquals(SpeakerMatch.UNCERTAIN, result.match)
        assertTrue(result.reason.contains("suficiente"))
    }

    private fun observation(
        vector: FloatArray,
        frames: Int = 120,
        transcript: String = "frase de prueba",
    ) = SpeakerVectorObservation(transcript, vector, frames)
}
