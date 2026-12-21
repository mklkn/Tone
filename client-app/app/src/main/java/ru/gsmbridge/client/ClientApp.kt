package ru.gsmbridge.client

import android.app.Application
import androidx.appcompat.app.AppCompatDelegate
import ru.gsmbridge.shared.SetupUi

class ClientApp : Application() {
    override fun onCreate() {
        super.onCreate()
        val prefs = ClientPrefs(this)
        applyTheme(prefs.themeMode)
        SetupUi.applyLanguage(prefs.language)
    }

    companion object {
        fun applyTheme(mode: String) {
            val night = when (mode) {
                "dark" -> AppCompatDelegate.MODE_NIGHT_YES
                "light" -> AppCompatDelegate.MODE_NIGHT_NO
                else -> AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM
            }
            AppCompatDelegate.setDefaultNightMode(night)
        }
    }
}
