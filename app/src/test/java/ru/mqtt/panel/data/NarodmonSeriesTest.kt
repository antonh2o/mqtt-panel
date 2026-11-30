package ru.mqtt.panel.data

import org.junit.Assert.assertEquals
import org.junit.Test

/** Мультиграфик Народного Мониторинга: линии — датчики, id серии лежит в topic */
class NarodmonSeriesTest {

    @Test
    fun `single chart - sensor id from subscribe topic`() {
        val panel = Panel(type = WidgetType.CHART, source = "narodmon", topicSubscribe = "48194")
        assertEquals(listOf(48194), panel.narodmonSensorIds())
    }

    @Test
    fun `multi chart - one sensor per series in order`() {
        val panel = Panel(
            type = WidgetType.MULTI_CHART, source = "narodmon",
            series = listOf(
                ChartSeries(topic = "24713", label = "Зал"),
                ChartSeries(topic = " 24720 ", label = "Влажность"),
                ChartSeries(topic = "17464", label = "Кухня")
            )
        )
        assertEquals(listOf(24713, 24720, 17464), panel.narodmonSensorIds())
    }

    @Test
    fun `non-numeric series topics are skipped`() {
        val panel = Panel(
            type = WidgetType.MULTI_CHART,
            series = listOf(ChartSeries(topic = "home/temp"), ChartSeries(topic = "123"), ChartSeries(topic = ""))
        )
        assertEquals(listOf(123), panel.narodmonSensorIds())
    }

    @Test
    fun `no sensors - empty list`() {
        assertEquals(emptyList<Int>(), Panel(type = WidgetType.MULTI_CHART, series = emptyList()).narodmonSensorIds())
        assertEquals(emptyList<Int>(), Panel(type = WidgetType.VALUE, topicSubscribe = "").narodmonSensorIds())
    }
}
