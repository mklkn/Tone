package ru.gsmbridge.app

import android.app.Application
import ru.gsmbridge.shared.SetupUi

class ServerApp : Application() {
    override fun onCreate() {
        super.onCreate()
        SetupUi.applyLanguage(BridgeConfig(this).language)
    }
}
