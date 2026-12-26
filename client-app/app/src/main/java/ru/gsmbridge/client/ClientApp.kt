package ru.gsmbridge.client

import android.app.Application
import ru.gsmbridge.shared.SetupUi

class ClientApp : Application() {
    override fun onCreate() {
        super.onCreate()
        val prefs = ClientPrefs(this)
        SetupUi.applyTheme(prefs.themeMode)
        SetupUi.applyLanguage(prefs.language)
        ClientNotifications.createChannels(this)
    }

    companion object {
        fun applyTheme(mode: String) = SetupUi.applyTheme(mode)
    }
}
