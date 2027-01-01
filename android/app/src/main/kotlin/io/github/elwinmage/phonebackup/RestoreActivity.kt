package io.github.elwinmage.phonebackup

import android.Manifest
import android.app.AlertDialog
import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.text.format.Formatter
import android.view.View
import android.widget.Button
import android.widget.CheckBox
import android.widget.ProgressBar
import android.widget.TextView
import io.github.elwinmage.phonebackup.core.Api
import io.github.elwinmage.phonebackup.core.Image
import io.github.elwinmage.phonebackup.core.Json
import io.github.elwinmage.phonebackup.core.RemoteFile
import io.github.elwinmage.phonebackup.core.RestorePlan
import java.io.File
import java.io.IOException
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle

/** Shown instead of the main screen when the server gave an access to restore. */
class RestoreActivity : Screen() {
    private var images: List<Image>? = null
    private var files: List<RemoteFile>? = null
    private var error: String? = null

    /** The restoration was asked for: permissions are requested one after the other. */
    private var starting = false
    private var asked: String? = null

    private var status: TextView? = null
    private var bar: ProgressBar? = null
    private var wasRunning = false
    private var offeredSmsBack = false
    private val handler = Handler(Looper.getMainLooper())
    private val refresh = object : Runnable {
        override fun run() {
            if (wasRunning != RestoreJob.isRunning || offeredSmsBack != canGiveSmsBack()) build() else showStatus()
            handler.postDelayed(this, 1000)
        }
    }

    private class Section(val name: String, val label: Int, val byDefault: Boolean = true)

    private val sections = listOf(
        Section("Photos", R.string.photos),
        Section("Documents", R.string.documents),
        Section("WhatsApp", R.string.whatsapp_short),
        Section("Messages", R.string.messages),
        Section("Calls", R.string.calls),
        Section("Contacts", R.string.contacts),
        // Online calendars come back with their account
        Section("Calendar", R.string.calendar, byDefault = false),
    )

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (!prefs.restoring) {
            leave()
            return
        }
        load()
    }

    override fun onResume() {
        super.onResume()
        if (!prefs.restoring) return
        if (!SmsRole.held(this) && !starting && !RestoreJob.isRunning) SmsRole.enable(this, false)
        if (starting) proceed() else resume()
        build()
        handler.post(refresh)
    }

    override fun onPause() {
        handler.removeCallbacks(refresh)
        super.onPause()
    }

    /** Goes on by itself once the SMS application is changed, or after Android killed this one. */
    private fun resume() {
        if (!prefs.restoreActive || RestoreJob.isRunning) return
        when (RestorePlan.next(prefs.restoreSections, prefs.restoreDone, SmsRole.held(this))) {
            RestorePlan.Step.GIVE_SMS_BACK -> Unit // the screen asks for it
            RestorePlan.Step.MESSAGES -> {
                // The role may have been lost in the middle: ask for it again
                starting = true
                asked = null
                proceed()
            }
            else -> {
                // Once for the SMS application, once for bad luck. Then the button must be pressed
                if (prefs.restoreRetries >= 2) {
                    prefs.restoreActive = false
                    prefs.restoreRetries = 0
                    prefs.restoreReport = getString(R.string.restore_crashed)
                    return
                }
                prefs.restoreRetries++
                RestoreJob.start(this)
            }
        }
    }

    // --- content of the backups ----------------------------------------------

    private fun load() {
        val api = Api(prefs.pairing ?: return)
        error = null
        Thread {
            try {
                val found = api.images()
                if (found.none { it.name == prefs.restoreImage }) {
                    prefs.restoreImage = (found.firstOrNull { !it.partial } ?: found.firstOrNull())?.name ?: ""
                }
                val manifest = if (prefs.restoreImage.isEmpty()) emptyList() else api.manifest(prefs.restoreImage)
                runOnUiThread {
                    images = found
                    files = manifest
                    if (prefs.restoreSections.isEmpty()) {
                        prefs.restoreSections = sections.filter { it.byDefault && count(it) > 0 }.map { it.name }.toSet()
                    }
                    build()
                }
            } catch (e: IOException) {
                runOnUiThread {
                    error = getString(R.string.unreachable, e.message ?: "")
                    build()
                }
            }
        }.start()
    }

    private fun of(section: Section) = files.orEmpty().filter { it.path.startsWith("${section.name}/") }

    private fun count(section: Section) = of(section).size

    private fun size(bytes: Long) = Formatter.formatShortFileSize(this, bytes)

    private fun describe(image: Image): String {
        val date = LocalDateTime.parse(image.name, DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss"))
            .format(DateTimeFormatter.ofLocalizedDateTime(FormatStyle.MEDIUM, FormatStyle.SHORT))
        val partial = if (image.partial) " ⚠ ${getString(R.string.partial)}" else ""
        return "$date · ${image.files} · ${size(image.size)}$partial"
    }

    // --- screen --------------------------------------------------------------

    override fun build() {
        content.removeAllViews()
        status = null
        bar = null
        wasRunning = RestoreJob.isRunning
        text(getString(R.string.restore_title), 26f)
        text(getString(R.string.restore_intro, prefs.name))
        val found = images
        when {
            error != null -> {
                text("⚠ $error")
                action(getString(R.string.retry)) { load() }
            }
            found == null -> text(getString(R.string.loading))
            found.isEmpty() -> text(getString(R.string.no_image))
            else -> choices(found)
        }
        status = text("")
        bar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).also { content.addView(it) }
        showStatus()
        offeredSmsBack = canGiveSmsBack()
        if (offeredSmsBack) {
            text("⚠ ${getString(R.string.sms_back_help)}")
            action(getString(R.string.sms_back)) { startActivity(Intent(Settings.ACTION_MANAGE_DEFAULT_APPS_SETTINGS)) }
        }
        if (!wasRunning) afterwards()
    }

    private fun choices(found: List<Image>) {
        val current = found.firstOrNull { it.name == prefs.restoreImage } ?: return
        val picker = action(getString(R.string.image, describe(current))) {
            AlertDialog.Builder(this).setItems(found.map(::describe).toTypedArray()) { _, index ->
                prefs.restoreImage = found[index].name
                prefs.restoreActive = false
                prefs.restoreDone = emptySet()
                files = null
                images = null
                load()
                build()
            }.show()
        }
        picker.isEnabled = !wasRunning
        for (section in sections) {
            val present = of(section)
            content.addView(
                CheckBox(this).apply {
                    val name = getString(section.label)
                    text = if (present.isEmpty()) {
                        getString(R.string.absent, name)
                    } else {
                        "$name (${size(present.sumOf { it.size })})"
                    }
                    isEnabled = present.isNotEmpty() && !wasRunning
                    isChecked = present.isNotEmpty() && section.name in prefs.restoreSections
                    setOnCheckedChangeListener { _, checked ->
                        prefs.restoreSections =
                            if (checked) prefs.restoreSections + section.name else prefs.restoreSections - section.name
                    }
                },
            )
        }
        text(getString(R.string.accounts_first))
        action(getString(R.string.restore)) { confirm() }.isEnabled = !wasRunning
    }

    /** What is left to do by hand once the job is over. */
    private fun afterwards() {
        if (ContactsFile.file(this).exists()) {
            action(getString(R.string.import_contacts)) {
                try {
                    startActivity(ContactsFile.importIntent())
                } catch (e: ActivityNotFoundException) {
                    message(getString(R.string.no_contacts_app))
                }
            }
        }
        if (files.orEmpty().any { it.path == APPS }) {
            action(getString(R.string.reinstall_apps)) { showApps(it) }
        }
        text(getString(R.string.finish_help))
        action(getString(R.string.finish)) {
            AlertDialog.Builder(this)
                .setMessage(if (prefs.restoreActive) R.string.finish_incomplete else R.string.finish_confirm)
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(R.string.finish) { _, _ -> finishRestoration() }.show()
        }
    }

    private fun finishRestoration() {
        if (SmsRole.held(this)) {
            message(getString(R.string.sms_back_help))
            return
        }
        RestoreJob.cancel(this)
        SmsRole.enable(this, false)
        File(filesDir, "restore").deleteRecursively()
        prefs.pairing = null
        prefs.restoring = false
        prefs.restoreActive = false
        prefs.restoreResults = ""
        prefs.restoreImage = ""
        prefs.restoreReport = ""
        prefs.restoreSections = emptySet()
        prefs.restoreDone = emptySet()
        leave()
    }

    private fun leave() {
        startActivity(Intent(this, MainActivity::class.java))
        finish()
    }

    /** As soon as the messages are restored, without waiting for the photos. */
    private fun canGiveSmsBack() =
        SmsRole.held(this) && !starting && (!RestoreJob.isRunning || "Messages" in prefs.restoreDone)

    private fun showStatus() {
        val state = RestoreJob.state
        val value = state?.label ?: prefs.restoreReport
        status?.let { if (it.text.toString() != value) it.text = value }
        bar?.apply {
            visibility = if (wasRunning) View.VISIBLE else View.GONE
            isIndeterminate = state == null || state.total == 0L
            max = 1000
            if (state != null && state.total > 0) progress = (state.done * 1000 / state.total).toInt()
        }
    }

    private fun message(text: String) =
        AlertDialog.Builder(this).setMessage(text).setPositiveButton(android.R.string.ok, null).show()

    private fun showApps(button: Button) {
        val api = Api(prefs.pairing ?: return)
        val entry = files.orEmpty().first { it.path == APPS }
        button.isEnabled = false
        Thread {
            val result = runCatching {
                val file = File.createTempFile("apps", ".json", cacheDir)
                try {
                    api.download(entry.sha, file) {}
                    (Json.read(file.readText()) as List<*>).map { it as Map<*, *> }
                        .filter { packageManager.getLaunchIntentForPackage(it["package"] as String) == null }
                } finally {
                    file.delete()
                }
            }
            runOnUiThread {
                if (isDestroyed) return@runOnUiThread
                button.isEnabled = true
                val apps = result.getOrElse {
                    message(getString(R.string.unreachable, it.message ?: ""))
                    return@runOnUiThread
                }
                AlertDialog.Builder(this).setTitle(getString(R.string.missing_apps, apps.size))
                    .setItems(apps.map { it["name"].toString() }.toTypedArray()) { _, index ->
                        val link = Uri.parse("market://details?id=${apps[index]["package"]}")
                        runCatching { startActivity(Intent(Intent.ACTION_VIEW, link)) }
                    }.show()
            }
        }.start()
    }

    // --- start ---------------------------------------------------------------

    private fun confirm() {
        val chosen = prefs.restoreSections
        if (chosen.isEmpty()) return
        val notes = ArrayList<String>()
        if ("WhatsApp" in chosen) notes.add(getString(R.string.whatsapp_help))
        if ("Messages" in chosen) notes.add(getString(R.string.sms_role_help))
        notes.add(getString(R.string.never_overwrites))
        AlertDialog.Builder(this).setMessage(notes.joinToString("\n\n"))
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(R.string.restore) { _, _ ->
                // Asked again on purpose: nothing is skipped, duplicates are recognised
                prefs.restoreActive = false
                prefs.restoreRetries = 0
                prefs.restoreDone = emptySet()
                prefs.restoreResults = ""
                starting = true
                asked = null
                proceed()
            }.show()
    }

    /** Ask for the next permission, or start. Called again when the screen comes back. */
    private fun proceed() {
        val chosen = prefs.restoreSections
        val calls = arrayOf(Manifest.permission.READ_CALL_LOG, Manifest.permission.WRITE_CALL_LOG)
        val calendar = arrayOf(Manifest.permission.READ_CALENDAR, Manifest.permission.WRITE_CALENDAR)
        val notifications = Manifest.permission.POST_NOTIFICATIONS
        val needsFiles = chosen.any { it in setOf("Photos", "Documents", "WhatsApp") }
        when {
            needsFiles && !FileScanner.allowed ->
                ask(R.string.files) { open(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION) }
            "Calls" in chosen && !granted(*calls) -> ask(R.string.calls) { requestPermissions(calls, 1) }
            "Calendar" in chosen && !granted(*calendar) -> ask(R.string.calendar) { requestPermissions(calendar, 1) }
            !granted(notifications) && asked != getString(R.string.notifications) && "Messages" !in chosen ->
                ask(R.string.notifications) { requestPermissions(arrayOf(notifications), 1) }
            "Messages" in chosen && !SmsRole.held(this) -> ask(R.string.messages, ::explainSmsRole) {
                SmsRole.enable(this, true)
                @Suppress("DEPRECATION") // The result is read from the role itself, in onResume
                startActivityForResult(SmsRole.request(this), 2)
            }
            // Comes with the role, in principle
            "Messages" in chosen && !granted(Manifest.permission.READ_SMS) ->
                ask(R.string.read_messages) { requestPermissions(arrayOf(Manifest.permission.READ_SMS), 1) }
            else -> {
                starting = false
                prefs.restoreReport = ""
                prefs.restoreActive = true
                if (!RestoreJob.start(this)) prefs.restoreReport = getString(R.string.not_started)
            }
        }
    }

    /** The request of Android failed: the same choice exists in the settings. */
    private fun explainSmsRole() {
        AlertDialog.Builder(this)
            .setMessage(getString(R.string.sms_role_failed) + "\n\n" + SmsRole.describe(this))
            .setNegativeButton(android.R.string.cancel, null)
            .setNeutralButton(R.string.app_settings) { _, _ -> openAppSettings() }
            .setPositiveButton(R.string.choose_in_settings) { _, _ ->
                starting = true
                SmsRole.enable(this, true)
                startActivity(Intent(Settings.ACTION_MANAGE_DEFAULT_APPS_SETTINGS))
            }.show()
    }

    private fun ask(label: Int, explain: (() -> Unit)? = null, request: () -> Unit) {
        val name = getString(label)
        if (asked == name) {
            // Asked once and still missing: do not insist, explain
            starting = false
            if (explain != null) {
                explain()
                return
            }
            message(getString(R.string.permission_missing, name) + "\n\n" + getString(R.string.restricted_help))
            return
        }
        asked = name
        request()
    }

    private companion object {
        const val APPS = "Apps/apps.json"
    }
}
