package com.damian.fotowidget

import android.app.AlarmManager
import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import java.time.Instant
import java.time.ZoneId

object WidgetScheduler {

    /**
     * Programa la próxima rotación usando AlarmManager.RTC (sin despertar la CPU si el celular
     * duerme con pantalla apagada) y sin requerir permisos restringidos de sistema.
     */
    fun scheduleNext(context: Context, appWidgetId: Int, isFreshReset: Boolean = false) {
        val config = WidgetPrefs.getConfig(context, appWidgetId)
        cancel(context, appWidgetId, clearSavedTimestamp = false)

        if (!WidgetPrefs.isConfigured(context, appWidgetId) || config.intervalMinutes <= 0) {
            WidgetPrefs.saveNextScheduled(context, appWidgetId, 0L)
            return
        }

        val now = System.currentTimeMillis()
        val triggerAt = computeNextTriggerMillis(
            nowMillis = now,
            intervalMinutes = config.intervalMinutes,
            alignToClock = config.alignToClock,
            isFreshReset = isFreshReset
        )

        WidgetPrefs.saveNextScheduled(context, appWidgetId, triggerAt)
        setNonWakeupAlarm(context, appWidgetId, triggerAt)
    }

    fun scheduleDeferredWhileLocked(context: Context, appWidgetId: Int) {
        val config = WidgetPrefs.getConfig(context, appWidgetId)
        if (!WidgetPrefs.isConfigured(context, appWidgetId) || config.intervalMinutes <= 0) return
        val fallbackTrigger = System.currentTimeMillis() + config.intervalMinutes.coerceAtLeast(1) * 60_000L
        setNonWakeupAlarm(context, appWidgetId, fallbackTrigger)
    }

    private fun setNonWakeupAlarm(context: Context, appWidgetId: Int, triggerAt: Long) {
        val alarmManager = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        val pi = buildPendingIntent(context, appWidgetId)

        try {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) {
                alarmManager.setExact(AlarmManager.RTC, triggerAt, pi)
            } else {
                // En Android 12+ setWindow no requiere SCHEDULE_EXACT_ALARM (que dispara alertas de Play Protect)
                // y se complementa con ACTION_TIME_TICK exacto en :00 mientras la pantalla está encendida.
                alarmManager.setWindow(AlarmManager.RTC, triggerAt, 15_000L, pi)
            }
        } catch (_: Exception) {
            alarmManager.set(AlarmManager.RTC, triggerAt, pi)
        }
    }

    fun computeNextTriggerMillis(
        nowMillis: Long,
        intervalMinutes: Int,
        alignToClock: Boolean,
        isFreshReset: Boolean
    ): Long {
        val intervalMs = intervalMinutes.coerceAtLeast(1) * 60_000L
        if (!alignToClock) {
            return nowMillis + intervalMs
        }

        val zone = ZoneId.systemDefault()
        val nowZdt = Instant.ofEpochMilli(nowMillis).atZone(zone)
        val startOfDayMillis = nowZdt.toLocalDate().atStartOfDay(zone).toInstant().toEpochMilli()

        val elapsedToday = (nowMillis - startOfDayMillis).coerceAtLeast(0L)
        var nextTrigger = startOfDayMillis + ((elapsedToday / intervalMs) + 1L) * intervalMs

        val minLeadMs = if (isFreshReset) {
            minOf(intervalMs / 3L, 5 * 60_000L).coerceAtLeast(15_000L)
        } else {
            15_000L
        }

        if (nextTrigger - nowMillis < minLeadMs) {
            nextTrigger += intervalMs
        }

        return nextTrigger
    }

    fun cancel(context: Context, appWidgetId: Int, clearSavedTimestamp: Boolean = true) {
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
        ids.forEach { id ->
            if (WidgetPrefs.isConfigured(context, id)) {
                scheduleNext(context, id, isFreshReset = false)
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
