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
import android.view.VelocityTracker
import android.view.ViewConfiguration
import androidx.appcompat.widget.AppCompatImageView
import kotlin.math.abs
import kotlin.math.min
import kotlin.math.sqrt

/**
 * Imagen con zoom de 2 dedos / doble toque. Cuando no está ampliada, un deslizamiento horizontal
 * en cualquier parte de la imagen se reporta por [SwipeListener] (lo usa el visor para mover la
 * tira de fotos de abajo).
 */
class ZoomableImageView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : AppCompatImageView(context, attrs, defStyleAttr) {

    interface SwipeListener {
        fun onTouchDown()
        fun onSwipeDrag(dx: Float)
        fun onSwipeRelease(velocityX: Float)
    }

    var onSingleTap: (() -> Unit)? = null
    var swipeListener: SwipeListener? = null

    private val baseMatrix = Matrix()
    private val suppMatrix = Matrix()
    private val drawMat = Matrix()
    private val matrixValues = FloatArray(9)
    private val displayRect = RectF()

    private val minScale = 1.0f
    private val midScale = 2.5f
    private val maxScale = 4.2f
    // Umbral ultra sensible (~3dp): apenas el dedo se mueve horizontalmente ya arranca el swipe
    private val swipeSlop = (3f * resources.displayMetrics.density).coerceAtLeast(4f)

    private var lastTouchX = 0f
    private var lastTouchY = 0f
    private var downX = 0f
    private var downY = 0f
    private var activePointerId = MotionEvent.INVALID_POINTER_ID
    private var swipeActive = false
    private var pinchedInGesture = false
    private var velocityTracker: VelocityTracker? = null

    private val scaleDetector = ScaleGestureDetector(
        context,
        object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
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
        super.setImageBitmap(bm)
        updateBaseMatrix(drawable)
    }

    override fun setImageDrawable(drawable: Drawable?) {
        super.setImageDrawable(drawable)
        updateBaseMatrix(drawable)
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        updateBaseMatrix(drawable)
    }

    private fun updateBaseMatrix(d: Drawable?) {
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
        suppMatrix.reset()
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

    private fun cleanupGesture() {
        velocityTracker?.recycle()
        velocityTracker = null
        activePointerId = MotionEvent.INVALID_POINTER_ID
        swipeActive = false
    }

    private fun handleSingleMove(event: MotionEvent) {
        val idx = event.findPointerIndex(activePointerId)
        if (idx < 0) return
        val x = event.getX(idx)
        val y = event.getY(idx)
        val dx = x - lastTouchX
        val dy = y - lastTouchY

        if (currentScale() > 1.04f) {
            // Foto ampliada: se arrastra la imagen
            if (abs(dx) > 0f || abs(dy) > 0f) {
                suppMatrix.postTranslate(dx, dy)
                checkAndDisplayMatrix()
            }
        } else if (!pinchedInGesture) {
            var delta = dx
            if (!swipeActive) {
                val totalX = x - downX
                val totalY = y - downY
                if (abs(totalX) > swipeSlop && abs(totalX) > abs(totalY) * 0.52f) {
                    swipeActive = true
                    delta = totalX // incluye el recorrido inicial sin salto
                }
            }
            if (swipeActive) {
                swipeListener?.onSwipeDrag(delta)
            }
        }
        lastTouchX = x
        lastTouchY = y
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        gestureDetector.onTouchEvent(event)
        if (drawable != null) {
            scaleDetector.onTouchEvent(event)
        }

        if (event.actionMasked == MotionEvent.ACTION_DOWN) {
            velocityTracker?.recycle()
            velocityTracker = VelocityTracker.obtain()
        }
        velocityTracker?.addMovement(event)

        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                activePointerId = event.getPointerId(0)
                lastTouchX = event.x
                lastTouchY = event.y
                downX = event.x
                downY = event.y
                swipeActive = false
                pinchedInGesture = false
                parent?.requestDisallowInterceptTouchEvent(true)
                swipeListener?.onTouchDown()
            }
            MotionEvent.ACTION_POINTER_DOWN -> {
                pinchedInGesture = true
                if (swipeActive) {
                    swipeActive = false
                    swipeListener?.onSwipeRelease(0f)
                }
            }
            MotionEvent.ACTION_MOVE -> {
                if (event.pointerCount > 1 || scaleDetector.isInProgress) {
                    pinchedInGesture = true
                } else {
                    handleSingleMove(event)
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
            MotionEvent.ACTION_UP -> {
                if (swipeActive) {
                    val vt = velocityTracker
                    var vx = 0f
                    if (vt != null) {
                        vt.computeCurrentVelocity(1000)
                        vx = vt.getXVelocity(activePointerId)
                    }
                    swipeActive = false
                    swipeListener?.onSwipeRelease(vx)
                }
                if (currentScale() < minScale) resetZoom()
                cleanupGesture()
            }
            MotionEvent.ACTION_CANCEL -> {
                if (swipeActive) {
                    swipeActive = false
                    swipeListener?.onSwipeRelease(0f)
                }
                cleanupGesture()
            }
        }
        return true
    }
}
