package com.storyloom.studio

import android.content.Context
import org.json.JSONObject

data class StylePack(
    val id: String,
    val name: String,
    val nameEn: String,
    val version: String,
    val description: String,
    val previewVideo: String,
    val enabled: Boolean
)

object ManifestLoader {
    fun load(context: Context): List<StylePack> {
        return try {
            val raw = context.assets.open("styles_manifest.json")
                .bufferedReader()
                .use { it.readText() }
            val root = JSONObject(raw)
            val arr = root.optJSONArray("styles") ?: return emptyList()
            buildList {
                for (i in 0 until arr.length()) {
                    val o = arr.getJSONObject(i)
                    if (!o.optBoolean("enabled", true)) continue
                    add(
                        StylePack(
                            id = o.getString("id"),
                            name = o.getString("name"),
                            nameEn = o.optString("name_en", o.getString("name")),
                            version = o.optString("version", "1.0.0"),
                            description = o.optString("description", ""),
                            previewVideo = o.optString("preview_video", ""),
                            enabled = true
                        )
                    )
                }
            }
        } catch (_: Exception) {
            emptyList()
        }
    }
}
