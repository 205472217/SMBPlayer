package com.example.smbtv

import android.app.Application
import android.net.ConnectivityManager
import android.net.Network
import java.io.File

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
        // Playback keeps its blocks in memory now; drop the disk caches earlier versions wrote.
        Thread({
            for (name in listOf("smb-media", "smb-media-v2")) {
                runCatching { File(cacheDir, name).deleteRecursively() }
            }
        }, "smb-cache-cleanup").apply { isDaemon = true }.start()
    }
}
