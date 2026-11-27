package com.indodevstudio.lensdrop.utils

import android.content.Context
import androidx.appcompat.app.AppCompatDelegate

object ThemeManager {
    private const val PREF_NAME = "lensdrop_prefs"
    private const val KEY_THEME = "app_theme_mode" // "system", "light", "dark"

    fun applySavedTheme(context: Context) {
        val mode = getSavedTheme(context)
        applyTheme(context, mode, save = false)
    }

    fun getSavedTheme(context: Context): String {
        return context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .getString(KEY_THEME, "system") ?: "system"
    }

    fun applyTheme(context: Context, mode: String, save: Boolean = true) {
        if (save) {
            context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
                .edit()
                .putString(KEY_THEME, mode)
                .apply()
        }

        val nightMode = when (mode) {
            "light" -> AppCompatDelegate.MODE_NIGHT_NO
            "dark" -> AppCompatDelegate.MODE_NIGHT_YES
            else -> AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM
        }
        AppCompatDelegate.setDefaultNightMode(nightMode)
    }
}