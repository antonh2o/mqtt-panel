package ru.mqtt.panel.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Typeface
import android.util.AttributeSet
import android.view.ScaleGestureDetector
import android.view.View
import ru.mqtt.panel.R
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.pow
import kotlin.math.sqrt

/**
 * Линейный график (замена AndroidPlot из narmon-client).
 * Точки хранятся с временем передачи: линия рисуется по шкале времени,
 * каждая точка измерения — кружок, снизу подписи времени.
 *
 * Два режима:
 *  - однолинейный (addValue/lineColor) — как раньше;
 *  - многолинейный (setMultiSeries/addMultiTimePoint) — серии MULTI_CHART-панели,
 *    масштаб общий по всем линиям, заливка не рисуется.
 */
class ChartView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    /** Точка измерения: время передачи (мс) и значение */
    data class TimePoint(val t: Long, val v: Float)

    /** Линия графика: свой цвет и свой буфер точек */
    private class Series(val color: Int) {
        val points = ArrayDeque<TimePoint>()
    }

    private val series = mutableListOf<Series>()

    var maxPoints: Int = 50
        set(value) {
            field = value.coerceIn(5, 500)
            series.forEach { trim(it) }
            invalidate()
        }

    /** Цвет линии однолинейного режима (как topic color в IoT MQTT Panel) */
    var lineColor: Int = DEFAULT_COLOR
        set(value) {
            field = value
            linePaint.color = value
            fillPaint.color = withAlpha(value, FILL_ALPHA)
            gridPaint.color = withAlpha(value, GRID_ALPHA)
            scalePaint.color = withAlpha(value, TEXT_ALPHA)
            if (series.size == 1) {
                val old = series[0]
                series[0] = Series(value).also { it.points.addAll(old.points) }
            }
            invalidate()
        }

    /** Показывать подписи min/max по левой оси */
    var showScale: Boolean = true
        set(value) {
            field = value
            invalidate()
        }

    /**
     * Подписи осей в стиле matplotlib (анатомия классического графика):
     * подпись оси X под метками времени, подпись оси Y (единицы измерения)
     * повёрнута слева от шкалы. На карточках выключено — там каждая точка
     * высоты на счету; включается на полном экране.
     */
    var axisLabels: Boolean = false
        set(value) {
            field = value
            invalidate()
        }

    /** Текст подписи оси X («Время»); пусто — не рисуется */
    var xLabel: String = ""
        set(value) {
            field = value
            invalidate()
        }

    /** Текст подписи оси Y (единицы измерения панели); пусто — не рисуется */
    var yLabel: String = ""
        set(value) {
            field = value
            invalidate()
        }

    /**
     * Динамическая раскраска линии по значению (диапазон мин→середина→макс
     * панели): каждый сегмент и каждая точка красятся цветом своего значения.
     * null — линия рисуется одним цветом (lineColor / цвет серии).
     */
    var valueColorizer: ((Float) -> Int)? = null

    /**
     * Масштаб подсказки под пальцем. На полноэкранном графике значения
     * мелкие на большом экране — там подсказка увеличивается в 4 раза,
     * на карточке остаётся компактной.
     */
    var tooltipScale: Float = 1f
        set(value) {
            field = value.coerceIn(1f, 6f)
            bubbleTextPaint.textSize = 16f * density * field
            invalidate()
        }

    /** Суффикс единиц измерения в подсказке («°C», «W»), как на карточке */
    var unitSuffix: String = ""
        set(value) {
            field = value
            invalidate()
        }

    /** Двухпальцевый пинч — масштаб по времени (включается на графиках) */
    var zoomEnabled: Boolean = false

    /** Признак активного масштаба (для кнопки «сброс» на полном экране) */
    var isZoomed: Boolean = false
        private set

    /** Вызывается при изменении масштаба: true — приближено, false — весь период */
    var onZoomChanged: ((Boolean) -> Unit)? = null

    /** Строка легенды поверх графика: цвет точки/значения, подпись серии
     *  и её текущее значение (может быть пустым — показывается только подпись) */
    data class OverlayRow(
        val color: Int,
        val label: String,
        val value: String,
        /** индекс серии в ChartView; -1 — совпадает с позицией строки */
        val seriesIndex: Int = -1
    )

    /** Строки легенды в плашке в левом верхнем углу поля графика.
     *  Плашка рисуется на канве ДО перекрестия — маркер, линия и пузырь
     *  подсказки всегда ПОВЕРХ неё (требование владельца). Пусто — плашки нет */
    var overlayRows: List<OverlayRow> = emptyList()
        set(value) {
            field = value
            invalidate()
        }

    /** Кегль текста плашки, sp: карточка мультиграфика 13, полный экран 17 */
    var overlayTextSize: Float = 12f
        set(value) {
            field = value
            invalidate()
        }

    /** Фактическая зона плашки (заполняется при отрисовке): пузырь
     *  перекрестия сдвигается в свободную зону рядом и её не накрывает */
    private val overlayPlate = android.graphics.RectF()

    /** Активно касание графика — плашка полупрозрачно приглушается,
     *  чтобы линия/маркер/пузырь перекрестия читались поверх неё */
    private var touchActive = false

    private val density = resources.displayMetrics.density

    private val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2f * density
        strokeCap = Paint.Cap.ROUND
        color = DEFAULT_COLOR
    }

    private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = DEFAULT_COLOR
    }

    private val gridPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.8f * density
        color = withAlpha(DEFAULT_COLOR, GRID_ALPHA)
    }

    /** Рамка-оси вокруг поля графика и основные тики (matplotlib spines/ticks) */
    private val framePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1f * density
        color = withAlpha(NEUTRAL_COLOR, 130)
    }

    /** Канвенная плашка легенды: подписи серий, время последней передачи */
    private val overlayTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = 12f * density
    }
    private val overlayBoldPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = 12f * density
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
    }
    private val overlayDotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val overlayPlatePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }

    /** Тонкая рамка чипа легенды цветом серии — строка читается как «своя» */
    private val overlayBorderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1f * density
    }

    /** Дополнительная (minor) сетка: тоньше и бледнее основной, сплошная */
    private val minorPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 0.75f * density
        color = withAlpha(NEUTRAL_COLOR, 42)
    }

    /** Пунктир для сетки (как в референсе Народмон): короткое тире + пробел */
    private val dash = android.graphics.DashPathEffect(floatArrayOf(5f * density, 5f * density), 0f)

    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = withAlpha(DEFAULT_COLOR, FILL_ALPHA)
    }

    private val scalePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = 11f * density
        color = withAlpha(DEFAULT_COLOR, TEXT_ALPHA)
    }

    private val timePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = 10.5f * density
        color = withAlpha(NEUTRAL_COLOR, 100)
        textAlign = Paint.Align.CENTER
    }

    /** Граница «данные до …» у устаревшего графика: янтарный пунктир + подпись */
    private val staleLinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.25f * density
        color = 0xFFF9A825.toInt()
        alpha = 150
        pathEffect = dash
    }
    private val staleTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = 10f * density
        color = 0xFFF9A825.toInt()
        alpha = 215
    }
    private val staleTimeFormat = java.text.SimpleDateFormat("dd.MM HH:mm", java.util.Locale.getDefault())

    private val path = Path()
    private val fillPath = Path()

    // --- подсказка под пальцем (крестовина) ---
    private var touchT: Long? = null
    private var layoutGutter = 0f
    private var layoutW = 0f
    private var layoutH = 0f
    private var layoutTMin = 0L
    private var layoutSpan = 1L

    // --- пинч-масштаб по времени ---
    private var zoomMinT: Long? = null
    private var zoomMaxT: Long? = null
    private var scaleStartMin = 0L
    private var scaleStartMax = 0L
    private var scaleStartFocusX = 0f
    /** Жест начался как двухпальцевый: не превращаем его в крестовину/свайп */
    private var scaleWasActive = false

    private val crossPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        // 1dp на карточке было почти не видно — крестовина терялась на сетке
        strokeWidth = 1.8f * density
        color = withAlpha(NEUTRAL_COLOR, 70)
    }

    private val bubblePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = 0xE6212124.toInt()
    }

    private val bubbleTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = 16f * density
        color = Color.WHITE
    }

    /**
     * Тёмная ли подложка под графиком: цвета пузыря подсказки и крестовины
     * инвертируются (тёмная тема — тёмная плашка и светлый текст, светлая —
     * белая плашка и тёмный текст, иначе белый текст на белой карточке
     * просто не виден)
     */
    var tooltipDark = true
        set(value) {
            field = value
            bubblePaint.color = if (value) 0xE6212124.toInt() else 0xF2FFFFFF.toInt()
            bubbleTextPaint.color = if (value) Color.WHITE else 0xFF1B261D.toInt()
            invalidate()
        }

    private val markerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.WHITE
    }

    private val scaleDetector = ScaleGestureDetector(context,
        object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScaleBegin(detector: ScaleGestureDetector): Boolean {
                if (!zoomEnabled) return false
                val full = fullTimeRange() ?: return false
                val curMin = (zoomMinT ?: full.first).coerceIn(full.first, full.second)
                val curMax = (zoomMaxT ?: full.second).coerceIn(full.first, full.second)
                if (curMax - curMin < 1000L || layoutW <= 0f) return false
                scaleStartMin = curMin
                scaleStartMax = curMax
                scaleStartFocusX = detector.focusX
                scaleWasActive = true
                touchT = null
                invalidate()
                return true
            }

            override fun onScale(detector: ScaleGestureDetector): Boolean {
                val full = fullTimeRange() ?: return false
                if (layoutW <= 0f) return false
                val fullSpan = (full.second - full.first).toDouble()
                if (fullSpan <= 0.0) return false
                val startSpan = (scaleStartMax - scaleStartMin).toDouble()
                val minSpan = maxOf(60_000.0, fullSpan / 1000.0)
                var newSpan = (startSpan / detector.scaleFactor).coerceIn(minSpan, fullSpan)
                val ratio = (((scaleStartFocusX - layoutGutter) / layoutW)
                    .coerceIn(0f, 1f)).toDouble()
                val anchorT = scaleStartMin + startSpan * ratio
                var newMin = anchorT - newSpan * ratio
                // панорама двумя пальцами: фокус сместился — сдвигаем окно
                val panDelta = (detector.focusX - scaleStartFocusX) / layoutW * newSpan
                newMin -= panDelta
                // не выпускаем окно за пределы всего периода
                newMin = newMin.coerceIn(full.first.toDouble(), full.second - newSpan)
                if (newSpan >= fullSpan * 0.995) {
                    // растянули обратно на весь период — масштаб снят
                    zoomMinT = null
                    zoomMaxT = null
                } else {
                    zoomMinT = newMin.toLong()
                    zoomMaxT = (newMin + newSpan).toLong()
                }
                isZoomed = zoomMinT != null
                onZoomChanged?.invoke(isZoomed)
                invalidate()
                return true
            }
        })

    /** Полный диапазон времени по всем точкам (null — данных нет) */
    private fun fullTimeRange(): Pair<Long, Long>? {
        var minT = Long.MAX_VALUE
        var maxT = Long.MIN_VALUE
        series.forEach { s -> s.points.forEach { p ->
            if (p.t < minT) minT = p.t
            if (p.t > maxT) maxT = p.t
        } }
        if (maxT <= minT) return null
        return minT to maxT
    }

    /** Снять пинч-масштаб (смена периода, кнопка «сброс») */
    fun resetZoom() {
        if (zoomMinT == null && zoomMaxT == null) return
        zoomMinT = null
        zoomMaxT = null
        isZoomed = false
        onZoomChanged?.invoke(false)
        invalidate()
    }

    /** Сбросить крестовину (например, при смене периода или уходе с графика) */
    fun clearTouchHighlight() {
        if (touchT != null) {
            touchT = null
            invalidate()
        }
    }

    /**
     * Горизонтальный свайп по графику: -1 — предыдущий период, +1 — следующий.
     * Живёт здесь, а не в OnTouchListener снаружи: касание по графику должно
     * одновременно показывать значение под пальцем и не мешать вертикальной
     * прокрутке списка (её забирает RecyclerView через ACTION_CANCEL).
     */
    var onPeriodSwipe: ((Int) -> Unit)? = null

    private var downX = 0f
    private var downY = 0f

    /** Протяжка пошла (палец уведён по горизонтали заметно дальше порога
     *  касания) — это свайп периода: крестовину гасим, чтобы не мигала */
    private var swipeArmed = false

    override fun onTouchEvent(event: android.view.MotionEvent): Boolean {
        if (series.none { it.points.size >= 2 } || layoutSpan <= 0L || layoutW <= 0f) {
            return super.onTouchEvent(event)
        }
        // Пинч живёт параллельно одиночным жестам: детектор видит все события,
        // но перехватывает управление только когда реально начал масштабирование.
        if (zoomEnabled) scaleDetector.onTouchEvent(event)
        if (scaleDetector.isInProgress || (scaleWasActive && event.actionMasked ==
                android.view.MotionEvent.ACTION_MOVE)) {
            parent?.requestDisallowInterceptTouchEvent(true)
            return true
        }
        when (event.actionMasked) {
            android.view.MotionEvent.ACTION_DOWN -> {
                downX = event.x
                downY = event.y
                swipeArmed = false
                scaleWasActive = false
                touchActive = true
                invalidate()
                // крестовину НЕ показываем сразу: короткое касание-«протяжка»
                // не должно мелькать значением — разделение жестов честное:
                // удержание/ведение = крестовина, резкий широкий жест = свайп
                return true
            }
            android.view.MotionEvent.ACTION_MOVE -> {
                // Вертикальное движение — это прокрутка списка: отдаём жест
                // родителю (он пришлёт CANCEL, крестовина уберётся). Иначе
                // держим жест ourselves, чтобы крестовина не мигала.
                val dx = abs(event.x - downX)
                val dy = abs(event.y - downY)
                if (dy > 12f * density && dy > dx * 1.5f) {
                    touchT = null
                    invalidate()
                    parent?.requestDisallowInterceptTouchEvent(false)
                    return false
                }
                // медленное ведение пальцем (до порога свайпа) — это выбор точки:
                // крестовина следует за пальцем; отпущено — останется на месте.
                // Гасим крестовину только когда протяжка явно превысила порог
                // свайпа (60dp) — тогда UP переключит период
                if (dx > 60f * density) {
                    swipeArmed = true
                    if (touchT != null) {
                        touchT = null
                        invalidate()
                    }
                    return true
                }
                parent?.requestDisallowInterceptTouchEvent(true)
                if (!swipeArmed) showAt(event.x)
                return true
            }
            android.view.MotionEvent.ACTION_UP -> {
                touchActive = false
                invalidate()
                if (scaleWasActive) {
                    scaleWasActive = false
                    parent?.requestDisallowInterceptTouchEvent(false)
                    return true
                }
                val dx = event.x - downX
                val dy = event.y - downY
                parent?.requestDisallowInterceptTouchEvent(false)
                val minDx = 60f * density
                if (swipeArmed && onPeriodSwipe != null &&
                    abs(dx) > minDx && abs(dx) > abs(dy) * 1.5f
                ) {
                    touchT = null
                    invalidate()
                    onPeriodSwipe?.invoke(if (dx < 0) 1 else -1)
                    return true
                }
                // тап или отпускание после лёгкого ведения — показать и ОСТАВИТЬ
                // крестовину в точке отпускания (значения видны и после ухода
                // пальца; уберётся сменой периода или новым свайпом)
                if (!swipeArmed) showAt(event.x)
                return true
            }
            android.view.MotionEvent.ACTION_CANCEL -> {
                scaleWasActive = false
                touchT = null
                invalidate()
                touchActive = false
                invalidate()
                parent?.requestDisallowInterceptTouchEvent(false)
                return false
            }
        }
        return super.onTouchEvent(event)
    }

    private fun showAt(px: Float) {
        val clamped = px.coerceIn(layoutGutter, layoutGutter + layoutW)
        touchT = layoutTMin + ((clamped - layoutGutter) / layoutW * layoutSpan).toLong()
        invalidate()
    }

    // --- однолинейный режим ---

    fun addValue(value: Float) {
        addTimePoint(System.currentTimeMillis(), value)
    }

    fun clear() {
        series.forEach { it.points.clear() }
        invalidate()
    }

    // --- многолинейный режим ---

    /** Переключение на N серий с заданными цветами; пустой список = однолинейный режим */
    fun setMultiSeries(colors: List<Int>) {
        series.clear()
        if (colors.isEmpty()) {
            series.add(Series(lineColor))
        } else {
            colors.forEach { series.add(Series(it)) }
            // сетка и шкала нейтральные: цвет одной линии ничего не должен выделять
            gridPaint.color = withAlpha(NEUTRAL_COLOR, GRID_ALPHA)
            scalePaint.color = withAlpha(NEUTRAL_COLOR, TEXT_ALPHA)
        }
        invalidate()
    }

    fun addMultiValue(index: Int, value: Float) {
        addMultiTimePoint(index, System.currentTimeMillis(), value)
    }

    /** Точка с явным временем передачи (для истории из кэша и платформенных time) */
    /** Атомарно заменить все точки первой серии (полноэкранный просмотр) */
    fun setPoints(points: List<TimePoint>) {
        if (series.size != 1) {
            series.clear()
            series.add(Series(lineColor))
        }
        series[0].points.clear()
        points.forEach { p ->
            if (!p.v.isNaN() && !p.v.isInfinite()) series[0].points.addLast(p)
        }
        trim(series[0])
        invalidate()
    }

    /** Атомарно заменить точки одной серии мультиграфика */
    fun setMultiPoints(index: Int, points: List<TimePoint>) {
        if (index !in series.indices) return
        series[index].points.clear()
        points.forEach { p ->
            if (!p.v.isNaN() && !p.v.isInfinite()) series[index].points.addLast(p)
        }
        trim(series[index])
        invalidate()
    }

    fun addTimePoint(t: Long, value: Float) {
        if (value.isNaN() || value.isInfinite()) return
        if (series.size != 1) {
            series.clear()
            series.add(Series(lineColor))
        }
        addPoint(series[0], TimePoint(t, value))
    }

    fun addMultiTimePoint(index: Int, t: Long, value: Float) {
        if (value.isNaN() || value.isInfinite()) return
        if (index !in series.indices) return
        addPoint(series[index], TimePoint(t, value))
    }

    private fun addPoint(s: Series, point: TimePoint) {
        s.points.addLast(point)
        trim(s)
        invalidate()
    }

    private fun trim(s: Series) {
        while (s.points.size > maxPoints) s.points.removeFirst()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val timeLabelsH = 17f * density
        // под подписью оси X резервируется отдельная строка (полный экран)
        val axisH = if (axisLabels) 11f * density else 0f
        val h = height - timeLabelsH - axisH

        val drawable = series.filter { it.points.size >= 2 }
        if (drawable.isEmpty()) {
            // без данных — каркас из пунктирных линий во всю ширину: подписей
            // оси ещё нет, левое поле не нужно (карточка не «пустеет»)
            gridPaint.pathEffect = dash
            for (i in 1..3) {
                val gy = h * i / 4f
                canvas.drawLine(0f, gy, width.toFloat(), gy, gridPaint)
            }
            for (i in 1..3) {
                val gx = width * i / 4f
                canvas.drawLine(gx, 0f, gx, h, gridPaint)
            }
            gridPaint.pathEffect = null
            canvas.drawRect(0.5f, 0.5f, width - 0.5f, h - 0.5f, framePaint)
            return
        }

        // общий масштаб по значениям и по времени — линии не разъезжаются
        var minV = Float.MAX_VALUE
        var maxV = -Float.MAX_VALUE
        var tMin = Long.MAX_VALUE
        var tMax = Long.MIN_VALUE
        drawable.forEach { s -> s.points.forEach { p ->
            if (p.v < minV) minV = p.v
            if (p.v > maxV) maxV = p.v
            if (p.t < tMin) tMin = p.t
            if (p.t > tMax) tMax = p.t
        } }
        if (tMax == tMin) tMax = tMin + 1

        // ДАННЫЕ УСТАРЕЛИ: последняя точка старше max(10% диапазона, 10 мин) —
        // ось продлевается до «сейчас», чтобы кривая занимала левую часть, а
        // простой времени справа был виден (раньше кривая всегда растягивалась
        // на всю ширину и выглядела свежей, даже кончившись вчера днём).
        val dataTMax = tMax
        val staleBoundary = run {
            val gap = maxOf((tMax - tMin) / 10, 10 * 60_000L)
            System.currentTimeMillis() - dataTMax > gap
        }
        if (staleBoundary) tMax = System.currentTimeMillis()
        if (tMax == tMin) tMax = tMin + 1

        // Пинч-масштаб: рисуем только выбранное окно времени и подгоняем
        // вертикальную шкалу под точки внутри него (иначе кривая прилипает
        // к низу графика). Окно всегда зажато в полном диапазоне данных.
        var viewTMin = tMin
        var viewTMax = tMax
        val zMin = zoomMinT
        val zMax = zoomMaxT
        if (zMin != null && zMax != null) {
            if (zMax - zMin >= 1000L) {
                viewTMin = zMin.coerceIn(tMin, tMax)
                viewTMax = zMax.coerceIn(tMin, tMax)
                if (viewTMax - viewTMin >= 1000L && viewTMax < tMax) {
                    // и вертикальный масштаб — по видимым точкам
                    var vMin = Float.MAX_VALUE
                    var vMax = -Float.MAX_VALUE
                    drawable.forEach { s -> s.points.forEach { p ->
                        if (p.t in viewTMin..viewTMax) {
                            if (p.v < vMin) vMin = p.v
                            if (p.v > vMax) vMax = p.v
                        }
                    } }
                    if (vMax > vMin) {
                        minV = vMin
                        maxV = vMax
                    }
                }
            } else {
                zoomMinT = null
                zoomMaxT = null
                isZoomed = false
            }
        }
        if (abs(maxV - minV) < 1e-6f) {
            minV -= 1f
            maxV += 1f
        }

        // «Красивые» границы шкалы: шаг 1/2/5 × 10^n — сетка и подписи
        // попадают на ровные значения (как в референсе Народмон: 2/0/-2/-4)
        val rawStep = (maxV - minV) / 3f
        val mag = 10.0.pow(floor(ln(rawStep) / ln(10.0)))
        val norm = rawStep / mag
        val niceMult = when {
            norm <= 1.0 -> 1.0
            norm <= 2.0 -> 2.0
            norm <= 5.0 -> 5.0
            else -> 10.0
        }
        val step = (niceMult * mag).toFloat()
        val niceMin = floor(minV / step) * step
        val niceMax = ceil(maxV / step) * step
        val range = niceMax - niceMin

        // Левое поле — по ФАКТИЧЕСКИМ подписям уровней оси (самая широкая
        // метка + запас): раньше резервировали ширину «-0000.02» всегда —
        // на температурах оставался большой пустой отступ слева
        var labelMaxW = 0f
        var lv = niceMin
        while (lv <= niceMax + step / 2) {
            labelMaxW = maxOf(labelMaxW, scalePaint.measureText(format(lv)))
            lv += step
        }
        // ПОДПИСИ ВЕРТИКАЛЬНОЙ ШКАЛЫ — СПРАВА от поля графика (по решению
        // владельца): цифры уровней и повёрнутая подпись единиц живут в
        // правой колонке, слева поле графика начинается почти от края
        val axisR = if (axisLabels) 16f * density else 0f
        val numZone = if (showScale) labelMaxW + 5f * density else 0f
        val gutter = 2f * density
        val w = width - gutter - numZone - axisR
        if (w <= 0f) return
        val topPad = if (showScale) 10f * density else 4f
        val usableH = h - topPad - 4f * density

        fun x(t: Long) = gutter + (t - viewTMin).toFloat() / (viewTMax - viewTMin) * w
        fun y(v: Float) = h - (v - niceMin) / range * usableH - 4f * density

        // ДОПОЛНИТЕЛЬНАЯ (minor) сетка в стиле matplotlib: тонкие сплошные
        // линии в половине шага major-уровней (по вертикали) и в промежутках
        // четвертей ширины (по горизонтали). Гуще 2 подразделений на телефоне
        // превращается в шум.
        var half = niceMin + step / 2f
        while (half < niceMax) {
            val gy = y(half)
            if (gy in 0f..h) canvas.drawLine(gutter, gy, gutter + w, gy, minorPaint)
            half += step
        }
        for (k in 1..7 step 2) {
            val gx = gutter + w * k / 8f
            canvas.drawLine(gx, 0f, gx, h, minorPaint)
        }

        // Сетка: горизонтальные пунктирные линии по «красивым» уровням шкалы
        // с подписью значения прямо на линии + вертикальные по отметкам времени.
        gridPaint.pathEffect = dash
        var level = niceMin
        while (level <= niceMax + step / 2) {
            val gy = y(level)
            if (gy in 0f..h) {
                canvas.drawLine(gutter, gy, gutter + w, gy, gridPaint)
                // цифра уровня — справа от поля графика (major tick тоже там)
                scalePaint.textAlign = Paint.Align.LEFT
                canvas.drawText(format(level), gutter + w + 3f * density, gy + 3.5f * density, scalePaint)
                if (showScale) canvas.drawLine(gutter + w, gy, gutter + w + 3.5f * density, gy, framePaint)
            }
            level += step
        }
        // дополнительный (minor) тик на правом крае — короче, в половине шага
        if (showScale) {
            half = niceMin + step / 2f
            while (half < niceMax) {
                val gy = y(half)
                if (gy in 0f..h) canvas.drawLine(gutter + w, gy, gutter + w + 2f * density, gy, framePaint)
                half += step
            }
        }

        // ВЕРТИКАЛЬНАЯ СЕТКА рисуется ВСЕГДА, фиксированным шагом (четверти
        // ширины) — как в режиме «нет данных» выше. Раньше вертикали зависели
        // от подписей времени: на коротких периодах (час) и на узких карточках
        // подписи не влезали и сетка исчезала целиком — графики выглядели
        // «без сетки». Подписи времени при этом остаются по «красивым»
        // моментам (midTicks) — сетка это фон, привязки к подписям не требует.
        for (i in 1..3) {
            val gx = gutter + i * w / 4f
            canvas.drawLine(gx, 0f, gx, h, gridPaint)
        }

        // вертикальные линии — в тех же позициях, что подписи времени снизу.
        // Число меток ограничено шириной подписи: «14:21:27» при шаге на глаз
        // наезжала на соседнюю, подписи шли внахлёст.
        val span = viewTMax - viewTMin
        val labelW = timePaint.measureText(ChartTimeFormat.label(span, viewTMax))
        val minStepPx = labelW + 8f * density
        val vSteps = if (span > 60_000L && minStepPx > 0f) {
            maxOf(0, (w / minStepPx).toInt() - 1).coerceAtMost(12)
        } else 0
        // Промежуточные метки: без повторов подписи (на неделе соседние метки
        // дают одно и то же «15.11») и без наезда на уже поставленную.
        val midTicks = ArrayList<Pair<Float, Long>>()
        var lastText = ChartTimeFormat.label(span, viewTMin)
        var lastRight = gutter + labelW + 4f * density
        for (i in 1..vSteps) {
            val gx = gutter + i * w / (vSteps + 1)
            val t = viewTMin + i * span / (vSteps + 1)
            val text = ChartTimeFormat.label(span, t)
            if (text == lastText) continue
            if (gx - labelW / 2 < lastRight) continue
            midTicks += gx to t
            lastText = text
            lastRight = gx + labelW / 2 + 4f * density
        }
        // правая крайняя подпись приоритетнее последней промежуточной:
        // снимаем её, если она повторяет текст правой или наезжает на неё
        val rightText = ChartTimeFormat.label(span, viewTMax)
        while (midTicks.isNotEmpty()) {
            val (gx, t) = midTicks.last()
            val clash = gutter + w - labelW < gx + labelW / 2 + 4f * density ||
                ChartTimeFormat.label(span, t) == rightText
            if (!clash) break
            midTicks.removeAt(midTicks.lastIndex)
        }
        gridPaint.pathEffect = null
        scalePaint.textAlign = Paint.Align.LEFT
        drawable.forEach { s ->
            // Линия по сегментам: с динамической раскраской каждый сегмент и каждая
            // точка красятся цветом своего значения; иначе — одним цветом серии.
            if (valueColorizer != null) {
                var prev = s.points.first()
                for (i in 1 until s.points.size) {
                    val cur = s.points[i]
                    val color = valueColorizer!!((prev.v + cur.v) / 2)
                    linePaint.color = color
                    path.reset()
                    path.moveTo(x(prev.t), y(prev.v))
                    path.lineTo(x(cur.t), y(cur.v))
                    canvas.drawPath(path, linePaint)
                    // заливка только у одиночной линии
                    if (series.size == 1) {
                        fillPath.reset()
                        fillPath.moveTo(x(prev.t), y(prev.v))
                        fillPath.lineTo(x(cur.t), y(cur.v))
                        fillPath.lineTo(x(cur.t), h)
                        fillPath.lineTo(x(prev.t), h)
                        fillPath.close()
                        fillPaint.color = withAlpha(color, FILL_ALPHA)
                        canvas.drawPath(fillPath, fillPaint)
                    }
                    prev = cur
                }
            } else {
                path.reset()
                var firstX = 0f
                var lastX = 0f
                s.points.forEachIndexed { i, p ->
                    val px = x(p.t)
                    val py = y(p.v)
                    if (i == 0) path.moveTo(px, py) else path.lineTo(px, py)
                    if (i == 0) firstX = px
                    lastX = px
                }
                linePaint.color = s.color
                // заливка только у одиночной линии: у нескольких она мутит график
                if (series.size == 1) {
                    fillPath.reset()
                    fillPath.moveTo(firstX, h)
                    s.points.forEach { p -> fillPath.lineTo(x(p.t), y(p.v)) }
                    fillPath.lineTo(lastX, h)
                    fillPath.close()
                    fillPaint.color = withAlpha(s.color, FILL_ALPHA)
                    canvas.drawPath(fillPath, fillPaint)
                }
                canvas.drawPath(path, linePaint)
            }
            // точки измерений — цветом своего значения
            s.points.forEach { p ->
                dotPaint.color = valueColorizer?.invoke(p.v) ?: s.color
                canvas.drawCircle(x(p.t), y(p.v), 2.2f * density, dotPaint)
            }
        }

        // шкала времени: крайние метки + промежуточные с тем же шагом, что у сетки
        val labelY = h + timeLabelsH - 3f * density
        timePaint.textAlign = Paint.Align.LEFT
        canvas.drawText(ChartTimeFormat.label(span, viewTMin), gutter, labelY, timePaint)
        timePaint.textAlign = Paint.Align.CENTER
        midTicks.forEach { (gx, t) ->
            canvas.drawText(ChartTimeFormat.label(span, t), gx, labelY, timePaint)
        }
        timePaint.textAlign = Paint.Align.RIGHT
        canvas.drawText(ChartTimeFormat.label(span, viewTMax), gutter + w, labelY, timePaint)

        // РАМКА-ОСИ (spines) вокруг поля графика — рисуется поверх данных,
        // как в matplotlib; и ТИКИ по нижнему краю: основные на краях и
        // четвертях (совпадают с major-сеткой), дополнительные — в промежутках
        canvas.drawLine(gutter + 0.5f, 0f, gutter + 0.5f, h, framePaint)
        canvas.drawLine(gutter + w - 0.5f, 0f, gutter + w - 0.5f, h, framePaint)
        canvas.drawLine(gutter, 0.5f, gutter + w, 0.5f, framePaint)
        canvas.drawLine(gutter, h - 0.5f, gutter + w, h - 0.5f, framePaint)
        for (i in 0..4) {
            val gx = gutter + w * i / 4f
            canvas.drawLine(gx, h, gx, h + 3.5f * density, framePaint)
        }
        for (k in 1..7 step 2) {
            val gx = gutter + w * k / 8f
            canvas.drawLine(gx, h, gx, h + 2f * density, framePaint)
        }

        // ГРАНИЦА «данные до …»: янтарный пунктир у последней точки + подпись
        // в освободившейся правой зоне (если она там не помещается — слева
        // от линии). Не рисуется в зуме: окно может не включать границу.
        if (staleBoundary) {
            val bx = x(dataTMax)
            if (bx in gutter..gutter + w) {
                canvas.drawLine(bx, 0f, bx, h, staleLinePaint)
                val text = context.getString(
                    R.string.chart_stale_until,
                    staleTimeFormat.format(java.util.Date(dataTMax))
                )
                val tw = staleTextPaint.measureText(text)
                // подпись справа от линии, у НИЖНЕГО края пустой зоны: правый
                // верх канваса занимает время последней передачи самой карточки
                staleTextPaint.textAlign = Paint.Align.LEFT
                val tx = if (bx + 8f * density + tw < gutter + w - 4f * density) {
                    bx + 8f * density
                } else {
                    staleTextPaint.textAlign = Paint.Align.RIGHT
                    bx - 8f * density
                }
                canvas.drawText(text, tx, h - 5f * density, staleTextPaint)
            }
        }

        // ПОДПИСИ ОСЕЙ (полный экран): X — «Время» по центру под метками,
        // Y — единицы измерения повёрнутой строкой СПРАВА от поля графика
        if (axisLabels) {
            if (xLabel.isNotBlank()) {
                timePaint.textAlign = Paint.Align.CENTER
                canvas.drawText(xLabel, gutter + w / 2f, labelY + axisH * 0.8f, timePaint)
            }
            if (yLabel.isNotBlank() && axisR > 0f) {
                val cx = gutter + w + numZone + axisR * 0.5f
                val cy = h / 2f
                canvas.save()
                canvas.rotate(-90f, cx, cy)
                timePaint.textAlign = Paint.Align.CENTER
                canvas.drawText(yLabel, cx, cy + scalePaint.textSize * 0.35f, timePaint)
                canvas.restore()
            }
        }

        // запоминаем геометрию: по ней переводим касание в момент времени
        layoutGutter = gutter
        layoutW = w
        layoutH = h
        layoutTMin = viewTMin
        layoutSpan = span

        // Подписи линий — ДО перекрестия: маркер, линия и пузырь подсказки
        // всегда рисуются ПОВЕРХ них (требование владельца)
        drawOverlayLabels(canvas, gutter, w, h, ::x, ::y, viewTMin, viewTMax)
        drawTouchHighlight(canvas, gutter, w, h, viewTMin, span, ::x, ::y)
    }

    /**
     * Подписи линий ПОВЕРХ графика у их левого края (вместо списка в плашке):
     * каждая серия подписывается у своей линии — «1. Дома 21.4 °C» в цвете
     * серии на полупрозрачной подложке. Рисуются ДО перекрестия и приглушаются
     * при активном касании — перекрестие всегда читается поверх них.
     * Подписи расставляются по вертикали без наложения (жадный разъезд).
     */
    private fun drawOverlayLabels(
        canvas: Canvas,
        gutter: Float,
        w: Float,
        h: Float,
        x: (Long) -> Float,
        y: (Float) -> Float,
        tMin: Long,
        tMax: Long
    ) {
        if (overlayRows.isEmpty()) return
        val padH = 6f * density
        val padV = 3f * density
        // На узкой карточке 3–4 подписи по 13sp не влезают в 104dp: ужимаем
        // кегль под высоту поля (минимум 9sp), иначе нижние чипы не видны.
        val baseTs = overlayTextSize * density
        val fitTs = (h - 6f * density) / overlayRows.size - 2f * padV
        val ts = minOf(baseTs, fitTs.coerceAtLeast(9f * density))
        overlayTextPaint.textSize = ts
        overlayBoldPaint.textSize = ts
        val dim = if (touchActive) 0.4f else 1f
        // Подложка НЕПРОЗРАЧНАЯ (255): сетка и кривые под чипом не просвечивают
        // и не мешают читать подпись. При касании плашка гаснет, чтобы
        // перекрестие и пузырь подсказки оставались главными.
        val chipBg = withAlpha(
            if (tooltipDark) 0xFF101216.toInt() else 0xFFF7F9F5.toInt(),
            (255 * dim).toInt()
        )
        val labelColor = if (tooltipDark) 0xFFEAF2E6.toInt() else 0xFF171F17.toInt()
        val rowH = ts + padV * 2

        // точка привязки подписи — левый КРАЙ линии: первая точка серии
        // (или интерполяция на левой границе обзора, если серия началась раньше)
        data class Anchor(val row: OverlayRow, val px: Float, val py: Float)
        val anchors = ArrayList<Anchor>()
        overlayRows.forEachIndexed { idx, r ->
            // строка может быть не «по порядку»: серия без подписи/темы не
            // попадает в легенду, и позиция строки уже не равна индексу серии
            val si = if (r.seriesIndex >= 0) r.seriesIndex else idx
            val pts = series.getOrNull(si)?.points ?: return@forEachIndexed
            if (pts.isEmpty()) return@forEachIndexed
            // если серия началась раньше левой границы обзора — берём
            // интерполированное значение прямо на границе
            val anchorT = maxOf(firstVisibleT(pts, tMin), tMin)
            val v = interpolateAt(pts, anchorT) ?: pts.first().v
            val px = x(anchorT).coerceIn(gutter + 2f * density, gutter + w)
            val py = y(v).coerceIn(0f, h)
            anchors += Anchor(r, px, py)
        }
        if (anchors.isEmpty()) return

        // Чипы ставим БЛОКОМ сверху вниз: над своей линией, но без наезда
        // на предыдущий чип. Раньше при нехватке места сверху чип
        // «переворачивался» под линию и накрывал следующий — подписи
        // обрезались (скриншот 590×1280, мультиграфик «Температура»).
        val sorted = anchors.sortedBy { it.py }
        val chipTops = FloatArray(sorted.size)
        var prevBottom = -1e9f
        sorted.forEachIndexed { i, a ->
            var top = (a.py - 3f * density) - rowH
            if (top < prevBottom + 2f * density) top = prevBottom + 2f * density
            if (top < 0f) top = 0f
            chipTops[i] = top
            prevBottom = top + rowH
        }
        // блок вылез за нижний край — поднимаем целиком
        val overflow = (chipTops.lastOrNull() ?: 0f) + rowH - h
        if (overflow > 0f) {
            val shift = minOf(overflow, chipTops.firstOrNull() ?: 0f)
            for (i in chipTops.indices) chipTops[i] -= shift
        }

        sorted.forEachIndexed { idx, a ->
            var tx = a.px + 6f * density
            var textW = overlayTextPaint.measureText(a.row.label)
            if (a.row.value.isNotEmpty()) textW += 4f * density +
                overlayBoldPaint.measureText(a.row.value)
            val chipT = chipTops[idx]
            val chipB = chipT + rowH
            // не выпускаем чип за правый край поля: у правой серии на узкой
            // карточке обрезалась единица измерения
            val right = gutter + w
            var chipL = tx - padH
            var chipR = tx + textW + padH
            if (chipR > right) {
                val shift = chipR - right
                chipL -= shift
                chipR -= shift
                tx -= shift
            }
            val radius = 5f * density
            overlayPlatePaint.color = chipBg
            canvas.drawRoundRect(chipL, chipT, chipR, chipB, radius, radius, overlayPlatePaint)
            // тонкая рамка цветом серии: даже беглая строка узнаётся по цвету
            overlayBorderPaint.color = withAlpha(a.row.color, (170 * dim).toInt())
            canvas.drawRoundRect(chipL, chipT, chipR, chipB, radius, radius, overlayBorderPaint)
            var cx = tx
            // текст прижат к низу чипа
            val textY = chipB - padV
            overlayTextPaint.color = labelColor
            canvas.drawText(a.row.label, cx, textY, overlayTextPaint)
            if (a.row.value.isNotEmpty()) {
                cx += overlayTextPaint.measureText(a.row.label) + 4f * density
                overlayBoldPaint.color = legendValueColor(a.row.color, tooltipDark)
                canvas.drawText(a.row.value, cx, textY, overlayBoldPaint)
            }
        }
    }

    /**
     * Цвет значения в легенде — цвет линии, подтянутый по контрасту к плашке:
     * светло-салатовый/жёлтый на светлой плашке не читался. Оттенок
     * сохраняется, меняется только яркость.
     */
    private fun legendValueColor(color: Int, darkPlate: Boolean): Int {
        val r = Color.red(color)
        val g = Color.green(color)
        val b = Color.blue(color)
        val lum = (0.299f * r + 0.587f * g + 0.114f * b) / 255f
        val mix = if (darkPlate) {
            ((0.42f - lum).coerceAtLeast(0f) / 0.42f) * 0.5f
        } else {
            ((lum - 0.6f).coerceAtLeast(0f) / 0.4f) * 0.55f
        }
        if (mix <= 0.01f) return color
        val target = if (darkPlate) 255 else 0
        fun channel(c: Int) = (c + (target - c) * mix).toInt().coerceIn(0, 255)
        return Color.rgb(channel(r), channel(g), channel(b))
    }


    /** Первая точка серии в пределах обзора: ровно tMin, если серия началась
     *  раньше него, иначе её собственная первая точка */
    private fun firstVisibleT(pts: ArrayDeque<TimePoint>, tMin: Long): Long =
        if (pts.first().t < tMin) tMin else pts.first().t

    /**
     * Крестовина под пальцем: вертикаль по времени, точки серий на этом моменте
     * и пузырь «время + значения». Значения интерполируются по соседним точкам,
     * поэтому подсказка плавно едет за пальцем, а не прыгает по измерениям.
     */
    private fun drawTouchHighlight(
        canvas: Canvas,
        gutter: Float,
        w: Float,
        h: Float,
        tMin: Long,
        span: Long,
        x: (Long) -> Float,
        y: (Float) -> Float
    ) {
        val t = touchT ?: return
        if (span <= 0L || w <= 0f) return
        val px = x(t)
        if (px < gutter - 1f || px > gutter + w + 1f) return
        crossPaint.color = withAlpha(NEUTRAL_COLOR, 85)
        canvas.drawLine(px, 0f, px, h, crossPaint)

        val values = ArrayList<Triple<Int, Int, Float>>() // индекс серии, цвет, значение
        // Точки-маркеры крупнее: на карточке 1/3 ширины прежние 4dp сливались
        // с линией графика. На полном экране маркер растёт как sqrt(scale) —
        // иначе при tooltipScale=3 он закрывал бы половину графика.
        val markerScale = sqrt(tooltipScale).coerceAtLeast(1f)
        series.forEachIndexed { si, s ->
            val v = interpolateAt(s.points, t) ?: return@forEachIndexed
            val color = valueColorizer?.invoke(v) ?: s.color
            values += Triple(si, color, v)
            val py = y(v)
            markerPaint.color = 0xFF000000.toInt()
            canvas.drawCircle(px, py, 7.2f * density * markerScale, markerPaint)
            markerPaint.color = color
            canvas.drawCircle(px, py, 5.6f * density * markerScale, markerPaint)
            markerPaint.color = Color.WHITE
            canvas.drawCircle(px, py, 2.2f * density * markerScale, markerPaint)
        }
        if (values.isEmpty()) return

        // подпись: время (нейтральное) + значения КАЖДОЙ серии её цветом —
        // на мультиграфике сразу видно, какая линия сколько показала
        val timeText = ChartTimeFormat.tooltipLabel(t)
        val neutralText = if (tooltipDark) Color.WHITE else 0xFF1B261D.toInt()
        val lines = ArrayList<Pair<String, Int>>()
        lines += timeText to neutralText
        // номер строки = индекс серии + 1: совпадает с нумерацией легенды
        values.forEach { (si, color, v) ->
            val prefix = if (values.size > 1) "${si + 1}. " else ""
            lines += (prefix + withUnitSuffix(v)) to color
        }
        val ts = tooltipScale
        val padH = 5f * density * ts
        val padV = 4f * density * ts
        val lineH = bubbleTextPaint.textSize + 2f * density * ts
        val boxW = lines.maxOf { bubbleTextPaint.measureText(it.first) } + padH * 2
        val boxH = lineH * lines.size + padV * 2
        // пузырь уезжает от края: слева от пальца, если справа места нет
        var bx = px + 8f * density * ts
        if (bx + boxW > gutter + w) bx = px - 8f * density * ts - boxW
        bx = bx.coerceIn(gutter, max(gutter, gutter + w - boxW))
        // Пузырь живёт У ВЕРХА графика и НЕ НАКРЫВАЕТ плашку легенды: если
        // наезжает на неё по горизонтали — сдвигаем в свободную зону слева
        // или справа от плашки (по-прежнему у верха). Под плашку опускаемся
        // только когда по бокам пузырь не влезает. Пузырь рисуется ПОСЛЕ
        // плашки, поэтому даже в этом случае перекрестие поверх легенды
        var by = 2f * density
        if (!overlayPlate.isEmpty &&
            bx < overlayPlate.right && bx + boxW > overlayPlate.left
        ) {
            val freeL = overlayPlate.left - gutter
            val freeR = (gutter + w) - overlayPlate.right
            when {
                boxW <= freeL -> bx = (overlayPlate.left - boxW - 4f * density)
                    .coerceIn(gutter, max(gutter, gutter + w - boxW))
                boxW <= freeR -> bx = (overlayPlate.right + 4f * density)
                    .coerceIn(gutter, max(gutter, gutter + w - boxW))
                else -> by = overlayPlate.bottom + 2f * density
            }
        }
        // ФИНАЛЬНАЯ ГАРАНТИЯ: пузырь обязан оставаться ПОВЕРХУ поля, но не
        // пересекать плашку легенды. Если после сдвига/опускания пересечение
        // всё же осталось (узкое поле, широкая плашка) — опускаем под плашку,
        // а по горизонтали сжимаем к свободному краю; за пределы поля не
        // выпускаем ни по X, ни по Y
        if (!overlayPlate.isEmpty) {
            if (by < overlayPlate.bottom &&
                bx < overlayPlate.right && bx + boxW > overlayPlate.left
            ) by = overlayPlate.bottom + 2f * density
            val maxBy = h - boxH - 1f
            if (by > maxBy) by = maxBy.coerceAtLeast(0f)
            bx = bx.coerceIn(gutter, max(gutter, gutter + w - boxW))
        }
        val r = 4f * density * ts
        canvas.drawRoundRect(bx, by, bx + boxW, by + boxH, r, r, bubblePaint)
        bubbleTextPaint.textAlign = Paint.Align.LEFT
        lines.forEachIndexed { i, (text, color) ->
            bubbleTextPaint.color = color
            canvas.drawText(text, bx + padH, by + padV + lineH * (i + 1) - 3f * density, bubbleTextPaint)
        }
    }

    /** Значение серии в момент t: линейная интерполяция между соседними точками */
    private fun interpolateAt(points: ArrayDeque<TimePoint>, t: Long): Float? {
        if (points.isEmpty()) return null
        var prev: TimePoint? = null
        for (p in points) {
            if (p.t == t) return p.v
            if (p.t > t) {
                val a = prev ?: return p.v
                val dt = (p.t - a.t).toFloat()
                if (dt <= 0f) return p.v
                val k = (t - a.t) / dt
                return a.v + (p.v - a.v) * k
            }
            prev = p
        }
        return prev?.v
    }

    private fun formatTooltip(v: Float): String = when {
        abs(v) >= 1000f -> String.format(java.util.Locale.getDefault(), "%.1f", v)
        abs(v) >= 100f -> String.format(java.util.Locale.getDefault(), "%.1f", v)
        abs(v) >= 1f -> String.format(java.util.Locale.getDefault(), "%.2f", v)
        else -> String.format(java.util.Locale.getDefault(), "%.3f", v)
    }

    /** Значение подсказки с единицами: «°C»/«%» впритык, остальное через пробел */
    private fun withUnitSuffix(v: Float): String {
        val s = formatTooltip(v)
        if (unitSuffix.isBlank()) return s
        val sep = if (unitSuffix.startsWith("°") || unitSuffix.startsWith("%")) "" else " "
        return s + sep + unitSuffix
    }

    /** Компактная подпись оси: целые без дробной части, крупные — через k */
    private fun format(v: Float): String = when {
        abs(v) >= 10000f -> String.format("%.1fk", v / 1000f)
        abs(v) >= 100f -> String.format("%.0f", v)
        abs(v - v.toLong()) < 0.01f -> v.toLong().toString()
        else -> String.format("%.2f", v)
    }

    private fun withAlpha(color: Int, alphaPercent: Int): Int =
        Color.argb(alphaPercent * 255 / 100, Color.red(color), Color.green(color), Color.blue(color))

    companion object {
        const val DEFAULT_COLOR = 0xFF4CAF50.toInt()
        private const val FILL_ALPHA = 18
        private const val GRID_ALPHA = 46
        private const val TEXT_ALPHA = 75
        private const val NEUTRAL_COLOR = 0xFF9E9E9E.toInt()
    }
}
