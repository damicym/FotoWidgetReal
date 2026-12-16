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
import android.view.MotionEvent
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
import androidx.recyclerview.widget.LinearSmoothScroller
import androidx.recyclerview.widget.LinearSnapHelper
import androidx.recyclerview.widget.RecyclerView
import androidx.viewpager2.widget.ViewPager2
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
 * Visor propio integrado con `ViewPager2` nativo (1:1, sin margen negro entre fotos, sin pantallas
 * negras por rápido que se deslice) sincronizado con la tira inferior rápida y la ventana deslizante
 * exacta de ±10 fotos en alta definición.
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

    private lateinit var vpPhotos: ViewPager2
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

    private lateinit var pagerAdapter: PhotoPagerAdapter
    private lateinit var filmstripAdapter: FilmstripAdapter
    private val activePageHolders = HashSet<PhotoPagerAdapter.PageHolder>()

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

    private var suppressFilmstripDetect = true
    private var suppressPagerCallback = false
    private var isUserTouchingFilmstrip = false
    private var isProgrammaticFastJump = false
    private var isFastFilmstripMotion = false
    private var slowTailFrames = 0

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

        vpPhotos = findViewById(R.id.vp_photos)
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

        // Configurar ViewPager2 nativo 1:1 (0 margen entre fotos, respuesta sensible y ±2 páginas montadas en GPU)
        pagerAdapter = PhotoPagerAdapter()
        vpPhotos.adapter = pagerAdapter
        vpPhotos.offscreenPageLimit = 2
        (vpPhotos.getChildAt(0) as? RecyclerView)?.apply {
            overScrollMode = View.OVER_SCROLL_NEVER
            itemAnimator = null
            // Sensibilidad táctil directa (mitad del umbral pesado por defecto de ViewPager2)
            setScrollingTouchSlop(RecyclerView.TOUCH_SLOP_DEFAULT)
        }

        vpPhotos.registerOnPageChangeCallback(object : ViewPager2.OnPageChangeCallback() {
            override fun onPageScrollStateChanged(state: Int) {
                if (state == ViewPager2.SCROLL_STATE_DRAGGING) {
                    // El usuario tomó el control desde la foto principal -> frenar cualquier inercia de la tira
                    isUserTouchingFilmstrip = false
                    isProgrammaticFastJump = false
                    isFastFilmstripMotion = false
                    rvFilmstrip.stopScroll()
                }
            }

            override fun onPageSelected(position: Int) {
                if (position !in photoIds.indices) return
                // Resetear zoom en páginas que dejaron de ser la actual
                for (holder in activePageHolders) {
                    if (holder.bindingAdapterPosition != position) {
                        holder.imageView.resetZoom()
                    }
                }
                if (suppressPagerCallback) return

                currentIndex = position
                updateCounterText()
                updateActionButtonsState()
                scheduleMetaRefresh()
                updateSlidingWindowPreload(position)
                scrollFilmstripToCenter(position, smooth = true)
            }
        })

        // Configurar tira inferior rápida con inercia calibrada
        stripLayoutManager = LinearLayoutManager(this, LinearLayoutManager.HORIZONTAL, false)
        filmstripAdapter = FilmstripAdapter()
        rvFilmstrip.layoutManager = stripLayoutManager
        rvFilmstrip.itemAnimator = null
        rvFilmstrip.setHasFixedSize(true)
        rvFilmstrip.adapter = filmstripAdapter

        rvFilmstrip.addOnItemTouchListener(object : RecyclerView.SimpleOnItemTouchListener() {
            override fun onInterceptTouchEvent(rv: RecyclerView, e: MotionEvent): Boolean {
                if (e.actionMasked == MotionEvent.ACTION_DOWN) {
                    isUserTouchingFilmstrip = true
                    isProgrammaticFastJump = false
                }
                return false
            }
        })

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
                if (suppressFilmstripDetect) return
                if (!isUserTouchingFilmstrip && !isProgrammaticFastJump) return

                isFastFilmstripMotion = isProgrammaticFastJump ||
                    (recyclerView.scrollState == RecyclerView.SCROLL_STATE_SETTLING && abs(dx) > dpToPx(8f))

                val p = findCenterPosition()
                if (p >= 0 && p != currentIndex) {
                    syncMainPagerFromFilmstrip(p, loadFullNow = !isFastFilmstripMotion)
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
                    val wasFilmstripDriven = isUserTouchingFilmstrip || isProgrammaticFastJump
                    val wasJump = isProgrammaticFastJump
                    isUserTouchingFilmstrip = false
                    isProgrammaticFastJump = false
                    isFastFilmstripMotion = false

                    if (wasFilmstripDriven && !suppressFilmstripDetect) {
                        val p = findCenterPosition()
                        if (p >= 0) {
                            syncMainPagerFromFilmstrip(p, loadFullNow = true)
                            refreshBoundPagesWithFullRes()
                        }
                        if (!wasJump) {
                            snapToCenterFast()
                        }
                    }
                }
            }
        })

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
        activePageHolders.clear()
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
                                bmp.recycle()
                            } else {
                                windowBitmaps[job.mediaId] = bmp
                                mainHandler.post {
                                    if (!isFinishing && !isDestroyed) {
                                        deliverBitmapToActivePages(job.mediaId, bmp)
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

    private fun syncMainPagerFromFilmstrip(targetPos: Int, loadFullNow: Boolean) {
        if (targetPos !in photoIds.indices) return
        currentIndex = targetPos
        updateCounterText()
        updateActionButtonsState()

        suppressPagerCallback = true
        vpPhotos.setCurrentItem(targetPos, false)
        suppressPagerCallback = false

        if (loadFullNow) {
            scheduleMetaRefresh()
            updateSlidingWindowPreload(targetPos)
        }
    }

    private fun refreshBoundPagesWithFullRes() {
        for (holder in activePageHolders) {
            val pos = holder.bindingAdapterPosition
            if (pos in photoIds.indices) {
                val id = photoIds[pos]
                val full = windowBitmaps[id]
                if (full != null && !full.isRecycled) {
                    holder.imageView.setImageBitmap(full)
                } else {
                    enqueueWindowLoad(pos, id, abs(pos - currentIndex))
                }
            }
        }
    }

    private fun deliverBitmapToActivePages(mediaId: Long, bmp: Bitmap) {
        for (holder in activePageHolders) {
            if (holder.boundMediaId == mediaId) {
                holder.imageView.setImageBitmap(bmp)
            }
        }
    }

    private fun scheduleMetaRefresh() {
        mainHandler.removeCallbacks(metaRunnable)
        mainHandler.postDelayed(metaRunnable, 80L)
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
                suppressFilmstripDetect = true
                suppressPagerCallback = true

                appliedWidgetMediaId = widgetCurrentId
                excludedInSession.clear()
                excludedInSession.addAll(excludedSet)
                photoIds.clear()
                photoIds.addAll(list)
                currentIndex = startIdx

                // Arrancar precarga inmediata de la foto actual y ±10 vecinas antes del primer swipe
                updateSlidingWindowPreload(startIdx)

                pagerAdapter.notifyDataSetChanged()
                filmstripAdapter.notifyDataSetChanged()
                vpPhotos.setCurrentItem(startIdx, false)

                updateCounterText()
                updateActionButtonsState()
                scheduleMetaRefresh()

                rvFilmstrip.doOnLayout {
                    applyStripPadding()
                    stripLayoutManager.scrollToPositionWithOffset(startIdx, 0)
                    rvFilmstrip.post {
                        updateStripVisualEmphasis()
                        suppressPagerCallback = false
                        suppressFilmstripDetect = false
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

    private fun scrollFilmstripToCenter(position: Int, smooth: Boolean = true) {
        suppressFilmstripDetect = true
        val child = stripLayoutManager.findViewByPosition(position)
        if (child != null) {
            val dx = ((child.left + child.right) / 2f - rvFilmstrip.width / 2f).roundToInt()
            if (smooth) rvFilmstrip.smoothScrollBy(dx, 0) else rvFilmstrip.scrollBy(dx, 0)
        } else {
            stripLayoutManager.scrollToPositionWithOffset(position, 0)
        }
        rvFilmstrip.postDelayed({ suppressFilmstripDetect = false }, if (smooth) 200L else 35L)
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

    private fun updateSlidingWindowPreload(centerIdx: Int) {
        if (!workersAlive.get() || photoIds.isEmpty() || centerIdx !in photoIds.indices) return
        preloadAnchorIndex = centerIdx

        val lo = max(0, centerIdx - PRELOAD_RADIUS)
        val hi = min(photoIds.lastIndex, centerIdx + PRELOAD_RADIUS)
        val keepIds = HashSet<Long>((hi - lo + 6).coerceAtLeast(8))
        for (i in lo..hi) {
            keepIds.add(photoIds[i])
        }
        // Proteger las páginas actualmente montadas en ViewPager2
        for (holder in activePageHolders) {
            if (holder.boundMediaId > 0L) keepIds.add(holder.boundMediaId)
        }

        val iter = windowBitmaps.entries.iterator()
        while (iter.hasNext()) {
            val entry = iter.next()
            if (entry.key !in keepIds) {
                iter.remove()
            }
        }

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

        // Precargar únicamente el destino y sus ±10 vecinas mientras viaja el scroll de la tira
        isProgrammaticFastJump = true
        isFastFilmstripMotion = true
        updateSlidingWindowPreload(targetIdx)

        animateFastFilmstripTo(targetIdx)
        Toast.makeText(this, "¡Nueva foto aplicada al widget!", Toast.LENGTH_SHORT).show()
    }

    private fun animateFastFilmstripTo(targetIdx: Int) {
        if (targetIdx !in photoIds.indices) return
        rvFilmstrip.stopScroll()
        isProgrammaticFastJump = true
        isFastFilmstripMotion = true

        val dist = targetIdx - currentIndex
        val maxSpan = 26
        if (abs(dist) > maxSpan) {
            val launchFrom = (targetIdx - if (dist > 0) 24 else -24).coerceIn(0, photoIds.lastIndex)
            suppressFilmstripDetect = true
            stripLayoutManager.scrollToPositionWithOffset(launchFrom, 0)
            rvFilmstrip.post {
                suppressFilmstripDetect = false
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

    // =========================================================================
    // PAGINADOR NATIVO 1:1 (ViewPager2)
    // =========================================================================
    private inner class PhotoPagerAdapter :
        RecyclerView.Adapter<PhotoPagerAdapter.PageHolder>() {

        init {
            setHasStableIds(true)
        }

        override fun getItemId(position: Int): Long = photoIds[position]

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): PageHolder {
            val view = LayoutInflater.from(parent.context)
                .inflate(R.layout.item_viewer_page, parent, false)
            return PageHolder(view)
        }

        override fun onBindViewHolder(holder: PageHolder, position: Int) {
            activePageHolders.add(holder)
            holder.bind(position, photoIds[position])
        }

        override fun onViewAttachedToWindow(holder: PageHolder) {
            super.onViewAttachedToWindow(holder)
            activePageHolders.add(holder)
            val id = holder.boundMediaId
            if (id > 0L) {
                val full = windowBitmaps[id]
                if (full != null && !full.isRecycled) {
                    holder.imageView.setImageBitmap(full)
                }
            }
        }

        override fun onViewRecycled(holder: PageHolder) {
            super.onViewRecycled(holder)
            activePageHolders.remove(holder)
            holder.boundMediaId = -1L
            holder.imageView.setImageDrawable(null)
        }

        override fun getItemCount(): Int = photoIds.size

        inner class PageHolder(itemView: View) : RecyclerView.ViewHolder(itemView) {
            val imageView: ZoomableImageView = itemView.findViewById(R.id.iv_page_photo)
            var boundMediaId: Long = -1L

            init {
                imageView.onSingleTap = { toggleBarsVisibility() }
            }

            fun bind(position: Int, mediaId: Long) {
                boundMediaId = mediaId
                imageView.resetZoom()

                val full = windowBitmaps[mediaId]
                if (full != null && !full.isRecycled) {
                    imageView.setImageBitmap(full)
                    return
                }

                val thumb = stripThumbCache.get(mediaId)
                if (thumb != null && !thumb.isRecycled) {
                    imageView.setImageBitmap(thumb)
                } else {
                    imageView.setImageDrawable(null)
                    if (!stripThumbExecutor.isShutdown) {
                        val appCtx = itemView.context.applicationContext
                        stripThumbExecutor.execute {
                            val bmp = ImageUtils.loadThumbnail(appCtx, mediaId, 220)
                            if (bmp != null) {
                                stripThumbCache.put(mediaId, bmp)
                                mainHandler.post {
                                    if (!isFinishing && !isDestroyed && boundMediaId == mediaId && windowBitmaps[mediaId] == null) {
                                        imageView.setImageBitmap(bmp)
                                    }
                                }
                            }
                        }
                    }
                }

                if (!isFastFilmstripMotion) {
                    enqueueWindowLoad(position, mediaId, abs(position - currentIndex))
                }
            }
        }
    }

    // =========================================================================
    // TIRA INFERIOR DE MINIATURAS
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
                                    if (windowBitmaps[mediaId] == null) {
                                        deliverBitmapToActivePages(mediaId, bmp)
                                    }
                                }
                            }
                        }
                    }
                }

                card.setOnClickListener {
                    val pos = bindingAdapterPosition
                    if (pos != RecyclerView.NO_POSITION) {
                        vpPhotos.setCurrentItem(pos, true)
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
