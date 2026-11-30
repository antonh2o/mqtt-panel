package ru.mqtt.panel.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Предупреждение «данные не приходят»: когда тишина считается слишком долгой */
class NoDataWatchTest {

    companion object {
        private const val MIN = 60_000L
        private const val NOW = 1_700_000_000_000L
    }

    private fun stale(
        lastData: Long, connectedAt: Long, connected: Boolean = true,
        hasSubscriptions: Boolean = true, thresholdMin: Int = 5
    ) = NoDataWatch.isStale(NOW, lastData, connectedAt, connected, hasSubscriptions, thresholdMin)

    @Test
    fun `warning is off when threshold is zero or negative`() {
        assertFalse(stale(lastData = 0, connectedAt = NOW - 60 * MIN, thresholdMin = 0))
        assertFalse(stale(lastData = 0, connectedAt = NOW - 60 * MIN, thresholdMin = -1))
    }

    @Test
    fun `no warning while connection is down or has no subscriptions`() {
        assertFalse(stale(lastData = NOW - 60 * MIN, connectedAt = NOW - 60 * MIN, connected = false))
        assertFalse(stale(lastData = NOW - 60 * MIN, connectedAt = NOW - 60 * MIN, hasSubscriptions = false))
    }

    @Test
    fun `no data since connect - fires exactly at threshold`() {
        assertFalse(stale(lastData = 0, connectedAt = NOW - 5 * MIN + 1))
        assertTrue(stale(lastData = 0, connectedAt = NOW - 5 * MIN))
        assertTrue(stale(lastData = 0, connectedAt = NOW - 40 * MIN))
    }

    @Test
    fun `recent data keeps the connection quiet`() {
        assertFalse(stale(lastData = NOW - 4 * MIN, connectedAt = NOW - 60 * MIN))
        assertTrue(stale(lastData = NOW - 5 * MIN, connectedAt = NOW - 60 * MIN))
    }

    @Test
    fun `reconnect restarts the countdown instead of firing on an old mark`() {
        // данные были 10 часов назад, соединение поднялось 2 минуты назад
        assertFalse(stale(lastData = NOW - 600 * MIN, connectedAt = NOW - 2 * MIN))
        assertTrue(stale(lastData = NOW - 600 * MIN, connectedAt = NOW - 5 * MIN))
    }

    @Test
    fun `never connected - never stale`() {
        assertFalse(stale(lastData = 0, connectedAt = 0))
    }

    @Test
    fun `silent minutes are whole and non-negative`() {
        assertEquals(0L, NoDataWatch.silentMinutes(NOW, 0, 0))
        assertEquals(4L, NoDataWatch.silentMinutes(NOW, NOW - 4 * MIN - 59_000L, 0))
        assertEquals(67L, NoDataWatch.silentMinutes(NOW, 0, NOW - 67 * MIN - 30_000L))
        assertEquals(0L, NoDataWatch.silentMinutes(NOW, NOW + MIN, 0))
    }

    // --- Народный Мониторинг: по датчикам, которые уже обновлялись и замолчали ---

    @Test
    fun `default threshold - 5 min for mqtt, 10 min for narodmon`() {
        assertEquals(5, NoDataWatch.defaultMinutes(narodmon = false))
        assertEquals(10, NoDataWatch.defaultMinutes(narodmon = true))
    }

    @Test
    fun `fresh reading - present and within threshold`() {
        assertTrue(NoDataWatch.isFreshReading(NOW - 9 * MIN, NOW, 10))
        assertFalse(NoDataWatch.isFreshReading(NOW - 10 * MIN, NOW, 10))
        assertFalse(NoDataWatch.isFreshReading(0L, NOW, 10))
        assertFalse(NoDataWatch.isFreshReading(NOW - MIN, NOW, 0))
    }

    @Test
    fun `sensor that updated and then went silent is muted`() {
        val lastFresh = mapOf(1 to NOW - 12 * MIN, 2 to NOW - 2 * MIN)
        // датчик 1 вовсе не пришёл в ответе, датчик 2 обновился 2 минуты назад
        val muted = NoDataWatch.mutedSensors(
            listOf(1, 2), readAt = mapOf(2 to NOW - 2 * MIN), lastFreshAt = lastFresh,
            nowMs = NOW, thresholdMinutes = 10
        )
        assertEquals(mapOf(1 to NOW - 12 * MIN), muted)
    }

    @Test
    fun `reading that stopped updating counts as silent too`() {
        val lastFresh = mapOf(3 to NOW - 11 * MIN)
        val muted = NoDataWatch.mutedSensors(
            listOf(3), readAt = mapOf(3 to NOW - 11 * MIN), lastFreshAt = lastFresh,
            nowMs = NOW, thresholdMinutes = 10
        )
        assertEquals(mapOf(3 to NOW - 11 * MIN), muted)
    }

    @Test
    fun `sensor dead from the very start is never reported`() {
        val muted = NoDataWatch.mutedSensors(
            listOf(7), readAt = emptyMap(), lastFreshAt = emptyMap(),
            nowMs = NOW, thresholdMinutes = 10
        )
        assertTrue(muted.isEmpty())
    }

    @Test
    fun `sensor silent but still inside threshold is not reported yet`() {
        val muted = NoDataWatch.mutedSensors(
            listOf(4), readAt = emptyMap(), lastFreshAt = mapOf(4 to NOW - 9 * MIN),
            nowMs = NOW, thresholdMinutes = 10
        )
        assertTrue(muted.isEmpty())
    }

    @Test
    fun `zero threshold disables per-sensor warning`() {
        val muted = NoDataWatch.mutedSensors(
            listOf(1), readAt = emptyMap(), lastFreshAt = mapOf(1 to NOW - 60 * MIN),
            nowMs = NOW, thresholdMinutes = 0
        )
        assertTrue(muted.isEmpty())
    }
}
