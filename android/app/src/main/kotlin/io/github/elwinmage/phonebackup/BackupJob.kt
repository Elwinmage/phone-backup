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
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.BatteryManager
import android.os.Build
import android.util.Log
import io.github.elwinmage.phonebackup.core.Api
import io.github.elwinmage.phonebackup.core.ApiException
import io.github.elwinmage.phonebackup.core.Engine
import io.github.elwinmage.phonebackup.core.LocalFile
import io.github.elwinmage.phonebackup.core.Progress
import io.github.elwinmage.phonebackup.core.StoppedException
import java.io.IOException
import java.util.concurrent.atomic.AtomicReference

/** Runs a backup, started by hand, by joining the Wi-Fi or periodically. */
class BackupJob : JobService() {
    @Volatile private var stopping = false

    override fun onStartJob(params: JobParameters): Boolean {
        val manual = params.jobId == MANUAL
        val prefs = Prefs(this)
        if (!prefs.backupEnabled || !running.compareAndSet(null, this)) return false
        // Android may use the same instance again
        stopping = false
        lastUpdate = 0
        if (manual) {
            setNotification(params, NOTIFICATION, notification(null), JOB_END_NOTIFICATION_POLICY_REMOVE)
        }
        Thread({
            var again = false
            try {
                again = work(params, prefs, manual)
            } catch (e: Throwable) {
                Log.e(TAG, "backup failed", e)
                prefs.lastError = e.message ?: e.javaClass.simpleName
            } finally {
                progress = null
                running.set(null)
                jobFinished(params, again)
            }
        }, "backup").start()
        return true
    }

    /** Called when the Wi-Fi is lost or the time allowed by Android is over. */
    override fun onStopJob(params: JobParameters): Boolean {
        stopping = true
        // What was sent is kept by the server: the next run resumes there
        return params.stopReason != JobParameters.STOP_REASON_USER &&
            params.stopReason != JobParameters.STOP_REASON_CANCELLED_BY_APP
    }

    /** @return true to be started again later */
    private fun work(params: JobParameters, prefs: Prefs, manual: Boolean): Boolean {
        val now = System.currentTimeMillis()
        if (!manual) {
            if (now - prefs.lastSuccess in 0 until MINIMUM_GAP) return false
            if (!HomeWifi.maybeHome(this, prefs.homeSsid)) return false
        }
        val api = Api(prefs.pairing ?: return false)
        try {
            prefs.homeSsid = api.hello()["home_ssid"] as? String ?: ""
        } catch (e: ApiException) {
            prefs.lastError = e.message ?: ""
            return false
        } catch (e: IOException) {
            // Another Wi-Fi, or the server is off: only worth telling when asked
            if (manual) prefs.lastError = getString(R.string.unreachable, e.message ?: "")
            return false
        }

        val database = HashDatabase(this)
        val engine = Engine(api, database, { stopping }, { update(params, it, manual) })
        try {
            val (exported, sections) = Exports(this) { stopping }.run()
            val (files, folders) = if (FileScanner.allowed) {
                FileScanner.scan(this, prefs.whatsApp)
            } else {
                emptyList<LocalFile>() to emptySet()
            }
            // Contacts and messages first: small and precious
            val outcome = engine.run(exported + files, sections + folders)
            prefs.lastSuccess = System.currentTimeMillis()
            prefs.lastError = ""
            prefs.lastDetail = resources.getQuantityString(
                R.plurals.last_detail, outcome.files, outcome.files, outcome.newFiles,
            )
            report(api, 0, outcome.skipped, null)
            return false
        } catch (e: StoppedException) {
            reportQuietly(api, engine.pending, null)
            return true
        } catch (e: IOException) {
            prefs.lastError = e.message ?: e.javaClass.simpleName
            reportQuietly(api, engine.pending, prefs.lastError)
            return true
        } finally {
            database.close()
        }
    }

    private fun report(api: Api, pending: Int, skipped: Int, error: String?) {
        val battery = getSystemService(BatteryManager::class.java)
            .getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
        api.report(
            mapOf(
                "pending_files" to pending,
                "skipped" to skipped,
                "battery" to battery,
                "app_version" to packageManager.getPackageInfo(packageName, 0).versionName,
                "android" to Build.VERSION.RELEASE,
                "error" to error,
            ),
        )
    }

    private fun reportQuietly(api: Api, pending: Int, error: String?) {
        try {
            report(api, pending, 0, error)
        } catch (e: IOException) {
            Log.i(TAG, "status not sent", e)
        }
    }

    private var lastUpdate = 0L

    private fun update(params: JobParameters, value: Progress, manual: Boolean) {
        progress = value
        val now = System.currentTimeMillis()
        if (!manual || stopping || now - lastUpdate < 1000) return
        lastUpdate = now
        setNotification(params, NOTIFICATION, notification(value), JOB_END_NOTIFICATION_POLICY_REMOVE)
    }

    private fun notification(value: Progress?): Notification {
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL, getString(R.string.channel), NotificationManager.IMPORTANCE_LOW),
        )
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE,
        )
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_backup)
            .setContentTitle(getString(R.string.running))
            .setContentText(value?.let { getString(R.string.progress, it.done, it.total) })
            .setProgress(value?.total ?: 0, value?.done ?: 0, value == null)
            .setContentIntent(open)
            .setOnlyAlertOnce(true)
            .setOngoing(true)
            .build()
    }

    companion object {
        private const val TAG = "PhoneBackup"
        private const val CHANNEL = "backup"
        private const val NOTIFICATION = 1
        private const val PERIODIC = 1
        private const val WIFI = 2
        private const val MANUAL = 3
        private const val PERIOD = 3 * 3_600_000L

        // Leaving and joining the Wi-Fi again does not create an image each time
        private const val MINIMUM_GAP = 3_600_000L

        private val running = AtomicReference<BackupJob?>()
        @Volatile var progress: Progress? = null
            private set
        val isRunning: Boolean get() = running.get() != null

        private fun wifi(): NetworkRequest = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI).build()

        private fun builder(context: Context, id: Int) =
            JobInfo.Builder(id, ComponentName(context, BackupJob::class.java)).setRequiredNetwork(wifi())

        /** Safety net, should Android miss the connection to the Wi-Fi. */
        fun schedulePeriodic(context: Context) {
            val scheduler = context.getSystemService(JobScheduler::class.java)
            if (scheduler.getPendingJob(PERIODIC) != null) return
            scheduler.schedule(
                builder(context, PERIODIC).setPeriodic(PERIOD).setPersisted(true)
                    .setRequiresBatteryNotLow(true).build(),
            )
        }

        fun onWifi(context: Context) {
            if (isRunning) return
            context.getSystemService(JobScheduler::class.java).schedule(
                builder(context, WIFI).setMinimumLatency(5_000).setRequiresBatteryNotLow(true).build(),
            )
        }

        /** From the screen of the app only: this kind of job has no time limit. */
        fun startNow(context: Context): Boolean {
            val job = builder(context, MANUAL).setUserInitiated(true).build()
            return context.getSystemService(JobScheduler::class.java).schedule(job) == JobScheduler.RESULT_SUCCESS
        }

        fun cancelAll(context: Context) = context.getSystemService(JobScheduler::class.java).cancelAll()
    }
}
