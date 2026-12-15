package com.damian.fotowidget

import android.appwidget.AppWidgetManager
import android.os.Bundle
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity

class OpenGalleryActivity : AppCompatActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val widgetId = intent.getIntExtra(EXTRA_WIDGET_ID, AppWidgetManager.INVALID_APPWIDGET_ID)
        var mediaId = intent.getLongExtra(EXTRA_MEDIA_ID, -1L)
        val cfg = if (widgetId != AppWidgetManager.INVALID_APPWIDGET_ID) {
            WidgetPrefs.getConfig(this, widgetId)
        } else {
            null
        }

        if (mediaId <= 0L && cfg != null && cfg.currentMediaId > 0L) {
            mediaId = cfg.currentMediaId
        }

        val photoItem = AlbumRepository.getPhotoItemById(this, mediaId)
        if (photoItem == null) {
            Toast.makeText(this, "La foto ya no existe, cargando otra...", Toast.LENGTH_SHORT).show()
            if (widgetId != AppWidgetManager.INVALID_APPWIDGET_ID) {
                PhotoWidgetProvider.triggerUpdateAsync(this, widgetId, pickNewPhoto = true)
            }
            finish()
            return
        }

        val preferredGallery = cfg?.galleryPackage ?: WidgetPrefs.getLastGalleryPackage(this)
        val opened = GalleryHelper.openPhotoInGallery(
            context = this,
            mediaId = photoItem.mediaId,
            mimeType = photoItem.mimeType,
            preferredPackage = preferredGallery,
            appWidgetId = widgetId,
            fromWidget = true
        )

        if (!opened) {
            Toast.makeText(this, "No se pudo abrir la foto", Toast.LENGTH_SHORT).show()
        }

        PhotoWidgetProvider.ensureScheduleAliveOnTapAsync(applicationContext, widgetId)
        finish()
    }

    companion object {
        const val EXTRA_WIDGET_ID = "extra_widget_id"
        const val EXTRA_MEDIA_ID = "extra_media_id"
        const val EXTRA_MIME_TYPE = "extra_mime_type"
    }
}
