package com.fastvpn.app

import android.app.Application

class FastVpnApp : Application() {
    override fun onCreate() {
        super.onCreate()
        // The Quick Settings tile follows the VPN's state as it changes,
        // not only when the panel is opened.
        TileSync.start(this)
        // The home-screen widget too, only when the state changes.
        WidgetSync.start(this)
    }
}
