package io.github.elwinmage.phonebackup

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.media.MediaScannerConnection
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Environment
import android.text.format.Formatter
import android.util.Log
import io.github.elwinmage.phonebackup.core.Api
import io.github.elwinmage.phonebackup.core.ApiException
import io.github.elwinmage.phonebackup.core.Downloader
import io.github.elwinmage.phonebackup.core.Json
import io.github.elwinmage.phonebackup.core.RemoteFile
import io.github.elwinmage.phonebackup.core.RestorePaths
import io.github.elwinmage.phonebackup.core.RestorePlan
import io.github.elwinmage.phonebackup.core.Restored
import io.github.elwinmage.phonebackup.core.StoppedException
import java.io.File
import java.io.IOException
import java.util.concurrent.atomic.AtomicReference

/** Copies the chosen sections of an image to this phone. Only reads from the server. */
class RestoreJob : JobService() {
    class State(val label: String, val done: Long, val total: Long)

    @Volatile private var stopping = false
    private lateinit var params: JobParameters
    private lateinit var prefs: Prefs
    private var report = LinkedHashMap<String, String>()

    override fun onStartJob(params: JobParameters): Boolean {
        this.params = params
        prefs = Prefs(this)
        if (!prefs.restoring || !prefs.restoreActive || !running.compareAndSet(null, this)) return false
        // Android may use the same instance again
        stopping = false
        lastShown = 0
        report = LinkedHashMap()
        doneBytes = 0
        totalBytes = 0
        show(State(getString(R.string.restoring), 0, 0))
        Thread({
            var again = false
            try {
                if (prefs.restoreResults.isNotEmpty()) {
                    Json.readObject(prefs.restoreResults).forEach { (name, value) -> report[name] = value.toString() }
                }
                if (work()) {
                    prefs.restoreActive = false
                    val failed = report.values.any { it.contains('⚠') }
                    prefs.restoreReport =
                        text(getString(if (failed) R.string.restore_done_warnings else R.string.restore_done))
                } else {
                    prefs.restoreReport = text(getString(R.string.step_one_done, waiting()))
                }
            } catch (e: StoppedException) {
                again = true
            } catch (e: ApiException) {
                prefs.restoreActive = false
                prefs.restoreReport = text("⚠ ${e.message}")
            } catch (e: NoSpaceException) {
                prefs.restoreActive = false
                prefs.restoreReport = text("⚠ ${e.message}")
            } catch (e: IOException) {
                // Wi-Fi or server lost: what was copied stays, the next run continues
                prefs.restoreReport = text("⚠ ${getString(R.string.restore_interrupted, e.message ?: "")}")
                again = true
            } catch (e: Throwable) {
                // Errors too: closing the application would hide the cause
                Log.e(TAG, "restoration failed", e)
                prefs.restoreActive = false
                prefs.restoreReport = text("⚠ $e")
            } finally {
                prefs.restoreRetries = 0
                state = null
                running.set(null)
                jobFinished(params, again)
            }
        }, "restore").start()
        return true
    }

    override fun onStopJob(params: JobParameters): Boolean {
        stopping = true
        return params.stopReason != JobParameters.STOP_REASON_USER &&
            params.stopReason != JobParameters.STOP_REASON_CANCELLED_BY_APP
    }

    private class NoSpaceException(message: String) : IOException(message)

    private fun text(last: String) = (report.map { "${it.key} : ${it.value}" } + last).joinToString("\n")

    /** Sections not handled yet, in words. */
    private fun waiting(): String = (prefs.restoreSections - prefs.restoreDone).mapNotNull {
        when (it) {
            "Photos" -> R.string.photos
            "Documents" -> R.string.documents
            "WhatsApp" -> R.string.whatsapp_short
            "Calls" -> R.string.calls
            "Contacts" -> R.string.contacts
            "Calendar" -> R.string.calendar
            else -> null
        }
    }.joinToString(", ") { getString(it) }

    /** @return false when the SMS application must be changed before going on */
    private fun work(): Boolean {
        val api = Api(prefs.pairing ?: return true)
        val sections = prefs.restoreSections
        val all = api.manifest(prefs.restoreImage)
        val database = HashDatabase(this)
        try {
            val downloader = Downloader(api, database, { stopping }, ::received)
            // Messages first: this phone goes back to its usual application soonest
            fun next() = RestorePlan.next(sections, prefs.restoreDone, SmsRole.held(this))
            section("Messages", R.string.messages, sections, all) { files -> messages(downloader, files) }
            if (sections.size > 1 && next() == RestorePlan.Step.GIVE_SMS_BACK) return false
            section("Calls", R.string.calls, sections, all) { files ->
                files.firstOrNull { it.path == "Calls/calls.json" }?.let { summary(imports().calls(fetch(downloader, it))) }
            }
            section("Calendar", R.string.calendar, sections, all) { files ->
                val total = Count()
                for (file in files.filter { it.path.endsWith(".ics") }) {
                    total.added += imports().calendar(fetch(downloader, file)).added
                }
                summary(total)
            }
            section("Contacts", R.string.contacts, sections, all) { files ->
                files.firstOrNull { it.path == "Contacts/contacts.vcf" }?.let {
                    fetch(downloader, it).copyTo(ContactsFile.file(this), overwrite = true)
                    getString(R.string.contacts_ready)
                }
            }
            files(downloader, all.filter { it.path.substringBefore('/') in sections })
            prefs.restoreDone += RestorePlan.FILES
            return true
        } finally {
            database.close()
        }
    }

    private fun imports() = Imports(this) { stopping }

    private fun summary(count: Count) = getString(R.string.restored_count, count.added, count.present)

    private fun section(
        name: String,
        label: Int,
        chosen: Set<String>,
        all: List<RemoteFile>,
        restore: (List<RemoteFile>) -> String?,
    ) {
        if (name !in chosen) return
        if (name in prefs.restoreDone) return // its result is in the report
        show(State(getString(label), 0, 0))
        try {
            report[getString(label)] = restore(all.filter { it.path.startsWith("$name/") }) ?: getString(R.string.nothing)
        } catch (e: IOException) {
            throw e
        } catch (e: Exception) {
            // Refused by Android: the other sections can still be restored
            Log.e(TAG, "$name not restored", e)
            report[getString(label)] = "⚠ ${e.message ?: e.javaClass.simpleName}"
        }
        prefs.restoreResults = Json.write(report)
        prefs.restoreDone += name
    }

    /** Download to the private storage, to be read by [Imports]. */
    private fun fetch(downloader: Downloader, file: RemoteFile): File {
        val target = File(filesDir, "restore/work/${file.path}")
        target.parentFile!!.mkdirs()
        downloader.download(file, target)
        return target
    }

    private fun messages(downloader: Downloader, files: List<RemoteFile>): String? {
        if (!SmsRole.held(this)) throw SecurityException(getString(R.string.sms_role_missing))
        val byPath = files.associateBy { it.path }
        val sms = byPath["Messages/sms.xml"]?.let { imports().sms(fetch(downloader, it)) } ?: return null
        val mms = byPath["Messages/mms.json"]?.let { index ->
            imports().mms(fetch(downloader, index)) { name ->
                byPath["Messages/$name"]?.let { fetch(downloader, it) }
            }
        } ?: Count()
        File(filesDir, "restore/work/Messages").deleteRecursively()
        return "SMS ${summary(sms)}, MMS ${summary(mms)}"
    }

    // --- files ---------------------------------------------------------------

    private var doneBytes = 0L
    private var totalBytes = 0L
    private var label = ""

    private fun received(bytes: Int) {
        if (totalBytes == 0L) return
        doneBytes += bytes
        show(State(label, doneBytes, totalBytes))
    }

    private fun files(downloader: Downloader, chosen: List<RemoteFile>) {
        val storage = Environment.getExternalStorageDirectory()
        val work = RestorePaths.plan(chosen).map { (file, path) -> file to File(storage, path) }
        if (work.isEmpty()) return
        val needed = work.filter { !it.second.exists() }.sumOf { it.first.size }
        if (storage.usableSpace < needed + MARGIN) {
            val sizes = listOf(needed, storage.usableSpace).map { Formatter.formatShortFileSize(this, it) }
            throw NoSpaceException(getString(R.string.no_space, sizes[0], sizes[1]))
        }
        totalBytes = maxOf(1, needed)
        val counts = HashMap<String, HashMap<Restored, Int>>()
        val written = ArrayList<String>()
        try {
            for ((index, item) in work.withIndex()) {
                if (stopping) throw StoppedException()
                val (file, target) = item
                val section = file.path.substringBefore('/')
                label = getString(R.string.progress, index + 1, work.size)
                show(State(label, doneBytes, totalBytes))
                val (result, place) = downloader.restore(file, target, rename = section != "WhatsApp")
                counts.getOrPut(section) { HashMap() }.merge(result, 1, Int::plus)
                if (result == Restored.WRITTEN) written.add(place.path)
                if (written.size >= SCAN) scan(written)
            }
        } finally {
            scan(written)
            for ((section, results) in counts) {
                val name = when (section) { "Photos" -> R.string.photos; "WhatsApp" -> R.string.whatsapp_short; else -> R.string.documents }
                var line = getString(R.string.restored_count, results[Restored.WRITTEN] ?: 0, results[Restored.PRESENT] ?: 0)
                results[Restored.KEPT]?.let { line += ", " + getString(R.string.kept_count, it) }
                results[Restored.REFUSED]?.let { line += ", ⚠ " + getString(R.string.refused_count, it) }
                report[getString(name)] = line
            }
        }
    }

    /** Makes the files appear in the gallery. */
    private fun scan(paths: MutableList<String>) {
        if (paths.isNotEmpty()) MediaScannerConnection.scanFile(this, paths.toTypedArray(), null, null)
        paths.clear()
    }

    private var lastShown = 0L

    private fun show(value: State) {
        state = value
        val now = System.currentTimeMillis()
        if (stopping || now - lastShown < 1000) return
        lastShown = now
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL, getString(R.string.restoring), NotificationManager.IMPORTANCE_LOW),
        )
        val open = PendingIntent.getActivity(
            this, 1, Intent(this, RestoreActivity::class.java), PendingIntent.FLAG_IMMUTABLE,
        )
        val notification = Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_backup)
            .setContentTitle(getString(R.string.restoring))
            .setContentText(value.label)
            .setProgress(1000, if (value.total > 0) (value.done * 1000 / value.total).toInt() else 0, value.total == 0L)
            .setContentIntent(open)
            .setOnlyAlertOnce(true)
            .setOngoing(true)
            .build()
        setNotification(params, NOTIFICATION, notification, JOB_END_NOTIFICATION_POLICY_REMOVE)
    }

    companion object {
        private const val TAG = "PhoneBackup"
        private const val CHANNEL = "restore"
        private const val NOTIFICATION = 2
        private const val JOB = 4
        private const val SCAN = 200
        private const val MARGIN = 500_000_000L

        private val running = AtomicReference<RestoreJob?>()
        @Volatile var state: State? = null
            private set
        val isRunning: Boolean get() = running.get() != null

        fun start(context: Context): Boolean {
            val wifi = NetworkRequest.Builder().addTransportType(NetworkCapabilities.TRANSPORT_WIFI).build()
            val job = JobInfo.Builder(JOB, ComponentName(context, RestoreJob::class.java))
                .setRequiredNetwork(wifi).setUserInitiated(true).build()
            return context.getSystemService(JobScheduler::class.java).schedule(job) == JobScheduler.RESULT_SUCCESS
        }

        fun cancel(context: Context) = context.getSystemService(JobScheduler::class.java).cancel(JOB)
    }
}
