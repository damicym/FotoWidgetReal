package com.damian.fotowidget

import android.content.Context
import android.graphics.Bitmap
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/**
 * Detecta fotos muy parecidas con un hash perceptual liviano (dHash de 64 bits sobre una
 * miniatura): rápido, sin librerías extra y con muy poco uso de memoria.
 */
object SimilarPhotoDetector {

    private const val MAX_HAMMING_DISTANCE = 5
    private const val MAX_LUMINANCE_DIFF = 28

    /**
     * Recibe los IDs ordenados de más nueva a más vieja. Conserva la primera de cada grupo de
     * parecidas y devuelve las demás. Devuelve null si se canceló.
     */
    fun findSimilar(
        context: Context,
        ids: List<Long>,
        onProgress: (done: Int, total: Int) -> Unit,
        isCancelled: () -> Boolean
    ): Set<Long>? {
        val n = ids.size
        if (n < 2) return emptySet()

        val hashes = LongArray(n)
        val luminance = IntArray(n)
        val valid = BooleanArray(n)
        val counter = AtomicInteger(0)

        val pool = Executors.newFixedThreadPool(3)
        try {
            val tasks = ids.indices.map { i ->
                Callable {
                    if (!isCancelled()) {
                        computeHash(context, ids[i], i, hashes, luminance, valid)
                        val done = counter.incrementAndGet()
                        if (done % 12 == 0 || done == n) onProgress(done, n)
                    }
                }
            }
            pool.invokeAll(tasks)
        } finally {
            pool.shutdownNow()
        }
        if (isCancelled()) return null

        val kept = ArrayList<Int>()
        val similar = LinkedHashSet<Long>()
        for (i in 0 until n) {
            if (!valid[i]) continue
            val bits = java.lang.Long.bitCount(hashes[i])
            // Imágenes casi lisas (todo negro, todo blanco) no se comparan: darían falsos positivos
            if (bits < 6 || bits > 58) {
                kept.add(i)
                continue
            }
            var isDuplicate = false
            for (j in kept) {
                if (java.lang.Long.bitCount(hashes[i] xor hashes[j]) <= MAX_HAMMING_DISTANCE &&
                    kotlin.math.abs(luminance[i] - luminance[j]) <= MAX_LUMINANCE_DIFF
                ) {
                    isDuplicate = true
                    break
                }
            }
            if (isDuplicate) {
                similar.add(ids[i])
            } else {
                kept.add(i)
            }
        }
        return similar
    }

    private fun computeHash(
        context: Context,
        mediaId: Long,
        index: Int,
        hashes: LongArray,
        luminance: IntArray,
        valid: BooleanArray
    ) {
        val thumb = ImageUtils.loadThumbnail(context, mediaId, 64) ?: return
        var scaled: Bitmap? = null
        try {
            scaled = Bitmap.createScaledBitmap(thumb, 72, 64, true)
            val px = IntArray(72 * 64)
            scaled.getPixels(px, 0, 72, 0, 0, 72, 64)

            // Promedio por bloques de 8x8 => grilla de 9 columnas x 8 filas
            val grid = IntArray(9 * 8)
            var total = 0L
            for (gy in 0 until 8) {
                for (gx in 0 until 9) {
                    var sum = 0
                    for (by in 0 until 8) {
                        val rowBase = (gy * 8 + by) * 72 + gx * 8
                        for (bx in 0 until 8) {
                            val c = px[rowBase + bx]
                            val r = (c shr 16) and 0xFF
                            val g = (c shr 8) and 0xFF
                            val b = c and 0xFF
                            sum += (r * 299 + g * 587 + b * 114) / 1000
                        }
                    }
                    val avg = sum / 64
                    grid[gy * 9 + gx] = avg
                    total += avg
                }
            }

            var hash = 0L
            var bit = 0
            for (gy in 0 until 8) {
                for (gx in 0 until 8) {
                    if (grid[gy * 9 + gx] > grid[gy * 9 + gx + 1]) {
                        hash = hash or (1L shl bit)
                    }
                    bit++
                }
            }
            hashes[index] = hash
            luminance[index] = (total / 72).toInt()
            valid[index] = true
        } catch (_: Exception) {
            // Foto ilegible: se ignora
        } finally {
            if (scaled != null && scaled !== thumb && !scaled.isRecycled) scaled.recycle()
            if (!thumb.isRecycled) thumb.recycle()
        }
    }
}
