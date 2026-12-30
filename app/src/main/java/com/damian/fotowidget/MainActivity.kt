package com.damian.fotowidget

import android.annotation.SuppressLint
import android.app.AlarmManager
import android.appwidget.AppWidgetManager
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import android.text.format.DateUtils
import android.view.LayoutInflater
import android.view.View
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.google.android.material.button.MaterialButton
import com.google.android.material.card.MaterialCardView
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.chip.ChipGroup
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors

class MainActivity : AppCompatActivity() {

    private lateinit var cardNoWidgets: MaterialCardView
    private lateinit var containerWidgets: LinearLayout
    private lateinit var btnRefreshAll: MaterialButton
    private lateinit var tvDeviceSettingsTitle: TextView
    private lateinit var tvDeviceSettingsSubtitle: TextView
    private lateinit var tvPermPhotosStatus: TextView
    private lateinit var btnPermPhotos: MaterialButton
    private lateinit var tvBatteryStatus: TextView
    private lateinit var btnBattery: MaterialButton
    private lateinit var rowAutostart: LinearLayout
    private lateinit var btnAutostart: MaterialButton
    private lateinit var rowExactAlarm: LinearLayout
    private lateinit var tvExactAlarmStatus: TextView
    private lateinit var btnExactAlarm: MaterialButton

    private val bgExecutor = Executors.newSingleThreadExecutor()
    private val mainHandler = Handler(Looper.getMainLooper())
    private val timeFormat = SimpleDateFormat("HH:mm:ss", Locale.getDefault())
    private val shortTimeFormat = SimpleDateFormat("HH:mm", Locale.getDefault())
    private val dayTimeFormat = SimpleDateFormat("dd/MM HH:mm", Locale.getDefault())

    private val requestPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        refreshStatusAndWidgets()
        if (granted) {
            Toast.makeText(this, "Permiso de fotos concedido", Toast.LENGTH_SHORT).show()
            refreshAllWidgets()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        cardNoWidgets = findViewById(R.id.card_no_widgets)
        containerWidgets = findViewById(R.id.container_widgets)
        btnRefreshAll = findViewById(R.id.btn_refresh_all)
        tvDeviceSettingsTitle = findViewById(R.id.tv_device_settings_title)
        tvDeviceSettingsSubtitle = findViewById(R.id.tv_device_settings_subtitle)
        tvPermPhotosStatus = findViewById(R.id.tv_perm_photos_status)
        btnPermPhotos = findViewById(R.id.btn_perm_photos)
        tvBatteryStatus = findViewById(R.id.tv_battery_status)
        btnBattery = findViewById(R.id.btn_battery)
        rowAutostart = findViewById(R.id.row_autostart)
        btnAutostart = findViewById(R.id.btn_autostart)
        rowExactAlarm = findViewById(R.id.row_exact_alarm)
        tvExactAlarmStatus = findViewById(R.id.tv_exact_alarm_status)
        btnExactAlarm = findViewById(R.id.btn_exact_alarm)

        configureBrandSpecificUI()

        val btnCheckUpdates = findViewById<MaterialButton>(R.id.btn_check_updates)
        btnCheckUpdates.setOnClickListener {
            checkForUpdates(btnCheckUpdates)
        }

        findViewById<TextView>(R.id.tv_github_star).setOnClickListener {
            try {
                startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://github.com/damicym/FotoWidgetReal")))
            } catch (_: Exception) {
                Toast.makeText(this, "No se pudo abrir el navegador", Toast.LENGTH_SHORT).show()
            }
        }

        findViewById<MaterialButton>(R.id.btn_add_widget).setOnClickListener {
            requestPinWidget()
        }

        btnRefreshAll.setOnClickListener {
            refreshAllWidgets()
        }

        btnPermPhotos.setOnClickListener {
            if (AlbumRepository.hasPhotoPermission(this)) {
                openAppDetailsSettings()
            } else {
                requestPermissionLauncher.launch(AlbumRepository.requiredPhotoPermission())
            }
        }

        btnBattery.setOnClickListener {
            openBatterySettings()
        }

        btnAutostart.setOnClickListener {
            openXiaomiAutostartSettings()
        }

        rowExactAlarm.visibility = View.GONE
    }

    override fun onResume() {
        super.onResume()
        PhotoWidgetProvider.onDeviceUnlocked(applicationContext)
        refreshStatusAndWidgets()
    }

    override fun onDestroy() {
        super.onDestroy()
        mainHandler.removeCallbacksAndMessages(null)
        bgExecutor.shutdownNow()
    }

    private fun configureBrandSpecificUI() {
        when {
            GalleryHelper.isXiaomiDevice() -> {
                tvDeviceSettingsTitle.text = "Ajustes recomendados para Xiaomi"
                tvDeviceSettingsSubtitle.text =
                    "MIUI / HyperOS suele pausar las apps en segundo plano. Configurá estos permisos para que el cambio puntual funcione siempre:"
                rowAutostart.visibility = View.VISIBLE
            }
            GalleryHelper.isSamsungDevice() -> {
                tvDeviceSettingsTitle.text = "Ajustes recomendados para Samsung"
                tvDeviceSettingsSubtitle.text =
                    "One UI puede suspender apps en segundo plano. Activá 'Sin restricciones' en Batería para que el cambio puntual funcione siempre:"
                rowAutostart.visibility = View.GONE
            }
            else -> {
                tvDeviceSettingsTitle.text = "Ajustes recomendados de sistema"
                tvDeviceSettingsSubtitle.text =
                    "Desactivá la optimización de batería para que los cambios programados del widget no se retrasen:"
                rowAutostart.visibility = View.GONE
            }
        }
    }

    private fun requestPinWidget() {
        val appWidgetManager = AppWidgetManager.getInstance(this)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && appWidgetManager.isRequestPinAppWidgetSupported) {
            val labels = arrayOf("2×2 · Clásico", "4×2 · Horizontal", "4×4 · Grande", "1×1 · Pequeño")
            val classes = arrayOf<Class<*>>(
                PhotoWidgetProvider::class.java,
                PhotoWidgetProviderWide::class.java,
                PhotoWidgetProviderLarge::class.java,
                PhotoWidgetProviderSmall::class.java
            )
            MaterialAlertDialogBuilder(this)
                .setTitle("Elegí el tamaño inicial del widget")
                .setItems(labels) { _, which ->
                    appWidgetManager.requestPinAppWidget(ComponentName(this, classes[which]), null, null)
                }
                .setNegativeButton("Cancelar", null)
                .show()
        } else {
            Toast.makeText(
                this,
                "Mantené apretada la pantalla de inicio → Widgets → FotoWidgetReal",
                Toast.LENGTH_LONG
            ).show()
        }
    }

    private fun refreshAllWidgets() {
        val ids = WidgetIds.configured(this)
        if (ids.isEmpty()) {
            Toast.makeText(this, "Todavía no hay widgets agregados", Toast.LENGTH_SHORT).show()
            return
        }
        ids.forEach { id ->
            PhotoWidgetProvider.triggerUpdateAsync(this, id, pickNewPhoto = true, isFreshReset = true)
        }
        Toast.makeText(this, "Actualizando fotos...", Toast.LENGTH_SHORT).show()
        mainHandler.postDelayed({
            if (!isFinishing && !isDestroyed) renderWidgetsList()
        }, 700L)
    }

    private fun refreshStatusAndWidgets() {
        val hasPhotos = AlbumRepository.hasPhotoPermission(this)
        if (hasPhotos) {
            tvPermPhotosStatus.text = "Concedido"
            tvPermPhotosStatus.setTextColor(ContextCompat.getColor(this, R.color.status_ok))
            btnPermPhotos.text = "Listo"
        } else {
            tvPermPhotosStatus.text = "Falta permiso para leer tus álbumes"
            tvPermPhotosStatus.setTextColor(ContextCompat.getColor(this, R.color.status_warn))
            btnPermPhotos.text = "Permitir"
        }

        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        val ignoringBattery = pm.isIgnoringBatteryOptimizations(packageName)
        if (ignoringBattery) {
            tvBatteryStatus.text = "Sin restricciones (óptimo)"
            tvBatteryStatus.setTextColor(ContextCompat.getColor(this, R.color.status_ok))
            btnBattery.text = "Ajustes"
        } else {
            tvBatteryStatus.text = "Recomendado: permitir sin restricciones"
            tvBatteryStatus.setTextColor(ContextCompat.getColor(this, R.color.status_warn))
            btnBattery.text = "Activar"
        }

        rowExactAlarm.visibility = View.GONE

        renderWidgetsList()
    }

    private fun renderWidgetsList() {
        val allSystemIds = WidgetIds.all(this)
        WidgetPrefs.pruneOrphanedWidgets(this, allSystemIds)
        val ids = allSystemIds.filter { WidgetPrefs.isConfigured(this, it) }

        containerWidgets.removeAllViews()
        if (ids.isEmpty()) {
            cardNoWidgets.visibility = View.VISIBLE
            btnRefreshAll.visibility = View.GONE
            return
        }

        cardNoWidgets.visibility = View.GONE
        btnRefreshAll.visibility = View.VISIBLE

        val inflater = LayoutInflater.from(this)
        ids.forEach { widgetId ->
            val cfg = WidgetPrefs.getConfig(this, widgetId)
            val cardView = inflater.inflate(R.layout.item_widget_card, containerWidgets, false)

            val cardRoot = cardView.findViewById<MaterialCardView>(R.id.card_widget_root)
            val headerLayout = cardView.findViewById<LinearLayout>(R.id.layout_widget_header)
            val ivThumb = cardView.findViewById<ImageView>(R.id.iv_widget_thumb)
            val tvAlbum = cardView.findViewById<TextView>(R.id.tv_widget_album)
            val tvInterval = cardView.findViewById<TextView>(R.id.tv_widget_interval)
            val tvUpdated = cardView.findViewById<TextView>(R.id.tv_widget_updated)
            val chipGroupFilter = cardView.findViewById<ChipGroup>(R.id.chip_group_card_filter)
            val btnConfig = cardView.findViewById<MaterialButton>(R.id.btn_widget_config)
            val btnNext = cardView.findViewById<MaterialButton>(R.id.btn_widget_next)

            val excludedNote = if (cfg.excludedMediaIds.isNotEmpty()) {
                " (${cfg.excludedMediaIds.size} excl.)"
            } else {
                ""
            }
            tvAlbum.text = "${cfg.albumSummary}$excludedNote"
            tvInterval.text = formatInterval(cfg.intervalMinutes, cfg.alignToClock)

            val lastPart = if (cfg.lastUpdatedMillis > 0L) {
                val formattedLast = if (DateUtils.isToday(cfg.lastUpdatedMillis)) {
                    timeFormat.format(Date(cfg.lastUpdatedMillis))
                } else {
                    dayTimeFormat.format(Date(cfg.lastUpdatedMillis))
                }
                "Último: $formattedLast"
            } else {
                "Sin foto cargada"
            }
            val nextPart = if (cfg.intervalMinutes > 0 && cfg.nextScheduledMillis > System.currentTimeMillis()) {
                val formattedNext = when {
                    DateUtils.isToday(cfg.nextScheduledMillis) ->
                        shortTimeFormat.format(Date(cfg.nextScheduledMillis))
                    DateUtils.isToday(cfg.nextScheduledMillis - 86_400_000L) ->
                        "mañana ${shortTimeFormat.format(Date(cfg.nextScheduledMillis))}"
                    else ->
                        dayTimeFormat.format(Date(cfg.nextScheduledMillis))
                }
                " · Próximo: $formattedNext"
            } else {
                ""
            }
            tvUpdated.text = "$lastPart$nextPart"

            // Tocar el widget en la lista abre el historial de las últimas 10 fotos
            val openHistoryClick = View.OnClickListener {
                val historyIntent = Intent(this, WidgetHistoryActivity::class.java).apply {
                    putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, widgetId)
                }
                startActivity(historyIntent)
            }
            cardRoot.setOnClickListener(openHistoryClick)
            headerLayout.setOnClickListener(openHistoryClick)

            // Marcar el filtro activo actual sin disparar el listener al inicializar
            val initialChipId = when (cfg.filterMode) {
                PhotoFilterMode.NONE -> R.id.chip_card_filter_none
                PhotoFilterMode.POLAROID -> R.id.chip_card_filter_polaroid
                PhotoFilterMode.BULGE_05 -> R.id.chip_card_filter_bulge
                PhotoFilterMode.SKULL_BW -> R.id.chip_card_filter_skull
            }
            chipGroupFilter.check(initialChipId)
            chipGroupFilter.setOnCheckedStateChangeListener { _, checkedIds ->
                val checked = checkedIds.firstOrNull() ?: return@setOnCheckedStateChangeListener
                val chosenMode = when (checked) {
                    R.id.chip_card_filter_polaroid -> PhotoFilterMode.POLAROID
                    R.id.chip_card_filter_bulge -> PhotoFilterMode.BULGE_05
                    R.id.chip_card_filter_skull -> PhotoFilterMode.SKULL_BW
                    else -> PhotoFilterMode.NONE
                }
                WidgetPrefs.setFilterMode(this, widgetId, chosenMode)
                PhotoWidgetProvider.triggerUpdateAsync(
                    context = this,
                    appWidgetId = widgetId,
                    pickNewPhoto = false,
                    isFreshReset = false,
                    reschedule = false
                )
                Toast.makeText(
                    this,
                    "Filtro aplicado: ${chosenMode.label}",
                    Toast.LENGTH_SHORT
                ).show()
            }

            if (cfg.currentMediaId > 0L && AlbumRepository.hasPhotoPermission(this) && !bgExecutor.isShutdown) {
                val appCtx = applicationContext
                val mediaId = cfg.currentMediaId
                bgExecutor.execute {
                    val thumb = ImageUtils.loadThumbnail(appCtx, mediaId, 180)
                    if (thumb != null) {
                        mainHandler.post {
                            if (!isFinishing && !isDestroyed) {
                                ivThumb.setImageBitmap(thumb)
                            }
                        }
                    }
                }
            }

            btnConfig.setOnClickListener {
                val intent = Intent(this, WidgetConfigActivity::class.java).apply {
                    putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, widgetId)
                }
                startActivity(intent)
            }

            btnNext.setOnClickListener {
                PhotoWidgetProvider.triggerUpdateAsync(
                    this,
                    widgetId,
                    pickNewPhoto = true,
                    isFreshReset = true
                )
                Toast.makeText(this, "Cambiando foto de ${cfg.albumSummary}...", Toast.LENGTH_SHORT).show()
                mainHandler.postDelayed({
                    if (!isFinishing && !isDestroyed) renderWidgetsList()
                }, 650L)
            }

            containerWidgets.addView(cardView)
        }
    }

    private fun formatInterval(minutes: Int, alignToClock: Boolean): String {
        val base = when {
            minutes <= 0 -> return "Cambio: Solo manual"
            minutes < 60 -> "Cada $minutes min"
            minutes == 60 -> "Cada 1 hora"
            minutes % 60 == 0 -> "Cada ${minutes / 60} horas"
            else -> "Cada $minutes min"
        }
        return if (alignToClock) "$base (múltiplos del reloj)" else base
    }

    @SuppressLint("BatteryLife")
    private fun openBatterySettings() {
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        val alreadyIgnoring = pm.isIgnoringBatteryOptimizations(packageName)

        if (!alreadyIgnoring) {
            try {
                val directRequest = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                    data = Uri.parse("package:$packageName")
                }
                startActivity(directRequest)
                return
            } catch (_: Exception) {
                // Continuar al fallback según marca
            }
        }

        if (GalleryHelper.isXiaomiDevice()) {
            val miuiIntent = Intent().apply {
                component = ComponentName(
                    "com.miui.powerkeeper",
                    "com.miui.powerkeeper.ui.HiddenAppsConfigActivity"
                )
                putExtra("package_name", packageName)
                putExtra("package_label", getString(R.string.app_name))
            }
            try {
                startActivity(miuiIntent)
                return
            } catch (_: Exception) {
                // Fallback a ficha de la app
            }
        }

        openAppDetailsSettings()
    }

    private fun openXiaomiAutostartSettings() {
        val miuiIntent = Intent().apply {
            component = ComponentName(
                "com.miui.securitycenter",
                "com.miui.permcenter.autostart.AutoStartManagementActivity"
            )
        }
        try {
            startActivity(miuiIntent)
        } catch (_: Exception) {
            Toast.makeText(
                this,
                "Buscá 'Inicio automático' dentro de los ajustes de FotoWidgetReal",
                Toast.LENGTH_LONG
            ).show()
            openAppDetailsSettings()
        }
    }

    private fun checkForUpdates(btn: MaterialButton) {
        if (!btn.isEnabled) return
        val localVersion = UpdateChecker.CURRENT_VERSION
        btn.isEnabled = false
        btn.text = "Buscando actualizaciones..."

        bgExecutor.execute {
            val outcome = UpdateChecker.checkLatestRelease(localVersion)
            mainHandler.post {
                if (isFinishing || isDestroyed) return@post
                btn.isEnabled = true
                btn.text = "Buscar actualizaciones"

                when (outcome) {
                    is UpdateChecker.CheckOutcome.UpdateAvailable -> {
                        showUpdateAvailableDialog(outcome.release, outcome.currentVersion)
                    }
                    is UpdateChecker.CheckOutcome.UpToDate -> {
                        Toast.makeText(
                            this,
                            "Ya tenés la última versión instalada (v${outcome.currentVersion})",
                            Toast.LENGTH_LONG
                        ).show()
                    }
                    is UpdateChecker.CheckOutcome.Error -> {
                        Toast.makeText(this, outcome.message, Toast.LENGTH_LONG).show()
                    }
                }
            }
        }
    }

    private fun showUpdateAvailableDialog(rel: UpdateChecker.ReleaseInfo, currentVersion: String) {
        val density = resources.displayMetrics.density
        val padH = (24 * density).toInt()
        val padTop = (12 * density).toInt()
        val padBottom = (4 * density).toInt()

        val notesSnippet = rel.releaseNotes
            .takeIf { it.isNotBlank() }
            ?.let { notes ->
                val trimmed = if (notes.length > 360) notes.take(360) + "…" else notes
                "\n\nNovedades:\n$trimmed"
            } ?: ""

        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(padH, padTop, padH, padBottom)
        }

        val tvMsg = TextView(this).apply {
            text = "Tenés instalada la versión v$currentVersion y en GitHub ya está publicada ${rel.tagName}.$notesSnippet"
            textSize = 14f
        }
        container.addView(tvMsg)

        val btnHelp = MaterialButton(this, null, com.google.android.material.R.attr.borderlessButtonStyle).apply {
            text = "¿Tenés problemas para actualizar?"
            textSize = 12f
            isAllCaps = false
            minHeight = 0
            minimumHeight = 0
            insetTop = 0
            insetBottom = 0
            setPadding(0, (2 * density).toInt(), (8 * density).toInt(), 0)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = (2 * density).toInt()
            }
            setOnClickListener {
                showUpdateHelpDialog(rel.apkDownloadUrl)
            }
        }
        container.addView(btnHelp)

        MaterialAlertDialogBuilder(this)
            .setTitle("¡Nueva versión ${rel.tagName} disponible!")
            .setView(container)
            .setNegativeButton("Más tarde", null)
            .setPositiveButton("Descargar y actualizar") { _, _ ->
                try {
                    startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(rel.apkDownloadUrl)))
                } catch (_: Exception) {
                    Toast.makeText(
                        this,
                        "No se pudo abrir la descarga del APK",
                        Toast.LENGTH_SHORT
                    ).show()
                }
            }
            .show()
    }

    private fun showUpdateHelpDialog(downloadUrl: String) {
        MaterialAlertDialogBuilder(this)
            .setTitle("¿Tenés problemas para actualizar?")
            .setMessage(
                "Android abre la descarga en tu navegador predeterminado. Si ese navegador no tiene permiso para descargar o instalar apps desconocidas, la descarga puede fallar.\n\nDale permisos al navegador o copiá el vínculo de descarga y pegalo en un navegador en el que tengas permisos."
            )
            .setNegativeButton("Cerrar", null)
            .setPositiveButton("Copiar vínculo de descarga") { _, _ ->
                val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                clipboard.setPrimaryClip(ClipData.newPlainText("FotoWidgetReal APK", downloadUrl))
                Toast.makeText(this, "Vínculo de descarga copiado", Toast.LENGTH_SHORT).show()
            }
            .show()
    }

    private fun openAppDetailsSettings() {
        val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
            data = Uri.fromParts("package", packageName, null)
        }
        startActivity(intent)
    }
}
