package com.pdfreader

import android.app.Application
import androidx.appcompat.app.AppCompatDelegate
import com.pdfreader.data.SettingsStore

class PdfReaderApp : Application() {
    companion object {
        lateinit var instance: PdfReaderApp
            private set
    }

    override fun onCreate() {
        super.onCreate()
        instance = this
        val dark = SettingsStore(this).darkMode
        AppCompatDelegate.setDefaultNightMode(
            if (dark) AppCompatDelegate.MODE_NIGHT_YES else AppCompatDelegate.MODE_NIGHT_NO
        )
    }
}
