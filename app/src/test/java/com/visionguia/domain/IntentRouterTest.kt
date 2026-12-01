package com.visionguia.domain

import com.visionguia.domain.assistant.IntentRouter
import com.visionguia.domain.assistant.SceneDirection
import com.visionguia.domain.assistant.UserIntent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class IntentRouterTest {
    private val router = IntentRouter()

    @Test fun routesNaturalSceneRequestsLocally() {
        val phrases = listOf(
            "que tengo al frente", "¿Qué tengo enfrente?", "QUÉ HAY DELANTE DE MÍ",
            "Dime qué ves, por favor", "describe mi entorno", "qué objetos hay cerca",
            "¿Puedes decirme qué tengo delante?", "ayúdame a saber qué hay enfrente",
            "qué estás viendo", "¿hay alguien delante de mí?",
        )
        phrases.forEach { phrase ->
            assertTrue("No reconoció: $phrase", router.route(phrase) is UserIntent.DescribeScene)
        }
        assertEquals(UserIntent.DescribeScene(SceneDirection.AROUND), router.route("qué hay a mi alrededor"))
    }

    @Test fun routesVisionToolsWithoutLlm() {
        assertEquals(UserIntent.AnalyzeObstacle, router.route("hay algun obstaculo"))
        assertEquals(UserIntent.AnalyzeObstacle, router.route("¿hay algo en mi camino?"))
        assertEquals(UserIntent.QueryDistance, router.route("a que distancia estoy"))
        assertEquals(UserIntent.IdentifyColor, router.route("que color es esto"))
        assertEquals(UserIntent.ReadText, router.route("que dice aqui"))
        assertEquals(UserIntent.ReadText, router.route("lee este texto"))
        assertEquals(UserIntent.ReadBarcode, router.route("lee el codigo de barras"))
    }

    @Test fun routesSensorConnectionCommandsLocally() {
        assertEquals(UserIntent.ConnectSensor, router.route("conecta el sensor"))
        assertEquals(UserIntent.ConnectSensor, router.route("conecta mi ESP32"))
        assertEquals(UserIntent.ConnectSensor, router.route("vuelve a conectar el sensor"))
        assertEquals(UserIntent.SensorConnectionStatus, router.route("esta conectado mi sensor"))
        assertEquals(UserIntent.DisconnectSensor, router.route("desconecta el sensor"))
    }

    @Test fun routesContactAndEmergencyPhrasesSafely() {
        assertEquals(UserIntent.RegisterEmergencyContact, router.route("registra un contacto de emergencia"))
        assertEquals(UserIntent.UpdateEmergencyContact, router.route("cambia mi contacto de emergencia"))
        assertEquals(UserIntent.DeleteEmergencyContact, router.route("elimina el contacto SOS"))
        assertEquals(UserIntent.EmergencyInfo, router.route("como funciona la emergencia"))
        assertEquals(UserIntent.Cancel, router.route("no actives la emergencia"))
        assertEquals(UserIntent.Cancel, router.route("no llames a nadie"))
        assertEquals(UserIntent.Cancel, router.route("cancela"))
        assertEquals(UserIntent.Confirm, router.route("sí"))
        assertEquals(UserIntent.Sos, router.route("activa el SOS"))
        assertTrue(router.route("tengo una emergencia dental mañana") is UserIntent.Conversation)
    }

    @Test fun routesBasicCommandsAndGeneralizes() {
        assertEquals(UserIntent.Time, router.route("¿Qué hora es?"))
        assertEquals(UserIntent.Battery, router.route("Dime la batería"))
        assertEquals(UserIntent.Repeat, router.route("repite lo ultimo"))
        assertEquals(UserIntent.FindObject("llaves"), router.route("Encuentra mis llaves"))
        assertEquals(UserIntent.Clarification, router.route("dime que es esto"))
        assertTrue(router.route("Cuéntame una historia breve") is UserIntent.Conversation)
    }

    @Test fun recognizesOnlyExplicitStopPhrasesForSpeechInterruption() {
        assertEquals(UserIntent.Stop, router.route("cállate"))
        assertEquals(UserIntent.Stop, router.route("para"))
        assertTrue(router.route("para el autobús") is UserIntent.Conversation)
    }

    @Test fun activatesVoiceGuideFromNaturalPhrases() {
        assertEquals(UserIntent.WalkMode, router.route("activa el guía"))
        assertEquals(UserIntent.WalkMode, router.route("activa la guía, por favor"))
        assertEquals(UserIntent.WalkMode, router.route("activa el guía y dime qué tengo delante"))
        assertEquals(UserIntent.WalkMode, router.route("voy a caminar"))
        assertTrue(router.route("no actives la guía") is UserIntent.Conversation)
    }

    @Test fun routesConversationalModelManagement() {
        assertEquals(UserIntent.ConversationalModelStatus, router.route("¿Está disponible el asistente conversacional?"))
        assertEquals(UserIntent.PrepareConversationalModel, router.route("prepara el asistente"))
        assertEquals(UserIntent.DownloadConversationalModel, router.route("descarga el modelo conversacional"))
        assertEquals(UserIntent.CancelConversationalModelDownload, router.route("cancela la descarga"))
    }
}
