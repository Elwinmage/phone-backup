package io.github.elwinmage.phonebackup

import android.app.Activity
import android.app.AppOpsManager
import android.app.Service
import android.app.role.RoleManager
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.provider.Telephony
import android.util.Log

/** Becomes the default SMS application for the time of a restoration. */
object SmsRole {
    private val components = listOf(
        SmsReceiver::class.java, MmsReceiver::class.java, QuickReplyService::class.java, ComposeActivity::class.java,
    )

    /**
     * Asks the role itself: getDefaultSmsPackage() hides the application from
     * itself as long as a single SMS operation is not allowed, even unused.
     */
    fun held(context: Context) =
        context.getSystemService(RoleManager::class.java).isRoleHeld(RoleManager.ROLE_SMS)

    /** State of everything that can go wrong, to be read on a screenshot. */
    fun describe(context: Context): String {
        val roles = context.getSystemService(RoleManager::class.java)
        val operations = context.getSystemService(AppOpsManager::class.java)
        val modes = listOf("read_sms", "write_sms", "receive_sms", "send_sms", "access_restricted_settings").map {
            val mode = runCatching {
                operations.unsafeCheckOpNoThrow("android:$it", context.applicationInfo.uid, context.packageName)
            }.getOrDefault(-1)
            "$it=$mode"
        }
        val enabled = components.count {
            context.packageManager.getComponentEnabledSetting(ComponentName(context, it)) ==
                PackageManager.COMPONENT_ENABLED_STATE_ENABLED
        }
        return "role=${held(context)} available=${roles.isRoleAvailable(RoleManager.ROLE_SMS)} " +
            "default=${Telephony.Sms.getDefaultSmsPackage(context)} components=$enabled/${components.size} " +
            modes.joinToString(" ") + " android=${Build.VERSION.RELEASE}"
    }

    /** Without them, Android does not offer the application. Otherwise, they stay off. */
    fun enable(context: Context, enabled: Boolean) {
        val state = if (enabled) {
            PackageManager.COMPONENT_ENABLED_STATE_ENABLED
        } else {
            PackageManager.COMPONENT_ENABLED_STATE_DEFAULT
        }
        for (component in components) {
            context.packageManager.setComponentEnabledSetting(
                ComponentName(context, component), state, PackageManager.DONT_KILL_APP,
            )
        }
    }

    fun request(context: Context): Intent =
        context.getSystemService(RoleManager::class.java).createRequestRoleIntent(RoleManager.ROLE_SMS)
}

/** Messages received meanwhile are only delivered here: store them like the usual application. */
class SmsReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Telephony.Sms.Intents.SMS_DELIVER_ACTION) return
        val parts = Telephony.Sms.Intents.getMessagesFromIntent(intent)?.filterNotNull() ?: return
        val first = parts.firstOrNull() ?: return
        val values = ContentValues().apply {
            put("address", first.displayOriginatingAddress)
            put("body", parts.joinToString("") { it.displayMessageBody ?: "" })
            put("date", System.currentTimeMillis())
            put("date_sent", first.timestampMillis)
            put("read", 0)
            put("seen", 0)
            put("type", Telephony.Sms.MESSAGE_TYPE_INBOX)
            val subscription = intent.getIntExtra("subscription", -1)
            if (subscription >= 0) put("sub_id", subscription)
        }
        context.contentResolver.insert(Telephony.Sms.CONTENT_URI, values)
    }
}

/** Fetching a MMS is the job of a real messaging application; the screen warns about it. */
class MmsReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        Log.w("PhoneBackup", "MMS notification ignored during the restoration")
    }
}

class QuickReplyService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        stopSelf(startId)
        return START_NOT_STICKY
    }
}

/** This application does not write messages: show the restoration in progress. */
class ComposeActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        startActivity(Intent(this, MainActivity::class.java))
        finish()
    }
}
