package com.damian.fotowidget

import android.appwidget.AppWidgetManager
import android.content.Intent
import android.graphics.Bitmap
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.TypedValue
import android.view.LayoutInflater
import android.view.View
import android.widget.ImageView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.widget.doAfterTextChanged
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.appbar.MaterialToolbar
import com.google.android.material.button.MaterialButton
import com.google.android.material.card.MaterialCardView
import com.google.android.material.chip.Chip
import com.google.android.material.chip.ChipGroup
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.materialswitch.MaterialSwitch
import com.google.android.material.textfield.TextInputEditText
import com.google.android.material.textfield.TextInputLayout
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.roundToInt

class WidgetConfigActivity : AppCompatActivity() {

    private var appWidgetId = AppWidgetManager.INVALID_APPWIDGET_ID
    private lateinit var albumAdapter: AlbumAdapter

    private var selectedAllPhotos: Boolean = true
    private val selectedBucketIds = LinkedHashSet<String>()
    private val excludedManual = LinkedHashSet<Long>()
    private val excludedSimilar = LinkedHashSet<Long>()
    private var selectedGalleryPackage: String = GalleryHelper.IN_APP_VIEWER

    private var isRestoringUi: Boolean = false
    private var isGalleryExpanded: Boolean = false
    private var albumsLoadedOnce: Boolean = false
    private var isEditingExistingWidget: Boolean = false

    private lateinit var cardPermission: MaterialCardView
    private lateinit var tvSelectedAlbum: TextView
    private lateinit var rvAlbums: RecyclerView
    private lateinit var tvExcludedSummary: TextView
    private lateinit var btnExcludePhotos: MaterialButton
    private lateinit var btnExcludeSimilar: MaterialButton
    private lateinit var tvConfigHistorySummary: TextView
    private lateinit var btnConfigHistory: MaterialButton
    private lateinit var chipGroupInterval: ChipGroup
    private lateinit var tilCustomMinutes: TextInputLayout
    private lateinit var etCustomMinutes: TextInputEditText
    private lateinit var cardAlignClock: MaterialCardView
    private lateinit var switchAlignClock: MaterialSwitch
    private lateinit var chipGroupGallery: ChipGroup
    private lateinit var chipGroupFilter: ChipGroup
    private lateinit var chipGroupRadius: ChipGroup
    private lateinit var chipGroupScale: ChipGroup
    private lateinit var chipGroupAspect: ChipGroup
    private lateinit var btnPreview: MaterialButton
    private lateinit var btnDone: MaterialButton

    private val galleryOptions = ArrayList<GalleryOption>()
    private val bgExecutor = Executors.newSingleThreadExecutor()
    private val mainHandler = Handler(Looper.getMainLooper())

    private val requestPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            cardPermission.visibility = View.GONE
            loadAlbums()
        } else {
            cardPermission.visibility = View.VISIBLE
            Toast.makeText(this, "Sin permiso de fotos no se pueden leer los álbumes", Toast.LENGTH_LONG).show()
        }
    }

    private val excludePhotosLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == RESULT_OK || result.data != null) {
            val data = result.data
            if (data != null) {
                val manual = data.getLongArrayExtra(PhotoExcludeActivity.EXTRA_MANUAL_IDS) ?: LongArray(0)
                val similar = data.getLongArrayExtra(PhotoExcludeActivity.EXTRA_SIMILAR_IDS) ?: LongArray(0)
                excludedManual.clear()
                manual.forEach { excludedManual.add(it) }
                excludedSimilar.clear()
                similar.forEach { excludedSimilar.add(it) }
            } else if (WidgetPrefs.isConfigured(this, appWidgetId)) {
                val fresh = WidgetPrefs.getConfig(this, appWidgetId)
                excludedManual.clear()
                excludedManual.addAll(fresh.excludedManualIds)
                excludedSimilar.clear()
                excludedSimilar.addAll(fresh.excludedSimilarIds)
            }
            updateExcludedSummaryLabel()
            autoSaveConfig(reason = SaveReason.SELECTION_OR_EXCLUSION)
        }
    }

    private enum class SaveReason {
        INITIAL_DEFAULT,
        SELECTION_OR_EXCLUSION,
        TIMING,
        STYLE_OR_GALLERY
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        appWidgetId = intent?.extras?.getInt(
            AppWidgetManager.EXTRA_APPWIDGET_ID,
            AppWidgetManager.INVALID_APPWIDGET_ID
        ) ?: AppWidgetManager.INVALID_APPWIDGET_ID

        if (appWidgetId == AppWidgetManager.INVALID_APPWIDGET_ID) {
            setResult(RESULT_CANCELED)
            finish()
            return
        }

        isEditingExistingWidget = WidgetPrefs.isConfigured(this, appWidgetId)
        if (isEditingExistingWidget) {
            setResult(RESULT_OK, Intent().putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, appWidgetId))
        } else {
            // Si es un widget nuevo, recién se confirma al tocar "Listo" para no dejar IDs fantasma si cancela
            setResult(RESULT_CANCELED)
        }

        setContentView(R.layout.activity_widget_config)

        val toolbar = findViewById<MaterialToolbar>(R.id.toolbar)
        toolbar.setNavigationOnClickListener {
            if (isEditingExistingWidget) {
                autoSaveConfig(reason = SaveReason.STYLE_OR_GALLERY)
            }
            finish()
        }

        cardPermission = findViewById(R.id.card_permission)
        tvSelectedAlbum = findViewById(R.id.tv_selected_album)
        rvAlbums = findViewById(R.id.rv_albums)
        tvExcludedSummary = findViewById(R.id.tv_excluded_summary)
        btnExcludePhotos = findViewById(R.id.btn_exclude_photos)
        btnExcludeSimilar = findViewById(R.id.btn_exclude_similar)
        tvConfigHistorySummary = findViewById(R.id.tv_config_history_summary)
        btnConfigHistory = findViewById(R.id.btn_config_history)
        chipGroupInterval = findViewById(R.id.chip_group_interval)
        tilCustomMinutes = findViewById(R.id.til_custom_minutes)
        etCustomMinutes = findViewById(R.id.et_custom_minutes)
        cardAlignClock = findViewById(R.id.card_align_clock)
        switchAlignClock = findViewById(R.id.switch_align_clock)
        chipGroupGallery = findViewById(R.id.chip_group_gallery)
        chipGroupFilter = findViewById(R.id.chip_group_filter)
        chipGroupRadius = findViewById(R.id.chip_group_radius)
        chipGroupScale = findViewById(R.id.chip_group_scale)
        chipGroupAspect = findViewById(R.id.chip_group_aspect)
        btnPreview = findViewById(R.id.btn_preview_widget)
        btnDone = findViewById(R.id.btn_done_widget)

        selectedGalleryPackage = WidgetPrefs.getLastGalleryPackage(this)

        albumAdapter = AlbumAdapter { allPhotos, bucketIds, _ ->
            selectedAllPhotos = allPhotos
            selectedBucketIds.clear()
            selectedBucketIds.addAll(bucketIds)
            val summary = albumAdapter.buildSelectionSummary()
            val count = albumAdapter.getSelectedPhotoCount()
            tvSelectedAlbum.text = "Seleccionado: $summary ($count fotos)"
            updateExcludedSummaryLabel()
            if (!isRestoringUi) {
                autoSaveConfig(reason = SaveReason.SELECTION_OR_EXCLUSION)
            }
        }
        rvAlbums.layoutManager = LinearLayoutManager(this)
        rvAlbums.adapter = albumAdapter

        findViewById<MaterialButton>(R.id.btn_grant_permission).setOnClickListener {
            requestPermissionLauncher.launch(AlbumRepository.requiredPhotoPermission())
        }

        btnExcludePhotos.setOnClickListener {
            if (!AlbumRepository.hasPhotoPermission(this)) {
                requestPermissionLauncher.launch(AlbumRepository.requiredPhotoPermission())
                return@setOnClickListener
            }
            val intent = Intent(this, PhotoExcludeActivity::class.java).apply {
                putExtra(PhotoExcludeActivity.EXTRA_WIDGET_ID, appWidgetId)
                putExtra(PhotoExcludeActivity.EXTRA_ALL_PHOTOS, selectedAllPhotos)
                putStringArrayListExtra(PhotoExcludeActivity.EXTRA_BUCKET_IDS, ArrayList(selectedBucketIds))
                putExtra(PhotoExcludeActivity.EXTRA_MANUAL_IDS, excludedManual.toLongArray())
                putExtra(PhotoExcludeActivity.EXTRA_SIMILAR_IDS, excludedSimilar.toLongArray())
            }
            excludePhotosLauncher.launch(intent)
        }

        btnExcludeSimilar.setOnClickListener { runSimilarDetection() }

        btnConfigHistory.setOnClickListener {
            val historyIntent = Intent(this, WidgetHistoryActivity::class.java).apply {
                putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, appWidgetId)
            }
            startActivity(historyIntent)
        }
        findViewById<MaterialCardView>(R.id.card_widget_history).setOnClickListener {
            btnConfigHistory.performClick()
        }

        isRestoringUi = true
        if (WidgetPrefs.isConfigured(this, appWidgetId)) {
            restoreExistingConfig(WidgetPrefs.getConfig(this, appWidgetId))
        }
        galleryOptions.clear()
        galleryOptions.addAll(GalleryHelper.getAvailableGalleries(this))
        if (galleryOptions.none { it.packageName == selectedGalleryPackage }) {
            selectedGalleryPackage = GalleryHelper.IN_APP_VIEWER
        }
        renderGalleryChips()
        updateExcludedSummaryLabel()
        updateHistorySummaryLabel()
        isRestoringUi = false

        // Listeners de autoguardado instantáneo en todos los controles
        chipGroupInterval.setOnCheckedStateChangeListener { _, checkedIds ->
            val checked = checkedIds.firstOrNull()
            tilCustomMinutes.visibility = if (checked == R.id.chip_custom) View.VISIBLE else View.GONE
            cardAlignClock.visibility = if (checked == R.id.chip_manual) View.GONE else View.VISIBLE
            if (!isRestoringUi) {
                autoSaveConfig(reason = SaveReason.TIMING)
            }
        }

        etCustomMinutes.doAfterTextChanged {
            if (!isRestoringUi && chipGroupInterval.checkedChipId == R.id.chip_custom) {
                val parsed = it?.toString()?.trim()?.toIntOrNull()
                if (parsed != null && parsed >= 1) {
                    tilCustomMinutes.error = null
                    autoSaveConfig(reason = SaveReason.TIMING)
                }
            }
        }

        cardAlignClock.setOnClickListener {
            switchAlignClock.isChecked = !switchAlignClock.isChecked
        }
        switchAlignClock.setOnCheckedChangeListener { _, _ ->
            if (!isRestoringUi) {
                autoSaveConfig(reason = SaveReason.TIMING)
            }
        }

        val styleChangeListener = ChipGroup.OnCheckedStateChangeListener { _, _ ->
            if (!isRestoringUi) {
                autoSaveConfig(reason = SaveReason.STYLE_OR_GALLERY)
            }
        }
        chipGroupFilter.setOnCheckedStateChangeListener(styleChangeListener)
        chipGroupRadius.setOnCheckedStateChangeListener(styleChangeListener)
        chipGroupScale.setOnCheckedStateChangeListener(styleChangeListener)
        chipGroupAspect.setOnCheckedStateChangeListener(styleChangeListener)

        btnPreview.setOnClickListener { showWidgetPreviewDialog() }
        btnDone.setOnClickListener {
            if (!AlbumRepository.hasPhotoPermission(this)) {
                Toast.makeText(this, "Primero concedé el permiso de fotos", Toast.LENGTH_SHORT).show()
                requestPermissionLauncher.launch(AlbumRepository.requiredPhotoPermission())
                return@setOnClickListener
            }
            if (chipGroupInterval.checkedChipId == R.id.chip_custom && resolveIntervalMinutes(showError = true) == null) {
                return@setOnClickListener
            }
            val wasNew = !isEditingExistingWidget
            isEditingExistingWidget = true
            autoSaveConfig(
                reason = if (wasNew) SaveReason.INITIAL_DEFAULT else SaveReason.STYLE_OR_GALLERY,
                forcePersist = true
            )
            setResult(RESULT_OK, Intent().putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, appWidgetId))
            finish()
        }

        if (AlbumRepository.hasPhotoPermission(this)) {
            cardPermission.visibility = View.GONE
            loadAlbums()
        } else {
            cardPermission.visibility = View.VISIBLE
            requestPermissionLauncher.launch(AlbumRepository.requiredPhotoPermission())
        }
    }

    override fun onResume() {
        super.onResume()
        if (isEditingExistingWidget && WidgetPrefs.isConfigured(this, appWidgetId)) {
            val fresh = WidgetPrefs.getConfig(this, appWidgetId)
            excludedManual.clear()
            excludedManual.addAll(fresh.excludedManualIds)
            excludedSimilar.clear()
            excludedSimilar.addAll(fresh.excludedSimilarIds)
            updateExcludedSummaryLabel()
        }
        updateHistorySummaryLabel()
    }

    override fun onPause() {
        super.onPause()
        if (isEditingExistingWidget && AlbumRepository.hasPhotoPermission(this)) {
            autoSaveConfig(reason = SaveReason.STYLE_OR_GALLERY)
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        mainHandler.removeCallbacksAndMessages(null)
        bgExecutor.shutdownNow()
        if (::albumAdapter.isInitialized) {
            albumAdapter.release()
        }
    }

    /**
     * Muestra siempre las opciones principales (Visor de la app, Preguntar siempre, Galería Xiaomi /
     * Samsung y Google Fotos — o las primeras 4 disponibles), más cualquier otra app que esté
     * seleccionada actualmente. El resto queda colapsado tras un chip "+ N más ▾".
     */
    private fun renderGalleryChips() {
        val prevRestoring = isRestoringUi
        isRestoringUi = true
        chipGroupGallery.setOnCheckedStateChangeListener(null)
        chipGroupGallery.removeAllViews()

        val primarySet = LinkedHashSet<GalleryOption>()
        galleryOptions.filter { GalleryHelper.isPrimaryOption(it.packageName) }.forEach { primarySet.add(it) }
        if (primarySet.size < 4) {
            for (opt in galleryOptions) {
                primarySet.add(opt)
                if (primarySet.size >= 4) break
            }
        }

        // Si el usuario eligió una app secundaria, pasa automáticamente al grupo principal visible
        galleryOptions.firstOrNull { it.packageName == selectedGalleryPackage }?.let { primarySet.add(it) }

        val hiddenExtras = galleryOptions.filter { it !in primarySet }
        val visibleOptions = if (isGalleryExpanded || hiddenExtras.isEmpty()) {
            val allOrdered = ArrayList<GalleryOption>(primarySet)
            allOrdered.addAll(hiddenExtras)
            allOrdered
        } else {
            ArrayList(primarySet)
        }

        for (option in visibleOptions) {
            val chip = Chip(this, null, com.google.android.material.R.attr.chipStyle).apply {
                id = View.generateViewId()
                text = option.label
                isCheckable = true
                isClickable = true
                tag = option.packageName
                isChecked = option.packageName == selectedGalleryPackage
            }
            chipGroupGallery.addView(chip)
        }

        if (hiddenExtras.isNotEmpty()) {
            val toggleChip = Chip(this, null, com.google.android.material.R.attr.chipStyle).apply {
                id = View.generateViewId()
                text = if (isGalleryExpanded) "Mostrar menos ▴" else "Más opciones (${hiddenExtras.size}) ▾"
                isCheckable = false
                isClickable = true
                setOnClickListener {
                    isGalleryExpanded = !isGalleryExpanded
                    renderGalleryChips()
                }
            }
            chipGroupGallery.addView(toggleChip)
        }

        chipGroupGallery.setOnCheckedStateChangeListener { group, checkedIds ->
            val checkedId = checkedIds.firstOrNull() ?: return@setOnCheckedStateChangeListener
            val chip = group.findViewById<Chip>(checkedId)
            val chosenPkg = (chip?.tag as? String) ?: return@setOnCheckedStateChangeListener
            if (chosenPkg != selectedGalleryPackage) {
                selectedGalleryPackage = chosenPkg
                if (!isGalleryExpanded) {
                    renderGalleryChips()
                }
                autoSaveConfig(reason = SaveReason.STYLE_OR_GALLERY)
            }
        }
        isRestoringUi = prevRestoring
    }

    private fun restoreExistingConfig(cfg: WidgetConfig) {
        selectedAllPhotos = cfg.allPhotos
        selectedBucketIds.clear()
        selectedBucketIds.addAll(cfg.bucketIds)
        excludedManual.clear()
        excludedManual.addAll(cfg.excludedManualIds)
        excludedSimilar.clear()
        excludedSimilar.addAll(cfg.excludedSimilarIds)
        selectedGalleryPackage = cfg.galleryPackage

        tvSelectedAlbum.text = "Seleccionado: ${cfg.albumSummary}"
        switchAlignClock.isChecked = cfg.alignToClock

        when (cfg.intervalMinutes) {
            5 -> chipGroupInterval.check(R.id.chip_5m)
            15 -> chipGroupInterval.check(R.id.chip_15m)
            30 -> chipGroupInterval.check(R.id.chip_30m)
            60 -> chipGroupInterval.check(R.id.chip_60m)
            360 -> chipGroupInterval.check(R.id.chip_360m)
            1440 -> chipGroupInterval.check(R.id.chip_1440m)
            0 -> {
                chipGroupInterval.check(R.id.chip_manual)
                cardAlignClock.visibility = View.GONE
            }
            else -> {
                chipGroupInterval.check(R.id.chip_custom)
                tilCustomMinutes.visibility = View.VISIBLE
                etCustomMinutes.setText(cfg.intervalMinutes.toString())
            }
        }

        when (cfg.filterMode) {
            PhotoFilterMode.NONE -> chipGroupFilter.check(R.id.chip_filter_none)
            PhotoFilterMode.POLAROID -> chipGroupFilter.check(R.id.chip_filter_polaroid)
            PhotoFilterMode.BULGE_05 -> chipGroupFilter.check(R.id.chip_filter_bulge)
            PhotoFilterMode.SKULL_BW -> chipGroupFilter.check(R.id.chip_filter_skull)
        }

        when (cfg.aspectMode) {
            AspectMode.FIT -> chipGroupAspect.check(R.id.chip_aspect_fit)
            AspectMode.SQUARE -> chipGroupAspect.check(R.id.chip_aspect_1_1)
            AspectMode.LANDSCAPE_43 -> chipGroupAspect.check(R.id.chip_aspect_4_3)
            AspectMode.WIDE_169 -> chipGroupAspect.check(R.id.chip_aspect_16_9)
            AspectMode.PORTRAIT_34 -> chipGroupAspect.check(R.id.chip_aspect_3_4)
        }

        when {
            cfg.cornerRadiusDp <= 0 -> chipGroupRadius.check(R.id.chip_radius_0)
            cfg.cornerRadiusDp <= 14 -> chipGroupRadius.check(R.id.chip_radius_12)
            cfg.cornerRadiusDp <= 24 -> chipGroupRadius.check(R.id.chip_radius_20)
            else -> chipGroupRadius.check(R.id.chip_radius_30)
        }

        if (cfg.fitCenter) {
            chipGroupScale.check(R.id.chip_scale_fit)
        } else {
            chipGroupScale.check(R.id.chip_scale_crop)
        }
    }

    private fun updateExcludedSummaryLabel() {
        val manual = excludedManual.size
        val similar = excludedSimilar.size
        tvExcludedSummary.text = when {
            manual == 0 && similar == 0 -> "Ninguna foto excluida"
            else -> "$manual manualmente · $similar por similitud"
        }
        btnExcludeSimilar.isEnabled = excludedSimilar.isEmpty()
    }

    private fun updateHistorySummaryLabel() {
        val count = WidgetPrefs.getHistory(this, appWidgetId).size
        tvConfigHistorySummary.text = when (count) {
            0 -> "Todavía sin fotos registradas"
            1 -> "1 foto reciente registrada"
            else -> "Últimas $count fotos mostradas"
        }
    }

    private fun loadAlbums() {
        val ctx = applicationContext
        bgExecutor.execute {
            val albums = AlbumRepository.getAlbums(ctx)
            mainHandler.post {
                if (isFinishing || isDestroyed) return@post
                if (albums.isEmpty()) {
                    tvSelectedAlbum.text = "No se encontraron fotos en el dispositivo"
                } else {
                    isRestoringUi = true
                    albumAdapter.submitList(albums, selectedAllPhotos, selectedBucketIds)
                    albumsLoadedOnce = true
                    isRestoringUi = false
                }
            }
        }
    }

    private fun runSimilarDetection() {
        if (!AlbumRepository.hasPhotoPermission(this)) {
            requestPermissionLauncher.launch(AlbumRepository.requiredPhotoPermission())
            return
        }
        val allPhotos = if (albumsLoadedOnce) albumAdapter.isAllPhotosSelected() else selectedAllPhotos
        val buckets = if (albumsLoadedOnce) albumAdapter.getSelectedBucketIds() else selectedBucketIds.toSet()
        val manual = excludedManual.toSet()
        val appCtx = applicationContext
        val cancelled = AtomicBoolean(false)

        val dialog = MaterialAlertDialogBuilder(this)
            .setTitle("Buscando fotos repetidas")
            .setMessage("Preparando...")
            .setCancelable(false)
            .setNegativeButton("Cancelar") { _, _ -> cancelled.set(true) }
            .create()
        dialog.show()

        bgExecutor.execute {
            val ids = AlbumRepository.getPhotoIdsForSelection(appCtx, allPhotos, buckets)
                .filter { it !in manual }
            val result = SimilarPhotoDetector.findSimilar(
                context = appCtx,
                ids = ids,
                onProgress = { done, total ->
                    mainHandler.post {
                        if (dialog.isShowing) dialog.setMessage("Analizando $done / $total fotos...")
                    }
                },
                isCancelled = { cancelled.get() || isFinishing }
            )
            mainHandler.post {
                if (dialog.isShowing) dialog.dismiss()
                if (isFinishing || isDestroyed) return@post
                when {
                    result == null -> Toast.makeText(this, "Búsqueda cancelada", Toast.LENGTH_SHORT).show()
                    result.isEmpty() -> Toast.makeText(
                        this,
                        "No encontré fotos repetidas en esta selección",
                        Toast.LENGTH_LONG
                    ).show()
                    else -> {
                        excludedSimilar.clear()
                        excludedSimilar.addAll(result)
                        updateExcludedSummaryLabel()
                        autoSaveConfig(reason = SaveReason.SELECTION_OR_EXCLUSION)
                        Toast.makeText(
                            this,
                            "${result.size} fotos parecidas excluidas y guardadas",
                            Toast.LENGTH_LONG
                        ).show()
                    }
                }
            }
        }
    }

    private fun showWidgetPreviewDialog() {
        if (!AlbumRepository.hasPhotoPermission(this)) {
            Toast.makeText(this, "Primero concedé el permiso de fotos", Toast.LENGTH_SHORT).show()
            requestPermissionLauncher.launch(AlbumRepository.requiredPhotoPermission())
            return
        }

        val dialogView = LayoutInflater.from(this).inflate(R.layout.dialog_widget_preview, null)
        val tvSummary = dialogView.findViewById<TextView>(R.id.tv_preview_summary)
        val chipGroupSize = dialogView.findViewById<ChipGroup>(R.id.chip_group_preview_size)
        val ivPreview = dialogView.findViewById<ImageView>(R.id.iv_preview_bitmap)
        val tvLoading = dialogView.findViewById<TextView>(R.id.tv_preview_loading)
        val btnAnother = dialogView.findViewById<MaterialButton>(R.id.btn_preview_another)
        val btnClose = dialogView.findViewById<MaterialButton>(R.id.btn_preview_close)

        val filterMode = resolveFilterMode()
        val aspectMode = resolveAspectMode()
        val cornerDp = resolveCornerRadiusDp()
        val fitCenter = chipGroupScale.checkedChipId == R.id.chip_scale_fit
        val allPhotos = if (albumsLoadedOnce) albumAdapter.isAllPhotosSelected() else selectedAllPhotos
        val buckets = if (albumsLoadedOnce) albumAdapter.getSelectedBucketIds() else selectedBucketIds.toSet()
        val exclusions = (excludedManual + excludedSimilar).toSet()

        val scaleDesc = if (fitCenter) "Foto completa" else "Llenar widget"
        tvSummary.text = "$scaleDesc · ${aspectMode.label} · Bordes ${cornerDp}dp · Filtro: ${filterMode.label}"

        val existingCfg = WidgetPrefs.getConfig(this, appWidgetId)
        var currentPreviewMediaId = existingCfg.currentMediaId
        var lastRenderedBitmap: Bitmap? = null
        var dialogDismissed = false

        fun resolveTargetSizePx(): Pair<Int, Int> {
            val density = resources.displayMetrics.density
            return when (chipGroupSize.checkedChipId) {
                R.id.chip_prev_2x2 -> Pair((200 * density).roundToInt(), (200 * density).roundToInt())
                R.id.chip_prev_4x2 -> Pair((360 * density).roundToInt(), (180 * density).roundToInt())
                R.id.chip_prev_2x3 -> Pair((180 * density).roundToInt(), (290 * density).roundToInt())
                else -> PhotoWidgetProvider.getWidgetSizePx(
                    this,
                    AppWidgetManager.getInstance(this),
                    appWidgetId
                )
            }
        }

        fun renderPreviewAsync(pickDifferentPhoto: Boolean) {
            if (bgExecutor.isShutdown) return
            tvLoading.text = "Generando preview..."
            tvLoading.visibility = View.VISIBLE
            val (wPx, hPx) = resolveTargetSizePx()
            val radiusPx = TypedValue.applyDimension(
                TypedValue.COMPLEX_UNIT_DIP,
                cornerDp.toFloat(),
                resources.displayMetrics
            )
            val appCtx = applicationContext

            bgExecutor.execute {
                val allowedIds = AlbumRepository.getPhotoIdsForSelection(appCtx, allPhotos, buckets)
                    .filter { it !in exclusions }

                if (allowedIds.isEmpty()) {
                    mainHandler.post {
                        if (dialogDismissed || isFinishing || isDestroyed) return@post
                        tvLoading.text = "No hay fotos disponibles con esta selección"
                        tvLoading.visibility = View.VISIBLE
                        ivPreview.setImageDrawable(null)
                    }
                    return@execute
                }

                val targetId = if (!pickDifferentPhoto && currentPreviewMediaId in allowedIds) {
                    currentPreviewMediaId
                } else {
                    val pool = allowedIds.filter { it != currentPreviewMediaId }.ifEmpty { allowedIds }
                    pool.random()
                }
                currentPreviewMediaId = targetId

                val dateMs = if (filterMode.hasPolaroid) {
                    AlbumRepository.getPhotoDateMillis(appCtx, targetId)
                } else {
                    0L
                }

                val bmp = ImageUtils.loadWidgetBitmap(
                    context = appCtx,
                    mediaId = targetId,
                    targetWidthPx = wPx,
                    targetHeightPx = hPx,
                    cornerRadiusPx = radiusPx,
                    fitCenter = fitCenter,
                    filterMode = filterMode,
                    photoDateMillis = dateMs,
                    aspectRatio = aspectMode.ratio
                )

                mainHandler.post {
                    if (dialogDismissed || isFinishing || isDestroyed) {
                        bmp?.recycle()
                        return@post
                    }
                    tvLoading.visibility = View.GONE
                    val old = lastRenderedBitmap
                    lastRenderedBitmap = bmp
                    ivPreview.setImageBitmap(bmp)
                    if (old != null && old != bmp && !old.isRecycled) {
                        old.recycle()
                    }
                }
            }
        }

        val dialog = MaterialAlertDialogBuilder(this)
            .setView(dialogView)
            .setOnDismissListener {
                dialogDismissed = true
                ivPreview.setImageDrawable(null)
                val old = lastRenderedBitmap
                lastRenderedBitmap = null
                if (old != null && !old.isRecycled) {
                    old.recycle()
                }
            }
            .create()

        chipGroupSize.setOnCheckedStateChangeListener { _, _ ->
            renderPreviewAsync(pickDifferentPhoto = false)
        }
        btnAnother.setOnClickListener {
            renderPreviewAsync(pickDifferentPhoto = true)
        }
        btnClose.setOnClickListener {
            dialog.dismiss()
        }

        dialog.show()
        renderPreviewAsync(pickDifferentPhoto = false)
    }

    private fun resolveIntervalMinutes(showError: Boolean = true): Int? {
        return when (chipGroupInterval.checkedChipId) {
            R.id.chip_5m -> 5
            R.id.chip_15m -> 15
            R.id.chip_30m -> 30
            R.id.chip_60m -> 60
            R.id.chip_360m -> 360
            R.id.chip_1440m -> 1440
            R.id.chip_manual -> 0
            R.id.chip_custom -> {
                val parsed = etCustomMinutes.text?.toString()?.trim()?.toIntOrNull()
                if (parsed == null || parsed < 1) {
                    if (showError) tilCustomMinutes.error = "Ingresá un número de 1 o más minutos"
                    null
                } else {
                    tilCustomMinutes.error = null
                    parsed
                }
            }
            else -> 5
        }
    }

    private fun resolveFilterMode(): PhotoFilterMode {
        return when (chipGroupFilter.checkedChipId) {
            R.id.chip_filter_polaroid -> PhotoFilterMode.POLAROID
            R.id.chip_filter_bulge -> PhotoFilterMode.BULGE_05
            R.id.chip_filter_skull -> PhotoFilterMode.SKULL_BW
            else -> PhotoFilterMode.NONE
        }
    }

    private fun resolveAspectMode(): AspectMode {
        return when (chipGroupAspect.checkedChipId) {
            R.id.chip_aspect_1_1 -> AspectMode.SQUARE
            R.id.chip_aspect_4_3 -> AspectMode.LANDSCAPE_43
            R.id.chip_aspect_16_9 -> AspectMode.WIDE_169
            R.id.chip_aspect_3_4 -> AspectMode.PORTRAIT_34
            else -> AspectMode.FIT
        }
    }

    private fun resolveCornerRadiusDp(): Int {
        return when (chipGroupRadius.checkedChipId) {
            R.id.chip_radius_0 -> 0
            R.id.chip_radius_12 -> 12
            R.id.chip_radius_30 -> 30
            else -> 20
        }
    }

    private fun autoSaveConfig(reason: SaveReason, forcePersist: Boolean = false) {
        if (!isEditingExistingWidget && !forcePersist) return
        if (!AlbumRepository.hasPhotoPermission(this)) return

        val wasConfiguredBefore = WidgetPrefs.isConfigured(this, appWidgetId)
        val prevConfig = WidgetPrefs.getConfig(this, appWidgetId)
        val intervalMinutes = resolveIntervalMinutes(showError = false)
            ?: if (wasConfiguredBefore) prevConfig.intervalMinutes else 5
        val alignToClock = intervalMinutes > 0 && switchAlignClock.isChecked
        val filterMode = resolveFilterMode()
        val aspectMode = resolveAspectMode()
        val cornerRadiusDp = resolveCornerRadiusDp()
        val fitCenter = chipGroupScale.checkedChipId == R.id.chip_scale_fit

        val finalAllPhotos: Boolean
        val finalBuckets: Set<String>
        val albumSummary: String
        if (albumsLoadedOnce) {
            finalAllPhotos = albumAdapter.isAllPhotosSelected()
            finalBuckets = albumAdapter.getSelectedBucketIds()
            albumSummary = albumAdapter.buildSelectionSummary()
        } else {
            finalAllPhotos = selectedAllPhotos
            finalBuckets = selectedBucketIds.toSet()
            albumSummary = if (wasConfiguredBefore) prevConfig.albumSummary else "Todas las fotos"
        }

        val allExcluded = excludedManual + excludedSimilar
        val needNewPhoto = !wasConfiguredBefore ||
            prevConfig.currentMediaId <= 0L ||
            prevConfig.allPhotos != finalAllPhotos ||
            prevConfig.bucketIds != finalBuckets ||
            prevConfig.currentMediaId in allExcluded

        val timingChanged = !wasConfiguredBefore ||
            prevConfig.intervalMinutes != intervalMinutes ||
            prevConfig.alignToClock != alignToClock

        WidgetPrefs.saveConfig(
            context = this,
            widgetId = appWidgetId,
            allPhotos = finalAllPhotos,
            bucketIds = finalBuckets,
            albumSummary = albumSummary,
            excludedManualIds = excludedManual.toSet(),
            excludedSimilarIds = excludedSimilar.toSet(),
            intervalMinutes = intervalMinutes,
            alignToClock = alignToClock,
            cornerRadiusDp = cornerRadiusDp,
            fitCenter = fitCenter,
            aspectMode = aspectMode,
            filterMode = filterMode,
            galleryPackage = selectedGalleryPackage
        )

        val shouldReschedule = reason == SaveReason.INITIAL_DEFAULT || reason == SaveReason.TIMING || timingChanged
        PhotoWidgetProvider.triggerUpdateAsync(
            context = this,
            appWidgetId = appWidgetId,
            pickNewPhoto = needNewPhoto,
            isFreshReset = shouldReschedule,
            reschedule = shouldReschedule
        )

        setResult(RESULT_OK, Intent().putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, appWidgetId))
    }
}
