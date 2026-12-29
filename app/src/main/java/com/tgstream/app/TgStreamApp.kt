package com.tgstream.app

import android.app.Application

class TgStreamApp : Application() {
    lateinit var prefs: PrefsManager
        private set
    lateinit var tgClient: TgClientManager
        private set
    lateinit var streamServer: LocalStreamServer
        private set

    override fun onCreate() {
        super.onCreate()
        prefs = PrefsManager(this)
        tgClient = TgClientManager(this, prefs)
        streamServer = LocalStreamServer(tgClient)
        streamServer.start()
        tgClient.startIfCredentialsPresent()
    }

    override fun onTerminate() {
        streamServer.stop()
        super.onTerminate()
    }
}
