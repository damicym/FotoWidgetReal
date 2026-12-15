package com.damian.fotowidget

import android.app.Dialog
import android.appwidget.AppWidgetManager
import android.content.Intent
import android.graphics.Bitmap
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.LruCache
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.button.MaterialButton
import com.google.android.material.card.MaterialCardView
import java.util.concurrent.Executors

/**
 * Panel de fotos del widget dividido en secciones minimizables:
 * excluidas manualmente, excluidas por similitud y fotos activas.
 * - Autoguardado instantáneo en cada cambio (sin botón "Aplicar selección").
 * - Barra de scroll rápida con fecha y años independiente por cada sección que no entra entera en pantalla.
 */
class PhotoExcludeActivity : AppCompatActivity() {

    private enum class Section(val title: String) {
        MANUAL("Excluidas manualmente"),
        SIMILAR("Excluidas por similitud"),
        ACTIVE("Fotos activas")
    }

    private sealed class Row {
        data class Header(val section: Section) : Row()
        data class Photo(val id: Long) : Row()
    }

    private var appWidgetId = AppWidgetManager.INVALID_APPWIDGET_ID

    private lateinit var tvCounter: TextView
    private lateinit var rvPhotos: RecyclerView
    private lateinit var fastScroller: SectionDateFastScrollerView
    private lateinit var adapter: SectionedAdapter

    private val bgExecutor = Executors.newSingleThreadExecutor()
    private val thumbExecutor = Executors.newFixedThreadPool(3)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val thumbCache = LruCache<Long, Bitmap>(120)

    private val allPhotoIds = ArrayList<Long>()
    private val dateById = HashMap<Long, Long>()
    private val manualSet = LinkedHashSet<Long>()
    private val similarSet = LinkedHashSet<Long>()

    private val members = HashMap<Section, MutableList<Long>>()
    private val similarOriginIds = HashSet<Long>()
    private val collapsed = HashSet<Section>()
    private val rows = ArrayList<Row>()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_photo_exclude)

        tvCounter = findViewById(R.id.tv_exclude_counter)
        rvPhotos = findViewById(R.id.rv_photos_exclude)
        fastScroller = findViewById(R.id.fast_scroller_sections)

        appWidgetId = intent.getIntExtra(EXTRA_WIDGET_ID, AppWidgetManager.INVALID_APPWIDGET_ID)
        val allPhotos = intent.getBooleanExtra(EXTRA_ALL_PHOTOS, true)
        val bucketList = intent.getStringArrayListExtra(EXTRA_BUCKET_IDS) ?: arrayListOf()
        (intent.getLongArrayExtra(EXTRA_MANUAL_IDS) ?: LongArray(0)).forEach { manualSet.add(it) }
        (intent.getLongArrayExtra(EXTRA_SIMILAR_IDS) ?: LongArray(0)).forEach { similarSet.add(it) }

        syncResultIntent()

        adapter = SectionedAdapter()
        val glm = GridLayoutManager(this, 3)
        glm.spanSizeLookup = object : GridLayoutManager.SpanSizeLookup() {
            override fun getSpanSize(position: Int): Int {
                return if (rows.getOrNull(position) is Row.Header) 3 else 1
            }
        }
        rvPhotos.layoutManager = glm
        rvPhotos.itemAnimator = null
        rvPhotos.adapter = adapter
        fastScroller.attachToRecyclerView(rvPhotos)

        findViewById<MaterialButton>(R.id.btn_clear_excluded).setOnClickListener {
            if (manualSet.isNotEmpty() || similarSet.isNotEmpty()) {
                manualSet.clear()
                similarSet.clear()
                autoPersistChanges()
                refreshAll()
            }
        }

        findViewById<MaterialButton>(R.id.btn_exclude_all).setOnClickListener {
            var changed = false
            for (id in allPhotoIds) {
                if (id !in manualSet && id !in similarSet) {
                    manualSet.add(id)
                    changed = true
                }
            }
            if (changed) {
                autoPersistChanges()
                refreshAll()
            }
        }

        findViewById<MaterialButton>(R.id.btn_back_exclude).setOnClickListener {
            handleBackExit()
        }

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                handleBackExit()
            }
        })

        val appCtx = applicationContext
        val bucketSet = bucketList.toSet()
        bgExecutor.execute {
            val entries = AlbumRepository.getPhotosWithDatesForSelection(appCtx, allPhotos, bucketSet)
            mainHandler.post {
                if (isFinishing || isDestroyed) return@post
                allPhotoIds.clear()
                dateById.clear()
                for (e in entries) {
                    allPhotoIds.add(e.mediaId)
                    dateById[e.mediaId] = e.dateMillis
                }

                // Secciones fijas según cómo estaban las fotos al abrir el panel
                val manualMembers = allPhotoIds.filter { it in manualSet }.toMutableList()
                val similarMembers = allPhotoIds.filter { it in similarSet && it !in manualSet }.toMutableList()
                val activeMembers = allPhotoIds.filter { it !in manualSet && it !in similarSet }.toMutableList()
                members[Section.MANUAL] = manualMembers
                members[Section.SIMILAR] = similarMembers
                members[Section.ACTIVE] = activeMembers
                similarOriginIds.clear()
                similarOriginIds.addAll(similarMembers)

                rebuildRows()
                adapter.notifyDataSetChanged()
                updateCounterText()
            }
        }
    }

    private fun handleBackExit() {
        val excludedInSelection = allPhotoIds.count { it in manualSet || it in similarSet }
        if (allPhotoIds.isNotEmpty() && excludedInSelection >= allPhotoIds.size) {
            Toast.makeText(
                this,
                "Dejá al menos 1 foto incluida para que el widget pueda mostrarla",
                Toast.LENGTH_LONG
            ).show()
            return
        }
        autoPersistChanges()
        finish()
    }

    private fun syncResultIntent() {
        val result = Intent().apply {
            putExtra(EXTRA_MANUAL_IDS, manualSet.toLongArray())
            putExtra(EXTRA_SIMILAR_IDS, similarSet.toLongArray())
        }
        setResult(RESULT_OK, result)
    }

    private fun autoPersistChanges() {
        val excludedInSelection = allPhotoIds.count { it in manualSet || it in similarSet }
        val hasAtLeastOneActive = allPhotoIds.isEmpty() || excludedInSelection < allPhotoIds.size
        if (!hasAtLeastOneActive) return

        syncResultIntent()
        if (appWidgetId != AppWidgetManager.INVALID_APPWIDGET_ID && WidgetPrefs.isConfigured(this, appWidgetId)) {
            WidgetPrefs.saveExclusions(this, appWidgetId, manualSet.toSet(), similarSet.toSet())
        }
    }

    private fun rebuildRows() {
        rows.clear()
        val scrollerData = ArrayList<SectionDateFastScrollerView.SectionInput>()

        for (section in Section.values()) {
            val list = members[section] ?: continue
            if (list.isEmpty()) continue
            val headerPos = rows.size
            rows.add(Row.Header(section))
            val isScrollableSection = (section == Section.ACTIVE)
            if (section !in collapsed) {
                val sectionEntries = ArrayList<PhotoEntryWithDate>(list.size)
                for (id in list) {
                    rows.add(Row.Photo(id))
                    sectionEntries.add(PhotoEntryWithDate(id, dateById[id] ?: 0L))
                }
                scrollerData.add(
                    SectionDateFastScrollerView.SectionInput(
                        id = section.ordinal,
                        scrollable = isScrollableSection,
                        headerAdapterPos = headerPos,
                        entries = sectionEntries
                    )
                )
            } else {
                scrollerData.add(
                    SectionDateFastScrollerView.SectionInput(
                        id = section.ordinal,
                        scrollable = false,
                        headerAdapterPos = headerPos,
                        entries = emptyList()
                    )
                )
            }
        }
        fastScroller.submitSections(scrollerData)
    }

    private fun refreshAll() {
        adapter.notifyDataSetChanged()
        updateCounterText()
        fastScroller.invalidate()
    }

    private fun sectionCount(section: Section): Int {
        val list = members[section] ?: return 0
        return when (section) {
            Section.MANUAL -> list.count { it in manualSet || it in similarSet }
            Section.SIMILAR -> list.count { it in similarSet || it in manualSet }
            Section.ACTIVE -> allPhotoIds.count { it !in manualSet && it !in similarSet }
        }
    }

    private fun updateCounterText() {
        val total = allPhotoIds.size
        val manualVisible = allPhotoIds.count { it in manualSet }
        val similarVisible = allPhotoIds.count { it in similarSet && it !in manualSet }
        val active = (total - manualVisible - similarVisible).coerceAtLeast(0)
        tvCounter.text = when {
            total == 0 -> "No hay fotos en los álbumes seleccionados"
            manualVisible == 0 && similarVisible == 0 -> "Ninguna excluida · $active fotos activas"
            else -> "$manualVisible manuales · $similarVisible por similitud · $active activas"
        }
    }

    private fun showPhotoLarge(mediaId: Long) {
        val view = LayoutInflater.from(this).inflate(R.layout.dialog_photo_zoom, null)
        val zoom = view.findViewById<ZoomableImageView>(R.id.iv_zoom_photo)
        val btnToggle = view.findViewById<MaterialButton>(R.id.btn_zoom_toggle)
        val btnClose = view.findViewById<MaterialButton>(R.id.btn_zoom_close)
        val dialog = Dialog(this, R.style.Theme_FotoWidget_DarkViewer)
        dialog.setContentView(view)

        fun updateToggleText() {
            btnToggle.text = if (mediaId in manualSet || mediaId in similarSet) "Incluir en el widget" else "Excluir del widget"
        }
        updateToggleText()
        btnToggle.setOnClickListener {
            togglePhoto(mediaId)
            updateToggleText()
        }
        btnClose.setOnClickListener { dialog.dismiss() }

        var closed = false
        dialog.setOnDismissListener { closed = true }
        val appCtx = applicationContext
        if (!bgExecutor.isShutdown) {
            bgExecutor.execute {
                val bmp = ImageUtils.loadFullScreenBitmap(appCtx, mediaId, 1600)
                mainHandler.post {
                    if (!closed && !isFinishing && !isDestroyed && bmp != null) zoom.setImageBitmap(bmp)
                }
            }
        }
        dialog.show()
    }

    private fun togglePhoto(id: Long) {
        if (id in manualSet || id in similarSet) {
            manualSet.remove(id)
            similarSet.remove(id)
        } else {
            if (id in similarOriginIds) {
                similarSet.add(id)
            } else {
                manualSet.add(id)
            }
        }
        autoPersistChanges()
        refreshAll()
    }

    override fun onDestroy() {
        super.onDestroy()
        mainHandler.removeCallbacksAndMessages(null)
        bgExecutor.shutdownNow()
        thumbExecutor.shutdownNow()
    }

    private inner class SectionedAdapter : RecyclerView.Adapter<RecyclerView.ViewHolder>() {

        override fun getItemViewType(position: Int): Int {
            return if (rows[position] is Row.Header) TYPE_HEADER else TYPE_PHOTO
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
            val inflater = LayoutInflater.from(parent.context)
            return if (viewType == TYPE_HEADER) {
                HeaderHolder(inflater.inflate(R.layout.item_exclude_section_header, parent, false))
            } else {
                TileHolder(inflater.inflate(R.layout.item_photo_exclude, parent, false))
            }
        }

        override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
            when (val row = rows[position]) {
                is Row.Header -> (holder as HeaderHolder).bind(row.section)
                is Row.Photo -> (holder as TileHolder).bind(row.id)
            }
        }

        override fun getItemCount(): Int = rows.size

        inner class HeaderHolder(itemView: View) : RecyclerView.ViewHolder(itemView) {
            private val layout: View = itemView.findViewById(R.id.layout_section_header)
            private val chevron: TextView = itemView.findViewById(R.id.tv_section_chevron)
            private val title: TextView = itemView.findViewById(R.id.tv_section_title)
            private val btnInclude: MaterialButton = itemView.findViewById(R.id.btn_section_include)

            fun bind(section: Section) {
                val count = sectionCount(section)
                title.text = "${section.title} ($count)"
                chevron.text = if (section in collapsed) "▶" else "▼"

                layout.setOnClickListener {
                    if (section in collapsed) collapsed.remove(section) else collapsed.add(section)
                    rebuildRows()
                    notifyDataSetChanged()
                }

                if (section == Section.ACTIVE) {
                    btnInclude.visibility = View.GONE
                } else {
                    btnInclude.visibility = View.VISIBLE
                    btnInclude.isEnabled = count > 0
                    btnInclude.setOnClickListener {
                        val sectionItems = members[section] ?: emptyList()
                        if (section == Section.MANUAL) {
                            manualSet.removeAll(sectionItems.toSet())
                            manualSet.clear()
                        } else {
                            similarSet.removeAll(sectionItems.toSet())
                            similarSet.clear()
                        }
                        autoPersistChanges()
                        refreshAll()
                    }
                }
            }
        }

        inner class TileHolder(itemView: View) : RecyclerView.ViewHolder(itemView) {
            private val card: MaterialCardView = itemView.findViewById(R.id.card_photo_tile)
            private val image: ImageView = itemView.findViewById(R.id.iv_photo_tile)
            private val overlay: FrameLayout = itemView.findViewById(R.id.overlay_excluded)
            private val label: TextView = itemView.findViewById(R.id.tv_excluded_label)
            private val toggleBtn: View = itemView.findViewById(R.id.btn_toggle_include)
            private val toggleIcon: TextView = itemView.findViewById(R.id.tv_toggle_icon)

            fun bind(mediaId: Long) {
                val isManual = mediaId in manualSet
                val isSimilar = !isManual && mediaId in similarSet
                val isExcluded = isManual || isSimilar
                overlay.visibility = if (isExcluded) View.VISIBLE else View.GONE
                label.text = if (isSimilar) "SIMILAR" else "EXCLUIDA"
                toggleIcon.text = if (isExcluded) "✕" else "✓"
                toggleIcon.setBackgroundResource(
                    if (isExcluded) R.drawable.bg_badge_excluded else R.drawable.bg_badge_included
                )
                toggleBtn.setOnClickListener { togglePhoto(mediaId) }
                card.strokeColor = if (isExcluded) {
                    ContextCompat.getColor(itemView.context, R.color.status_excluded)
                } else {
                    0x00000000
                }

                image.tag = mediaId
                val cached = thumbCache.get(mediaId)
                if (cached != null && !cached.isRecycled) {
                    image.setImageBitmap(cached)
                } else {
                    image.setImageDrawable(null)
                    val ctx = itemView.context.applicationContext
                    if (!thumbExecutor.isShutdown) {
                        thumbExecutor.execute {
                            val bmp = ImageUtils.loadThumbnail(ctx, mediaId, 220)
                            if (bmp != null) {
                                thumbCache.put(mediaId, bmp)
                                mainHandler.post {
                                    if (image.tag == mediaId) image.setImageBitmap(bmp)
                                }
                            }
                        }
                    }
                }

                card.setOnClickListener { showPhotoLarge(mediaId) }
            }
        }
    }

    companion object {
        const val EXTRA_WIDGET_ID = "extra_widget_id"
        const val EXTRA_ALL_PHOTOS = "extra_all_photos"
        const val EXTRA_BUCKET_IDS = "extra_bucket_ids"
        const val EXTRA_MANUAL_IDS = "extra_manual_ids"
        const val EXTRA_SIMILAR_IDS = "extra_similar_ids"
        private const val TYPE_HEADER = 0
        private const val TYPE_PHOTO = 1
    }
}
