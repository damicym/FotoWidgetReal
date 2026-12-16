package com.damian.fotowidget

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Matrix
import android.graphics.RectF
import android.graphics.drawable.Drawable
import android.util.AttributeSet
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import androidx.appcompat.widget.AppCompatImageView
import kotlin.math.abs
import kotlin.math.min
import kotlin.math.sqrt

/**
 * Visor de imagen con zoom de 2 dedos y doble toque diseñado para integrarse de forma nativa
 * dentro de un `ViewPager2`:
 * - En zoom 1.0x con 1 dedo deja pasar el gesto horizontal directamente al `ViewPager2` (movimiento
 *   1:1 nativo, sin tensión, sin rebotes hacia el lado contrario ni pantallas negras).
 * - Con 2 dedos (pellizco) o cuando la imagen está ampliada (>1.02x), retiene el gesto para hacer
 *   zoom/paneo suave y cede el borde al `ViewPager2` recién al llegar al límite de la foto ampliada.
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
    private val midScale = 2.5f
    private val maxScale = 4.2f

    private var lastTouchX = 0f
    private var lastTouchY = 0f
    private var activePointerId = MotionEvent.INVALID_POINTER_ID

    private val scaleDetector = ScaleGestureDetector(
        context,
        object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScaleBegin(detector: ScaleGestureDetector): Boolean {
                parent?.requestDisallowInterceptTouchEvent(true)
                return true
            }

            override fun onScale(detector: ScaleGestureDetector): Boolean {
                val curScale = currentScale()
                var factor = detector.scaleFactor
                if ((curScale < maxScale && factor > 1f) || (curScale > minScale && factor < 1f)) {
                    if (curScale * factor > maxScale) factor = maxScale / curScale
                    if (curScale * factor < minScale) factor = minScale / curScale
                    suppMatrix.postScale(factor, factor, detector.focusX, detector.focusY)
                    checkAndDisplayMatrix()
                }
                return true
            }
        }
    )

    private val gestureDetector = GestureDetector(
        context,
        object : GestureDetector.SimpleOnGestureListener() {
            override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
                onSingleTap?.invoke()
                return true
            }

            override fun onDoubleTap(e: MotionEvent): Boolean {
                val cur = currentScale()
                if (cur > 1.15f) {
                    resetZoom()
                } else {
                    val factor = midScale / cur
                    suppMatrix.postScale(factor, factor, e.x, e.y)
                    checkAndDisplayMatrix()
                }
                return true
            }
        }
    )

    init {
        scaleType = ScaleType.MATRIX
    }

    fun resetZoom() {
        suppMatrix.reset()
        checkAndDisplayMatrix()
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
        gestureDetector.onTouchEvent(event)
        if (drawable != null) {
            scaleDetector.onTouchEvent(event)
        }

        val zoomed = currentScale() > 1.03f

        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                activePointerId = event.getPointerId(0)
                lastTouchX = event.x
                lastTouchY = event.y
                // Solo retenemos el evento si la foto está ampliada; en 1.0x dejamos libre a ViewPager2
                parent?.requestDisallowInterceptTouchEvent(zoomed)
            }

            MotionEvent.ACTION_POINTER_DOWN -> {
                // Dos dedos en pantalla -> zoom con pellizco, bloquear paginador
                parent?.requestDisallowInterceptTouchEvent(true)
            }

            MotionEvent.ACTION_MOVE -> {
                if (event.pointerCount > 1 || scaleDetector.isInProgress) {
                    parent?.requestDisallowInterceptTouchEvent(true)
                } else if (zoomed) {
                    val idx = event.findPointerIndex(activePointerId)
                    if (idx >= 0) {
                        val x = event.getX(idx)
                        val y = event.getY(idx)
                        val dx = x - lastTouchX
                        val dy = y - lastTouchY

                        drawMat.set(baseMatrix)
                        drawMat.postConcat(suppMatrix)
                        val rect = getDisplayRect(drawMat)
                        val atLeftEdge = rect != null && rect.left >= -1.5f && dx > 0f
                        val atRightEdge = rect != null && rect.right <= width + 1.5f && dx < 0f
                        val horizontalPush = abs(dx) > abs(dy) * 1.1f

                        if (horizontalPush && (atLeftEdge || atRightEdge)) {
                            // Llegó al borde de la foto ampliada -> dejar pasar a ViewPager2
                            parent?.requestDisallowInterceptTouchEvent(false)
                        } else {
                            parent?.requestDisallowInterceptTouchEvent(true)
                            if (abs(dx) > 0f || abs(dy) > 0f) {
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
                    activePointerId = event.getPointerId(newIndex)
                    lastTouchX = event.getX(newIndex)
                    lastTouchY = event.getY(newIndex)
                }
            }

            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                activePointerId = MotionEvent.INVALID_POINTER_ID
                if (currentScale() < minScale) {
                    resetZoom()
                }
            }
        }
        return true
    }
}
