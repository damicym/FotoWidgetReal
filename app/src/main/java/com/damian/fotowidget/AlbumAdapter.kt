package com.damian.fotowidget

import android.graphics.Bitmap
import android.os.Handler
import android.os.Looper
import android.util.LruCache
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.CheckBox
import android.widget.ImageView
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.card.MaterialCardView
import java.util.concurrent.Executors

class AlbumAdapter(
    private val onSelectionChanged: (allPhotos: Boolean, bucketIds: Set<String>, selectedAlbums: List<PhotoAlbum>) -> Unit
) : RecyclerView.Adapter<AlbumAdapter.AlbumViewHolder>() {

    private val items = ArrayList<PhotoAlbum>()
    private var allPhotosSelected = true
    private val selectedBucketIds = LinkedHashSet<String>()

    private val thumbExecutor = Executors.newFixedThreadPool(2)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val thumbCache = LruCache<Long, Bitmap>(72)

    fun submitList(albums: List<PhotoAlbum>, allPhotos: Boolean, bucketIds: Set<String>) {
        items.clear()
        items.addAll(albums)

        val validBuckets = albums.mapNotNull { it.bucketId }.toSet()
        val filteredSelection = bucketIds.intersect(validBuckets)

        if (allPhotos || filteredSelection.isEmpty()) {
            allPhotosSelected = true
            selectedBucketIds.clear()
        } else {
            allPhotosSelected = false
            selectedBucketIds.clear()
            selectedBucketIds.addAll(filteredSelection)
        }
        notifyDataSetChanged()
        dispatchSelection()
    }

    fun isAllPhotosSelected(): Boolean = allPhotosSelected

    fun getSelectedBucketIds(): Set<String> = selectedBucketIds.toSet()

    fun getSelectedPhotoCount(): Int {
        if (items.isEmpty()) return 0
        if (allPhotosSelected) {
            return items.firstOrNull { it.bucketId == null }?.count ?: items.sumOf { it.count }
        }
        return items.filter { it.bucketId != null && it.bucketId in selectedBucketIds }.sumOf { it.count }
    }

    fun buildSelectionSummary(): String {
        if (items.isEmpty()) return "Sin fotos"
        if (allPhotosSelected || selectedBucketIds.isEmpty()) {
            return "Todas las fotos"
        }
        val chosen = items.filter { it.bucketId != null && it.bucketId in selectedBucketIds }
        return when {
            chosen.isEmpty() -> "Todas las fotos"
            chosen.size == 1 -> chosen[0].name
            chosen.size == 2 -> "${chosen[0].name} + ${chosen[1].name}"
            else -> "${chosen[0].name} + ${chosen.size - 1} álbumes"
        }
    }

    fun release() {
        mainHandler.removeCallbacksAndMessages(null)
        thumbExecutor.shutdownNow()
    }

    private fun dispatchSelection() {
        val chosen = if (allPhotosSelected) {
            items.filter { it.bucketId == null }
        } else {
            items.filter { it.bucketId != null && it.bucketId in selectedBucketIds }
        }
        onSelectionChanged(allPhotosSelected, selectedBucketIds.toSet(), chosen)
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): AlbumViewHolder {
        val view = LayoutInflater.from(parent.context).inflate(R.layout.item_album, parent, false)
        return AlbumViewHolder(view)
    }

    override fun onBindViewHolder(holder: AlbumViewHolder, position: Int) {
        val album = items[position]
        val isChecked = if (album.bucketId == null) {
            allPhotosSelected
        } else {
            !allPhotosSelected && album.bucketId in selectedBucketIds
        }
        holder.bind(album, isChecked)
    }

    override fun getItemCount(): Int = items.size

    inner class AlbumViewHolder(itemView: View) : RecyclerView.ViewHolder(itemView) {
        private val card: MaterialCardView = itemView.findViewById(R.id.card_album)
        private val cover: ImageView = itemView.findViewById(R.id.iv_album_cover)
        private val name: TextView = itemView.findViewById(R.id.tv_album_name)
        private val count: TextView = itemView.findViewById(R.id.tv_album_count)
        private val checkBox: CheckBox = itemView.findViewById(R.id.cb_album_selected)

        fun bind(album: PhotoAlbum, isSelected: Boolean) {
            name.text = album.name
            count.text = if (album.count == 1) "1 foto" else "${album.count} fotos"
            checkBox.isChecked = isSelected

            val strokeColor = if (isSelected) {
                ContextCompat.getColor(itemView.context, R.color.brand_primary)
            } else {
                0x22808080
            }
            card.strokeColor = strokeColor

            val mediaId = album.coverMediaId
            cover.tag = mediaId
            val cached = thumbCache.get(mediaId)
            if (cached != null && !cached.isRecycled) {
                cover.setImageBitmap(cached)
            } else {
                cover.setImageDrawable(null)
                val ctx = itemView.context.applicationContext
                if (!thumbExecutor.isShutdown) {
                    thumbExecutor.execute {
                        val bmp = ImageUtils.loadThumbnail(ctx, mediaId, 160)
                        if (bmp != null) {
                            thumbCache.put(mediaId, bmp)
                            mainHandler.post {
                                if (cover.tag == mediaId) {
                                    cover.setImageBitmap(bmp)
                                }
                            }
                        }
                    }
                }
            }

            card.setOnClickListener {
                val bId = album.bucketId
                if (bId == null) {
                    // Tocar "Todas las fotos" selecciona el catálogo completo
                    allPhotosSelected = true
                    selectedBucketIds.clear()
                } else {
                    if (allPhotosSelected) {
                        allPhotosSelected = false
                        selectedBucketIds.clear()
                        selectedBucketIds.add(bId)
                    } else {
                        if (bId in selectedBucketIds) {
                            selectedBucketIds.remove(bId)
                            if (selectedBucketIds.isEmpty()) {
                                allPhotosSelected = true
                            }
                        } else {
                            selectedBucketIds.add(bId)
                        }
                    }
                }
                notifyDataSetChanged()
                dispatchSelection()
            }
        }
    }
}
