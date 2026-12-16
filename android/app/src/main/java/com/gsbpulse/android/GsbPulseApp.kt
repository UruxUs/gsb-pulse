package com.gsbpulse.android

import android.app.Application
import com.gsbpulse.android.engine.PulseEngine

class GsbPulseApp : Application() {
    lateinit var engine: PulseEngine
        private set

    override fun onCreate() {
        super.onCreate()
        engine = PulseEngine(this)
    }
}
