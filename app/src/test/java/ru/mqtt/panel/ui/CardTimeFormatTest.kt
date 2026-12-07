package ru.mqtt.panel.ui

import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone

/** Время на карточке: сегодня — время, вчера — с приставкой, старше — с датой */
class CardTimeFormatTest {

    private val time = SimpleDateFormat("HH:mm:ss", Locale.US)
    private val dateTime = SimpleDateFormat("dd.MM HH:mm:ss", Locale.US)
    private val prefix = "yesterday "

    @Before
    fun tz() {
        TimeZone.setDefault(TimeZone.getTimeZone("UTC"))
        time.timeZone = TimeZone.getTimeZone("UTC")
        dateTime.timeZone = TimeZone.getTimeZone("UTC")
    }

    private fun f(nowMs: Long, tMs: Long) =
        CardTimeFormat.format(nowMs, tMs, time, dateTime, prefix)

    @Test
    fun `today shows only time`() {
        val now = parse("2026-12-07 11:37:00")
        assertEquals("10:02:03", f(now, parse("2026-12-07 10:02:03")))
    }

    @Test
    fun `yesterday gets the prefix`() {
        val now = parse("2026-12-07 11:37:00")
        assertEquals("yesterday 15:38:00", f(now, parse("2026-12-06 15:38:00")))
    }

    @Test
    fun `older shows full date`() {
        val now = parse("2026-12-07 11:37:00")
        assertEquals("01.12 15:38:00", f(now, parse("2026-12-01 15:38:00")))
    }

    @Test
    fun `year boundary — dec 31 is yesterday for jan 1`() {
        val now = parse("2027-01-01 00:30:00")
        assertEquals("yesterday 23:59:00", f(now, parse("2026-12-31 23:59:00")))
    }

    @Test
    fun `just before midnight is still today`() {
        val now = parse("2026-12-07 23:59:59")
        assertEquals("23:59:00", f(now, parse("2026-12-07 23:59:00")))
    }

    private fun parse(s: String): Long =
        SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).apply {
            timeZone = TimeZone.getTimeZone("UTC")
        }.parse(s)!!.time
}
