package com.visionguia.data.telemetry

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.BatteryManager
import com.visionguia.core.model.DetectedObject
import com.visionguia.core.model.SensorReading
import com.visionguia.data.local.TelemetryEventEntity
import com.visionguia.data.local.VisionGuiaDao
import com.visionguia.data.settings.SettingsRepository
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.first
import org.json.JSONObject
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class TelemetryRepository @Inject constructor(
    @ApplicationContext private val context: Context,
    private val dao: VisionGuiaDao,
    private val settings: SettingsRepository,
) {
    private var lastObstacleAt = 0L
    private var lastSensorAt = 0L
    private var lastDeviceHealthAt = 0L

    suspend fun onConsentChanged(enabled: Boolean) {
        if (enabled) {
            TelemetrySyncScheduler.configure(context)
            recordDeviceHealth("consent_enabled", false)
        } else {
            val needsDeletion = InstallationCredentials(context).requestDeletion()
            TelemetrySyncScheduler.cancel(context)
            dao.clearTelemetry()
            if (needsDeletion) {
                TelemetrySyncScheduler.enqueue(context)
            }
        }
    }

    suspend fun recordObstacleDetections(items: List<DetectedObject>) {
        val now = System.currentTimeMillis()
        if (items.isEmpty() || now - lastObstacleAt < OBSTACLE_SAMPLE_MS) return
        lastObstacleAt = now
        val strongest = items.maxByOrNull { it.confidence } ?: return
        val center = strongest.boundingBox.centerX() / strongest.frameWidth.coerceAtLeast(1f)
        val direction = when {
            center < .38f -> "left"
            center > .62f -> "right"
            else -> "front"
        }
        record(
            type = "obstacle_detection",
            severity = "info",
            source = "camera_yolo",
            payload = JSONObject()
                .put("label", strongest.label.take(100))
                .put("confidence", strongest.confidence.toDouble())
                .put("direction", direction)
                .put("detection_count", items.size),
            occurredAt = strongest.timestamp.coerceAtMost(now),
        )
    }

    suspend fun recordSensor(reading: SensorReading, connectionState: String) {
        val now = System.currentTimeMillis()
        if (now - lastSensorAt < SENSOR_SAMPLE_MS) return
        lastSensorAt = now
        record(
            type = "sensor",
            severity = "info",
            source = "esp32_ble",
            payload = JSONObject()
                .put("sensor_type", reading.type.name.lowercase())
                .putNullable("distance_cm", reading.distanceCm)
                .put("angle_degrees", reading.angleDegrees.toDouble())
                .put("confidence", reading.confidence.toDouble())
                .put("connection_state", connectionState),
            occurredAt = reading.timestamp,
        )
    }

    suspend fun recordSensorConnection(state: String) = record(
        type = "sensor",
        severity = if (state == "error") "warning" else "info",
        source = "esp32_ble",
        payload = JSONObject().put("sensor_type", "connection").put("connection_state", state),
    )

    suspend fun recordAlert(level: String, distanceCm: Float?) = record(
        type = "alert",
        severity = if (level == "critical") "critical" else "warning",
        source = "proximity_policy",
        payload = JSONObject()
            .put("kind", "proximity")
            .put("level", level)
            .putNullable("distance_cm", distanceCm)
            .put("acknowledged", false),
    )

    suspend fun recordSos(state: String, failureCode: String? = null) = record(
        type = "sos",
        severity = if (state in setOf("confirmed", "sent", "failed")) "critical" else "warning",
        source = "emergency_manager",
        payload = JSONObject().put("state", state).putNullable("failure_code", failureCode?.take(80)),
    )

    suspend fun recordDeviceHealth(appState: String, sensorConnected: Boolean) {
        if (!settings.settings.first().telemetryConsent) return
        val now = System.currentTimeMillis()
        if (appState != "consent_enabled" && now - lastDeviceHealthAt < DEVICE_HEALTH_SAMPLE_MS) return
        lastDeviceHealthAt = now
        val battery = context.getSystemService(BatteryManager::class.java)
            ?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
            ?.takeIf { it in 0..100 }
        record(
            type = "device_health",
            severity = "info",
            source = "android_app",
            payload = JSONObject()
                .putNullable("battery_percent", battery)
                .put("app_state", appState.take(32))
                .put("sensor_connected", sensorConnected)
                .put("pending_sync_count", dao.pendingTelemetryCount())
                .put("network_type", networkType()),
        )
    }

    private suspend fun record(
        type: String,
        severity: String,
        source: String,
        payload: JSONObject,
        occurredAt: Long = System.currentTimeMillis(),
    ) {
        if (!settings.settings.first().telemetryConsent) return
        dao.enqueueTelemetry(
            TelemetryEventEntity(
                id = UUID.randomUUID().toString(),
                eventType = type,
                occurredAt = occurredAt,
                severity = severity,
                source = source,
                payloadJson = payload.toString(),
            ),
        )
        TelemetrySyncScheduler.enqueue(context)
    }

    private fun networkType(): String {
        val manager = context.getSystemService(ConnectivityManager::class.java) ?: return "none"
        val capabilities = manager.getNetworkCapabilities(manager.activeNetwork) ?: return "none"
        return when {
            capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "wifi"
            capabilities.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "cellular"
            capabilities.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "ethernet"
            else -> "other"
        }
    }

    private fun JSONObject.putNullable(key: String, value: Any?): JSONObject =
        put(key, value ?: JSONObject.NULL)

    companion object {
        private const val OBSTACLE_SAMPLE_MS = 10_000L
        private const val SENSOR_SAMPLE_MS = 15_000L
        private const val DEVICE_HEALTH_SAMPLE_MS = 60_000L
    }
}
