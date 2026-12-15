package com.damian.fotowidget

import android.Manifest
import android.content.ContentUris
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import androidx.core.content.ContextCompat
import java.util.Locale
import kotlin.random.Random

data class PhotoAlbum(
    val bucketId: String?, // null = Todas las fotos
    val name: String,
    val count: Int,
    val coverMediaId: Long
)

data class PhotoItem(
    val mediaId: Long,
    val mimeType: String
) {
    val contentUri: Uri
        get() = ContentUris.withAppendedId(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, mediaId)
}

data class PhotoEntryWithDate(
    val mediaId: Long,
    val dateMillis: Long
)

data class PhotoDetails(
    val mediaId: Long,
    val displayName: String,
    val albumName: String,
    val mimeType: String,
    val dateMillis: Long,
    val width: Int,
    val height: Int,
    val sizeBytes: Long,
    val isFavorite: Boolean
)

object AlbumRepository {

    private val VIDEO_EXTENSIONS = setOf(
        "mp4", "mov", "mkv", "webm", "avi", "3gp", "3gpp",
        "m4v", "ts", "mts", "m2ts", "flv", "wmv", "mpeg", "mpg", "ogv"
    )

    // Cláusula SQL estricta para excluir cualquier video o archivo sin MIME de imagen real
    private const val STRICT_IMAGE_WHERE =
        "(${MediaStore.Images.Media.MIME_TYPE} LIKE 'image/%' AND ${MediaStore.Images.Media.MIME_TYPE} NOT LIKE 'video/%')"

    private data class SelectionCacheKey(val allPhotos: Boolean, val bucketIds: Set<String>)
    private data class SelectionCacheValue(val generationOrWindow: Long, val entries: List<PhotoEntryWithDate>)

    @Volatile
    private var selectionCache: Pair<SelectionCacheKey, SelectionCacheValue>? = null

    private fun currentMediaGenerationToken(context: Context): Long {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            try {
                MediaStore.getGeneration(context, MediaStore.VOLUME_EXTERNAL_PRIMARY)
            } catch (_: Exception) {
                System.currentTimeMillis() / 20_000L
            }
        } else {
            System.currentTimeMillis() / 20_000L
        }
    }

    fun requiredPhotoPermission(): String {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            Manifest.permission.READ_MEDIA_IMAGES
        } else {
            Manifest.permission.READ_EXTERNAL_STORAGE
        }
    }

    fun hasPhotoPermission(context: Context): Boolean {
        return ContextCompat.checkSelfPermission(
            context,
            requiredPhotoPermission()
        ) == PackageManager.PERMISSION_GRANTED
    }

    private fun isStrictImage(mimeType: String?, displayName: String?): Boolean {
        if (mimeType.isNullOrBlank()) return false
        val lowerMime = mimeType.lowercase(Locale.ROOT)
        if (!lowerMime.startsWith("image/") || lowerMime.startsWith("video/")) {
            return false
        }
        if (!displayName.isNullOrBlank()) {
            val dotIdx = displayName.lastIndexOf('.')
            if (dotIdx >= 0 && dotIdx < displayName.length - 1) {
                val ext = displayName.substring(dotIdx + 1).lowercase(Locale.ROOT)
                if (ext in VIDEO_EXTENSIONS) return false
            }
        }
        return true
    }

    fun getAlbums(context: Context): List<PhotoAlbum> {
        if (!hasPhotoPermission(context)) return emptyList()

        val projection = arrayOf(
            MediaStore.Images.Media._ID,
            MediaStore.Images.Media.BUCKET_ID,
            MediaStore.Images.Media.BUCKET_DISPLAY_NAME,
            MediaStore.Images.Media.MIME_TYPE,
            MediaStore.Images.Media.DISPLAY_NAME
        )
        val sortOrder = "${MediaStore.Images.Media.DATE_MODIFIED} DESC"

        val albumMap = LinkedHashMap<String, MutableAlbumAcc>()
        var totalCount = 0
        var latestGlobalId = -1L

        try {
            context.contentResolver.query(
                MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                projection,
                STRICT_IMAGE_WHERE,
                null,
                sortOrder
            )?.use { cursor ->
                val idCol = cursor.getColumnIndexOrThrow(MediaStore.Images.Media._ID)
                val bucketIdCol = cursor.getColumnIndexOrThrow(MediaStore.Images.Media.BUCKET_ID)
                val bucketNameCol = cursor.getColumnIndexOrThrow(MediaStore.Images.Media.BUCKET_DISPLAY_NAME)
                val mimeCol = cursor.getColumnIndexOrThrow(MediaStore.Images.Media.MIME_TYPE)
                val nameCol = cursor.getColumnIndexOrThrow(MediaStore.Images.Media.DISPLAY_NAME)

                while (cursor.moveToNext()) {
                    val mime = cursor.getString(mimeCol)
                    val dispName = cursor.getString(nameCol)
                    if (!isStrictImage(mime, dispName)) continue

                    val mediaId = cursor.getLong(idCol)
                    val bucketId = cursor.getString(bucketIdCol) ?: continue
                    val bucketName = cursor.getString(bucketNameCol)?.takeIf { it.isNotBlank() } ?: "Sin nombre"

                    totalCount++
                    if (latestGlobalId == -1L) {
                        latestGlobalId = mediaId
                    }

                    val acc = albumMap[bucketId]
                    if (acc == null) {
                        albumMap[bucketId] = MutableAlbumAcc(
                            bucketId = bucketId,
                            name = bucketName,
                            count = 1,
                            coverMediaId = mediaId
                        )
                    } else {
                        acc.count++
                    }
                }
            }
        } catch (_: Exception) {
            return emptyList()
        }

        val result = ArrayList<PhotoAlbum>()
        if (totalCount > 0) {
            result.add(
                PhotoAlbum(
                    bucketId = null,
                    name = context.getString(R.string.all_photos_album),
                    count = totalCount,
                    coverMediaId = latestGlobalId
                )
            )
        }

        albumMap.values
            .sortedByDescending { it.count }
            .forEach { acc ->
                result.add(
                    PhotoAlbum(
                        bucketId = acc.bucketId,
                        name = acc.name,
                        count = acc.count,
                        coverMediaId = acc.coverMediaId
                    )
                )
            }

        return result
    }

    /**
     * Devuelve la lista liviana de IDs de fotos (sin videos) para uno o varios álbumes combinados,
     * ordenadas de más reciente a más antigua, usando caché validada contra MediaStore.getGeneration
     * para que las rotaciones sean instantáneas y detecten fotos nuevas al momento.
     */
    fun getPhotoIdsForSelection(
        context: Context,
        allPhotos: Boolean,
        bucketIds: Set<String>
    ): List<Long> {
        return getPhotosWithDatesForSelection(context, allPhotos, bucketIds).map { it.mediaId }
    }

    /**
     * Devuelve los IDs y fecha real (ms) de cada foto de la selección en una sola consulta rápida.
     */
    fun getPhotosWithDatesForSelection(
        context: Context,
        allPhotos: Boolean,
        bucketIds: Set<String>
    ): List<PhotoEntryWithDate> {
        if (!hasPhotoPermission(context)) return emptyList()

        val cleanBuckets = if (allPhotos) emptySet() else bucketIds.toSet()
        val cacheKey = SelectionCacheKey(allPhotos || cleanBuckets.isEmpty(), cleanBuckets)
        val genToken = currentMediaGenerationToken(context)
        selectionCache?.let { (k, v) ->
            if (k == cacheKey && v.generationOrWindow == genToken) {
                return v.entries
            }
        }

        val projection = arrayOf(
            MediaStore.Images.Media._ID,
            MediaStore.Images.Media.MIME_TYPE,
            MediaStore.Images.Media.DISPLAY_NAME,
            MediaStore.Images.Media.DATE_TAKEN,
            MediaStore.Images.Media.DATE_MODIFIED
        )

        val selection: String
        val selectionArgs: Array<String>?
        if (!allPhotos && cleanBuckets.isNotEmpty()) {
            val placeholders = cleanBuckets.joinToString(",") { "?" }
            selection = "$STRICT_IMAGE_WHERE AND ${MediaStore.Images.Media.BUCKET_ID} IN ($placeholders)"
            selectionArgs = cleanBuckets.toTypedArray()
        } else {
            selection = STRICT_IMAGE_WHERE
            selectionArgs = null
        }

        val sortOrder = "${MediaStore.Images.Media.DATE_MODIFIED} DESC"
        val entries = ArrayList<PhotoEntryWithDate>()

        try {
            context.contentResolver.query(
                MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                projection,
                selection,
                selectionArgs,
                sortOrder
            )?.use { cursor ->
                val idCol = cursor.getColumnIndexOrThrow(MediaStore.Images.Media._ID)
                val mimeCol = cursor.getColumnIndexOrThrow(MediaStore.Images.Media.MIME_TYPE)
                val nameCol = cursor.getColumnIndexOrThrow(MediaStore.Images.Media.DISPLAY_NAME)
                val takenCol = cursor.getColumnIndex(MediaStore.Images.Media.DATE_TAKEN)
                val modCol = cursor.getColumnIndex(MediaStore.Images.Media.DATE_MODIFIED)

                while (cursor.moveToNext()) {
                    if (!isStrictImage(cursor.getString(mimeCol), cursor.getString(nameCol))) {
                        continue
                    }
                    val id = cursor.getLong(idCol)
                    val taken = if (takenCol >= 0 && !cursor.isNull(takenCol)) cursor.getLong(takenCol) else 0L
                    val mod = if (modCol >= 0 && !cursor.isNull(modCol)) cursor.getLong(modCol) * 1000L else 0L
                    val dateMs = if (taken > 100_000_000_000L) taken else mod
                    entries.add(PhotoEntryWithDate(id, dateMs))
                }
            }
        } catch (_: Exception) {
            return emptyList()
        }

        selectionCache = cacheKey to SelectionCacheValue(genToken, entries)
        return entries
    }

    /**
     * Elige una foto al azar optimizando memoria: trabaja sobre IDs Long primitivos/livianos,
     * filtra excluidas y recientes, y recién consulta el MIME exacto para la única foto ganadora.
     */
    fun pickRandomPhoto(
        context: Context,
        allPhotos: Boolean,
        bucketIds: Set<String>,
        excludedIds: Set<Long>,
        currentMediaId: Long,
        recentIds: List<Long>
    ): PhotoItem? {
        val allCandidateIds = getPhotoIdsForSelection(context, allPhotos, bucketIds)
        if (allCandidateIds.isEmpty()) return null

        val allowedIds = if (excludedIds.isEmpty()) {
            allCandidateIds
        } else {
            allCandidateIds.filter { it !in excludedIds }
        }

        if (allowedIds.isEmpty()) return null
        if (allowedIds.size == 1) {
            return getPhotoItemById(context, allowedIds[0])
        }

        val recentSet = recentIds.toSet()
        val freshCandidates = allowedIds.filter { it !in recentSet }
        val pool = when {
            freshCandidates.isNotEmpty() -> freshCandidates
            else -> allowedIds.filter { it != currentMediaId }.ifEmpty { allowedIds }
        }

        val chosenId = pool[Random.nextInt(pool.size)]
        return getPhotoItemById(context, chosenId)
    }

    fun getPhotoItemById(context: Context, mediaId: Long): PhotoItem? {
        if (mediaId <= 0L || !hasPhotoPermission(context)) return null
        val uri = ContentUris.withAppendedId(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, mediaId)
        return try {
            context.contentResolver.query(
                uri,
                arrayOf(
                    MediaStore.Images.Media._ID,
                    MediaStore.Images.Media.MIME_TYPE,
                    MediaStore.Images.Media.DISPLAY_NAME
                ),
                null,
                null,
                null
            )?.use { cursor ->
                if (!cursor.moveToFirst()) return null
                val mime = cursor.getString(cursor.getColumnIndexOrThrow(MediaStore.Images.Media.MIME_TYPE))
                val name = cursor.getString(cursor.getColumnIndexOrThrow(MediaStore.Images.Media.DISPLAY_NAME))
                if (!isStrictImage(mime, name)) return null
                PhotoItem(mediaId = mediaId, mimeType = mime ?: "image/jpeg")
            }
        } catch (_: Exception) {
            null
        }
    }

    fun photoExists(context: Context, mediaId: Long): Boolean {
        return getPhotoItemById(context, mediaId) != null
    }

    fun getPhotoDetails(context: Context, mediaId: Long): PhotoDetails? {
        if (mediaId <= 0L || !hasPhotoPermission(context)) return null
        val uri = ContentUris.withAppendedId(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, mediaId)
        val cols = ArrayList<String>().apply {
            add(MediaStore.Images.Media._ID)
            add(MediaStore.Images.Media.DISPLAY_NAME)
            add(MediaStore.Images.Media.BUCKET_DISPLAY_NAME)
            add(MediaStore.Images.Media.MIME_TYPE)
            add(MediaStore.Images.Media.DATE_TAKEN)
            add(MediaStore.Images.Media.DATE_MODIFIED)
            add(MediaStore.Images.Media.WIDTH)
            add(MediaStore.Images.Media.HEIGHT)
            add(MediaStore.Images.Media.SIZE)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                add(MediaStore.Images.Media.IS_FAVORITE)
            }
        }
        return try {
            context.contentResolver.query(uri, cols.toTypedArray(), null, null, null)?.use { c ->
                if (!c.moveToFirst()) return null
                val name = c.getString(c.getColumnIndexOrThrow(MediaStore.Images.Media.DISPLAY_NAME)) ?: "Foto"
                val album = c.getString(c.getColumnIndexOrThrow(MediaStore.Images.Media.BUCKET_DISPLAY_NAME)) ?: "Galería"
                val mime = c.getString(c.getColumnIndexOrThrow(MediaStore.Images.Media.MIME_TYPE)) ?: "image/jpeg"
                if (!isStrictImage(mime, name)) return null

                val takenIdx = c.getColumnIndex(MediaStore.Images.Media.DATE_TAKEN)
                val taken = if (takenIdx >= 0 && !c.isNull(takenIdx)) c.getLong(takenIdx) else 0L
                val modIdx = c.getColumnIndex(MediaStore.Images.Media.DATE_MODIFIED)
                val mod = if (modIdx >= 0 && !c.isNull(modIdx)) c.getLong(modIdx) * 1000L else 0L
                val dateMs = if (taken > 0L) taken else mod

                val wIdx = c.getColumnIndex(MediaStore.Images.Media.WIDTH)
                val hIdx = c.getColumnIndex(MediaStore.Images.Media.HEIGHT)
                val sIdx = c.getColumnIndex(MediaStore.Images.Media.SIZE)
                val width = if (wIdx >= 0 && !c.isNull(wIdx)) c.getInt(wIdx) else 0
                val height = if (hIdx >= 0 && !c.isNull(hIdx)) c.getInt(hIdx) else 0
                val sizeBytes = if (sIdx >= 0 && !c.isNull(sIdx)) c.getLong(sIdx) else 0L

                val isFav = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    val fIdx = c.getColumnIndex(MediaStore.Images.Media.IS_FAVORITE)
                    fIdx >= 0 && !c.isNull(fIdx) && c.getInt(fIdx) == 1
                } else {
                    false
                }

                PhotoDetails(
                    mediaId = mediaId,
                    displayName = name,
                    albumName = album,
                    mimeType = mime,
                    dateMillis = dateMs,
                    width = width,
                    height = height,
                    sizeBytes = sizeBytes,
                    isFavorite = isFav
                )
            }
        } catch (_: Exception) {
            null
        }
    }

    fun getPhotoDateMillis(context: Context, mediaId: Long): Long {
        if (mediaId <= 0L || !hasPhotoPermission(context)) return 0L
        val uri = ContentUris.withAppendedId(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, mediaId)
        return try {
            context.contentResolver.query(
                uri,
                arrayOf(
                    MediaStore.Images.Media.DATE_TAKEN,
                    MediaStore.Images.Media.DATE_MODIFIED
                ),
                null,
                null,
                null
            )?.use { cursor ->
                if (!cursor.moveToFirst()) return 0L
                val takenIdx = cursor.getColumnIndex(MediaStore.Images.Media.DATE_TAKEN)
                val taken = if (takenIdx >= 0 && !cursor.isNull(takenIdx)) cursor.getLong(takenIdx) else 0L
                if (taken > 0L) {
                    taken
                } else {
                    val modIdx = cursor.getColumnIndex(MediaStore.Images.Media.DATE_MODIFIED)
                    val modSec = if (modIdx >= 0 && !cursor.isNull(modIdx)) cursor.getLong(modIdx) else 0L
                    modSec * 1000L
                }
            } ?: 0L
        } catch (_: Exception) {
            0L
        }
    }

    private data class MutableAlbumAcc(
        val bucketId: String,
        val name: String,
        var count: Int,
        val coverMediaId: Long
    )
}
