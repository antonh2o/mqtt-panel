package ru.mqtt.panel.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Миграция 0.2.94: автодетект topicPrefix (общий префикс тем панелей)
 * удалили — он сужал подписку сканера до «<префикс>/#», и сканер переставал
 * находить остальные ветки брокера. Функция осталась, чтобы опознать и
 * вычистить уже сохранённые автодетектнутые значения.
 */
class DetectedTopicPrefixTest {

    private fun panel(topic: String, connId: Long = 1L) =
        Panel(name = "p", topicSubscribe = topic, connectionId = connId)

    @Test
    fun `panels on the same topic give the topic without its last segment`() {
        val panels = listOf(
            panel("tele/tasmota_ble/ATC11d8f6"),
            panel("tele/tasmota_ble/ATC11d8f6")
        )
        assertEquals("tele/tasmota_ble", detectedTopicPrefixOf(panels, 1L))
    }

    @Test
    fun `two levels minimum — single level prefix is not detected`() {
        val panels = listOf(panel("tele/a/x"), panel("tele/b/y"))
        assertNull(detectedTopicPrefixOf(panels, 1L))
    }

    @Test
    fun `single panel is not enough`() {
        assertNull(detectedTopicPrefixOf(listOf(panel("tele/tasmota_ble/ATC11d8f6")), 1L))
    }

    @Test
    fun `blank topics are ignored`() {
        val panels = listOf(
            panel(""),
            panel("  "),
            panel("tele/tasmota_ble/ATC11d8f6"),
            panel("tele/tasmota_ble/ATC171d26")
        )
        assertEquals("tele/tasmota_ble", detectedTopicPrefixOf(panels, 1L))
    }

    @Test
    fun `other connections panels do not count`() {
        val panels = listOf(
            panel("tele/tasmota_ble/ATC11d8f6", connId = 1L),
            panel("tele/tasmota_ble/ATC171d26", connId = 2L)
        )
        assertNull(detectedTopicPrefixOf(panels, 1L))
    }

    @Test
    fun `three level common prefix is detected`() {
        val panels = listOf(panel("a/b/c/1"), panel("a/b/c/2"))
        assertEquals("a/b/c", detectedTopicPrefixOf(panels, 1L))
    }
}
