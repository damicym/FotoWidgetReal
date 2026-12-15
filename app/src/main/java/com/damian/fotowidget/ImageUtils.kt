package com.damian.fotowidget

import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.util.Size
import androidx.exifinterface.media.ExifInterface
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

object ImageUtils {

    private val polaroidDateFormat = SimpleDateFormat("dd · MM · yyyy", Locale.getDefault())

    @Volatile
    private var cachedSkullBitmap: Bitmap? = null

    private fun getSkullOverlayBitmap(context: Context): Bitmap? {
        val existing = cachedSkullBitmap
        if (existing != null && !existing.isRecycled) return existing
        return synchronized(this) {
            val again = cachedSkullBitmap
            if (again != null && !again.isRecycled) return@synchronized again
            val opts = BitmapFactory.Options().apply {
                inPreferredConfig = Bitmap.Config.ARGB_8888
                inScaled = false
            }
            val loaded = BitmapFactory.decodeResource(context.resources, R.drawable.skull_overlay, opts)
            cachedSkullBitmap = loaded
            loaded
        }
    }

    /**
     * Renderiza la foto al tamaño exacto del widget aplicando orientación EXIF,
     * bordes redondeados y el filtro elegido (Normal, Polaroid, 0.5x o 💀 B&N).
     */
    /**
     * Igual que la versión interna, pero permite elegir la proporción de la foto dentro del widget
     * (cuadrada, 4:3, 16:9, 3:4). La foto se dibuja centrada y el resto queda transparente.
     */
    fun loadWidgetBitmap(
        context: Context,
        mediaId: Long,
        targetWidthPx: Int,
        targetHeightPx: Int,
        cornerRadiusPx: Float,
        fitCenter: Boolean,
        filterMode: PhotoFilterMode = PhotoFilterMode.NONE,
        photoDateMillis: Long = 0L,
        safetyScale: Float = 1f,
        aspectRatio: Float = 0f
    ): Bitmap? {
        if (aspectRatio <= 0f) {
            return loadWidgetBitmapInternal(
                context, mediaId, targetWidthPx, targetHeightPx, cornerRadiusPx,
                fitCenter, filterMode, photoDateMillis, safetyScale
            )
        }
        val tw = targetWidthPx.coerceAtLeast(120).toFloat()
        val th = targetHeightPx.coerceAtLeast(120).toFloat()
        val widgetRatio = tw / th
        val innerW: Float
        val innerH: Float
        if (aspectRatio >= widgetRatio) {
            innerW = tw
            innerH = tw / aspectRatio
        } else {
            innerH = th
            innerW = th * aspectRatio
        }
        val inner = loadWidgetBitmapInternal(
            context, mediaId, innerW.roundToInt(), innerH.roundToInt(), cornerRadiusPx,
            fitCenter, filterMode, photoDateMillis, safetyScale
        ) ?: return null

        val s = inner.width / innerW
        val outW = (tw * s).roundToInt().coerceAtLeast(inner.width)
        val outH = (th * s).roundToInt().coerceAtLeast(inner.height)
        if (outW == inner.width && outH == inner.height) return inner

        val out = Bitmap.createBitmap(outW, outH, Bitmap.Config.ARGB_8888)
        Canvas(out).drawBitmap(inner, (outW - inner.width) / 2f, (outH - inner.height) / 2f, null)
        inner.recycle()
        return out
    }

    private fun loadWidgetBitmapInternal(
        context: Context,
        mediaId: Long,
        targetWidthPx: Int,
        targetHeightPx: Int,
        cornerRadiusPx: Float,
        fitCenter: Boolean,
        filterMode: PhotoFilterMode = PhotoFilterMode.NONE,
        photoDateMillis: Long = 0L,
        safetyScale: Float = 1f
    ): Bitmap? {
        val uri = ContentUris.withAppendedId(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, mediaId)

        val maxDim = (780 * safetyScale).roundToInt().coerceAtLeast(200)
        val maxPixels = (440_000 * safetyScale * safetyScale).roundToInt().coerceAtLeast(60_000)

        val safeW = targetWidthPx.coerceAtLeast(120)
        val safeH = targetHeightPx.coerceAtLeast(120)

        val dimScale = min(1f, maxDim.toFloat() / max(safeW, safeH))
        val areaScale = min(1f, sqrt(maxPixels.toFloat() / (safeW.toFloat() * safeH.toFloat())))
        val scaleDown = min(dimScale, areaScale)

        val outW = (safeW * scaleDown).roundToInt().coerceAtLeast(100)
        val outH = (safeH * scaleDown).roundToInt().coerceAtLeast(100)
        val scaledRadius = cornerRadiusPx * scaleDown

        val needsAlpha = scaledRadius > 0.5f || fitCenter || filterMode != PhotoFilterMode.NONE
        val decoded = decodeSampledBitmapWithExif(
            context = context,
            uri = uri,
            reqWidth = outW,
            reqHeight = outH,
            needsAlpha = needsAlpha
        ) ?: return null

        var workingSource = decoded
        return try {
            when (filterMode) {
                PhotoFilterMode.POLAROID -> {
                    renderPolaroidBitmap(
                        source = workingSource,
                        outW = outW,
                        outH = outH,
                        cornerRadiusPx = scaledRadius,
                        photoDateMillis = photoDateMillis
                    )
                }
                PhotoFilterMode.BULGE_05 -> {
                    val framed = cropToCanvas(workingSource, outW, outH, fitCenter)
                    if (framed != workingSource) {
                        workingSource.recycle()
                        workingSource = framed
                    }
                    val bulged = applyBulge05Filter(workingSource)
                    if (bulged != workingSource) {
                        workingSource.recycle()
                        workingSource = bulged
                    }
                    renderRoundedAlreadySized(workingSource, scaledRadius, needsAlpha = true)
                }
                PhotoFilterMode.SKULL_BW -> {
                    renderSkullBwBitmap(
                        context = context,
                        source = workingSource,
                        outW = outW,
                        outH = outH,
                        cornerRadiusPx = scaledRadius,
                        fitCenter = fitCenter
                    )
                }
                PhotoFilterMode.NONE -> {
                    renderRoundedBitmap(workingSource, outW, outH, scaledRadius, fitCenter, needsAlpha)
                }
            }
        } finally {
            if (!workingSource.isRecycled) {
                workingSource.recycle()
            }
        }
    }

    /**
     * Carga una imagen en alta definición (ajustada al borde largo máximo [maxDim], ej. 1920px)
     * con orientación EXIF corregida y peso controlado (~3.5-4.2 MB en RGB_565) para que las
     * 21 fotos de la ventana (±10) entren holgadas en RAM sin desalojar a las vecinas inmediatas.
     */
    fun loadFullScreenBitmap(context: Context, mediaId: Long, maxDim: Int = 1920): Bitmap? {
        if (mediaId <= 0L) return null
        val uri = ContentUris.withAppendedId(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, mediaId)
        val resolver = context.contentResolver

        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        try {
            resolver.openInputStream(uri)?.use { stream ->
                BitmapFactory.decodeStream(stream, null, bounds)
            }
        } catch (_: Exception) {
            return null
        }
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null

        val orientation = try {
            resolver.openInputStream(uri)?.use { stream ->
                ExifInterface(stream).getAttributeInt(
                    ExifInterface.TAG_ORIENTATION,
                    ExifInterface.ORIENTATION_NORMAL
                )
            } ?: ExifInterface.ORIENTATION_NORMAL
        } catch (_: Exception) {
            ExifInterface.ORIENTATION_NORMAL
        }

        val longSrc = max(bounds.outWidth, bounds.outHeight)
        var sampleSize = 1
        while (longSrc / (sampleSize * 2) >= maxDim) {
            sampleSize *= 2
        }

        val decodeOpts = BitmapFactory.Options().apply {
            inSampleSize = sampleSize
            inPreferredConfig = Bitmap.Config.RGB_565
        }

        val raw = try {
            resolver.openInputStream(uri)?.use { stream ->
                BitmapFactory.decodeStream(stream, null, decodeOpts)
            }
        } catch (_: Exception) {
            null
        } ?: return null

        val oriented = applyExifOrientation(raw, orientation)
        val curLong = max(oriented.width, oriented.height)
        if (curLong <= maxDim) {
            return oriented
        }

        val ratio = maxDim.toFloat() / curLong.toFloat()
        val targetW = (oriented.width * ratio).roundToInt().coerceAtLeast(1)
        val targetH = (oriented.height * ratio).roundToInt().coerceAtLeast(1)
        return try {
            // Escalar a RGB_565 para mantener nitidez completa de pantalla con ~3.8 MB por foto
            val out = Bitmap.createBitmap(targetW, targetH, Bitmap.Config.RGB_565)
            val canvas = Canvas(out)
            val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
            canvas.drawBitmap(
                oriented,
                null,
                RectF(0f, 0f, targetW.toFloat(), targetH.toFloat()),
                paint
            )
            if (out != oriented) oriented.recycle()
            out
        } catch (_: Exception) {
            oriented
        }
    }

    /**
     * Guarda una copia de la foto (original o con el filtro elegido) en Imágenes/FotoWidgetReal.
     */
    fun savePhotoCopyToGallery(
        context: Context,
        mediaId: Long,
        filterMode: PhotoFilterMode,
        photoDateMillis: Long
    ): Boolean {
        val srcUri = ContentUris.withAppendedId(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, mediaId)
        val stamp = System.currentTimeMillis()
        val suffix = if (filterMode == PhotoFilterMode.NONE) "copia" else filterMode.code
        val fileName = "FotoWidgetReal_${stamp}_$suffix.jpg"

        val renderedBitmap: Bitmap? = if (filterMode == PhotoFilterMode.NONE) {
            null
        } else {
            val base = loadFullScreenBitmap(context, mediaId, maxDim = 1400) ?: return false
            try {
                val w = base.width.coerceAtLeast(200)
                val h = base.height.coerceAtLeast(200)
                when (filterMode) {
                    PhotoFilterMode.POLAROID -> {
                        val pH = (h * 1.18f).roundToInt()
                        renderPolaroidBitmap(base, w, pH, cornerRadiusPx = 0f, photoDateMillis = photoDateMillis)
                    }
                    PhotoFilterMode.BULGE_05 -> applyBulge05Filter(base)
                    PhotoFilterMode.SKULL_BW -> renderSkullBwBitmap(
                        context = context,
                        source = base,
                        outW = w,
                        outH = h,
                        cornerRadiusPx = 0f,
                        fitCenter = false
                    )
                    PhotoFilterMode.NONE -> null
                }
            } finally {
                if (filterMode != PhotoFilterMode.BULGE_05 && !base.isRecycled) {
                    base.recycle()
                }
            }
        }

        return try {
            val values = ContentValues().apply {
                put(MediaStore.Images.Media.DISPLAY_NAME, fileName)
                put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    put(MediaStore.Images.Media.RELATIVE_PATH, "${Environment.DIRECTORY_PICTURES}/FotoWidgetReal")
                    put(MediaStore.Images.Media.IS_PENDING, 1)
                }
            }
            val resolver = context.contentResolver
            val outUri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values) ?: return false
            val wroteOk = resolver.openOutputStream(outUri)?.use { out ->
                if (renderedBitmap != null) {
                    renderedBitmap.compress(Bitmap.CompressFormat.JPEG, 94, out)
                } else {
                    resolver.openInputStream(srcUri)?.use { input ->
                        input.copyTo(out)
                        true
                    } ?: false
                }
            } ?: false

            if (wroteOk) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    values.clear()
                    values.put(MediaStore.Images.Media.IS_PENDING, 0)
                    resolver.update(outUri, values, null, null)
                }
                true
            } else {
                resolver.delete(outUri, null, null)
                false
            }
        } catch (_: Exception) {
            false
        } finally {
            if (renderedBitmap != null && !renderedBitmap.isRecycled) {
                renderedBitmap.recycle()
            }
        }
    }

    fun loadThumbnail(context: Context, mediaId: Long, sizePx: Int): Bitmap? {
        if (mediaId <= 0L) return null
        val uri = ContentUris.withAppendedId(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, mediaId)
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                context.contentResolver.loadThumbnail(uri, Size(sizePx, sizePx), null)
            } else {
                decodeSampledBitmapWithExif(context, uri, sizePx, sizePx, needsAlpha = false)
            }
        } catch (_: Exception) {
            decodeSampledBitmapWithExif(context, uri, sizePx, sizePx, needsAlpha = false)
        }
    }

    /**
     * Filtro "💀": convierte la foto a Blanco y Negro de buen contraste y superpone
     * en el centro la calavera semitransparente permitiendo ver la foto debajo.
     */
    private fun renderSkullBwBitmap(
        context: Context,
        source: Bitmap,
        outW: Int,
        outH: Int,
        cornerRadiusPx: Float,
        fitCenter: Boolean
    ): Bitmap {
        val temp = Bitmap.createBitmap(outW, outH, Bitmap.Config.ARGB_8888)
        val tempCanvas = Canvas(temp)

        val srcW = source.width.toFloat()
        val srcH = source.height.toFloat()

        val drawRect: RectF
        val scale: Float
        if (fitCenter) {
            scale = min(outW / srcW, outH / srcH)
            val drawW = srcW * scale
            val drawH = srcH * scale
            val left = (outW - drawW) / 2f
            val top = (outH - drawH) / 2f
            drawRect = RectF(left, top, left + drawW, top + drawH)
        } else {
            scale = max(outW / srcW, outH / srcH)
            drawRect = RectF(0f, 0f, outW.toFloat(), outH.toFloat())
        }

        val dx = (outW - srcW * scale) / 2f
        val dy = (outH - srcH * scale) / 2f

        // Matriz Blanco y Negro con contraste dramático sutil
        val c = 1.12f
        val off = -12f
        val bwMatrix = ColorMatrix(
            floatArrayOf(
                0.299f * c, 0.587f * c, 0.114f * c, 0f, off,
                0.299f * c, 0.587f * c, 0.114f * c, 0f, off,
                0.299f * c, 0.587f * c, 0.114f * c, 0f, off,
                0f, 0f, 0f, 1f, 0f
            )
        )

        val bwPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG).apply {
            colorFilter = ColorMatrixColorFilter(bwMatrix)
        }
        val imgMatrix = Matrix().apply {
            setScale(scale, scale)
            postTranslate(dx, dy)
        }
        tempCanvas.save()
        tempCanvas.clipRect(drawRect)
        tempCanvas.drawBitmap(source, imgMatrix, bwPaint)

        // Sombra radial central muy sutil para que la calavera resalte incluso sobre cielos blancos
        val cx = drawRect.centerX()
        val cy = drawRect.centerY()
        val minDrawDim = min(drawRect.width(), drawRect.height())
        if (minDrawDim > 20f) {
            val vigPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                shader = RadialGradient(
                    cx,
                    cy,
                    minDrawDim * 0.45f,
                    intArrayOf(0x38000000, 0x00000000),
                    floatArrayOf(0f, 1f),
                    Shader.TileMode.CLAMP
                )
            }
            tempCanvas.drawCircle(cx, cy, minDrawDim * 0.45f, vigPaint)
        }

        // Superponer calavera exacta semitransparente centrada
        val skull = getSkullOverlayBitmap(context)
        if (skull != null && !skull.isRecycled && skull.height > 0) {
            val targetSkullH = minDrawDim * 0.60f
            val targetSkullW = targetSkullH * (skull.width.toFloat() / skull.height.toFloat())
            val dstSkullRect = RectF(
                cx - targetSkullW / 2f,
                cy - targetSkullH / 2f,
                cx + targetSkullW / 2f,
                cy + targetSkullH / 2f
            )
            val skullPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG).apply {
                alpha = 158 // ~62% opacidad: bien visible y deja ver la foto B&N detrás
            }
            tempCanvas.drawBitmap(
                skull,
                Rect(0, 0, skull.width, skull.height),
                dstSkullRect,
                skullPaint
            )
        }
        tempCanvas.restore()

        // Aplicar recorte redondeado limpio sobre el rectángulo efectivo de la foto
        val output = Bitmap.createBitmap(outW, outH, Bitmap.Config.ARGB_8888)
        val outCanvas = Canvas(output)
        val roundPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG).apply {
            shader = BitmapShader(temp, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP)
        }
        val clampedRadius = min(cornerRadiusPx, min(drawRect.width(), drawRect.height()) / 2f)
        if (clampedRadius > 0.5f) {
            outCanvas.drawRoundRect(drawRect, clampedRadius, clampedRadius, roundPaint)
        } else {
            outCanvas.drawRect(drawRect, roundPaint)
        }
        temp.recycle()
        return output
    }

    /**
     * Filtro gracioso "0.5x" (efecto ojo de pez / lupa radial suave C1-continua desde el centro).
     */
    private fun applyBulge05Filter(src: Bitmap): Bitmap {
        val w = src.width
        val h = src.height
        if (w < 8 || h < 8) return src

        val inPixels = IntArray(w * h)
        src.getPixels(inPixels, 0, w, 0, 0, w, h)
        val outPixels = IntArray(w * h)

        val cx = (w - 1) * 0.5f
        val cy = (h - 1) * 0.5f
        val radius = min(cx, cy) * 0.96f
        val invRadiusSq = 1f / (radius * radius).coerceAtLeast(1f)
        val maxX = (w - 1).toFloat()
        val maxY = (h - 1).toFloat()

        for (y in 0 until h) {
            val dy = y - cy
            val dySq = dy * dy
            val rowOffset = y * w

            for (x in 0 until w) {
                val dx = x - cx
                val t = (dx * dx + dySq) * invRadiusSq

                if (t >= 1f) {
                    outPixels[rowOffset + x] = inPixels[rowOffset + x]
                } else {
                    val factor = 0.22f + 1.56f * t - 0.78f * t * t
                    val sx = (cx + dx * factor).coerceIn(0f, maxX)
                    val sy = (cy + dy * factor).coerceIn(0f, maxY)

                    val x0 = sx.toInt()
                    val y0 = sy.toInt()
                    val x1 = min(x0 + 1, w - 1)
                    val y1 = min(y0 + 1, h - 1)
                    val fx = sx - x0
                    val fy = sy - y0

                    val c00 = inPixels[y0 * w + x0]
                    val c10 = inPixels[y0 * w + x1]
                    val c01 = inPixels[y1 * w + x0]
                    val c11 = inPixels[y1 * w + x1]

                    outPixels[rowOffset + x] = bilerpColor(c00, c10, c01, c11, fx, fy)
                }
            }
        }

        val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        out.setPixels(outPixels, 0, w, 0, 0, w, h)
        return out
    }

    private fun bilerpColor(c00: Int, c10: Int, c01: Int, c11: Int, fx: Float, fy: Float): Int {
        val w00 = (1f - fx) * (1f - fy)
        val w10 = fx * (1f - fy)
        val w01 = (1f - fx) * fy
        val w11 = fx * fy

        val a = (((c00 ushr 24) and 0xFF) * w00 +
            ((c10 ushr 24) and 0xFF) * w10 +
            ((c01 ushr 24) and 0xFF) * w01 +
            ((c11 ushr 24) and 0xFF) * w11).toInt().coerceIn(0, 255)

        val r = (((c00 ushr 16) and 0xFF) * w00 +
            ((c10 ushr 16) and 0xFF) * w10 +
            ((c01 ushr 16) and 0xFF) * w01 +
            ((c11 ushr 16) and 0xFF) * w11).toInt().coerceIn(0, 255)

        val g = (((c00 ushr 8) and 0xFF) * w00 +
            ((c10 ushr 8) and 0xFF) * w10 +
            ((c01 ushr 8) and 0xFF) * w01 +
            ((c11 ushr 8) and 0xFF) * w11).toInt().coerceIn(0, 255)

        val b = ((c00 and 0xFF) * w00 +
            (c10 and 0xFF) * w10 +
            (c01 and 0xFF) * w01 +
            (c11 and 0xFF) * w11).toInt().coerceIn(0, 255)

        return (a shl 24) or (r shl 16) or (g shl 8) or b
    }

    private fun renderPolaroidBitmap(
        source: Bitmap,
        outW: Int,
        outH: Int,
        cornerRadiusPx: Float,
        photoDateMillis: Long
    ): Bitmap {
        val output = Bitmap.createBitmap(outW, outH, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(output)

        val minDim = min(outW, outH).toFloat()
        val cardRadius = if (cornerRadiusPx <= 0.5f) {
            0f
        } else {
            min(max(cornerRadiusPx * 0.55f, minDim * 0.04f), minDim * 0.14f)
        }
        val cardRect = RectF(1f, 1f, outW - 1f, outH - 1f)

        val paperPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xFFFAF6EE.toInt()
            style = Paint.Style.FILL
        }
        canvas.drawRoundRect(cardRect, cardRadius, cardRadius, paperPaint)

        val cardStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xFFD8D0C1.toInt()
            style = Paint.Style.STROKE
            strokeWidth = max(1.5f, minDim * 0.006f)
        }
        canvas.drawRoundRect(cardRect, cardRadius, cardRadius, cardStrokePaint)

        val sidePad = (minDim * 0.068f).coerceAtLeast(8f)
        val bottomPad = max(outH * 0.20f, sidePad * 2.4f).coerceAtMost(outH * 0.32f)
        val photoLeft = sidePad
        val photoTop = sidePad
        val photoRight = (outW - sidePad).coerceAtLeast(photoLeft + 40f)
        val photoBottom = (outH - bottomPad).coerceAtLeast(photoTop + 40f)
        val photoW = (photoRight - photoLeft).roundToInt().coerceAtLeast(40)
        val photoH = (photoBottom - photoTop).roundToInt().coerceAtLeast(40)

        val windowBmp = cropToCanvas(source, photoW, photoH, fitCenter = false)

        val warmFilmMatrix = ColorMatrix(
            floatArrayOf(
                1.06f, 0.04f, -0.02f, 0f, 8f,
                0.02f, 1.02f, 0.00f, 0f, 5f,
                -0.02f, 0.02f, 0.92f, 0f, 10f,
                0f, 0f, 0f, 1f, 0f
            )
        )

        val photoRect = RectF(photoLeft, photoTop, photoRight, photoBottom)
        val innerRadius = (minDim * 0.018f).coerceAtLeast(2f)

        val shader = BitmapShader(windowBmp, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP)
        val shaderMatrix = Matrix().apply {
            postTranslate(photoLeft, photoTop)
        }
        shader.setLocalMatrix(shaderMatrix)

        val photoPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG).apply {
            this.shader = shader
            colorFilter = ColorMatrixColorFilter(warmFilmMatrix)
        }
        canvas.drawRoundRect(photoRect, innerRadius, innerRadius, photoPaint)
        windowBmp.recycle()

        val innerBorderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0x26000000
            style = Paint.Style.STROKE
            strokeWidth = max(1f, minDim * 0.004f)
        }
        canvas.drawRoundRect(photoRect, innerRadius, innerRadius, innerBorderPaint)

        if (photoDateMillis > 0L && (outH - photoBottom) >= 18f) {
            val dateStr = synchronized(polaroidDateFormat) {
                polaroidDateFormat.format(Date(photoDateMillis))
            }
            val textSizePx = ((outH - photoBottom) * 0.30f).coerceIn(10f, 28f)
            val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = 0xFF6E6256.toInt()
                textSize = textSizePx
                typeface = Typeface.create(Typeface.SERIF, Typeface.ITALIC)
                textAlign = Paint.Align.RIGHT
                letterSpacing = 0.06f
            }
            val fm = textPaint.fontMetrics
            val centerY = photoBottom + (outH - photoBottom) * 0.54f - (fm.ascent + fm.descent) * 0.5f
            canvas.drawText(dateStr, photoRight - innerRadius, centerY, textPaint)
        }

        return output
    }

    private fun cropToCanvas(source: Bitmap, outW: Int, outH: Int, fitCenter: Boolean): Bitmap {
        val output = Bitmap.createBitmap(outW, outH, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(output)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)

        val srcW = source.width.toFloat()
        val srcH = source.height.toFloat()

        val scale = if (fitCenter) {
            min(outW / srcW, outH / srcH)
        } else {
            max(outW / srcW, outH / srcH)
        }
        val dx = (outW - srcW * scale) / 2f
        val dy = (outH - srcH * scale) / 2f
        val matrix = Matrix().apply {
            setScale(scale, scale)
            postTranslate(dx, dy)
        }
        canvas.drawBitmap(source, matrix, paint)
        return output
    }

    private fun renderRoundedAlreadySized(
        sizedSource: Bitmap,
        cornerRadiusPx: Float,
        needsAlpha: Boolean
    ): Bitmap {
        val outW = sizedSource.width
        val outH = sizedSource.height
        val clampedRadius = min(cornerRadiusPx, min(outW, outH) / 2f)
        if (clampedRadius <= 0.5f) {
            return sizedSource.copy(
                if (needsAlpha) Bitmap.Config.ARGB_8888 else Bitmap.Config.RGB_565,
                false
            )
        }
        val output = Bitmap.createBitmap(outW, outH, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(output)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG).apply {
            shader = BitmapShader(sizedSource, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP)
        }
        canvas.drawRoundRect(RectF(0f, 0f, outW.toFloat(), outH.toFloat()), clampedRadius, clampedRadius, paint)
        return output
    }

    private fun decodeSampledBitmapWithExif(
        context: Context,
        uri: Uri,
        reqWidth: Int,
        reqHeight: Int,
        needsAlpha: Boolean
    ): Bitmap? {
        val resolver = context.contentResolver

        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        try {
            resolver.openInputStream(uri)?.use { stream ->
                BitmapFactory.decodeStream(stream, null, bounds)
            }
        } catch (_: Exception) {
            return null
        }

        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null

        val orientation = try {
            resolver.openInputStream(uri)?.use { stream ->
                ExifInterface(stream).getAttributeInt(
                    ExifInterface.TAG_ORIENTATION,
                    ExifInterface.ORIENTATION_NORMAL
                )
            } ?: ExifInterface.ORIENTATION_NORMAL
        } catch (_: Exception) {
            ExifInterface.ORIENTATION_NORMAL
        }

        val rotatedDims = orientation == ExifInterface.ORIENTATION_ROTATE_90 ||
            orientation == ExifInterface.ORIENTATION_ROTATE_270 ||
            orientation == ExifInterface.ORIENTATION_TRANSPOSE ||
            orientation == ExifInterface.ORIENTATION_TRANSVERSE

        val srcW = if (rotatedDims) bounds.outHeight else bounds.outWidth
        val srcH = if (rotatedDims) bounds.outWidth else bounds.outHeight

        var sampleSize = 1
        while (srcW / (sampleSize * 2) >= reqWidth && srcH / (sampleSize * 2) >= reqHeight) {
            sampleSize *= 2
        }

        val decodeOpts = BitmapFactory.Options().apply {
            inSampleSize = sampleSize
            inPreferredConfig = if (needsAlpha) Bitmap.Config.ARGB_8888 else Bitmap.Config.RGB_565
        }

        val rawBitmap = try {
            resolver.openInputStream(uri)?.use { stream ->
                BitmapFactory.decodeStream(stream, null, decodeOpts)
            }
        } catch (_: Exception) {
            null
        } ?: return null

        return applyExifOrientation(rawBitmap, orientation)
    }

    private fun applyExifOrientation(bitmap: Bitmap, orientation: Int): Bitmap {
        val matrix = Matrix()
        when (orientation) {
            ExifInterface.ORIENTATION_ROTATE_90 -> matrix.postRotate(90f)
            ExifInterface.ORIENTATION_ROTATE_180 -> matrix.postRotate(180f)
            ExifInterface.ORIENTATION_ROTATE_270 -> matrix.postRotate(270f)
            ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> matrix.postScale(-1f, 1f)
            ExifInterface.ORIENTATION_FLIP_VERTICAL -> matrix.postScale(1f, -1f)
            ExifInterface.ORIENTATION_TRANSPOSE -> {
                matrix.postRotate(90f)
                matrix.postScale(-1f, 1f)
            }
            ExifInterface.ORIENTATION_TRANSVERSE -> {
                matrix.postRotate(270f)
                matrix.postScale(-1f, 1f)
            }
            else -> return bitmap
        }

        return try {
            val rotated = Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true)
            if (rotated != bitmap) bitmap.recycle()
            rotated
        } catch (_: Exception) {
            bitmap
        }
    }

    private fun renderRoundedBitmap(
        source: Bitmap,
        outW: Int,
        outH: Int,
        cornerRadiusPx: Float,
        fitCenter: Boolean,
        needsAlpha: Boolean
    ): Bitmap {
        val config = if (needsAlpha) Bitmap.Config.ARGB_8888 else Bitmap.Config.RGB_565
        val output = Bitmap.createBitmap(outW, outH, config)
        val canvas = Canvas(output)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)

        val srcW = source.width.toFloat()
        val srcH = source.height.toFloat()

        if (fitCenter) {
            val scale = min(outW / srcW, outH / srcH)
            val drawW = srcW * scale
            val drawH = srcH * scale
            val left = (outW - drawW) / 2f
            val top = (outH - drawH) / 2f

            val shader = BitmapShader(source, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP)
            val matrix = Matrix().apply {
                setScale(scale, scale)
                postTranslate(left, top)
            }
            shader.setLocalMatrix(matrix)
            paint.shader = shader

            val rect = RectF(left, top, left + drawW, top + drawH)
            val clampedRadius = min(cornerRadiusPx, min(drawW, drawH) / 2f)
            if (clampedRadius > 0.5f) {
                canvas.drawRoundRect(rect, clampedRadius, clampedRadius, paint)
            } else {
                canvas.drawRect(rect, paint)
            }
        } else {
            val scale = max(outW / srcW, outH / srcH)
            val scaledW = srcW * scale
            val scaledH = srcH * scale
            val dx = (outW - scaledW) / 2f
            val dy = (outH - scaledH) / 2f

            val shader = BitmapShader(source, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP)
            val matrix = Matrix().apply {
                setScale(scale, scale)
                postTranslate(dx, dy)
            }
            shader.setLocalMatrix(matrix)
            paint.shader = shader

            val rect = RectF(0f, 0f, outW.toFloat(), outH.toFloat())
            val clampedRadius = min(cornerRadiusPx, min(outW, outH) / 2f)
            if (clampedRadius > 0.5f) {
                canvas.drawRoundRect(rect, clampedRadius, clampedRadius, paint)
            } else {
                canvas.drawRect(rect, paint)
            }
        }

        return output
    }
}
