package com.visionguia

import android.app.Application
import dagger.hilt.android.HiltAndroidApp

@HiltAndroidApp
class VisionGuiaApp : Application() {
    override fun onCreate() = super.onCreate()
}
