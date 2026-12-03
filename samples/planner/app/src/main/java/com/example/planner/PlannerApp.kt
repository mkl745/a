package com.example.planner

import android.app.Application
import com.example.planner.core.repo.PlannerRepository

class PlannerApp : Application() {
    override fun onCreate() {
        super.onCreate()
        CrashLog.install(this)
        val prefs = Prefs(this)
        if (BuildConfig.SEED_SAMPLE_DATA && !prefs.seeded) {
            prefs.seeded = true
            PlannerRepository.get(this).seedSampleData()
        }
    }
}
