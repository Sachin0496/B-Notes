package com.lenskart.bnotes

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.Network
import android.provider.Settings
import com.lenskart.bnotes.model.OfflineVerification

/**
 * Verifies device offline posture using OS settings, ConnectivityManager capabilities,
 * and a runtime check confirming `android.permission.INTERNET` is not granted.
 * Does not require the INTERNET permission.
 */
class OfflineStatusMonitor(private val context: Context) {

    private val connectivity = context.getSystemService(ConnectivityManager::class.java)

    fun observe(refresh: () -> Unit): AutoCloseable {
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) = refresh()
            override fun onLost(network: Network) = refresh()
        }
        connectivity?.registerDefaultNetworkCallback(callback)
        return AutoCloseable { connectivity?.unregisterNetworkCallback(callback) }
    }

    fun check(): OfflineVerification {
        val airplaneModeOn = try {
            Settings.Global.getInt(
                context.contentResolver,
                Settings.Global.AIRPLANE_MODE_ON,
                0
            ) != 0
        } catch (_: Exception) {
            false
        }

        // The B Lens glasses link is Bluetooth LE GATT, which never creates an Android Network,
        // so it cannot make this report a connection. (Bluetooth *tethering* would, correctly.)
        val hasNetworkConnection = try {
            // A local Wi-Fi link still counts, even without a route to the Internet.
            connectivity == null || connectivity.activeNetwork != null
        } catch (_: Exception) {
            true // Avoid an offline claim on an unknown network.
        }

        val hasInternetPermission = try {
            context.packageManager.checkPermission(
                Manifest.permission.INTERNET,
                context.packageName
            ) == PackageManager.PERMISSION_GRANTED
        } catch (_: Exception) {
            false
        }

        return OfflineVerification(
            airplaneModeOn = airplaneModeOn,
            hasNetworkConnection = hasNetworkConnection,
            hasInternetPermission = hasInternetPermission
        )
    }
}
