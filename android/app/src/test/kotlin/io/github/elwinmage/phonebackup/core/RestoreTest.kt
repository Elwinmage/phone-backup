package io.github.elwinmage.phonebackup.core

import java.io.ByteArrayInputStream
import java.time.Instant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class RestoreTest {
    @Test
    fun targets() {
        assertEquals("DCIM/Camera/a.jpg", RestorePaths.target("Photos/DCIM/Camera/a.jpg"))
        assertEquals("DCIM/Camera/a.jpg", RestorePaths.target("Photos/DCIM-SD/Camera/a.jpg"))
        assertEquals(
            "Android/media/com.whatsapp/WhatsApp/Databases/msgstore.db.crypt15",
            RestorePaths.target("WhatsApp/Databases/msgstore.db.crypt15"),
        )
        for (path in listOf("Contacts/contacts.vcf", "Messages/mms/1.jpg", "Photos/DCIM/../../x", "Photos/Other/x")) {
            assertNull(path, RestorePaths.target(path))
        }
    }

    @Test
    fun whatsAppDatabaseFirstThenRecentFiles() {
        fun file(path: String, mtime: Long) = RemoteFile(path, "", 1, mtime)
        val plan = RestorePaths.plan(
            listOf(
                file("Photos/DCIM/old.jpg", 1), file("Contacts/contacts.vcf", 9), file("Photos/DCIM/new.jpg", 3),
                file("WhatsApp/Databases/msgstore.db.crypt15", 0), file("Documents/Download/b.pdf", 2),
            ),
        )
        assertEquals(
            listOf("msgstore.db.crypt15", "new.jpg", "b.pdf", "old.jpg"), plan.map { it.second.substringAfterLast('/') },
        )
    }

    @Test
    fun changingTheSmsApplicationDoesNotEndTheRestoration() {
        val chosen = setOf("Messages", "Photos", "Calls")
        assertEquals(RestorePlan.Step.MESSAGES, RestorePlan.next(chosen, emptySet(), true))
        // photos wait until the role is given back, which kills the application
        assertEquals(RestorePlan.Step.GIVE_SMS_BACK, RestorePlan.next(chosen, setOf("Messages"), true))
        // started again from what was stored: the rest is still to be done
        assertEquals(RestorePlan.Step.REST, RestorePlan.next(chosen, setOf("Messages"), false))
        assertEquals(RestorePlan.Step.REST, RestorePlan.next(chosen, setOf("Messages", "Calls"), false))
        assertEquals(RestorePlan.Step.FINISHED, RestorePlan.next(chosen, chosen + RestorePlan.FILES, false))
        assertEquals(RestorePlan.Step.REST, RestorePlan.next(setOf("Photos"), emptySet(), false))
    }

    @Test
    fun smsRoundTrip() {
        val body = "a < b & \"c\"\n😀 é"
        val xml = "<?xml version='1.0' encoding='UTF-8' standalone='yes' ?>\n<smses count=\"1\">\n" +
            "<sms address=\"+336\" body=\"${Xml.escape(body)}\" subject=\"null\" date=\"5\" />\n</smses>\n"
        val found = ArrayList<Map<String, String>>()
        SmsXml.read(ByteArrayInputStream(xml.toByteArray())) { found.add(it) }
        assertEquals(listOf(mapOf("address" to "+336", "body" to body, "date" to "5")), found)
    }

    @Test
    fun calendarRoundTrip() {
        val start = Instant.parse("2026-07-14T08:00:00Z").toEpochMilli()
        val title = "Déjeuner; à 2, \\ \n" + "é".repeat(60)
        val text = listOf(
            "BEGIN:VCALENDAR", "BEGIN:VEVENT",
            "DTSTART" + ICalendar.date(start, false, "Europe/Paris", true), "DURATION:P3600S",
            "RRULE:FREQ=WEEKLY;BYDAY=TU", "SUMMARY:" + ICalendar.escape(title), "END:VEVENT",
            "BEGIN:VEVENT", "DTSTART;VALUE=DATE:20260714", "DTEND;VALUE=DATE:20260715", "END:VEVENT",
            "BEGIN:VEVENT", "DTSTART:20260714T080000Z", "DTEND:20260714T090000Z", "END:VEVENT", "END:VCALENDAR",
        ).joinToString("") { ICalendar.fold(it) }
        val (repeated, day, simple) = ICalendar.parse(text)
        assertEquals(start, repeated.start)
        assertEquals("Europe/Paris", repeated.zone)
        assertEquals(title, repeated.fields["SUMMARY"])
        assertEquals("FREQ=WEEKLY;BYDAY=TU", repeated.fields["RRULE"])
        assertNull(repeated.end)
        assertEquals(true, day.allDay)
        assertEquals(86_400_000L, day.end!! - day.start)
        assertEquals(start to start + 3_600_000, simple.start to simple.end)
    }
}
