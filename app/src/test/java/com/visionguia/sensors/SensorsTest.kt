package com.visionguia.sensors

import com.visionguia.core.model.SensorReading
import com.visionguia.core.model.SensorType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SensorsTest {
    @Test fun parsesVersionedEsp32MessagesAndRejectsBadInput() {
        val parser = Esp32ProtocolParser()
        val result = parser.parse("""{"v":1,"type":"tof","angle":-10,"distanceCm":73.5,"confidence":0.91}""", "unit", 10L).getOrThrow()
        assertEquals(SensorType.TOF, result.type)
        assertEquals(73.5f, result.distanceCm!!, .001f)
        val noEcho = parser.parse("""{"v":1,"type":"ultrasonic","angle":0,"distanceCm":null}""", "unit", 12L).getOrThrow()
        assertEquals(SensorType.ULTRASONIC, noEcho.type)
        assertEquals(null, noEcho.distanceCm)
        assertEquals(12L, noEcho.timestamp)
        assertTrue(parser.parse("""{"v":2,"type":"tof","angle":0,"distanceCm":20}""", "unit").isFailure)
        assertTrue(parser.parse("""{"v":1,"type":"tof","angle":0,"distanceCm":-1}""", "unit").isFailure)
    }

    @Test fun parsesExactRealPayloadWithOptionalFieldsAbsentAndUsesLocalReceptionTime() {
        val parser = Esp32ProtocolParser()
        val reading = parser.parse(
            """{"v":1,"type":"ultrasonic","angle":0,"distanceCm":14.6}""",
            "esp32-ble",
            now = 55_000L,
        ).getOrThrow()

        assertEquals(SensorType.ULTRASONIC, reading.type)
        assertEquals(14.6f, reading.distanceCm!!, .001f)
        assertEquals(1f, reading.confidence, .001f)
        assertEquals(55_000L, reading.timestamp)

        val withForeignClock = parser.parse(
            """{"v":1,"type":"ultrasonic","angle":0,"distanceCm":14.6,"timestamp":1234}""",
            "esp32-ble",
            now = 99_000L,
        ).getOrThrow()
        assertEquals(99_000L, withForeignClock.timestamp)
    }

    @Test fun reassemblesNewlineDelimitedBleMessagesAndRecoversAfterOversizedFrames() {
        val framer = BleMessageFramer(maxMessageBytes = 32)
        assertTrue(framer.append("{\"v\":1,\"".toByteArray()).isEmpty())
        val messages = framer.append("type\":\"ultra\"}\n123456789012345678901234567890123\nok\n".toByteArray())
        assertEquals(listOf("{\"v\":1,\"type\":\"ultra\"}", "ok"), messages)
    }


    @Test fun emitsCompleteJsonWithoutFinalNewline() {
        val payload = """{"v":1,"type":"ultrasonic","angle":0,"distanceCm":14.6}"""
        assertEquals(listOf(payload), BleMessageFramer().append(payload.toByteArray()))
    }

    @Test fun acceptsSameJsonWithFinalNewlineWithoutDuplicatingIt() {
        val payload = """{"v":1,"type":"ultrasonic","angle":0,"distanceCm":14.6}"""
        assertEquals(listOf(payload), BleMessageFramer().append("$payload\n".toByteArray()))
    }

    @Test fun reassemblesFragmentedJsonAcrossMtuSizedNotifications() {
        val framer = BleMessageFramer()
        val payload = """{"v":1,"type":"ultrasonic","angle":0,"distanceCm":14.6}"""
        assertTrue(framer.append(payload.substring(0, 20).toByteArray()).isEmpty())
        assertTrue(framer.append(payload.substring(20, 40).toByteArray()).isEmpty())
        assertEquals(listOf(payload), framer.append(payload.substring(40).toByteArray()))
    }

    @Test fun separatesConsecutiveJsonObjectsInOneNotification() {
        val first = """{"v":1,"type":"ultrasonic","angle":0,"distanceCm":14.6}"""
        val second = """{"v":1,"type":"ultrasonic","angle":0,"distanceCm":88.2}"""
        assertEquals(listOf(first, second), BleMessageFramer().append("$first$second".toByteArray()))
    }

    @Test fun invalidPacketDoesNotPoisonFollowingValidPacket() {
        val valid = """{"v":1,"type":"ultrasonic","angle":0,"distanceCm":14.6}"""
        val messages = BleMessageFramer().append("{bad json}\n$valid".toByteArray())
        assertEquals(listOf("{bad json}", valid), messages)
        val parser = Esp32ProtocolParser()
        assertTrue(parser.parse(messages.first(), "unit").isFailure)
        assertEquals(14.6f, parser.parse(messages.last(), "unit").getOrThrow().distanceCm!!, .001f)
    }

    @Test fun newlineDiscardsIncompletePacketAndAllowsNextReading() {
        val framer = BleMessageFramer()
        val valid = """{"v":1,"type":"ultrasonic","angle":0,"distanceCm":14.6}"""
        val messages = framer.append("{\"v\":1,\"type\":\"broken\"\n$valid".toByteArray())
        assertEquals(2, messages.size)
        assertTrue(Esp32ProtocolParser().parse(messages.first(), "unit").isFailure)
        assertEquals(valid, messages.last())
    }

    @Test fun reconnectResetDropsOldFragmentAndAcceptsFreshMeasurement() {
        val framer = BleMessageFramer()
        val valid = """{"v":1,"type":"ultrasonic","angle":0,"distanceCm":14.6}"""
        assertTrue(framer.append("{\"v\":1,\"type\":\"ultra".toByteArray()).isEmpty())

        framer.reset()

        assertEquals(listOf(valid), framer.append(valid.toByteArray()))
    }

    @Test fun connectionStatusDistinguishesWaitingReceivingAndStaleWhileKeepingGattConnected() {
        assertEquals("Conectado, esperando medición", BleConnectionStatus(BleConnectionPhase.CONNECTED_NO_DATA).label)
        assertEquals("Recibiendo mediciones", BleConnectionStatus(BleConnectionPhase.CONNECTED).label)
        assertEquals("Sin lecturas recientes", BleConnectionStatus(BleConnectionPhase.CONNECTED_STALE).label)
        assertTrue(BleConnectionStatus(BleConnectionPhase.CONNECTED_STALE).isConnected)
    }

    @Test fun proximityAlertsRespectBoundariesEscalationAndCooldown() {
        val policy = ProximityAlertPolicy(cooldownMs = 8_000L)
        assertEquals(null, policy.evaluate(100.1f, 10_000L))
        assertEquals(ProximityAlertLevel.WARNING, policy.evaluate(100f, 10_100L))
        assertEquals(ProximityAlertLevel.CRITICAL, policy.evaluate(30f, 10_200L))
        assertEquals(null, policy.evaluate(30f, 15_000L))
        assertEquals(ProximityAlertLevel.WARNING, policy.evaluate(31f, 18_200L))
        assertEquals(null, policy.evaluate(Float.NaN, 30_000L))
        assertEquals(null, policy.evaluate(101f, 30_100L))
        assertEquals(ProximityAlertLevel.WARNING, policy.evaluate(100f, 30_200L))
    }

    @Test fun fusesNearbyFreshReadings() {
        val now = 10_000L
        val readings = listOf(
            SensorReading(SensorType.TOF, 1f, 90f, .8f, now, "tof"),
            SensorReading(SensorType.ULTRASONIC, 4f, 100f, .7f, now, "ultrasonic"),
        )
        val fused = SensorFusionEngine().fuse(readings, now = now)
        assertEquals(1, fused.size)
        assertEquals(90f, fused.first().distanceCm, .001f)
        assertTrue(fused.first().confidence > .8f)
    }
    @Test fun fallRequiresImpactRotationAndPostImpactStillness() {
        val engine = FallDetectionEngine(confirmationMs = 2_000)
        assertEquals(FallState.IMPACT, engine.update(3f, 2f, 0L))
        assertEquals(FallState.AWAITING_MOTION, engine.update(1.4f, .5f, 100L))
        assertEquals(FallState.POSSIBLE_FALL, engine.update(1.02f, .05f, 2_100L))
        engine.reset()
        assertEquals(FallState.NORMAL, engine.update(3f, .1f, 3_000L))
    }
}
