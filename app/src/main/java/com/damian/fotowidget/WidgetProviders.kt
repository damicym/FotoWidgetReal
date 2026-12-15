package com.damian.fotowidget

import android.appwidget.AppWidgetManager
import android.content.ComponentName
import android.content.Context

/** Variantes del widget con distinto tamaño inicial en el selector de widgets del launcher. */
class PhotoWidgetProviderWide : PhotoWidgetProvider()

class PhotoWidgetProviderLarge : PhotoWidgetProvider()

class PhotoWidgetProviderSmall : PhotoWidgetProvider()

object WidgetIds {
    private val providerClasses = listOf(
        PhotoWidgetProvider::class.java,
        PhotoWidgetProviderWide::class.java,
        PhotoWidgetProviderLarge::class.java,
        PhotoWidgetProviderSmall::class.java
    )

    /** IDs de todos los widgets registrados en AppWidgetManager (incluyendo previsualizaciones del sistema). */
    fun all(context: Context): IntArray {
        val manager = AppWidgetManager.getInstance(context)
        return providerClasses
            .flatMap { manager.getAppWidgetIds(ComponentName(context, it)).toList() }
            .toIntArray()
    }

    /** IDs únicamente de los widgets realmente creados y configurados por el usuario. */
    fun configured(context: Context): IntArray {
        return all(context)
            .filter { WidgetPrefs.isConfigured(context, it) }
            .toIntArray()
    }
}
