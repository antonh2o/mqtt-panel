package ru.mqtt.panel.data

import java.io.Serializable

/**
 * Модель подключения к MQTT-брокеру.
 * Аналог конфигурации соединения в IoT MQTT Panel.
 */
data class MqttConnection(
    val id: Long = 0,
    var name: String = "",
    var host: String = "broker.emqx.io",
    var port: Int = 1883,
    var username: String = "",
    var password: String = "",
    var ssl: Boolean = false,
    var websocket: Boolean = false,
    var keepAlive: Int = 60,
    var cleanSession: Boolean = true,
    var clientId: String = "",
    // true — «подключение» это аккаунт Народного Мониторинга: поля host/port и
    // MQTT-настройки не используются, дашборд опрашивает api.narodmon.ru
    var narodmon: Boolean = false,
    // true — демо-подключение на публичный брокер (первый запуск): сам
    // публикует правдоподобные значения датчиков на свои топики и сразу
    // их показывает — живой дашборд без настроек и ключей
    var demo: Boolean = false,
    // личный API-ключ narodmon.ru («Мои приложения»); у каждого пользователя свой,
    // лимит платформы считается на ключ и IP — поэтому в код приложения не зашит
    var apiKey: String = "",
    // префикс тем устройства (например antonh2o/tuwa3): ограничивает сканер
    // топиков этим устройством; пусто — сканер слушает весь брокер (#)
    var topicPrefix: String = "",
    // выключатель подключения на главном экране: выключенное остаётся в списке,
    // но при входе в дашборд не подключается автоматически и не считается
    // активным. По умолчанию всё включено (конфиги до 0.2.71 поля не знают).
    var enabled: Boolean = true,
    // Предупреждение «данные не приходят»: сколько минут тишины терпим, прежде
    // чем сообщить (уведомление + жёлтый статус). 0 — не предупреждать.
    // У устройств с длинным интервалом отчёта (раз в 5 минут) порог задают
    // с запасом, иначе предупреждение вспыхивает на каждом цикле.
    // Nullable: конфиги до 0.2.91 поля не знают — дефолт подставляет fixIds.
    var staleWarnMin: Int? = NoDataWatch.DEFAULT_MINUTES,
    // --- История из Grafana (только для MQTT-подключений): живые точки
    // остаются из MQTT, история чипов 1d/1w/1m/1y тянется из InfluxDB
    // через POST {ghUrl}/api/ds/query. Включено = ghUrl + ghDsUid +
    // ghMeasurement непустые. Настраивается ОДИН раз на подключение и
    // действует на все графики; значение тега = тема подписки/серии.
    var ghUrl: String? = null,
    var ghUser: String? = null,
    var ghPass: String? = null,
    var ghDsUid: String? = null,
    var ghMeasurement: String? = null,
    var ghField: String? = null,
    var ghTagKey: String? = null
) : Serializable {

    constructor() : this(0)

    /** Grafana включена для этого подключения */
    fun grafanaEnabled(): Boolean =
        !ghUrl.isNullOrBlank() && !ghDsUid.isNullOrBlank() && !ghMeasurement.isNullOrBlank()

    fun getScheme(): String {
        return when {
            websocket && ssl -> "wss"
            websocket -> "ws"
            ssl -> "ssl"
            else -> "tcp"
        }
    }

    fun isValid(): Boolean {
        return name.isNotBlank() && host.isNotBlank()
    }
}
