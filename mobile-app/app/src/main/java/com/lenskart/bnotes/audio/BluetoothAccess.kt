package com.lenskart.bnotes.audio

import android.Manifest
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.pm.PackageManager
import android.location.LocationManager
import android.os.Build
import androidx.core.content.ContextCompat

/**
 * Bluetooth LE preconditions for the B Lens glasses link. Bluetooth is a radio link, not an IP
 * network: it works in airplane mode and never needs android.permission.INTERNET.
 */
object BluetoothAccess {

    /** Runtime permissions needed to scan for and connect to B Lens on this Android version. */
    fun requiredPermissions(): Array<String> =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            arrayOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)
        } else {
            // Android 8–11 only return BLE scan results with location permission.
            arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)
        }

    fun missingPermissions(context: Context): List<String> = requiredPermissions().filter {
        ContextCompat.checkSelfPermission(context, it) != PackageManager.PERMISSION_GRANTED
    }

    fun adapter(context: Context): BluetoothAdapter? = try {
        context.getSystemService(BluetoothManager::class.java)?.adapter
    } catch (_: Exception) {
        null
    }

    fun hasBluetoothLe(context: Context): Boolean =
        context.packageManager.hasSystemFeature(PackageManager.FEATURE_BLUETOOTH_LE) && adapter(context) != null

    fun isAdapterOn(context: Context): Boolean = try {
        adapter(context)?.isEnabled == true
    } catch (_: SecurityException) {
        false
    }

    /** Android 11 and older need Location services on for BLE scans to return anything. */
    fun locationServicesNeeded(context: Context): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) return false
        return try {
            val lm = context.getSystemService(LocationManager::class.java) ?: return false
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) !lm.isLocationEnabled
            else !(lm.isProviderEnabled(LocationManager.GPS_PROVIDER) || lm.isProviderEnabled(LocationManager.NETWORK_PROVIDER))
        } catch (_: Exception) {
            false
        }
    }
}
