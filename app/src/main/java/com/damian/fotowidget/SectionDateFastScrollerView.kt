package com.damian.fotowidget

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.util.AttributeSet
import android.util.TypedValue
import android.view.MotionEvent
import android.view.View
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Barra de desplazamiento rápida con fechas y marcadores de año independiente por cada sección:
 * - Solo aparece en las secciones que NO entran enteras en la pantalla (y que no estén minimizadas).
 * - Cada sección larga tiene su propio tramo, sus propios años y su propio progreso (0%..100%).
 */
class SectionDateFastScrollerView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    data class YearMarker(
        val year: Int,
        val rowFraction: Float
    )

    data class SectionSpec(
        val id: Int,
        val scrollable: Boolean,
        val headerAdapterPos: Int,
        val firstPhotoAdapterPos: Int,
        val photoCount: Int,
        val datesMillis: LongArray,
        val yearMarkers: List<YearMarker>
    ) {
        val totalGridRows: Int
            get() = (photoCount + 2) / 3
    }

    private data class RenderedTrack(
        val spec: SectionSpec,
        val trackTop: Float,
        val trackBottom: Float,
        val thumbCenterY: Float,
        val progress: Float,
        val currentPhotoIndex: Int
    )

    private var recyclerView: RecyclerView? = null
    private var sections: List<SectionSpec> = emptyList()
    private val activeTracks = ArrayList<RenderedTrack>()

    private var draggingSectionId: Int = -1
    private var dragBubbleDateText: String = ""
    private var overlayAlpha: Float = 0f
    private var measuredPhotoRowHeightPx: Float = dp(124f)
    private var measuredHeaderHeightPx: Float = dp(52f)

    private val dateFormatter = SimpleDateFormat("d MMM yyyy", Locale("es", "AR"))

    private val fadeOutRunnable = Runnable {
        if (draggingSectionId == -1) {
            animateFade(0f)
        }
    }

    private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xCC181A22.toInt()
        style = Paint.Style.FILL
    }
    private val thumbPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xF0333A4D.toInt()
        style = Paint.Style.FILL
    }
    private val thumbActivePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFF2563EB.toInt()
        style = Paint.Style.FILL
    }
    private val thumbStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0x80FFFFFF.toInt()
        style = Paint.Style.STROKE
        strokeWidth = dp(1.2f)
    }
    private val arrowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFFFFFFFF.toInt()
        style = Paint.Style.FILL
    }
    private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xD9CBD5E1.toInt()
        style = Paint.Style.FILL
    }
    private val yearBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xD9242731.toInt()
        style = Paint.Style.FILL
    }
    private val yearTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFFE2E8F0.toInt()
        textSize = sp(11.5f)
        isFakeBoldText = true
        textAlign = Paint.Align.CENTER
    }
    private val bubbleBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xF2282C37.toInt()
        style = Paint.Style.FILL
    }
    private val bubbleStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0x40FFFFFF.toInt()
        style = Paint.Style.STROKE
        strokeWidth = dp(1f)
    }
    private val bubbleTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFFFFFFFF.toInt()
        textSize = sp(14f)
        isFakeBoldText = true
        textAlign = Paint.Align.CENTER
    }

    private val tmpRect = RectF()
    private val arrowPath = Path()

    fun attachToRecyclerView(rv: RecyclerView) {
        recyclerView = rv
        rv.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrolled(recyclerView: RecyclerView, dx: Int, dy: Int) {
                if (dy != 0 || draggingSectionId != -1) {
                    showTemporarily()
                }
                invalidate()
            }

            override fun onScrollStateChanged(recyclerView: RecyclerView, newState: Int) {
                if (newState != RecyclerView.SCROLL_STATE_IDLE) {
                    showTemporarily()
                } else if (draggingSectionId == -1) {
                    scheduleFadeOut()
                }
                invalidate()
            }
        })
    }

    fun submitSections(rawSections: List< SectionInput >) {
        val cal = Calendar.getInstance()
        val built = ArrayList<SectionSpec>()
        for (inp in rawSections) {
            val list = inp.entries
            if (list.isEmpty()) {
                built.add(
                    SectionSpec(
                        id = inp.id,
                        scrollable = false,
                        headerAdapterPos = inp.headerAdapterPos,
                        firstPhotoAdapterPos = inp.headerAdapterPos + 1,
                        photoCount = 0,
                        datesMillis = LongArray(0),
                        yearMarkers = emptyList()
                    )
                )
                continue
            }
            val dates = if (inp.scrollable) LongArray(list.size) { idx -> list[idx].dateMillis } else LongArray(0)
            val totalRows = (list.size + 2) / 3
            val markers = if (inp.scrollable) {
                val seenYears = LinkedHashMap<Int, Int>()
                for (i in list.indices) {
                    val ms = dates[i]
                    if (ms > 0L) {
                        cal.timeInMillis = ms
                        val yr = cal.get(Calendar.YEAR)
                        if (yr in 1990..2100 && !seenYears.containsKey(yr)) {
                            seenYears[yr] = i / 3
                        }
                    }
                }
                seenYears.map { (yr, firstRow) ->
                    val frac = if (totalRows <= 1) 0f else (firstRow.toFloat() / (totalRows - 1).toFloat()).coerceIn(0f, 1f)
                    YearMarker(yr, frac)
                }
            } else {
                emptyList()
            }
            built.add(
                SectionSpec(
                    id = inp.id,
                    scrollable = inp.scrollable,
                    headerAdapterPos = inp.headerAdapterPos,
                    firstPhotoAdapterPos = inp.headerAdapterPos + 1,
                    photoCount = list.size,
                    datesMillis = dates,
                    yearMarkers = markers
                )
            )
        }
        sections = built
        if (built.any { it.scrollable && it.photoCount > 0 }) {
            showTemporarily()
        }
        invalidate()
    }

    data class SectionInput(
        val id: Int,
        val scrollable: Boolean,
        val headerAdapterPos: Int,
        val entries: List<PhotoEntryWithDate>
    )

    private fun showTemporarily() {
        removeCallbacks(fadeOutRunnable)
        if (overlayAlpha < 1f) {
            overlayAlpha = 1f
            invalidate()
        }
        if (draggingSectionId == -1) {
            scheduleFadeOut()
        }
    }

    private fun scheduleFadeOut() {
        removeCallbacks(fadeOutRunnable)
        postDelayed(fadeOutRunnable, 1700L)
    }

    private fun animateFade(target: Float) {
        animate().cancel()
        if (target == 0f) {
            postOnAnimation(object : Runnable {
                override fun run() {
                    if (draggingSectionId != -1) {
                        overlayAlpha = 1f
                        invalidate()
                        return
                    }
                    overlayAlpha = (overlayAlpha - 0.08f).coerceAtLeast(0f)
                    invalidate()
                    if (overlayAlpha > 0f) {
                        postOnAnimation(this)
                    }
                }
            })
        } else {
            overlayAlpha = 1f
            invalidate()
        }
    }

    /**
     * Calcula la posición exacta en pantalla de cada sección que NO entra entera en el alto visible.
     */
    private fun computeVisibleTracks(): List<RenderedTrack> {
        activeTracks.clear()
        val rv = recyclerView ?: return activeTracks
        val vh = height.toFloat()
        if (vh <= dp(80f) || rv.childCount == 0 || sections.isEmpty()) return activeTracks

        // Actualizar medidas reales de fila y cabecera a partir de vistas visibles
        val lm = rv.layoutManager as? GridLayoutManager ?: return activeTracks
        var anchorPos = -1
        var anchorTop = 0f
        for (i in 0 until rv.childCount) {
            val child = rv.getChildAt(i)
            val pos = rv.getChildAdapterPosition(child)
            if (pos == RecyclerView.NO_POSITION) continue
            val span = lm.spanSizeLookup.getSpanSize(pos)
            val h = lm.getDecoratedMeasuredHeight(child).toFloat()
            if (h > dp(20f)) {
                if (span == 3) {
                    measuredHeaderHeightPx = h
                } else {
                    measuredPhotoRowHeightPx = h
                }
            }
            if (anchorPos == -1) {
                // Para fotos en grilla, normalizar al inicio de su fila
                anchorPos = pos
                anchorTop = lm.getDecoratedTop(child).toFloat()
            }
        }
        if (anchorPos == -1) return activeTracks

        // Construir mapa virtual Y de cada sección respecto al anchor visible
        val anchorVirtualY = virtualYOfAdapterPos(anchorPos)
        val scrollOffsetPx = anchorVirtualY - anchorTop

        val minTallHeight = vh - dp(12f)
        val topMargin = dp(8f)
        val botMargin = vh - dp(8f)
        val thumbHalf = dp(19f)

        for (spec in sections) {
            if (!spec.scrollable) continue
            val sectionPhotosHeight = spec.totalGridRows * measuredPhotoRowHeightPx
            // Regla clave: SOLO la sección general de fotos activas y si no entra entera en pantalla
            if (sectionPhotosHeight <= minTallHeight) continue

            val secStartVirtualY = virtualYOfAdapterPos(spec.firstPhotoAdapterPos)
            val secEndVirtualY = secStartVirtualY + sectionPhotosHeight

            val screenTop = secStartVirtualY - scrollOffsetPx
            val screenBottom = secEndVirtualY - scrollOffsetPx

            val trackTop = max(topMargin, screenTop + dp(4f))
            val trackBottom = min(botMargin, screenBottom - dp(4f))

            // Si la sección apenas asoma menos de 84dp, no mostrar su barra todavía
            if (trackBottom - trackTop < dp(84f)) continue

            val visibleWindowInSec = min(vh, sectionPhotosHeight)
            val maxScrollInSec = (sectionPhotosHeight - visibleWindowInSec).coerceAtLeast(1f)
            val scrolledInSec = (-screenTop).coerceAtLeast(0f)
            val progress = (scrolledInSec / maxScrollInSec).coerceIn(0f, 1f)

            val usableTop = trackTop + thumbHalf + dp(4f)
            val usableBottom = max(usableTop, trackBottom - thumbHalf - dp(4f))
            val thumbY = usableTop + (usableBottom - usableTop) * progress

            val rowIdx = (progress * (spec.totalGridRows - 1)).roundToInt().coerceIn(0, spec.totalGridRows - 1)
            val photoIdx = (rowIdx * 3).coerceIn(0, spec.photoCount - 1)

            activeTracks.add(
                RenderedTrack(
                    spec = spec,
                    trackTop = trackTop,
                    trackBottom = trackBottom,
                    thumbCenterY = thumbY,
                    progress = progress,
                    currentPhotoIndex = photoIdx
                )
            )
        }
        return activeTracks
    }

    private fun virtualYOfAdapterPos(adapterPos: Int): Float {
        var y = 0f
        var cursor = 0
        for (spec in sections) {
            if (adapterPos == spec.headerAdapterPos) return y
            if (adapterPos > spec.headerAdapterPos) {
                y += measuredHeaderHeightPx
                val rel = adapterPos - spec.firstPhotoAdapterPos
                if (rel < spec.photoCount) {
                    val row = rel / 3
                    return y + row * measuredPhotoRowHeightPx
                } else {
                    y += spec.totalGridRows * measuredPhotoRowHeightPx
                }
            }
            cursor = spec.firstPhotoAdapterPos + spec.photoCount
        }
        // Si hay secciones cortas/colapsadas entre medio, sumar cabeceras restantes aproximadas
        if (adapterPos > cursor) {
            y += ((adapterPos - cursor) / 3f) * measuredPhotoRowHeightPx
        }
        return y
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val tracks = computeVisibleTracks()
        if (tracks.isEmpty()) return

        // Mantener un mínimo sutil del riel o desvanecer suavemente cuando está quieto
        val alphaFactor = if (draggingSectionId != -1) 1f else max(0.32f, overlayAlpha)
        if (alphaFactor <= 0.01f) return

        val trackW = dp(16f)
        val trackRight = width - dp(5f)
        val trackLeft = trackRight - trackW
        val trackCenterX = (trackLeft + trackRight) / 2f

        for (tr in tracks) {
            val isDraggingThis = tr.spec.id == draggingSectionId

            // 1. Riel oscuro vertical de esta sección
            applyAlpha(trackPaint, 0xCC, alphaFactor)
            tmpRect.set(trackLeft, tr.trackTop, trackRight, tr.trackBottom)
            canvas.drawRoundRect(tmpRect, trackW / 2f, trackW / 2f, trackPaint)

            // 2. Marcadores de años y puntos sobre el riel (visibles al desplazarse o arrastrar)
            if (overlayAlpha > 0.08f || isDraggingThis) {
                val labelAlpha = if (isDraggingThis) 1f else overlayAlpha
                applyAlpha(dotPaint, 0xE0, labelAlpha)
                applyAlpha(yearBgPaint, 0xD9, labelAlpha)
                applyAlpha(yearTextPaint, 0xFF, labelAlpha)

                val padY = dp(22f)
                val yStart = tr.trackTop + padY
                val yEnd = max(yStart, tr.trackBottom - padY)
                var lastDrawnYearY = -9999f

                for (ym in tr.spec.yearMarkers) {
                    val yMarker = yStart + (yEnd - yStart) * ym.rowFraction
                    canvas.drawCircle(trackCenterX, yMarker, dp(2.4f), dotPaint)

                    // Evitar superponer etiquetas de años cercanas o tapadas por la burbuja activa
                    if (yMarker - lastDrawnYearY >= dp(28f)) {
                        val conflictsWithBubble = isDraggingThis && abs(yMarker - tr.thumbCenterY) < dp(30f)
                        if (!conflictsWithBubble) {
                            val yrStr = ym.year.toString()
                            val tw = yearTextPaint.measureText(yrStr)
                            val pillW = tw + dp(18f)
                            val pillH = dp(23f)
                            val pillRight = trackLeft - dp(8f)
                            val pillLeft = pillRight - pillW
                            tmpRect.set(pillLeft, yMarker - pillH / 2f, pillRight, yMarker + pillH / 2f)
                            canvas.drawRoundRect(tmpRect, pillH / 2f, pillH / 2f, yearBgPaint)
                            val textBase = yMarker - (yearTextPaint.descent() + yearTextPaint.ascent()) / 2f
                            canvas.drawText(yrStr, (pillLeft + pillRight) / 2f, textBase, yearTextPaint)
                            lastDrawnYearY = yMarker
                        }
                    }
                }
            }

            // 3. Manija deslizable (⇕) de esta sección
            val thumbW = dp(20f)
            val thumbH = dp(38f)
            val tLeft = trackCenterX - thumbW / 2f
            val tRight = trackCenterX + thumbW / 2f
            val tTop = tr.thumbCenterY - thumbH / 2f
            val tBot = tr.thumbCenterY + thumbH / 2f

            val fillP = if (isDraggingThis) thumbActivePaint else thumbPaint
            applyAlpha(fillP, if (isDraggingThis) 0xFF else 0xEE, alphaFactor)
            applyAlpha(thumbStrokePaint, 0x88, alphaFactor)
            applyAlpha(arrowPaint, 0xFF, alphaFactor)

            tmpRect.set(tLeft, tTop, tRight, tBot)
            canvas.drawRoundRect(tmpRect, thumbW / 2f, thumbW / 2f, fillP)
            canvas.drawRoundRect(tmpRect, thumbW / 2f, thumbW / 2f, thumbStrokePaint)

            // Flechitas arriba y abajo dentro del thumb (como en la captura de referencia)
            val aw = dp(4.2f)
            val ah = dp(4.5f)
            val gap = dp(3.2f)
            arrowPath.reset()
            // Triángulo superior ▲
            arrowPath.moveTo(trackCenterX, tr.thumbCenterY - gap - ah)
            arrowPath.lineTo(trackCenterX - aw, tr.thumbCenterY - gap)
            arrowPath.lineTo(trackCenterX + aw, tr.thumbCenterY - gap)
            arrowPath.close()
            // Triángulo inferior ▼
            arrowPath.moveTo(trackCenterX, tr.thumbCenterY + gap + ah)
            arrowPath.lineTo(trackCenterX - aw, tr.thumbCenterY + gap)
            arrowPath.lineTo(trackCenterX + aw, tr.thumbCenterY + gap)
            arrowPath.close()
            canvas.drawPath(arrowPath, arrowPaint)

            // 4. Burbuja flotante con la fecha exacta ("2 nov 2026") al arrastrar o desplazarse
            val showDateBubble = isDraggingThis || overlayAlpha > 0.55f
            if (showDateBubble) {
                val dateMs = tr.spec.datesMillis.getOrElse(tr.currentPhotoIndex) { 0L }
                val dateLabel = if (isDraggingThis && dragBubbleDateText.isNotBlank()) {
                    dragBubbleDateText
                } else {
                    formatSpanishDate(dateMs)
                }
                if (dateLabel.isNotBlank()) {
                    val bAlpha = if (isDraggingThis) 1f else ((overlayAlpha - 0.55f) / 0.45f).coerceIn(0f, 1f)
                    applyAlpha(bubbleBgPaint, 0xF2, bAlpha)
                    applyAlpha(bubbleStrokePaint, 0x48, bAlpha)
                    applyAlpha(bubbleTextPaint, 0xFF, bAlpha)

                    val tw = bubbleTextPaint.measureText(dateLabel)
                    val bW = tw + dp(28f)
                    val bH = dp(38f)
                    val bRight = tLeft - dp(10f)
                    val bLeft = bRight - bW
                    val clampedCenterY = tr.thumbCenterY.coerceIn(bH / 2f + dp(6f), height - bH / 2f - dp(6f))
                    tmpRect.set(bLeft, clampedCenterY - bH / 2f, bRight, clampedCenterY + bH / 2f)
                    canvas.drawRoundRect(tmpRect, bH / 2f, bH / 2f, bubbleBgPaint)
                    canvas.drawRoundRect(tmpRect, bH / 2f, bH / 2f, bubbleStrokePaint)
                    val textY = clampedCenterY - (bubbleTextPaint.descent() + bubbleTextPaint.ascent()) / 2f
                    canvas.drawText(dateLabel, (bLeft + bRight) / 2f, textY, bubbleTextPaint)
                }
            }
        }
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                if (event.x < width - dp(54f)) return false
                val tracks = computeVisibleTracks()
                val hit = tracks.firstOrNull { tr ->
                    event.y in (tr.trackTop - dp(16f))..(tr.trackBottom + dp(16f))
                } ?: return false

                draggingSectionId = hit.spec.id
                parent?.requestDisallowInterceptTouchEvent(true)
                showTemporarily()
                scrubSectionToTouchY(hit, event.y)
                invalidate()
                return true
            }

            MotionEvent.ACTION_MOVE -> {
                if (draggingSectionId == -1) return false
                val tracks = computeVisibleTracks()
                val active = tracks.firstOrNull { it.spec.id == draggingSectionId }
                val spec = active?.spec ?: sections.firstOrNull { it.id == draggingSectionId }
                if (spec != null) {
                    val topBound = active?.trackTop ?: dp(12f)
                    val botBound = active?.trackBottom ?: (height - dp(12f))
                    scrubSpecToTouchY(spec, topBound, botBound, event.y)
                }
                invalidate()
                return true
            }

            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                if (draggingSectionId != -1) {
                    draggingSectionId = -1
                    dragBubbleDateText = ""
                    parent?.requestDisallowInterceptTouchEvent(false)
                    scheduleFadeOut()
                    invalidate()
                    return true
                }
            }
        }
        return false
    }

    private fun scrubSectionToTouchY(track: RenderedTrack, touchY: Float) {
        scrubSpecToTouchY(track.spec, track.trackTop, track.trackBottom, touchY)
    }

    private fun scrubSpecToTouchY(spec: SectionSpec, trackTop: Float, trackBottom: Float, touchY: Float) {
        val rv = recyclerView ?: return
        val lm = rv.layoutManager as? GridLayoutManager ?: return
        val pad = dp(20f)
        val uTop = trackTop + pad
        val uBot = max(uTop + 1f, trackBottom - pad)
        val frac = ((touchY - uTop) / (uBot - uTop)).coerceIn(0f, 1f)

        val totalRows = spec.totalGridRows.coerceAtLeast(1)
        val targetRow = (frac * (totalRows - 1)).roundToInt().coerceIn(0, totalRows - 1)
        val targetPhotoIdx = (targetRow * 3).coerceIn(0, spec.photoCount - 1)
        val targetAdapterPos = spec.firstPhotoAdapterPos + targetPhotoIdx

        dragBubbleDateText = formatSpanishDate(spec.datesMillis.getOrElse(targetPhotoIdx) { 0L })

        // En el último tramo llevamos hasta el fondo real de esa sección
        val offsetPx = if (frac > 0.96f) {
            (height - measuredPhotoRowHeightPx.roundToInt() - dp(16f).roundToInt()).coerceAtLeast(0)
        } else {
            dp(8f).roundToInt()
        }
        lm.scrollToPositionWithOffset(targetAdapterPos, if (frac > 0.96f) offsetPx else dp(8f).roundToInt())
    }

    private fun formatSpanishDate(millis: Long): String {
        if (millis <= 0L) return ""
        return dateFormatter.format(Date(millis)).replace(".", "").lowercase(Locale("es", "AR"))
    }

    private fun applyAlpha(paint: Paint, baseAlpha: Int, factor: Float) {
        paint.alpha = (baseAlpha * factor).roundToInt().coerceIn(0, 255)
    }

    private fun dp(v: Float): Float =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, resources.displayMetrics)

    private fun sp(v: Float): Float =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, v, resources.displayMetrics)
}
