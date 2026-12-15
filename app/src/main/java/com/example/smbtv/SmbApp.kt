package com.example.smbtv

import android.app.Application
import android.net.ConnectivityManager
import android.net.Network

/**
 * Closes every SMB connection whenever the default network comes or goes, so a Wi-Fi switch or a
 * corrected IP can't leave a dead socket blocking the next operation.
 */
class SmbApp : Application() {

    private val networkCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) = Smb.closeAll()

        override fun onLost(network: Network) = Smb.closeAll()
    }

    override fun onCreate() {
        super.onCreate()
        runCatching {
            getSystemService(ConnectivityManager::class.java)
                .registerDefaultNetworkCallback(networkCallback)
        }
        // Scan the cache index off the main thread so the first playback doesn't pay for it.
        Thread({ runCatching { SmbCache.get(this) } }, "smb-cache").apply { isDaemon = true }.start()
    }
}
