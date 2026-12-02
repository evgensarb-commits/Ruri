package com.ruri

import android.app.Application

class RuriApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        AlarmScheduler.initialize(this)
    }
}
