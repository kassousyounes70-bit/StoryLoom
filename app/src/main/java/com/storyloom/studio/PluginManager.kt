package com.storyloom.studio

import android.content.Context
import org.json.JSONObject
import java.io.File

/**
 * Discovers downloadable JS/Canvas style plugins stored under filesDir/styles/<id>/
 * containing manifest.json + engine.js — NO APK rebuild needed for new styles!
 */
object PluginManager {

    data class PluginInfo(
        val id: String,
        val name: String,
        val version: String,
        val description: String,
        val sampleFile: String,
        val accentHex: String,
        val jsEngineFile: File,
        val dir: File
    )

    fun stylesRoot(context: Context): File =
        File(context.filesDir, "styles").apply { mkdirs() }

    fun getPlugin(context: Context, styleId: String): PluginInfo? {
        val dir = File(stylesRoot(context), styleId)
        val mfFile = File(dir, "manifest.json")
        if (!mfFile.exists()) return null
        return try {
            val mf = JSONObject(mfFile.readText(Charsets.UTF_8))
            val entry = mf.optString("android_entry", "engine.js")
            val jsFile = File(dir, entry)
            if (!jsFile.exists()) return null
            PluginInfo(
                id = mf.optString("id", styleId),
                name = mf.optString("name", styleId),
                version = mf.optString("version", "1.0.0"),
                description = mf.optString("description", ""),
                sampleFile = mf.optString("sample", "story_v2.json"),
                accentHex = mf.optString("accent", "#2563EB"),
                jsEngineFile = jsFile,
                dir = dir
            )
        } catch (_: Exception) {
            null
        }
    }

    fun listInstalledPlugins(context: Context): List<PluginInfo> {
        val root = stylesRoot(context)
        val dirs = root.listFiles()?.filter { it.isDirectory } ?: return emptyList()
        return dirs.mapNotNull { getPlugin(context, it.name) }
    }
}
