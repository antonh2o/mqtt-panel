package ru.mqtt.panel.data

import android.content.Context
import android.util.Log
import com.google.gson.Gson
import com.google.gson.reflect.TypeToken
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Хранилище подключений и панелей (JSON-файл во внутренней памяти).
 * Аналог DatabaseManager из narmon-client, но без SQLite — конфигурация небольшая.
 */
class AppRepository(private val context: Context) {

    companion object {
        private const val TAG = "AppRepository"
        private const val FILE_NAME = "config.json"
        private const val BACKUP_NAME = "config.backup.json"
        private val gson = Gson()

        /**
         * Кэш один на процесс. Каждый экран создаёт свой AppRepository, и при
         * раздельных кэшах список подключений возвращал устаревшее число панелей
         * после того, как панели добавлялись на экране дашборда (сканер, «+»).
         */
        private val lock = Any()
        private var cache: AppConfig? = null
    }

    private fun load(): AppConfig = synchronized(lock) {
        cache?.let { return it }
        val main = java.io.File(context.filesDir, FILE_NAME)
        val backup = java.io.File(context.filesDir, BACKUP_NAME)
        // Основной файл мог оборваться на середине записи (усиленная сборка мусора
        // во время save()) — тогда читаем резервную копию, иначе приложение
        // «забыло» бы все панели и подключения, как уже случалось.
        val fromMain = parse(main)
        val parsedCids = fromMain?.connections?.map { it.clientId }
        val config = (fromMain ?: parse(backup) ?: AppConfig()).fixIds()
        // 0.2.91 включал предупреждение по умолчанию: у подключений, где порог
        // так и остался дефолтным, снимаем его — теперь предупреждение
        // включается галкой. Нестандартные пороги пользователя не трогаем.
        val migrated = migrateStripDetectedPrefix(migrateDefaultStaleWarn(config))
        cache = migrated
        if (fromMain == null) {
            Log.w(TAG, "config.json повреждён/отсутствует — восстановлен из $BACKUP_NAME")
            save(migrated)
        } else {
            // при загрузке могли сгенерироваться новые ClientID (пустые поля) —
            // сразу сохраняем, чтобы CID был стабильным и между запусками
            if (parsedCids != null &&
                parsedCids != migrated.connections.map { it.clientId }) {
                save(migrated)
            }
            refreshBackup(main, backup)
        }
        migrated
    }


    /**
     * Разовая миграция 0.2.91 → 0.2.92: тогда предупреждение о простое было
     * включено по умолчанию, и у нетронутых подключений в конфиге лежит
     * дефолтный порог (5 мин / 10 мин для Народмона). Теперь по умолчанию
     * выключено — снимаем такие значения один раз; явные нестандартные
     * пороги (например 15) остаются.
     */
    private fun migrateDefaultStaleWarn(config: AppConfig): AppConfig {
        val prefs = context.getSharedPreferences("config_migrations", Context.MODE_PRIVATE)
        if (prefs.getBoolean("stale_warn_off", false)) return config
        prefs.edit().putBoolean("stale_warn_off", true).apply()
        var changed = false
        val fixed = config.connections.map { c ->
            val def = NoDataWatch.defaultMinutes(c.narodmon)
            if ((c.staleWarnMin ?: 0) == def) {
                changed = true
                c.copy(staleWarnMin = 0)
            } else c
        }
        if (!changed) return config
        Log.i(TAG, "Миграция: предупреждение о простое данных выключено (было по умолчанию)")
        val migrated = AppConfig(fixed, config.panels)
        save(migrated)
        return migrated
    }

    /**
     * Разовая миграция 0.2.93 → 0.2.94: автодетект писал в topicPrefix общий
     * префикс тем уже существующих панелей, и сканер после этого видел только
     * ветку `<префикс>/#` вместо всего брокера. Значение считается
     * автодетектнутым, если совпадает с вычисленным общим префиксом тем
     * панелей этого подключения (чистый общий префикс ≥2 уровней, например
     * «tele/tasmota_ble»); вписанный вручную или импортированный префикс
     * пользователь получит обратно, если впишет его в настройках.
     */
    private fun migrateStripDetectedPrefix(config: AppConfig): AppConfig {
        val prefs = context.getSharedPreferences("config_migrations", Context.MODE_PRIVATE)
        if (prefs.getBoolean("topic_prefix_autodetect_off", false)) return config
        prefs.edit().putBoolean("topic_prefix_autodetect_off", true).apply()
        val fixed = config.connections.map { c ->
            val detected = detectedTopicPrefix(config.panels, c.id)
            if (!c.narodmon && c.topicPrefix.isNotBlank() && c.topicPrefix == detected) {
                Log.i(TAG, "Миграция: убран автодетектнутый префикс «${c.topicPrefix}» (сканер снова видит весь брокер)")
                c.copy(topicPrefix = "")
            } else c
        }
        val migrated = AppConfig(fixed, config.panels)
        if (migrated != config) save(migrated)
        return migrated
    }

    /** Общий префикс тем панелей подключения («tele/tasmota_ble») —null, если ≥2 уровней не набегает */
    private fun detectedTopicPrefix(panels: List<Panel>, connectionId: Long): String? =
        detectedTopicPrefixOf(panels, connectionId)

    /** null — если файл отсутствует, битый или содержит JSON без массивов */
    private fun parse(file: java.io.File): AppConfig? {
        if (!file.exists()) return null
        return try {
            val type = object : TypeToken<AppConfig>() {}.type
            val config = gson.fromJson<AppConfig>(file.readText(), type)
            if (config == null || config.connections == null || config.panels == null) {
                Log.e(TAG, "Parse ${file.name}: некорректная структура")
                null
            } else config
        } catch (e: Exception) {
            Log.e(TAG, "Parse ${file.name} error", e)
            null
        }
    }

    private fun refreshBackup(main: java.io.File, backup: java.io.File) {
        try {
            if (!backup.exists() || backup.length() != main.length()) {
                main.copyTo(backup, overwrite = true)
            }
        } catch (e: Exception) {
            Log.w(TAG, "Backup error", e)
        }
    }

    /** Гарантирует уникальность id после импорта/загрузки */
    /**
     * regenerateClientIds=true — ТОЛЬКО путь импорта (importConfig): все
     * MQTT-подключения получают свежие ClientID, чтобы одна резервная копия,
     * развёрнутая на два устройства, не флапала (брокер рвёт дубликатор).
     * Обычная загрузка (load) — false: ClientID СТАБИЛЕН. Раньше он
     * перегенерировался при каждом запуске — брокеры с ACL по ClientID
     * (Диллегейт: пускает только зарегистрированные mqttpanel-*) отвергали
     * подключение после каждого рестарта приложения → вечный «флап»
     * жёлтый/красный на новом подключении. Постоянные сессии и LWT-темы
     * тоже требуют стабильного ID.
     */
    private fun AppConfig.fixIds(regenerateClientIds: Boolean = false): AppConfig {
        var cid = 0L
        val fixedConnections = connections.map {
            // Gson не вызывает конструктор: в конфигах до 0.2.19 полей narodmon/apiKey
            // нет, и они физически null despite non-null типы — чистим здесь
            it.copy(
                narodmon = it.narodmon ?: false,
                apiKey = it.apiKey ?: "",
                demo = it.demo ?: false,
                topicPrefix = it.topicPrefix ?: "",
                // предупреждение по умолчанию ВЫКЛЮЧЕНО (включается галкой):
                // конфиги без поля и отрицательные значения — 0
                staleWarnMin = (it.staleWarnMin ?: 0).coerceAtLeast(0),
                // конфиги до 0.2.71 поля не знают: Gson оставит null → включено
                enabled = it.enabled ?: true
            ).copy(id = ++cid)
        }
        val fixedConnections2 = fixedConnections.map {
            when {
                it.narodmon -> it
                regenerateClientIds -> it.copy(
                    clientId = "mqttpanel-" + java.util.UUID.randomUUID().toString().take(8)
                )
                else -> it.copy(
                    // стабильный CID: генерируем один раз (пустое поле),
                    // дальше он живёт в config.json — брокеры с ACL по
                    // ClientID видят одного и того же «клиента»
                    clientId = it.clientId.ifBlank {
                        "mqttpanel-" + java.util.UUID.randomUUID().toString().take(8)
                    }
                )
            }
        }
        // Grafana-поля подключения (0.2.51+): чистим пустые строки
        val fixedConnectionsGh = fixedConnections2.map {
            it.copy(
                ghUrl = it.ghUrl?.trim()?.takeIf { u -> u.isNotEmpty() },
                ghUser = it.ghUser?.trim(),
                ghPass = it.ghPass,
                ghDsUid = it.ghDsUid?.trim()?.takeIf { u -> u.isNotEmpty() },
                ghMeasurement = it.ghMeasurement?.trim()?.takeIf { m -> m.isNotEmpty() },
                ghField = it.ghField?.trim()?.takeIf { f -> f.isNotEmpty() },
                ghTagKey = it.ghTagKey?.trim()?.takeIf { t -> t.isNotEmpty() }
            )
        }
        var pid = 0L
        val oldToNew = connections.mapIndexed { i, c -> c.id to fixedConnectionsGh[i].id }.toMap()
        val fixedPanels = panels.map {
            it.copy(
                id = ++pid,
                connectionId = oldToNew[it.connectionId] ?: it.connectionId,
                // Gson не вызывает конструктор: в конфигах до 0.2.9 поля series нет,
                // и despite non-null тип оно физически null — чистим здесь
                series = (it.series ?: emptyList()).map { s ->
                    s.copy(jsonPath = s.jsonPath ?: "")
                },
                // конфиги до 0.2.68: поля jsonPath нет
                jsonPath = it.jsonPath ?: "",
                source = it.source ?: "mqtt",
                // конфиги до 0.2.83 поля favorite не знают: Gson оставит null
                favorite = it.favorite ?: false,
                showTime = it.showTime ?: true,
                lastTime = it.lastTime ?: 0L,
                colorMin = it.colorMin ?: "",
                colorMid = it.colorMid ?: "",
                colorMax = it.colorMax ?: "",
                // конфиги до 0.2.79: множителя/точности/шага/кнопочных полей нет,
                // Gson оставит null despite non-null типы — приводим к дефолтам
                factor = it.factor ?: 1.0,
                sliderStep = it.sliderStep ?: 0.0,
                sliderVertical = it.sliderVertical ?: false,
                releasePayload = it.releasePayload ?: "",
                repeatIntervalMs = it.repeatIntervalMs ?: 0,
                // конфиги из 0.2.36–0.2.47 могли хранить в historyPeriod текст-метку
                // («Сутки») — редактор писал её при сохранении без выбора периода
                historyPeriod = it.historyPeriod?.takeIf { p ->
                    p == "hour" || p == "day" || p == "week" || p == "month" || p == "year"
                } ?: "day",
                demo = it.demo,
            )
        }
        // Автодетект префикса тем УДАЛЁН (0.2.94): он вычислял общий префикс
        // тем уже существующих панелей и подставлял его в topicPrefix, а
        // сканер подписывается «<префикс>/#» — после первого же запуска с
        // панелями сканер видел только то, что и так известно, и больше
        // НЕ НАХОДИЛ остальные ветки брокера («не видно tasmota/»).
        // Префикс снова имеет смысл только если пользователь вписал его сам
        // в настройках подключения; автодетектнутые значения счищает
        // миграция migrateStripDetectedPrefix.
        return AppConfig(fixedConnections, fixedPanels)
    }

    suspend fun getConnections(): List<MqttConnection> = withContext(Dispatchers.IO) {
        load().connections
    }

    suspend fun getConnection(id: Long): MqttConnection? = withContext(Dispatchers.IO) {
        load().connections.find { it.id == id }
    }

    suspend fun getPanels(connectionId: Long): List<Panel> = withContext(Dispatchers.IO) {
        load().panels.filter { it.connectionId == connectionId }
            // Порядок карточек: сохранённый sortOrder, новые — в конце по id
            .sortedWith(compareBy({ if (it.sortOrder > 0) 0 else 1 }, { it.sortOrder }, { it.id }))
    }

    /** Все панели (для счётчиков в списке подключений) */
    suspend fun getAllPanels(): List<Panel> = withContext(Dispatchers.IO) {
        load().panels
    }

    suspend fun addConnection(connection: MqttConnection): Long = withContext(Dispatchers.IO) {
        val config = load()
        val id = (config.connections.maxOfOrNull { it.id } ?: 0L) + 1
        save(config.copy(connections = config.connections + connection.copy(id = id)))
        id
    }

    suspend fun updateConnection(connection: MqttConnection) = withContext(Dispatchers.IO) {
        val config = load()
        save(config.copy(connections = config.connections.map {
            if (it.id == connection.id) connection else it
        }))
    }

    suspend fun deleteConnection(id: Long) = withContext(Dispatchers.IO) {
        val config = load()
        deleteRuntime(context, id)
        save(
            config.copy(
                connections = config.connections.filterNot { it.id == id },
                panels = config.panels.filterNot { it.connectionId == id }
            )
        )
    }

    suspend fun addPanel(panel: Panel): Long = withContext(Dispatchers.IO) {
        val config = load()
        val id = (config.panels.maxOfOrNull { it.id } ?: 0L) + 1
        save(config.copy(panels = config.panels + panel.copy(id = id)))
        id
    }

    suspend fun updatePanel(panel: Panel) = withContext(Dispatchers.IO) {
        val config = load()
        save(config.copy(panels = config.panels.map {
            if (it.id == panel.id) panel else it
        }))
    }

    suspend fun deletePanel(id: Long) = withContext(Dispatchers.IO) {
        val config = load()
        save(config.copy(panels = config.panels.filterNot { it.id == id }))
    }

    /** Сохранение порядка карточек (режим перемещения) */
    suspend fun savePanelOrder(ordered: List<Panel>) = withContext(Dispatchers.IO) {
        val config = load()
        val order = ordered.withIndex().associate { (i, p) -> p.id to (i + 1) }
        save(config.copy(panels = config.panels.map { p ->
            val o = order[p.id]
            if (o != null && p.sortOrder != o) p.copy(sortOrder = o) else p
        }))
    }

    private fun save(config: AppConfig) = synchronized(lock) {
        cache = config
        try {
            val json = gson.toJson(config)
            val file = java.io.File(context.filesDir, FILE_NAME)
            // Атомарная запись: сканер добавляет панели пачкой и несколько
            // save() могли перерезать друг друга посередине файла
            val tmp = java.io.File(context.filesDir, FILE_NAME + ".tmp")
            tmp.writeText(json)
            if (file.exists() && !file.delete()) {
                Log.w(TAG, "save: не удалось удалить старый config.json")
            }
            if (!tmp.renameTo(file)) tmp.writeText(json).let { file.writeText(json) }
            java.io.File(context.filesDir, BACKUP_NAME).writeText(json)
        } catch (e: Exception) {
            Log.e(TAG, "Save error", e)
        }
    }

    /**
     * Экспорт конфигурации в JSON-строку (для выгрузки в файл)
     */
    suspend fun exportConfig(): String = withContext(Dispatchers.IO) {
        gson.toJson(load())
    }

    // --- кэш последних значений и истории графиков (runtime-<id>.json) ---
    // Отдельный файл, чтобы мгновенно показывать последние значения и графики
    // при открытии дашборда, не дожидаясь broker/платформы. Пишется при уходе
    // с экрана и раз в минуту; в config.json эти данные не попадают.

    /** Последнее значение панели или серии мультиграфика */
    data class RuntimeValue(
        val last: String = "",
        val time: Long = 0,
        /** история точек графиков: [[время_мс, значение], ...] */
        val history: List<List<Double>> = emptyList(),
        /** когда последний раз тянули историю из Народмона (мс) */
        val fetchedAt: Long = 0,
        /** за какой период тянули историю (day/week/month) */
        val period: String = ""
    )

    private fun runtimeFile(context: Context, connectionId: Long): java.io.File =
        java.io.File(context.filesDir, "runtime-$connectionId.json")

    suspend fun saveRuntimeValues(connectionId: Long, values: Map<String, RuntimeValue>) =
        withContext(Dispatchers.IO) {
            try {
                val file = runtimeFile(context, connectionId)
                val tmp = java.io.File(context.filesDir, "runtime-$connectionId.json.tmp")
                tmp.writeText(gson.toJson(values))
                if (file.exists() && !file.delete()) Log.w(TAG, "saveRuntime: не удалось удалить старый файл")
                if (!tmp.renameTo(file)) file.writeText(gson.toJson(values))
            } catch (e: Exception) {
                Log.e(TAG, "saveRuntimeValues error", e)
            }
        }

    suspend fun loadRuntimeValues(connectionId: Long): Map<String, RuntimeValue> =
        withContext(Dispatchers.IO) {
            val file = runtimeFile(context, connectionId)
            if (!file.exists()) return@withContext emptyMap()
            try {
                val type = object : TypeToken<Map<String, RuntimeValue>>() {}.type
                gson.fromJson<Map<String, RuntimeValue>>(file.readText(), type) ?: emptyMap()
            } catch (e: Exception) {
                Log.e(TAG, "loadRuntimeValues error", e)
                emptyMap()
            }
        }

    /** Удалить кэш вместе с подключением */
    private fun deleteRuntime(context: Context, connectionId: Long) {
        runCatching { runtimeFile(context, connectionId).delete() }
    }

    /**
     * Импорт конфигурации из JSON-строки. Полностью заменяет текущую.
     */
    suspend fun importConfig(json: String): Boolean = withContext(Dispatchers.IO) {
        try {
            val type = object : TypeToken<AppConfig>() {}.type
            val config: AppConfig = gson.fromJson(json, type) ?: return@withContext false
            // Проверяем минимальную валидность
            if (config.connections.any { it.host.isBlank() }) return@withContext false
            val fixed = config.fixIds(regenerateClientIds = true)
            // При восстановлении clientId у всех MQTT-подключений ОБЯЗАТЕЛЬНО
            // меняются на новые: одна и та же резервная копия может разворачиваться
            // на нескольких устройствах — одинаковый id заставляет брокера рвать
            // сессии (флап «подключён/отключён»)
            ImportLog.write(context,
                "Восстановление: подключений ${fixed.connections.size}, " +
                "clientId обновлены у ${fixed.connections.count { !it.narodmon }} MQTT")
            save(fixed)
            true
        } catch (e: Exception) {
            Log.e(TAG, "Import error", e)
            false
        }
    }
}

/**
 * Общий префикс тем панелей подключения, «tele/tasmota_ble» — чистая функция
 * (миграция 0.2.94: по ней опознаются автодетектнутые topicPrefix).
 * null — панелей меньше двух, темы пустые или общий префикс короче 2 уровней.
 */
internal fun detectedTopicPrefixOf(panels: List<Panel>, connectionId: Long): String? {
    val topics = panels.filter { it.connectionId == connectionId }
        .map { it.topicSubscribe }
        .filter { it.isNotBlank() }
    if (topics.size < 2) return null
    var common = topics.first()
    topics.drop(1).forEach { tp ->
        while (!tp.startsWith(common)) common = common.dropLast(1)
    }
    common = common.substringBeforeLast('/', "")
    return common.takeIf { it.contains('/') }
}
