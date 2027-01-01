package io.github.elwinmage.phonebackup

import android.Manifest
import android.content.ContentResolver
import android.content.Context
import android.content.pm.PackageManager
import android.database.Cursor
import android.net.Uri
import android.provider.CalendarContract
import android.provider.CallLog
import android.provider.ContactsContract
import android.provider.Telephony
import android.util.Log
import android.webkit.MimeTypeMap
import io.github.elwinmage.phonebackup.core.ICalendar
import io.github.elwinmage.phonebackup.core.Json
import io.github.elwinmage.phonebackup.core.LocalFile
import io.github.elwinmage.phonebackup.core.Xml
import java.io.BufferedWriter
import java.io.File
import java.io.IOException
import java.time.Instant

/** Turns contacts, messages, calls and calendars into files in open formats. */
class Exports(private val context: Context, private val stopped: () -> Boolean) {
    private val resolver: ContentResolver = context.contentResolver
    private val directory = File(context.filesDir, "export")

    private class Section(val name: String, val permission: String?, val export: (File) -> Unit)

    private val sections = listOf(
        Section("Contacts", Manifest.permission.READ_CONTACTS, ::contacts),
        Section("Messages", Manifest.permission.READ_SMS) { sms(it); mms(it) },
        Section("Calls", Manifest.permission.READ_CALL_LOG, ::calls),
        Section("Calendar", Manifest.permission.READ_CALENDAR, ::calendars),
        Section("Apps", null, ::apps),
    )

    /** Files and sections actually exported; the server keeps its copy of the others. */
    fun run(): Pair<List<LocalFile>, Set<String>> {
        val done = LinkedHashSet<String>()
        val files = ArrayList<LocalFile>()
        for (section in sections) {
            if (stopped()) break
            if (section.permission != null && !granted(section.permission)) continue
            val target = File(directory, section.name)
            try {
                target.mkdirs()
                section.export(target)
            } catch (e: Exception) {
                // One provider failing must not prevent the backup of the rest
                Log.e(TAG, "export of ${section.name} failed", e)
                continue
            }
            done.add(section.name)
            target.walkTopDown().filter { it.isFile && !it.name.endsWith(TMP) }.forEach {
                files.add(LocalFile("${section.name}/${it.relativeTo(target).path}", it, false))
            }
        }
        return files to done
    }

    private fun granted(permission: String) =
        context.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED

    private fun query(uri: Uri, columns: Array<String>?, where: String? = null, order: String? = null): Cursor =
        resolver.query(uri, columns, where, null, order) ?: throw IOException("no answer from $uri")

    private fun write(file: File, block: (BufferedWriter) -> Unit) {
        val tmp = File(file.path + TMP)
        tmp.bufferedWriter().use(block)
        if (!tmp.renameTo(file)) throw IOException("cannot write $file")
    }

    private fun Cursor.text(column: String): String? =
        getColumnIndex(column).let { if (it < 0 || isNull(it)) null else getString(it) }

    private fun Cursor.long(column: String): Long =
        getColumnIndex(column).let { if (it < 0 || isNull(it)) 0 else getLong(it) }

    // --- contacts: one vCard file, which any address book can import ---------

    private fun contacts(target: File) = write(File(target, "contacts.vcf")) { out ->
        val columns = arrayOf(ContactsContract.Contacts.LOOKUP_KEY)
        var total = 0
        var failed = 0
        query(ContactsContract.Contacts.CONTENT_URI, columns, order = ContactsContract.Contacts._ID).use { cursor ->
            while (cursor.moveToNext()) {
                if (stopped()) throw IOException("stopped")
                val key = cursor.getString(0) ?: continue
                total++
                val uri = Uri.withAppendedPath(ContactsContract.Contacts.CONTENT_VCARD_URI, Uri.encode(key))
                try {
                    val card = resolver.openAssetFileDescriptor(uri, "r")!!.use { descriptor ->
                        descriptor.createInputStream().use { it.readBytes().decodeToString() }
                    }
                    out.write(card)
                } catch (e: Exception) {
                    failed++
                    Log.w(TAG, "contact skipped", e)
                }
            }
        }
        if (failed > 0 && failed * 10 > total) throw IOException("$failed contacts of $total not readable")
    }

    // --- messages: the XML layout used by "SMS Backup & Restore" -------------

    private fun sms(target: File) = write(File(target, "sms.xml")) { out ->
        val columns = arrayOf(
            "address", "date", "date_sent", "type", "subject", "body", "service_center", "read", "status", "locked",
        )
        query(Telephony.Sms.CONTENT_URI, columns, order = "_id").use { cursor ->
            out.write("<?xml version='1.0' encoding='UTF-8' standalone='yes' ?>\n")
            out.write("<smses count=\"${cursor.count}\">\n")
            while (cursor.moveToNext()) {
                out.write("  <sms protocol=\"0\"")
                for (column in columns) {
                    out.write(" $column=\"${Xml.escape(cursor.text(column) ?: "null")}\"")
                }
                out.write(" toa=\"null\" sc_toa=\"null\" />\n")
            }
            out.write("</smses>\n")
        }
    }

    private fun mms(target: File) {
        val media = File(target, "mms").apply { mkdirs() }
        val kept = HashSet<String>()
        write(File(target, "mms.json")) { out ->
            out.write("[\n")
            var first = true
            query(Telephony.Mms.CONTENT_URI, arrayOf("_id", "date", "msg_box", "sub"), order = "_id").use { cursor ->
                while (cursor.moveToNext()) {
                    if (stopped()) throw IOException("stopped")
                    val id = cursor.long("_id")
                    val message = linkedMapOf<String, Any?>(
                        "id" to id,
                        "date" to Instant.ofEpochSecond(cursor.long("date")).toString(),
                        "sent" to (cursor.long("msg_box") != Telephony.Mms.MESSAGE_BOX_INBOX.toLong()),
                        "subject" to cursor.text("sub"),
                        "addresses" to addresses(id),
                        "parts" to parts(id, media, kept),
                    )
                    if (!first) out.write(",\n")
                    first = false
                    out.write(Json.write(message))
                }
            }
            out.write("\n]\n")
        }
        media.listFiles()?.filter { it.name !in kept }?.forEach { it.delete() }
    }

    private fun addresses(id: Long): List<Map<String, Any?>> {
        val result = ArrayList<Map<String, Any?>>()
        query(Uri.parse("content://mms/$id/addr"), arrayOf("address", "type")).use {
            while (it.moveToNext()) {
                // Values of the PDU headers
                val role = when (it.long("type")) { 137L -> "from"; 151L -> "to"; 130L -> "cc"; else -> "other" }
                result.add(mapOf("address" to it.text("address"), "role" to role))
            }
        }
        return result
    }

    private fun parts(id: Long, media: File, kept: MutableSet<String>): List<Map<String, Any?>> {
        val result = ArrayList<Map<String, Any?>>()
        query(Uri.parse("content://mms/part"), arrayOf("_id", "ct", "text"), "mid = $id", "_id").use {
            while (it.moveToNext()) {
                val type = it.text("ct") ?: continue
                if (type == "application/smil") continue
                if (type == "text/plain") {
                    result.add(mapOf("text" to it.text("text")))
                    continue
                }
                val part = it.long("_id")
                val extension = MimeTypeMap.getSingleton().getExtensionFromMimeType(type) ?: "bin"
                val name = "${id}_$part.$extension"
                val file = File(media, name)
                // An attachment never changes: extracted once
                if (!file.exists() && !extract(part, file)) {
                    result.add(mapOf("type" to type, "file" to null))
                    continue
                }
                kept.add(name)
                result.add(mapOf("type" to type, "file" to "mms/$name"))
            }
        }
        return result
    }

    private fun extract(part: Long, file: File): Boolean {
        val tmp = File(file.path + TMP)
        return try {
            resolver.openInputStream(Uri.parse("content://mms/part/$part"))!!.use { input ->
                tmp.outputStream().use { input.copyTo(it) }
            }
            tmp.renameTo(file)
        } catch (e: IOException) {
            Log.w(TAG, "attachment skipped", e)
            tmp.delete()
            false
        }
    }

    // --- call log -----------------------------------------------------------

    private fun calls(target: File) = write(File(target, "calls.json")) { out ->
        val columns = arrayOf(
            CallLog.Calls.NUMBER, CallLog.Calls.CACHED_NAME, CallLog.Calls.DATE,
            CallLog.Calls.DURATION, CallLog.Calls.TYPE,
        )
        out.write("[\n")
        query(CallLog.Calls.CONTENT_URI, columns, order = CallLog.Calls._ID).use { cursor ->
            while (cursor.moveToNext()) {
                val type = when (cursor.long(CallLog.Calls.TYPE).toInt()) {
                    CallLog.Calls.INCOMING_TYPE -> "incoming"
                    CallLog.Calls.OUTGOING_TYPE -> "outgoing"
                    CallLog.Calls.MISSED_TYPE -> "missed"
                    CallLog.Calls.REJECTED_TYPE -> "rejected"
                    CallLog.Calls.BLOCKED_TYPE -> "blocked"
                    else -> "other"
                }
                if (cursor.position > 0) out.write(",\n")
                out.write(
                    Json.write(
                        linkedMapOf(
                            "number" to cursor.text(CallLog.Calls.NUMBER),
                            "name" to cursor.text(CallLog.Calls.CACHED_NAME),
                            "date" to Instant.ofEpochMilli(cursor.long(CallLog.Calls.DATE)).toString(),
                            "duration_s" to cursor.long(CallLog.Calls.DURATION),
                            "type" to type,
                        ),
                    ),
                )
            }
        }
        out.write("\n]\n")
    }

    // --- calendars: one iCalendar file each ---------------------------------

    private fun calendars(target: File) {
        val kept = HashSet<String>()
        val columns = arrayOf(CalendarContract.Calendars._ID, CalendarContract.Calendars.CALENDAR_DISPLAY_NAME)
        query(CalendarContract.Calendars.CONTENT_URI, columns).use { cursor ->
            while (cursor.moveToNext()) {
                val id = cursor.getLong(0)
                val title = cursor.getString(1) ?: "calendar"
                val name = "${title.replace(Regex("[^\\p{L}\\p{N} ._@-]"), "_").trim('.', ' ').take(60)}-$id.ics"
                kept.add(name)
                write(File(target, name)) { events(id, title, it) }
            }
        }
        target.listFiles()?.filter { it.name !in kept }?.forEach { it.delete() }
    }

    private fun events(calendar: Long, title: String, out: BufferedWriter) {
        fun line(name: String, value: String?) {
            if (!value.isNullOrEmpty()) out.write(ICalendar.fold("$name$value"))
        }
        line("BEGIN:", "VCALENDAR")
        line("VERSION:", "2.0")
        line("PRODID:", "-//elwinmage//phone-backup//EN")
        line("X-WR-CALNAME:", ICalendar.escape(title))
        val where = "${CalendarContract.Events.CALENDAR_ID} = $calendar AND ${CalendarContract.Events.DELETED} = 0"
        query(CalendarContract.Events.CONTENT_URI, null, where, CalendarContract.Events._ID).use { event ->
            while (event.moveToNext()) {
                val allDay = event.long(CalendarContract.Events.ALL_DAY) == 1L
                val zone = event.text(CalendarContract.Events.EVENT_TIMEZONE)
                val recurring = event.text(CalendarContract.Events.RRULE) != null
                val start = event.long(CalendarContract.Events.DTSTART)
                val uid = event.text(CalendarContract.Events.UID_2445)
                    ?: event.text(CalendarContract.Events._SYNC_ID)
                    ?: "$calendar-${event.long(CalendarContract.Events._ID)}"
                line("BEGIN:", "VEVENT")
                line("UID:", ICalendar.escape(uid))
                line("DTSTAMP:", ICalendar.utc(start))
                line("DTSTART", ICalendar.date(start, allDay, zone, recurring))
                if (event.text(CalendarContract.Events.DTEND) != null) {
                    line("DTEND", ICalendar.date(event.long(CalendarContract.Events.DTEND), allDay, zone, recurring))
                } else {
                    line("DURATION:", event.text(CalendarContract.Events.DURATION))
                }
                line("RRULE:", event.text(CalendarContract.Events.RRULE))
                line("SUMMARY:", event.text(CalendarContract.Events.TITLE)?.let(ICalendar::escape))
                line("LOCATION:", event.text(CalendarContract.Events.EVENT_LOCATION)?.let(ICalendar::escape))
                line("DESCRIPTION:", event.text(CalendarContract.Events.DESCRIPTION)?.let(ICalendar::escape))
                line("END:", "VEVENT")
            }
        }
        line("END:", "VCALENDAR")
    }

    // --- list of the installed applications, to reinstall them --------------

    private fun apps(target: File) = write(File(target, "apps.json")) { out ->
        val manager = context.packageManager
        val apps = manager.getInstalledPackages(0)
            .filter { info -> info.applicationInfo?.let { manager.getLaunchIntentForPackage(it.packageName) } != null }
            .sortedBy { it.packageName }
            .map {
                linkedMapOf(
                    "package" to it.packageName,
                    "name" to it.applicationInfo!!.loadLabel(manager).toString(),
                    "version" to it.versionName,
                )
            }
        out.write(apps.joinToString(",\n", "[\n", "\n]\n") { Json.write(it) })
    }

    private companion object {
        const val TAG = "PhoneBackup"
        const val TMP = ".part"
    }
}
