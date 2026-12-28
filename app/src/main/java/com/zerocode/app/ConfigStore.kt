package com.zerocode.app

import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import org.json.JSONObject
import java.io.File

/**
 * Persists all user-facing ZeroCode settings into a hidden JSON file
 * inside the device's Downloads folder: Downloads/.zc-config.json
 */
object ConfigStore {
    private const val FILE_NAME = ".zc-config.json"
    private const val THEME_PREFS = "zerocode_theme"
    private const val APP_PREFS = "zerocode_prefs"

    fun buildJson(context: Context): JSONObject {
        val tp = context.getSharedPreferences(THEME_PREFS, Context.MODE_PRIVATE)
        val ap = context.getSharedPreferences(APP_PREFS, Context.MODE_PRIVATE)
        val (cp, cs, cb) = ThemeManager.getCustomHex(context)

        val themeObj = JSONObject().apply {
            put("preset", ThemeManager.getPresetId(context))
            put("ui_style", ThemeManager.getUiStyle(context))
            put("dark_mode", ThemeManager.isDarkMode(context))
            put("auto_theme", ThemeManager.isAutoTheme(context))
            put("blur", ThemeManager.getBlur(context))
            put("dim", ThemeManager.getDim(context))
            if (tp.contains("auto_hue")) {
                put("auto_hue", tp.getFloat("auto_hue", 252f).toDouble())
            }
            put("custom_primary", cp)
            put("custom_secondary", cs)
            put("custom_bg", cb)
        }

        val appObj = JSONObject().apply {
            put("tor_enabled", ap.getBoolean("tor_enabled", false))
            put("proxy_mode", ap.getString("proxy_mode", "tor") ?: "tor")
            ap.getString("last_model_id", null)?.let { put("last_model_id", it) }
            ap.getString("last_model_label", null)?.let { put("last_model_label", it) }
            ap.getString("last_reasoning", null)?.let { put("last_reasoning", it) }
        }

        return JSONObject().apply {
            put("version", 1)
            put("updated_at", System.currentTimeMillis())
            put("theme", themeObj)
            put("app", appObj)
        }
    }

    fun applyJson(context: Context, json: JSONObject): Boolean {
        return try {
            val tp = context.getSharedPreferences(THEME_PREFS, Context.MODE_PRIVATE).edit()
            json.optJSONObject("theme")?.let { t ->
                if (t.has("preset")) tp.putString("preset", t.optString("preset", "lavender"))
                if (t.has("ui_style")) tp.putString("ui_style", t.optString("ui_style", ThemeManager.STYLE_EXPRESSIVE))
                if (t.has("dark_mode")) tp.putBoolean("dark_mode", t.optBoolean("dark_mode", false))
                if (t.has("auto_theme")) tp.putBoolean("auto_theme", t.optBoolean("auto_theme", false))
                if (t.has("blur")) tp.putInt("blur", t.optInt("blur", 0).coerceIn(0, 25))
                if (t.has("dim")) tp.putInt("dim", t.optInt("dim", 25).coerceIn(0, 80))
                if (t.has("auto_hue")) tp.putFloat("auto_hue", t.optDouble("auto_hue", 252.0).toFloat())
                if (t.has("custom_primary")) tp.putString("custom_primary", t.optString("custom_primary"))
                if (t.has("custom_secondary")) tp.putString("custom_secondary", t.optString("custom_secondary"))
                if (t.has("custom_bg")) tp.putString("custom_bg", t.optString("custom_bg"))
            }
            tp.apply()

            val ap = context.getSharedPreferences(APP_PREFS, Context.MODE_PRIVATE).edit()
            json.optJSONObject("app")?.let { a ->
                if (a.has("tor_enabled")) ap.putBoolean("tor_enabled", a.optBoolean("tor_enabled", false))
                if (a.has("proxy_mode")) ap.putString("proxy_mode", a.optString("proxy_mode", "tor"))
                if (a.has("last_model_id")) ap.putString("last_model_id", a.optString("last_model_id"))
                if (a.has("last_model_label")) ap.putString("last_model_label", a.optString("last_model_label"))
                if (a.has("last_reasoning")) ap.putString("last_reasoning", a.optString("last_reasoning"))
            }
            ap.apply()
            true
        } catch (_: Throwable) {
            false
        }
    }

    fun save(context: Context): Boolean {
        val payload = buildJson(context).toString(2).toByteArray(Charsets.UTF_8)
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val resolver = context.contentResolver
                val existingUri = findMediaStoreUri(context)
                val targetUri = if (existingUri != null) {
                    existingUri
                } else {
                    val values = ContentValues().apply {
                        put(MediaStore.Downloads.DISPLAY_NAME, FILE_NAME)
                        put(MediaStore.Downloads.MIME_TYPE, "application/json")
                        put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
                    }
                    resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                }
                if (targetUri != null) {
                    resolver.openOutputStream(targetUri, "wt")?.use { out ->
                        out.write(payload)
                        out.flush()
                    }
                    return true
                }
            }
            val dir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
            dir.mkdirs()
            File(dir, FILE_NAME).writeBytes(payload)
            true
        } catch (_: Throwable) {
            try {
                val dir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
                dir.mkdirs()
                File(dir, FILE_NAME).writeBytes(payload)
                true
            } catch (_: Throwable) {
                false
            }
        }
    }

    fun load(context: Context): Boolean {
        return try {
            val rawText = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val uri = findMediaStoreUri(context)
                if (uri != null) {
                    context.contentResolver.openInputStream(uri)?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }
                } else {
                    val f = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), FILE_NAME)
                    if (f.isFile) f.readText(Charsets.UTF_8) else null
                }
            } else {
                val f = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), FILE_NAME)
                if (f.isFile) f.readText(Charsets.UTF_8) else null
            } ?: return false
            applyJson(context, JSONObject(rawText))
        } catch (_: Throwable) {
            false
        }
    }

    private fun findMediaStoreUri(context: Context): android.net.Uri? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return null
        return try {
            val projection = arrayOf(MediaStore.Downloads._ID, MediaStore.Downloads.DISPLAY_NAME)
            val selection = "${MediaStore.Downloads.DISPLAY_NAME} = ?"
            val args = arrayOf(FILE_NAME)
            context.contentResolver.query(
                MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                projection,
                selection,
                args,
                null,
            )?.use { c ->
                if (c.moveToFirst()) {
                    val id = c.getLong(c.getColumnIndexOrThrow(MediaStore.Downloads._ID))
                    ContentUris.withAppendedId(MediaStore.Downloads.EXTERNAL_CONTENT_URI, id)
                } else null
            }
        } catch (_: Throwable) {
            null
        }
    }
}
