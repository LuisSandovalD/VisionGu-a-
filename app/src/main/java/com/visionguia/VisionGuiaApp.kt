package com.visionguia

import android.app.Application
import dagger.hilt.android.HiltAndroidApp
import com.visionguia.data.model.ModelDownloadWorker
import com.visionguia.data.telemetry.TelemetrySyncScheduler

@HiltAndroidApp
class VisionGuiaApp : Application() {
    override fun onCreate() {
        super.onCreate()
        TelemetrySyncScheduler.configure(this)
        ModelDownloadWorker.enqueue(this)
    }
}
