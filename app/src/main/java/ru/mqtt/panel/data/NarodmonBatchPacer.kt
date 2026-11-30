package ru.mqtt.panel.data

/**
 * Расчёт пауз для пакета запросов истории Народного Мониторинга.
 *
 * Платформа ограничивает 3 запроса в минуту на пару ключ+IP, а минутный опрос
 * значений занимает один слот. Чтобы линии мультиграфика появлялись почти
 * одновременно (а не по одной раз в 30 секунд), запросы идут без пауз, пока
 * в текущем окне есть место; на время пакета опрос значений приостанавливается
 * (см. NarodmonService.ACTION_PAUSE_POLL). Чистая логика — покрыта тестами.
 */
object NarodmonBatchPacer {

    /** Лимит платформы: запросов в окне */
    const val LIMIT = 3

    /** Окно лимита, мс */
    const val WINDOW_MS = 60_000L

    /**
     * Сколько ждать перед очередным запросом, чтобы не превысить лимит.
     * 0 — можно отправлять сейчас.
     *
     * @param requestTimesMs моменты уже отправленных запросов (любой давности)
     * @param nowMs текущий момент
     */
    fun delayFor(requestTimesMs: List<Long>, nowMs: Long): Long {
        val window = requestTimesMs.filter { nowMs - it < WINDOW_MS }
        if (window.size < LIMIT) return 0L
        val oldest = window.min()
        return (WINDOW_MS - (nowMs - oldest)).coerceAtLeast(1L)
    }

    /** Убрать из списка запросы, вышедшие из окна */
    fun trim(times: MutableList<Long>, nowMs: Long) {
        times.removeAll { nowMs - it >= WINDOW_MS }
    }
}
