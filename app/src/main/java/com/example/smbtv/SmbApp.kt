package com.example.smbtv

import android.app.Application
import android.net.ConnectivityManager
import android.net.Network

/**
 * Drops cached SMB sessions whenever the default network comes or goes. A Wi-Fi switch or a
 * corrected IP leaves old sockets looking "connected" while every request times out, so starting
 * fresh is what makes browsing work again without restarting the app.
 */
class SmbApp : Application() {

    private val networkCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) = Smb.invalidateAll()

        override fun onLost(network: Network) = Smb.invalidateAll()
    }

    override fun onCreate() {
        super.onCreate()
        runCatching {
            getSystemService(ConnectivityManager::class.java)
                .registerDefaultNetworkCallback(networkCallback)
        }
    }
}
