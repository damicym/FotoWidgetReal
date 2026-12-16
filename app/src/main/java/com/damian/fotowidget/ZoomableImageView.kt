package com.damian.fotowidget

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Matrix
import android.graphics.RectF
import android.graphics.drawable.Drawable
import android.util.AttributeSet
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.ViewConfiguration
import android.view.animation.DecelerateInterpolator
import androidx.appcompat.widget.AppCompatImageView
import kotlin.math.abs
import kotlin.math.min
import kotlin.math.sqrt

/**
 * Visor de imagen con zoom libre de 2 dedos y doble toque animado, integrado con `ViewPager2`:
 * - El doble toque anima suavemente a un zoom mediano (`2.0x`) sobre el punto tocado usando la
 *   misma matriz `suppMatrix` que el pellizco manual, permitiendo deszoomear libremente con 2 dedos
 *   o mover la foto en cualquier momento (y si ya está ampliada, el doble toque vuelve suave a `1.0x`).
 * - Desactiva `isQuickScaleEnabled` de `ScaleGestureDetector` para que el doble toque no quede
 *   atrapado en el modo "quick-scale" anclado de Android.
 * - Protege los gestos de 2 dedos frente a `ViewPager2` incluso cuando la foto ampliada toca un
 *   borde lateral, cediendo el swipe de página únicamente tras un arrastre horizontal franco de 1 dedo.
 */
class ZoomableImageView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : AppCompatImageView(context, attrs, defStyleAttr) {

    var onSingleTap: (() -> Unit)? = null

    private val baseMatrix = Matrix()
    private val suppMatrix = Matrix()
    private val drawMat = Matrix()
    private val matrixValues = FloatArray(9)
    private val displayRect = RectF()

    private val minScale = 1.0f
    private val midScale = 2.0f
    private val maxScale = 4.2f

    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop.toFloat()
    private val edgeReleaseDistancePx = touchSlop * 3.0f

    private var zoomAnimator: ValueAnimator? = null

    private var downX = 0f
    private var downY = 0f
    private var downTimeMs = 0L
    private var lastTouchX = 0f
    private var lastTouchY = 0f
    private var activePointerId = MotionEvent.INVALID_POINTER_ID
    private var hadMultiTouchInGesture = false

    private var lastScaleFocusX = 0f
    private var lastScaleFocusY = 0f

    private val scaleDetector = ScaleGestureDetector(
        context,
        object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScaleBegin(detector: ScaleGestureDetector): Boolean {
                cancelZoomAnimation()
                hadMultiTouchInGesture = true
                lastScaleFocusX = detector.focusX
                lastScaleFocusY = detector.focusY
                parent?.requestDisallowInterceptTouchEvent(true)
                return true
            }

            override fun onScale(detector: ScaleGestureDetector): Boolean {
                val curScale = currentScale()
                if (curScale <= 0f) return true

                var factor = detector.scaleFactor
                if (curScale * factor > maxScale) {
                    factor = maxScale / curScale
                } else if (curScale * factor < minScale) {
                    factor = minScale / curScale
                }

                // Aplicar escala + desplazamiento natural del punto medio entre los 2 dedos
                val focusDx = detector.focusX - lastScaleFocusX
                val focusDy = detector.focusY - lastScaleFocusY
                lastScaleFocusX = detector.focusX
                lastScaleFocusY = detector.focusY

                if (factor != 1f || focusDx != 0f || focusDy != 0f) {
                    suppMatrix.postTranslate(focusDx, focusDy)
                    suppMatrix.postScale(factor, factor, detector.focusX, detector.focusY)
                    checkAndDisplayMatrix()
                }
                return true
            }
        }
    ).apply {
        // CRÍTICO: evita que el doble toque active el modo quick-scale anclado de Android
        // y deje bloqueado o desincronizado el detector de pellizco posterior.
        isQuickScaleEnabled = false
    }

    private val gestureDetector = GestureDetector(
        context,
        object : GestureDetector.SimpleOnGestureListener() {
            override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
                onSingleTap?.invoke()
                return true
            }

            override fun onDoubleTap(e: MotionEvent): Boolean {
                if (drawable == null) return true
                val cur = currentScale()
                val target = if (cur > 1.08f) minScale else midScale
                animateZoomTo(targetScale = target, focusX = e.x, focusY = e.y)
                return true
            }
        }
    )

    init {
        scaleType = ScaleType.MATRIX
    }

    private fun cancelZoomAnimation() {
        zoomAnimator?.let { anim ->
            if (anim.isRunning) anim.cancel()
        }
        zoomAnimator = null
    }

    private fun animateZoomTo(targetScale: Float, focusX: Float, focusY: Float) {
        cancelZoomAnimation()
        val startScale = currentScale().coerceAtLeast(0.01f)
        if (abs(targetScale - startScale) < 0.01f) return

        val clampedFocusX = focusX.coerceIn(0f, width.toFloat().coerceAtLeast(1f))
        val clampedFocusY = focusY.coerceIn(0f, height.toFloat().coerceAtLeast(1f))

        zoomAnimator = ValueAnimator.ofFloat(startScale, targetScale).apply {
            duration = 220L
            interpolator = DecelerateInterpolator(1.6f)
            addUpdateListener { va ->
                val desiredScale = (va.animatedValue as Float).coerceIn(minScale, maxScale)
                val cur = currentScale()
                if (cur > 0f) {
                    val stepFactor = desiredScale / cur
                    suppMatrix.postScale(stepFactor, stepFactor, clampedFocusX, clampedFocusY)
                    if (desiredScale <= minScale + 0.002f && targetScale <= minScale) {
                        // Asegura centrado limpio exacto al terminar de volver a 1.0x
                        val t = va.animatedFraction
                        if (t >= 0.99f) {
                            suppMatrix.reset()
                        }
                    }
                    checkAndDisplayMatrix()
                }
            }
            start()
        }
    }

    fun resetZoom() {
        cancelZoomAnimation()
        suppMatrix.reset()
        checkAndDisplayMatrix()
    }

    override fun onDetachedFromWindow() {
        cancelZoomAnimation()
        super.onDetachedFromWindow()
    }

    override fun setImageBitmap(bm: Bitmap?) {
        val prevScale = currentScale()
        super.setImageBitmap(bm)
        updateBaseMatrix(drawable, preserveZoom = prevScale > 1.03f)
    }

    override fun setImageDrawable(drawable: Drawable?) {
        super.setImageDrawable(drawable)
        updateBaseMatrix(drawable, preserveZoom = false)
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        updateBaseMatrix(drawable, preserveZoom = false)
    }

    private fun updateBaseMatrix(d: Drawable?, preserveZoom: Boolean) {
        if (d == null || width <= 0 || height <= 0) return
        val viewW = width.toFloat()
        val viewH = height.toFloat()
        val dW = d.intrinsicWidth.toFloat()
        val dH = d.intrinsicHeight.toFloat()
        if (dW <= 0f || dH <= 0f) return

        baseMatrix.reset()
        val scale = min(viewW / dW, viewH / dH)
        val dx = (viewW - dW * scale) * 0.5f
        val dy = (viewH - dH * scale) * 0.5f
        baseMatrix.postScale(scale, scale)
        baseMatrix.postTranslate(dx, dy)
        if (!preserveZoom) {
            suppMatrix.reset()
        }
        checkAndDisplayMatrix()
    }

    private fun currentScale(): Float {
        suppMatrix.getValues(matrixValues)
        val sx = matrixValues[Matrix.MSCALE_X]
        val sky = matrixValues[Matrix.MSKEW_Y]
        return sqrt(sx * sx + sky * sky)
    }

    private fun getDisplayRect(mat: Matrix): RectF? {
        val d = drawable ?: return null
        displayRect.set(0f, 0f, d.intrinsicWidth.toFloat(), d.intrinsicHeight.toFloat())
        mat.mapRect(displayRect)
        return displayRect
    }

    private fun checkAndDisplayMatrix() {
        drawMat.set(baseMatrix)
        drawMat.postConcat(suppMatrix)
        val rect = getDisplayRect(drawMat)
        if (rect != null && width > 0 && height > 0) {
            val viewW = width.toFloat()
            val viewH = height.toFloat()
            var deltaX = 0f
            var deltaY = 0f

            val rw = rect.width()
            val rh = rect.height()

            if (rh <= viewH) {
                deltaY = (viewH - rh) * 0.5f - rect.top
            } else if (rect.top > 0f) {
                deltaY = -rect.top
            } else if (rect.bottom < viewH) {
                deltaY = viewH - rect.bottom
            }

            if (rw <= viewW) {
                deltaX = (viewW - rw) * 0.5f - rect.left
            } else if (rect.left > 0f) {
                deltaX = -rect.left
            } else if (rect.right < viewW) {
                deltaX = viewW - rect.right
            }

            suppMatrix.postTranslate(deltaX, deltaY)
            drawMat.set(baseMatrix)
            drawMat.postConcat(suppMatrix)
        }
        imageMatrix = drawMat
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (event.actionMasked == MotionEvent.ACTION_POINTER_DOWN) {
            // Dos dedos en pantalla -> bloquear inmediatamente a ViewPager2 antes de cualquier detector
            hadMultiTouchInGesture = true
            cancelZoomAnimation()
            parent?.requestDisallowInterceptTouchEvent(true)
        }

        gestureDetector.onTouchEvent(event)
        if (drawable != null) {
            scaleDetector.onTouchEvent(event)
        }

        val scaleNow = currentScale()
        val zoomed = scaleNow > 1.02f || (zoomAnimator?.isRunning == true)

        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                activePointerId = event.getPointerId(0)
                downX = event.x
                downY = event.y
                downTimeMs = event.eventTime
                lastTouchX = event.x
                lastTouchY = event.y
                hadMultiTouchInGesture = false
                // Si está ampliada, retenemos el evento para que el usuario pueda panear o apoyar
                // el segundo dedo y deszoomear sin que ViewPager2 le robe el gesto.
                parent?.requestDisallowInterceptTouchEvent(zoomed)
            }

            MotionEvent.ACTION_MOVE -> {
                if (event.pointerCount > 1 || hadMultiTouchInGesture || scaleDetector.isInProgress) {
                    hadMultiTouchInGesture = true
                    parent?.requestDisallowInterceptTouchEvent(true)
                } else if (zoomed) {
                    val idx = event.findPointerIndex(activePointerId)
                    if (idx >= 0) {
                        val x = event.getX(idx)
                        val y = event.getY(idx)
                        val dx = x - lastTouchX
                        val dy = y - lastTouchY
                        val totalDx = x - downX
                        val totalDy = y - downY

                        drawMat.set(baseMatrix)
                        drawMat.postConcat(suppMatrix)
                        val rect = getDisplayRect(drawMat)
                        val atLeftEdge = rect != null && rect.left >= -1.5f
                        val atRightEdge = rect != null && rect.right <= width + 1.5f

                        // Solo cedemos el gesto a ViewPager2 si es claramente un swipe horizontal
                        // sostenido de 1 solo dedo empujando más allá del borde (nunca en los primeros
                        // milisegundos donde el usuario está apoyando el 2do dedo para deszoomear).
                        val elapsedMs = event.eventTime - downTimeMs
                        val deliberateHorizontalSwipe =
                            elapsedMs >= 110L &&
                                abs(totalDx) > edgeReleaseDistancePx &&
                                abs(totalDx) > abs(totalDy) * 1.8f

                        val pushingPastEdge =
                            (atLeftEdge && totalDx > edgeReleaseDistancePx && dx > 0f) ||
                                (atRightEdge && totalDx < -edgeReleaseDistancePx && dx < 0f)

                        if (deliberateHorizontalSwipe && pushingPastEdge) {
                            parent?.requestDisallowInterceptTouchEvent(false)
                        } else {
                            parent?.requestDisallowInterceptTouchEvent(true)
                            if (!scaleDetector.isInProgress && (abs(dx) > 0f || abs(dy) > 0f)) {
                                cancelZoomAnimation()
                                suppMatrix.postTranslate(dx, dy)
                                checkAndDisplayMatrix()
                            }
                        }
                        lastTouchX = x
                        lastTouchY = y
                    }
                } else {
                    parent?.requestDisallowInterceptTouchEvent(false)
                }
            }

            MotionEvent.ACTION_POINTER_UP -> {
                val pointerIndex = event.actionIndex
                val pointerId = event.getPointerId(pointerIndex)
                if (pointerId == activePointerId) {
                    val newIndex = if (pointerIndex == 0) 1 else 0
                    if (newIndex < event.pointerCount) {
                        activePointerId = event.getPointerId(newIndex)
                        lastTouchX = event.getX(newIndex)
                        lastTouchY = event.getY(newIndex)
                    }
                }
            }

            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                activePointerId = MotionEvent.INVALID_POINTER_ID
                hadMultiTouchInGesture = false
                if (zoomAnimator?.isRunning != true && currentScale() <= 1.015f) {
                    suppMatrix.reset()
                    checkAndDisplayMatrix()
                }
            }
        }
        return true
    }
}
