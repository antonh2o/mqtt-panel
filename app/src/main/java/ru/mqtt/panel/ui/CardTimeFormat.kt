package ru.mqtt.panel.ui

import java.text.DateFormat
import java.util.Calendar
import java.util.Date

/**
 * Время последней передачи на карточке. Сегодня — только время («21:40:05»),
 * вчера — с приставкой («вчера 15:38:00»), старше — с датой («06.12 15:38:00»).
 * Раньше всё моложе суток показывалось голым временем, и данные, остановившиеся
 * вчера днём, читались как сегодняшние (жалоба владельца 07.12).
 */
object CardTimeFormat {

    fun format(
        nowMs: Long,
        tMs: Long,
        time: DateFormat,
        dateTime: DateFormat,
        yesterdayPrefix: String
    ): String {
        val t = Date(tMs)
        return when {
            sameDay(nowMs, tMs) -> time.format(t)
            // «вчера»: сообщение в календарной дате (сейчас − 1 день)
            sameDay(nowMs - 24 * 3600_000L, tMs) -> yesterdayPrefix + time.format(t)
            else -> dateTime.format(t)
        }
    }

    /** Одна календарная дата (a может быть сдвинут на shiftA дней от себя) */
    private fun sameDay(a: Long, b: Long, shiftA: Int = 0): Boolean {
        val ca = Calendar.getInstance().apply {
            timeInMillis = a
            add(Calendar.DATE, shiftA)
        }
        val cb = Calendar.getInstance().apply { timeInMillis = b }
        return ca.get(Calendar.YEAR) == cb.get(Calendar.YEAR) &&
            ca.get(Calendar.DAY_OF_YEAR) == cb.get(Calendar.DAY_OF_YEAR)
    }
}
