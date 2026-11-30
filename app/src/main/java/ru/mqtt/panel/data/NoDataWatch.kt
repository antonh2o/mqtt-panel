package ru.mqtt.panel.data

/**
 * Предупреждение «данные не приходят» — чистая логика без Android
 * (покрывается JVM-тестами). Вызовы и уведомления — в сервисах.
 *
 * MQTT (isStale): отсчёт тишины ведётся от последнего сообщения подключения,
 * а после (пере)подключения — не раньше момента соединения: иначе при обрыве
 * предупреждение срабатывало бы мгновенно по старой метке.
 *
 * Народный Мониторинг (mutedSensors): датчики независимы — может замолчать
 * одно устройство, пока остальные обновляются, поэтому предупреждение
 * считается по каждому датчику панелей. И только о тех, кто УЖЕ обновлялся
 * и замолчал: панель на давно отключённое устройство не должна держать
 * предупреждение постоянным.
 */
object NoDataWatch {

    /** Порог по умолчанию для MQTT, мин */
    const val DEFAULT_MINUTES = 5

    /** Порог по умолчанию для Народного Мониторинга, мин. Показания устройств
     *  приходят с временем платформы, а устройства шлют раз в 5 минут: порог
     *  «5» срабатывал бы на каждом цикле — берём с запасом */
    const val DEFAULT_MINUTES_NARODMON = 10

    /** Порог по умолчанию для подключения */
    fun defaultMinutes(narodmon: Boolean): Int =
        if (narodmon) DEFAULT_MINUTES_NARODMON else DEFAULT_MINUTES

    /**
     * Данных нет слишком долго?
     *
     * @param lastDataAtMs время последнего сообщения (0 — сообщений не было)
     * @param connectedAtMs время (пере)подключения (0 — не подключалось)
     * @param connected соединение живо: при обрыве предупреждение не нужно —
     *  обрыв и так виден в статусе подключения
     * @param hasSubscriptions есть подписки: подключение без тем данных молчит
     *  всегда, предупреждать не о чем
     * @param thresholdMinutes порог, мин; 0 и меньше — предупреждение выключено
     */
    fun isStale(
        nowMs: Long,
        lastDataAtMs: Long,
        connectedAtMs: Long,
        connected: Boolean,
        hasSubscriptions: Boolean,
        thresholdMinutes: Int
    ): Boolean {
        if (thresholdMinutes <= 0 || !connected || !hasSubscriptions) return false
        val since = sinceMs(lastDataAtMs, connectedAtMs)
        if (since <= 0L) return false
        return nowMs - since >= thresholdMinutes * 60_000L
    }

    /** С какого момента считается тишина */
    fun sinceMs(lastDataAtMs: Long, connectedAtMs: Long): Long =
        maxOf(lastDataAtMs, connectedAtMs)

    /** Сколько целых минут длятся данные «молчат» */
    fun silentMinutes(nowMs: Long, lastDataAtMs: Long, connectedAtMs: Long): Long {
        val since = sinceMs(lastDataAtMs, connectedAtMs)
        if (since <= 0L) return 0L
        return (nowMs - since).coerceAtLeast(0L) / 60_000L
    }

    /** Показание свежее порога? (время показания — платформенное; 0 — показания нет) */
    fun isFreshReading(readAtMs: Long, nowMs: Long, thresholdMinutes: Int): Boolean =
        thresholdMinutes > 0 && readAtMs > 0L && nowMs - readAtMs < thresholdMinutes * 60_000L

    /**
     * Датчики Народного Мониторинга, которые «замолчали»: в этой сессии уже
     * обновлялись (lastFreshAt известен), а сейчас их показание старше порога
     * либо вовсе не пришло. Датчик без lastFreshAt (мёртв с начала сессии) в
     * предупреждение не попадает.
     *
     * @param readAt id -> время показания из ответа платформы (нет записи — показания нет)
     * @param lastFreshAt id -> время последнего свежего показания
     * @return id -> время последнего свежего показания, только для замолчавших
     */
    fun mutedSensors(
        sensorIds: Collection<Int>,
        readAt: Map<Int, Long>,
        lastFreshAt: Map<Int, Long>,
        nowMs: Long,
        thresholdMinutes: Int
    ): Map<Int, Long> {
        if (thresholdMinutes <= 0) return emptyMap()
        return sensorIds.distinct().mapNotNull { id ->
            if (isFreshReading(readAt[id] ?: 0L, nowMs, thresholdMinutes)) return@mapNotNull null
            val last = lastFreshAt[id] ?: return@mapNotNull null
            if (nowMs - last >= thresholdMinutes * 60_000L) id to last else null
        }.toMap()
    }
}
