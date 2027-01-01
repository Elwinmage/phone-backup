package io.github.elwinmage.phonebackup.core

import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter

object Xml {
    fun escape(text: String): String {
        val out = StringBuilder()
        text.codePoints().forEach { c ->
            when {
                c == '&'.code -> out.append("&amp;")
                c == '<'.code -> out.append("&lt;")
                c == '>'.code -> out.append("&gt;")
                c == '"'.code -> out.append("&quot;")
                c == 9 || c == 10 || c == 13 -> out.append("&#$c;")
                // Not representable in XML 1.0
                c < 32 || c in 0xD800..0xDFFF || c == 0xFFFE || c == 0xFFFF -> out.append(' ')
                else -> out.appendCodePoint(c)
            }
        }
        return out.toString()
    }
}

class CalendarEvent(val fields: Map<String, String>, val start: Long, val end: Long?, val allDay: Boolean, val zone: String)

object ICalendar {
    private val local = DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss")
    private val day = DateTimeFormatter.ofPattern("yyyyMMdd")

    fun utc(ms: Long): String = local.format(Instant.ofEpochMilli(ms).atZone(ZoneOffset.UTC)) + "Z"

    /** Property parameters and value, to append to DTSTART or DTEND. */
    fun date(ms: Long, allDay: Boolean, zone: String?, recurring: Boolean): String {
        if (allDay) return ";VALUE=DATE:" + day.format(Instant.ofEpochMilli(ms).atZone(ZoneOffset.UTC))
        // A repeated event follows the clock of its zone across daylight saving changes
        val id = if (recurring && zone != null) runCatching { ZoneId.of(zone) }.getOrNull() else null
        return if (id == null) ":" + utc(ms) else ";TZID=$zone:" + local.format(Instant.ofEpochMilli(ms).atZone(id))
    }

    /** Reads the files written by this application, not any iCalendar file. */
    fun parse(text: String): List<CalendarEvent> {
        val events = ArrayList<CalendarEvent>()
        var fields: HashMap<String, String>? = null
        var start: Triple<Long, Boolean, String>? = null
        var end: Long? = null
        for (line in text.replace("\r\n ", "").split("\r\n")) {
            val name = line.substringBefore(':').substringBefore(';')
            val parameters = line.substringBefore(':').substringAfter(';', "")
            val value = line.substringAfter(':', "")
            when {
                line == "BEGIN:VEVENT" -> {
                    fields = HashMap()
                    start = null
                    end = null
                }
                line == "END:VEVENT" -> {
                    val (ms, allDay, zone) = start ?: continue
                    events.add(CalendarEvent(fields ?: continue, ms, end, allDay, zone))
                    fields = null
                }
                name == "DTSTART" -> start = instant(parameters, value)
                name == "DTEND" -> end = instant(parameters, value).first
                name == "RRULE" || name == "DURATION" -> fields?.put(name, value)
                else -> fields?.put(name, unescape(value))
            }
        }
        return events
    }

    private fun instant(parameters: String, value: String): Triple<Long, Boolean, String> = when {
        parameters == "VALUE=DATE" -> Triple(
            java.time.LocalDate.parse(value, day).atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli(), true, "UTC",
        )
        parameters.startsWith("TZID=") -> {
            val zone = parameters.removePrefix("TZID=")
            val time = java.time.LocalDateTime.parse(value, local).atZone(ZoneId.of(zone))
            Triple(time.toInstant().toEpochMilli(), false, zone)
        }
        else -> Triple(
            java.time.LocalDateTime.parse(value.removeSuffix("Z"), local).toInstant(ZoneOffset.UTC).toEpochMilli(),
            false, "UTC",
        )
    }

    private fun unescape(text: String): String {
        val out = StringBuilder()
        var i = 0
        while (i < text.length) {
            if (text[i] == '\\' && i + 1 < text.length) {
                i++
                out.append(if (text[i] == 'n') '\n' else text[i])
            } else {
                out.append(text[i])
            }
            i++
        }
        return out.toString()
    }

    fun escape(text: String): String = text.replace("\\", "\\\\").replace("\r", "").replace("\n", "\\n")
        .replace(",", "\\,").replace(";", "\\;")

    /** Lines are limited to 75 bytes; the rest continues after a space. */
    fun fold(line: String): String {
        val out = StringBuilder()
        var length = 0
        line.codePoints().forEach { c ->
            val size = when { c < 0x80 -> 1; c < 0x800 -> 2; c < 0x10000 -> 3; else -> 4 }
            if (length + size > 75) {
                out.append("\r\n ")
                length = 1
            }
            out.appendCodePoint(c)
            length += size
        }
        return out.append("\r\n").toString()
    }
}
