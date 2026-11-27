package com.visionguia.performance

import android.content.Context
import android.os.Build
import android.os.Debug
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import androidx.core.content.ContextCompat
import java.io.Closeable
import java.util.Locale

class DevicePerformanceMonitor(context: Context) : Closeable {
    private val appContext = context.applicationContext
    private val powerManager = appContext.getSystemService(PowerManager::class.java)
    @Volatile
    var thermalStatus: Int = readThermalStatus()
        private set

    private val thermalListener = PowerManager.OnThermalStatusChangedListener { status ->
        thermalStatus = status
    }

    private var windowStartedAt = SystemClock.elapsedRealtime()
    private var framesSeen = 0
    private var framesProcessed = 0
    private var framesDropped = 0
    private var inferenceCount = 0
    private var totalInferenceMs = 0L

    init {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            powerManager?.addThermalStatusListener(
                ContextCompat.getMainExecutor(appContext),
                thermalListener,
            )
        }
    }

    @Synchronized
    fun recordFrame(processed: Boolean) {
        framesSeen++
        if (processed) {
            framesProcessed++
        } else {
            framesDropped++
        }
        reportIfDue()
    }

    @Synchronized
    fun recordInference(inferenceMs: Long) {
        inferenceCount++
        totalInferenceMs += inferenceMs
        reportIfDue()
    }

    private fun reportIfDue() {
        val now = SystemClock.elapsedRealtime()
        val windowDurationMs = now - windowStartedAt
        if (windowDurationMs < REPORT_INTERVAL_MS) return

        val usedHeapMb = (Runtime.getRuntime().totalMemory() - Runtime.getRuntime().freeMemory()) / BYTES_PER_MB
        val maxHeapMb = Runtime.getRuntime().maxMemory() / BYTES_PER_MB
        val appPssMb = Debug.getPss() / 1024
        val averageInferenceMs = if (inferenceCount == 0) 0 else totalInferenceMs / inferenceCount
        val effectiveFps = framesProcessed * 1_000f / windowDurationMs
        Log.i(
            TAG,
            "window=${windowDurationMs}ms frames=$framesProcessed/$framesSeen " +
                "dropped=$framesDropped fps=${"%.2f".format(Locale.US, effectiveFps)} inferenceAvg=${averageInferenceMs}ms " +
                "heap=${usedHeapMb}/${maxHeapMb}MB pss=${appPssMb}MB thermal=$thermalStatus"
        )
        windowStartedAt = now
        framesSeen = 0
        framesProcessed = 0
        framesDropped = 0
        inferenceCount = 0
        totalInferenceMs = 0L
    }

    override fun close() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            powerManager?.removeThermalStatusListener(thermalListener)
        }
    }

    private fun readThermalStatus(): Int =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) powerManager?.currentThermalStatus ?: 0 else 0

    private companion object {
        const val TAG = "VisionGuiaPerformance"
        const val REPORT_INTERVAL_MS = 30_000L
        const val BYTES_PER_MB = 1024L * 1024L
    }
}
