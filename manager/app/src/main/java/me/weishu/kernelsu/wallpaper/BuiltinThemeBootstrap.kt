package me.weishu.kernelsu.wallpaper

import android.content.Context
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import me.weishu.kernelsu.data.model.SupportLinksStyle
import me.weishu.kernelsu.data.model.UiSkin
import me.weishu.kernelsu.data.repository.SettingsRepositoryImpl
import me.weishu.kernelsu.media.VisualMediaConfig
import me.weishu.kernelsu.ui.component.bottombar.BottomBarIconConfig
import me.weishu.kernelsu.ui.theme.FontConfig
import me.weishu.kernelsu.wallpaper.surface.SurfaceRegistry
import me.weishu.kernelsu.wallpaper.surface.SurfaceStore
import org.json.JSONObject
import java.io.File
import java.util.UUID

/**
 * Applies the bundled "奶龙" theme once per installation.
 *
 * Resources live in `assets/theme/` and `assets/wallpaper/default.jpg` and are mapped to the
 * standard `.fpt` entry names (`background.jpg`, `title_image.png`, `font.ttf`, `nav_icon_*`) so
 * the regular [FolkThemeIO] asset importers and [ThemeSettingsMapping] apply them.
 *
 * Unlike a per-launch bootstrap, this runs only until [KEY_APPLIED] is persisted, so later user
 * changes to wallpaper, font or icons are never overwritten on restart. The interface skin is
 * pinned to COUI ([UiSkin.COUI], the second option in the style picker).
 */
object BuiltinThemeBootstrap {
    private const val TAG = "BuiltinThemeBootstrap"
    private const val PREFS = "settings"
    private const val KEY_APPLIED = "builtin_nailong_theme_applied_v1"
    private const val ASSET_DIR = "theme"
    private const val WALLPAPER_ASSET = "wallpaper/default.jpg"

    private val mutex = Mutex()

    fun isApplied(context: Context): Boolean =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getBoolean(KEY_APPLIED, false)

    /**
     * Applies the bundled theme if it has never been applied.
     * @return true when this call performed a fresh application (and persisted the marker).
     */
    suspend fun applyIfNeeded(context: Context): Boolean = mutex.withLock {
        if (isApplied(context)) return@withLock false
        val appContext = context.applicationContext
        val applied = runCatching { apply(appContext) }
            .onFailure { Log.w(TAG, "Bundled theme apply failed", it) }
            .isSuccess
        if (applied) {
            appContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit()
                .putBoolean(KEY_APPLIED, true)
                .commit()
        }
        applied
    }

    private suspend fun apply(context: Context) {
        val staging = withContext(Dispatchers.IO) {
            File(context.cacheDir, "builtin-theme-${UUID.randomUUID()}").also { dir ->
                check(dir.mkdirs() || dir.isDirectory) { "Cannot create staging dir" }
            }
        }
        try {
            val json = withContext(Dispatchers.IO) {
                context.assets.open("$ASSET_DIR/theme.json").bufferedReader(Charsets.UTF_8).use { reader ->
                    JSONObject(reader.readText())
                }.also { it.put(ThemeSettingsMapping.KEY_UI_STYLE, ThemeSettingsMapping.UI_STYLE_NATIVE) }
            }
            val files = withContext(Dispatchers.IO) {
                linkedMapOf<String, File>().apply {
                    fun stage(entryName: String, assetPath: String) {
                        val target = File(staging, entryName)
                        val ok = runCatching {
                            context.assets.open(assetPath).use { input ->
                                target.outputStream().use { output -> input.copyTo(output) }
                            }
                        }.isSuccess && target.isFile && target.length() > 0L
                        if (ok) put(entryName, target) else target.delete()
                    }
                    stage("background.jpg", WALLPAPER_ASSET)
                    stage("title_image.png", "$ASSET_DIR/title_hhsu.png")
                    stage("font.ttf", "$ASSET_DIR/font.ttf")
                    val icons = json.optJSONObject("navIcons")
                    icons?.keys()?.forEach { key ->
                        val name = icons.optString(key)
                        if (name.isNotBlank() && '/' !in name && '\\' !in name) {
                            stage(name, "$ASSET_DIR/$name")
                        }
                    }
                }
            }

            withContext(Dispatchers.IO) {
                ThemeValidation.validate(json, files)
                FolkThemeIO.applyAssets(context, json, files)
                ThemeSettingsMapping.applyColors(json)
                ThemeSettingsMapping.applyInterface(json)
                SettingsRepositoryImpl().apply {
                    uiSkin = UiSkin.COUI
                    supportLinksStyle = SupportLinksStyle.HIDDEN
                }
                ThemeMetadata.read(json).save(context)
                File(context.filesDir, "grid_working_card_background.jpg").delete()
            }

            // Reload in-memory holders on the main thread so first composition sees the theme.
            // SurfaceStore is updated before the final load() so it re-reads the cleared work card.
            withContext(Dispatchers.Main) {
                SurfaceStore.update(SurfaceRegistry.GRID_WORK_CARD) { it.copy(imageUri = null, enabled = false) }
                SurfaceStore.save(context)
                WallpaperConfig.load(context)
                FontConfig.load(context)
                VisualMediaConfig.load(context)
                BottomBarIconConfig.notifyChanged()
            }

            // Language goes last: Android 13+ may recreate the activity when locale changes.
            val tags = json.optString("appLanguage", "")
            withContext(Dispatchers.Main) {
                ThemeLanguage.setTags(context, tags)
            }
        } finally {
            withContext(Dispatchers.IO) { staging.deleteRecursively() }
        }
    }
}
