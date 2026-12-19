package com.storyloom.studio

import android.content.Context
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.zip.ZipInputStream

/**
 * StoryLoom Online Catalog Client (GitHub private repo via Vercel proxy).
 * Zero Firebase, zero tokens inside the APK, 100% offline-first fallback.
 */
object CatalogClient {

    const val VERCEL_BASE_URL = "https://storyloom-vercelproxy.vercel.app"
    const val CATALOG_URL = "$VERCEL_BASE_URL/api/catalog"
    const val APP_VERSION = "2.1.0"

    data class RemoteStyle(
        val id: String,
        val name: String,
        val version: String,
        val description: String,
        val sha256: String,
        val minAppVersion: String,
        val downloadUrl: String,
        val previewUrl: String
    )

    data class AppUpdateInfo(
        val latest: String,
        val url: String,
        val notes: String
    )

    data class CatalogData(
        val androidUpdate: AppUpdateInfo?,
        val styles: List<RemoteStyle>
    )

    private fun parseVer(v: String?): List<Int> {
        val parts = (v ?: "0").split(".").map { p ->
            p.filter { it.isDigit() }.toIntOrNull() ?: 0
        }.toMutableList()
        while (parts.size < 3) parts.add(0)
        return parts.take(3)
    }

    fun isNewerVersion(remoteV: String?, localV: String?): Boolean {
        val r = parseVer(remoteV)
        val l = parseVer(localV)
        for (i in 0..2) {
            if (r[i] != l[i]) return r[i] > l[i]
        }
        return false
    }

    fun fetchCatalog(): CatalogData {
        val conn = (URL(CATALOG_URL).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 8000
            readTimeout = 8000
            setRequestProperty("User-Agent", "StoryLoom-Android/$APP_VERSION")
        }
        try {
            val code = conn.responseCode
            if (code !in 200..299) throw IllegalStateException("خطأ من الخادم: $code")
            val body = conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
            val root = JSONObject(body)

            val updObj = root.optJSONObject("app_updates")?.optJSONObject("android")
            val appUpd = updObj?.let {
                AppUpdateInfo(
                    latest = it.optString("latest", APP_VERSION),
                    url = it.optString("url", ""),
                    notes = it.optString("notes", "")
                )
            }

            val list = ArrayList<RemoteStyle>()
            val arr = root.optJSONArray("styles")
            if (arr != null) {
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    if (!o.optBoolean("enabled", true)) continue
                    val id = o.optString("id")
                    list.add(
                        RemoteStyle(
                            id = id,
                            name = o.optString("name", id),
                            version = o.optString("version", "1.0.0"),
                            description = o.optString("description", ""),
                            sha256 = o.optString("sha256", ""),
                            minAppVersion = o.optString("min_app_version", "1.0.0"),
                            downloadUrl = o.optString("download_url", "$VERCEL_BASE_URL/api/style?id=$id"),
                            previewUrl = o.optString("preview_url", "$VERCEL_BASE_URL/api/preview?id=$id")
                        )
                    )
                }
            }
            return CatalogData(appUpd, list)
        } finally {
            conn.disconnect()
        }
    }

    private fun sha256Hex(bytes: ByteArray): String {
        val md = MessageDigest.getInstance("SHA-256")
        return md.digest(bytes).joinToString("") { "%02x".format(it) }
    }

    fun getInstalledVersion(context: Context, styleId: String, fallback: String = "0.0.0"): String {
        val meta = File(context.filesDir, "styles/$styleId/.installed.json")
        if (!meta.exists()) return fallback
        return try {
            JSONObject(meta.readText(Charsets.UTF_8)).optString("version", fallback)
        } catch (_: Exception) {
            fallback
        }
    }

    fun downloadAndInstallStyle(context: Context, style: RemoteStyle) {
        val conn = (URL(style.downloadUrl).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 10000
            readTimeout = 30000
            setRequestProperty("User-Agent", "StoryLoom-Android/$APP_VERSION")
        }
        val zipBytes = try {
            if (conn.responseCode !in 200..299) throw IllegalStateException("فشل التحميل: ${conn.responseCode}")
            conn.inputStream.use { it.readBytes() }
        } finally {
            conn.disconnect()
        }

        if (style.sha256.isNotBlank()) {
            val actual = sha256Hex(zipBytes)
            if (!actual.equals(style.sha256, ignoreCase = true)) {
                throw IllegalStateException("SHA-256 غير مطابق للأسلوب ${style.id}")
            }
        }

        val destDir = File(context.filesDir, "styles/${style.id}")
        if (!destDir.exists()) destDir.mkdirs()

        ZipInputStream(zipBytes.inputStream()).use { zis ->
            var entry = zis.nextEntry
            while (entry != null) {
                if (!entry.isDirectory) {
                    val safeName = entry.name.replace("\\", "/").trimStart('/')
                    if (!safeName.contains("..")) {
                        val outFile = File(destDir, safeName)
                        outFile.parentFile?.mkdirs()
                        FileOutputStream(outFile).use { fos -> zis.copyTo(fos) }
                    }
                }
                zis.closeEntry()
                entry = zis.nextEntry
            }
        }

        File(destDir, ".installed.json").writeText(
            JSONObject().put("id", style.id).put("version", style.version).toString(),
            Charsets.UTF_8
        )
    }

    fun readInstalledFile(context: Context, styleId: String, relPath: String): String? {
        val local = File(context.filesDir, "styles/$styleId/$relPath")
        if (local.exists()) {
            return try { local.readText(Charsets.UTF_8) } catch (_: Exception) { null }
        }
        return try {
            context.assets.open("styles/$styleId/$relPath").bufferedReader(Charsets.UTF_8).use { it.readText() }
        } catch (_: Exception) {
            null
        }
    }
}
