package com.roadcapture.app

import android.app.Application
import com.roadcapture.app.record.RecordingController

class RoadApp : Application() {
    lateinit var controller: RecordingController
        private set

    override fun onCreate() {
        super.onCreate()
        controller = RecordingController(this)
    }
}
