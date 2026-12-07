package ru.mqtt.panel.ui

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.Uri
import android.os.Bundle
import android.view.LayoutInflater
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import androidx.localbroadcastmanager.content.LocalBroadcastManager
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import ru.mqtt.panel.BuildConfig
import ru.mqtt.panel.data.YandexDisk
import com.google.gson.Gson
import ru.mqtt.panel.data.MqttConnection
import kotlinx.coroutines.launch
import ru.mqtt.panel.R
import ru.mqtt.panel.data.AppRepository
import ru.mqtt.panel.data.DemoConfig
import ru.mqtt.panel.data.ImportLog
import ru.mqtt.panel.data.IotMqttPanelImporter
import ru.mqtt.panel.databinding.ActivityMainBinding
import ru.mqtt.panel.mqtt.ConnectionState
import ru.mqtt.panel.mqtt.MqttService
import ru.mqtt.panel.mqtt.mqttConfigChanged

class MainActivity : AppCompatActivity() {

    companion object {
        /** Проверка обновлений — один раз за ЗАПУСК приложения: активность
         *  пересоздаётся на повороте экрана/смене темы, а проверка не повторяется */
        private var startupUpdateCheckDone = false
    }


    private lateinit var binding: ActivityMainBinding
    lateinit var repository: AppRepository
        private set

    private var exportedJson: String = ""

    /** Подключения, для которых тост «данные не приходят» уже показан:
     *  повторно — только после снятия предупреждения и нового наступления */
    private val noDataAnnounced = mutableSetOf<Long>()

    private val statusReceiver = object : BroadcastReceiver() {
        override fun onReceive(ctx: Context?, intent: Intent?) {
            val status = intent?.getStringExtra(MqttService.EXTRA_STATUS) ?: return
            // «данные не приходят»: тост при наступлении; счётчик минут и снятие
            // обновляет карточка подключения — подзаголовок тулбара не трогаем
            if (status.startsWith(MqttService.STATUS_NO_DATA)) {
                val connId = intent.getLongExtra(MqttService.EXTRA_CONNECTION_ID, -1L)
                if (noDataAnnounced.add(connId)) {
                    Toast.makeText(this@MainActivity,
                        status.removePrefix(MqttService.STATUS_NO_DATA), Toast.LENGTH_LONG).show()
                }
                return
            }
            if (status.startsWith("no_data_")) {
                if (status == MqttService.STATUS_NO_DATA_OFF) {
                    noDataAnnounced.remove(intent.getLongExtra(MqttService.EXTRA_CONNECTION_ID, -1L))
                }
                return
            }
            binding.toolbar.subtitle = when {
                status == ConnectionState.CONNECTED.name -> getString(R.string.connected)
                status == ConnectionState.CONNECTING.name -> getString(R.string.connecting)
                status.startsWith("error:") -> status.removePrefix("error:")
                else -> getString(R.string.disconnected)
            }
        }
    }

    /** Android 13+: без разрешения уведомление «данные не приходят» не покажется.
     *  Спрашиваем один раз: после отказа повторный запрос система уже не покажет,
     *  включают в настройках уведомлений приложения */
    private val notificationPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { }

    /** Импорт из нашего формата */
    private val importLauncher =
        registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
            if (uri == null) return@registerForActivityResult
            readUri(uri) { json ->
                lifecycleScope.launch {
                    val ok = repository.importConfig(json)
                    Toast.makeText(
                        this@MainActivity,
                        if (ok) R.string.import_success else R.string.import_error,
                        Toast.LENGTH_LONG
                    ).show()
                    if (ok) {
                        // новые ClientID должны вступить сразу, а не после рестарта
                        mqttConfigChanged()
                        refreshFragment()
                    }
                }
            }
        }

    /** Импорт из формата IoT MQTT Panel */
    private val iotImportLauncher =
        registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
            if (uri == null) return@registerForActivityResult
            readUri(uri) { json ->
                lifecycleScope.launch {
                    val result = IotMqttPanelImporter.importDetailed(json)
                    val report = result.getOrNull()
                    if (report == null) {
                        val err = result.exceptionOrNull()?.message ?: "unknown"
                        ImportLog.write(this@MainActivity, "Импорт IoT MQTT Panel: ОШИБКА: $err")
                        Toast.makeText(
                            this@MainActivity,
                            "${getString(R.string.import_error)}: $err",
                            Toast.LENGTH_LONG
                        ).show()
                        return@launch
                    }
                    val config = report.config
                    if (repository.importConfig(Gson().toJson(config))) {
                        mqttConfigChanged()
                    }

                    // Полный лог импорта в файл
                    ImportLog.write(this@MainActivity, report.details.joinToString("\n"))

                    val counts = config.panels.groupingBy { it.connectionId }.eachCount()
                    val report2 = config.connections.joinToString("\n") { c ->
                        "• ${c.name}: ${counts[c.id] ?: 0} пан."
                    }
                    MaterialAlertDialogBuilder(this@MainActivity)
                        .setTitle("Импортировано ${config.connections.size} подкл., ${config.panels.size} панелей")
                        .setMessage(report2 + "\n\n" + getString(R.string.log_saved_to, ImportLog.path(this@MainActivity)))
                        .setPositiveButton(R.string.ok, null)
                        .setNeutralButton(R.string.share_log) { _, _ -> shareLog() }
                        .show()
                    refreshFragment()
                }
            }
        }

    private val createDocumentLauncher =
        registerForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri: Uri? ->
            if (uri == null) return@registerForActivityResult
            try {
                contentResolver.openOutputStream(uri)?.use { it.write(exportedJson.toByteArray()) }
                Toast.makeText(this, R.string.export_success, Toast.LENGTH_SHORT).show()
            } catch (e: Exception) {
                Toast.makeText(this, "${getString(R.string.export_error)}: ${e.message}", Toast.LENGTH_LONG).show()
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // тема до инфлейта: светлая / тёмная / системная (кнопки на тулбаре)
        ThemePrefs.apply(this)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        repository = AppRepository(applicationContext)
        setSupportActionBar(binding.toolbar)
        // Инсеты статус-бара забирает строка версии; тулбар без своего паддинга,
        // иначе над заголовком двойной отступ
        applyTopInsetToVersion(binding.tvVersion)
        binding.toolbar.title = getString(R.string.app_name)
        binding.tvVersion.text = "v${appVersion()}"

        if (savedInstanceState == null) {
            supportFragmentManager.beginTransaction()
                .replace(R.id.fragment_container, ConnectionListFragment.newInstance())
                .commit()
        }
        handleYandexOAuth(intent.data)
        askNotificationPermissionOnce()
    }

    private fun askNotificationPermissionOnce() {
        if (android.os.Build.VERSION.SDK_INT < 33) return
        val prefs = getSharedPreferences("notifications", MODE_PRIVATE)
        if (prefs.getBoolean("permission_asked", false)) return
        prefs.edit().putBoolean("permission_asked", true).apply()
        if (checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) ==
            android.content.pm.PackageManager.PERMISSION_GRANTED
        ) return
        notificationPermissionLauncher.launch(android.Manifest.permission.POST_NOTIFICATIONS)
    }

    override fun onCreateOptionsMenu(menu: android.view.Menu): Boolean {
        menuInflater.inflate(R.menu.menu_theme, menu)
        MenuIcons.forceShowIcons(menu)
        updateThemeIcons(menu)
        return true
    }

    override fun onOptionsItemSelected(item: android.view.MenuItem): Boolean {
        // Тема — через ThemePrefs (пересоздаёт активности), остальные —
        // и сразу return: у них нет продолжения после when
        val mode = when (item.itemId) {
            R.id.action_theme_light -> ThemePrefs.LIGHT
            R.id.action_theme_dark -> ThemePrefs.DARK
            R.id.action_theme_auto -> ThemePrefs.SYSTEM
            // store-сборка: пункт меню скрыт флейвором, сюда попасть нельзя
            R.id.action_check_updates -> {
                if (!BuildConfig.STORE_BUILD) checkForUpdates(manual = true)
                return true
            }
            R.id.action_ya_settings -> { yandexSettings(); return true }
            R.id.action_send_log -> { shareLog(); return true }
            R.id.action_battery -> { requestIgnoreBatteryOptimizations(); return true }
            R.id.action_mqtt_share -> {
                if (!BuildConfig.STORE_BUILD) showMqttShareSettings()
                return true
            }
            else -> return super.onOptionsItemSelected(item)
        }
        ThemePrefs.save(this, mode)
        updateThemeIcons(currentMenu ?: return true)
        return true
    }

    private var currentMenu: android.view.Menu? = null

    /**
     * «Стабильность фона» (жалоба владельца 07.12: при долгом висении в памяти
     * подключения флапают): Vivo/HyperOS/Doze замораживают фоновые процессы —
     * TCP рвётся, после разморозки Paho цикл разрывов. Системный диалог
     * исключения из оптимизации батареи заметно снижает число разрывов.
     */
    private fun requestIgnoreBatteryOptimizations() {
        val pm = getSystemService(android.os.PowerManager::class.java)
        val pkg = packageName
        if (pm.isIgnoringBatteryOptimizations(pkg)) {
            Toast.makeText(this, R.string.battery_already_ok, Toast.LENGTH_SHORT).show()
            return
        }
        Toast.makeText(this, R.string.battery_hint, Toast.LENGTH_LONG).show()
        try {
            startActivity(
                android.content.Intent(
                    android.provider.Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                    android.net.Uri.parse("package:$pkg")
                )
            )
        } catch (e: Exception) {
            // экзотические прошивки без диалога — открываем общий список
            try {
                startActivity(android.content.Intent(android.provider.Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
            } catch (_: Exception) {
            }
        }
    }

    /** Активная тема — яркая иконка, остальные приглушены */
    private fun updateThemeIcons(menu: android.view.Menu) {
        currentMenu = menu
        mapOf(
            R.id.action_theme_light to ThemePrefs.LIGHT,
            R.id.action_theme_dark to ThemePrefs.DARK,
            R.id.action_theme_auto to ThemePrefs.SYSTEM
        ).forEach { (id, mode) ->
            menu.findItem(id)?.icon?.mutate()?.setAlpha(ThemePrefs.alphaFor(this, mode).let { (it * 255).toInt() })
        }
    }

    /**
     * Проверка обновлений: свежий APK — в папке apk/ этого же репозитория
     * на GitHub. manual=true — показать результат тостом, иначе только
     * диалог при наличии новой версии.
     */
    private fun checkForUpdates(manual: Boolean) {
        lifecycleScope.launch {
            // проверка ходит в GitHub API — на мобильной сети это секунды,
            // ручная проверка должна показывать, что процесс пошёл
            if (manual) Toast.makeText(this@MainActivity,
                R.string.update_checking, Toast.LENGTH_SHORT).show()
            val info = ru.mqtt.panel.data.UpdateChecker.latest(applicationContext)
            val current = appVersion()
            if (info == null || !ru.mqtt.panel.data.UpdateChecker.isNewer(info.version, current)) {
                if (manual) Toast.makeText(this@MainActivity,
                    R.string.update_latest, Toast.LENGTH_SHORT).show()
                return@launch
            }
            MaterialAlertDialogBuilder(this@MainActivity)
                .setTitle(getString(R.string.update_available, info.version))
                .setPositiveButton(R.string.update_install) { _, _ ->
                    downloadAndInstall(info)
                }
                .setNegativeButton(R.string.cancel, null)
                .show()
        }
    }

    private fun downloadAndInstall(info: ru.mqtt.panel.data.UpdateChecker.Info) {
        // Диалог прогресса: полоса + проценты + «Отмена» — скачивание APK
        // занимает время, и без индикатора кажется, что ничего не происходит
        val pad = (24 * resources.displayMetrics.density).toInt()
        val status = android.widget.TextView(this).apply {
            setText(R.string.update_downloading)
            setPadding(0, pad / 2, 0, pad / 2)
        }
        val bar = android.widget.ProgressBar(this, null,
            android.R.attr.progressBarStyleHorizontal).apply { max = 100 }
        val box = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            setPadding(pad, pad / 2, pad, 0)
            addView(bar)
            addView(status)
        }
        // AtomicBoolean: @Volatile на локальной переменной в Kotlin нельзя,
        // а флаг читается в другом потоке (чтение сети на Dispatchers.IO)
        val cancelled = java.util.concurrent.atomic.AtomicBoolean(false)
        val dialog = com.google.android.material.dialog.MaterialAlertDialogBuilder(this)
            .setTitle(getString(R.string.update_available, info.version))
            .setView(box)
            .setNegativeButton(R.string.cancel) { _, _ -> cancelled.set(true) }
            .setCancelable(false)
            .show()
        lifecycleScope.launch {
            val dir = java.io.File(cacheDir, "update").apply { mkdirs() }
            val apk = java.io.File(dir, info.apkName)
            val ok = ru.mqtt.panel.data.UpdateChecker.download(
                applicationContext, info.url, apk,
                onProgress = { done, total ->
                    val pct = if (total > 0) (done * 100L / total).toInt() else 0
                    bar.progress = pct
                    status.text = getString(R.string.update_progress, pct,
                        fmtMb(done), if (total > 0) fmtMb(total) else "?")
                },
                cancelled = { cancelled.get() }
            )
            dialog.dismiss()
            if (cancelled.get()) {
                Toast.makeText(this@MainActivity,
                    R.string.update_cancelled, Toast.LENGTH_SHORT).show()
                return@launch
            }
            if (!ok) {
                Toast.makeText(this@MainActivity,
                    R.string.update_download_failed, Toast.LENGTH_LONG).show()
                return@launch
            }
            val uri = androidx.core.content.FileProvider.getUriForFile(
                this@MainActivity, "$packageName.fileprovider", apk
            )
            val intent = android.content.Intent(android.content.Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "application/vnd.android.package-archive")
                addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION or
                    android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            startActivity(intent)
        }
    }


    // --- Настройки через MQTT: публикация/импорт конфига дашборда ---

    private val sharePrefs by lazy { getSharedPreferences("mqtt_share", MODE_PRIVATE) }

    /** ID этой установки: часть топика per-device и признак «своих» сообщений */
    private fun shareDevId(): String {
        val prefs = getSharedPreferences("mqtt_share", MODE_PRIVATE)
        return prefs.getString("dev_id", null) ?: run {
            val id = android.provider.Settings.Secure.getString(
                contentResolver, android.provider.Settings.Secure.ANDROID_ID
            ).takeIf { !it.isNullOrBlank() } ?: "dev-" + java.util.UUID.randomUUID().toString().take(8)
            prefs.edit().putString("dev_id", id).apply()
            id
        }
    }

    /** Включённое MQTT-подключение: через его брокера идёт публикация/сбор */
    private suspend fun firstEnabledMqtt(): MqttConnection? {
        val list: List<MqttConnection> = repository.getConnections()
        return list.firstOrNull { it.enabled != false && !it.narodmon }
    }

    private fun showMqttShareSettings() {
        val root = LayoutInflater.from(this)
            .inflate(R.layout.dialog_mqtt_share, null)
        val rgEnc = root.findViewById<android.widget.RadioGroup>(R.id.rg_enc)
        val rbAes = root.findViewById<android.widget.RadioButton>(R.id.rb_aes)
        val etPass = root.findViewById<com.google.android.material.textfield.TextInputEditText>(R.id.et_passphrase)
        val rgTopic = root.findViewById<android.widget.RadioGroup>(R.id.rg_topic)
        val rgPub = root.findViewById<android.widget.RadioGroup>(R.id.rg_pub)

        val enc = sharePrefs.getString("enc", "nosecrets") ?: "nosecrets"
        (if (enc == "aes") rbAes else root.findViewById<android.widget.RadioButton>(R.id.rb_nosecrets)).isChecked = true
        etPass.setText(sharePrefs.getString("pass", ""))
        val topicMode = sharePrefs.getString("topic", "perdev") ?: "perdev"
        root.findViewById<android.widget.RadioButton>(
            if (topicMode == "common") R.id.rb_common else R.id.rb_perdev
        ).isChecked = true
        val pub = sharePrefs.getString("pub", "manual") ?: "manual"
        root.findViewById<android.widget.RadioButton>(
            if (pub == "auto") R.id.rb_auto else R.id.rb_manual
        ).isChecked = true
        // пароль нужен только для AES
        rgEnc.setOnCheckedChangeListener { _, checkedId ->
            etPass.visibility =
                if (checkedId == R.id.rb_aes) android.view.View.VISIBLE else android.view.View.GONE
        }
        etPass.visibility = if (enc == "aes") android.view.View.VISIBLE else android.view.View.GONE

        // сохранение настроек из полей диалога; true — поля корректны
        fun saveForm(): Boolean {
            val encChosen = if (rgEnc.checkedRadioButtonId == R.id.rb_aes) "aes" else "nosecrets"
            val passChosen = etPass.text.toString()
            if (encChosen == "aes" && passChosen.isBlank()) {
                Toast.makeText(this, R.string.mqtt_share_pass_needed, Toast.LENGTH_LONG).show()
                return false
            }
            sharePrefs.edit()
                .putString("enc", encChosen)
                .putString("pass", passChosen)
                .putString("topic", if (rgTopic.checkedRadioButtonId == R.id.rb_common) "common" else "perdev")
                .putString("pub", if (rgPub.checkedRadioButtonId == R.id.rb_auto) "auto" else "manual")
                .apply()
            return true
        }
        com.google.android.material.dialog.MaterialAlertDialogBuilder(this)
            .setTitle(R.string.mqtt_share_settings)
            .setView(root)
            .setPositiveButton(R.string.save) { _, _ -> saveForm() }
            .setNeutralButton(R.string.mqtt_share_publish) { _, _ ->
                if (saveForm()) publishConfigViaMqtt()
            }
            // третий кнопкой — импорт из MQTT (настройки сохраняются тоже)
            .setNegativeButton(R.string.mqtt_share_import) { _, _ ->
                if (saveForm()) importConfigFromMqtt()
            }
            .show()
    }

    /** Топик публикации по настройке: per-device или общий */
    private fun shareTopic(): String {
        val devId = shareDevId()
        return if ((sharePrefs.getString("topic", "perdev") ?: "perdev") == "common")
            ru.mqtt.panel.data.MqttConfigShare.TOPIC_COMMON
        else ru.mqtt.panel.data.MqttConfigShare.topicPerDevice(devId)
    }

    /** Опубликовать текущий конфиг по настройкам (ретроспективно — retained) */
    fun publishConfigViaMqtt() {
        lifecycleScope.launch {
            val conn = firstEnabledMqtt()
            if (conn == null) {
                Toast.makeText(this@MainActivity, R.string.mqtt_share_need_conn, Toast.LENGTH_LONG).show()
                return@launch
            }
            val enc = sharePrefs.getString("enc", "nosecrets") ?: "nosecrets"
            val pass = sharePrefs.getString("pass", "") ?: ""
            val json = repository.exportConfig()
            val safe = if (enc == ru.mqtt.panel.data.MqttConfigShare.ENC_AES) json
                else ru.mqtt.panel.data.MqttConfigShare.stripSecrets(json)
            val payload = ru.mqtt.panel.data.MqttConfigShare.buildEnvelope(
                safe, shareDevId(), android.os.Build.MODEL, enc, pass)
            val topic = shareTopic()
            val ok = ru.mqtt.panel.data.MqttConfigShare.publishViaMqtt(conn, topic, payload)
            if (ok.isSuccess) {
                sharePrefs.edit()
                    .putString("last_pub_hash", json.hashCode().toString()).apply()
                Toast.makeText(this@MainActivity, R.string.mqtt_share_published, Toast.LENGTH_SHORT).show()
            } else {
                Toast.makeText(this@MainActivity,
                    getString(R.string.mqtt_share_publish_failed, "${ok.exceptionOrNull()}"),
                    Toast.LENGTH_LONG).show()
            }
        }
    }

    /** Импорт из MQTT: сбор 10 с → список найденных конфигов → применение */
    fun importConfigFromMqtt() {
        lifecycleScope.launch {
            val conn = firstEnabledMqtt()
            if (conn == null) {
                Toast.makeText(this@MainActivity, R.string.mqtt_share_need_conn, Toast.LENGTH_LONG).show()
                return@launch
            }
            Toast.makeText(this@MainActivity,
                R.string.mqtt_share_collecting, Toast.LENGTH_SHORT).show()
            val received = ru.mqtt.panel.data.MqttConfigShare.collectConfigs(conn, 10)
                .filter { (topic, _) -> !topic.contains(shareDevId()) }
            if (received.isEmpty()) {
                Toast.makeText(this@MainActivity,
                    R.string.mqtt_share_none_found, Toast.LENGTH_LONG).show()
                return@launch
            }
            Toast.makeText(this@MainActivity,
                getString(R.string.mqtt_share_found, received.size), Toast.LENGTH_SHORT).show()
            // уникальные источники: последний конверт от каждого устройства
            val bySource = LinkedHashMap<String, String>()
            received.forEach { (_, payload) -> bySource[ru.mqtt.panel.data.MqttConfigShare.envelopeFrom(payload).first] = payload }
            val items = bySource.entries.map { (from, payload) ->
                val ts = java.text.SimpleDateFormat("dd.MM HH:mm", java.util.Locale.getDefault())
                    .format(java.util.Date(ru.mqtt.panel.data.MqttConfigShare.envelopeFrom(payload).second))
                "$from · $ts"
            }
            MaterialAlertDialogBuilder(this@MainActivity)
                .setTitle(R.string.mqtt_share_import)
                .setItems(items.toTypedArray()) { _, which ->
                    val payload = bySource.values.toList()[which]
                    applySharedConfig(payload)
                }
                .setNegativeButton(R.string.cancel, null)
                .show()
        }
    }

    /** Применить полученный конверт; AES — пароль сохранённый, при ошибке — запрос */
    private fun applySharedConfig(payload: String) {
        val env = runCatching {
            com.google.gson.Gson().fromJson(payload, com.google.gson.JsonObject::class.java)
        }.getOrNull() ?: return
        val enc = env.get("enc")?.asString ?: "none"
        fun importWith(pass: String) {
            lifecycleScope.launch {
                val json = ru.mqtt.panel.data.MqttConfigShare.parseEnvelope(payload, pass)
                if (json.isFailure) {
                    Toast.makeText(this@MainActivity,
                        R.string.mqtt_share_wrong_pass, Toast.LENGTH_LONG).show()
                    return@launch
                }
                val ok = repository.importConfig(json.getOrThrow())
                Toast.makeText(this@MainActivity,
                    if (ok) R.string.mqtt_share_imported else R.string.import_error,
                    Toast.LENGTH_LONG).show()
                if (ok) {
                    // новые ClientID/креды/брокеры вступают сразу: без сброса старые
                    // клиенты жили дальше, и подключение с прежним id цеплялось
                    // к старому соединению (чужие подписки и момент подключения)
                    mqttConfigChanged()
                    recreate()
                }
            }
        }
        if (enc != "aes") { importWith(""); return }
        // сначала сохранённый пароль; не подошёл — запросить ввод
        val saved = sharePrefs.getString("pass", "") ?: ""
        val json = ru.mqtt.panel.data.MqttConfigShare.parseEnvelope(payload, saved)
        if (json.isSuccess) { importWith(saved); return }
        val input = android.widget.EditText(this).apply {
            inputType = android.text.InputType.TYPE_CLASS_TEXT or
                android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD
        }
        com.google.android.material.dialog.MaterialAlertDialogBuilder(this)
            .setTitle(R.string.mqtt_share_passphrase)
            .setView(input)
            .setPositiveButton(R.string.save) { _, _ -> importWith(input.text.toString()) }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    /** Мегабайты для строки прогресса скачивания */
    private fun fmtMb(bytes: Int): String =
        String.format(java.util.Locale.US, "%.1f МБ", bytes / 1048576.0)

    /** Настройки Яндекс Диска: ClientID + OAuth-токен */
    private fun yandexSettings() {
        val root = LayoutInflater.from(this)
            .inflate(R.layout.dialog_yandex, null)
        val etClient = root.findViewById<android.widget.EditText>(R.id.et_ya_client_id)
        val etToken = root.findViewById<android.widget.EditText>(R.id.et_ya_token)
        val cred = YandexDisk.credentials(this)
        etClient.setText(cred.clientId)
        etToken.setText(cred.token)

        root.findViewById<com.google.android.material.button.MaterialButton>(R.id.btn_ya_get_token)
            .setOnClickListener {
                val clientId = etClient.text.toString().trim()
                if (clientId.isBlank()) {
                    Toast.makeText(this, R.string.yandex_need_client, Toast.LENGTH_LONG).show()
                    return@setOnClickListener
                }
                // браузер: вход в Яндекс → согласие → редирект mqttpanel://yandex-oauth#access_token=…
                startActivity(android.content.Intent(
                    android.content.Intent.ACTION_VIEW,
                    android.net.Uri.parse(YandexDisk.authUrl(clientId))
                ))
            }

        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.yandex_settings)
            .setView(root)
            .setPositiveButton(R.string.save) { _, _ ->
                YandexDisk.saveCredentials(
                    this, etClient.text.toString().trim(), etToken.text.toString().trim()
                )
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    /** Выгрузка настроек на Яндекс Диск (если токен получен) */
    fun yandexBackup() {
        val cred = YandexDisk.credentials(this)
        if (cred.token.isBlank()) {
            Toast.makeText(this, R.string.yandex_need_token, Toast.LENGTH_LONG).show()
            yandexSettings()
            return
        }
        lifecycleScope.launch {
            val json = repository.exportConfig()
            val (ok, msg) = YandexDisk.upload(applicationContext, cred.token, json)
            if (ok) {
                // msg может уточнять, куда легла копия («папка приложения»)
                Toast.makeText(this@MainActivity,
                    getString(R.string.yandex_backup_done) + (msg ?: ""),
                    Toast.LENGTH_LONG).show()
            } else {
                // показать причину платформы (нет прав Диска, истёк токен и т.п.)
                Toast.makeText(this@MainActivity,
                    msg ?: getString(R.string.yandex_backup_failed), Toast.LENGTH_LONG).show()
            }
        }
    }

    /** Восстановление настроек из Яндекс Диска (полная замена конфигурации) */
    fun yandexRestore() {
        val cred = YandexDisk.credentials(this)
        if (cred.token.isBlank()) {
            Toast.makeText(this, R.string.yandex_need_token, Toast.LENGTH_LONG).show()
            yandexSettings()
            return
        }
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.yandex_restore)
            .setMessage(R.string.yandex_restore_confirm)
            .setPositiveButton(R.string.save) { _, _ ->
                lifecycleScope.launch {
                    val (okDl, res) = YandexDisk.download(applicationContext, cred.token)
                    if (!okDl) {
                        Toast.makeText(this@MainActivity,
                            res ?: getString(R.string.yandex_restore_empty),
                            Toast.LENGTH_LONG).show()
                        return@launch
                    }
                    val ok = repository.importConfig(res ?: "")
                    Toast.makeText(this@MainActivity,
                        if (ok) R.string.yandex_restore_done else R.string.import_error,
                        Toast.LENGTH_LONG).show()
                    if (ok) {
                        mqttConfigChanged()
                        refreshFragment()
                    }
                }
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    /** OAuth-токен Яндекс Диска из deep link: mqttpanel://yandex-oauth#access_token=… */
    private fun handleYandexOAuth(data: android.net.Uri?) {
        if (data == null || data.host != "yandex-oauth") return
        val token = Regex("access_token=([^&]+)").find(data.encodedFragment ?: "")?.groupValues?.get(1)
        if (!token.isNullOrBlank()) {
            YandexDisk.saveToken(this, token)
            Toast.makeText(this, R.string.yandex_token_saved, Toast.LENGTH_SHORT).show()
        }
    }

    override fun onNewIntent(intent: android.content.Intent) {
        super.onNewIntent(intent)
        handleYandexOAuth(intent.data)
    }

    /**
     * Авто-публикация конфига по настройке «автоматически»: при уходе
     * приложения в фон, если конфиг изменился с прошлой публикации
     * (сравнение хеша). Ручной режим не трогаем.
     */
    override fun onStop() {
        super.onStop()
        if (BuildConfig.STORE_BUILD) return
        val prefs = getSharedPreferences("mqtt_share", MODE_PRIVATE)
        if ((prefs.getString("pub", "manual") ?: "manual") != "auto") return
        lifecycleScope.launch {
            val conn = firstEnabledMqtt() ?: return@launch
            val json = repository.exportConfig()
            val hash = json.hashCode().toString()
            if (hash == prefs.getString("last_pub_hash", null)) return@launch
            val enc = prefs.getString("enc", "nosecrets") ?: "nosecrets"
            val pass = prefs.getString("pass", "") ?: ""
            val safe = if (enc == ru.mqtt.panel.data.MqttConfigShare.ENC_AES) json
                else ru.mqtt.panel.data.MqttConfigShare.stripSecrets(json)
            val payload = ru.mqtt.panel.data.MqttConfigShare.buildEnvelope(
                safe, shareDevId(), android.os.Build.MODEL, enc, pass)
            val topic = shareTopic()
            ru.mqtt.panel.data.MqttConfigShare.publishViaMqtt(conn, topic, payload)
                .onSuccess { prefs.edit().putString("last_pub_hash", hash).apply() }
        }
    }

    override fun onResume() {
        super.onResume()
        LocalBroadcastManager.getInstance(this).registerReceiver(
            statusReceiver, IntentFilter(MqttService.BROADCAST_STATUS)
        )
        // проверка новой версии ПРИ ЗАПУСКЕ приложения: если на GitHub лежит
        // более свежая — диалог «обновиться?» (предложение, не автозагрузка).
        // Раньше проверка была не чаще раза в 12 часов — новая версия могла
        // ждать сутки. Store-сборка не проверяет обновления — их ставит магазин
        val prefs = getSharedPreferences("ui", MODE_PRIVATE)
        if (!BuildConfig.STORE_BUILD && !startupUpdateCheckDone) {
            startupUpdateCheckDone = true
            checkForUpdates(manual = false)
        }
        // Первый запуск с пустой конфигурацией → демо-дашборд на публичном
        // брокере broker.emqx.io (живые значения публикует само приложение).
        // Флаг ставится при первом решении: если пользователь позже удалит все
        // подключения, демо НЕ подгружается повторно.
        if (!prefs.getBoolean("demo_decided", false)) {
            lifecycleScope.launch {
                val empty = repository.getConnections().isEmpty()
                if (empty) {
                    val json = Gson().toJson(DemoConfig.build())
                    if (repository.importConfig(json)) {
                        ImportLog.write(
                            this@MainActivity,
                            "DEMO: первый запуск — загружен демо-дашборд ${DemoConfig.DEMO_HOST}"
                        )
                        Toast.makeText(
                            this@MainActivity, R.string.demo_loaded_toast, Toast.LENGTH_LONG
                        ).show()
                        refreshFragment()
                    }
                }
                prefs.edit().putBoolean("demo_decided", true).apply()
            }
        }
    }

    override fun onPause() {
        super.onPause()
        LocalBroadcastManager.getInstance(this).unregisterReceiver(statusReceiver)
    }

    /** Вызывается кнопкой «Импорт» внизу списка подключений */
    fun showImportMenu() {
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.menu_import)
            .setItems(
                arrayOf(
                    getString(R.string.import_iot_panel),
                    getString(R.string.import_our_format)
                )
            ) { _, which ->
                val types = arrayOf("application/json", "text/plain", "*/*")
                when (which) {
                    0 -> iotImportLauncher.launch(types)
                    1 -> importLauncher.launch(types)
                }
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    /** Вызывается кнопкой «Экспорт» внизу списка подключений */
    fun exportSettings() {
        lifecycleScope.launch {
            exportedJson = repository.exportConfig()
            createDocumentLauncher.launch("mqtt-panel-config.json")
        }
    }

    private fun readUri(uri: Uri, block: (String) -> Unit) {
        try {
            val json = contentResolver.openInputStream(uri)?.use { it.readBytes().decodeToString() }
            if (json.isNullOrBlank()) {
                Toast.makeText(this, R.string.import_error, Toast.LENGTH_SHORT).show()
            } else {
                block(json)
            }
        } catch (e: Exception) {
            Toast.makeText(this, "${getString(R.string.import_error)}: ${e.message}", Toast.LENGTH_LONG).show()
        }
    }

    /** Полный путь к файлу журнала (для показа пользователю) */
    private fun shareLog() {
        val file = java.io.File(ImportLog.path(this))
        if (!file.exists() || file.length() == 0L) {
            Toast.makeText(this, R.string.log_empty, Toast.LENGTH_SHORT).show()
            return
        }
        val uri = androidx.core.content.FileProvider.getUriForFile(
            this, "$packageName.fileprovider", file
        )
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_STREAM, uri)
            putExtra(Intent.EXTRA_SUBJECT, "MQTT Panel ${appVersion()} debug log")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        startActivity(Intent.createChooser(intent, getString(R.string.share_log)))
    }

    private fun refreshFragment() {
        supportFragmentManager.beginTransaction()
            .replace(R.id.fragment_container, ConnectionListFragment.newInstance())
            .commit()
    }

    /** Версия сборки — показывается в заголовке, чтобы видеть какой APK установлен */
    fun appVersion(): String = try {
        packageManager.getPackageInfo(packageName, 0).versionName ?: "?"
    } catch (e: Exception) {
        "?"
    }
}
