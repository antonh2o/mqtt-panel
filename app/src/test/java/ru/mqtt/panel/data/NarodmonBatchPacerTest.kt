package ru.mqtt.panel.data

import org.junit.Assert.assertEquals
import org.junit.Test

/** Паузы пакета истории Народмона: первые 3 запроса сразу, дальше — по окну лимита */
class NarodmonBatchPacerTest {

    private val t0 = 1_700_000_000_000L

    @Test
    fun `first three requests go immediately`() {
        val sent = mutableListOf<Long>()
        repeat(NarodmonBatchPacer.LIMIT) {
            assertEquals(0L, NarodmonBatchPacer.delayFor(sent, t0 + it * 200L))
            sent += t0 + it * 200L
        }
    }

    @Test
    fun `fourth request waits until the oldest leaves the window`() {
        val sent = listOf(t0, t0 + 200L, t0 + 400L)
        // окно занято: ждём, пока первому запросу не исполнится минута
        // (на 500 мс окно уже идёт, поэтому остаётся 59 500)
        assertEquals(59_500L, NarodmonBatchPacer.delayFor(sent, t0 + 500L))
        assertEquals(30_000L, NarodmonBatchPacer.delayFor(sent, t0 + 30_000L))
    }

    @Test
    fun `after the window frees a slot requests flow again`() {
        val sent = listOf(t0, t0 + 200L, t0 + 400L)
        assertEquals(0L, NarodmonBatchPacer.delayFor(sent, t0 + 60_000L))
    }

    @Test
    fun `old requests are ignored`() {
        val sent = listOf(t0 - 61_000L, t0 - 62_000L, t0 - 63_000L)
        assertEquals(0L, NarodmonBatchPacer.delayFor(sent, t0))
    }

    @Test
    fun `trim drops only expired timestamps`() {
        val sent = mutableListOf(t0 - 61_000L, t0 - 30_000L, t0)
        NarodmonBatchPacer.trim(sent, t0)
        assertEquals(listOf(t0 - 30_000L, t0), sent)
    }
}
