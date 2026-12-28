package com.zerocode.app

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.RenderEffect
import android.graphics.Shader
import android.net.Uri
import android.os.Build
import android.widget.ImageView
import java.io.File
import java.io.FileOutputStream
import kotlin.math.max
import kotlin.math.roundToInt

data class ThemePalette(
    val id: String,
    val label: String,
    val isDark: Boolean,
    val bg: Int,
    val surface: Int,
    val surfaceContainer: Int,
    val primary: Int,
    val onPrimary: Int,
    val primaryContainer: Int,
    val onPrimaryContainer: Int,
    val secondary: Int,
    val secondaryContainer: Int,
    val onSecondaryContainer: Int,
    val text: Int,
    val textSecondary: Int,
    val reasoningBg: Int,
)

object ThemeManager {
    private const val PREFS = "zerocode_theme"
    private const val KEY_PRESET = "preset"
    private const val KEY_UI_STYLE = "ui_style"
    const val STYLE_EXPRESSIVE = "expressive"
    const val STYLE_MATERIAL_YOU = "material_you"
    private const val KEY_DARK = "dark_mode"
    private const val KEY_AUTO = "auto_theme"
    private const val KEY_BLUR = "blur"
    private const val KEY_DIM = "dim"
    private const val KEY_AUTO_HUE = "auto_hue"
    private const val KEY_CUSTOM_PRIMARY = "custom_primary"
    private const val KEY_CUSTOM_SECONDARY = "custom_secondary"
    private const val KEY_CUSTOM_BG = "custom_bg"
    private const val WALLPAPER_NAME = "theme_wallpaper.jpg"
    @Volatile private var cachedWallpaperKey: String? = null
    @Volatile private var cachedWallpaperBmp: Bitmap? = null

    private val presetSpecs = listOf(
        Triple("lavender", "Лаванда", 252f to 0.56f),
        Triple("mint", "Мята", 164f to 0.44f),
        Triple("peach", "Персик", 22f to 0.56f),
        Triple("sky", "Небо", 210f to 0.56f),
        Triple("rose", "Роза", 336f to 0.52f),
    )

    fun getPresets(dark: Boolean): List<ThemePalette> =
        presetSpecs.map { (id, label, hs) -> makePastelPalette(id, label, hs.first, hs.second, dark) }

    fun makePastelPalette(id: String, label: String, baseHue: Float, sat: Float, dark: Boolean): ThemePalette {
        val h = ((baseHue % 360f) + 360f) % 360f
        val h2 = h
        val s = sat.coerceIn(0.28f, 0.72f)
        return if (dark) {
            ThemePalette(
                id = id,
                label = label,
                isDark = true,
                bg = Color.HSVToColor(floatArrayOf(h, 0.24f, 0.10f)),
                surface = Color.HSVToColor(floatArrayOf(h, 0.20f, 0.15f)),
                surfaceContainer = Color.HSVToColor(floatArrayOf(h, 0.22f, 0.14f)),
                primary = Color.HSVToColor(floatArrayOf(h, (s * 0.78f).coerceIn(0.25f, 0.68f), 0.86f)),
                onPrimary = Color.HSVToColor(floatArrayOf(h, 0.55f, 0.14f)),
                primaryContainer = Color.HSVToColor(floatArrayOf(h, 0.42f, 0.28f)),
                onPrimaryContainer = Color.HSVToColor(floatArrayOf(h, 0.16f, 0.96f)),
                secondary = Color.HSVToColor(floatArrayOf(h2, 0.42f, 0.78f)),
                secondaryContainer = Color.HSVToColor(floatArrayOf(h2, 0.36f, 0.26f)),
                onSecondaryContainer = Color.HSVToColor(floatArrayOf(h2, 0.14f, 0.95f)),
                text = Color.HSVToColor(floatArrayOf(h, 0.06f, 0.95f)),
                textSecondary = Color.HSVToColor(floatArrayOf(h, 0.12f, 0.74f)),
                reasoningBg = Color.HSVToColor(floatArrayOf(h, 0.28f, 0.19f)),
            )
        } else {
            ThemePalette(
                id = id,
                label = label,
                isDark = false,
                bg = Color.HSVToColor(floatArrayOf(h, 0.04f, 0.98f)),
                surface = Color.WHITE,
                surfaceContainer = Color.HSVToColor(floatArrayOf(h, 0.08f, 0.95f)),
                primary = Color.HSVToColor(floatArrayOf(h, s, 0.76f)),
                onPrimary = Color.WHITE,
                primaryContainer = Color.HSVToColor(floatArrayOf(h, 0.16f, 0.97f)),
                onPrimaryContainer = Color.HSVToColor(floatArrayOf(h, 0.65f, 0.30f)),
                secondary = Color.HSVToColor(floatArrayOf(h2, 0.48f, 0.60f)),
                secondaryContainer = Color.HSVToColor(floatArrayOf(h2, 0.14f, 0.95f)),
                onSecondaryContainer = Color.HSVToColor(floatArrayOf(h2, 0.62f, 0.28f)),
                text = Color.HSVToColor(floatArrayOf(h, 0.22f, 0.17f)),
                textSecondary = Color.HSVToColor(floatArrayOf(h, 0.16f, 0.40f)),
                reasoningBg = Color.HSVToColor(floatArrayOf(h, 0.10f, 0.95f)),
            )
        }
    }

    private fun isLightColor(color: Int): Boolean {
        val lum = (0.299 * Color.red(color) + 0.587 * Color.green(color) + 0.114 * Color.blue(color)) / 255.0
        return lum > 0.55
    }

    private fun blend(a: Int, b: Int, ratio: Float): Int {
        val t = ratio.coerceIn(0f, 1f)
        val r = (Color.red(a) * (1 - t) + Color.red(b) * t).roundToInt()
        val g = (Color.green(a) * (1 - t) + Color.green(b) * t).roundToInt()
        val bl = (Color.blue(a) * (1 - t) + Color.blue(b) * t).roundToInt()
        return Color.rgb(r, g, bl)
    }

    fun makeCustomPalette(primary: Int, secondary: Int, bg: Int, dark: Boolean): ThemePalette {
        val surface = if (dark) blend(bg, Color.WHITE, 0.08f) else blend(bg, Color.WHITE, 0.65f)
        val surfaceCont = if (dark) blend(bg, Color.WHITE, 0.05f) else blend(bg, Color.BLACK, 0.04f)
        val primaryCont = if (dark) blend(bg, primary, 0.32f) else blend(Color.WHITE, primary, 0.22f)
        val secondaryCont = if (dark) blend(bg, secondary, 0.30f) else blend(Color.WHITE, secondary, 0.22f)
        val text = if (dark) Color.parseColor("#F2EEF8") else Color.parseColor("#241E2E")
        val textSec = if (dark) Color.parseColor("#B9B0C9") else Color.parseColor("#5B526B")
        return ThemePalette(
            id = "custom",
            label = "Своя",
            isDark = dark,
            bg = bg,
            surface = surface,
            surfaceContainer = surfaceCont,
            primary = primary,
            onPrimary = if (isLightColor(primary)) Color.parseColor("#1B1626") else Color.WHITE,
            primaryContainer = primaryCont,
            onPrimaryContainer = if (isLightColor(primaryCont)) Color.parseColor("#1E182A") else Color.WHITE,
            secondary = secondary,
            secondaryContainer = secondaryCont,
            onSecondaryContainer = if (isLightColor(secondaryCont)) Color.parseColor("#1E182A") else Color.WHITE,
            text = text,
            textSecondary = textSec,
            reasoningBg = if (dark) blend(bg, primary, 0.16f) else blend(Color.WHITE, primary, 0.10f),
        )
    }

    private fun prefs(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun wallpaperFile(context: Context): File = File(context.filesDir, WALLPAPER_NAME)

    fun hasWallpaper(context: Context): Boolean = wallpaperFile(context).let { it.exists() && it.length() > 0L }

    fun getUiStyle(context: Context): String =
        prefs(context).getString(KEY_UI_STYLE, STYLE_EXPRESSIVE) ?: STYLE_EXPRESSIVE

    fun setUiStyle(context: Context, style: String) {
        prefs(context).edit().putString(KEY_UI_STYLE, style).apply()
    }

    fun isExpressive(context: Context): Boolean = getUiStyle(context) != STYLE_MATERIAL_YOU

    fun getPresetId(context: Context): String = prefs(context).getString(KEY_PRESET, "lavender") ?: "lavender"

    fun setPresetId(context: Context, id: String) {
        prefs(context).edit().putString(KEY_PRESET, id).apply()
    }

    fun isDarkMode(context: Context): Boolean = prefs(context).getBoolean(KEY_DARK, false)

    fun setDarkMode(context: Context, dark: Boolean) {
        prefs(context).edit().putBoolean(KEY_DARK, dark).apply()
    }

    fun isAutoTheme(context: Context): Boolean = prefs(context).getBoolean(KEY_AUTO, false)

    fun setAutoTheme(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_AUTO, enabled).apply()
    }

    fun getBlur(context: Context): Int = prefs(context).getInt(KEY_BLUR, 0).coerceIn(0, 25)

    fun setBlur(context: Context, blur: Int) {
        prefs(context).edit().putInt(KEY_BLUR, blur.coerceIn(0, 25)).apply()
    }

    fun getDim(context: Context): Int = prefs(context).getInt(KEY_DIM, 25).coerceIn(0, 80)

    fun setDim(context: Context, dim: Int) {
        prefs(context).edit().putInt(KEY_DIM, dim.coerceIn(0, 80)).apply()
    }

    fun getCustomHex(context: Context): Triple<String, String, String> {
        val p = prefs(context)
        val defPrimary = "#6E56CF"
        val defSec = "#3E8E7E"
        val defBg = if (isDarkMode(context)) "#14111D" else "#F7F4FB"
        return Triple(
            p.getString(KEY_CUSTOM_PRIMARY, defPrimary) ?: defPrimary,
            p.getString(KEY_CUSTOM_SECONDARY, defSec) ?: defSec,
            p.getString(KEY_CUSTOM_BG, defBg) ?: defBg,
        )
    }

    fun setCustomColors(context: Context, primaryHex: String, secondaryHex: String, bgHex: String): Boolean {
        return try {
            Color.parseColor(primaryHex.trim())
            Color.parseColor(secondaryHex.trim())
            Color.parseColor(bgHex.trim())
            prefs(context).edit()
                .putString(KEY_CUSTOM_PRIMARY, primaryHex.trim())
                .putString(KEY_CUSTOM_SECONDARY, secondaryHex.trim())
                .putString(KEY_CUSTOM_BG, bgHex.trim())
                .putString(KEY_PRESET, "custom")
                .putBoolean(KEY_AUTO, false)
                .apply()
            true
        } catch (_: Throwable) {
            false
        }
    }

    fun getActivePalette(context: Context): ThemePalette {
        val p = prefs(context)
        val dark = isDarkMode(context)
        if (isAutoTheme(context) && p.contains(KEY_AUTO_HUE)) {
            val hue = p.getFloat(KEY_AUTO_HUE, 252f)
            return makePastelPalette("auto", "Авто", hue, 0.54f, dark)
        }
        val id = getPresetId(context)
        if (id == "custom") {
            val (prH, scH, bgH) = getCustomHex(context)
            return try {
                makeCustomPalette(Color.parseColor(prH), Color.parseColor(scH), Color.parseColor(bgH), dark)
            } catch (_: Throwable) {
                getPresets(dark).first()
            }
        }
        val spec = presetSpecs.firstOrNull { it.first == id } ?: presetSpecs.first()
        val sat = if (isExpressive(context)) spec.third.second else (spec.third.second * 0.72f)
        return makePastelPalette(spec.first, spec.second, spec.third.first, sat, dark)
    }

    fun saveWallpaperFromUri(context: Context, uri: Uri): Boolean {
        return try {
            val raw = context.contentResolver.openInputStream(uri)?.use {
                BitmapFactory.decodeStream(it)
            } ?: return false

            val maxSide = 1280
            val w = raw.width
            val h = raw.height
            val scale = if (max(w, h) > maxSide) maxSide.toFloat() / max(w, h) else 1f
            val target = if (scale < 1f) {
                Bitmap.createScaledBitmap(raw, (w * scale).roundToInt(), (h * scale).roundToInt(), true)
            } else raw

            cachedWallpaperKey = null
            cachedWallpaperBmp = null
            FileOutputStream(wallpaperFile(context)).use { out ->
                target.compress(Bitmap.CompressFormat.JPEG, 92, out)
            }
            if (target !== raw) target.recycle()

            val hue = extractAccentHue(raw)
            raw.recycle()
            prefs(context).edit().putFloat(KEY_AUTO_HUE, hue).apply()
            true
        } catch (_: Throwable) {
            false
        }
    }

    fun recomputeAutoHueFromSaved(context: Context): Boolean {
        val f = wallpaperFile(context)
        if (!f.exists()) return false
        return try {
            val opts = BitmapFactory.Options().apply { inSampleSize = 4 }
            val bmp = BitmapFactory.decodeFile(f.absolutePath, opts) ?: return false
            val hue = extractAccentHue(bmp)
            bmp.recycle()
            prefs(context).edit().putFloat(KEY_AUTO_HUE, hue).apply()
            true
        } catch (_: Throwable) {
            false
        }
    }

    fun clearWallpaper(context: Context) {
        cachedWallpaperKey = null
        cachedWallpaperBmp = null
        try {
            wallpaperFile(context).delete()
        } catch (_: Throwable) {
        }
        prefs(context).edit().putBoolean(KEY_AUTO, false).remove(KEY_AUTO_HUE).apply()
    }

    private fun extractAccentHue(src: Bitmap): Float {
        val small = Bitmap.createScaledBitmap(src, 48, 48, true)
        val bins = FloatArray(36)
        val hsv = FloatArray(3)
        var bestBin = 25
        var bestWeight = -1f
        for (y in 0 until small.height) {
            for (x in 0 until small.width) {
                val px = small.getPixel(x, y)
                Color.colorToHSV(px, hsv)
                val sat = hsv[1]
                val valB = hsv[2]
                if (sat < 0.14f || valB < 0.15f || valB > 0.96f) continue
                val bin = ((hsv[0] / 10f).toInt()).coerceIn(0, 35)
                val w = sat * valB
                bins[bin] += w
                if (bins[bin] > bestWeight) {
                    bestWeight = bins[bin]
                    bestBin = bin
                }
            }
        }
        if (small !== src) small.recycle()
        return if (bestWeight > 0f) (bestBin * 10f + 5f) else 252f
    }

    private fun computeInSampleSize(srcW: Int, srcH: Int, reqW: Int, reqH: Int): Int {
        var inSample = 1
        if (srcH > reqH || srcW > reqW) {
            val halfH = srcH / 2
            val halfW = srcW / 2
            while ((halfH / inSample) >= reqH && (halfW / inSample) >= reqW) {
                inSample *= 2
            }
        }
        return inSample.coerceAtLeast(1)
    }

    fun loadWallpaperBitmap(context: Context, blurRadius: Int): Bitmap? {
        val f = wallpaperFile(context)
        if (!f.exists() || f.length() == 0L) return null
        val dm = context.resources.displayMetrics
        val reqW = dm.widthPixels.coerceAtLeast(720)
        val reqH = dm.heightPixels.coerceAtLeast(1280)
        val useGpuBlur = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S
        val key = "${f.absolutePath}|${f.lastModified()}|${f.length()}|${reqW}x${reqH}|${if (useGpuBlur) 0 else blurRadius}"
        val cached = cachedWallpaperBmp
        if (cached != null && !cached.isRecycled && cachedWallpaperKey == key) {
            return cached
        }
        return try {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(f.absolutePath, bounds)
            val opts = BitmapFactory.Options().apply {
                inSampleSize = computeInSampleSize(bounds.outWidth, bounds.outHeight, reqW, reqH)
                inPreferredConfig = Bitmap.Config.ARGB_8888
            }
            val base = BitmapFactory.decodeFile(f.absolutePath, opts) ?: return null
            val result = if (blurRadius <= 0 || useGpuBlur) {
                base
            } else {
                val factor = 1f + (blurRadius * 0.25f)
                val sw = (base.width / factor).roundToInt().coerceAtLeast(120)
                val sh = (base.height / factor).roundToInt().coerceAtLeast(120)
                val scaled = Bitmap.createScaledBitmap(base, sw, sh, true)
                val smooth = Bitmap.createScaledBitmap(scaled, base.width, base.height, true)
                if (scaled !== smooth) scaled.recycle()
                if (base !== smooth) base.recycle()
                smooth
            }
            cachedWallpaperKey = key
            cachedWallpaperBmp = result
            result
        } catch (_: Throwable) {
            null
        }
    }

    fun applyWallpaperToView(
        context: Context,
        imageView: ImageView,
        dimView: android.view.View,
    ) {
        if (!hasWallpaper(context)) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                imageView.setRenderEffect(null)
            }
            imageView.setImageDrawable(null)
            imageView.visibility = android.view.View.GONE
            dimView.visibility = android.view.View.GONE
            return
        }
        val blur = getBlur(context)
        val dim = getDim(context)
        val bmp = loadWallpaperBitmap(context, blur)
        if (bmp == null) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                imageView.setRenderEffect(null)
            }
            imageView.visibility = android.view.View.GONE
            dimView.visibility = android.view.View.GONE
            return
        }
        imageView.setImageBitmap(bmp)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            if (blur > 0) {
                val radiusPx = (blur * 2.2f).coerceIn(1f, 60f)
                imageView.setRenderEffect(
                    RenderEffect.createBlurEffect(radiusPx, radiusPx, Shader.TileMode.CLAMP),
                )
            } else {
                imageView.setRenderEffect(null)
            }
        }
        imageView.visibility = android.view.View.VISIBLE
        val alpha = ((dim / 100f) * 255f).roundToInt().coerceIn(0, 210)
        dimView.setBackgroundColor(Color.argb(alpha, 18, 14, 28))
        dimView.visibility = android.view.View.VISIBLE
    }
}
