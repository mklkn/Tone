package ru.gsmbridge.app

import android.app.Application
import ru.gsmbridge.shared.SetupUi

class ServerApp : Application() {
    override fun onCreate() {
        super.onCreate()
        val config = BridgeConfig(this)
        SetupUi.applyTheme(config.themeMode)
        SetupUi.applyLanguage(config.language)
    }

    companion object {
        fun applyTheme(mode: String) = SetupUi.applyTheme(mode)
    }
}
