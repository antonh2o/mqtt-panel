package ru.mqtt.panel.ui

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import androidx.localbroadcastmanager.content.LocalBroadcastManager
import androidx.recyclerview.widget.GridLayoutManager
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import ru.mqtt.panel.R
import ru.mqtt.panel.data.AppRepository
import ru.mqtt.panel.data.ChartSeries
import ru.mqtt.panel.data.ColorRange
import ru.mqtt.panel.data.ImportLog
import ru.mqtt.panel.data.MqttConnection
import ru.mqtt.panel.data.MqttTopicFilter
import ru.mqtt.panel.data.extractJsonLeaves
import ru.mqtt.panel.data.NarodmonApi
import ru.mqtt.panel.data.Panel
import ru.mqtt.panel.data.Span
import ru.mqtt.panel.data.TopicRegistry
import ru.mqtt.panel.data.TopicSuggestions
import ru.mqtt.panel.data.WidgetType
import ru.mqtt.panel.databinding.ActivityDashboardBinding
import ru.mqtt.panel.mqtt.ConnectionState
import ru.mqtt.panel.mqtt.MqttService
import ru.mqtt.panel.mqtt.NarodmonService
import ru.mqtt.panel.mqtt.publishMqtt
import ru.mqtt.panel.mqtt.startMqttConnect
import ru.mqtt.panel.mqtt.startMqttScan
import ru.mqtt.panel.mqtt.startNarodmon
import ru.mqtt.panel.mqtt.stopMqttConnection
import ru.mqtt.panel.mqtt.stopMqtt
import ru.mqtt.panel.mqtt.stopMqttScan
import ru.mqtt.panel.mqtt.stopNarodmon
import ru.mqtt.panel.mqtt.pauseNarodmonPolling
import ru.mqtt.panel.data.NarodmonBatchPacer
import ru.mqtt.panel.mqtt.syncMqttPanels
import ru.mqtt.panel.mqtt.syncNarodmonPanels
import ru.mqtt.panel.ui.applyBottomInset
import ru.mqtt.panel.ui.applyTopInsetToToolbar

class DashboardActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_CONNECTION_ID = "connection_id"

        const val DEFAULT_CHART_COLOR = "#4CAF50"

        /** Палитра как в IoT MQTT Panel — 12 цветов для линий графиков */
        val CHART_PALETTE = listOf(
            "#4CAF50", "#2196F3", "#FF9800", "#F44336",
            "#9C27B0", "#00BCD4", "#FFEB3B", "#8BC34A",
            "#E91E63", "#3F51B5", "#795548", "#607D8B"
        )
    }

    private lateinit var binding: ActivityDashboardBinding
    private lateinit var repository: AppRepository
    private lateinit var widgetAdapter: WidgetAdapter
    private var connectionId: Long = 0
    /** Текущее подключение — определяет, чем его обслуживать: MQTT или Narodmon */
    private var loadedConnection: MqttConnection? = null
    /** Пользователь сам нажал «Отключить» — не переподключаться молча */
    private var userDisconnected = false
    private var dragHelper: androidx.recyclerview.widget.ItemTouchHelper? = null
    /** открытый диалог редактора панели — закрывается при батч-операциях */
    private var panelDialog: androidx.appcompat.app.AlertDialog? = null
    /** идёт загрузка историй графиков Народмона (чтобы не стартовать дважды) */
    private var historyLoading = false
    private var grafanaHistoryLoading = false
    private var fullscreenChart: FullscreenChartDialog? = null

    // --- сервис-агностика: подключение обслуживает MqttService или NarodmonService ---

    private fun useNarodmon() = loadedConnection?.narodmon == true

    private fun svcState(): ConnectionState =
        if (useNarodmon()) NarodmonService.connectionState else MqttService.connectionState

    private fun svcConnId(): Long =
        if (useNarodmon()) NarodmonService.activeConnectionId else MqttService.activeConnectionId

    private fun connectService(conn: MqttConnection, panels: List<Panel>) {
        if (conn.narodmon) startNarodmon(conn, panels) else startMqttConnect(conn, panels)
    }

    private fun disconnectService() {
        if (useNarodmon()) {
            stopNarodmon()
        } else if (loadedConnection?.enabled == false) {
            // выключенное подключение дашборд больше не держит; включённые
            // живут в сервисе параллельно до выключателя на главном экране
            stopMqttConnection(connectionId)
        }
    }

    private fun syncServicePanels(panels: List<Panel>) {
        if (useNarodmon()) syncNarodmonPanels(panels)
        else syncMqttPanels(connectionId, panels)
    }

    // Индикатор состояния из тулбара убран по просьбе пользователя: даже один
    // символ вытеснял ★ на узком экране (590x1280) в ⋮-меню. Состояние видно
    // по светодиоду на главном экране и свежести значений; обрыв сообщаем тостом

    /** тост «данные не приходят» показан для этого дашборда (снять — когда
     *  данные пошли; повторять на каждом тике счётчика не нужно) */
    private val noDataAnnounced = HashSet<Long>()

    private val statusReceiver = object : BroadcastReceiver() {
        override fun onReceive(ctx: Context?, intent: Intent?) {
            val status = intent?.getStringExtra(MqttService.EXTRA_STATUS) ?: return
            // статусы приходят от каждого параллельного клиента: чужие мимо
            if (!status.startsWith("error:")) {
                val stConnId = intent.getLongExtra(MqttService.EXTRA_CONNECTION_ID, -1L)
                if (stConnId != -1L && stConnId != connectionId && !useNarodmon()) return
            }
            // предупреждение «данные не приходят»: тост при наступлении, а не на
            // каждом обновлении счётчика минут
            if (status.startsWith(MqttService.STATUS_NO_DATA)) {
                if (noDataAnnounced.add(connectionId)) {
                    Toast.makeText(this@DashboardActivity,
                        status.removePrefix(MqttService.STATUS_NO_DATA), Toast.LENGTH_LONG).show()
                }
            } else if (status == MqttService.STATUS_NO_DATA_OFF) {
                noDataAnnounced.remove(connectionId)
            }
            // без статус-строки ошибка соединения была бы совсем невидимой
            if (status.startsWith("error:")) {
                Toast.makeText(this@DashboardActivity,
                    status.removePrefix("error:"), Toast.LENGTH_LONG).show()
            }
            // пункт «Подключить/Отключить» в ⋮-меню отражает состояние
            invalidateOptionsMenu()
        }
    }

    private val messageReceiver = object : BroadcastReceiver() {
        override fun onReceive(ctx: Context?, intent: Intent?) {
            // MQTT-подключения живут параллельно: сервис помечает каждое
            // сообщение своим connectionId — чужие сюда не попадают. narodmon
            // рассылает в тот же broadcast без пометки (topic = sensorId)
            val msgConnId = intent?.getLongExtra(MqttService.EXTRA_CONNECTION_ID, -1L) ?: -1L
            if (msgConnId != -1L && msgConnId != connectionId) return
            val topic = intent?.getStringExtra(MqttService.EXTRA_MESSAGE_TOPIC) ?: return
            val payload = intent.getStringExtra(MqttService.EXTRA_MESSAGE_PAYLOAD) ?: return
            // у Народмона — время платформы, у MQTT — момент приёма
            val time = intent.getLongExtra(MqttService.EXTRA_MESSAGE_TIME, System.currentTimeMillis())
            widgetAdapter.updateValueByTopic(topic, payload, time)
            // Полноэкранный график обновляем ТОЛЬКО если тема относится к его
            // карточке. Раньше брался panelIdForTopic — первая совпавшая карточка,
            // и открытый «Электрика» перерисовывался данными «Температуры»
            // (общие темы у VALUE-карточек и серий мультиграфиков) → линии
            // пропадали и график «переключался» на чужой.
            fullscreenChart?.let { dlg ->
                if (widgetAdapter.panelIdsForTopic(topic).contains(dlg.panelId)) {
                    refreshFullscreen(dlg.panelId)
                }
            }
        }
    }

    /**
     * Избранное с платформы (fav=1 из sensorsNearby): звёздочки на карточках
     * должны отражать народмоновское избранное, а не только локальный флаг.
     * Локально помеченное и не сохранившееся на платформу тоже остаётся
     * звёздочкой — иначе пользователь видел бы «не сохранилось» и пустой маркер.
     */
    private val favoriteReceiver = object : BroadcastReceiver() {
        override fun onReceive(ctx: Context?, intent: Intent?) {
            val conn = loadedConnection ?: return
            if (!conn.narodmon) return
            val ids = intent?.getIntArrayExtra(NarodmonService.EXTRA_FAVORITE_IDS) ?: return
            applyPlatformFavorites(ids.toSet())
        }
    }

    /** Проставляем favorite по ответу платформы; локально избранные не снимаем */
    private fun applyPlatformFavorites(platformIds: Set<Int>) {
        val panels = widgetAdapter.allPanels()
        val changed = panels.filter { p ->
            p.source == "narodmon" && !p.favorite &&
                (p.topicSubscribe.toIntOrNull() ?: -1) in platformIds
        }
        if (changed.isEmpty()) return
        val ids = changed.map { it.id }.toSet()
        lifecycleScope.launch {
            changed.forEach { repository.updatePanel(it.copy(favorite = true)) }
            widgetAdapter.submitKeepingValues(
                panels.map { if (it.id in ids) it.copy(favorite = true) else it })
            updateEmptyView()
            invalidateOptionsMenu()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // тема до инфлейта: светлая / тёмная / системная (выбор на главном экране)
        ThemePrefs.apply(this)
        binding = ActivityDashboardBinding.inflate(layoutInflater)
        setContentView(binding.root)

        connectionId = intent.getLongExtra(EXTRA_CONNECTION_ID, 0)
        repository = AppRepository(applicationContext)

        setSupportActionBar(binding.toolbar)
        supportActionBar?.setDisplayHomeAsUpEnabled(true)
        // Инсеты статус-бара забирает строка версии; тулбар без своего паддинга,
        // иначе над заголовком двойной отступ
        applyTopInsetToVersion(binding.tvVersion)
        binding.tvVersion.text = "v" + (try {
            packageManager.getPackageInfo(packageName, 0).versionName
        } catch (e: Exception) { "?" })

        widgetAdapter = WidgetAdapter(
            onEdit = { panel -> editPanel(panel) },
            onDelete = { panel -> deletePanel(panel) },
            onDuplicate = { panel -> duplicatePanel(panel) },
            onPublish = { panel, payload ->
                publishMqtt(panel.connectionId, panel.topicPublish, payload, panel.qos, panel.retained)
            },
            onDragStart = { holder -> dragHelper?.startDrag(holder) }
        )
        // Блокировка переживает перезапуск приложения: состояние хранится в
        // prefs и восстанавливается ДО первого бинда (меню и карточки
        // отрисовываются уже в согласованном режиме)
        widgetAdapter.locked = getSharedPreferences("dashboard", MODE_PRIVATE)
            .getBoolean("locked", false)
        applyLockEdgePadding()
        // Звёздочка в меню карточки Народмона: меняем локально и сохраняем
        // полный список избранного на платформу (userFavorites его заменяет)
        widgetAdapter.onToggleFavorite = { panel -> toggleFavorite(panel) }
        // Чипы «1d/1w/1m/1y» на narodmon-графике: сохранить период и перезагрузить историю
        widgetAdapter.onChartPeriodSelected = { panel, period -> onChartPeriodChanged(panel, period) }

        // Сетка 6 колонок: span панели = 6 (вся ширина), 3 (1/2) или 2 (1/3)
        val grid = GridLayoutManager(this, 6)
        grid.spanSizeLookup = object : GridLayoutManager.SpanSizeLookup() {
            override fun getSpanSize(position: Int): Int =
                widgetAdapter.panelAt(position)?.span?.coerceIn(1, 6) ?: 2
        }
        binding.recyclerWidgets.layoutManager = grid
        binding.recyclerWidgets.adapter = widgetAdapter

        // Тап по карточке графика — полноэкранный просмотр. Работает и ОДИНОЧНОЕ,
        // и ДВОЙНОЕ нажатие: GestureDetector сам разбирает жест —
        // onSingleTapConfirmed не стреляет, если в пределах double-tap timeout
        // пришёл второй тап (тогда срабатывает только onDoubleTap).
        // Детектор живёт на RecyclerView, а не на карточках: карточки перебиндиваются
        // несколько раз в секунду (live-значения), и любой слушатель на itemView
        // сбрасывался посреди жеста — второй тап уже не распознавался.
        val chartTapDetector = android.view.GestureDetector(
            this,
            object : android.view.GestureDetector.SimpleOnGestureListener() {
                private fun openAt(e: android.view.MotionEvent): Boolean {
                    if (widgetAdapter.moveMode) return false
                    val child = binding.recyclerWidgets.findChildViewUnder(e.x, e.y) ?: return false
                    // Тап по чипам периода, меню и другим кнопкам карточки —
                    // это НЕ «тап по графику»: полноэкранный просмотр не открываем.
                    if (isControlUnder(child, e.x - child.left, e.y - child.top)) return false
                    val holder = binding.recyclerWidgets.getChildViewHolder(child)
                    val panel = widgetAdapter.panelAt(holder.bindingAdapterPosition) ?: return false
                    if (panel.type != WidgetType.CHART && panel.type != WidgetType.MULTI_CHART) return false
                    openFullscreenChart(panel)
                    return true
                }

                override fun onSingleTapConfirmed(e: android.view.MotionEvent): Boolean = openAt(e)

                override fun onDoubleTap(e: android.view.MotionEvent): Boolean = openAt(e)
            }
        )
        binding.recyclerWidgets.addOnItemTouchListener(
            object : androidx.recyclerview.widget.RecyclerView.SimpleOnItemTouchListener() {
                override fun onInterceptTouchEvent(
                    rv: androidx.recyclerview.widget.RecyclerView,
                    e: android.view.MotionEvent
                ): Boolean {
                    chartTapDetector.onTouchEvent(e)
                    return false
                }
            }
        )

        // Режим перемещения: перетаскивание карточек долгим нажатием
        val dragCallback = object : androidx.recyclerview.widget.ItemTouchHelper.Callback() {
            override fun getMovementFlags(
                recyclerView: androidx.recyclerview.widget.RecyclerView,
                vh: androidx.recyclerview.widget.RecyclerView.ViewHolder
            ): Int = if (widgetAdapter.moveMode) {
                val drag = androidx.recyclerview.widget.ItemTouchHelper.UP or
                    androidx.recyclerview.widget.ItemTouchHelper.DOWN or
                    androidx.recyclerview.widget.ItemTouchHelper.START or
                    androidx.recyclerview.widget.ItemTouchHelper.END
                makeMovementFlags(drag, 0)
            } else 0

            override fun onMove(
                recyclerView: androidx.recyclerview.widget.RecyclerView,
                from: androidx.recyclerview.widget.RecyclerView.ViewHolder,
                to: androidx.recyclerview.widget.RecyclerView.ViewHolder
            ): Boolean {
                widgetAdapter.moveItem(from.bindingAdapterPosition, to.bindingAdapterPosition)
                return true
            }

            // Свайпом ничего не удаляем — только перетаскивание
            override fun onSwiped(
                vh: androidx.recyclerview.widget.RecyclerView.ViewHolder,
                direction: Int
            ) = Unit

            // Старт drag инициирует долгое нажатие карточки (adapter.onDragStart)
            override fun isLongPressDragEnabled(): Boolean = false

            override fun onSelectedChanged(vh: androidx.recyclerview.widget.RecyclerView.ViewHolder?, actionState: Int) {
                super.onSelectedChanged(vh, actionState)
                vh?.itemView?.scaleX = 1.05f
                vh?.itemView?.scaleY = 1.05f
            }

            override fun clearView(recyclerView: androidx.recyclerview.widget.RecyclerView, vh: androidx.recyclerview.widget.RecyclerView.ViewHolder) {
                super.clearView(recyclerView, vh)
                vh.itemView.scaleX = 1f
                vh.itemView.scaleY = 1f
                // Порядок меняли — сохраняем sortOrder
                lifecycleScope.launch { repository.savePanelOrder(widgetAdapter.snapshotOrder()) }
            }
        }
        dragHelper = androidx.recyclerview.widget.ItemTouchHelper(dragCallback).also {
            it.attachToRecyclerView(binding.recyclerWidgets)
        }

        // Кнопки сканера/добавления/перемещения — в меню тулбара (⋮)
        supportActionBar?.setDisplayShowHomeEnabled(true)

        loadConnection()
    }

    /** Меню дашборда: Подключение / Сканер / Добавить / Перемещение */
    override fun onCreateOptionsMenu(menu: android.view.Menu): Boolean {
        menuInflater.inflate(R.menu.menu_dashboard, menu)
        MenuIcons.forceShowIcons(menu)
        return true
    }

    override fun onPrepareOptionsMenu(menu: android.view.Menu): Boolean {
        // у Narodmon-подключения сканер топиков бессмыслен
        menu.findItem(R.id.action_scan)?.isVisible = loadedConnection?.narodmon != true
        menu.findItem(R.id.action_move)?.setIcon(
            if (widgetAdapter.moveMode) R.drawable.ic_check else R.drawable.ic_move
        )
        // Звёздочка-фильтр «только избранное» — только у Народмона: избранное
        // живёт на аккаунте платформы (userFavorites / fav в sensorsNearby)
        menu.findItem(R.id.action_favorites)?.apply {
            val nm = loadedConnection?.narodmon == true
            isVisible = nm
            if (nm) {
                setIcon(if (widgetAdapter.favoritesOnly) R.drawable.ic_star else R.drawable.ic_star_outline)
                setTitle(if (widgetAdapter.favoritesOnly) R.string.favorites_show_all
                         else R.string.favorites_filter)
            }
        }
        // в режиме блокировки правки запрещены: перемещение и добавление скрыты,
        // а пункт меню предлагает снять блокировку
        menu.findItem(R.id.action_move)?.isVisible = !widgetAdapter.locked
        menu.findItem(R.id.action_add)?.isVisible = !widgetAdapter.locked
        // Блокировка — видимая иконка всегда слева от ⋮, она же индикатор
        // режима: закрытый замок в акцентном цвете = правки запрещены,
        // открытый нейтральный = дашборд редактируется.
        // Цвет берём через MaterialColors: theme.resolveAttribute для ?attr/
        // ссылок возвращает ID ресурса, а не цвет — setTint таким значением
        // даёт альфа-канал 0 и иконка становится полностью прозрачной
        menu.findItem(R.id.action_lock)?.apply {
            val lockedNow = widgetAdapter.locked
            setIcon(if (lockedNow) R.drawable.ic_lock else R.drawable.ic_lock_open)
            setTitle(if (lockedNow) R.string.unlock_mode else R.string.lock_mode)
            val attr = if (lockedNow) com.google.android.material.R.attr.colorPrimary
                       else androidx.appcompat.R.attr.colorControlNormal
            val color = com.google.android.material.color.MaterialColors.getColor(
                this@DashboardActivity, attr, 0xFF888888.toInt())
            icon?.mutate()?.setTint(color)
        }
        return super.onPrepareOptionsMenu(menu)
    }

    override fun onOptionsItemSelected(item: android.view.MenuItem): Boolean {
        when (item.itemId) {
            android.R.id.home -> { finish(); return true }
            R.id.action_scan -> { showScanner(); return true }
            R.id.action_add -> { addPanel(); return true }
            R.id.action_move -> { toggleMoveMode(); return true }
            R.id.action_lock -> { toggleLockMode(); return true }
            R.id.action_favorites -> { toggleFavoritesFilter(); return true }
        }
        return super.onOptionsItemSelected(item)
    }

    /** Фильтр «только избранное»: состояние переживает перезапуск (prefs dashboard) */
    private fun toggleFavoritesFilter() {
        widgetAdapter.favoritesOnly = !widgetAdapter.favoritesOnly
        getSharedPreferences("dashboard", MODE_PRIVATE).edit()
            .putBoolean("favorites_only", widgetAdapter.favoritesOnly).apply()
        updateEmptyView()
        invalidateOptionsMenu()
    }

    /**
     * Подпись пустого экрана: панелей нет вовсе — или они есть, но фильтр
     * «только избранное» скрыл все карточки (иначе экран выглядел бы
     * «пустым без объяснений»).
     */
    private fun updateEmptyView() {
        val all = widgetAdapter.allPanels()
        val shown = widgetAdapter.itemCount
        binding.tvEmpty.text = getString(
            if (all.isEmpty()) R.string.panel_list_empty else R.string.favorites_empty
        )
        binding.tvEmpty.visibility = if (shown == 0) View.VISIBLE else View.GONE
    }

    /**
     * Звёздочка карточки Народмона: избранное хранится НА ПЛАТФОРМЕ, а
     * userFavorites заменяет список ЦЕЛИКОМ — поэтому отправляем все id,
     * помеченные у нас. До сохранения locally: UI реагирует сразу, при
     * ошибке платформы откатываем и показываем причину.
     */
    private fun toggleFavorite(panel: Panel) {
        val conn = loadedConnection ?: return
        if (!conn.narodmon) return
        val newValue = !panel.favorite
        widgetAdapter.updatePanelMeta(panel.copy(favorite = newValue))
        // Полный список избранных id после переключения: только narodmon-панели,
        // иначе числовой MQTT-топик («123») уехал бы на платформу как id датчика
        val ids = widgetAdapter.allPanels()
            .filter { it.favorite && it.source == "narodmon" }
            .mapNotNull { p -> p.topicSubscribe.toIntOrNull() }
        lifecycleScope.launch {
            repository.updatePanel(panel.copy(favorite = newValue))
            try {
                NarodmonApi.saveFavoriteSensorIds(applicationContext, conn.apiKey, ids)
                updateEmptyView()
                Toast.makeText(this@DashboardActivity, R.string.favorites_saved, Toast.LENGTH_SHORT).show()
            } catch (e: Exception) {
                // откат локального изменения: на платформе оно не сохранилось
                widgetAdapter.updatePanelMeta(panel)
                repository.updatePanel(panel)
                updateEmptyView()
                Toast.makeText(this@DashboardActivity,
                    getString(R.string.favorites_save_failed,
                        e.message ?: e.javaClass.simpleName), Toast.LENGTH_LONG).show()
            }
        }
    }

    /** Блокировка дашборда: карточки только показывают данные — без меню,
     *  ручек, времени обновления и перемещения, плюс плотная раскладка
     *  (без полей между карточками). Защита от случайных правок.
     *  Состояние сохраняется в prefs и переживает перезапуск. */
    private fun toggleLockMode() {
        widgetAdapter.locked = !widgetAdapter.locked
        getSharedPreferences("dashboard", MODE_PRIVATE).edit()
            .putBoolean("locked", widgetAdapter.locked).apply()
        applyLockEdgePadding()
        if (widgetAdapter.locked) {
            // перемещение и блокировка несовместимы: выходим из режима
            if (widgetAdapter.moveMode) {
                widgetAdapter.moveMode = false
                lifecycleScope.launch { repository.savePanelOrder(widgetAdapter.snapshotOrder()) }
            }
            Toast.makeText(this, R.string.lock_mode_hint, Toast.LENGTH_LONG).show()
        } else {
            Toast.makeText(this, R.string.unlock_mode_hint, Toast.LENGTH_SHORT).show()
        }
        invalidateOptionsMenu()
        widgetAdapter.notifyDataSetChanged()
    }

    /** Крайние отступы сетки: в блокировке ужаты 8 → 4dp — больше места
     *  данным (поля МЕЖДУ карточками обнуляются в адаптере) */
    private fun applyLockEdgePadding() {
        val p = (if (widgetAdapter.locked) 4 else 8) * resources.displayMetrics.density
        binding.recyclerWidgets.setPadding(p.toInt(), p.toInt(), p.toInt(), p.toInt())
    }

    /** Включает/выключает режим перемещения карточек */
    private fun toggleMoveMode() {
        widgetAdapter.moveMode = !widgetAdapter.moveMode
        if (widgetAdapter.moveMode) {
            Toast.makeText(this, R.string.move_mode_hint, Toast.LENGTH_LONG).show()
        } else {
            // порядок мог меняться — сохраняем
            lifecycleScope.launch { repository.savePanelOrder(widgetAdapter.snapshotOrder()) }
        }
        invalidateOptionsMenu()
        // notifyItemRangeChanged — гарантирует onBind для всех видимых карточек
        widgetAdapter.notifyDataSetChanged()
    }

    /**
     * Строка сканера: либо тема целиком (payload не JSON), либо «датчик» внутри
     * JSON-темы (topic + jsonPath + последнее значение листа).
     */
    private data class ScanRow(
        val topic: String,
        val jsonPath: String, // пусто = весь payload
        val value: String
    ) {
        val key: String get() = if (jsonPath.isEmpty()) topic else "$topic::$jsonPath"
    }

    /**
     * Сканер топиков (как auto-create widgets в linear-mqtt-dashboard):
     * подписываемся на `#`, собираем приходящие темы, показываем список —
     * пользователь отмечает нужные, и для них создаём виджеты.
     * JSON-темы (village/meteo/meteostation и т.п.) раскрываются в отдельные
     * датчики-листья с готовым jsonPath — панель создаётся сразу рабочей.
     */
    private fun showScanner() {
        // Сканер подписывается на MQTT-`#` — у narodmon-подключения он скрыт
        if (useNarodmon()) return
        lifecycleScope.launch {
            val connection = repository.getConnection(connectionId)
            if (connection == null) {
                Toast.makeText(this@DashboardActivity, R.string.scan_need_connection, Toast.LENGTH_SHORT).show()
                return@launch
            }
            val panels = repository.getPanels(connectionId)
            val existingFilters = panels.flatMap { p ->
                // У мультиграфика темы подписок — в сериях
                if (p.type == WidgetType.MULTI_CHART) p.series.map { it.topic } + p.topicSubscribe
                else listOf(p.topicSubscribe)
            }.filter { it.isNotBlank() }
            // (topic, jsonPath) занятые панелями/сериями — такие листья не показываем
            val coveredPairs = panels.flatMap { p ->
                if (p.type == WidgetType.MULTI_CHART) {
                    p.series.filter { it.topic.isNotBlank() && it.jsonPath.isNotBlank() }
                        .map { "${it.topic}::${it.jsonPath.trim()}" }
                } else emptyList()
            }.toSet() + panels.filter { it.topicSubscribe.isNotBlank() && it.jsonPath.isNotBlank() }
                .map { "${it.topicSubscribe}::${it.jsonPath.trim()}" }

            startMqttScan(connection)

            fun buildRows(): List<ScanRow> =
                MqttService.topics.snapshot(connectionId).flatMap { obs ->
                    val leaves = if (TopicSuggestions.looksStructured(obs.lastPayload))
                        extractJsonLeaves(obs.lastPayload)
                    else emptyList()
                    if (leaves.isEmpty()) {
                        // Не-JSON (или JSON без скалярных листьев): тема целиком
                        if (MqttTopicFilter.coveredByAny(existingFilters, obs.topic)) emptyList()
                        else listOf(ScanRow(obs.topic, "", obs.lastPayload))
                    } else {
                        // JSON: только незакрытые листья-датчики
                        leaves.filter { "${obs.topic}::${it.path}" !in coveredPairs }
                            .map { ScanRow(obs.topic, it.path, it.value) }
                    }
                }

            val selected = sortedSetOf<String>()
            var rows: List<ScanRow> = emptyList()
            /** key -> чекбокс: добавляем только новые строки, иначе прокрутка
             *  улетала бы наверх каждую секунду и терялся отметок пользователя */
            val boxes = HashMap<String, android.widget.CheckBox>()
            /** key -> последняя известная строка. Лист может ВРЕМЕННО выпасть
             *  из rows (payload топика сменил форму JSON, топик замолчал), а
             *  чекбокс остаётся на экране с отметкой — создание виджетов
             *  резолвит выбор отсюда, иначе «Отметьте хотя бы один топик»
             *  выпадало при отмеченной строке (0.2.93) */
            val known = HashMap<String, ScanRow>()

            // Высота списка ограничена: без этого диалог растягивается на все
            // найденные датчики, и кнопки «Создать виджеты»/«Отмена» уходят за экран
            val scroll = object : android.widget.ScrollView(this@DashboardActivity) {
                override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                    val maxH = (resources.displayMetrics.heightPixels * 0.45f).toInt()
                    super.onMeasure(
                        widthMeasureSpec,
                        MeasureSpec.makeMeasureSpec(maxH, MeasureSpec.AT_MOST)
                    )
                }
            }
            val container = android.widget.LinearLayout(this@DashboardActivity).apply {
                orientation = android.widget.LinearLayout.VERTICAL
                setPadding(24, 0, 24, 0)
            }
            scroll.addView(container)

            val dialog = MaterialAlertDialogBuilder(this@DashboardActivity)
                .setTitle(R.string.scan_title)
                .setView(scroll)
                .setPositiveButton(R.string.scan_add, null)
                .setNegativeButton(R.string.cancel, null)
                .create()
            dialog.show()

            // «Все (N)» — выбрать все найденные / снять всё (toggle).
            // Ключ строки храним в tag чекбокса — иначе не отличить,
            // какой именно чекбокс соответствует какой строке.
            val selectAllButton = android.widget.Button(this@DashboardActivity).apply {
                textSize = 13f
                setTextColor(0xFF43A047.toInt())
                background = null
                setOnClickListener {
                    if (selected.size < rows.size) {
                        selected.clear()
                        selected.addAll(rows.map { it.key })
                    } else {
                        selected.clear()
                    }
                    boxes.values.forEach { cb ->
                        cb.isChecked = selected.contains(cb.tag as String)
                    }
                    updateScanTitle(dialog, rows.size, selected.size)
                }
            }
            val selectAllParams = android.widget.LinearLayout.LayoutParams(
                android.widget.LinearLayout.LayoutParams.WRAP_CONTENT,
                android.widget.LinearLayout.LayoutParams.WRAP_CONTENT
            )
            selectAllParams.gravity = android.view.Gravity.END
            container.addView(selectAllButton, selectAllParams)

            val header = android.widget.TextView(this@DashboardActivity).apply {
                textSize = 13f
                setPadding(0, 12, 0, 8)
                visibility = View.GONE
            }
            container.addView(header)

            fun rowText(row: ScanRow): String =
                if (row.jsonPath.isEmpty()) row.topic + "\n" + row.value.take(60)
                else row.topic + "\n" + row.jsonPath + " = " + row.value.take(40)

            fun rebuild() {
                rows = buildRows()
                rows.forEach { known[it.key] = it }
                rows.filter { !boxes.containsKey(it.key) }.forEach { row ->
                    val cb = android.widget.CheckBox(this@DashboardActivity).apply {
                        text = rowText(row)
                        textSize = 13f
                        isChecked = selected.contains(row.key)
                        setOnCheckedChangeListener { _, checked ->
                            if (checked) selected.add(row.key) else selected.remove(row.key)
                            updateScanTitle(dialog, rows.size, selected.size)
                        }
                    }
                    cb.tag = row.key
                    boxes[row.key] = cb
                    container.addView(cb)
                }
                // Свежее значение под последними строками, без пересборки раскладки
                rows.takeLast(40).forEach { row ->
                    boxes[row.key]?.text = rowText(row)
                }
                header.text = if (rows.isEmpty()) getString(R.string.scan_empty)
                else getString(R.string.scan_found, rows.size)
                selectAllButton.text = getString(R.string.scan_all, rows.size)
                updateScanTitle(dialog, rows.size, selected.size)
            }
            rebuild()

            val timer = java.util.Timer()
            timer.scheduleAtFixedRate(object : java.util.TimerTask() {
                override fun run() {
                    if (!dialog.isShowing) { cancel(); return }
                    runOnUiThread { if (dialog.isShowing) rebuild() }
                }
            }, 1000, 1000)
            dialog.setOnDismissListener {
                timer.cancel()
                stopMqttScan()
            }
            dialog.getButton(android.content.DialogInterface.BUTTON_POSITIVE)?.setOnClickListener {
                // по отметкам пользователя, а не по пересечению с текущим rows:
                // отмеченный лист мог временно выпасть из списка (форма payload
                // сменилась) — виджет создаём по последним известным данным
                val chosen = selected.mapNotNull { known[it] }
                if (chosen.isEmpty()) {
                    Toast.makeText(this@DashboardActivity, R.string.scan_none_picked, Toast.LENGTH_SHORT).show()
                    return@setOnClickListener
                }
                lifecycleScope.launch {
                    chosen.forEach { row ->
                        val panel = if (row.jsonPath.isEmpty())
                            TopicSuggestions.suggest(row.topic, row.value)
                        else
                            TopicSuggestions.suggestJson(row.topic, row.jsonPath, row.value)
                        repository.addPanel(panel.copy(connectionId = connectionId))
                    }
                    Toast.makeText(
                        this@DashboardActivity,
                        getString(R.string.scan_added, chosen.size),
                        Toast.LENGTH_SHORT
                    ).show()
                    reloadPanels()
                }
                dialog.dismiss()
            }
        }
    }

    /** Заголовок и подпись кнопки с количеством — иначе непонятно, что сохранять */
    private fun updateScanTitle(
        dialog: androidx.appcompat.app.AlertDialog,
        found: Int,
        picked: Int
    ) {
        dialog.setTitle(getString(R.string.scan_found, found))
        dialog.getButton(android.content.DialogInterface.BUTTON_POSITIVE)?.text =
            getString(R.string.scan_add, picked)
    }

    private fun loadConnection() {
        lifecycleScope.launch {
            val connection = repository.getConnection(connectionId)
            if (connection == null) {
                Toast.makeText(this@DashboardActivity, R.string.unknown_connection, Toast.LENGTH_SHORT).show()
                finish()
                return@launch
            }
            loadedConnection = connection

            // Версия — в одной строке с именем (subtitle под названием был слишком низко)
            supportActionBar?.title = connection.name
            supportActionBar?.subtitle = null

            val panels = repository.getPanels(connectionId)
            // Фильтр «только избранное» переживает перезапуск, но имеет смысл
            // только у Народмона: у MQTT-подключения его снимаем, иначе
            // звёздочка, включённая в одном подключении, спрятала бы ВСЕ
            // карточки другого (избранного там взять неоткуда)
            widgetAdapter.favoritesOnly = getSharedPreferences("dashboard", MODE_PRIVATE)
                .getBoolean("favorites_only", false) && connection.narodmon
            widgetAdapter.submitFresh(panels)
            // Мгновенный показ последних значений и графиков из runtime-кэша
            val cached = repository.loadRuntimeValues(connectionId)
            widgetAdapter.applyCached(cached)
            // Кэш сообщений сервиса перекрывает кэш значений: он свежее и
            // спасает редкие retained-топики (wanip), для которых runtime-кэш
            // пуст, потому что значение как-то раз не дошло до адаптера
            applyServiceReplay()
            updateEmptyView()

            // Графики Народмона: подтянуть историю за сутки (пачками, с паузами
            // из-за лимита платформы), live-точки допишутся поверх
            if (connection.narodmon) loadNarodmonChartHistory(panels)
            else if (connection.grafanaEnabled()) loadGrafanaChartHistory(panels)
            // Демо-графики: пересеять синтетическую историю под выбранный период,
            // чтобы чипы час/день/нед/мес/год работали без Народмона и Grafana
            seedDemoChartHistory(panels)
            // чипы периодов видны на всех графиках этого подключения
            widgetAdapter.grafanaConnectionIds =
                if (connection.grafanaEnabled()) setOf(connection.id) else emptySet()

            // У narodmon-подключения сканер топиков бессмыслен — прячем пункт меню
            invalidateOptionsMenu()

            // Автоподключение при входе на экран:
            // переподключаемся, если нет соединения ИЛИ соединение к другому подключению
            if (panels.isNotEmpty() &&
                (svcState() != ConnectionState.CONNECTED || svcConnId() != connectionId)) {
                connectService(connection, panels)
            }
        }
    }

    private fun toggleConnection() {
        lifecycleScope.launch {
            if (svcState() == ConnectionState.CONNECTED) {
                userDisconnected = true
                disconnectService()
                return@launch
            }
            userDisconnected = false
            ensureConnected()
        }
    }

    /**
     * Подключение этого подключения, если оно не установлено (или висит сокет
     * к другому). Используется при входе на экран, возврате с других экранов,
     * тапе по строке статуса и после правки панелей, когда сервис был offline.
     */
    private fun ensureConnected() {
        lifecycleScope.launch {
            val connection = repository.getConnection(connectionId) ?: return@launch
            loadedConnection = connection
            val panels = repository.getPanels(connectionId)
            if (panels.isEmpty()) return@launch
            if (svcState() == ConnectionState.CONNECTING) return@launch
            if (svcState() == ConnectionState.CONNECTED && svcConnId() == connectionId) return@launch
            userDisconnected = false
            connectService(connection, panels)
        }
    }

    private fun editPanel(panel: Panel) {
        val root = LayoutInflater.from(this)
            .inflate(R.layout.dialog_panel, null)

        root.findViewById<EditText>(R.id.et_name).setText(panel.name)
        root.findViewById<EditText>(R.id.et_topic_sub).setText(panel.topicSubscribe)
        root.findViewById<EditText>(R.id.et_json_path).setText(panel.jsonPath)
        root.findViewById<EditText>(R.id.et_topic_pub).setText(panel.topicPublish)
        root.findViewById<EditText>(R.id.et_topic_sensor).setText(panel.topicSubscribe)
        root.findViewById<EditText>(R.id.et_qos).setText(panel.qos.toString())
        root.findViewById<EditText>(R.id.et_unit).setText(panel.unitSuffix)
        setupTypePicker(root, panel.type)
        setupSpanPicker(root, Span.fromSpanCount(panel.span))
        root.findViewById<EditText>(R.id.et_min).setText(panel.sliderMin.toString())
        root.findViewById<EditText>(R.id.et_max).setText(panel.sliderMax.toString())
        root.findViewById<EditText>(R.id.et_step).setText(
            if (panel.sliderStep > 0) panel.sliderStep.toString() else ""
        )
        root.findViewById<android.widget.CheckBox>(R.id.cb_slider_vertical).isChecked = panel.sliderVertical
        root.findViewById<EditText>(R.id.et_on).setText(panel.onPayload)
        root.findViewById<EditText>(R.id.et_off).setText(panel.offPayload)
        root.findViewById<EditText>(R.id.et_payload).setText(panel.buttonPayload)
        root.findViewById<EditText>(R.id.et_release_payload).setText(panel.releasePayload)
        root.findViewById<EditText>(R.id.et_repeat_interval).setText(
            if (panel.repeatIntervalMs > 0) panel.repeatIntervalMs.toString() else ""
        )
        root.findViewById<EditText>(R.id.et_points).setText(panel.chartPoints.toString())
        root.findViewById<EditText>(R.id.et_factor).setText(
            if (panel.factor != 1.0) panel.factor.toString() else ""
        )
        root.findViewById<EditText>(R.id.et_decimals).setText(panel.decimals?.toString() ?: "")
        root.findViewById<android.widget.CheckBox>(R.id.cb_retained).isChecked = panel.retained
        setupChartOptions(root, panel.chartColor, panel.chartShowScale)
        setupMultiChart(root, panel)
        setupSensorPicker(root)
        setupUnitPresets(root)
        setupColorRange(root, panel)
        setupHistoryPeriod(root, panel)
        root.findViewById<com.google.android.material.checkbox.MaterialCheckBox>(R.id.cb_show_time)
            .isChecked = panel.showTime == true
        showTypeSections(root, panel.type)

        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.edit_panel)
            .setView(root)
            .setPositiveButton(R.string.save) { _, _ ->
                val updated = readPanelForm(root, panel)
                    .copy(id = panel.id, connectionId = panel.connectionId)
                if (updated.type == WidgetType.MULTI_CHART && updated.series.isEmpty()) {
                    Toast.makeText(this,
                        if (updated.source == "narodmon") R.string.multi_need_sensor else R.string.multi_need_series,
                        Toast.LENGTH_SHORT).show()
                    return@setPositiveButton
                }
                lifecycleScope.launch {
                    repository.updatePanel(updated)
                    reloadPanels()
                }
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
            .also { panelDialog = it }
    }

    private fun addPanel() {
        val root = LayoutInflater.from(this)
            .inflate(R.layout.dialog_panel, null)

        root.findViewById<EditText>(R.id.et_qos).setText("0")
        root.findViewById<EditText>(R.id.et_min).setText("0")
        root.findViewById<EditText>(R.id.et_max).setText("100")
        root.findViewById<EditText>(R.id.et_on).setText("1")
        root.findViewById<EditText>(R.id.et_off).setText("0")
        root.findViewById<EditText>(R.id.et_payload).setText("ON")
        root.findViewById<EditText>(R.id.et_points).setText("50")
        root.findViewById<EditText>(R.id.et_factor).setText("")
        root.findViewById<EditText>(R.id.et_decimals).setText("")
        setupTypePicker(root, WidgetType.VALUE)
        setupSpanPicker(root, Span.THIRD)
        setupChartOptions(root, DEFAULT_CHART_COLOR, true)
        setupSensorPicker(root)
        setupUnitPresets(root)
        // у новой панели динамический цвет включён сразу (как в IoT MQTT Panel):
        // синий минимум → зелёная середина → красный максимум
        setupColorRange(root, Panel(
            connectionId = connectionId,
            colorMin = "#2196F3", colorMid = "#4CAF50", colorMax = "#F44336"
        ))
        setupHistoryPeriod(root, panel = Panel(connectionId = connectionId))
        root.findViewById<com.google.android.material.checkbox.MaterialCheckBox>(R.id.cb_show_time)
            .isChecked = true
        showTypeSections(root, WidgetType.VALUE)

        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.add_panel)
            .setView(root)
            .setPositiveButton(R.string.save) { _, _ ->
                val newPanel = readPanelForm(root, Panel(connectionId = connectionId))
                    .copy(connectionId = connectionId)
                if (newPanel.type == WidgetType.MULTI_CHART && newPanel.series.isEmpty()) {
                    Toast.makeText(this,
                        if (newPanel.source == "narodmon") R.string.multi_need_sensor else R.string.multi_need_series,
                        Toast.LENGTH_SHORT).show()
                    return@setPositiveButton
                }
                lifecycleScope.launch {
                    repository.addPanel(newPanel)
                    reloadPanels()
                }
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
            .also { panelDialog = it }
    }

    /**
     * У narodmon-подключения вместо поля темы — «Выбрать датчик»:
     * sensorsNearby?my=1&pub=1 показывает свои датчики списком.
     */
    private fun setupSensorPicker(root: View) {
        val etSensor = root.findViewById<EditText>(R.id.et_topic_sensor)
        etSensor.setOnClickListener { pickSensor(root, etSensor) }
        root.findViewById<View>(R.id.btn_pick_sensor).setOnClickListener { pickSensor(root, etSensor) }
        root.findViewById<View>(R.id.btn_add_all_sensors).setOnClickListener { addAllNarodmonSensors(root) }
    }

    /** Список датчиков аккаунта: (когда загружен, список) — см. loadSensors */
    private var sensorCache: Pair<Long, List<NarodmonApi.NmSensor>>? = null

    /**
     * Датчики аккаунта для выбора. Платформа считает лимит (3 запроса/мин) и на
     * sensorsNearby, поэтому в рамках редактора список держим в кэше пару минут:
     * иначе третья-четвёртая линия мультиграфика упиралась в лимит.
     */
    private suspend fun loadSensors(): Result<List<NarodmonApi.NmSensor>> {
        val connection = loadedConnection
            ?: return Result.failure(IllegalStateException(getString(R.string.sensor_none)))
        sensorCache?.let { (at, list) ->
            if (System.currentTimeMillis() - at < 2 * 60_000L && list.isNotEmpty()) {
                return Result.success(list)
            }
        }
        // Свои датчики требуют userLogon: логинимся здесь, а не только в сервисе —
        // иначе до добавления первой панели авторизация не происходит вовсе
        val result = runCatching {
            NarodmonApi.ensureLogon(applicationContext, connection.apiKey, connection.username, connection.password)
            NarodmonApi.sensorsNearby(applicationContext, connection.apiKey)
        }
        result.getOrNull()?.takeIf { it.isNotEmpty() }?.let {
            sensorCache = System.currentTimeMillis() to it
        }
        return result
    }

    /** Строка списка датчиков: «#id имя = значение» */
    private fun sensorListLabels(sensors: List<NarodmonApi.NmSensor>): Array<String> = sensors.map { s ->
        val value = s.value?.let { " = ${NarodmonApi.fmt(it)}" } ?: ""
        "#${s.id} ${s.name}$value"
    }.toTypedArray()

    private fun pickSensor(root: View, etSensor: EditText) {
        if (loadedConnection == null) return
        Toast.makeText(this, R.string.sensor_loading, Toast.LENGTH_SHORT).show()
        lifecycleScope.launch {
            val result = loadSensors()
            val sensors = result.getOrElse { emptyList() }
            if (sensors.isEmpty()) {
                // показываем причину платформы («Авторизуйтесь», лимит и т.п.), не просто «пусто»
                val err = result.exceptionOrNull()?.message
                val msg = err?.takeIf { it.isNotBlank() }
                    ?: getString(R.string.sensor_none)
                Toast.makeText(this@DashboardActivity, msg, Toast.LENGTH_LONG).show()
                return@launch
            }
            MaterialAlertDialogBuilder(this@DashboardActivity)
                .setTitle(R.string.sensor_picker_title)
                .setItems(sensorListLabels(sensors)) { _, which ->
                    val sensor = sensors[which]
                    etSensor.setText(sensor.id.toString())
                    // пустое название панели берём от датчика
                    val etName = root.findViewById<EditText>(R.id.et_name)
                    if (etName.text.isNullOrBlank()) etName.setText(sensor.name.ifBlank { "#${sensor.id}" })
                }
                .setNegativeButton(R.string.cancel, null)
                .show()
        }
    }

    /**
     * Тип панели выбирается из списка, а не вводом текста: ручная ошибка в
     * подписи silently превращала панель в «Значение». Стрелка в поле
     * (drawableEnd в dialog_panel.xml) подсказывает, что здесь есть выбор.
     */
    private fun setupTypePicker(root: View, selected: WidgetType) {
        val etType = root.findViewById<EditText>(R.id.et_type)
        val labels = WidgetType.entries.map { it.label }.toTypedArray()
        fun set(type: WidgetType) {
            etType.setText(type.label)
            etType.tag = type
            showTypeSections(root, type)
        }
        set(selected)
        etType.setOnClickListener {
            MaterialAlertDialogBuilder(this)
                .setTitle(R.string.panel_type)
                .setSingleChoiceItems(labels, WidgetType.entries.indexOf(currentType(etType))) { d, which ->
                    set(WidgetType.entries[which])
                    d.dismiss()
                }
                .setNegativeButton(R.string.cancel, null)
                .show()
        }
    }

    private fun currentType(etType: EditText): WidgetType =
        etType.tag as? WidgetType ?: WidgetType.fromLabel(etType.text.toString())

    /** Ширина карточки выбирается из списка (в 6-колоночной сетке: 6/3/2) */
    private fun setupSpanPicker(root: View, selected: Span) {
        val etSpan = root.findViewById<EditText>(R.id.et_span)
        val labels = Span.entries.map { it.label }.toTypedArray()
        fun set(span: Span) {
            etSpan.setText(span.label)
            etSpan.tag = span
        }
        set(selected)
        etSpan.setOnClickListener {
            MaterialAlertDialogBuilder(this)
                .setTitle(R.string.field_span)
                .setSingleChoiceItems(labels, Span.entries.indexOf(currentSpan(etSpan))) { d, which ->
                    set(Span.entries[which])
                    d.dismiss()
                }
                .setNegativeButton(R.string.cancel, null)
                .show()
        }
    }

    private fun currentSpan(etSpan: EditText): Span =
        etSpan.tag as? Span ?: Span.fromSpanCount(2)

    /** Показываем только те параметры, что относятся к выбранному типу */
    /**
     * Быстрый выбор единиц с иконками: тап по чипсу подставляет суффикс
     * в поле «Единицы измерения». Термометр/влажность/заряд/напряжение/
     * ватт/ток/давление.
     */
    private fun setupUnitPresets(root: View) {
        val presets = listOf(
            "🌡 °C",
            "💧 %",
            "🔋 %",
            "⚡ V",
            "⚡ W",
            "⚡ A",
            "🌀 mmHg"
        )
        val row = root.findViewById<LinearLayout>(R.id.unit_presets_row)
        val etUnit = root.findViewById<EditText>(R.id.et_unit)
        val d = resources.displayMetrics.density
        presets.forEach { preset ->
            val chip = TextView(this).apply {
                text = preset
                textSize = 13f
                setPadding((12 * d).toInt(), (5 * d).toInt(), (12 * d).toInt(), (5 * d).toInt())
                background = android.graphics.drawable.GradientDrawable().apply {
                    shape = android.graphics.drawable.GradientDrawable.RECTANGLE
                    cornerRadius = 16 * d
                    setColor(0x22888888)
                }
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { marginEnd = (6 * d).toInt() }
            }
            chip.setOnClickListener { etUnit.setText(preset) }
            row.addView(chip)
        }
    }

    /**
     * Динамический цвет значения: три кружка (мин/середина/макс).
     * Тап — выбор цвета из палитры или hex; «Сбросить цвета» выключает.
     * Пустые цвета = динамический цвет выключен (рисуется серым).
     */
    private fun setupColorRange(root: View, panel: Panel) {
        val current = listOf(panel.colorMin, panel.colorMid, panel.colorMax)
        val placeholders = listOf("#2196F3", "#4CAF50", "#F44336")
        val ids = listOf(R.id.dot_color_min, R.id.dot_color_mid, R.id.dot_color_max)
        ids.forEachIndexed { i, id ->
            val dot = root.findViewById<View>(id)
            paintColorDot(dot, current[i], placeholders[i])
            dot.setOnClickListener {
                pickColorDialog(dot.tag as? String ?: placeholders[i]) { hex ->
                    paintColorDot(dot, hex, placeholders[i])
                }
            }
        }
        root.findViewById<View>(R.id.btn_color_clear).setOnClickListener {
            ids.forEachIndexed { i, id -> paintColorDot(root.findViewById(id), "", placeholders[i]) }
        }
    }

    private fun paintColorDot(dot: View, hex: String, placeholder: String) {
        val effective = hex.ifBlank { placeholder }
        dot.tag = hex
        dot.background = makeColorDot(if (hex.isBlank()) "#9E9E9E" else effective)
    }

    /** Выбор цвета: палитра 12 цветов + ручной ввод hex; пустой результат — выключить */
    private fun pickColorDialog(current: String, onPicked: (String) -> Unit) {
        val d = resources.displayMetrics.density
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding((24 * d).toInt(), (8 * d).toInt(), (24 * d).toInt(), 0)
        }
        val etHex = EditText(this).apply {
            hint = "#RRGGBB"
            setText(current)
            inputType = android.text.InputType.TYPE_CLASS_TEXT
            textSize = 14f
        }
        container.addView(etHex)
        val paletteRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        CHART_PALETTE.forEach { hex ->
            val size = (32 * d).toInt()
            val gap = (4 * d).toInt()
            val dot = View(this)
            dot.layoutParams = LinearLayout.LayoutParams(size, size).apply { setMargins(gap, gap, gap, gap) }
            dot.background = makeColorDot(hex)
            dot.contentDescription = hex
            dot.setOnClickListener { etHex.setText(hex) }
            paletteRow.addView(dot)
        }
        container.addView(paletteRow)

        val dialog = MaterialAlertDialogBuilder(this)
            .setTitle(R.string.color_range_title)
            .setView(container)
            .setPositiveButton(R.string.save, null)
            .setNeutralButton(R.string.color_range_clear) { _, _ -> onPicked("") }
            .setNegativeButton(R.string.cancel, null)
            .create()

        dialog.setOnShowListener {
            dialog.getButton(android.content.DialogInterface.BUTTON_POSITIVE).setOnClickListener {
                val hex = etHex.text.toString().trim()
                val parsed = if (hex.isBlank()) "" else ColorRange.parse(hex)?.let {
                    String.format("#%06X", it and 0xFFFFFF)
                }
                if (hex.isBlank() || parsed != null) {
                    onPicked(parsed ?: "")
                    dialog.dismiss()
                } else {
                    etHex.error = getString(R.string.color_range_title)
                }
            }
        }
        dialog.show()
    }

    private fun dotTag(root: View, id: Int): String =
        root.findViewById<View>(id).tag as? String ?: ""

    /** Единица загрузки истории Народмона: одиночный график или одна серия
     *  мультиграфика — по запросу на датчик (лимит платформы ≈3 запроса/мин) */
    private class NmHistoryUnit(val panel: Panel, val seriesIndex: Int, val sensorId: Int) {
        /** одиночный график — серия -1 */
        val isSingle: Boolean get() = seriesIndex < 0
        /** ключ runtime-кэша (у мультиграфика история лежит по сериям) */
        val key: String get() = if (isSingle) "${panel.id}" else "${panel.id}:$seriesIndex"
    }

    /**
     * Истории графиков Народмона: одиночные графики и линии мультиграфиков —
     * по запросу sensorsHistory на датчик с троттлингом из-за лимита платформы
     * (≈3 запроса/мин): минутный опрос значений идёт всегда (1 запрос/мин),
     * история — не чаще 2 запросов/мин (пауза 30 с). Обновление не чаще раза
     * в 30 минут (время — в runtime-кэше).
     *
     * Порядок: сначала карточки, видимые на экране (линии мультиграфика — по
     * порядку), затем остальные. Пустой ответ (лимит/сбой) наращивает паузу;
     * если часть единиц осталась пустой, а часть получила данные — не
     * глобальный лимит, делается один повторный проход по пустым.
     */
    private fun loadNarodmonChartHistory(panels: List<Panel>) {
        if (historyLoading) return
        val connection = loadedConnection ?: return
        val units = panels.filter { it.source == "narodmon" }.flatMap { panel ->
            when (panel.type) {
                WidgetType.CHART ->
                    listOfNotNull(panel.topicSubscribe.trim().toIntOrNull()
                        ?.let { NmHistoryUnit(panel, -1, it) })
                WidgetType.MULTI_CHART ->
                    panel.series.mapIndexedNotNull { i, s ->
                        s.topic.trim().toIntOrNull()?.let { NmHistoryUnit(panel, i, it) }
                    }
                else -> emptyList()
            }
        }
        if (units.isEmpty()) return
        historyLoading = true
        lifecycleScope.launch {
            try {
                delay(3_000)      // не стартовать в один такт с опросом значений/логином
                // Пакет истории занимает слоты лимита платформы (3 запроса/мин):
                // на это время минутный опрос уступает их — иначе линии графика
                // приходили бы по одной с шагом в минуту
                pauseNarodmonPolling(if (units.size > NarodmonBatchPacer.LIMIT) 15_000L else 8_000L)
                val sent = mutableListOf<Long>()
                var loadedNow = false // хоть один реальный успех в этом проходе

                /** Дождаться свободного слота лимита платформы и записать запрос */
                suspend fun awaitSlot() {
                    while (true) {
                        val now = System.currentTimeMillis()
                        NarodmonBatchPacer.trim(sent, now)
                        val wait = NarodmonBatchPacer.delayFor(sent, now)
                        if (wait <= 0L) break
                        delay(wait)
                    }
                    sent += System.currentTimeMillis()
                }

                suspend fun fetchUnit(unit: NmHistoryUnit): Boolean {
                    val period = unit.panel.historyPeriod ?: "day"
                    val rt = repository.loadRuntimeValues(connectionId)[unit.key]
                    val fresh = System.currentTimeMillis() - (rt?.fetchedAt ?: 0L) < 30 * 60_000L
                    if (fresh && rt?.history?.isNotEmpty() == true && rt?.period == period) return true

                    awaitSlot()
                    val points = runCatching {
                        NarodmonApi.sensorsHistory(applicationContext, connection.apiKey, unit.sensorId, period)
                    }.getOrElse { emptyList() }
                    if (points.isEmpty()) return false
                    loadedNow = true

                    val step = points.map { ChartView.TimePoint(it.t, it.v) }
                    withContext(Dispatchers.Main) {
                        if (unit.isSingle) widgetAdapter.prependHistory(unit.panel.id, step)
                        else widgetAdapter.prependMultiHistory(unit.panel.id, unit.seriesIndex, step)
                    }
                    // запомнить время и период: смена периода вызывает перезагрузку
                    val all = repository.loadRuntimeValues(connectionId).toMutableMap()
                    all[unit.key] = if (unit.isSingle) {
                        (all[unit.key] ?: AppRepository.RuntimeValue()).copy(
                            fetchedAt = System.currentTimeMillis(),
                            period = period
                        )
                    } else {
                        // историю линии пишем сразу: троттлинг «раз в 30 минут»
                        // работает для каждой линии мультиграфика отдельно
                        AppRepository.RuntimeValue(
                            last = points.lastOrNull()?.v?.toString() ?: "",
                            time = points.lastOrNull()?.t ?: 0L,
                            history = points.map { listOf(it.t.toDouble(), it.v.toDouble()) },
                            fetchedAt = System.currentTimeMillis(),
                            period = period
                        )
                    }
                    repository.saveRuntimeValues(connectionId, all)
                    return true
                }

                // Видимые карточки — первыми (sortedBy устойчив: линии одной
                // карточки сохраняют порядок)
                val visible = buildSet {
                    (binding.recyclerWidgets.layoutManager
                        as? androidx.recyclerview.widget.GridLayoutManager)?.let { lm ->
                        for (pos in lm.findFirstVisibleItemPosition()..lm.findLastVisibleItemPosition()) add(pos)
                    }
                }
                val ordered = units.sortedBy {
                    val pos = widgetAdapter.adapterPositionOf(it.panel.id)
                    if (pos >= 0 && pos in visible) 0 else 1
                }

                val failed = mutableListOf<NmHistoryUnit>()
                for (unit in ordered) {
                    if (fetchUnit(unit)) continue
                    failed += unit
                }
                // Что-то загрузилось, а что-то нет — не глобальный лимит:
                // один повтор по пустым (слоты ждёт пейсер)
                if (loadedNow && failed.isNotEmpty()) {
                    for (unit in failed) fetchUnit(unit)
                }
            } finally {
                historyLoading = false
            }
        }
    }

    /**
     * Демо-графики: если истории ещё нет (или она за другой период) —
     * синтезировать кривую DemoHistory под текущий период панели.
     * Живые точки издателя дополняют кривую: последняя точка генератора
     * всегда «сейчас» со значением base, скачка на стыке нет.
     */
    private fun seedDemoChartHistory(panels: List<Panel>) {
        val chartPanels = panels.filter { it.demo &&
            (it.type == WidgetType.CHART || it.type == WidgetType.MULTI_CHART) }
        if (chartPanels.isEmpty()) return
        val now = System.currentTimeMillis()
        for (panel in chartPanels) {
            val period = panel.historyPeriod ?: "day"
            if (panel.type == WidgetType.MULTI_CHART) {
                // пересев при КАЖДОМ открытии дашборда: у демо нет настоящей
                // истории, и 2-3 живые точки издателя не должны его подменять.
                // База серии — её последнее живое значение (шов бесшовный)
                val existing = widgetAdapter.multiPointsOf(panel.id)
                widgetAdapter.clearMultiHistory(panel.id)
                val defaults = floatArrayOf(21.5f, 4.0f, 45f, 650f)
                panel.series.indices.forEach { i ->
                    val base = existing[i]?.lastOrNull()?.v
                        ?: defaults.getOrElse(i) { 21.5f }
                    val pts = ru.mqtt.panel.data.DemoHistory.points(
                        period, now, base, panel.id.toInt() + i)
                    widgetAdapter.prependMultiHistory(panel.id, i,
                        pts.map { ChartView.TimePoint(it.t, it.v) })
                }
            } else {
                // база — последнее живое значение (если уже пришло)
                val base = widgetAdapter.chartPointsOf(panel.id).lastOrNull()?.v
                    ?: panel.lastValue.toFloatOrNull()
                    ?: 21.5f
                val pts = ru.mqtt.panel.data.DemoHistory.points(
                    period, now, base, panel.id.toInt())
                widgetAdapter.replaceHistory(panel.id,
                    pts.map { ChartView.TimePoint(it.t, it.v) })
            }
        }
    }

    /** Перегенерировать демо-историю под новый период (переключение чипа) */
    private fun reloadDemoHistory(panel: Panel) {
        val now = System.currentTimeMillis()
        val period = panel.historyPeriod ?: "day"
        if (panel.type == WidgetType.MULTI_CHART) {
            val existing = widgetAdapter.multiPointsOf(panel.id)
            widgetAdapter.clearMultiHistory(panel.id)
            panel.series.indices.forEach { i ->
                val base = existing[i]?.lastOrNull()?.v ?: 21.5f
                val pts = ru.mqtt.panel.data.DemoHistory.points(
                    period, now, base, panel.id.toInt() + i)
                widgetAdapter.prependMultiHistory(panel.id, i,
                    pts.map { ChartView.TimePoint(it.t, it.v) })
            }
        } else {
            val base = widgetAdapter.chartPointsOf(panel.id).lastOrNull()?.v
                ?: panel.lastValue.toFloatOrNull()
                ?: 21.5f
            val pts = ru.mqtt.panel.data.DemoHistory.points(
                period, now, base, panel.id.toInt())
            widgetAdapter.replaceHistory(panel.id,
                pts.map { ChartView.TimePoint(it.t, it.v) })
        }
        refreshFullscreen(panel.id)
    }

    /**
     * Чип «1d/1w/1m/1y» на narodmon-графике: сохранить период панели,
     * сбросить кэш истории прежнего масштаба (иначе масштабы смешаются)
     * и перезагрузить историю карточки одним запросом.
     */
    private fun onChartPeriodChanged(panel: Panel, period: String) {
        if (panel.historyPeriod == period) return
        lifecycleScope.launch {
            val updated = panel.copy(historyPeriod = period)
            repository.updatePanel(updated)
            widgetAdapter.updatePanelMeta(updated)
            fullscreenChart?.setPeriod(period)
            // график НЕ очищаем заранее: при пустом результате за новый период
            // остаётся прежняя кривая (скачок на пустой экран = «скачет экран»);
            // старые точки замещаются только после успешной загрузки
            if (updated.demo) reloadDemoHistory(updated)
            else if (updated.source == "narodmon") reloadPanelHistory(updated)
            else reloadGrafanaHistory(updated)
        }
    }

    /** История одной карточки после смены периода: один запрос, ошибка — тостом */
    private fun reloadPanelHistory(panel: Panel) {
        val connection = loadedConnection ?: return
        val period = panel.historyPeriod ?: "day"
        if (panel.type == WidgetType.MULTI_CHART) {
            reloadMultiPanelHistory(panel, connection, period)
            return
        }
        val sensorId = panel.topicSubscribe.toIntOrNull() ?: return
        lifecycleScope.launch {
            val result = runCatching {
                NarodmonApi.sensorsHistory(applicationContext, connection.apiKey, sensorId, period)
            }
            val points = result.getOrNull().orEmpty()
            if (points.isEmpty()) {
                val why = result.exceptionOrNull()?.message?.take(160) ?: "нет данных"
                Toast.makeText(this@DashboardActivity,
                    getString(R.string.history_unavailable, why), Toast.LENGTH_LONG).show()
                return@launch
            }
            withContext(Dispatchers.Main) {
                // Замена, а не дописывание: при смене периода старая история
                // другого масштаба должна уйти целиком (см. WidgetAdapter.replaceHistory)
                widgetAdapter.replaceHistory(panel.id, points.map { ChartView.TimePoint(it.t, it.v) })
            }
            // runtime-кэш тоже замещается (copy перезаписывает history целиком) —
            // иначе при переоткрытии дашборда из кэша вернулась бы прежняя кривая
            val all = repository.loadRuntimeValues(connectionId).toMutableMap()
            all["${panel.id}"] = (all["${panel.id}"]
                ?: AppRepository.RuntimeValue()).copy(
                fetchedAt = System.currentTimeMillis(),
                period = period,
                history = points.map { listOf(it.t.toDouble(), it.v.toDouble()) }
            )
            repository.saveRuntimeValues(connectionId, all)
            refreshFullscreen(panel.id)
        }
    }

    /**
     * История мультиграфика Народмона после смены периода: по запросу на линию
     * с паузой 30 с (лимит платформы). Прежние линии убираем, только когда
     * пришла первая линия нового периода, — пустой ответ не оставляет график
     * пустым; остальные дорисовываются по мере загрузки.
     */
    private fun reloadMultiPanelHistory(panel: Panel, connection: MqttConnection, period: String) {
        val units = panel.series.mapIndexed { i, s -> i to s.topic.trim().toIntOrNull() }
            .mapNotNull { (i, id) -> id?.let { i to it } }
        if (units.isEmpty()) return
        lifecycleScope.launch {
            // пакет идёт сразу: линии появляются вместе, а не по одной раз в 30 с.
            // Минутный опрос на это время уступает слоты лимита платформы
            pauseNarodmonPolling(if (units.size > NarodmonBatchPacer.LIMIT) 15_000L else 8_000L)
            val sent = mutableListOf<Long>()
            var firstError: String? = null
            var replaced = false

            suspend fun fetch(seriesIndex: Int, sensorId: Int): Boolean {
                while (true) {
                    val now = System.currentTimeMillis()
                    NarodmonBatchPacer.trim(sent, now)
                    val wait = NarodmonBatchPacer.delayFor(sent, now)
                    if (wait <= 0L) break
                    delay(wait)
                }
                sent += System.currentTimeMillis()
                val result = runCatching {
                    NarodmonApi.sensorsHistory(applicationContext, connection.apiKey, sensorId, period)
                }
                val points = result.getOrNull().orEmpty()
                if (points.isEmpty()) {
                    if (firstError == null) {
                        firstError = result.exceptionOrNull()?.message?.take(160)
                    }
                    return false
                }
                val step = points.map { ChartView.TimePoint(it.t, it.v) }
                withContext(Dispatchers.Main) {
                    if (!replaced) {
                        widgetAdapter.clearMultiHistory(panel.id)
                        replaced = true
                    }
                    widgetAdapter.prependMultiHistory(panel.id, seriesIndex, step)
                    refreshFullscreen(panel.id)
                }
                val all = repository.loadRuntimeValues(connectionId).toMutableMap()
                all["${panel.id}:$seriesIndex"] = AppRepository.RuntimeValue(
                    last = points.lastOrNull()?.v?.toString() ?: "",
                    time = points.lastOrNull()?.t ?: 0L,
                    history = points.map { listOf(it.t.toDouble(), it.v.toDouble()) },
                    fetchedAt = System.currentTimeMillis(),
                    period = period
                )
                repository.saveRuntimeValues(connectionId, all)
                return true
            }

            val failed = units.filterNot { (i, id) -> fetch(i, id) }
            // часть линий не пришла (сбой/лимит) — один повтор, слоты ждёт пейсер
            if (replaced && failed.isNotEmpty()) {
                failed.forEach { (i, id) -> fetch(i, id) }
            }
            if (!replaced) {
                Toast.makeText(this@DashboardActivity,
                    getString(R.string.history_unavailable, firstError ?: "нет данных"), Toast.LENGTH_LONG).show()
            }
        }
    }

    // --- История из Grafana: живые точки остаются из MQTT, периоды 1d/1w/1m/1y
    // тянутся из InfluxDB через POST /api/ds/query (настройки: ⋮ → «Настройки Grafana») ---

    /** История Grafana при открытии дашборда: пачкой, троттлинг 30 мин на карточку */
    private fun loadGrafanaChartHistory(panels: List<Panel>) {
        if (grafanaHistoryLoading) return
        val settings = ru.mqtt.panel.data.GrafanaApi.settingsOf(loadedConnection ?: return)
        if (!settings.configured) return
        // история общая на подключение — сразу все графики
        val targets = panels.filter {
            it.type == WidgetType.CHART || it.type == WidgetType.MULTI_CHART
        }
        if (targets.isEmpty()) return
        grafanaHistoryLoading = true
        lifecycleScope.launch {
            try {
                val runtime = repository.loadRuntimeValues(connectionId)
                for (panel in targets) {
                    val period = panel.historyPeriod ?: "day"
                    val rt = runtime[panel.id.toString()]
                    val fresh = System.currentTimeMillis() - (rt?.fetchedAt ?: 0L) < 30 * 60_000L
                    val samePeriod = rt?.period == period
                    val hasHistory = if (panel.type == WidgetType.MULTI_CHART)
                        runtime.any { (k, v) ->
                            k.startsWith("${panel.id}:") && v.history.isNotEmpty()
                        }
                    else !rt?.history.isNullOrEmpty()
                    if (fresh && samePeriod && hasHistory) continue
                    fetchAndApplyGrafanaHistory(panel, loadedConnection ?: return@launch, replace = false)
                    delay(300L) // не долбим Grafana пачкой мгновенно
                }
            } finally {
                grafanaHistoryLoading = false
            }
        }
    }

    /**
     * История Grafana после смены периода чипом: один прогон без троттлинга,
     * ошибка — тостом. Возвращает текст ошибки или null при успехе.
     */
    private suspend fun fetchAndApplyGrafanaHistory(
        panel: Panel, conn: MqttConnection, replace: Boolean = false
    ): String? {
        val settings = ru.mqtt.panel.data.GrafanaApi.settingsOf(conn)
        val period = panel.historyPeriod ?: "day"
        // mapping общий на подключение — настраивается один раз в настройках подключения
        val measurement = conn.ghMeasurement ?: return null
        val field = conn.ghField ?: "value"
        val tag = conn.ghTagKey ?: "topic"
        var firstError: String? = null
        if (panel.type == WidgetType.MULTI_CHART) {
            // по серии на запрос: значение тега = тема серии
            val loaded = mutableListOf<Pair<Int, List<NarodmonApi.NmPoint>>>()
            val topics = panel.series.count { it.topic.isNotBlank() }
            panel.series.forEachIndexed { i, s ->
                if (s.topic.isBlank()) return@forEachIndexed
                runCatching {
                    ru.mqtt.panel.data.GrafanaApi.history(settings, measurement, field, tag, s.topic, period)
                }.onSuccess { pts ->
                    // Пустые серии не считаем загруженными: иначе при replace
                    // очистка истории превращала график в пустой экран
                    if (pts.isNotEmpty()) loaded.add(i to pts)
                    ImportLog.write(applicationContext,
                        "GRAFANA ${panel.name}[серия $i] ${s.topic} $measurement/$field $period → ${pts.size} точек")
                }.onFailure { e ->
                    if (firstError == null) firstError = e.message ?: e.javaClass.simpleName
                    ImportLog.write(applicationContext,
                        "GRAFANA ${panel.name}[серия $i] ${s.topic} → ${e.message}")
                }
                delay(300L)
            }
            ImportLog.write(applicationContext,
                "GRAFANA ${panel.name}: период $period, серий с данными ${loaded.size}/$topics")
            withContext(Dispatchers.Main) {
                // Очищаем прежнюю историю ТОЛЬКО когда есть чем заменить:
                // пустой ответ за новый период оставлял график без линий
                if (replace && loaded.isNotEmpty()) widgetAdapter.clearMultiHistory(panel.id)
                loaded.forEach { (i, pts) ->
                    widgetAdapter.prependMultiHistory(panel.id, i, pts.map { ChartView.TimePoint(it.t, it.v) })
                }
                refreshFullscreen(panel.id)
            }
            if (loaded.isNotEmpty()) {
                val all = repository.loadRuntimeValues(connectionId).toMutableMap()
                loaded.forEach { (i, pts) ->
                    all["${panel.id}:$i"] = AppRepository.RuntimeValue(
                        last = pts.lastOrNull()?.v?.toString() ?: "",
                        time = pts.lastOrNull()?.t ?: 0L,
                        history = pts.map { listOf(it.t.toDouble(), it.v.toDouble()) }
                    )
                }
                val meta = all[panel.id.toString()]
                all[panel.id.toString()] = (meta ?: AppRepository.RuntimeValue())
                    .copy(fetchedAt = System.currentTimeMillis(), period = period)
                repository.saveRuntimeValues(connectionId, all)
            }
            return firstError ?: if (loaded.isEmpty()) "нет данных" else null
        }
        // одиночный график: значение тега = тема подписки
        return try {
            val pts = ru.mqtt.panel.data.GrafanaApi.history(
                settings, measurement, field, tag, panel.topicSubscribe, period
            )
            ImportLog.write(applicationContext,
                "GRAFANA ${panel.name} ${measurement}/${field} ($tag=${panel.topicSubscribe}) период $period → ${pts.size} точек")
            if (pts.isEmpty()) return "нет данных"
            withContext(Dispatchers.Main) {
                // смена периода (replace) замещает историю целиком — prepend
                // при заполненном до cap кэше вытеснял бы старые точки нового
                // периода (тот же механизм, что у Народмона); пакетная загрузка
                // при открытии дашборда по-прежнему сливает с live-точками
                if (replace) widgetAdapter.replaceHistory(panel.id, pts.map { ChartView.TimePoint(it.t, it.v) })
                else widgetAdapter.prependHistory(panel.id, pts.map { ChartView.TimePoint(it.t, it.v) })
            }
            refreshFullscreen(panel.id)
            val all = repository.loadRuntimeValues(connectionId).toMutableMap()
            all[panel.id.toString()] = (all[panel.id.toString()] ?: AppRepository.RuntimeValue()).copy(
                fetchedAt = System.currentTimeMillis(),
                period = period,
                history = pts.map { listOf(it.t.toDouble(), it.v.toDouble()) }
            )
            repository.saveRuntimeValues(connectionId, all)
            null
        } catch (e: Exception) {
            ImportLog.write(applicationContext,
                "GRAFANA ${panel.name} ${panel.topicSubscribe} → ${e.message}")
            e.message ?: e.javaClass.simpleName
        }
    }

    /**
     * Под пальцем на карточке оказался интерактивный элемент (чип периода,
     * кнопка меню и т.п.)? Тогда одиночный тап принадлежит ему, а не
     * открытию полноэкранного графика.
     */
    private fun isControlUnder(card: View, x: Float, y: Float): Boolean {
        var v: View? = deepestChildAt(card, x, y)
        while (v != null && v !== card) {
            if (v.isClickable && v.visibility == View.VISIBLE) return true
            v = v.parent as? View
        }
        return false
    }

    private fun deepestChildAt(group: View, x: Float, y: Float): View? {
        if (group !is ViewGroup) return group
        for (i in group.childCount - 1 downTo 0) {
            val child = group.getChildAt(i)
            if (child.visibility != View.VISIBLE) continue
            if (x >= child.left && x < child.right && y >= child.top && y < child.bottom) {
                return deepestChildAt(child, x - child.left, y - child.top) ?: child
            }
        }
        return group
    }

    /**
     * Полноэкранный просмотр графика (двойной тап по карточке): точки — из
     * кэша адаптера, live обновляется через refreshFullscreen.
     */
    private fun openFullscreenChart(panel: Panel) {
        val isMulti = panel.type == WidgetType.MULTI_CHART
        val dlg = FullscreenChartDialog(
            this, panel,
            hasHistory = widgetAdapter.hasHistory(panel.id, isMulti),
            single = if (!isMulti) widgetAdapter.chartPointsOf(panel.id) else emptyList(),
            multi = if (isMulti) widgetAdapter.multiPointsOf(panel.id) else emptyMap(),
            // Панель берём из адаптера на момент тапа: после первого
            // переключения периода исходный объект устаревает, и возврат
            // на прежний период молча игнорировался (panel.historyPeriod == period).
            onPeriodSelected = { period ->
                onChartPeriodChanged(widgetAdapter.panelById(panel.id) ?: panel, period)
            }
        )
        dlg.setOnDismissListener { fullscreenChart = null }
        fullscreenChart = dlg
        dlg.show()
    }

    /** Обновить открытый полноэкранный график данными из адаптера */
    private fun refreshFullscreen(panelId: Long) {
        val dlg = fullscreenChart ?: return
        // Только своя карточка и только график: под тем же id могла оказаться
        // VALUE-панель — её точки в мультирежиме сносят серии диалога
        if (dlg.panelId != panelId) return
        val panel = widgetAdapter.panelById(panelId) ?: return
        if (panel.type != WidgetType.CHART && panel.type != WidgetType.MULTI_CHART) return
        val isMulti = panel.type == WidgetType.MULTI_CHART
        dlg.updateData(
            panel,
            widgetAdapter.lastSeriesIndexOf(panelId).takeIf { isMulti },
            if (!isMulti) widgetAdapter.chartPointsOf(panelId) else emptyList(),
            if (isMulti) widgetAdapter.multiPointsOf(panelId) else emptyMap()
        )
    }

    /** Чип периода на MQTT-графике с историей из Grafana */
    private fun reloadGrafanaHistory(panel: Panel) {
        val conn = loadedConnection ?: return
        if (!conn.grafanaEnabled()) {
            Toast.makeText(this, R.string.grafana_need_url, Toast.LENGTH_LONG).show()
            return
        }
        lifecycleScope.launch {
            val error = fetchAndApplyGrafanaHistory(panel, conn, replace = true)
            if (error != null) {
                Toast.makeText(this@DashboardActivity,
                    getString(R.string.history_unavailable, error.take(160)), Toast.LENGTH_LONG).show()
            }
        }
    }

    /**
     * «Добавить все датчики разом»: для каждого датчика аккаунта, у которого
     * ещё нет панели, создаётся карточка Значение (ед. измерения — от платформы).
     */
    private fun addAllNarodmonSensors(root: View) {
        val connection = loadedConnection ?: return
        Toast.makeText(this, R.string.sensor_loading, Toast.LENGTH_SHORT).show()
        lifecycleScope.launch {
            val sensors = runCatching {
                NarodmonApi.ensureLogon(applicationContext, connection.apiKey, connection.username, connection.password)
                NarodmonApi.sensorsNearby(applicationContext, connection.apiKey)
            }.getOrElse { emptyList() }
            val existing = repository.getPanels(connectionId)
                .filter { it.source == "narodmon" }
                .mapNotNull { it.topicSubscribe.toIntOrNull() }
                .toSet()
            val fresh = sensors.filter { it.id != 0 && it.id !in existing }
            if (fresh.isEmpty()) {
                Toast.makeText(this@DashboardActivity,
                    getString(R.string.sensors_already_added), Toast.LENGTH_LONG).show()
                return@launch
            }
            fresh.forEach { s ->
                repository.addPanel(
                    Panel(
                        name = s.name.ifBlank { "#${s.id}" },
                        type = WidgetType.VALUE,
                        topicSubscribe = s.id.toString(),
                        unitSuffix = NarodmonApi.prettyUnit(s.unit),
                        source = "narodmon",
                        connectionId = connectionId
                    )
                )
            }
            reloadPanels()
            panelDialog?.dismiss()
            Toast.makeText(this@DashboardActivity,
                getString(R.string.sensors_added_count, fresh.size), Toast.LENGTH_LONG).show()
        }
    }

    /** Выбор периода истории Народмона: Сутки / Неделя / Месяц */
    private fun setupHistoryPeriod(root: View, panel: Panel) {
        val periods = listOf("hour", "day", "week", "month", "year")
        val labels = listOf(
            getString(R.string.period_hour),
            getString(R.string.period_day),
            getString(R.string.period_week),
            getString(R.string.period_month),
            getString(R.string.period_year)
        )
        val et = root.findViewById<EditText>(R.id.et_history_period)
        val current = periods.indexOf(panel.historyPeriod).takeIf { it >= 0 } ?: 1
        et.setText(labels[current])
        // tag хранит ЗНАЧЕНИЕ периода: без него сохранение редактора записало бы
        // в панель текст-метку («Сутки»), и чипы 1d/1w/1m/1y все становились
        // бы неактивными, а запрос истории ушёл бы с мусорным периодом
        et.tag = periods[current]
        et.setOnClickListener {
            MaterialAlertDialogBuilder(this)
                .setTitle(R.string.field_history_period)
                .setSingleChoiceItems(labels.toTypedArray(), current) { d, which ->
                    et.setText(labels[which])
                    et.tag = periods[which]
                    d.dismiss()
                }
                .setNegativeButton(R.string.cancel, null)
                .show()
        }
    }

    private fun showTypeSections(root: View, type: WidgetType) {
        val narodmon = useNarodmon()
        root.findViewById<View>(R.id.layout_switch).visibility =
            if (type == WidgetType.SWITCH || type == WidgetType.LED) View.VISIBLE else View.GONE
        root.findViewById<View>(R.id.layout_slider).visibility =
            if (type == WidgetType.SLIDER) View.VISIBLE else View.GONE
        root.findViewById<View>(R.id.layout_button).visibility =
            if (type == WidgetType.BUTTON) View.VISIBLE else View.GONE
        // шаг и вертикальность — только у слайдера
        root.findViewById<View>(R.id.layout_slider_opts).visibility =
            if (type == WidgetType.SLIDER) View.VISIBLE else View.GONE
        root.findViewById<View>(R.id.layout_chart).visibility =
            if (type == WidgetType.CHART || type == WidgetType.MULTI_CHART) View.VISIBLE else View.GONE
        // У мультиграфика общий цвет линии не выбирается — цвета задаются в сериях
        root.findViewById<View>(R.id.chart_color_row).visibility =
            if (type == WidgetType.CHART) View.VISIBLE else View.GONE
        root.findViewById<View>(R.id.layout_multi).visibility =
            if (type == WidgetType.MULTI_CHART) View.VISIBLE else View.GONE
        // Тема подписки не нужна: у мультиграфика она в сериях, у narodmon — датчик
        root.findViewById<View>(R.id.layout_topic_sub).visibility =
            if (type == WidgetType.MULTI_CHART || narodmon) View.GONE else View.VISIBLE
        // JSON-путь — там же, где и тема подписки (мультиграфик — пути в сериях)
        root.findViewById<View>(R.id.layout_json_path).visibility =
            if (type == WidgetType.MULTI_CHART || narodmon) View.GONE else View.VISIBLE
        root.findViewById<View>(R.id.layout_topic_pub).visibility =
            if (type == WidgetType.MULTI_CHART || narodmon) View.GONE else View.VISIBLE
        // У narodmon вместо темы — выбор датчика. У мультиграфика датчики
        // выбираются в строках серий — общее поле не нужно
        val multi = type == WidgetType.MULTI_CHART
        root.findViewById<View>(R.id.layout_topic_sensor).visibility =
            if (narodmon && !multi) View.VISIBLE else View.GONE
        root.findViewById<View>(R.id.btn_pick_sensor).visibility =
            if (narodmon && !multi) View.VISIBLE else View.GONE
        // и кнопка добавления всех датчиков аккаунта разом
        root.findViewById<View>(R.id.btn_add_all_sensors).visibility =
            if (narodmon) View.VISIBLE else View.GONE
        // Период истории — только у narodmon-графиков (одиночных и мультиграфика)
        root.findViewById<View>(R.id.layout_history_period).visibility =
            if (narodmon && (type == WidgetType.CHART || multi)) View.VISIBLE else View.GONE
        val progress = type == WidgetType.PROGRESS_V || type == WidgetType.PROGRESS_H ||
            type == WidgetType.PROGRESS_C
        // Динамический цвет значения/полосы прогресса — число, текст, график,
        // прогресс. У МУЛЬТИГРАФИКА его НЕТ (и секция скрыта): каждая линия
        // красится своим персональным цветом серии
        root.findViewById<View>(R.id.layout_color_range).visibility =
            if (type == WidgetType.VALUE || type == WidgetType.TEXT || type == WidgetType.CHART || progress)
                View.VISIBLE else View.GONE
        // Диапазон Мин/Макс нужен слайдеру, динамическому цвету и полосе прогресса;
        // у графиков он задаёт масштаб раскраски линии/точек (без него дефолт 0..100)
        root.findViewById<View>(R.id.layout_slider).visibility =
            if (type == WidgetType.SLIDER || type == WidgetType.VALUE || type == WidgetType.TEXT ||
                type == WidgetType.CHART || type == WidgetType.MULTI_CHART || progress)
                View.VISIBLE else View.GONE
        // Единицы измерения имеют смысл только там, где значение показывают числом/текстом
        val unitVisible =
            if (type == WidgetType.SWITCH || type == WidgetType.BUTTON || type == WidgetType.LED)
                View.GONE else View.VISIBLE
        root.findViewById<View>(R.id.layout_unit).visibility = unitVisible
        root.findViewById<View>(R.id.unit_presets_scroll).visibility = unitVisible
        // Множитель и точность имеют смысл там, где значение — число
        root.findViewById<View>(R.id.layout_factor_precision).visibility =
            if (type == WidgetType.SWITCH || type == WidgetType.BUTTON || type == WidgetType.LED)
                View.GONE else View.VISIBLE
        // Retain — флаг публикуемого сообщения: только у типов, которые пишут в брокер
        root.findViewById<View>(R.id.cb_retained).visibility =
            if (type == WidgetType.SWITCH || type == WidgetType.BUTTON || type == WidgetType.SLIDER)
                View.VISIBLE else View.GONE
        root.findViewById<View>(R.id.cb_show_time).visibility = View.VISIBLE
        // Переключились на мультиграфик при пустом списке — сразу одна пустая серия
        root.findViewById<View>(R.id.btn_add_series).setOnClickListener { addSeriesRow(root, null) }
        if (multi) {
            val container = root.findViewById<LinearLayout>(R.id.series_container)
            if (container.childCount == 0) {
                // narodmon-график переключили на мультиграфик: уже выбранный
                // датчик переезжает первой линией
                val seedSensor = if (narodmon) {
                    root.findViewById<EditText>(R.id.et_topic_sensor).text.toString().trim().toIntOrNull()
                } else null
                addSeriesRow(
                    root,
                    seedSensor?.let { id ->
                        ChartSeries(topic = id.toString(), label = cachedSensorName(id).orEmpty())
                    }
                )
            }
        }
    }

    /**
     * Редактор серий мультиграфика: строки «тема + цвет + подпись» создаются
     * кодом — их число зависит от панели.
     */
    private fun setupMultiChart(root: View, panel: Panel) {
        val container = root.findViewById<LinearLayout>(R.id.series_container)
        container.removeAllViews()
        panel.series.forEach { addSeriesRow(root, it) }
    }

    /** Строка серии: тема + кнопка удаления; ниже — цвет + подпись */
    private fun addSeriesRow(root: View, series: ChartSeries?) {
        val container = root.findViewById<LinearLayout>(R.id.series_container)
        val d = resources.displayMetrics.density
        val initialColor = series?.color ?: CHART_PALETTE[container.childCount % CHART_PALETTE.size]

        val row = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }

        val top = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
        }
        val narodmon = useNarodmon()
        // Народный Мониторинг: линия — датчик из списка аккаунта, а не MQTT-топик.
        // Поле не редактируется вручную (тап открывает выбор), id лежит в tag
        val etTopic = EditText(this).apply {
            hint = getString(if (narodmon) R.string.series_sensor_hint else R.string.series_topic)
            textSize = 14f
            inputType = if (narodmon) android.text.InputType.TYPE_CLASS_NUMBER
            else android.text.InputType.TYPE_CLASS_TEXT
            if (narodmon) {
                isFocusable = false
                isCursorVisible = false
                series?.topic?.trim()?.toIntOrNull()?.let { id ->
                    tag = id.toString()
                    setText(sensorLine(id, series.label))
                }
            } else {
                setText(series?.topic ?: "")
            }
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val borderless = android.util.TypedValue().also {
            theme.resolveAttribute(androidx.appcompat.R.attr.selectableItemBackgroundBorderless, it, true)
        }
        val btnRemove = ImageButton(this).apply {
            setImageResource(R.drawable.ic_delete)
            setBackgroundResource(borderless.resourceId)
            val s = (32 * d).toInt()
            layoutParams = LinearLayout.LayoutParams(s, s).apply { marginStart = (4 * d).toInt() }
            contentDescription = getString(R.string.series_remove)
        }
        top.addView(etTopic)
        top.addView(btnRemove)

        val bottom = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
        }
        val dotSize = (24 * d).toInt()
        val dot = View(this)
        dot.layoutParams = LinearLayout.LayoutParams(dotSize, dotSize).apply { marginEnd = (8 * d).toInt() }
        dot.background = makeColorDot(initialColor)
        dot.tag = initialColor
        dot.contentDescription = getString(R.string.chart_color)
        dot.setOnClickListener {
            pickSeriesColor(dot.tag as? String ?: initialColor) { hex ->
                dot.background = makeColorDot(hex)
                dot.tag = hex
            }
        }
        val etLabel = EditText(this).apply {
            hint = getString(R.string.series_label)
            setText(series?.label ?: "")
            textSize = 14f
            inputType = android.text.InputType.TYPE_CLASS_TEXT
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        bottom.addView(dot)
        bottom.addView(etLabel)

        // JSON-путь к значению темы серии (для JSON-payload'ов, например
        // village/meteo/*): «$.light.value.value»; пусто — весь payload строкой.
        // Датчику Народмона путь не нужен — значение приходит числом
        val etJson = if (narodmon) null else EditText(this).apply {
            hint = getString(R.string.series_json)
            setText(series?.jsonPath ?: "")
            textSize = 14f
            inputType = android.text.InputType.TYPE_CLASS_TEXT
            val p = (4 * d).toInt()
            setPadding(p, 0, p, 0)
        }

        row.addView(top)
        row.addView(bottom)
        if (narodmon) {
            etTopic.setOnClickListener { pickSensorForSeries(etTopic, etLabel) }
        } else {
            row.addView(etJson)
        }
        btnRemove.setOnClickListener { container.removeView(row) }
        container.addView(row)
    }

    /** Выбор цвета серии: палитра в две строки по 6 цветов */
    private fun pickSeriesColor(current: String, onPick: (String) -> Unit) {
        val d = resources.displayMetrics.density
        val grid = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding((24 * d).toInt(), (8 * d).toInt(), (24 * d).toInt(), (8 * d).toInt())
        }
        val dialog = MaterialAlertDialogBuilder(this)
            .setTitle(R.string.chart_color)
            .setView(grid)
            .setNegativeButton(R.string.cancel, null)
            .create()
        CHART_PALETTE.chunked(6).forEach { chunk ->
            val line = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            chunk.forEach { hex ->
                val size = (32 * d).toInt()
                val gap = (4 * d).toInt()
                val dot = View(this)
                dot.layoutParams = LinearLayout.LayoutParams(size, size).apply { setMargins(gap, gap, gap, gap) }
                dot.background = makeColorDot(hex)
                dot.alpha = if (hex.equals(current, ignoreCase = true)) 1f else 0.55f
                dot.contentDescription = hex
                dot.setOnClickListener {
                    onPick(hex)
                    dialog.dismiss()
                }
                line.addView(dot)
            }
            grid.addView(line)
        }
        dialog.show()
    }

    /** Чтение серий из редактора; строки без темы (или без выбранного датчика) пропускаются */
    private fun readSeries(root: View): List<ChartSeries> {
        val container = root.findViewById<LinearLayout>(R.id.series_container) ?: return emptyList()
        val result = mutableListOf<ChartSeries>()
        for (i in 0 until container.childCount) {
            val row = container.getChildAt(i) as LinearLayout
            val top = row.getChildAt(0) as LinearLayout
            val bottom = row.getChildAt(1) as LinearLayout
            val etTopic = top.getChildAt(0) as EditText
            val dot = bottom.getChildAt(0) as View
            val etLabel = bottom.getChildAt(1) as EditText
            // третья строка — JSON-путь (добрали с 0.2.68)
            val etJson = row.getChildAt(2) as? EditText
            // у датчика Народного Мониторинга id лежит в tag поля, а текст поля —
            // «#id имя» для чтения; у MQTT-серии тема — в тексте
            val sensorId = etTopic.tag as? String
            val typed = etTopic.text.toString().trim()
            val topic = sensorId ?: typed
            if (topic.isEmpty()) continue
            // подпись датчика по умолчанию — его имя (текст поля после id)
            val fallbackLabel = if (sensorId != null) typed.substringAfter(' ').trim() else ""
            result.add(
                ChartSeries(
                    topic = topic,
                    color = dot.tag as? String ?: CHART_PALETTE[0],
                    label = etLabel.text.toString().trim().ifBlank { fallbackLabel },
                    jsonPath = if (sensorId != null) "" else etJson?.text?.toString()?.trim() ?: ""
                )
            )
        }
        return result
    }

    /** Текст поля датчика в строке серии: «#id» или «#id имя» */
    private fun sensorLine(id: Int, label: String?): String =
        "#$id" + label?.takeIf { it.isNotBlank() }?.let { " $it" }.orEmpty()

    /** Имя датчика из кэша списка — без запроса к платформе */
    private fun cachedSensorName(id: Int): String? =
        sensorCache?.second?.firstOrNull { it.id == id }?.name?.takeIf { it.isNotBlank() }

    /**
     * Датчик для линии мультиграфика Народного Мониторинга: список аккаунта,
     * тап по строке ставит id в серию, а имя датчика — в подпись линии.
     */
    private fun pickSensorForSeries(etSensor: EditText, etLabel: EditText) {
        Toast.makeText(this, R.string.sensor_loading, Toast.LENGTH_SHORT).show()
        lifecycleScope.launch {
            val result = loadSensors()
            val sensors = result.getOrElse { emptyList() }
            if (sensors.isEmpty()) {
                val err = result.exceptionOrNull()?.message
                Toast.makeText(this@DashboardActivity,
                    err?.takeIf { it.isNotBlank() } ?: getString(R.string.sensor_none), Toast.LENGTH_LONG).show()
                return@launch
            }
            MaterialAlertDialogBuilder(this@DashboardActivity)
                .setTitle(R.string.series_sensor_pick_title)
                .setItems(sensorListLabels(sensors)) { _, which ->
                    val sensor = sensors[which]
                    val name = sensor.name.ifBlank { "#${sensor.id}" }
                    etSensor.tag = sensor.id.toString()
                    etSensor.setText(sensorLine(sensor.id, name))
                    // пустую подпись линии берём от датчика
                    if (etLabel.text.isNullOrBlank()) etLabel.setText(name)
                }
                .setNegativeButton(R.string.cancel, null)
                .show()
        }
    }

    /**
     * Палитра цвета линии графика (как выбор цвета топика в IoT MQTT Panel)
     * и переключатель шкалы. Выбранный цвет лежит в tag контейнера.
     */
    private fun setupChartOptions(root: View, color: String, showScale: Boolean) {
        val palette = root.findViewById<LinearLayout>(R.id.chart_colors)
        val cbScale = root.findViewById<android.widget.CheckBox>(R.id.cb_show_scale)
        cbScale.isChecked = showScale
        palette.tag = color

        val size = (32 * resources.displayMetrics.density).toInt()
        val gap = (4 * resources.displayMetrics.density).toInt()
        palette.removeAllViews()
        CHART_PALETTE.forEach { hex ->
            val dot = android.view.View(this)
            val lp = LinearLayout.LayoutParams(size, size)
            lp.setMargins(gap, gap, gap, gap)
            dot.layoutParams = lp
            dot.background = makeColorDot(hex)
            dot.isSelected = hex.equals(color, ignoreCase = true)
            dot.alpha = if (dot.isSelected) 1f else 0.55f
            dot.contentDescription = hex
            dot.setOnClickListener {
                palette.tag = hex
                for (i in 0 until palette.childCount) {
                    val child = palette.getChildAt(i)
                    val sel = child.contentDescription == hex
                    child.isSelected = sel
                    child.alpha = if (sel) 1f else 0.55f
                }
            }
            palette.addView(dot)
        }
    }

    private fun makeColorDot(hex: String): android.graphics.drawable.GradientDrawable {
        val d = android.graphics.drawable.GradientDrawable()
        d.shape = android.graphics.drawable.GradientDrawable.OVAL
        d.setColor(try { android.graphics.Color.parseColor(hex) } catch (e: Exception) {
            android.graphics.Color.parseColor(DEFAULT_CHART_COLOR)
        })
        d.setStroke((2 * resources.displayMetrics.density).toInt(), 0xFF888888.toInt())
        return d
    }

    /** Чтение формы панели из диалога */
    private fun readPanelForm(root: View, base: Panel): Panel {
        val etType = root.findViewById<EditText>(R.id.et_type)
        val colors = root.findViewById<LinearLayout>(R.id.chart_colors)
        val narodmon = useNarodmon()
        val panel = base.copy(
            name = root.findViewById<EditText>(R.id.et_name).text.toString().trim()
                .ifBlank { "Новая панель" },
            type = currentType(etType),
            unitSuffix = root.findViewById<EditText>(R.id.et_unit).text.toString().trim(),
            topicSubscribe = if (narodmon) {
                // у narodmon-панели в теме подписки хранится ID датчика
                root.findViewById<EditText>(R.id.et_topic_sensor).text.toString().trim()
            } else {
                root.findViewById<EditText>(R.id.et_topic_sub).text.toString().trim()
            },
            jsonPath = if (narodmon) "" else {
                root.findViewById<EditText>(R.id.et_json_path).text.toString().trim()
            },
            topicPublish = if (narodmon) "" else {
                root.findViewById<EditText>(R.id.et_topic_pub).text.toString().trim()
            },
            qos = root.findViewById<EditText>(R.id.et_qos).text.toString().toIntOrNull() ?: 0,
            sliderMin = root.findViewById<EditText>(R.id.et_min).text.toString().toDoubleOrNull() ?: 0.0,
            sliderMax = root.findViewById<EditText>(R.id.et_max).text.toString().toDoubleOrNull() ?: 100.0,
            sliderStep = root.findViewById<EditText>(R.id.et_step).text.toString()
                .toDoubleOrNull()?.coerceAtLeast(0.0) ?: 0.0,
            sliderVertical = root.findViewById<android.widget.CheckBox>(R.id.cb_slider_vertical).isChecked,
            onPayload = root.findViewById<EditText>(R.id.et_on).text.toString().ifBlank { "1" },
            offPayload = root.findViewById<EditText>(R.id.et_off).text.toString().ifBlank { "0" },
            buttonPayload = root.findViewById<EditText>(R.id.et_payload).text.toString().ifBlank { "ON" },
            releasePayload = root.findViewById<EditText>(R.id.et_release_payload).text.toString().trim(),
            repeatIntervalMs = root.findViewById<EditText>(R.id.et_repeat_interval).text.toString()
                .toIntOrNull()?.coerceAtLeast(0) ?: 0,
            chartPoints = root.findViewById<EditText>(R.id.et_points).text.toString().toIntOrNull() ?: 50,
            factor = root.findViewById<EditText>(R.id.et_factor).text.toString()
                .toDoubleOrNull()?.takeIf { it != 0.0 } ?: 1.0,
            decimals = root.findViewById<EditText>(R.id.et_decimals).text.toString()
                .toIntOrNull()?.coerceIn(0, 6),
            retained = root.findViewById<android.widget.CheckBox>(R.id.cb_retained).isChecked,
            chartColor = colors.tag as? String ?: DEFAULT_CHART_COLOR,
            chartShowScale = root.findViewById<android.widget.CheckBox>(R.id.cb_show_scale).isChecked,
            span = currentSpan(root.findViewById(R.id.et_span)).spanCount,
            showTime = root.findViewById<android.widget.CheckBox>(R.id.cb_show_time).isChecked,
            historyPeriod = root.findViewById<EditText>(R.id.et_history_period).tag
                as? String ?: root.findViewById<EditText>(R.id.et_history_period).text.toString(),
            colorMin = dotTag(root, R.id.dot_color_min),
            colorMid = dotTag(root, R.id.dot_color_mid),
            colorMax = dotTag(root, R.id.dot_color_max),
            source = if (narodmon) "narodmon" else "mqtt"
        )
        return if (panel.type == WidgetType.MULTI_CHART) {
            // у мультиграфика темы подписки — в сериях, общее поле не используется
            panel.copy(series = readSeries(root), topicSubscribe = "")
        } else panel
    }

    /** Клон панели: та же конфигурация, новое имя с суффиксом « (копия)» */
    private fun duplicatePanel(panel: Panel) {
        lifecycleScope.launch {
            repository.addPanel(panel.copy(id = 0, name = panel.name + " (копия)"))
            Toast.makeText(this@DashboardActivity, R.string.panel_duplicated, Toast.LENGTH_SHORT).show()
            reloadPanels()
        }
    }

    private fun deletePanel(panel: Panel) {
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.delete_panel)
            .setMessage(panel.name + "?")
            .setPositiveButton(R.string.delete) { _, _ ->
                lifecycleScope.launch {
                    repository.deletePanel(panel.id)
                    reloadPanels()
                }
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private suspend fun reloadPanels() {
        val panels = repository.getPanels(connectionId)
        widgetAdapter.submitKeepingValues(panels)
        updateEmptyView()
        // Состав панелей изменился — обновляем подписки сервиса без переподключения.
        // Если соединения нет (или оно к другому подключению) — поднимаем заново,
        // иначе правка панели на «остывшем» сокете оставляла экран offline навсегда
        if (svcConnId() == connectionId && svcState() == ConnectionState.CONNECTED) {
            syncServicePanels(panels)
        } else if (!userDisconnected) {
            ensureConnected()
        }
        // Новая карточка графика Народмона (или новая линия мультиграфика):
        // история подтягивается сразу, а не после переоткрытия дашборда —
        // уже загруженные единицы пропускаются по fetchedAt
        if (loadedConnection?.narodmon == true) loadNarodmonChartHistory(panels)
    }

    override fun onResume() {
        super.onResume()
        val lm = LocalBroadcastManager.getInstance(this)
        lm.registerReceiver(statusReceiver, IntentFilter(MqttService.BROADCAST_STATUS))
        lm.registerReceiver(messageReceiver, IntentFilter(MqttService.BROADCAST_MESSAGE))
        // всегда, а не «если narodmon»: loadedConnection догружается асинхронно,
        // и условная регистрация пропускала бы избранное при первом заходе.
        // Источник проверяется внутри приёмника
        lm.registerReceiver(favoriteReceiver, IntentFilter(NarodmonService.BROADCAST_FAVORITES))
        // Сервис подписан раньше, чем зарегистрирован приёмник: retained-
        // сообщения (wanip публикуется раз в минуты) приходили в пустоту и
        // карточка пустовала. Забираем кэш последних сообщений сервиса.
        applyServiceReplay()
        // После перезахода/возврата: соединение могло умереть, пока экрана не было
        if (!userDisconnected) ensureConnected()
    }

    /** Значения из кэша сообщений сервиса — карточки, пропустившие retained,
     *  оживают сразу, не дожидаясь следующего сообщения (у wanip это минуты).
     *  Для narodmon — NarodmonService.lastMessages */
    private fun applyServiceReplay() {
        if (useNarodmon()) {
            for ((topic, payload, time) in NarodmonService.replayLast(connectionId)) {
                widgetAdapter.updateValueByTopic(topic, payload, time)
            }
        } else {
            for ((topic, payload, time) in MqttService.replayLast(connectionId)) {
                widgetAdapter.updateValueByTopic(topic, payload, time)
            }
        }
    }

    override fun onPause() {
        super.onPause()
        val lm = LocalBroadcastManager.getInstance(this)
        lm.unregisterReceiver(statusReceiver)
        lm.unregisterReceiver(messageReceiver)
        lm.unregisterReceiver(favoriteReceiver)
        // сохранить последние значения и истории графиков для мгновенного показа
        lifecycleScope.launch {
            val snapshot = widgetAdapter.snapshotState()
            // Когда и за какой период загружена история, хранится в том же файле,
            // а снимок адаптера этих полей не знает: переносим их из прежней
            // записи. Раньше каждое закрытие дашборда обнуляло fetchedAt, и
            // истории грузились заново при каждом открытии (лимит 3/мин).
            // NonCancellable: onPause при закрытии экрана отменяет lifecycleScope
            withContext(kotlinx.coroutines.NonCancellable) {
                val previous = repository.loadRuntimeValues(connectionId)
                repository.saveRuntimeValues(connectionId, snapshot.mapValues { (key, value) ->
                    val old = previous[key] ?: return@mapValues value
                    if (old.fetchedAt == 0L && old.period.isEmpty()) value
                    else value.copy(fetchedAt = old.fetchedAt, period = old.period)
                })
            }
        }
    }

    override fun onSupportNavigateUp(): Boolean {
        finish()
        return true
    }
}
