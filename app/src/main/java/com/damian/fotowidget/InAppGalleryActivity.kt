package com.damian.fotowidget

import android.appwidget.AppWidgetManager
import android.content.ClipData
import android.content.ContentUris
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.util.DisplayMetrics
import android.util.LruCache
import android.util.TypedValue
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.animation.DecelerateInterpolator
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
import androidx.recyclerview.widget.LinearSmoothScroller
import androidx.recyclerview.widget.LinearSnapHelper
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.card.MaterialCardView
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.PriorityBlockingQueue
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Visor propio integrado con ventana deslizante exacta de ±10 fotos en alta definición:
 * 1. Al entrar carga la foto actual y en segundo plano las 10 anteriores y 10 siguientes (ordenadas por cercanía).
 * 2. Nunca desaloja una foto cercana por culpa de una lejana: mantiene un mapa exacto de las ≤21 fotos dentro
 *    de `[anchor - 10 .. anchor + 10]` y descarga explícitamente las que quedan a >10 de distancia.
 * 3. Al avanzar 1 foto, las vecinas ya están decodificadas al 100% en RAM (0ms, sin verse borrosas) y solo
 *    se encola la nueva foto que entra en el borde +10 o -10.
 * 4. Si el usuario salta muy lejos con la tira inferior (o con "Actualizar foto"), cuando frena/apunta al
 *    destino limpia las lejanas y precarga la nueva foto y sus ±10 vecinas.
 */
class InAppGalleryActivity : AppCompatActivity() {

    private data class PreloadJob(
        val targetIndex: Int,
        val mediaId: Long,
        val distanceAtEnqueue: Int,
        val seq: Long
    ) : Comparable<PreloadJob> {
        override fun compareTo(other: PreloadJob): Int {
            val cmp = distanceAtEnqueue.compareTo(other.distanceAtEnqueue)
            return if (cmp != 0) cmp else seq.compareTo(other.seq)
        }
    }

    private var appWidgetId = AppWidgetManager.INVALID_APPWIDGET_ID
    private var initialMediaId = -1L
    private var openedFromWidget = false

    private lateinit var ivPrev: ImageView
    private lateinit var ivMain: ZoomableImageView
    private lateinit var ivNext: ImageView
    private lateinit var layoutTopBar: LinearLayout
    private lateinit var layoutBottomBar: LinearLayout
    private lateinit var tvCounter: TextView
    private lateinit var rvFilmstrip: RecyclerView
    private lateinit var stripLayoutManager: LinearLayoutManager
    private lateinit var btnFavorite: LinearLayout
    private lateinit var ivFavorite: ImageView
    private lateinit var btnSetWidget: LinearLayout
    private lateinit var btnExclude: LinearLayout
    private lateinit var ivExclude: ImageView
    private lateinit var tvExclude: TextView
    private lateinit var btnRefreshPhoto: LinearLayout
    private lateinit var btnConfig: ImageButton

    private lateinit var filmstripAdapter: FilmstripAdapter

    private val photoIds = ArrayList<Long>()
    private val excludedInSession = HashSet<Long>()
    private var appliedWidgetMediaId = -1L

    @Volatile
    private var currentIndex = -1

    @Volatile
    private var preloadAnchorIndex = -1

    private var currentIsFavorite = false
    private var barsVisible = true
    private var albumLabel = "Galería"
    private var suppressCenterDetect = true
    private var isProgrammaticFastJump = false

    private var mainSwipeOffsetX = 0f
    private var pendingSlideTargetIndex = -1
    private var slowTailFrames = 0

    private val slideInterpolator = DecelerateInterpolator(1.6f)

    // Ventana exacta en RAM de las ≤21 fotos a tamaño completo (±10 alrededor del ancla actual)
    private val windowBitmaps = ConcurrentHashMap<Long, Bitmap>(28)
    private val inFlightFullLoads = ConcurrentHashMap.newKeySet<Long>()
    private val preloadQueue = PriorityBlockingQueue<PreloadJob>()
    private val jobSeq = AtomicLong(0L)
    private val workersAlive = AtomicBoolean(true)
    private val workerThreads = ArrayList<Thread>(3)

    private val bgExecutor = Executors.newSingleThreadExecutor()
    private val stripThumbExecutor = Executors.newFixedThreadPool(3)
    private val mainHandler = Handler(Looper.getMainLooper())

    private val stripThumbCache = LruCache<Long, Bitmap>(240)
    private val dateTimeFormat = SimpleDateFormat("dd/MM/yyyy HH:mm", Locale.getDefault())

    private val metaRunnable = Runnable {
        refreshCurrentPhotoMeta()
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
        loadAlbumPhotos(currentMediaId() ?: initialMediaId)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_in_app_gallery)

        startPreloadWorkers()

        appWidgetId = intent.getIntExtra(EXTRA_WIDGET_ID, AppWidgetManager.INVALID_APPWIDGET_ID)
        initialMediaId = intent.getLongExtra(EXTRA_INITIAL_MEDIA_ID, -1L)
        openedFromWidget = intent.getBooleanExtra(EXTRA_FROM_WIDGET, false)

        ivPrev = findViewById(R.id.iv_prev_photo)
        ivMain = findViewById(R.id.iv_main_photo)
        ivNext = findViewById(R.id.iv_next_photo)
        layoutTopBar = findViewById(R.id.layout_top_bar)
        layoutBottomBar = findViewById(R.id.layout_bottom_bar)
        tvCounter = findViewById(R.id.tv_viewer_counter)
        rvFilmstrip = findViewById(R.id.rv_filmstrip)
        btnFavorite = findViewById(R.id.btn_action_favorite)
        ivFavorite = findViewById(R.id.iv_action_favorite)
        btnSetWidget = findViewById(R.id.btn_action_set_widget)
        btnExclude = findViewById(R.id.btn_action_exclude)
        ivExclude = findViewById(R.id.iv_action_exclude)
        tvExclude = findViewById(R.id.tv_action_exclude)
        btnRefreshPhoto = findViewById(R.id.btn_action_refresh)
        btnConfig = findViewById(R.id.btn_viewer_config)

        btnFavorite.visibility = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) View.VISIBLE else View.GONE

        val hasValidWidget = appWidgetId != AppWidgetManager.INVALID_APPWIDGET_ID &&
            WidgetPrefs.isConfigured(this, appWidgetId)
        btnSetWidget.visibility = if (hasValidWidget) View.VISIBLE else View.GONE
        btnExclude.visibility = if (hasValidWidget) View.VISIBLE else View.GONE
        btnRefreshPhoto.visibility = if (hasValidWidget) View.VISIBLE else View.GONE
        btnConfig.visibility = if (hasValidWidget) View.VISIBLE else View.GONE

        findViewById<ImageButton>(R.id.btn_viewer_back).setOnClickListener { handleBackNavigation() }
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                handleBackNavigation()
            }
        })

        btnConfig.setOnClickListener { openWidgetConfig() }
        findViewById<ImageButton>(R.id.btn_viewer_info).setOnClickListener { showCurrentPhotoInfo() }
        findViewById<ImageButton>(R.id.btn_viewer_external).setOnClickListener { openCurrentInExternalApp() }

        btnFavorite.setOnClickListener { toggleNativeFavorite() }
        btnExclude.setOnClickListener { toggleExcludeCurrentPhoto() }
        btnSetWidget.setOnClickListener { putCurrentPhotoOnWidget() }
        btnRefreshPhoto.setOnClickListener { pickRandomPhotoAndScrollToIt() }
        findViewById<LinearLayout>(R.id.btn_action_share).setOnClickListener { shareCurrentPhoto() }

        // Deslizamiento 1 a 1 ultra sensible con seguimiento amplificado
        ivMain.onSingleTap = { toggleBarsVisibility() }
        ivMain.swipeListener = object : ZoomableImageView.SwipeListener {
            override fun onTouchDown() {
                finishPendingSlideImmediately()
                mainSwipeOffsetX = 0f
                rvFilmstrip.stopScroll()
                isProgrammaticFastJump = false
            }

            override fun onSwipeDrag(dx: Float) {
                val boostedDx = dx * 1.25f
                val atStartEdge = currentIndex <= 0 && (mainSwipeOffsetX + boostedDx) > 0f
                val atEndEdge = currentIndex >= photoIds.lastIndex && (mainSwipeOffsetX + boostedDx) < 0f
                val dampedDx = if (atStartEdge || atEndEdge) boostedDx * 0.22f else boostedDx
                mainSwipeOffsetX += dampedDx
                positionThreePanes(mainSwipeOffsetX)
            }

            override fun onSwipeRelease(velocityX: Float) {
                val w = pageSpanPx()
                // Ultra sensible: basta con mover apenas un 3% del ancho (~11dp) o un roce suave (75 px/s)
                val distThreshold = w * 0.03f
                val velThreshold = 75f

                val goNext = currentIndex < photoIds.lastIndex &&
                    ((mainSwipeOffsetX < -distThreshold && velocityX <= 70f) || velocityX < -velThreshold)
                val goPrev = currentIndex > 0 &&
                    ((mainSwipeOffsetX > distThreshold && velocityX >= -70f) || velocityX > velThreshold)

                when {
                    goNext -> animateCommitToNeighbor(currentIndex + 1, toNext = true)
                    goPrev -> animateCommitToNeighbor(currentIndex - 1, toNext = false)
                    else -> animateCancelSwipeBack()
                }
            }
        }

        // Tira inferior rápida con inercia calibrada
        stripLayoutManager = LinearLayoutManager(this, LinearLayoutManager.HORIZONTAL, false)
        filmstripAdapter = FilmstripAdapter()
        rvFilmstrip.layoutManager = stripLayoutManager
        rvFilmstrip.itemAnimator = null
        rvFilmstrip.setHasFixedSize(true)
        rvFilmstrip.adapter = filmstripAdapter

        val snappyHelper = object : LinearSnapHelper() {
            override fun createScroller(layoutManager: RecyclerView.LayoutManager): RecyclerView.SmoothScroller? {
                if (layoutManager !is RecyclerView.SmoothScroller.ScrollVectorProvider) return null
                return object : LinearSmoothScroller(rvFilmstrip.context) {
                    override fun onTargetFound(
                        targetView: View,
                        state: RecyclerView.State,
                        action: Action
                    ) {
                        val snapDistances = calculateDistanceToFinalSnap(layoutManager, targetView) ?: return
                        val dx = snapDistances[0]
                        val dy = snapDistances[1]
                        val time = calculateTimeForDeceleration(abs(dx).coerceAtLeast(abs(dy))).coerceIn(80, 230)
                        action.update(dx, dy, time, mDecelerateInterpolator)
                    }

                    override fun calculateSpeedPerPixel(displayMetrics: DisplayMetrics): Float {
                        return 65f / displayMetrics.densityDpi
                    }
                }
            }
        }
        snappyHelper.attachToRecyclerView(rvFilmstrip)

        rvFilmstrip.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrolled(recyclerView: RecyclerView, dx: Int, dy: Int) {
                updateStripVisualEmphasis()
                if (suppressCenterDetect) return

                val fastInertialMotion = isProgrammaticFastJump ||
                    (recyclerView.scrollState == RecyclerView.SCROLL_STATE_SETTLING && abs(dx) > dpToPx(8f))

                val p = findCenterPosition()
                if (p >= 0 && p != currentIndex) {
                    finishPendingSlideImmediately()
                    showPhotoAt(
                        position = p,
                        loadFullRes = !fastInertialMotion,
                        preloadNeighbors = !fastInertialMotion
                    )
                }

                if (!isProgrammaticFastJump && recyclerView.scrollState == RecyclerView.SCROLL_STATE_SETTLING) {
                    if (abs(dx) <= 1) {
                        slowTailFrames++
                        if (slowTailFrames >= 4) {
                            slowTailFrames = 0
                            recyclerView.stopScroll()
                            snapToCenterFast()
                        }
                    } else {
                        slowTailFrames = 0
                    }
                }
            }

            override fun onScrollStateChanged(recyclerView: RecyclerView, newState: Int) {
                if (newState != RecyclerView.SCROLL_STATE_SETTLING) {
                    slowTailFrames = 0
                }
                if (newState == RecyclerView.SCROLL_STATE_IDLE) {
                    val wasJump = isProgrammaticFastJump
                    isProgrammaticFastJump = false
                    if (!suppressCenterDetect) {
                        val p = findCenterPosition()
                        if (p >= 0) {
                            showPhotoAt(
                                position = p,
                                loadFullRes = true,
                                preloadNeighbors = true
                            )
                        }
                        if (!wasJump) {
                            snapToCenterFast()
                        }
                    }
                }
            }
        })

        ivMain.doOnLayout {
            resetThreePanesPositions()
        }

        loadAlbumPhotos(initialMediaId)
    }

    override fun onDestroy() {
        super.onDestroy()
        workersAlive.set(false)
        preloadQueue.clear()
        for (t in workerThreads) {
            t.interrupt()
        }
        mainHandler.removeCallbacksAndMessages(null)
        bgExecutor.shutdownNow()
        stripThumbExecutor.shutdownNow()
        windowBitmaps.clear()
    }

    private fun startPreloadWorkers() {
        val appCtx = applicationContext
        val maxScreenDim = max(
            resources.displayMetrics.widthPixels,
            resources.displayMetrics.heightPixels
        ).coerceIn(1600, 2048)

        repeat(3) { idx ->
            val thread = Thread({
                while (workersAlive.get()) {
                    val job = try {
                        preloadQueue.take()
                    } catch (_: InterruptedException) {
                        break
                    }
                    try {
                        val anchor = preloadAnchorIndex
                        if (anchor >= 0 && abs(job.targetIndex - anchor) > PRELOAD_RADIUS) {
                            continue
                        }
                        val existing = windowBitmaps[job.mediaId]
                        if (existing != null && !existing.isRecycled) {
                            continue
                        }
                        val bmp = ImageUtils.loadFullScreenBitmap(appCtx, job.mediaId, maxDim = maxScreenDim)
                        if (bmp != null && workersAlive.get()) {
                            val anchorAfter = preloadAnchorIndex
                            if (anchorAfter >= 0 && abs(job.targetIndex - anchorAfter) > PRELOAD_RADIUS + 1) {
                                // Quedó fuera de la ventana de ±10 mientras decodificaba -> liberar memoria
                                bmp.recycle()
                            } else {
                                windowBitmaps[job.mediaId] = bmp
                                mainHandler.post {
                                    if (!isFinishing && !isDestroyed) {
                                        applyDecodedBitmapIfMatching(job.mediaId, bmp)
                                    }
                                }
                            }
                        }
                    } finally {
                        inFlightFullLoads.remove(job.mediaId)
                    }
                }
            }, "ViewerPreload-$idx").apply {
                isDaemon = true
                priority = Thread.NORM_PRIORITY - 1
                start()
            }
            workerThreads.add(thread)
        }
    }

    private fun handleBackNavigation() {
        if (openedFromWidget) {
            moveTaskToBack(true)
            finish()
        } else {
            finish()
        }
    }

    private fun pageSpanPx(): Float {
        return (ivMain.width.coerceAtLeast(resources.displayMetrics.widthPixels) + dpToPx(14f)).toFloat()
    }

    private fun positionThreePanes(offsetX: Float) {
        val span = pageSpanPx()
        ivMain.translationX = offsetX
        if (currentIndex > 0) {
            if (ivPrev.visibility != View.VISIBLE) ivPrev.visibility = View.VISIBLE
            ivPrev.translationX = -span + offsetX
        } else {
            ivPrev.visibility = View.INVISIBLE
        }

        if (currentIndex in 0 until photoIds.lastIndex) {
            if (ivNext.visibility != View.VISIBLE) ivNext.visibility = View.VISIBLE
            ivNext.translationX = span + offsetX
        } else {
            ivNext.visibility = View.INVISIBLE
        }
    }

    private fun resetThreePanesPositions() {
        mainSwipeOffsetX = 0f
        ivMain.animate().cancel()
        ivPrev.animate().cancel()
        ivNext.animate().cancel()
        positionThreePanes(0f)
    }

    private fun finishPendingSlideImmediately() {
        val pending = pendingSlideTargetIndex
        if (pending != -1) {
            pendingSlideTargetIndex = -1
            ivMain.animate().cancel()
            ivPrev.animate().cancel()
            ivNext.animate().cancel()
            mainSwipeOffsetX = 0f
            if (pending in photoIds.indices) {
                showPhotoAt(pending, loadFullRes = true, preloadNeighbors = true)
            } else {
                resetThreePanesPositions()
            }
        }
    }

    private fun animateCommitToNeighbor(targetIndex: Int, toNext: Boolean) {
        if (targetIndex !in photoIds.indices) {
            animateCancelSwipeBack()
            return
        }
        val span = pageSpanPx()
        val endMainX = if (toNext) -span else span
        val remainingRatio = (abs(endMainX - mainSwipeOffsetX) / span).coerceIn(0.20f, 1f)
        val dur = (155f * remainingRatio).toLong().coerceAtLeast(65L)

        pendingSlideTargetIndex = targetIndex
        // Empezamos ya mismo a preparar la foto nueva del borde +10 / -10 mientras corre el deslizamiento
        updateSlidingWindowPreload(targetIndex)
        scrollToCenterOn(targetIndex, smooth = true)

        ivMain.animate().cancel()
        ivPrev.animate().cancel()
        ivNext.animate().cancel()

        ivMain.animate()
            .translationX(endMainX)
            .setDuration(dur)
            .setInterpolator(slideInterpolator)
            .start()

        val incomingView = if (toNext) ivNext else ivPrev
        incomingView.visibility = View.VISIBLE
        incomingView.animate()
            .translationX(0f)
            .setDuration(dur)
            .setInterpolator(slideInterpolator)
            .withEndAction {
                if (pendingSlideTargetIndex == targetIndex) {
                    pendingSlideTargetIndex = -1
                    showPhotoAt(targetIndex, loadFullRes = true, preloadNeighbors = true)
                }
            }
            .start()
    }

    private fun animateCancelSwipeBack() {
        val span = pageSpanPx()
        mainSwipeOffsetX = 0f
        ivMain.animate().translationX(0f).setDuration(130).setInterpolator(slideInterpolator).start()
        if (currentIndex > 0) {
            ivPrev.animate().translationX(-span).setDuration(130).setInterpolator(slideInterpolator).start()
        }
        if (currentIndex in 0 until photoIds.lastIndex) {
            ivNext.animate().translationX(span).setDuration(130).setInterpolator(slideInterpolator).start()
        }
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
            val excludedSet = HashSet<Long>()
            var widgetCurrentId = -1L

            if (hasWidget) {
                val cfg = WidgetPrefs.getConfig(appCtx, appWidgetId)
                albumLabel = cfg.albumSummary
                widgetCurrentId = cfg.currentMediaId
                val excluded = cfg.excludedMediaIds
                val raw = AlbumRepository.getPhotoIdsForSelection(appCtx, cfg.allPhotos, cfg.bucketIds)
                list = raw.filter { it !in excluded || it == focusMediaId }.toMutableList()
                if (focusMediaId in excluded) {
                    excludedSet.add(focusMediaId)
                }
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
                    handleBackNavigation()
                    return@post
                }
                suppressCenterDetect = true
                appliedWidgetMediaId = widgetCurrentId
                excludedInSession.clear()
                excludedInSession.addAll(excludedSet)
                photoIds.clear()
                photoIds.addAll(list)
                currentIndex = -1
                filmstripAdapter.notifyDataSetChanged()

                rvFilmstrip.doOnLayout {
                    applyStripPadding()
                    stripLayoutManager.scrollToPositionWithOffset(startIdx, 0)
                    rvFilmstrip.post {
                        updateStripVisualEmphasis()
                        showPhotoAt(startIdx, loadFullRes = true, preloadNeighbors = true)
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

    private fun snapToCenterFast() {
        val p = findCenterPosition()
        if (p < 0) return
        val child = stripLayoutManager.findViewByPosition(p) ?: return
        val dx = ((child.left + child.right) / 2f - rvFilmstrip.width / 2f).roundToInt()
        if (abs(dx) > 1) rvFilmstrip.smoothScrollBy(dx, 0)
    }

    private fun scrollToCenterOn(position: Int, smooth: Boolean = true) {
        suppressCenterDetect = true
        val child = stripLayoutManager.findViewByPosition(position)
        if (child != null) {
            val dx = ((child.left + child.right) / 2f - rvFilmstrip.width / 2f).roundToInt()
            if (smooth) rvFilmstrip.smoothScrollBy(dx, 0) else rvFilmstrip.scrollBy(dx, 0)
        } else {
            stripLayoutManager.scrollToPositionWithOffset(position, 0)
        }
        rvFilmstrip.postDelayed({ suppressCenterDetect = false }, if (smooth) 200L else 35L)
    }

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
            val pos = rvFilmstrip.getChildAdapterPosition(child)
            val isExcl = pos != RecyclerView.NO_POSITION && photoIds.getOrNull(pos) in excludedInSession
            val baseAlpha = 0.58f + 0.42f * t
            child.alpha = if (isExcl) baseAlpha * 0.42f else baseAlpha
        }
    }

    private fun showPhotoAt(
        position: Int,
        loadFullRes: Boolean = true,
        preloadNeighbors: Boolean = true
    ) {
        if (position !in photoIds.indices) return
        currentIndex = position
        val id = photoIds[position]
        updateCounterText()
        updateActionButtonsState()

        bindPhotoToView(ivMain, position, id, distancePriority = 0, requestFullIfMissing = loadFullRes)
        bindSidePanes(position, requestFullIfMissing = loadFullRes)
        resetThreePanesPositions()

        mainHandler.removeCallbacks(metaRunnable)
        if (loadFullRes) {
            mainHandler.postDelayed(metaRunnable, 80L)
        }

        if (preloadNeighbors) {
            updateSlidingWindowPreload(position)
        }
    }

    private fun bindSidePanes(centerPos: Int, requestFullIfMissing: Boolean) {
        val prevPos = centerPos - 1
        if (prevPos >= 0) {
            val prevId = photoIds[prevPos]
            bindPhotoToView(ivPrev, prevPos, prevId, distancePriority = 1, requestFullIfMissing = requestFullIfMissing)
        } else {
            ivPrev.setImageDrawable(null)
        }

        val nextPos = centerPos + 1
        if (nextPos <= photoIds.lastIndex) {
            val nextId = photoIds[nextPos]
            bindPhotoToView(ivNext, nextPos, nextId, distancePriority = 1, requestFullIfMissing = requestFullIfMissing)
        } else {
            ivNext.setImageDrawable(null)
        }
    }

    private fun bindPhotoToView(
        targetView: ImageView,
        position: Int,
        mediaId: Long,
        distancePriority: Int,
        requestFullIfMissing: Boolean
    ) {
        val full = windowBitmaps[mediaId]
        if (full != null && !full.isRecycled) {
            targetView.setImageBitmap(full)
            return
        }

        val thumb = stripThumbCache.get(mediaId)
        if (thumb != null && !thumb.isRecycled) {
            targetView.setImageBitmap(thumb)
        } else {
            targetView.setImageDrawable(null)
            if (!stripThumbExecutor.isShutdown) {
                val appCtx = applicationContext
                stripThumbExecutor.execute {
                    val bmp = ImageUtils.loadThumbnail(appCtx, mediaId, 220)
                    if (bmp != null) {
                        stripThumbCache.put(mediaId, bmp)
                        mainHandler.post {
                            if (!isFinishing && !isDestroyed && windowBitmaps[mediaId] == null) {
                                applyDecodedBitmapIfMatching(mediaId, bmp)
                            }
                        }
                    }
                }
            }
        }

        if (requestFullIfMissing) {
            enqueueWindowLoad(position, mediaId, distancePriority)
        }
    }

    private fun applyDecodedBitmapIfMatching(mediaId: Long, bmp: Bitmap) {
        val curIdx = currentIndex
        if (curIdx in photoIds.indices && photoIds[curIdx] == mediaId) {
            ivMain.setImageBitmap(bmp)
        }
        val prevIdx = curIdx - 1
        if (prevIdx in photoIds.indices && photoIds[prevIdx] == mediaId) {
            ivPrev.setImageBitmap(bmp)
        }
        val nextIdx = curIdx + 1
        if (nextIdx in photoIds.indices && photoIds[nextIdx] == mediaId) {
            ivNext.setImageBitmap(bmp)
        }
    }

    /**
     * Mantiene exactamente la ventana `[centerIdx - 10 .. centerIdx + 10]` en RAM:
     * 1. Descarga de `windowBitmaps` las imágenes que quedaron a más de 10 posiciones de distancia
     *    (exceptuando las 3 en pantalla `currentIndex - 1 .. currentIndex + 1`).
     * 2. Limpia tareas viejas de la cola y encola por orden estricto de distancia (`0`, `+1`, `-1`, ..., `±10`)
     *    cualquier foto de la ventana que todavía no esté cargada.
     */
    private fun updateSlidingWindowPreload(centerIdx: Int) {
        if (!workersAlive.get() || photoIds.isEmpty() || centerIdx !in photoIds.indices) return
        preloadAnchorIndex = centerIdx

        val lo = max(0, centerIdx - PRELOAD_RADIUS)
        val hi = min(photoIds.lastIndex, centerIdx + PRELOAD_RADIUS)
        val keepIds = HashSet<Long>((hi - lo + 5).coerceAtLeast(8))
        for (i in lo..hi) {
            keepIds.add(photoIds[i])
        }
        // Nunca descargar una imagen que todavía esté visible en uno de los 3 paneles activos
        val cur = currentIndex
        for (visIdx in (cur - 1)..(cur + 1)) {
            if (visIdx in photoIds.indices) keepIds.add(photoIds[visIdx])
        }

        // iv. Descargar las fotos que ya quedaron fuera del radio de ±10
        val iter = windowBitmaps.entries.iterator()
        while (iter.hasNext()) {
            val entry = iter.next()
            if (entry.key !in keepIds) {
                iter.remove()
            }
        }

        // Reordenar la cola pendiente priorizando desde centerIdx hacia afuera
        val staleJobs = preloadQueue.filter { abs(it.targetIndex - centerIdx) > PRELOAD_RADIUS }
        for (sj in staleJobs) {
            if (preloadQueue.remove(sj)) {
                inFlightFullLoads.remove(sj.mediaId)
            }
        }

        enqueueWindowLoad(centerIdx, photoIds[centerIdx], distance = 0)
        for (offset in 1..PRELOAD_RADIUS) {
            val right = centerIdx + offset
            if (right <= hi) {
                enqueueWindowLoad(right, photoIds[right], distance = offset)
            }
            val left = centerIdx - offset
            if (left >= lo) {
                enqueueWindowLoad(left, photoIds[left], distance = offset)
            }
        }
    }

    private fun enqueueWindowLoad(targetIdx: Int, mediaId: Long, distance: Int) {
        val existing = windowBitmaps[mediaId]
        if (existing != null && !existing.isRecycled) return
        if (!workersAlive.get()) return
        if (!inFlightFullLoads.add(mediaId)) return

        preloadQueue.offer(
            PreloadJob(
                targetIndex = targetIdx,
                mediaId = mediaId,
                distanceAtEnqueue = distance,
                seq = jobSeq.incrementAndGet()
            )
        )
    }

    private fun updateActionButtonsState() {
        val id = currentMediaId()

        val alreadyApplied = (id != null && id == appliedWidgetMediaId && id !in excludedInSession)
        btnSetWidget.isEnabled = !alreadyApplied
        btnSetWidget.isClickable = !alreadyApplied
        btnSetWidget.alpha = if (alreadyApplied) 0.35f else 1.0f

        val isExcluded = (id != null && id in excludedInSession)
        if (isExcluded) {
            ivExclude.setImageResource(R.drawable.ic_include_circle)
            ivExclude.contentDescription = "Incluir"
            tvExclude.text = "Incluir"
            tvExclude.setTextColor(Color.parseColor("#4ADE80"))
        } else {
            ivExclude.setImageResource(R.drawable.ic_exclude)
            ivExclude.contentDescription = "Excluir"
            tvExclude.text = "Excluir"
            tvExclude.setTextColor(Color.parseColor("#E2E8F0"))
        }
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
        if (mediaId == appliedWidgetMediaId && mediaId !in excludedInSession) return

        if (excludedInSession.remove(mediaId)) {
            WidgetPrefs.removeExcludedPhoto(this, appWidgetId, mediaId)
            updateStripVisualEmphasis()
        }

        appliedWidgetMediaId = mediaId
        PhotoWidgetProvider.setSpecificPhotoAsync(this, appWidgetId, mediaId)
        updateActionButtonsState()
        Toast.makeText(this, "¡Foto aplicada al widget!", Toast.LENGTH_SHORT).show()
    }

    private fun pickRandomPhotoAndScrollToIt() {
        if (appWidgetId == AppWidgetManager.INVALID_APPWIDGET_ID) return
        finishPendingSlideImmediately()

        val candidates = photoIds.indices.filter { idx ->
            idx != currentIndex && photoIds[idx] !in excludedInSession
        }.ifEmpty {
            photoIds.indices.filter { photoIds[it] !in excludedInSession }
        }
        if (candidates.isEmpty()) {
            Toast.makeText(this, "No hay otra foto activa disponible", Toast.LENGTH_SHORT).show()
            return
        }

        val targetIdx = candidates.random()
        val targetMediaId = photoIds[targetIdx]

        appliedWidgetMediaId = targetMediaId
        PhotoWidgetProvider.setSpecificPhotoAsync(this, appWidgetId, targetMediaId)

        // Precargar únicamente el destino y sus ±10 vecinas mientras viaja el scroll
        isProgrammaticFastJump = true
        updateSlidingWindowPreload(targetIdx)

        animateFastFilmstripTo(targetIdx)
        Toast.makeText(this, "¡Nueva foto aplicada al widget!", Toast.LENGTH_SHORT).show()
    }

    private fun animateFastFilmstripTo(targetIdx: Int) {
        if (targetIdx !in photoIds.indices) return
        rvFilmstrip.stopScroll()
        isProgrammaticFastJump = true

        val dist = targetIdx - currentIndex
        val maxSpan = 26
        if (abs(dist) > maxSpan) {
            val launchFrom = (targetIdx - if (dist > 0) 24 else -24).coerceIn(0, photoIds.lastIndex)
            suppressCenterDetect = true
            stripLayoutManager.scrollToPositionWithOffset(launchFrom, 0)
            rvFilmstrip.post {
                suppressCenterDetect = false
                startCenteredFastScroller(targetIdx)
            }
        } else {
            startCenteredFastScroller(targetIdx)
        }
    }

    private fun startCenteredFastScroller(targetIdx: Int) {
        val scroller = object : LinearSmoothScroller(this) {
            override fun calculateDtToFit(
                viewStart: Int,
                viewEnd: Int,
                boxStart: Int,
                boxEnd: Int,
                snapPreference: Int
            ): Int {
                return (boxStart + (boxEnd - boxStart) / 2) - (viewStart + (viewEnd - viewStart) / 2)
            }

            override fun calculateSpeedPerPixel(displayMetrics: DisplayMetrics): Float {
                return 34f / displayMetrics.densityDpi
            }
        }
        scroller.targetPosition = targetIdx
        stripLayoutManager.startSmoothScroll(scroller)
    }

    private fun toggleExcludeCurrentPhoto() {
        val mediaId = currentMediaId() ?: return
        if (appWidgetId == AppWidgetManager.INVALID_APPWIDGET_ID) return

        if (mediaId in excludedInSession) {
            excludedInSession.remove(mediaId)
            WidgetPrefs.removeExcludedPhoto(this, appWidgetId, mediaId)
            updateActionButtonsState()
            updateStripVisualEmphasis()
            Toast.makeText(this, "Foto incluida nuevamente", Toast.LENGTH_SHORT).show()
        } else {
            val remainingActive = photoIds.count { it !in excludedInSession }
            if (remainingActive <= 1) {
                Toast.makeText(this, "No podés excluir la única foto activa del widget", Toast.LENGTH_LONG).show()
                return
            }

            excludedInSession.add(mediaId)
            WidgetPrefs.addExcludedPhoto(this, appWidgetId, mediaId)
            if (mediaId == appliedWidgetMediaId) {
                appliedWidgetMediaId = -1L
                PhotoWidgetProvider.triggerUpdateAsync(this, appWidgetId, pickNewPhoto = true)
            }
            updateActionButtonsState()
            updateStripVisualEmphasis()
            Toast.makeText(this, "Foto excluida (tocá Incluir para deshacer)", Toast.LENGTH_SHORT).show()
        }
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
                                    if (windowBitmaps[mediaId] == null) {
                                        applyDecodedBitmapIfMatching(mediaId, bmp)
                                    }
                                }
                            }
                        }
                    }
                }

                card.setOnClickListener {
                    val pos = bindingAdapterPosition
                    if (pos != RecyclerView.NO_POSITION) {
                        finishPendingSlideImmediately()
                        showPhotoAt(pos, loadFullRes = true, preloadNeighbors = true)
                        scrollToCenterOn(pos, smooth = true)
                    }
                }
            }
        }
    }

    companion object {
        const val EXTRA_WIDGET_ID = "extra_widget_id"
        const val EXTRA_INITIAL_MEDIA_ID = "extra_initial_media_id"
        const val EXTRA_FROM_WIDGET = "extra_from_widget"
        private const val PRELOAD_RADIUS = 10
    }
}
