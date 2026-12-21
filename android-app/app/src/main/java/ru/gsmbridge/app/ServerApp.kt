package ru.gsmbridge.app

import android.app.Application
import androidx.appcompat.app.AppCompatDelegate
import ru.gsmbridge.shared.SetupUi

class ServerApp : Application() {
    override fun onCreate() {
        super.onCreate()
        val config = BridgeConfig(this)
        applyTheme(config.themeMode)
        SetupUi.applyLanguage(config.language)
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
