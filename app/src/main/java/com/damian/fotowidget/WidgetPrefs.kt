package com.damian.fotowidget

import android.content.Context

enum class PhotoFilterMode(val code: String, val label: String) {
    NONE("none", "Normal"),
    POLAROID("polaroid", "Polaroid"),
    BULGE_05("bulge_05", "0.5x"),
    SKULL_BW("skull_bw", "💀");

    val hasPolaroid: Boolean
        get() = this == POLAROID

    val hasBulge: Boolean
        get() = this == BULGE_05

    val hasSkull: Boolean
        get() = this == SKULL_BW

    companion object {
        fun fromCode(code: String?): PhotoFilterMode {
            if (code == "polaroid_bulge") return POLAROID
            return entries.firstOrNull { it.code == code } ?: NONE
        }
    }
}

/** Proporción de la foto dentro del widget (ratio = ancho / alto, 0 = ocupa todo el widget). */
enum class AspectMode(val code: String, val label: String, val ratio: Float) {
    FIT("fit", "Ajustar al widget", 0f),
    SQUARE("1_1", "Cuadrada 1:1", 1f),
    LANDSCAPE_43("4_3", "Horizontal 4:3", 4f / 3f),
    WIDE_169("16_9", "Panorámica 16:9", 16f / 9f),
    PORTRAIT_34("3_4", "Vertical 3:4", 0.75f);

    companion object {
        fun fromCode(code: String?): AspectMode {
            return entries.firstOrNull { it.code == code } ?: FIT
        }
    }
}

data class HistoryEntry(
    val mediaId: Long,
    val shownAtMillis: Long
)

data class WidgetConfig(
    val appWidgetId: Int,
    val allPhotos: Boolean,
    val bucketIds: Set<String>,
    val albumSummary: String,
    val excludedManualIds: Set<Long>,
    val excludedSimilarIds: Set<Long>,
    val intervalMinutes: Int, // 0 = Solo manual
    val alignToClock: Boolean,
    val cornerRadiusDp: Int,
    val fitCenter: Boolean,
    val aspectMode: AspectMode,
    val filterMode: PhotoFilterMode,
    val galleryPackage: String,
    val currentMediaId: Long,
    val currentMimeType: String,
    val lastUpdatedMillis: Long,
    val nextScheduledMillis: Long
) {
    /** Unión de las excluidas manualmente y las excluidas por similitud. */
    val excludedMediaIds: Set<Long>
        get() = excludedManualIds + excludedSimilarIds
}

object WidgetPrefs {
    private const val PREFS_NAME = "foto_widget_prefs"
    const val MAX_HISTORY = 10
    private const val KEY_LAST_GALLERY_PKG = "global_last_gallery_pkg_v2"

    private fun prefs(context: Context) =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun isConfigured(context: Context, widgetId: Int): Boolean {
        return prefs(context).getBoolean("w_${widgetId}_configured", false)
    }

    fun getLastGalleryPackage(context: Context): String {
        val raw = prefs(context).getString(KEY_LAST_GALLERY_PKG, null)
        return if (raw.isNullOrBlank()) GalleryHelper.IN_APP_VIEWER else raw
    }

    private fun parseIds(raw: String?): Set<Long> {
        if (raw.isNullOrBlank()) return emptySet()
        return raw.split(",").mapNotNull { it.toLongOrNull() }.toSet()
    }

    fun saveConfig(
        context: Context,
        widgetId: Int,
        allPhotos: Boolean,
        bucketIds: Set<String>,
        albumSummary: String,
        excludedManualIds: Set<Long>,
        excludedSimilarIds: Set<Long>,
        intervalMinutes: Int,
        alignToClock: Boolean,
        cornerRadiusDp: Int,
        fitCenter: Boolean,
        aspectMode: AspectMode,
        filterMode: PhotoFilterMode,
        galleryPackage: String
    ) {
        val effectiveAll = allPhotos || bucketIds.isEmpty()
        val cleanBuckets = if (effectiveAll) emptySet() else bucketIds
        val normalizedGallery = galleryPackage.ifBlank { GalleryHelper.IN_APP_VIEWER }

        prefs(context).edit()
            .putBoolean("w_${widgetId}_configured", true)
            .putBoolean("w_${widgetId}_all_photos", effectiveAll)
            .putStringSet("w_${widgetId}_bucket_ids", cleanBuckets)
            .remove("w_${widgetId}_bucket_id")
            .putString("w_${widgetId}_album_name", albumSummary)
            .putString("w_${widgetId}_excluded_ids", excludedManualIds.joinToString(","))
            .putString("w_${widgetId}_excluded_similar_ids", excludedSimilarIds.joinToString(","))
            .putInt("w_${widgetId}_interval_min", intervalMinutes)
            .putBoolean("w_${widgetId}_align_clock", alignToClock)
            .putInt("w_${widgetId}_corner_dp", cornerRadiusDp)
            .putBoolean("w_${widgetId}_fit_center", fitCenter)
            .putString("w_${widgetId}_aspect", aspectMode.code)
            .putString("w_${widgetId}_filter_mode", filterMode.code)
            .putString("w_${widgetId}_gallery_pkg", normalizedGallery)
            .putString(KEY_LAST_GALLERY_PKG, normalizedGallery)
            .commit()
    }

    fun setFilterMode(context: Context, widgetId: Int, filterMode: PhotoFilterMode) {
        prefs(context).edit()
            .putString("w_${widgetId}_filter_mode", filterMode.code)
            .commit()
    }

    /** Guarda las listas de exclusión manual y por similitud directamente (autoguardado). */
    fun saveExclusions(
        context: Context,
        widgetId: Int,
        excludedManualIds: Set<Long>,
        excludedSimilarIds: Set<Long>
    ) {
        if (widgetId <= 0) return
        prefs(context).edit()
            .putString("w_${widgetId}_excluded_ids", excludedManualIds.joinToString(","))
            .putString("w_${widgetId}_excluded_similar_ids", excludedSimilarIds.joinToString(","))
            .commit()
    }

    /** Excluye una foto manualmente (usado por el botón "Excluir" del visor). */
    fun addExcludedPhoto(context: Context, widgetId: Int, mediaId: Long) {
        val cfg = getConfig(context, widgetId)
        if (mediaId in cfg.excludedMediaIds) return
        val manual = cfg.excludedManualIds + mediaId
        prefs(context).edit()
            .putString("w_${widgetId}_excluded_ids", manual.joinToString(","))
            .commit()
    }

    /** Vuelve a incluir una foto previamente excluida (manual o por similitud). */
    fun removeExcludedPhoto(context: Context, widgetId: Int, mediaId: Long) {
        val cfg = getConfig(context, widgetId)
        val manual = cfg.excludedManualIds - mediaId
        val similar = cfg.excludedSimilarIds - mediaId
        prefs(context).edit()
            .putString("w_${widgetId}_excluded_ids", manual.joinToString(","))
            .putString("w_${widgetId}_excluded_similar_ids", similar.joinToString(","))
            .commit()
    }

    fun getConfig(context: Context, widgetId: Int): WidgetConfig {
        val p = prefs(context)

        val allPhotos: Boolean
        val bucketIds: Set<String>
        if (p.contains("w_${widgetId}_all_photos")) {
            val savedBuckets = p.getStringSet("w_${widgetId}_bucket_ids", emptySet())?.toSet() ?: emptySet()
            allPhotos = p.getBoolean("w_${widgetId}_all_photos", true) || savedBuckets.isEmpty()
            bucketIds = if (allPhotos) emptySet() else savedBuckets
        } else {
            val legacyBucket = p.getString("w_${widgetId}_bucket_id", null)
            if (legacyBucket.isNullOrBlank()) {
                allPhotos = true
                bucketIds = emptySet()
            } else {
                allPhotos = false
                bucketIds = setOf(legacyBucket)
            }
        }

        val rawGallery = p.getString("w_${widgetId}_gallery_pkg", null)
        val normalizedGallery = if (rawGallery.isNullOrBlank()) GalleryHelper.IN_APP_VIEWER else rawGallery

        return WidgetConfig(
            appWidgetId = widgetId,
            allPhotos = allPhotos,
            bucketIds = bucketIds,
            albumSummary = p.getString("w_${widgetId}_album_name", "Todas las fotos") ?: "Todas las fotos",
            excludedManualIds = parseIds(p.getString("w_${widgetId}_excluded_ids", "")),
            excludedSimilarIds = parseIds(p.getString("w_${widgetId}_excluded_similar_ids", "")),
            intervalMinutes = p.getInt("w_${widgetId}_interval_min", 5),
            alignToClock = p.getBoolean("w_${widgetId}_align_clock", false),
            cornerRadiusDp = p.getInt("w_${widgetId}_corner_dp", 20),
            fitCenter = p.getBoolean("w_${widgetId}_fit_center", false),
            aspectMode = AspectMode.fromCode(p.getString("w_${widgetId}_aspect", null)),
            filterMode = PhotoFilterMode.fromCode(p.getString("w_${widgetId}_filter_mode", null)),
            galleryPackage = normalizedGallery,
            currentMediaId = p.getLong("w_${widgetId}_media_id", -1L),
            currentMimeType = p.getString("w_${widgetId}_mime_type", "image/jpeg") ?: "image/jpeg",
            lastUpdatedMillis = p.getLong("w_${widgetId}_last_updated", 0L),
            nextScheduledMillis = p.getLong("w_${widgetId}_next_scheduled", 0L)
        )
    }

    fun saveCurrentPhoto(context: Context, widgetId: Int, mediaId: Long, mimeType: String) {
        val now = System.currentTimeMillis()

        val recent = getRecentIds(context, widgetId).toMutableList()
        recent.remove(mediaId)
        recent.add(0, mediaId)
        while (recent.size > MAX_HISTORY) {
            recent.removeAt(recent.lastIndex)
        }

        val history = getHistory(context, widgetId).toMutableList()
        history.removeAll { it.mediaId == mediaId }
        history.add(0, HistoryEntry(mediaId = mediaId, shownAtMillis = now))
        while (history.size > MAX_HISTORY) {
            history.removeAt(history.lastIndex)
        }
        val serializedHistory = history.joinToString(",") { "${it.mediaId}@${it.shownAtMillis}" }

        prefs(context).edit()
            .putLong("w_${widgetId}_media_id", mediaId)
            .putString("w_${widgetId}_mime_type", mimeType)
            .putLong("w_${widgetId}_last_updated", now)
            .putString("w_${widgetId}_recent_ids", recent.joinToString(","))
            .putString("w_${widgetId}_history", serializedHistory)
            .commit()
    }

    fun getHistory(context: Context, widgetId: Int): List<HistoryEntry> {
        val p = prefs(context)
        val raw = p.getString("w_${widgetId}_history", "") ?: ""
        if (raw.isNotBlank()) {
            val parsed = raw.split(",").mapNotNull { token ->
                val parts = token.split("@")
                val id = parts.getOrNull(0)?.toLongOrNull() ?: return@mapNotNull null
                val ts = parts.getOrNull(1)?.toLongOrNull() ?: 0L
                HistoryEntry(mediaId = id, shownAtMillis = ts)
            }
            if (parsed.isNotEmpty()) return parsed.take(MAX_HISTORY)
        }

        val fallbackRecent = getRecentIds(context, widgetId).take(MAX_HISTORY)
        val lastUpd = p.getLong("w_${widgetId}_last_updated", 0L)
        return fallbackRecent.mapIndexed { idx, id ->
            HistoryEntry(mediaId = id, shownAtMillis = if (idx == 0) lastUpd else 0L)
        }
    }

    fun saveNextScheduled(context: Context, widgetId: Int, nextTriggerMillis: Long) {
        prefs(context).edit()
            .putLong("w_${widgetId}_next_scheduled", nextTriggerMillis)
            .commit()
    }

    fun isPreUpdatedWhileLocked(context: Context, widgetId: Int): Boolean {
        return prefs(context).getBoolean("w_${widgetId}_pre_updated_locked", false)
    }

    fun setPreUpdatedWhileLocked(context: Context, widgetId: Int, value: Boolean) {
        prefs(context).edit()
            .putBoolean("w_${widgetId}_pre_updated_locked", value)
            .commit()
    }

    fun clearAllPreUpdatedFlags(context: Context, widgetIds: IntArray) {
        val editor = prefs(context).edit()
        widgetIds.forEach { id ->
            editor.putBoolean("w_${id}_pre_updated_locked", false)
        }
        editor.commit()
    }

    fun getRecentIds(context: Context, widgetId: Int): List<Long> {
        val raw = prefs(context).getString("w_${widgetId}_recent_ids", "") ?: ""
        if (raw.isBlank()) return emptyList()
        return raw.split(",").mapNotNull { it.toLongOrNull() }
    }

    fun deleteConfig(context: Context, widgetId: Int) {
        val p = prefs(context)
        val keysToRemove = p.all.keys.filter { it.startsWith("w_${widgetId}_") }
        if (keysToRemove.isEmpty()) return
        val editor = p.edit()
        keysToRemove.forEach { editor.remove(it) }
        editor.apply()
    }

    fun pruneOrphanedWidgets(context: Context, activeWidgetIds: IntArray) {
        val activeSet = activeWidgetIds.toSet()
        val p = prefs(context)
        val regex = Regex("^w_(\\d+)_.*$")
        val orphanKeys = ArrayList<String>()
        for (key in p.all.keys) {
            val match = regex.matchEntire(key) ?: continue
            val id = match.groupValues[1].toIntOrNull() ?: continue
            if (id !in activeSet) {
                orphanKeys.add(key)
            }
        }
        if (orphanKeys.isNotEmpty()) {
            val editor = p.edit()
            orphanKeys.forEach { editor.remove(it) }
            editor.apply()
        }
    }
}
