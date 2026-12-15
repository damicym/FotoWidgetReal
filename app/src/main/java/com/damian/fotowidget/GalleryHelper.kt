package com.damian.fotowidget

import android.appwidget.AppWidgetManager
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ContentUris
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.provider.MediaStore
import java.util.Locale

data class GalleryOption(
    val packageName: String,
    val label: String
)

object GalleryHelper {

    const val IN_APP_VIEWER = "in_app_viewer"
    const val ASK_ALWAYS = "ask_always"

    private const val PKG_XIAOMI = "com.miui.gallery"
    private const val PKG_SAMSUNG = "com.sec.android.gallery3d"
    private const val PKG_GOOGLE_PHOTOS = "com.google.android.apps.photos"

    fun isPrimaryOption(packageName: String): Boolean {
        return packageName == IN_APP_VIEWER ||
            packageName == ASK_ALWAYS ||
            packageName == PKG_XIAOMI ||
            packageName == PKG_SAMSUNG ||
            packageName == PKG_GOOGLE_PHOTOS
    }

    fun isXiaomiDevice(): Boolean {
        val m = Build.MANUFACTURER.lowercase(Locale.ROOT)
        val b = Build.BRAND.lowercase(Locale.ROOT)
        return m.contains("xiaomi") || b.contains("xiaomi") || b.contains("redmi") || b.contains("poco")
    }

    fun isSamsungDevice(): Boolean {
        val m = Build.MANUFACTURER.lowercase(Locale.ROOT)
        val b = Build.BRAND.lowercase(Locale.ROOT)
        return m.contains("samsung") || b.contains("samsung")
    }

    /**
     * Lista primero el visor propio de FotoWidgetReal (predeterminado),
     * luego "Preguntar siempre", y a continuación las galerías instaladas en el celular.
     */
    fun getAvailableGalleries(context: Context): List<GalleryOption> {
        val options = ArrayList<GalleryOption>()
        options.add(GalleryOption(IN_APP_VIEWER, "Visor de la app"))
        options.add(GalleryOption(ASK_ALWAYS, "Preguntar siempre"))

        val pm = context.packageManager
        val seen = HashSet<String>()

        val knownGalleries = listOf(
            PKG_SAMSUNG to "Galería Samsung",
            PKG_XIAOMI to "Galería Xiaomi",
            PKG_GOOGLE_PHOTOS to "Google Fotos"
        )
        for ((pkg, friendlyLabel) in knownGalleries) {
            if (isPackageInstalled(pm, pkg)) {
                seen.add(pkg)
                options.add(GalleryOption(pkg, friendlyLabel))
            }
        }

        val sampleUri = ContentUris.withAppendedId(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, 1L)
        val probeIntent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(sampleUri, "image/jpeg")
        }
        val resolved = try {
            pm.queryIntentActivities(probeIntent, PackageManager.MATCH_ALL)
        } catch (_: Exception) {
            emptyList()
        }

        for (info in resolved) {
            val pkg = info.activityInfo?.packageName ?: continue
            if (pkg == context.packageName || pkg == "android" || pkg.contains("resolver")) continue
            if (seen.add(pkg)) {
                val appLabel = try {
                    info.loadLabel(pm).toString().trim()
                } catch (_: Exception) {
                    pkg
                }
                if (appLabel.isNotBlank()) {
                    options.add(GalleryOption(pkg, appLabel))
                }
            }
        }

        return options
    }

    fun openPhotoInGallery(
        context: Context,
        mediaId: Long,
        mimeType: String,
        preferredPackage: String,
        appWidgetId: Int = AppWidgetManager.INVALID_APPWIDGET_ID,
        fromWidget: Boolean = false
    ): Boolean {
        val normalized = preferredPackage.ifBlank { IN_APP_VIEWER }

        // 1. Visor integrado propio de FotoWidgetReal (opción predeterminada)
        if (normalized == IN_APP_VIEWER) {
            val viewerIntent = Intent(context, InAppGalleryActivity::class.java).apply {
                putExtra(InAppGalleryActivity.EXTRA_WIDGET_ID, appWidgetId)
                putExtra(InAppGalleryActivity.EXTRA_INITIAL_MEDIA_ID, mediaId)
                putExtra(InAppGalleryActivity.EXTRA_FROM_WIDGET, fromWidget)
                if (fromWidget) {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                }
            }
            return try {
                context.startActivity(viewerIntent)
                true
            } catch (_: Exception) {
                false
            }
        }

        return openPhotoExternal(
            context = context,
            mediaId = mediaId,
            mimeType = mimeType,
            preferredPackage = if (normalized == ASK_ALWAYS) "" else normalized,
            forceChooser = (normalized == ASK_ALWAYS)
        )
    }

    fun openPhotoExternal(
        context: Context,
        mediaId: Long,
        mimeType: String,
        preferredPackage: String = "",
        forceChooser: Boolean = true
    ): Boolean {
        val contentUri = ContentUris.withAppendedId(
            MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
            mediaId
        )
        val safeMime = mimeType.takeIf { it.startsWith("image/", ignoreCase = true) } ?: "image/jpeg"
        val clip = ClipData.newRawUri("photo", contentUri)

        if (preferredPackage.isNotBlank()) {
            val targeted = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(contentUri, safeMime)
                clipData = clip
                setPackage(preferredPackage)
                addFlags(
                    Intent.FLAG_GRANT_READ_URI_PERMISSION or
                        Intent.FLAG_ACTIVITY_NEW_TASK or
                        Intent.FLAG_ACTIVITY_CLEAR_TOP
                )
            }
            try {
                context.startActivity(targeted)
                return true
            } catch (_: ActivityNotFoundException) {
                // Fallback al selector
            } catch (_: Exception) {
                // Fallback al selector
            }
        }

        val baseIntent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(contentUri, safeMime)
            clipData = clip
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }

        val launchIntent = if (forceChooser) {
            Intent.createChooser(baseIntent, "Abrir foto con").apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
        } else {
            baseIntent.apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            }
        }

        return try {
            context.startActivity(launchIntent)
            true
        } catch (_: Exception) {
            false
        }
    }

    private fun isPackageInstalled(pm: PackageManager, pkg: String): Boolean {
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.getPackageInfo(pkg, PackageManager.PackageInfoFlags.of(0))
            } else {
                @Suppress("DEPRECATION")
                pm.getPackageInfo(pkg, 0)
            }
            true
        } catch (_: Exception) {
            false
        }
    }
}
