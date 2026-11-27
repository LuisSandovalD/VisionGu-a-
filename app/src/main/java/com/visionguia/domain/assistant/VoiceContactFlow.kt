package com.visionguia.domain.assistant

sealed interface ContactFlowState {
    data object Idle : ContactFlowState
    data object AwaitingName : ContactFlowState
    data class AwaitingPhone(val name: String) : ContactFlowState
    data class AwaitingConfirmation(val name: String, val phone: String) : ContactFlowState
}

sealed interface ContactFlowResult {
    data class Prompt(val message: String) : ContactFlowResult
    data class ReadyToSave(val name: String, val phone: String, val message: String) : ContactFlowResult
    data class Invalid(val message: String) : ContactFlowResult
    data object Cancelled : ContactFlowResult
    data object NotHandled : ContactFlowResult
}

class VoiceContactFlow {
    var state: ContactFlowState = ContactFlowState.Idle
        private set

    fun start(): ContactFlowResult {
        state = ContactFlowState.AwaitingName
        return ContactFlowResult.Prompt("Dime el nombre del contacto de emergencia.")
    }

    fun handle(raw: String): ContactFlowResult {
        val text = IntentRouter.normalize(raw)
        if (text in setOf("cancelar", "cancela", "no", "olvidalo")) {
            state = ContactFlowState.Idle
            return ContactFlowResult.Cancelled
        }
        return when (val current = state) {
            ContactFlowState.Idle -> ContactFlowResult.NotHandled
            ContactFlowState.AwaitingName -> {
                val name = text.removePrefix("se llama ").removePrefix("es ").trim()
                if (name.length !in 2..60 || name.any(Char::isDigit)) {
                    ContactFlowResult.Invalid("No pude reconocer el nombre. Dímelo de nuevo o di cancelar.")
                } else {
                    state = ContactFlowState.AwaitingPhone(name)
                    ContactFlowResult.Prompt("Ahora dicta el número de teléfono, dígito por dígito.")
                }
            }
            is ContactFlowState.AwaitingPhone -> {
                val phone = SpokenPhoneNumber.parse(text)
                if (phone == null) {
                    ContactFlowResult.Invalid("No pude reconocer un teléfono válido. Dilo dígito por dígito o di cancelar.")
                } else {
                    state = ContactFlowState.AwaitingConfirmation(current.name, phone)
                    ContactFlowResult.Prompt("Entendí ${current.name}, teléfono ${SpokenPhoneNumber.spell(phone)}. Di confirmar para guardarlo o cancelar.")
                }
            }
            is ContactFlowState.AwaitingConfirmation -> {
                if (text in setOf("si", "confirmo", "confirmar", "correcto", "de acuerdo")) {
                    state = ContactFlowState.Idle
                    ContactFlowResult.ReadyToSave(current.name, current.phone, "Contacto de emergencia guardado.")
                } else {
                    ContactFlowResult.Invalid("Di confirmar para guardar el contacto o cancelar para descartarlo.")
                }
            }
        }
    }

    fun cancel() { state = ContactFlowState.Idle }
}

object SpokenPhoneNumber {
    private val digits = mapOf(
        "cero" to '0', "uno" to '1', "un" to '1', "dos" to '2', "tres" to '3',
        "cuatro" to '4', "cinco" to '5', "seis" to '6', "siete" to '7',
        "ocho" to '8', "nueve" to '9',
    )

    fun parse(raw: String): String? {
        val tokens = IntentRouter.normalize(raw).removePrefix("mi numero es ").removePrefix("el numero es ")
            .split(' ').filter(String::isNotBlank)
        val result = StringBuilder()
        var repeatCount = 1
        tokens.forEach { token ->
            when {
                token in setOf("mas", "+") && result.isEmpty() -> result.append('+')
                token == "doble" -> repeatCount = 2
                token == "triple" -> repeatCount = 3
                token.all(Char::isDigit) -> { repeat(repeatCount) { result.append(token) }; repeatCount = 1 }
                digits[token] != null -> { repeat(repeatCount) { result.append(digits.getValue(token)) }; repeatCount = 1 }
                token in setOf("telefono", "numero", "es", "del", "contacto") -> Unit
                else -> return null
            }
        }
        val value = result.toString()
        return value.takeIf { it.matches(Regex("\\+?[0-9]{6,15}")) }
    }

    fun spell(phone: String): String = phone.map { if (it == '+') "más" else it.toString() }.joinToString(", ")
}
