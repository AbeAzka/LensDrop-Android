package com.indodevstudio.lensdrop

import android.app.Application
import com.indodevstudio.lensdrop.utils.ThemeManager

class LensDropApp : Application() {
    override fun onCreate() {
        super.onCreate()
        ThemeManager.applySavedTheme(this)
    }
}