package com.indodevstudio.lensdrop.utils

import android.content.Context
import com.indodevstudio.lensdrop.models.PhotoEditSettings
import org.json.JSONArray
import org.json.JSONObject

data class CustomPhotoPreset(
    val id: String,
    val name: String,
    val brightness: Float,
    val contrast: Float,
    val saturation: Float,
    val jpegQuality: Int
)

object PresetStorageManager {
    private const val PREFS_NAME = "lensdrop_custom_presets"
    private const val KEY_PRESETS_JSON = "saved_presets_json"

    fun getCustomPresets(context: Context): List<CustomPhotoPreset> {
        val raw = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY_PRESETS_JSON, "[]") ?: "[]"
        val arr = JSONArray(raw)
        val list = mutableListOf<CustomPhotoPreset>()
        for (i in 0 until arr.length()) {
            val obj = arr.getJSONObject(i)
            list.add(
                CustomPhotoPreset(
                    id = obj.getString("id"),
                    name = obj.getString("name"),
                    brightness = obj.optDouble("brightness", 0.0).toFloat(),
                    contrast = obj.optDouble("contrast", 1.0).toFloat(),
                    saturation = obj.optDouble("saturation", 1.0).toFloat(),
                    jpegQuality = obj.optInt("jpegQuality", 92)
                )
            )
        }
        return list
    }

    fun saveCustomPreset(
        context: Context,
        name: String,
        settings: PhotoEditSettings
    ): CustomPhotoPreset {
        val existing = getCustomPresets(context).toMutableList()
        val preset = CustomPhotoPreset(
            id = "custom_${System.currentTimeMillis()}",
            name = name.trim(),
            brightness = settings.brightness,
            contrast = settings.contrast,
            saturation = settings.saturation,
            jpegQuality = settings.jpegQuality
        )
        existing.add(preset)
        persistList(context, existing)
        return preset
    }

    fun deleteCustomPreset(context: Context, presetId: String) {
        val updated = getCustomPresets(context).filterNot { it.id == presetId }
        persistList(context, updated)
    }

    private fun persistList(context: Context, list: List<CustomPhotoPreset>) {
        val arr = JSONArray()
        for (item in list) {
            arr.put(
                JSONObject().apply {
                    put("id", item.id)
                    put("name", item.name)
                    put("brightness", item.brightness.toDouble())
                    put("contrast", item.contrast.toDouble())
                    put("saturation", item.saturation.toDouble())
                    put("jpegQuality", item.jpegQuality)
                }
            )
        }
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_PRESETS_JSON, arr.toString())
            .apply()
    }
}