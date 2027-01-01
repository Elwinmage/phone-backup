package io.github.elwinmage.phonebackup

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import io.github.elwinmage.phonebackup.core.HashCache
import io.github.elwinmage.phonebackup.core.Pairing

/** Settings and state of the last backup, private to the app. */
class Prefs(context: Context) {
    private val prefs = context.getSharedPreferences("phone-backup", Context.MODE_PRIVATE)

    var pairing: Pairing?
        get() {
            val token = prefs.getString("token", null) ?: return null
            return Pairing(
                prefs.getString("host", "")!!,
                prefs.getInt("port", 0),
                prefs.getString("fingerprint", "")!!,
                token,
            )
        }
        set(value) = prefs.edit().run {
            if (value == null) {
                remove("token")
            } else {
                putString("host", value.host)
                putInt("port", value.port)
                putString("fingerprint", value.fingerprint)
                putString("token", value.token)
            }
            apply()
        }

    /** This phone reads the backups of another one: it must not back up anything. */
    var restoring: Boolean
        get() = prefs.getBoolean("restoring", false)
        set(value) = prefs.edit().putBoolean("restoring", value).apply()

    val backupEnabled: Boolean get() = !restoring && pairing != null

    /** A restoration was started and is not over, even if Android killed the application since. */
    var restoreActive: Boolean
        get() = prefs.getBoolean("restore_active", false)
        // Written at once: the process may be killed right after
        set(value) { prefs.edit().putBoolean("restore_active", value).commit() }

    /** Restorations started by the application itself without reaching an end: stops a crash loop. */
    var restoreRetries: Int
        get() = prefs.getInt("restore_retries", 0)
        set(value) { prefs.edit().putInt("restore_retries", value).commit() }

    /** Result of each section, as a JSON object. */
    var restoreResults: String by text("restore_results")
    var restoreImage: String by text("restore_image")
    var restoreReport: String by text("restore_report")

    /** Sections chosen, then those already restored: an interrupted restoration skips them. */
    var restoreSections: Set<String>
        get() = prefs.getStringSet("restore_sections", emptySet())!!.toSet()
        set(value) = prefs.edit().putStringSet("restore_sections", value).apply()
    var restoreDone: Set<String>
        get() = prefs.getStringSet("restore_done", emptySet())!!.toSet()
        set(value) { prefs.edit().putStringSet("restore_done", value).commit() }

    var name: String by text("name")
    var homeSsid: String by text("home_ssid")
    var lastError: String by text("last_error")
    var lastDetail: String by text("last_detail")

    var lastSuccess: Long
        get() = prefs.getLong("last_success", 0)
        set(value) = prefs.edit().putLong("last_success", value).apply()

    var whatsApp: Boolean
        get() = prefs.getBoolean("whatsapp", true)
        set(value) = prefs.edit().putBoolean("whatsapp", value).apply()

    private fun text(key: String) = object : kotlin.properties.ReadWriteProperty<Prefs, String> {
        override fun getValue(thisRef: Prefs, property: kotlin.reflect.KProperty<*>) =
            prefs.getString(key, "") ?: ""

        override fun setValue(thisRef: Prefs, property: kotlin.reflect.KProperty<*>, value: String) =
            prefs.edit().putString(key, value).apply()
    }
}

/** Hashes of the files already read. Losing this database only costs time. */
class HashDatabase(context: Context) : SQLiteOpenHelper(context, "hashes.db", null, 1), HashCache {
    override fun onCreate(db: SQLiteDatabase) =
        db.execSQL("CREATE TABLE hash (path TEXT PRIMARY KEY, size INTEGER, mtime INTEGER, sha TEXT) WITHOUT ROWID")

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit

    override fun get(path: String, size: Long, mtime: Long): String? =
        readableDatabase.rawQuery(
            "SELECT sha FROM hash WHERE path = ? AND size = $size AND mtime = $mtime",
            arrayOf(path),
        ).use { if (it.moveToFirst()) it.getString(0) else null }

    override fun put(path: String, size: Long, mtime: Long, sha: String) {
        val values = ContentValues().apply {
            put("path", path)
            put("size", size)
            put("mtime", mtime)
            put("sha", sha)
        }
        writableDatabase.insertWithOnConflict("hash", null, values, SQLiteDatabase.CONFLICT_REPLACE)
    }
}
