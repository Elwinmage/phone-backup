package io.github.elwinmage.phonebackup

import android.Manifest
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiManager

object HomeWifi {
    private val permissions =
        listOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_BACKGROUND_LOCATION)

    fun canReadName(context: Context) =
        permissions.all { context.checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED }

    /**
     * False only when connected to a Wi-Fi known to be another one. Android
     * hides the name without the location permission; then the server decides:
     * its certificate is verified before anything is sent.
     */
    fun maybeHome(context: Context, home: String): Boolean {
        if (home.isEmpty()) return true
        val name = currentName(context) ?: return true
        return name == home
    }

    @Suppress("DEPRECATION") // The replacement needs a callback kept registered
    fun currentName(context: Context): String? {
        if (!canReadName(context)) return null
        val name = context.getSystemService(WifiManager::class.java).connectionInfo?.ssid ?: return null
        return if (name.length > 2 && name.startsWith("\"")) name.substring(1, name.length - 1) else null
    }

    /** Ask Android to wake the app up whenever the phone joins a Wi-Fi. */
    fun watch(context: Context) {
        val request = NetworkRequest.Builder().addTransportType(NetworkCapabilities.TRANSPORT_WIFI).build()
        // Mutable: the system adds the network to the intent. The same intent replaces the previous request.
        val intent = PendingIntent.getBroadcast(
            context, 0, Intent(context, WifiReceiver::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE,
        )
        context.getSystemService(ConnectivityManager::class.java).registerNetworkCallback(request, intent)
    }

    fun start(context: Context) {
        if (!Prefs(context).backupEnabled) return
        watch(context)
        BackupJob.schedulePeriodic(context)
    }
}

class WifiReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (Prefs(context).backupEnabled) BackupJob.onWifi(context)
    }
}

/** The Wi-Fi watch does not survive a reboot or an update of the app. */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == Intent.ACTION_BOOT_COMPLETED || intent.action == Intent.ACTION_MY_PACKAGE_REPLACED) {
            HomeWifi.start(context)
        }
    }
}
