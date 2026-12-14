package com.damian.fotowidget

import android.appwidget.AppWidgetManager
import android.graphics.Bitmap
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.format.DateUtils
import android.util.LruCache
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.button.MaterialButton
import com.google.android.material.card.MaterialCardView
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors

class WidgetHistoryActivity : AppCompatActivity() {

    private var appWidgetId = AppWidgetManager.INVALID_APPWIDGET_ID
    private lateinit var tvTitle: TextView
    private lateinit var tvEmpty: TextView
    private lateinit var rvHistory: RecyclerView
    private lateinit var adapter: HistoryAdapter

    private val bgExecutor = Executors.newSingleThreadExecutor()
    private val thumbExecutor = Executors.newFixedThreadPool(2)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val thumbCache = LruCache<Long, Bitmap>(24)

    private val todayFormat = SimpleDateFormat("HH:mm:ss", Locale.getDefault())
    private val olderFormat = SimpleDateFormat("dd/MM HH:mm", Locale.getDefault())

    private data class ResolvedHistoryItem(
        val mediaId: Long,
        val mimeType: String,
        val shownAtMillis: Long,
        val isCurrent: Boolean
    )

    private val items = ArrayList<ResolvedHistoryItem>()
    private var galleryPackage: String = GalleryHelper.IN_APP_VIEWER

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_widget_history)

        appWidgetId = intent.getIntExtra(
            AppWidgetManager.EXTRA_APPWIDGET_ID,
            AppWidgetManager.INVALID_APPWIDGET_ID
        )
        if (appWidgetId == AppWidgetManager.INVALID_APPWIDGET_ID) {
            finish()
            return
        }

        tvTitle = findViewById(R.id.tv_history_title)
        tvEmpty = findViewById(R.id.tv_history_empty)
        rvHistory = findViewById(R.id.rv_history)

        findViewById<MaterialButton>(R.id.btn_close_history).setOnClickListener {
            finish()
        }

        val cfg = WidgetPrefs.getConfig(this, appWidgetId)
        galleryPackage = cfg.galleryPackage
        tvTitle.text = "Últimas 10 · ${cfg.albumSummary}"

        adapter = HistoryAdapter()
        rvHistory.layoutManager = LinearLayoutManager(this)
        rvHistory.adapter = adapter

        loadHistory()
    }

    private fun loadHistory() {
        val appCtx = applicationContext
        bgExecutor.execute {
            val cfg = WidgetPrefs.getConfig(appCtx, appWidgetId)
            val rawHistory = WidgetPrefs.getHistory(appCtx, appWidgetId)
            val resolved = ArrayList<ResolvedHistoryItem>()

            for ((index, entry) in rawHistory.withIndex()) {
                val photo = AlbumRepository.getPhotoItemById(appCtx, entry.mediaId) ?: continue
                resolved.add(
                    ResolvedHistoryItem(
                        mediaId = photo.mediaId,
                        mimeType = photo.mimeType,
                        shownAtMillis = entry.shownAtMillis,
                        isCurrent = (photo.mediaId == cfg.currentMediaId) || (index == 0 && cfg.currentMediaId <= 0L)
                    )
                )
            }

            mainHandler.post {
                if (isFinishing || isDestroyed) return@post
                items.clear()
                items.addAll(resolved)
                adapter.notifyDataSetChanged()
                tvEmpty.visibility = if (items.isEmpty()) View.VISIBLE else View.GONE
                rvHistory.visibility = if (items.isEmpty()) View.GONE else View.VISIBLE
            }
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        mainHandler.removeCallbacksAndMessages(null)
        bgExecutor.shutdownNow()
        thumbExecutor.shutdownNow()
    }

    private inner class HistoryAdapter : RecyclerView.Adapter<HistoryAdapter.HistoryHolder>() {

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): HistoryHolder {
            val view = LayoutInflater.from(parent.context)
                .inflate(R.layout.item_history_photo, parent, false)
            return HistoryHolder(view)
        }

        override fun onBindViewHolder(holder: HistoryHolder, position: Int) {
            holder.bind(items[position], position)
        }

        override fun getItemCount(): Int = items.size

        inner class HistoryHolder(itemView: View) : RecyclerView.ViewHolder(itemView) {
            private val card: MaterialCardView = itemView.findViewById(R.id.card_history_item)
            private val thumb: ImageView = itemView.findViewById(R.id.iv_history_thumb)
            private val rank: TextView = itemView.findViewById(R.id.tv_history_rank)
            private val time: TextView = itemView.findViewById(R.id.tv_history_time)
            private val btnRestore: MaterialButton = itemView.findViewById(R.id.btn_history_restore)

            fun bind(item: ResolvedHistoryItem, position: Int) {
                if (item.isCurrent) {
                    rank.text = "En pantalla ahora (#1)"
                    rank.setTextColor(ContextCompat.getColor(itemView.context, R.color.brand_primary))
                    btnRestore.visibility = View.GONE
                } else {
                    rank.text = "Foto #${position + 1}"
                    rank.setTextColor(ContextCompat.getColor(itemView.context, R.color.text_primary))
                    btnRestore.visibility = View.VISIBLE
                }

                time.text = when {
                    item.shownAtMillis <= 0L -> "Mostrada anteriormente"
                    DateUtils.isToday(item.shownAtMillis) ->
                        "Mostrada hoy a las ${todayFormat.format(Date(item.shownAtMillis))}"
                    else ->
                        "Mostrada el ${olderFormat.format(Date(item.shownAtMillis))}"
                }

                val mediaId = item.mediaId
                thumb.tag = mediaId
                val cached = thumbCache.get(mediaId)
                if (cached != null && !cached.isRecycled) {
                    thumb.setImageBitmap(cached)
                } else {
                    thumb.setImageDrawable(null)
                    val ctx = itemView.context.applicationContext
                    if (!thumbExecutor.isShutdown) {
                        thumbExecutor.execute {
                            val bmp = ImageUtils.loadThumbnail(ctx, mediaId, 220)
                            if (bmp != null) {
                                thumbCache.put(mediaId, bmp)
                                mainHandler.post {
                                    if (thumb.tag == mediaId) {
                                        thumb.setImageBitmap(bmp)
                                    }
                                }
                            }
                        }
                    }
                }

                card.setOnClickListener {
                    val opened = GalleryHelper.openPhotoInGallery(
                        context = this@WidgetHistoryActivity,
                        mediaId = item.mediaId,
                        mimeType = item.mimeType,
                        preferredPackage = galleryPackage,
                        appWidgetId = appWidgetId
                    )
                    if (!opened) {
                        Toast.makeText(
                            this@WidgetHistoryActivity,
                            "No se encontró una app de galería",
                            Toast.LENGTH_SHORT
                        ).show()
                    }
                }

                btnRestore.setOnClickListener {
                    PhotoWidgetProvider.setSpecificPhotoAsync(
                        context = this@WidgetHistoryActivity,
                        appWidgetId = appWidgetId,
                        mediaId = item.mediaId
                    )
                    Toast.makeText(
                        this@WidgetHistoryActivity,
                        "Foto puesta nuevamente en el widget",
                        Toast.LENGTH_SHORT
                    ).show()
                    mainHandler.postDelayed({
                        if (!isFinishing && !isDestroyed) loadHistory()
                    }, 500L)
                }
            }
        }
    }
}
