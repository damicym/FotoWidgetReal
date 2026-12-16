package com.damian.fotowidget

import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL
import javax.net.ssl.HttpsURLConnection

/**
 * Consulta la última release publicada en GitHub (`damicym/FotoWidgetReal/releases/latest`)
 * y compara su tag `vx.x.x` contra la versión interna actual (`CURRENT_VERSION`) respetando
 * la jerarquía numérica de segmentos (`major.minor.patch`).
 */
object UpdateChecker {

    const val CURRENT_VERSION = "1.8.1"

    private const val LATEST_RELEASE_API_URL =
        "https://api.github.com/repos/damicym/FotoWidgetReal/releases/latest"
    const val FALLBACK_APK_DOWNLOAD_URL =
        "https://github.com/damicym/FotoWidgetReal/releases/latest/download/FotoWidgetReal.apk"
    const val RELEASES_PAGE_URL =
        "https://github.com/damicym/FotoWidgetReal/releases/latest"

    data class ReleaseInfo(
        val tagName: String,
        val normalizedVersion: String,
        val releaseNotes: String,
        val apkDownloadUrl: String,
        val htmlUrl: String
    )

    sealed class CheckOutcome {
        data class UpdateAvailable(val release: ReleaseInfo, val currentVersion: String) : CheckOutcome()
        data class UpToDate(val currentVersion: String, val latestTag: String) : CheckOutcome()
        data class Error(val message: String) : CheckOutcome()
    }

    /**
     * Convierte un tag o versión (ej. `"v1.7.0"`, `"1.10.2"`, `"v1.6"`, `"v2.0.1-beta"`)
     * en su lista de enteros `[major, minor, patch, ...]`.
     */
    fun parseVersionSegments(raw: String): List<Int> {
        val cleaned = raw.trim()
            .removePrefix("v")
            .removePrefix("V")
            .substringBefore('-')
            .substringBefore('+')
            .trim()
        if (cleaned.isEmpty()) return emptyList()

        val parts = cleaned.split('.')
        val numbers = ArrayList<Int>(parts.size)
        for (part in parts) {
            val digits = part.trim().takeWhile { it.isDigit() }
            if (digits.isEmpty()) return emptyList()
            val value = digits.toIntOrNull() ?: return emptyList()
            numbers.add(value)
        }
        return numbers
    }

    /**
     * Devuelve un valor > 0 si `remoteTag` es más nuevo que `localVersion`,
     * 0 si representan la misma versión (ej. `v1.7` == `1.7.0`), o < 0 si es más viejo.
     */
    fun compareVersions(remoteTag: String, localVersion: String): Int {
        val remote = parseVersionSegments(remoteTag)
        val local = parseVersionSegments(localVersion)
        if (remote.isEmpty() || local.isEmpty()) return 0

        val maxLen = maxOf(remote.size, local.size)
        for (i in 0 until maxLen) {
            val r = remote.getOrElse(i) { 0 }
            val l = local.getOrElse(i) { 0 }
            if (r != l) return r.compareTo(l)
        }
        return 0
    }

    fun isRemoteNewer(remoteTag: String, localVersion: String = CURRENT_VERSION): Boolean {
        return compareVersions(remoteTag, localVersion) > 0
    }

    /**
     * Parsea el JSON de `/releases/latest` de la API de GitHub.
     */
    fun parseReleaseJson(jsonText: String): ReleaseInfo? {
        val root = JSONObject(jsonText)
        val tagName = root.optString("tag_name", "").trim()
        if (tagName.isEmpty() || parseVersionSegments(tagName).isEmpty()) return null

        val normalized = parseVersionSegments(tagName).let { segs ->
            val padded = listOf(
                segs.getOrElse(0) { 0 },
                segs.getOrElse(1) { 0 },
                segs.getOrElse(2) { 0 }
            )
            padded.joinToString(".")
        }

        val body = root.optString("body", "").trim()
        val htmlUrl = root.optString("html_url", "").trim().ifEmpty { RELEASES_PAGE_URL }

        var apkUrl = ""
        val assets = root.optJSONArray("assets")
        if (assets != null) {
            for (i in 0 until assets.length()) {
                val asset = assets.optJSONObject(i) ?: continue
                val name = asset.optString("name", "")
                val downloadUrl = asset.optString("browser_download_url", "").trim()
                if (downloadUrl.isNotEmpty() && name.endsWith(".apk", ignoreCase = true)) {
                    apkUrl = downloadUrl
                    break
                }
            }
        }
        if (apkUrl.isEmpty()) {
            apkUrl = FALLBACK_APK_DOWNLOAD_URL
        }

        return ReleaseInfo(
            tagName = tagName,
            normalizedVersion = normalized,
            releaseNotes = body,
            apkDownloadUrl = apkUrl,
            htmlUrl = htmlUrl
        )
    }

    /**
     * Ejecuta la consulta HTTP en un hilo secundario (no llamar en el main thread).
     */
    fun checkLatestRelease(localVersion: String = CURRENT_VERSION): CheckOutcome {
        var conn: HttpsURLConnection? = null
        return try {
            val url = URL(LATEST_RELEASE_API_URL)
            conn = (url.openConnection() as HttpsURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 8_000
                readTimeout = 8_000
                instanceFollowRedirects = true
                setRequestProperty("Accept", "application/vnd.github+json")
                setRequestProperty("User-Agent", "FotoWidgetReal/$localVersion (Android)")
            }

            val code = conn.responseCode
            if (code == HttpURLConnection.HTTP_NOT_FOUND) {
                return CheckOutcome.UpToDate(localVersion, "v$localVersion")
            }
            if (code !in 200..299) {
                return CheckOutcome.Error("GitHub respondió con código $code. Intentá de nuevo en unos minutos.")
            }

            val responseText = BufferedReader(InputStreamReader(conn.inputStream, Charsets.UTF_8)).use {
                it.readText()
            }
            val release = parseReleaseJson(responseText)
                ?: return CheckOutcome.Error("No se pudo leer la versión publicada en GitHub.")

            if (isRemoteNewer(release.tagName, localVersion)) {
                CheckOutcome.UpdateAvailable(release = release, currentVersion = localVersion)
            } else {
                CheckOutcome.UpToDate(currentVersion = localVersion, latestTag = release.tagName)
            }
        } catch (_: Exception) {
            CheckOutcome.Error("No se pudo conectar con GitHub. Verificá tu conexión a internet.")
        } finally {
            try {
                conn?.disconnect()
            } catch (_: Exception) {
            }
        }
    }
}
