package io.github.elwinmage.phonebackup.core

import java.io.ByteArrayInputStream
import java.time.Instant
import javax.xml.parsers.DocumentBuilderFactory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class FormatsTest {
    @Test
    fun xmlKeepsTheText() {
        val body = "a < b & \"c\"\nÉté 😀"
        val xml = "<sms body=\"${Xml.escape(body + "\u0001")}\"/>"
        val parsed = DocumentBuilderFactory.newInstance().newDocumentBuilder()
            .parse(ByteArrayInputStream(xml.toByteArray()))
        assertEquals("$body ", parsed.documentElement.getAttribute("body"))
    }

    @Test
    fun calendarDates() {
        val ms = Instant.parse("2026-07-14T08:00:00Z").toEpochMilli()
        assertEquals(":20260714T080000Z", ICalendar.date(ms, false, "Europe/Paris", false))
        assertEquals(";TZID=Europe/Paris:20260714T100000", ICalendar.date(ms, false, "Europe/Paris", true))
        assertEquals(":20260714T080000Z", ICalendar.date(ms, false, "Not/AZone", true))
        assertEquals(";VALUE=DATE:20260714", ICalendar.date(ms, true, null, false))
        assertEquals("a\\, b\\; c\\\\\\nd", ICalendar.escape("a, b; c\\\r\nd"))
    }

    @Test
    fun calendarLinesAreFolded() {
        val text = "SUMMARY:" + "é😀".repeat(50)
        val folded = ICalendar.fold(text)
        assertTrue(folded.trimEnd().split("\r\n").all { it.toByteArray().size <= 75 })
        assertEquals(text, folded.replace("\r\n ", "").trimEnd())
    }
}
