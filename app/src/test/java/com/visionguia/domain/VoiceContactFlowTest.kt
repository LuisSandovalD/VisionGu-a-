package com.visionguia.domain

import com.visionguia.domain.assistant.ContactFlowResult
import com.visionguia.domain.assistant.SpokenPhoneNumber
import com.visionguia.domain.assistant.VoiceContactFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class VoiceContactFlowTest {
    @Test fun parsesSpokenPeruvianPhoneNumbers() {
        assertEquals("987654321", SpokenPhoneNumber.parse("nueve ocho siete seis cinco cuatro tres dos uno"))
        assertEquals("+51999888777", SpokenPhoneNumber.parse("más cinco uno triple nueve triple ocho triple siete"))
        assertNull(SpokenPhoneNumber.parse("nueve ocho número desconocido"))
        assertNull(SpokenPhoneNumber.parse("uno dos tres"))
    }

    @Test fun completesVoiceOnlyContactFlowAfterConfirmation() {
        val flow = VoiceContactFlow()
        assertTrue(flow.start() is ContactFlowResult.Prompt)
        assertTrue(flow.handle("se llama María") is ContactFlowResult.Prompt)
        assertTrue(flow.handle("nueve ocho siete seis cinco cuatro tres dos uno") is ContactFlowResult.Prompt)
        val result = flow.handle("confirmo") as ContactFlowResult.ReadyToSave
        assertEquals("maria", result.name)
        assertEquals("987654321", result.phone)
    }

    @Test fun rejectsInvalidNumberAndAllowsCancellation() {
        val flow = VoiceContactFlow()
        flow.start()
        flow.handle("Carlos")
        assertTrue(flow.handle("uno dos") is ContactFlowResult.Invalid)
        assertEquals(ContactFlowResult.Cancelled, flow.handle("cancelar"))
    }
}
