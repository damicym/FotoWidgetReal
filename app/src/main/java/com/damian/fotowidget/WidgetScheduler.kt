package com.damian.fotowidget

import android.app.AlarmManager
import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import java.util.concurrent.ConcurrentHashMap

object WidgetScheduler {

    private val mainHandler = Handler(Looper.getMainLooper())
    private val liveRunnables = ConcurrentHashMap<Int, Runnable>()

    /**
     * Calcula y programa la próxima rotación del widget.
     * @param isInitialSetup true únicamente en la primera inicialización o cambio manual explícito,
     *   para que el margen extra de adaptación a múltiplos del reloj se aplique solo esa primera vez.
     */
    fun scheduleNext(
        context: Context,
        appWidgetId: Int,
        isInitialSetup: Boolean = false,
        alarmKindOverride: RotationEngine.AlarmKind? = null
    ) {
        val config = WidgetPrefs.getConfig(context, appWidgetId)
        cancelInternal(context, appWidgetId, clearSavedTimestamp = false)

        if (!WidgetPrefs.isConfigured(context, appWidgetId) || config.intervalMinutes <= 0) {
            WidgetPrefs.saveNextScheduled(context, appWidgetId, 0L)
            return
        }

        val now = System.currentTimeMillis()
        val triggerAt = RotationEngine.computeNextTriggerMillis(
            nowMillis = now,
            intervalMinutes = config.intervalMinutes,
            alignToClock = config.alignToClock,
            isInitialSetup = isInitialSetup
        )

        val lockedOrOff = !FotoWidgetApp.isScreenInteractive(context) || FotoWidgetApp.isKeyguardLocked(context)
        val kind = alarmKindOverride ?: if (lockedOrOff && WidgetPrefs.isPreUpdatedWhileLocked(context, appWidgetId)) {
            RotationEngine.AlarmKind.NON_WAKEUP
        } else {
            RotationEngine.AlarmKind.WAKEUP_EXACT
        }

        armExactTrigger(context, appWidgetId, triggerAt, kind)
    }

    /**
     * Arma exactamente el horario e intensidad de alarma indicados por [RotationEngine],
     * más un timer directo en memoria (`Handler`) cuando la pantalla está activa para que
     * el cambio ocurra en el segundo :00.000 exacto sin latencia de cola de broadcasts.
     */
    fun armExactTrigger(
        context: Context,
        appWidgetId: Int,
        triggerAtMillis: Long,
        kind: RotationEngine.AlarmKind
    ) {
        cancelInternal(context, appWidgetId, clearSavedTimestamp = false)
        if (kind == RotationEngine.AlarmKind.NONE || triggerAtMillis <= 0L) {
            WidgetPrefs.saveNextScheduled(context, appWidgetId, 0L)
            return
        }

        WidgetPrefs.saveNextScheduled(context, appWidgetId, triggerAtMillis)

        val alarmManager = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        val pi = buildPendingIntent(context, appWidgetId)
        val canExact = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            alarmManager.canScheduleExactAlarms()
        } else {
            true
        }

        val alarmType = when (kind) {
            RotationEngine.AlarmKind.WAKEUP_EXACT -> AlarmManager.RTC_WAKEUP
            RotationEngine.AlarmKind.NON_WAKEUP -> AlarmManager.RTC
            RotationEngine.AlarmKind.NONE -> return
        }

        try {
            if (canExact) {
                if (kind == RotationEngine.AlarmKind.WAKEUP_EXACT) {
                    alarmManager.setExactAndAllowWhileIdle(alarmType, triggerAtMillis, pi)
                } else {
                    // RTC sin _WAKEUP: 0% consumo durante horas de bloqueo; se entrega al encender pantalla
                    alarmManager.setExact(AlarmManager.RTC, triggerAtMillis, pi)
                }
            } else {
                if (kind == RotationEngine.AlarmKind.WAKEUP_EXACT) {
                    alarmManager.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAtMillis, pi)
                } else {
                    alarmManager.set(AlarmManager.RTC, triggerAtMillis, pi)
                }
            }
        } catch (_: SecurityException) {
            alarmManager.set(alarmType, triggerAtMillis, pi)
        }

        // Timer directo en vivo para precisión instantánea mientras el usuario está viendo la pantalla
        if (kind == RotationEngine.AlarmKind.WAKEUP_EXACT && FotoWidgetApp.isScreenInteractive(context)) {
            val appCtx = context.applicationContext
            val delayMs = (triggerAtMillis - System.currentTimeMillis()).coerceAtLeast(50L)
            val runnable = Runnable {
                liveRunnables.remove(appWidgetId)
                PhotoWidgetProvider.onLiveTimerFired(appCtx, appWidgetId)
            }
            liveRunnables[appWidgetId] = runnable
            mainHandler.postDelayed(runnable, delayMs)
        }
    }

    fun clearLiveTimers() {
        for ((_, runnable) in liveRunnables) {
            mainHandler.removeCallbacks(runnable)
        }
        liveRunnables.clear()
    }

    fun cancel(context: Context, appWidgetId: Int, clearSavedTimestamp: Boolean = true) {
        cancelInternal(context, appWidgetId, clearSavedTimestamp)
    }

    private fun cancelInternal(context: Context, appWidgetId: Int, clearSavedTimestamp: Boolean) {
        liveRunnables.remove(appWidgetId)?.let { mainHandler.removeCallbacks(it) }
        val alarmManager = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        val pi = buildPendingIntent(context, appWidgetId)
        alarmManager.cancel(pi)
        pi.cancel()
        if (clearSavedTimestamp) {
            WidgetPrefs.saveNextScheduled(context, appWidgetId, 0L)
        }
    }

    fun rescheduleAll(context: Context) {
        val ids = WidgetIds.all(context)
        val now = System.currentTimeMillis()
        ids.forEach { id ->
            if (!WidgetPrefs.isConfigured(context, id)) return@forEach
            val cfg = WidgetPrefs.getConfig(context, id)
            if (cfg.intervalMinutes <= 0) {
                cancelInternal(context, id, clearSavedTimestamp = true)
                return@forEach
            }
            // Si ya tenía un horario futuro válido, re-armarlo sin empujarlo hacia adelante
            if (cfg.nextScheduledMillis > now + 2_000L) {
                val lockedOrOff = !FotoWidgetApp.isScreenInteractive(context) || FotoWidgetApp.isKeyguardLocked(context)
                val kind = if (lockedOrOff && WidgetPrefs.isPreUpdatedWhileLocked(context, id)) {
                    RotationEngine.AlarmKind.NON_WAKEUP
                } else {
                    RotationEngine.AlarmKind.WAKEUP_EXACT
                }
                armExactTrigger(context, id, cfg.nextScheduledMillis, kind)
            } else {
                scheduleNext(context, id, isInitialSetup = false)
            }
        }
    }

    private fun buildPendingIntent(context: Context, appWidgetId: Int): PendingIntent {
        val intent = Intent(context, PhotoWidgetProvider::class.java).apply {
            action = PhotoWidgetProvider.ACTION_ROTATE_PHOTO
            data = Uri.parse("fotowidget://rotate/$appWidgetId")
            putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, appWidgetId)
        }
        return PendingIntent.getBroadcast(
            context,
            appWidgetId,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }
}
