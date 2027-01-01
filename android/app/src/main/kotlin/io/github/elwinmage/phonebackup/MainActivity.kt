package io.github.elwinmage.phonebackup

import android.Manifest
import android.annotation.SuppressLint
import android.app.AlertDialog
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import android.text.InputType
import android.text.format.DateUtils
import android.view.View
import android.widget.Button
import android.widget.CheckBox
import android.widget.ProgressBar
import android.widget.TextView
import io.github.elwinmage.phonebackup.core.Api
import io.github.elwinmage.phonebackup.core.ApiException
import java.io.IOException

/** Main screen: pairing, then permissions and state of the backup. */
class MainActivity : Screen() {
    private var status: TextView? = null
    private var bar: ProgressBar? = null
    private var button: Button? = null
    private val handler = Handler(Looper.getMainLooper())
    private val refresh = object : Runnable {
        override fun run() {
            showStatus()
            handler.postDelayed(this, 1000)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        HomeWifi.start(this)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
    }

    override fun onResume() {
        super.onResume()
        // Permissions may have changed in the settings
        build()
        handler.post(refresh)
    }

    override fun onPause() {
        handler.removeCallbacks(refresh)
        super.onPause()
    }

    override fun build() {
        if (prefs.restoring) {
            startActivity(Intent(this, RestoreActivity::class.java))
            finish()
            return
        }
        content.removeAllViews()
        status = null
        bar = null
        button = null
        text(getString(R.string.app_name), 26f)
        // A pairing link never replaces a pairing by itself
        val link = intent?.data?.takeIf { it.scheme == "phonebackup" && it.host == "pair" }
        if (prefs.pairing == null) pairingForm(link) else dashboard()
    }

    // --- pairing -------------------------------------------------------------

    private fun pairingForm(link: Uri?) {
        text(getString(R.string.pair_help))
        val host = field(R.string.server, link?.getQueryParameter("host") ?: "", InputType.TYPE_TEXT_VARIATION_URI)
        val port = field(R.string.port, link?.getQueryParameter("port") ?: "8787", InputType.TYPE_CLASS_NUMBER)
        val code = field(
            R.string.code, link?.getQueryParameter("code") ?: "",
            InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS,
        )
        val message = text("")
        action(getString(R.string.pair)) { view ->
            val address = host.text.toString().trim()
            val number = port.text.toString().toIntOrNull()?.takeIf { it in 1..65535 }
            if (address.isEmpty() || number == null || code.text.isBlank()) return@action
            view.isEnabled = false
            message.text = getString(R.string.pairing)
            Thread {
                val error = try {
                    val result = Api.pair(address, number, code.text.toString(), "${Build.MANUFACTURER} ${Build.MODEL}")
                    prefs.name = result.name
                    prefs.homeSsid = result.homeSsid
                    prefs.lastSuccess = 0
                    // Set first: no backup may ever start with a restore access
                    prefs.restoring = result.restore
                    prefs.pairing = result.pairing
                    null
                } catch (e: ApiException) {
                    getString(if (e.status == 403) R.string.bad_code else R.string.pair_failed, e.message)
                } catch (e: IOException) {
                    getString(R.string.unreachable, e.message ?: "")
                }
                runOnUiThread {
                    if (isDestroyed) return@runOnUiThread
                    if (error == null) {
                        HomeWifi.start(this)
                        build()
                    } else {
                        message.text = error
                        view.isEnabled = true
                    }
                }
            }.start()
        }
    }

    // --- dashboard -----------------------------------------------------------

    private fun dashboard() {
        text(getString(R.string.paired_as, prefs.name, prefs.pairing!!.host))
        status = text("", 18f)
        bar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).also { content.addView(it) }
        button = action(getString(R.string.backup_now)) {
            prefs.lastError = ""
            if (!BackupJob.startNow(this)) prefs.lastError = getString(R.string.not_started)
            showStatus()
        }

        text(getString(R.string.saved_data), 20f)
        permission(R.string.files, FileScanner.allowed) {
            open(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION)
        }
        permission(R.string.contacts, Manifest.permission.READ_CONTACTS)
        permission(R.string.messages, Manifest.permission.READ_SMS)
        permission(R.string.calls, Manifest.permission.READ_CALL_LOG)
        permission(R.string.calendar, Manifest.permission.READ_CALENDAR)
        content.addView(
            CheckBox(this).apply {
                text = getString(R.string.whatsapp)
                isChecked = prefs.whatsApp
                setOnCheckedChangeListener { _, checked -> prefs.whatsApp = checked }
            },
        )

        text(getString(R.string.automation), 20f)
        permission(
            R.string.photo_location,
            Manifest.permission.ACCESS_MEDIA_LOCATION, Manifest.permission.READ_MEDIA_IMAGES,
            Manifest.permission.READ_MEDIA_VIDEO,
        )
        permission(R.string.notifications, Manifest.permission.POST_NOTIFICATIONS)
        val unrestricted = getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(packageName)
        permission(R.string.battery, unrestricted) { allowBackground() }
        // Else Android withdraws the permissions after a few months without opening the app
        permission(R.string.unused, packageManager.isAutoRevokeWhitelisted) { openAppSettings() }
        val name = prefs.homeSsid.ifEmpty { "?" }
        permission(getString(R.string.home_wifi, name), HomeWifi.canReadName(this)) { askLocation() }

        text(getString(R.string.restricted_help))
        action(getString(R.string.app_settings)) { openAppSettings() }
        action(getString(R.string.unpair)) {
            AlertDialog.Builder(this).setMessage(R.string.unpair_confirm)
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(R.string.unpair) { _, _ ->
                    BackupJob.cancelAll(this)
                    prefs.pairing = null
                    build()
                }.show()
        }
    }

    private fun showStatus() {
        val view = status ?: return
        val running = BackupJob.isRunning
        val progress = BackupJob.progress
        val lines = ArrayList<String>()
        if (running) {
            lines.add(progress?.let { getString(R.string.progress, it.done, it.total) } ?: getString(R.string.running))
        } else if (prefs.lastSuccess == 0L) {
            lines.add(getString(R.string.never))
        } else {
            val now = System.currentTimeMillis()
            lines.add(getString(R.string.last_backup, DateUtils.getRelativeTimeSpanString(prefs.lastSuccess, now, 60_000)))
            lines.add(prefs.lastDetail)
        }
        if (!running && prefs.lastError.isNotEmpty()) lines.add("⚠ ${prefs.lastError}")
        val text = lines.joinToString("\n")
        if (view.text.toString() != text) view.text = text
        button?.isEnabled = !running
        bar?.apply {
            visibility = if (running) View.VISIBLE else View.GONE
            isIndeterminate = progress == null
            max = progress?.total ?: 0
            this.progress = progress?.done ?: 0
        }
    }

    // --- permissions ---------------------------------------------------------

    private fun permission(label: Int, vararg names: String) =
        permission(label, names.all { checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED }) {
            requestPermissions(arrayOf(*names), 1)
        }

    private fun permission(label: Int, granted: Boolean, ask: () -> Unit) =
        permission(getString(label), granted, ask)

    private fun permission(label: String, granted: Boolean, ask: () -> Unit) {
        if (granted) text("✓ $label") else action(getString(R.string.allow, label)) { ask() }
    }

    /** Android wants two steps: while the app is used, then all the time. */
    private fun askLocation() {
        AlertDialog.Builder(this).setMessage(getString(R.string.location_help, prefs.homeSsid))
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(android.R.string.ok) { _, _ ->
                val fine = Manifest.permission.ACCESS_FINE_LOCATION
                if (checkSelfPermission(fine) == PackageManager.PERMISSION_GRANTED) {
                    requestPermissions(arrayOf(Manifest.permission.ACCESS_BACKGROUND_LOCATION), 1)
                } else {
                    requestPermissions(arrayOf(fine, Manifest.permission.ACCESS_COARSE_LOCATION), 1)
                }
            }.show()
    }

    @SuppressLint("BatteryLife") // Not distributed on Google Play; a backup is a legitimate use
    private fun allowBackground() = open(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS)
}
