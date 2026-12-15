package com.damian.fotowidget

import android.app.Application
import android.app.KeyguardManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.PowerManager

class FotoWidgetApp : Application() {

    private val screenReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent?) {
            when (intent?.action) {
                Intent.ACTION_SCREEN_OFF -> {
                    // Al apagar pantalla cancelamos solo los Handlers en RAM; la alarma WAKEUP exacta
                    // queda armada para hacer la única actualización en segundo plano durante el bloqueo.
                    WidgetScheduler.clearLiveTimers()
                }
                Intent.ACTION_SCREEN_ON -> {
                    PhotoWidgetProvider.onScreenTurnedOn(context.applicationContext)
                }
                Intent.ACTION_USER_PRESENT -> {
                    PhotoWidgetProvider.onDeviceUnlocked(context.applicationContext)
                }
                Intent.ACTION_TIME_TICK -> {
                    // Pulso del sistema exacto en el segundo :00 de cada minuto mientras la pantalla está activa,
                    // sin necesidad del permiso restringido SCHEDULE_EXACT_ALARM.
                    PhotoWidgetProvider.onMinuteTick(context.applicationContext)
                }
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_USER_PRESENT)
            addAction(Intent.ACTION_TIME_TICK)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(screenReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            registerReceiver(screenReceiver, filter)
        }
    }

    companion object {
        fun isScreenInteractive(context: Context): Boolean {
            val pm = context.getSystemService(Context.POWER_SERVICE) as PowerManager
            return pm.isInteractive
        }

        fun isKeyguardLocked(context: Context): Boolean {
            val km = context.getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager
            return km.isKeyguardLocked
        }
    }
}
