package com.damian.fotowidget

import android.appwidget.AppWidgetManager
import android.content.ClipData
import android.content.ContentUris
import android.content.Intent
import android.graphics.Bitmap
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.util.LruCache
import android.util.TypedValue
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.doOnLayout
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.card.MaterialCardView
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Visor propio: la tira de fotos de abajo es la que se desliza y la foto que queda en el centro
 * es la que se muestra. El gesto de deslizar se detecta en toda la pantalla.
 */
class InAppGalleryActivity : AppCompatActivity() {

    private var appWidgetId = AppWidgetManager.INVALID_APPWIDGET_ID
    private var initialMediaId = -1L

    private lateinit var ivMain: ZoomableImageView
    private lateinit var layoutTopBar: LinearLayout
    private lateinit var layoutBottomBar: LinearLayout
    private lateinit var tvCounter: TextView
    private lateinit var rvFilmstrip: RecyclerView
    private lateinit var stripLayoutManager: LinearLayoutManager
    private lateinit var btnFavorite: LinearLayout
    private lateinit var ivFavorite: ImageView
    private lateinit var btnSetWidget: LinearLayout
    private lateinit var btnExclude: LinearLayout
    private lateinit var btnConfig: ImageButton

    private lateinit var filmstripAdapter: FilmstripAdapter

    private val photoIds = ArrayList<Long>()
    private var currentIndex = -1
    private var currentIsFavorite = false
    private var barsVisible = true
    private var albumLabel = "Galería"
    private var activeWidgetFilter = PhotoFilterMode.NONE
    private var suppressCenterDetect = true

    private val bgExecutor = Executors.newSingleThreadExecutor()
    private val fullImgExecutor = Executors.newFixedThreadPool(2)
    private val stripThumbExecutor = Executors.newFixedThreadPool(3)
    private val mainHandler = Handler(Looper.getMainLooper())

    private val stripThumbCache = LruCache<Long, Bitmap>(160)
    private val fullImgCache = object : LruCache<Long, Bitmap>(24 * 1024) { // ~24 MB
        override fun sizeOf(key: Long, value: Bitmap): Int {
            return (value.allocationByteCount / 1024).coerceAtLeast(1)
        }
    }

    private val dateTimeFormat = SimpleDateFormat("dd/MM/yyyy HH:mm", Locale.getDefault())

    private val loadFullRunnable = Runnable {
        val id = currentMediaId() ?: return@Runnable
        refreshCurrentPhotoMeta()
        if (fullImgCache.get(id) != null || fullImgExecutor.isShutdown) return@Runnable
        val appCtx = applicationContext
        fullImgExecutor.execute {
            val bmp = ImageUtils.loadFullScreenBitmap(appCtx, id, maxDim = 1920)
            if (bmp != null) {
                fullImgCache.put(id, bmp)
                mainHandler.post {
                    if (!isFinishing && !isDestroyed && currentMediaId() == id) {
                        ivMain.setImageBitmap(bmp)
                    }
                }
            }
        }
    }

    private val favoriteLauncher = registerForActivityResult(
        ActivityResultContracts.StartIntentSenderForResult()
    ) { result ->
        if (result.resultCode == RESULT_OK) {
            currentIsFavorite = !currentIsFavorite
            updateFavoriteIcon()
            val msg = if (currentIsFavorite) "Agregada a Favoritos" else "Quitada de Favoritos"
            Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
        } else {
            refreshCurrentPhotoMeta()
        }
    }

    private val configLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) {
        // Al volver de configurar el widget se recarga la lista (filtro, exclusiones, álbumes)
        loadAlbumPhotos(currentMediaId() ?: initialMediaId)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_in_app_gallery)

        appWidgetId = intent.getIntExtra(EXTRA_WIDGET_ID, AppWidgetManager.INVALID_APPWIDGET_ID)
        initialMediaId = intent.getLongExtra(EXTRA_INITIAL_MEDIA_ID, -1L)

        ivMain = findViewById(R.id.iv_main_photo)
        layoutTopBar = findViewById(R.id.layout_top_bar)
        layoutBottomBar = findViewById(R.id.layout_bottom_bar)
        tvCounter = findViewById(R.id.tv_viewer_counter)
        rvFilmstrip = findViewById(R.id.rv_filmstrip)
        btnFavorite = findViewById(R.id.btn_action_favorite)
        ivFavorite = findViewById(R.id.iv_action_favorite)
        btnSetWidget = findViewById(R.id.btn_action_set_widget)
        btnExclude = findViewById(R.id.btn_action_exclude)
        btnConfig = findViewById(R.id.btn_viewer_config)

        btnFavorite.visibility = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) View.VISIBLE else View.GONE

        val hasValidWidget = appWidgetId != AppWidgetManager.INVALID_APPWIDGET_ID &&
            WidgetPrefs.isConfigured(this, appWidgetId)
        btnSetWidget.visibility = if (hasValidWidget) View.VISIBLE else View.GONE
        btnExclude.visibility = if (hasValidWidget) View.VISIBLE else View.GONE
        btnConfig.visibility = if (hasValidWidget) View.VISIBLE else View.GONE

        // Atrás (botón del visor y gesto/botón del sistema) siempre lleva a la home de la app
        findViewById<ImageButton>(R.id.btn_viewer_back).setOnClickListener { goHome() }
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                goHome()
            }
        })

        btnConfig.setOnClickListener { openWidgetConfig() }
        findViewById<ImageButton>(R.id.btn_viewer_info).setOnClickListener { showCurrentPhotoInfo() }
        findViewById<ImageButton>(R.id.btn_viewer_external).setOnClickListener { openCurrentInExternalApp() }

        btnFavorite.setOnClickListener { toggleNativeFavorite() }
        btnExclude.setOnClickListener { excludeCurrentPhotoFromWidget() }
        btnSetWidget.setOnClickListener { putCurrentPhotoOnWidget() }
        findViewById<LinearLayout>(R.id.btn_action_download).setOnClickListener { saveCopyOfCurrentPhoto() }
        findViewById<LinearLayout>(R.id.btn_action_share).setOnClickListener { shareCurrentPhoto() }

        ivMain.onSingleTap = { toggleBarsVisibility() }
        ivMain.swipeListener = object : ZoomableImageView.SwipeListener {
            override fun onTouchDown() {
                rvFilmstrip.stopScroll()
            }

            override fun onSwipeDrag(dx: Float) {
                rvFilmstrip.scrollBy((-dx * SWIPE_FACTOR).roundToInt(), 0)
            }

            override fun onSwipeRelease(velocityX: Float) {
                val flung = abs(velocityX) > 200f &&
                    rvFilmstrip.fling((-velocityX * SWIPE_FACTOR).roundToInt(), 0)
                if (!flung) snapToCenter()
            }
        }

        stripLayoutManager = LinearLayoutManager(this, LinearLayoutManager.HORIZONTAL, false)
        filmstripAdapter = FilmstripAdapter()
        rvFilmstrip.layoutManager = stripLayoutManager
        rvFilmstrip.itemAnimator = null
        rvFilmstrip.setHasFixedSize(true)
        rvFilmstrip.adapter = filmstripAdapter
        rvFilmstrip.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrolled(recyclerView: RecyclerView, dx: Int, dy: Int) {
                updateStripVisualEmphasis()
                if (suppressCenterDetect) return
                val p = findCenterPosition()
                if (p >= 0 && p != currentIndex) showPhotoAt(p)
            }

            override fun onScrollStateChanged(recyclerView: RecyclerView, newState: Int) {
                if (newState == RecyclerView.SCROLL_STATE_IDLE && !suppressCenterDetect) {
                    snapToCenter()
                }
            }
        })

        loadAlbumPhotos(initialMediaId)
    }

    override fun onDestroy() {
        super.onDestroy()
        mainHandler.removeCallbacksAndMessages(null)
        bgExecutor.shutdownNow()
        fullImgExecutor.shutdownNow()
        stripThumbExecutor.shutdownNow()
    }

    private fun goHome() {
        val home = Intent(this, MainActivity::class.java).apply {
            addFlags(
                Intent.FLAG_ACTIVITY_CLEAR_TOP or
                    Intent.FLAG_ACTIVITY_SINGLE_TOP or
                    Intent.FLAG_ACTIVITY_NEW_TASK
            )
        }
        startActivity(home)
        finish()
    }

    private fun openWidgetConfig() {
        if (appWidgetId == AppWidgetManager.INVALID_APPWIDGET_ID) return
        val intent = Intent(this, WidgetConfigActivity::class.java).apply {
            putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, appWidgetId)
        }
        configLauncher.launch(intent)
    }

    private fun loadAlbumPhotos(focusMediaId: Long) {
        val appCtx = applicationContext
        bgExecutor.execute {
            val hasWidget = appWidgetId != AppWidgetManager.INVALID_APPWIDGET_ID &&
                WidgetPrefs.isConfigured(appCtx, appWidgetId)

            val list: MutableList<Long>
            if (hasWidget) {
                val cfg = WidgetPrefs.getConfig(appCtx, appWidgetId)
                albumLabel = cfg.albumSummary
                activeWidgetFilter = cfg.filterMode
                val excluded = cfg.excludedMediaIds
                val raw = AlbumRepository.getPhotoIdsForSelection(appCtx, cfg.allPhotos, cfg.bucketIds)
                list = raw.filter { it !in excluded || it == focusMediaId }.toMutableList()
            } else {
                val details = AlbumRepository.getPhotoDetails(appCtx, focusMediaId)
                albumLabel = details?.albumName ?: "Galería"
                list = AlbumRepository
                    .getPhotoIdsForSelection(appCtx, allPhotos = true, bucketIds = emptySet())
                    .toMutableList()
            }

            if (focusMediaId > 0L && focusMediaId !in list) {
                if (AlbumRepository.photoExists(appCtx, focusMediaId)) list.add(0, focusMediaId)
            }
            val startIdx = if (focusMediaId > 0L) list.indexOf(focusMediaId).coerceAtLeast(0) else 0

            mainHandler.post {
                if (isFinishing || isDestroyed) return@post
                if (list.isEmpty()) {
                    Toast.makeText(this, "No hay fotos disponibles en este álbum", Toast.LENGTH_SHORT).show()
                    goHome()
                    return@post
                }
                suppressCenterDetect = true
                photoIds.clear()
                photoIds.addAll(list)
                currentIndex = -1
                filmstripAdapter.notifyDataSetChanged()

                rvFilmstrip.doOnLayout {
                    applyStripPadding()
                    stripLayoutManager.scrollToPositionWithOffset(startIdx, 0)
                    rvFilmstrip.post {
                        updateStripVisualEmphasis()
                        showPhotoAt(startIdx)
                        // Se habilita la detección recién cuando la tira ya está en su lugar
                        rvFilmstrip.post { suppressCenterDetect = false }
                    }
                }
            }
        }
    }

    private fun applyStripPadding() {
        val pad = (rvFilmstrip.width / 2 - dpToPx(25f)).coerceAtLeast(0)
        if (rvFilmstrip.paddingLeft != pad) rvFilmstrip.setPadding(pad, 0, pad, 0)
    }

    private fun currentMediaId(): Long? = photoIds.getOrNull(currentIndex)

    /** Posición de la miniatura más cercana al centro de la tira. */
    private fun findCenterPosition(): Int {
        val centerX = rvFilmstrip.width / 2f
        var best = -1
        var bestDist = Float.MAX_VALUE
        for (i in 0 until rvFilmstrip.childCount) {
            val child = rvFilmstrip.getChildAt(i)
            val d = abs((child.left + child.right) / 2f - centerX)
            if (d < bestDist) {
                val pos = rvFilmstrip.getChildAdapterPosition(child)
                if (pos != RecyclerView.NO_POSITION) {
                    bestDist = d
                    best = pos
                }
            }
        }
        return best
    }

    /** Acomoda suavemente la miniatura más cercana justo en el centro. */
    private fun snapToCenter() {
        val p = findCenterPosition()
        if (p < 0) return
        val child = stripLayoutManager.findViewByPosition(p) ?: return
        val dx = ((child.left + child.right) / 2f - rvFilmstrip.width / 2f).roundToInt()
        if (abs(dx) > 1) rvFilmstrip.smoothScrollBy(dx, 0)
    }

    private fun scrollToCenterOn(position: Int) {
        val child = stripLayoutManager.findViewByPosition(position)
        if (child != null) {
            val dx = ((child.left + child.right) / 2f - rvFilmstrip.width / 2f).roundToInt()
            rvFilmstrip.smoothScrollBy(dx, 0)
        } else {
            stripLayoutManager.scrollToPositionWithOffset(position, 0)
        }
    }

    /** Resalta visualmente la miniatura que pasa por el centro de la tira. */
    private fun updateStripVisualEmphasis() {
        val centerX = rvFilmstrip.width / 2f
        if (centerX <= 0f) return
        val falloff = dpToPx(56f).toFloat().coerceAtLeast(1f)
        for (i in 0 until rvFilmstrip.childCount) {
            val child = rvFilmstrip.getChildAt(i)
            val dist = abs((child.left + child.right) / 2f - centerX)
            val t = (1f - (dist / falloff)).coerceIn(0f, 1f)
            val scale = 0.90f + 0.18f * t
            child.scaleX = scale
            child.scaleY = scale
            child.alpha = 0.58f + 0.42f * t
        }
    }

    private fun showPhotoAt(position: Int) {
        if (position !in photoIds.indices) return
        currentIndex = position
        val id = photoIds[position]
        updateCounterText()

        val full = fullImgCache.get(id)
        if (full != null && !full.isRecycled) {
            ivMain.setImageBitmap(full)
        } else {
            val thumb = stripThumbCache.get(id)
            if (thumb != null && !thumb.isRecycled) {
                ivMain.setImageBitmap(thumb)
            } else if (!stripThumbExecutor.isShutdown) {
                // Cargar miniatura rápida de inmediato sin poner la pantalla en negro mientras se desliza rápido
                val appCtx = applicationContext
                stripThumbExecutor.execute {
                    val bmp = ImageUtils.loadThumbnail(appCtx, id, 200)
                    if (bmp != null) {
                        stripThumbCache.put(id, bmp)
                        mainHandler.post {
                            if (!isFinishing && !isDestroyed && currentMediaId() == id && fullImgCache.get(id) == null) {
                                ivMain.setImageBitmap(bmp)
                            }
                        }
                    }
                }
            }
        }
        mainHandler.removeCallbacks(loadFullRunnable)
        mainHandler.postDelayed(loadFullRunnable, if (full != null) 0L else 75L)
    }

    private fun toggleBarsVisibility() {
        barsVisible = !barsVisible
        val targetAlpha = if (barsVisible) 1f else 0f
        if (barsVisible) {
            layoutTopBar.visibility = View.VISIBLE
            layoutBottomBar.visibility = View.VISIBLE
        }
        layoutTopBar.animate().alpha(targetAlpha).setDuration(180).withEndAction {
            if (!barsVisible) layoutTopBar.visibility = View.GONE
        }.start()
        layoutBottomBar.animate().alpha(targetAlpha).setDuration(180).withEndAction {
            if (!barsVisible) layoutBottomBar.visibility = View.GONE
        }.start()
    }

    private fun updateCounterText() {
        tvCounter.text = if (photoIds.isEmpty() || currentIndex < 0) {
            ""
        } else {
            "${currentIndex + 1} / ${photoIds.size} · $albumLabel"
        }
    }

    private fun refreshCurrentPhotoMeta() {
        val mediaId = currentMediaId() ?: return
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R || bgExecutor.isShutdown) return
        val appCtx = applicationContext
        bgExecutor.execute {
            val details = AlbumRepository.getPhotoDetails(appCtx, mediaId)
            mainHandler.post {
                if (isFinishing || isDestroyed) return@post
                if (currentMediaId() == mediaId && details != null) {
                    currentIsFavorite = details.isFavorite
                    updateFavoriteIcon()
                }
            }
        }
    }

    private fun updateFavoriteIcon() {
        ivFavorite.setImageResource(
            if (currentIsFavorite) R.drawable.ic_heart_filled else R.drawable.ic_heart_outline
        )
    }

    private fun toggleNativeFavorite() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return
        val mediaId = currentMediaId() ?: return
        val uri = ContentUris.withAppendedId(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, mediaId)
        try {
            val pi = MediaStore.createFavoriteRequest(contentResolver, listOf(uri), !currentIsFavorite)
            favoriteLauncher.launch(IntentSenderRequest.Builder(pi.intentSender).build())
        } catch (_: Exception) {
            Toast.makeText(this, "Tu galería no admite marcar favoritos desde acá", Toast.LENGTH_SHORT).show()
        }
    }

    private fun putCurrentPhotoOnWidget() {
        val mediaId = currentMediaId() ?: return
        if (appWidgetId == AppWidgetManager.INVALID_APPWIDGET_ID) return
        PhotoWidgetProvider.setSpecificPhotoAsync(this, appWidgetId, mediaId)
        Toast.makeText(this, "¡Foto aplicada al widget!", Toast.LENGTH_SHORT).show()
    }

    private fun shareCurrentPhoto() {
        val mediaId = currentMediaId() ?: return
        val item = AlbumRepository.getPhotoItemById(this, mediaId)
        val uri = ContentUris.withAppendedId(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, mediaId)
        val mime = item?.mimeType ?: "image/jpeg"

        val shareIntent = Intent(Intent.ACTION_SEND).apply {
            type = mime
            putExtra(Intent.EXTRA_STREAM, uri)
            clipData = ClipData.newRawUri("photo", uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        try {
            startActivity(Intent.createChooser(shareIntent, "Compartir foto"))
        } catch (_: Exception) {
            Toast.makeText(this, "No se encontró ninguna app para compartir", Toast.LENGTH_SHORT).show()
        }
    }

    private fun saveCopyOfCurrentPhoto() {
        val mediaId = currentMediaId() ?: return
        if (activeWidgetFilter != PhotoFilterMode.NONE) {
            val options = arrayOf(
                "Descargar foto original",
                "Descargar con filtro (${activeWidgetFilter.label})"
            )
            MaterialAlertDialogBuilder(this)
                .setTitle("Guardar en Imágenes/FotoWidgetReal")
                .setItems(options) { _, which ->
                    val chosenFilter = if (which == 1) activeWidgetFilter else PhotoFilterMode.NONE
                    performSaveCopy(mediaId, chosenFilter)
                }
                .show()
        } else {
            performSaveCopy(mediaId, PhotoFilterMode.NONE)
        }
    }

    private fun performSaveCopy(mediaId: Long, filter: PhotoFilterMode) {
        if (bgExecutor.isShutdown) return
        val appCtx = applicationContext
        Toast.makeText(this, "Descargando foto...", Toast.LENGTH_SHORT).show()
        bgExecutor.execute {
            val dateMs = AlbumRepository.getPhotoDateMillis(appCtx, mediaId)
            val ok = ImageUtils.savePhotoCopyToGallery(appCtx, mediaId, filter, dateMs)
            mainHandler.post {
                if (isFinishing || isDestroyed) return@post
                if (ok) {
                    Toast.makeText(this, "Guardada en Imágenes/FotoWidgetReal", Toast.LENGTH_LONG).show()
                } else {
                    Toast.makeText(this, "No se pudo guardar la copia", Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    private fun excludeCurrentPhotoFromWidget() {
        val mediaId = currentMediaId() ?: return
        if (appWidgetId == AppWidgetManager.INVALID_APPWIDGET_ID) return
        if (photoIds.size <= 1) {
            Toast.makeText(this, "No podés excluir la única foto activa del widget", Toast.LENGTH_LONG).show()
            return
        }

        WidgetPrefs.addExcludedPhoto(this, appWidgetId, mediaId)
        val cfg = WidgetPrefs.getConfig(this, appWidgetId)
        if (cfg.currentMediaId == mediaId) {
            PhotoWidgetProvider.triggerUpdateAsync(this, appWidgetId, pickNewPhoto = true)
        }

        val removedIdx = currentIndex
        photoIds.removeAt(removedIdx)
        filmstripAdapter.notifyItemRemoved(removedIdx)
        currentIndex = -1
        rvFilmstrip.post {
            val found = findCenterPosition()
            val p = if (found >= 0) found else removedIdx.coerceAtMost(photoIds.lastIndex)
            showPhotoAt(p)
            snapToCenter()
        }
        Toast.makeText(this, "Foto excluida de este widget", Toast.LENGTH_SHORT).show()
    }

    private fun showCurrentPhotoInfo() {
        val mediaId = currentMediaId() ?: return
        if (bgExecutor.isShutdown) return
        val appCtx = applicationContext
        bgExecutor.execute {
            val details = AlbumRepository.getPhotoDetails(appCtx, mediaId)
            mainHandler.post {
                if (isFinishing || isDestroyed || details == null) return@post
                val sizeMb = String.format(Locale.getDefault(), "%.2f MB", details.sizeBytes / (1024.0 * 1024.0))
                val dateStr = if (details.dateMillis > 0L) dateTimeFormat.format(Date(details.dateMillis)) else "Desconocida"
                val resStr = if (details.width > 0 && details.height > 0) "${details.width} × ${details.height} px" else "Estándar"
                val message = buildString {
                    appendLine("Archivo: ${details.displayName}")
                    appendLine("Álbum: ${details.albumName}")
                    appendLine("Fecha: $dateStr")
                    appendLine("Resolución: $resStr")
                    append("Tamaño: $sizeMb")
                }
                MaterialAlertDialogBuilder(this)
                    .setTitle("Detalles de la foto")
                    .setMessage(message)
                    .setPositiveButton("Cerrar", null)
                    .show()
            }
        }
    }

    private fun openCurrentInExternalApp() {
        val mediaId = currentMediaId() ?: return
        val item = AlbumRepository.getPhotoItemById(this, mediaId)
        val opened = GalleryHelper.openPhotoExternal(
            context = this,
            mediaId = mediaId,
            mimeType = item?.mimeType ?: "image/jpeg",
            preferredPackage = "",
            forceChooser = true
        )
        if (!opened) {
            Toast.makeText(this, "No se encontró otra app de galería", Toast.LENGTH_SHORT).show()
        }
    }

    private fun dpToPx(dp: Float): Int {
        return TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP,
            dp,
            resources.displayMetrics
        ).roundToInt()
    }

    // =========================================================================
    // TIRA DE MINIATURAS (la del centro es la foto que se está viendo)
    // =========================================================================
    private inner class FilmstripAdapter :
        RecyclerView.Adapter<FilmstripAdapter.StripHolder>() {

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): StripHolder {
            val view = LayoutInflater.from(parent.context)
                .inflate(R.layout.item_filmstrip_thumb, parent, false)
            return StripHolder(view)
        }

        override fun onBindViewHolder(holder: StripHolder, position: Int) {
            holder.bind(photoIds[position])
        }

        override fun getItemCount(): Int = photoIds.size

        inner class StripHolder(itemView: View) : RecyclerView.ViewHolder(itemView) {
            private val card: MaterialCardView = itemView.findViewById(R.id.card_strip_thumb)
            private val img: ImageView = itemView.findViewById(R.id.iv_strip_thumb)

            fun bind(mediaId: Long) {
                img.tag = mediaId
                val cached = stripThumbCache.get(mediaId)
                if (cached != null && !cached.isRecycled) {
                    img.setImageBitmap(cached)
                } else {
                    img.setImageDrawable(null)
                    val appCtx = itemView.context.applicationContext
                    if (!stripThumbExecutor.isShutdown) {
                        stripThumbExecutor.execute {
                            val bmp = ImageUtils.loadThumbnail(appCtx, mediaId, 160)
                            if (bmp != null) {
                                stripThumbCache.put(mediaId, bmp)
                                mainHandler.post {
                                    if (img.tag == mediaId) img.setImageBitmap(bmp)
                                    // Si es la foto que se está viendo y todavía no tenía imagen, mostrarla
                                    if (currentMediaId() == mediaId && fullImgCache.get(mediaId) == null) {
                                        ivMain.setImageBitmap(bmp)
                                    }
                                }
                            }
                        }
                    }
                }

                card.setOnClickListener {
                    val pos = bindingAdapterPosition
                    if (pos != RecyclerView.NO_POSITION) scrollToCenterOn(pos)
                }
            }
        }
    }

    companion object {
        const val EXTRA_WIDGET_ID = "extra_widget_id"
        const val EXTRA_INITIAL_MEDIA_ID = "extra_initial_media_id"
        private const val SWIPE_FACTOR = 1.6f
    }
}
