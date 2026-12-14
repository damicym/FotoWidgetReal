package com.damian.fotowidget

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.util.SizeF
import android.util.TypedValue
import android.view.View
import android.widget.RemoteViews
import java.util.concurrent.Executors
import kotlin.math.roundToInt

open class PhotoWidgetProvider : AppWidgetProvider() {

    override fun onReceive(context: Context, intent: Intent) {
        super.onReceive(context, intent)
        when (intent.action) {
            ACTION_ROTATE_PHOTO -> {
                val appWidgetId = intent.getIntExtra(
                    AppWidgetManager.EXTRA_APPWIDGET_ID,
                    AppWidgetManager.INVALID_APPWIDGET_ID
                )
                if (appWidgetId != AppWidgetManager.INVALID_APPWIDGET_ID) {
                    val appCtx = context.applicationContext
                    val pendingResult = goAsync()
                    executor.execute {
                        try {
                            handleScheduledRotation(appCtx, appWidgetId)
                        } finally {
                            pendingResult.finish()
                        }
                    }
                }
            }
            ACTION_REFRESH_NOW -> {
                val appWidgetId = intent.getIntExtra(
                    AppWidgetManager.EXTRA_APPWIDGET_ID,
                    AppWidgetManager.INVALID_APPWIDGET_ID
                )
                if (appWidgetId != AppWidgetManager.INVALID_APPWIDGET_ID) {
                    val appCtx = context.applicationContext
                    val pendingResult = goAsync()
                    executor.execute {
                        try {
                            WidgetPrefs.setPreUpdatedWhileLocked(appCtx, appWidgetId, false)
                            updateWidgetSync(appCtx, appWidgetId, pickNewPhoto = true)
                            WidgetScheduler.scheduleNext(appCtx, appWidgetId, isFreshReset = true)
                        } finally {
                            pendingResult.finish()
                        }
                    }
                }
            }
        }
    }

    override fun onUpdate(
        context: Context,
        appWidgetManager: AppWidgetManager,
        appWidgetIds: IntArray
    ) {
        val appCtx = context.applicationContext
        val pendingResult = goAsync()
        executor.execute {
            try {
                val interactive = FotoWidgetApp.isScreenInteractive(appCtx)
                val locked = FotoWidgetApp.isKeyguardLocked(appCtx)
                val now = System.currentTimeMillis()

                for (widgetId in appWidgetIds) {
                    if (!WidgetPrefs.isConfigured(appCtx, widgetId)) {
                        showPlaceholder(
                            appCtx,
                            appWidgetManager,
                            widgetId,
                            appCtx.getString(R.string.widget_placeholder_tap)
                        )
                        continue
                    }

                    val config = WidgetPrefs.getConfig(appCtx, widgetId)
                    val hasNoPhotoYet = config.currentMediaId <= 0L

                    // Si la pantalla está apagada y ya tiene una foto cargada, no rotamos en oscuro
                    if (!interactive && !hasNoPhotoYet) {
                        continue
                    }

                    val isOverdue = when {
                        hasNoPhotoYet -> true
                        config.intervalMinutes <= 0 -> false
                        config.nextScheduledMillis > 0L -> now >= config.nextScheduledMillis
                        else -> (now - config.lastUpdatedMillis) >= config.intervalMinutes * 60_000L
                    }

                    if (locked && !hasNoPhotoYet) {
                        // Pantalla encendida pero aún en pantalla de bloqueo: pre-actualizar solo 1 vez si estaba vencido
                        if (isOverdue && !WidgetPrefs.isPreUpdatedWhileLocked(appCtx, widgetId)) {
                            WidgetPrefs.setPreUpdatedWhileLocked(appCtx, widgetId, true)
                            updateWidgetSync(appCtx, widgetId, pickNewPhoto = true)
                            WidgetScheduler.scheduleNext(appCtx, widgetId, isFreshReset = false)
                        }
                    } else {
                        if (!locked) {
                            WidgetPrefs.setPreUpdatedWhileLocked(appCtx, widgetId, false)
                        }
                        updateWidgetSync(appCtx, widgetId, pickNewPhoto = isOverdue)
                        if (isOverdue || config.nextScheduledMillis <= now) {
                            WidgetScheduler.scheduleNext(appCtx, widgetId, isFreshReset = false)
                        }
                    }
                }
            } finally {
                pendingResult.finish()
            }
        }
    }

    override fun onAppWidgetOptionsChanged(
        context: Context,
        appWidgetManager: AppWidgetManager,
        appWidgetId: Int,
        newOptions: Bundle
    ) {
        super.onAppWidgetOptionsChanged(context, appWidgetManager, appWidgetId, newOptions)
        val pendingResult = goAsync()
        executor.execute {
            try {
                if (WidgetPrefs.isConfigured(context, appWidgetId)) {
                    updateWidgetSync(context.applicationContext, appWidgetId, pickNewPhoto = false)
                }
            } finally {
                pendingResult.finish()
            }
        }
    }

    override fun onDeleted(context: Context, appWidgetIds: IntArray) {
        super.onDeleted(context, appWidgetIds)
        for (widgetId in appWidgetIds) {
            WidgetScheduler.cancel(context, widgetId)
            WidgetPrefs.deleteConfig(context, widgetId)
        }
    }

    override fun onDisabled(context: Context) {
        super.onDisabled(context)
        // onDeleted ya cancela la alarma de cada widget eliminado (hay varios tamaños de widget)
    }

    companion object {
        const val ACTION_ROTATE_PHOTO = "com.damian.fotowidget.ACTION_ROTATE_PHOTO"
        const val ACTION_REFRESH_NOW = "com.damian.fotowidget.ACTION_REFRESH_NOW"

        private val executor = Executors.newSingleThreadExecutor()

        /**
         * Maneja la alarma programada respetando el ahorro en bloqueo:
         * - Pantalla apagada -> 0 trabajo (queda vencido para actualizarse al encender pantalla).
         * - Pantalla de bloqueo -> pre-actualiza como máximo 1 vez para que al desbloquear ya esté listo,
         *   sin seguir rotando mientras siga bloqueado.
         * - Desbloqueado -> rota normalmente.
         */
        private fun handleScheduledRotation(context: Context, appWidgetId: Int) {
            if (!WidgetPrefs.isConfigured(context, appWidgetId)) return

            val interactive = FotoWidgetApp.isScreenInteractive(context)
            if (!interactive) {
                WidgetScheduler.scheduleDeferredWhileLocked(context, appWidgetId)
                return
            }

            val locked = FotoWidgetApp.isKeyguardLocked(context)
            if (locked) {
                if (!WidgetPrefs.isPreUpdatedWhileLocked(context, appWidgetId)) {
                    WidgetPrefs.setPreUpdatedWhileLocked(context, appWidgetId, true)
                    updateWidgetSync(context, appWidgetId, pickNewPhoto = true)
                    WidgetScheduler.scheduleNext(context, appWidgetId, isFreshReset = false)
                } else {
                    WidgetScheduler.scheduleDeferredWhileLocked(context, appWidgetId)
                }
                return
            }

            WidgetPrefs.setPreUpdatedWhileLocked(context, appWidgetId, false)
            updateWidgetSync(context, appWidgetId, pickNewPhoto = true)
            WidgetScheduler.scheduleNext(context, appWidgetId, isFreshReset = false)
        }

        /**
         * Llamado instantáneamente en ACTION_SCREEN_ON (mientras el usuario está desbloqueando):
         * pre-actualiza cualquier widget cuyo tiempo haya vencido durante el bloqueo, para que
         * al abrirse la pantalla de inicio la foto nueva ya esté ahí sin retraso perceptible.
         */
        fun onScreenTurnedOn(context: Context) {
            executor.execute {
                val ids = WidgetIds.all(context)
                if (ids.isEmpty()) return@execute

                val locked = FotoWidgetApp.isKeyguardLocked(context)
                val now = System.currentTimeMillis()

                for (widgetId in ids) {
                    if (!WidgetPrefs.isConfigured(context, widgetId)) continue
                    val cfg = WidgetPrefs.getConfig(context, widgetId)
                    if (cfg.intervalMinutes <= 0) continue

                    val isOverdue = cfg.currentMediaId <= 0L ||
                        (cfg.nextScheduledMillis > 0L && now >= cfg.nextScheduledMillis) ||
                        (cfg.nextScheduledMillis <= 0L && (now - cfg.lastUpdatedMillis) >= cfg.intervalMinutes * 60_000L)

                    if (!isOverdue) continue

                    if (locked) {
                        if (!WidgetPrefs.isPreUpdatedWhileLocked(context, widgetId)) {
                            WidgetPrefs.setPreUpdatedWhileLocked(context, widgetId, true)
                            updateWidgetSync(context, widgetId, pickNewPhoto = true)
                            WidgetScheduler.scheduleNext(context, widgetId, isFreshReset = false)
                        }
                    } else {
                        WidgetPrefs.setPreUpdatedWhileLocked(context, widgetId, false)
                        updateWidgetSync(context, widgetId, pickNewPhoto = true)
                        WidgetScheduler.scheduleNext(context, widgetId, isFreshReset = false)
                    }
                }
            }
        }

        /**
         * Llamado en ACTION_USER_PRESENT (celular desbloqueado):
         * limpia el flag de pre-actualización y actualiza cualquier widget que haya vencido mientras
         * el usuario miraba la pantalla de bloqueo.
         */
        fun onDeviceUnlocked(context: Context) {
            executor.execute {
                val ids = WidgetIds.all(context)
                if (ids.isEmpty()) return@execute

                WidgetPrefs.clearAllPreUpdatedFlags(context, ids)
                val now = System.currentTimeMillis()

                for (widgetId in ids) {
                    if (!WidgetPrefs.isConfigured(context, widgetId)) continue
                    val cfg = WidgetPrefs.getConfig(context, widgetId)
                    if (cfg.intervalMinutes <= 0) continue

                    val isOverdue = cfg.currentMediaId <= 0L ||
                        (cfg.nextScheduledMillis > 0L && now >= cfg.nextScheduledMillis) ||
                        (cfg.nextScheduledMillis <= 0L && (now - cfg.lastUpdatedMillis) >= cfg.intervalMinutes * 60_000L)

                    if (isOverdue) {
                        updateWidgetSync(context, widgetId, pickNewPhoto = true)
                        WidgetScheduler.scheduleNext(context, widgetId, isFreshReset = false)
                    }
                }
            }
        }

        /**
         * Llamado en ACTION_TIME_TICK (exactamente en el segundo :00 de cada minuto con pantalla activa):
         * verifica en memoria si algún widget ya cumplió su horario programado y lo rota puntualmente.
         */
        fun onMinuteTick(context: Context) {
            if (!FotoWidgetApp.isScreenInteractive(context) || FotoWidgetApp.isKeyguardLocked(context)) {
                return
            }
            val ids = WidgetIds.all(context)
            if (ids.isEmpty()) return

            val now = System.currentTimeMillis()
            val dueIds = ids.filter { widgetId ->
                if (!WidgetPrefs.isConfigured(context, widgetId)) return@filter false
                val cfg = WidgetPrefs.getConfig(context, widgetId)
                cfg.intervalMinutes > 0 && (
                    cfg.currentMediaId <= 0L ||
                        (cfg.nextScheduledMillis > 0L && now + 1200L >= cfg.nextScheduledMillis) ||
                        (cfg.nextScheduledMillis <= 0L && (now - cfg.lastUpdatedMillis) >= cfg.intervalMinutes * 60_000L)
                    )
            }
            if (dueIds.isEmpty()) return

            executor.execute {
                for (widgetId in dueIds) {
                    WidgetPrefs.setPreUpdatedWhileLocked(context, widgetId, false)
                    updateWidgetSync(context, widgetId, pickNewPhoto = true)
                    WidgetScheduler.scheduleNext(context, widgetId, isFreshReset = false)
                }
            }
        }

        fun triggerUpdateAsync(
            context: Context,
            appWidgetId: Int,
            pickNewPhoto: Boolean,
            isFreshReset: Boolean = true,
            reschedule: Boolean = true
        ) {
            val appCtx = context.applicationContext
            executor.execute {
                WidgetPrefs.setPreUpdatedWhileLocked(appCtx, appWidgetId, false)
                updateWidgetSync(appCtx, appWidgetId, pickNewPhoto)
                if (reschedule) {
                    WidgetScheduler.scheduleNext(appCtx, appWidgetId, isFreshReset = isFreshReset)
                }
            }
        }

        fun setSpecificPhotoAsync(context: Context, appWidgetId: Int, mediaId: Long) {
            val appCtx = context.applicationContext
            executor.execute {
                val item = AlbumRepository.getPhotoItemById(appCtx, mediaId) ?: return@execute
                WidgetPrefs.setPreUpdatedWhileLocked(appCtx, appWidgetId, false)
                WidgetPrefs.saveCurrentPhoto(appCtx, appWidgetId, item.mediaId, item.mimeType)
                updateWidgetSync(appCtx, appWidgetId, pickNewPhoto = false)
                WidgetScheduler.scheduleNext(appCtx, appWidgetId, isFreshReset = true)
            }
        }

        fun updateWidgetSync(context: Context, appWidgetId: Int, pickNewPhoto: Boolean) {
            val appWidgetManager = AppWidgetManager.getInstance(context)
            if (!WidgetPrefs.isConfigured(context, appWidgetId)) {
                showPlaceholder(
                    context,
                    appWidgetManager,
                    appWidgetId,
                    context.getString(R.string.widget_placeholder_tap)
                )
                return
            }

            if (!AlbumRepository.hasPhotoPermission(context)) {
                showPlaceholder(
                    context,
                    appWidgetManager,
                    appWidgetId,
                    context.getString(R.string.widget_no_permission)
                )
                return
            }

            val config = WidgetPrefs.getConfig(context, appWidgetId)

            var mediaId = config.currentMediaId
            var mimeType = config.currentMimeType
            var pickedFresh = false

            val currentStillAllowed = mediaId > 0L &&
                mediaId !in config.excludedMediaIds &&
                AlbumRepository.photoExists(context, mediaId)

            if (pickNewPhoto || !currentStillAllowed) {
                val chosen = AlbumRepository.pickRandomPhoto(
                    context = context,
                    allPhotos = config.allPhotos,
                    bucketIds = config.bucketIds,
                    excludedIds = config.excludedMediaIds,
                    currentMediaId = config.currentMediaId,
                    recentIds = WidgetPrefs.getRecentIds(context, appWidgetId)
                )
                if (chosen == null) {
                    showPlaceholder(
                        context,
                        appWidgetManager,
                        appWidgetId,
                        context.getString(R.string.widget_no_photos)
                    )
                    return
                }
                mediaId = chosen.mediaId
                mimeType = chosen.mimeType
                pickedFresh = true
            }

            val (widthPx, heightPx) = getWidgetSizePx(context, appWidgetManager, appWidgetId)
            val cornerRadiusPx = TypedValue.applyDimension(
                TypedValue.COMPLEX_UNIT_DIP,
                config.cornerRadiusDp.toFloat(),
                context.resources.displayMetrics
            )
            val photoDateMillis = if (config.filterMode.hasPolaroid) {
                AlbumRepository.getPhotoDateMillis(context, mediaId)
            } else {
                0L
            }

            var bitmap = ImageUtils.loadWidgetBitmap(
                context = context,
                mediaId = mediaId,
                targetWidthPx = widthPx,
                targetHeightPx = heightPx,
                cornerRadiusPx = cornerRadiusPx,
                fitCenter = config.fitCenter,
                filterMode = config.filterMode,
                photoDateMillis = photoDateMillis,
                aspectRatio = config.aspectMode.ratio,
                safetyScale = 1f
            )

            if (bitmap == null) {
                showPlaceholder(
                    context,
                    appWidgetManager,
                    appWidgetId,
                    context.getString(R.string.widget_no_photos)
                )
                return
            }

            val clickPendingIntent = buildOpenGalleryPendingIntent(context, appWidgetId, mediaId, mimeType)

            val updatedOk = tryPushRemoteViews(context, appWidgetManager, appWidgetId, bitmap, clickPendingIntent)
            if (!updatedOk) {
                bitmap.recycle()
                bitmap = ImageUtils.loadWidgetBitmap(
                    context = context,
                    mediaId = mediaId,
                    targetWidthPx = widthPx,
                    targetHeightPx = heightPx,
                    cornerRadiusPx = cornerRadiusPx,
                    fitCenter = config.fitCenter,
                    filterMode = config.filterMode,
                    photoDateMillis = photoDateMillis,
                    aspectRatio = config.aspectMode.ratio,
                    safetyScale = 0.6f
                ) ?: return
                if (!tryPushRemoteViews(context, appWidgetManager, appWidgetId, bitmap, clickPendingIntent)) {
                    return
                }
            }

            if (pickedFresh || config.currentMediaId != mediaId) {
                WidgetPrefs.saveCurrentPhoto(context, appWidgetId, mediaId, mimeType)
            }
        }

        private fun tryPushRemoteViews(
            context: Context,
            appWidgetManager: AppWidgetManager,
            appWidgetId: Int,
            bitmap: android.graphics.Bitmap,
            clickPendingIntent: PendingIntent
        ): Boolean {
            return try {
                val views = RemoteViews(context.packageName, R.layout.widget_photo)
                views.setViewVisibility(R.id.widget_empty_container, View.GONE)
                views.setViewVisibility(R.id.widget_image, View.VISIBLE)
                views.setImageViewBitmap(R.id.widget_image, bitmap)
                views.setOnClickPendingIntent(R.id.widget_root, clickPendingIntent)
                appWidgetManager.updateAppWidget(appWidgetId, views)
                true
            } catch (_: RuntimeException) {
                false
            }
        }

        private fun buildOpenGalleryPendingIntent(
            context: Context,
            appWidgetId: Int,
            mediaId: Long,
            mimeType: String
        ): PendingIntent {
            val openIntent = Intent(context, OpenGalleryActivity::class.java).apply {
                data = Uri.parse("fotowidget://open/$appWidgetId/$mediaId")
                putExtra(OpenGalleryActivity.EXTRA_WIDGET_ID, appWidgetId)
                putExtra(OpenGalleryActivity.EXTRA_MEDIA_ID, mediaId)
                putExtra(OpenGalleryActivity.EXTRA_MIME_TYPE, mimeType)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            }
            return PendingIntent.getActivity(
                context,
                10_000 + appWidgetId,
                openIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
        }

        private fun showPlaceholder(
            context: Context,
            appWidgetManager: AppWidgetManager,
            appWidgetId: Int,
            message: String
        ) {
            val views = RemoteViews(context.packageName, R.layout.widget_photo)
            views.setViewVisibility(R.id.widget_image, View.GONE)
            views.setViewVisibility(R.id.widget_empty_container, View.VISIBLE)
            views.setTextViewText(R.id.widget_empty_text, message)

            val configIntent = Intent(context, WidgetConfigActivity::class.java).apply {
                data = Uri.parse("fotowidget://config/$appWidgetId")
                putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, appWidgetId)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            }
            val pendingIntent = PendingIntent.getActivity(
                context,
                20_000 + appWidgetId,
                configIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            views.setOnClickPendingIntent(R.id.widget_root, pendingIntent)

            appWidgetManager.updateAppWidget(appWidgetId, views)
        }

        fun getWidgetSizePx(
            context: Context,
            appWidgetManager: AppWidgetManager,
            appWidgetId: Int
        ): Pair<Int, Int> {
            val options = appWidgetManager.getAppWidgetOptions(appWidgetId)
            val density = context.resources.displayMetrics.density

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val sizes: ArrayList<SizeF>? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    options.getParcelableArrayList(AppWidgetManager.OPTION_APPWIDGET_SIZES, SizeF::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    options.getParcelableArrayList(AppWidgetManager.OPTION_APPWIDGET_SIZES)
                }
                if (!sizes.isNullOrEmpty()) {
                    val portraitSize = sizes.minByOrNull { it.width } ?: sizes.first()
                    if (portraitSize.width > 0f && portraitSize.height > 0f) {
                        val wPx = (portraitSize.width * density).roundToInt().coerceAtLeast(140)
                        val hPx = (portraitSize.height * density).roundToInt().coerceAtLeast(140)
                        return Pair(wPx, hPx)
                    }
                }
            }

            val minW = options.getInt(AppWidgetManager.OPTION_APPWIDGET_MIN_WIDTH, 180)
            val maxW = options.getInt(AppWidgetManager.OPTION_APPWIDGET_MAX_WIDTH, minW)
            val minH = options.getInt(AppWidgetManager.OPTION_APPWIDGET_MIN_HEIGHT, 180)
            val maxH = options.getInt(AppWidgetManager.OPTION_APPWIDGET_MAX_HEIGHT, minH)

            val widthDp = if (minW > 0) minW else maxW.coerceAtLeast(160)
            val heightDp = if (maxH > 0) maxH else minH.coerceAtLeast(160)

            val widthPx = (widthDp * density).roundToInt().coerceAtLeast(140)
            val heightPx = (heightDp * density).roundToInt().coerceAtLeast(140)
            return Pair(widthPx, heightPx)
        }
    }
}
