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
                            WidgetScheduler.scheduleNext(appCtx, appWidgetId, isInitialSetup = true)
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
                    val state = buildRotationState(appCtx, widgetId, config)
                    val lockedOrOff = !interactive || locked

                    val plan = if (!lockedOrOff) {
                        RotationEngine.onDeviceUnlocked(state, now)
                    } else {
                        RotationEngine.onScheduledTrigger(state, now, isLockedOrScreenOff = true)
                    }

                    WidgetPrefs.setPreUpdatedWhileLocked(appCtx, widgetId, plan.newPreUpdatedWhileLocked)
                    updateWidgetSync(appCtx, widgetId, pickNewPhoto = plan.shouldRotatePhoto)
                    if (config.intervalMinutes > 0) {
                        WidgetScheduler.armExactTrigger(appCtx, widgetId, plan.nextTriggerMillis, plan.alarmKind)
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

        private fun buildRotationState(
            context: Context,
            widgetId: Int,
            cfg: WidgetConfig = WidgetPrefs.getConfig(context, widgetId)
        ): RotationEngine.State {
            return RotationEngine.State(
                intervalMinutes = cfg.intervalMinutes,
                alignToClock = cfg.alignToClock,
                hasPhoto = cfg.currentMediaId > 0L,
                lastUpdatedMillis = cfg.lastUpdatedMillis,
                nextScheduledMillis = cfg.nextScheduledMillis,
                preUpdatedWhileLocked = WidgetPrefs.isPreUpdatedWhileLocked(context, widgetId)
            )
        }

        private fun applyRotationPlan(context: Context, widgetId: Int, plan: RotationEngine.ActionPlan) {
            WidgetPrefs.setPreUpdatedWhileLocked(context, widgetId, plan.newPreUpdatedWhileLocked)
            if (plan.shouldRotatePhoto) {
                updateWidgetSync(context, widgetId, pickNewPhoto = true)
            }
            if (plan.alarmKind != RotationEngine.AlarmKind.NONE && plan.nextTriggerMillis > 0L) {
                WidgetScheduler.armExactTrigger(context, widgetId, plan.nextTriggerMillis, plan.alarmKind)
            }
        }

        private fun handleScheduledRotation(context: Context, appWidgetId: Int) {
            if (!WidgetPrefs.isConfigured(context, appWidgetId)) return
            val lockedOrOff = !FotoWidgetApp.isScreenInteractive(context) || FotoWidgetApp.isKeyguardLocked(context)
            val state = buildRotationState(context, appWidgetId)
            val plan = RotationEngine.onScheduledTrigger(
                state = state,
                nowMillis = System.currentTimeMillis(),
                isLockedOrScreenOff = lockedOrOff
            )
            applyRotationPlan(context, appWidgetId, plan)
        }

        fun onLiveTimerFired(context: Context, appWidgetId: Int) {
            executor.execute {
                handleScheduledRotation(context, appWidgetId)
            }
        }

        fun onScreenTurnedOn(context: Context) {
            executor.execute {
                val ids = WidgetIds.all(context)
                if (ids.isEmpty()) return@execute

                val locked = FotoWidgetApp.isKeyguardLocked(context)
                val now = System.currentTimeMillis()

                for (widgetId in ids) {
                    if (!WidgetPrefs.isConfigured(context, widgetId)) continue
                    val state = buildRotationState(context, widgetId)
                    val plan = if (!locked) {
                        RotationEngine.onDeviceUnlocked(state, now)
                    } else {
                        RotationEngine.onScheduledTrigger(state, now, isLockedOrScreenOff = true)
                    }
                    applyRotationPlan(context, widgetId, plan)
                }
            }
        }

        fun onDeviceUnlocked(context: Context) {
            executor.execute {
                val ids = WidgetIds.all(context)
                if (ids.isEmpty()) return@execute

                val now = System.currentTimeMillis()
                for (widgetId in ids) {
                    if (!WidgetPrefs.isConfigured(context, widgetId)) continue
                    val state = buildRotationState(context, widgetId)
                    val plan = RotationEngine.onDeviceUnlocked(state, now)
                    applyRotationPlan(context, widgetId, plan)
                }
            }
        }

        fun onMinuteTick(context: Context) {
            if (!FotoWidgetApp.isScreenInteractive(context) || FotoWidgetApp.isKeyguardLocked(context)) {
                return
            }
            val ids = WidgetIds.all(context)
            if (ids.isEmpty()) return

            val now = System.currentTimeMillis()
            val needsAttention = ids.any { widgetId ->
                if (!WidgetPrefs.isConfigured(context, widgetId)) return@any false
                val state = buildRotationState(context, widgetId)
                state.preUpdatedWhileLocked || RotationEngine.isDue(state, now, toleranceMs = 1_500L)
            }
            if (!needsAttention) return

            onDeviceUnlocked(context)
        }

        /**
         * Verifica en segundo plano que la alarma del widget siga viva (sin cambiar la foto que el usuario
         * acaba de tocar para abrir).
         */
        fun ensureScheduleAliveOnTapAsync(context: Context, appWidgetId: Int) {
            if (appWidgetId == AppWidgetManager.INVALID_APPWIDGET_ID) return
            val appCtx = context.applicationContext
            executor.execute {
                if (!WidgetPrefs.isConfigured(appCtx, appWidgetId)) return@execute
                val cfg = WidgetPrefs.getConfig(appCtx, appWidgetId)
                if (cfg.intervalMinutes <= 0) return@execute
                WidgetPrefs.setPreUpdatedWhileLocked(appCtx, appWidgetId, false)
                val now = System.currentTimeMillis()
                if (cfg.nextScheduledMillis > now + 2_000L) {
                    WidgetScheduler.armExactTrigger(
                        appCtx,
                        appWidgetId,
                        cfg.nextScheduledMillis,
                        RotationEngine.AlarmKind.WAKEUP_EXACT
                    )
                } else {
                    WidgetScheduler.scheduleNext(appCtx, appWidgetId, isInitialSetup = false)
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
                    WidgetScheduler.scheduleNext(appCtx, appWidgetId, isInitialSetup = isFreshReset)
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
                WidgetScheduler.scheduleNext(appCtx, appWidgetId, isInitialSetup = true)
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
