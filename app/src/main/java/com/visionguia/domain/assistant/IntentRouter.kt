package com.visionguia.domain.assistant

import java.text.Normalizer

enum class SceneDirection { FRONT, AROUND, LEFT, RIGHT }

sealed interface UserIntent {
    data object Help : UserIntent
    data object Repeat : UserIntent
    data object Stop : UserIntent
    data object Cancel : UserIntent
    data object Confirm : UserIntent
    data object Time : UserIntent
    data object Date : UserIntent
    data object Battery : UserIntent
    data object Flashlight : UserIntent
    data object WalkMode : UserIntent
    data class DescribeScene(val direction: SceneDirection = SceneDirection.FRONT) : UserIntent
    data object AnalyzeObstacle : UserIntent
    data object QueryDistance : UserIntent
    data object ConnectSensor : UserIntent
    data object DisconnectSensor : UserIntent
    data object SensorConnectionStatus : UserIntent
    data object ReadText : UserIntent
    data object ReadBarcode : UserIntent
    data object IdentifyColor : UserIntent
    data object Sos : UserIntent
    data object EmergencyInfo : UserIntent
    data object RegisterEmergencyContact : UserIntent
    data object UpdateEmergencyContact : UserIntent
    data object DeleteEmergencyContact : UserIntent
    data object OpenSettings : UserIntent
    data object Diagnostics : UserIntent
    data object ConversationalModelStatus : UserIntent
    data object PrepareConversationalModel : UserIntent
    data object DownloadConversationalModel : UserIntent
    data object CancelConversationalModelDownload : UserIntent
    data object Clarification : UserIntent
    data class FindObject(val name: String) : UserIntent
    data class ChangeSpeechRate(val faster: Boolean) : UserIntent
    data class Conversation(val text: String) : UserIntent
}

/** Enrutador local ligero. Las acciones sensibles se reconocen de forma estricta. */
class IntentRouter {
    fun route(raw: String): UserIntent {
        val text = normalize(raw)
        if (text.isBlank()) return UserIntent.Clarification
        val words = text.split(' ').toSet()
        return when {
            isCancellation(text) -> UserIntent.Cancel
            isConfirmation(text) -> UserIntent.Confirm
            isConversationalModelStatus(text) -> UserIntent.ConversationalModelStatus
            isPrepareConversationalModel(text) -> UserIntent.PrepareConversationalModel
            isDownloadConversationalModel(text) -> UserIntent.DownloadConversationalModel
            isCancelConversationalModelDownload(text) -> UserIntent.CancelConversationalModelDownload
            isEmergencyInformation(text) -> UserIntent.EmergencyInfo
            isContactRegistration(text) -> UserIntent.RegisterEmergencyContact
            isContactUpdate(text) -> UserIntent.UpdateEmergencyContact
            isContactDeletion(text) -> UserIntent.DeleteEmergencyContact
            isSensorDisconnectRequest(text) -> UserIntent.DisconnectSensor
            isSensorStatusRequest(text) -> UserIntent.SensorConnectionStatus
            isSensorConnectRequest(text) -> UserIntent.ConnectSensor
            isGuideActivation(text) -> UserIntent.WalkMode
            isBarcodeRequest(text) -> UserIntent.ReadBarcode
            isTextRequest(text) -> UserIntent.ReadText
            isColorRequest(text) -> UserIntent.IdentifyColor
            isObstacleRequest(text) -> UserIntent.AnalyzeObstacle
            isDistanceRequest(text) -> UserIntent.QueryDistance
            isSceneRequest(text, words) -> UserIntent.DescribeScene(sceneDirection(text))
            text == "ayuda" || "que puedes hacer" in text || "como me ayudas" in text -> UserIntent.Help
            text.startsWith("repite") || text in setOf("repitelo", "otra vez", "dilo de nuevo") -> UserIntent.Repeat
            text in setOf("calla", "callate", "silencio", "detente", "para", "deja de hablar") -> UserIntent.Stop
            "que hora" in text || text == "hora" || "dime la hora" in text -> UserIntent.Time
            "que fecha" in text || text == "fecha" || "que dia es" in text -> UserIntent.Date
            "bateria" in words || "carga del telefono" in text -> UserIntent.Battery
            "linterna" in words -> UserIntent.Flashlight
            "modo caminar" in text || "voy a caminar" in text -> UserIntent.WalkMode
            isDirectSos(text) -> UserIntent.Sos
            "configuracion" in words || "ajustes" in words || "preferencias" in words -> UserIntent.OpenSettings
            "diagnostico" in words -> UserIntent.Diagnostics
            findObjectName(text) != null -> UserIntent.FindObject(findObjectName(text)!!)
            "habla mas rapido" in text || "aumenta la velocidad" in text -> UserIntent.ChangeSpeechRate(true)
            "habla mas lento" in text || "disminuye la velocidad" in text -> UserIntent.ChangeSpeechRate(false)
            isContextualUnknown(text) -> UserIntent.Clarification
            else -> UserIntent.Conversation(raw.trim())
        }
    }

    private fun isSceneRequest(text: String, words: Set<String>): Boolean {
        if (listOf("que ves", "dime que ves", "que estas viendo", "describe mi entorno", "describe el entorno").any(text::startsWith)) return true
        val perception = words.any { it in setOf("ves", "viendo", "ver", "hay", "tengo", "detectas", "objetos", "alguien", "entorno", "alrededor") }
        val spatial = containsAny(text, "al frente", "en frente", "enfrente", "adelante", "delante", "frente a mi", "alrededor", "entorno", "campo de vision", "cerca", "aqui")
        val request = containsAny(text, "que ", "dime", "describe", "puedes decirme", "ayudame a saber", "hay alguien")
        return perception && spatial && request
    }

    private fun isObstacleRequest(text: String): Boolean =
        containsAny(text, "obstaculo", "en mi camino", "impida avanzar", "puedo avanzar", "algo adelante", "algo delante") &&
            containsAny(text, "hay", "tengo", "avisa", "detecta", "dime", "puedo")

    private fun isDistanceRequest(text: String): Boolean =
        containsAny(text, "a que distancia", "que distancia", "que tan cerca", "cuan cerca", "distancia marca", "distancia estoy")

    private fun isSensorDisconnectRequest(text: String): Boolean =
        containsAny(text, "desconecta", "desconectar", "desconectame") &&
            containsAny(text, "sensor", "esp32", "bluetooth")

    private fun isSensorStatusRequest(text: String): Boolean =
        containsAny(text, "esta conectado", "esta conectada", "se conecto", "estado del sensor") &&
            containsAny(text, "sensor", "esp32", "bluetooth")

    private fun isSensorConnectRequest(text: String): Boolean =
        containsAny(text, "conecta", "conectar", "reconecta", "reconectar") &&
            containsAny(text, "sensor", "esp32", "bluetooth")

    private fun isGuideActivation(text: String): Boolean =
        listOf(
            "activa el guia", "activa la guia", "activa guia", "activa el modo guia",
            "inicia el guia", "inicia la guia", "inicia modo guia",
            "enciende el guia", "enciende la guia",
        ).any(text::startsWith)

    private fun isTextRequest(text: String): Boolean =
        !isBarcodeRequest(text) && (containsAny(text, "lee este texto", "leer texto", "que dice aqui", "que pone aqui", "lee lo que dice") ||
            (text.startsWith("lee") && !text.contains("codigo")))

    private fun isBarcodeRequest(text: String): Boolean =
        containsAny(text, "codigo de barras", "codigo qr", "lee el codigo", "escanear codigo", "escanea el codigo")

    private fun isColorRequest(text: String): Boolean =
        containsAny(text, "que color", "dime el color", "identifica el color", "color es esto", "como esta la luz", "iluminacion")

    private fun isEmergencyInformation(text: String): Boolean =
        containsAny(text, "como funciona la emergencia", "como funciona el sos", "que hace la emergencia", "explica la emergencia", "informacion de emergencia")

    private fun isContactRegistration(text: String): Boolean =
        hasContactAndEmergency(text) && containsAny(text, "registra", "registrar", "agrega", "agregar", "guarda", "guardar", "nuevo contacto")

    private fun isContactUpdate(text: String): Boolean =
        hasContactAndEmergency(text) && containsAny(text, "cambia", "cambiar", "actualiza", "actualizar", "modifica", "modificar")

    private fun isContactDeletion(text: String): Boolean =
        hasContactAndEmergency(text) && containsAny(text, "elimina", "eliminar", "borra", "borrar", "quita", "quitar")

    private fun hasContactAndEmergency(text: String): Boolean =
        text.contains("contacto") && containsAny(text, "emergencia", "sos", "auxilio")

    private fun isDirectSos(text: String): Boolean = when {
        text in setOf("sos", "auxilio", "necesito ayuda urgente", "estoy en peligro") -> true
        containsAny(text, "activa", "activar", "inicia", "iniciar", "envia", "enviar") && containsAny(text, "sos", "emergencia", "auxilio") -> true
        else -> false
    }

    private fun isCancellation(text: String): Boolean =
        text in setOf("no", "cancelar", "cancela", "cancelalo", "olvidalo", "dejalo") ||
            (containsAny(text, "no actives", "no activar", "no inicies", "no llames", "no envies") && containsAny(text, "emergencia", "sos", "nadie", "mensaje"))

    private fun isConfirmation(text: String): Boolean = text in setOf("si", "confirmo", "confirmar", "de acuerdo", "correcto", "adelante")

    private fun isConversationalModelStatus(text: String): Boolean =
        containsAny(text, "esta disponible el asistente conversacional", "asistente conversacional disponible", "como va la descarga")

    private fun isPrepareConversationalModel(text: String): Boolean =
        containsAny(text, "prepara el asistente", "preparar el asistente conversacional")

    private fun isDownloadConversationalModel(text: String): Boolean =
        containsAny(text, "descarga el modelo conversacional", "descargar el modelo conversacional", "instala el asistente conversacional")

    private fun isCancelConversationalModelDownload(text: String): Boolean =
        containsAny(text, "cancela la descarga", "cancelar descarga", "detener la descarga")

    private fun findObjectName(text: String): String? {
        val prefix = listOf("encuentra ", "busca ", "donde esta ").firstOrNull(text::startsWith) ?: return null
        return text.removePrefix(prefix).removePrefix("mis ").removePrefix("mi ").removePrefix("el ").removePrefix("la ").trim().takeIf { it.length >= 2 }
    }

    private fun isContextualUnknown(text: String): Boolean = text in setOf("dime que es esto", "que es esto", "y esto", "esto que es")

    private fun sceneDirection(text: String): SceneDirection = when {
        containsAny(text, "izquierda", "lado izquierdo") -> SceneDirection.LEFT
        containsAny(text, "derecha", "lado derecho") -> SceneDirection.RIGHT
        containsAny(text, "alrededor", "entorno") -> SceneDirection.AROUND
        else -> SceneDirection.FRONT
    }

    private fun containsAny(text: String, vararg candidates: String): Boolean = candidates.any(text::contains)

    companion object {
        fun normalize(value: String): String = Normalizer.normalize(value.lowercase().trim(), Normalizer.Form.NFD)
            .replace("\\p{Mn}+".toRegex(), "")
            .replace("[^a-z0-9+ ]".toRegex(), " ")
            .replace("\\s+".toRegex(), " ")
            .trim()
    }
}
