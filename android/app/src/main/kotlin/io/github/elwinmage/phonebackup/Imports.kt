package io.github.elwinmage.phonebackup

import android.content.ContentResolver
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.provider.CalendarContract
import android.provider.CallLog
import android.provider.Telephony
import io.github.elwinmage.phonebackup.core.ICalendar
import io.github.elwinmage.phonebackup.core.Json
import io.github.elwinmage.phonebackup.core.SmsXml
import io.github.elwinmage.phonebackup.core.StoppedException
import java.io.File
import java.time.Instant

/** Added to the phone, and already there. */
class Count(var added: Int = 0, var present: Int = 0)

/**
 * Puts messages, calls and calendars back in the databases of Android. What is
 * already there is recognised: a restoration can be run again without duplicates.
 */
class Imports(private val context: Context, private val stopped: () -> Boolean) {
    private val resolver: ContentResolver = context.contentResolver

    private fun checkStopped() {
        if (stopped()) throw StoppedException()
    }

    private fun insert(uri: Uri, rows: MutableList<ContentValues>, count: Count) {
        if (rows.isEmpty()) return
        checkStopped()
        count.added += resolver.bulkInsert(uri, rows.toTypedArray())
        rows.clear()
    }

    // --- SMS ----------------------------------------------------------------

    fun sms(file: File): Count {
        val known = HashSet<String>()
        fun key(address: String?, date: String?, type: String?, body: String?) =
            "$date|$type|${address?.filter { !it.isWhitespace() }}|${body.orEmpty().hashCode()}"
        val columns = arrayOf("address", "date", "type", "body")
        (resolver.query(Telephony.Sms.CONTENT_URI, columns, null, null, null) ?: throw IllegalStateException("SMS not readable"))
            .use {
                while (it.moveToNext()) known.add(key(it.getString(0), it.getString(1), it.getString(2), it.getString(3)))
            }
        val count = Count()
        var new = 0
        val rows = ArrayList<ContentValues>()
        file.inputStream().use { input ->
            SmsXml.read(input) { sms ->
                // Messages that were waiting to be sent must not leave now: marked as failed
                val type = when (sms["type"]) { "4", "6" -> "5"; else -> sms["type"] ?: "1" }
                if (!known.add(key(sms["address"], sms["date"], type, sms["body"]))) {
                    count.present++
                    return@read
                }
                new++
                rows.add(
                    ContentValues().apply {
                        for (name in listOf("address", "date", "date_sent", "subject", "service_center", "status", "locked")) {
                            sms[name]?.let { put(name, it) }
                        }
                        put("type", type)
                        put("body", sms["body"].orEmpty())
                        put("read", sms["read"] ?: "1")
                        put("seen", 1)
                    },
                )
                if (rows.size >= BATCH) insert(Telephony.Sms.CONTENT_URI, rows, count)
            }
        }
        insert(Telephony.Sms.CONTENT_URI, rows, count)
        // Android ignores the messages of an application without the role, without any error
        if (count.added == 0 && new > 0) throw IllegalStateException("SMS refused: ${SmsRole.describe(context)}")
        return count
    }

    // --- MMS ----------------------------------------------------------------

    /** @param attachment gives the content of "mms/<file>", or null when it was not saved */
    fun mms(file: File, attachment: (String) -> File?): Count {
        val messages = (Json.read(file.readText()) as List<*>).map { it as Map<*, *> }
        val known = HashSet<String>()
        resolver.query(Telephony.Mms.CONTENT_URI, arrayOf("date", "msg_box"), null, null, null)?.use {
            while (it.moveToNext()) known.add("${it.getLong(0)}|${it.getInt(1) != Telephony.Mms.MESSAGE_BOX_INBOX}")
        }
        val own = ownNumber(messages)
        val count = Count()
        // Compared with what was there before: two messages may share the same second
        for (message in messages) {
            checkStopped()
            val date = Instant.parse(message["date"] as String).epochSecond
            val sent = message["sent"] == true
            if ("$date|$sent" in known) {
                count.present++
                continue
            }
            if (insertMms(message, date, sent, own, attachment)) count.added++
        }
        return count
    }

    private fun addresses(message: Map<*, *>, vararg roles: String): List<String> =
        (message["addresses"] as? List<*>).orEmpty().map { it as Map<*, *> }
            .filter { it["role"] in roles }.mapNotNull { it["address"] as? String }
            .filter { it != OWN_ADDRESS }

    /** The recipient found in most of the messages received: needed to rebuild the group conversations. */
    private fun ownNumber(messages: List<Map<*, *>>): String? =
        messages.filter { it["sent"] != true }.flatMap { addresses(it, "to").distinct() }
            .groupingBy { it }.eachCount().maxByOrNull { it.value }?.key

    private fun insertMms(
        message: Map<*, *>,
        date: Long,
        sent: Boolean,
        own: String?,
        attachment: (String) -> File?,
    ): Boolean {
        val people = (addresses(message, "from", "to", "cc").toSet() - setOfNotNull(own))
            .ifEmpty { addresses(message, "from", "to").toSet() }
        if (people.isEmpty()) return false
        val values = ContentValues().apply {
            put("thread_id", Telephony.Threads.getOrCreateThreadId(context, people))
            put("date", date)
            put("msg_box", if (sent) Telephony.Mms.MESSAGE_BOX_SENT else Telephony.Mms.MESSAGE_BOX_INBOX)
            // PDU types: send request, or retrieve confirmation
            put("m_type", if (sent) 128 else 132)
            put("v", 18)
            put("ct_t", "application/vnd.wap.multipart.related")
            put("read", 1)
            put("seen", 1)
            (message["subject"] as? String)?.let {
                put("sub", it)
                put("sub_cs", UTF8)
            }
        }
        val uri = resolver.insert(Telephony.Mms.CONTENT_URI, values) ?: throw IllegalStateException("MMS refused")
        val id = ContentUris.parseId(uri)
        check(id > 0) { "MMS refused: ${SmsRole.describe(context)}" }
        try {
            for ((index, item) in (message["parts"] as? List<*>).orEmpty().withIndex()) {
                insertPart(id, index, item as Map<*, *>, attachment)
            }
            for (item in (message["addresses"] as? List<*>).orEmpty()) {
                val address = item as Map<*, *>
                val role = when (address["role"]) { "from" -> 137; "to" -> 151; "cc" -> 130; else -> continue }
                val number = address["address"] as? String ?: continue
                val row = ContentValues().apply {
                    put("address", number)
                    put("type", role)
                    put("charset", UTF8)
                }
                resolver.insert(Uri.parse("content://mms/$id/addr"), row)
            }
        } catch (e: Exception) {
            // Else the next run would take this half message for a complete one
            resolver.delete(uri, null, null)
            throw e
        }
        return true
    }

    private fun insertPart(id: Long, index: Int, part: Map<*, *>, attachment: (String) -> File?) {
        val name = part["file"] as? String
        val content = if (name == null) null else attachment(name)
        if (name != null && content == null) return
        val values = ContentValues().apply {
            put("mid", id)
            put("seq", index)
            if (content == null) {
                put("ct", "text/plain")
                put("chset", UTF8)
                put("text", part["text"] as? String ?: "")
                put("cl", "text_$index.txt")
            } else {
                put("ct", part["type"] as String)
                put("name", content.name)
                put("cl", content.name)
            }
            put("cid", "<part$index>")
        }
        val uri = resolver.insert(Uri.parse("content://mms/$id/part"), values) ?: throw IllegalStateException("MMS part refused")
        if (content != null) {
            (resolver.openOutputStream(uri) ?: throw IllegalStateException("MMS part refused")).use { out ->
                content.inputStream().use { it.copyTo(out) }
            }
        }
    }

    // --- call log -----------------------------------------------------------

    fun calls(file: File): Count {
        val known = HashSet<String>()
        val columns = arrayOf(CallLog.Calls.NUMBER, CallLog.Calls.DATE)
        resolver.query(CallLog.Calls.CONTENT_URI, columns, null, null, null)?.use {
            while (it.moveToNext()) known.add("${it.getString(0).orEmpty()}|${it.getLong(1)}")
        }
        val count = Count()
        val rows = ArrayList<ContentValues>()
        for (item in Json.read(file.readText()) as List<*>) {
            val call = item as Map<*, *>
            val type = when (call["type"]) {
                "incoming" -> CallLog.Calls.INCOMING_TYPE
                "outgoing" -> CallLog.Calls.OUTGOING_TYPE
                "missed" -> CallLog.Calls.MISSED_TYPE
                "rejected" -> CallLog.Calls.REJECTED_TYPE
                "blocked" -> CallLog.Calls.BLOCKED_TYPE
                else -> continue
            }
            val number = call["number"] as? String ?: ""
            val date = Instant.parse(call["date"] as String).toEpochMilli()
            if (!known.add("$number|$date")) {
                count.present++
                continue
            }
            rows.add(
                ContentValues().apply {
                    put(CallLog.Calls.NUMBER, number)
                    put(CallLog.Calls.DATE, date)
                    put(CallLog.Calls.DURATION, (call["duration_s"] as Number).toLong())
                    put(CallLog.Calls.TYPE, type)
                    put(CallLog.Calls.CACHED_NAME, call["name"] as? String)
                    put(CallLog.Calls.NEW, 0)
                    put(CallLog.Calls.IS_READ, 1)
                },
            )
            if (rows.size >= BATCH) insert(CallLog.Calls.CONTENT_URI, rows, count)
        }
        insert(CallLog.Calls.CONTENT_URI, rows, count)
        return count
    }

    // --- calendars ----------------------------------------------------------

    /** Each file becomes a calendar of the phone, apart from those of the online accounts. */
    fun calendar(file: File): Count {
        val text = file.readText()
        val title = Regex("X-WR-CALNAME:(.*)").find(text.replace("\r\n ", ""))?.groupValues?.get(1)?.trim()
        val name = "${title ?: file.nameWithoutExtension} (${context.getString(R.string.restored)})"
        val events = ICalendar.parse(text)
        if (events.isEmpty()) return Count()
        // Only calendars created here bear this account: replaced by a second run
        val calendars = CalendarContract.Calendars.CONTENT_URI.buildUpon()
            .appendQueryParameter(CalendarContract.CALLER_IS_SYNCADAPTER, "true")
            .appendQueryParameter(CalendarContract.Calendars.ACCOUNT_NAME, ACCOUNT)
            .appendQueryParameter(CalendarContract.Calendars.ACCOUNT_TYPE, CalendarContract.ACCOUNT_TYPE_LOCAL)
            .build()
        resolver.delete(
            calendars,
            "${CalendarContract.Calendars.ACCOUNT_NAME} = ? AND ${CalendarContract.Calendars.ACCOUNT_TYPE} = ? " +
                "AND ${CalendarContract.Calendars.NAME} = ?",
            arrayOf(ACCOUNT, CalendarContract.ACCOUNT_TYPE_LOCAL, file.name),
        )
        val created = resolver.insert(
            calendars,
            ContentValues().apply {
                put(CalendarContract.Calendars.ACCOUNT_NAME, ACCOUNT)
                put(CalendarContract.Calendars.ACCOUNT_TYPE, CalendarContract.ACCOUNT_TYPE_LOCAL)
                put(CalendarContract.Calendars.NAME, file.name)
                put(CalendarContract.Calendars.CALENDAR_DISPLAY_NAME, name)
                put(CalendarContract.Calendars.CALENDAR_COLOR, 0xFF1565C0.toInt())
                put(CalendarContract.Calendars.CALENDAR_ACCESS_LEVEL, CalendarContract.Calendars.CAL_ACCESS_OWNER)
                put(CalendarContract.Calendars.OWNER_ACCOUNT, ACCOUNT)
                put(CalendarContract.Calendars.VISIBLE, 1)
                put(CalendarContract.Calendars.SYNC_EVENTS, 1)
            },
        ) ?: throw IllegalStateException("calendar refused")
        val id = ContentUris.parseId(created)
        val count = Count()
        val rows = events.mapTo(ArrayList()) { event ->
            ContentValues().apply {
                put(CalendarContract.Events.CALENDAR_ID, id)
                put(CalendarContract.Events.DTSTART, event.start)
                put(CalendarContract.Events.EVENT_TIMEZONE, event.zone)
                put(CalendarContract.Events.ALL_DAY, if (event.allDay) 1 else 0)
                put(CalendarContract.Events.TITLE, event.fields["SUMMARY"])
                put(CalendarContract.Events.EVENT_LOCATION, event.fields["LOCATION"])
                put(CalendarContract.Events.DESCRIPTION, event.fields["DESCRIPTION"])
                val rule = event.fields["RRULE"]
                // Android wants a duration for repeated events, an end for the others
                if (rule != null) {
                    put(CalendarContract.Events.RRULE, rule)
                    val seconds = event.end?.let { (it - event.start) / 1000 }
                    put(CalendarContract.Events.DURATION, event.fields["DURATION"] ?: "P${seconds ?: 3600}S")
                } else {
                    put(CalendarContract.Events.DTEND, event.end ?: (event.start + if (event.allDay) DAY else HOUR))
                }
            }
        }
        for (part in rows.chunked(BATCH)) insert(CalendarContract.Events.CONTENT_URI, part.toMutableList(), count)
        return count
    }

    private companion object {
        const val BATCH = 200
        const val UTF8 = 106
        const val HOUR = 3_600_000L
        const val DAY = 86_400_000L
        const val ACCOUNT = "phone-backup"

        // Stands for the phone itself in the messages it sent
        const val OWN_ADDRESS = "insert-address-token"
    }
}
