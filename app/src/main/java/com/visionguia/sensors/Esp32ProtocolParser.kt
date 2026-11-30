package com.visionguia.sensors

import com.visionguia.core.model.SensorReading
import com.visionguia.core.model.SensorType
import org.json.JSONObject
import java.io.ByteArrayOutputStream

class Esp32ProtocolParser {
    fun parse(message: String, sourceId: String, now: Long = System.currentTimeMillis()): Result<SensorReading> = runCatching {
        require(message.length <= 512) { "Mensaje demasiado grande" }
        val json = JSONObject(message)
        require(json.optInt("v") == 1) { "Versión de protocolo no compatible" }
        val type = SensorType.valueOf(json.getString("type").uppercase())
        val angle = json.getDouble("angle").toFloat()
        val distance = if (json.isNull("distanceCm")) null else json.getDouble("distanceCm").toFloat()
        val confidence = json.optDouble("confidence", 1.0).toFloat()
        require(angle in -180f..180f && (distance == null || distance in 1f..1_000f) && confidence in 0f..1f)
        // El timestamp del ESP32 suele proceder de millis(), cuyo origen no coincide con el
        // reloj del teléfono. La frescura siempre se calcula con la hora local de recepción.
        SensorReading(type, angle, distance, confidence, now, sourceId)
    }
}

/**
 * Reconstruye el flujo de notificaciones BLE sin asumir que cada notificación contiene una
 * trama completa. Reconoce tanto JSON completo (aunque no termine en salto de línea) como el
 * protocolo histórico delimitado por `\n`.
 *
 * El cierre balanceado del objeto JSON es el delimitador principal. Esto permite recibir una
 * trama en un solo paquete, en varios paquetes por el MTU o varias tramas consecutivas. Los
 * saltos de línea siguen funcionando y, además, cortan una trama incompleta para que un paquete
 * corrupto no inutilice las lecturas siguientes.
 */
class BleMessageFramer(private val maxMessageBytes: Int = 512) {
    private val currentMessage = ByteArrayOutputStream()
    private var jsonMode = false
    private var jsonDepth = 0
    private var insideString = false
    private var escaped = false
    private var discardingOversizedMessage = false

    @Synchronized
    fun append(fragment: ByteArray): List<String> {
        val messages = mutableListOf<String>()
        fragment.forEach { byte ->
            if (discardingOversizedMessage) {
                if (byte == '\n'.code.toByte()) resetFrame()
                return@forEach
            }

            if (byte == '\n'.code.toByte()) {
                emitCurrent(messages)
                resetFrame()
                return@forEach
            }

            // Omite separadores entre objetos ya completos.
            if (currentMessage.size() == 0 && byte.toInt().toChar().isWhitespace()) return@forEach

            // Si una línea de diagnóstico precede al JSON, se entrega por separado para que el
            // parser la descarte y el objeto válido pueda recuperarse inmediatamente.
            if (!jsonMode && currentMessage.size() > 0 && byte == '{'.code.toByte()) {
                emitCurrent(messages)
                resetFrame()
            }

            if (currentMessage.size() >= maxMessageBytes) {
                currentMessage.reset()
                jsonMode = false
                jsonDepth = 0
                insideString = false
                escaped = false
                discardingOversizedMessage = true
                return@forEach
            }

            currentMessage.write(byte.toInt())
            if (!jsonMode && currentMessage.size() == 1 && byte == '{'.code.toByte()) {
                jsonMode = true
                jsonDepth = 1
                return@forEach
            }

            if (jsonMode) {
                val char = byte.toInt().toChar()
                if (insideString) {
                    when {
                        escaped -> escaped = false
                        char == '\\' -> escaped = true
                        char == '"' -> insideString = false
                    }
                } else {
                    when (char) {
                        '"' -> insideString = true
                        '{' -> jsonDepth += 1
                        '}' -> {
                            jsonDepth -= 1
                            if (jsonDepth == 0) {
                                emitCurrent(messages)
                                resetFrame()
                            }
                        }
                    }
                }
            }
        }
        return messages
    }

    @get:Synchronized
    val pendingByteCount: Int
        get() = currentMessage.size()

    @Synchronized
    fun reset() {
        resetFrame()
    }

    private fun emitCurrent(messages: MutableList<String>) {
        if (currentMessage.size() == 0) return
        currentMessage.toByteArray()
            .toString(Charsets.UTF_8)
            .trim()
            .takeIf(String::isNotEmpty)
            ?.let(messages::add)
    }

    private fun resetFrame() {
        currentMessage.reset()
        jsonMode = false
        jsonDepth = 0
        insideString = false
        escaped = false
        discardingOversizedMessage = false
    }
}
