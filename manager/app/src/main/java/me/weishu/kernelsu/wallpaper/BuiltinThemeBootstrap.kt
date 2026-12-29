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
 * standard `.fpt` entry names (`background.jpg`, `title_image.png`, `font.ttf`, `nav_icon_*`,
 * `grid_working_card_background.jpg`) so the regular [FolkThemeIO] asset importers and
 * [ThemeSettingsMapping] apply them.
 *
 * Unlike a per-launch bootstrap, this runs only until [KEY_APPLIED] is persisted, so later user
 * changes to wallpaper, font or icons are never overwritten on restart. The interface skin is
 * pinned to COUI ([UiSkin.COUI], the second option in the style picker).
 */
object BuiltinThemeBootstrap {
    private const val TAG = "BuiltinThemeBootstrap"
    private const val PREFS = "settings"
    private const val KEY_APPLIED = "builtin_nailong_theme_applied_v1"
    private const val KEY_WORK_CARD_APPLIED = "builtin_nailong_work_card_applied_v1"
    private const val KEY_CLEANUP_APPLIED = "builtin_nailong_cleanup_v2"
    private const val ASSET_DIR = "theme"
    private const val WALLPAPER_ASSET = "wallpaper/default.jpg"
    private const val WORK_CARD_ASSET = "$ASSET_DIR/grid_working_card_background.jpg"
    private const val WORK_CARD_PREFS = "wallpaper_surfaces"
    private const val WORK_CARD_IMAGE_KEY = "surface.layout.grid.workCard.image"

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
                // The bundled theme already carries the work-card image.
                .putBoolean(KEY_WORK_CARD_APPLIED, true)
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
                    stage("grid_working_card_background.jpg", WORK_CARD_ASSET)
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
            }

            // Reload in-memory holders on the main thread so first composition sees the theme.
            withContext(Dispatchers.Main) {
                WallpaperConfig.load(context)
                FontConfig.load(context)
                VisualMediaConfig.load(context)
                BottomBarIconConfig.notifyChanged()
            }

            // 默认使用系统字体、跟随系统语言，并隐藏首页内核完整版本与钩子类型。
            applyCleanDefaults(context)
        } finally {
            withContext(Dispatchers.IO) { staging.deleteRecursively() }
        }
    }

    /**
     * One-time upgrade for installations that already applied v1 of the theme before the work-card
     * image was bundled: copies the asset in and points the grid work-card surface at it.
     */
    suspend fun applyWorkCardIfNeeded(context: Context): Boolean = mutex.withLock {
        val appContext = context.applicationContext
        val prefs = appContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (!isApplied(appContext) || prefs.getBoolean(KEY_WORK_CARD_APPLIED, false)) {
            return@withLock false
        }
        val applied = runCatching {
            val asset = withContext(Dispatchers.IO) {
                File(appContext.cacheDir, "builtin-work-card.jpg").also { file ->
                    appContext.assets.open(WORK_CARD_ASSET).use { input ->
                        file.outputStream().use { output -> input.copyTo(output) }
                    }
                }
            }
            try {
                withContext(Dispatchers.Main) {
                    WallpaperManager.saveSurfaceImage(
                        appContext,
                        SurfaceRegistry.GRID_WORK_CARD,
                        android.net.Uri.fromFile(asset),
                        enableParent = false,
                        validateImage = false,
                    )
                    SurfaceStore.update(SurfaceRegistry.GRID_WORK_CARD) { current ->
                        current.copy(
                            enabled = true,
                            opacity = 1f,
                            dim = 0.1f,
                            dualOpacity = false,
                            dualDim = false,
                            dayOpacity = 1f,
                            nightOpacity = 1f,
                            dayDim = 0.1f,
                            nightDim = 0.1f,
                            flags = setOf(
                                me.weishu.kernelsu.wallpaper.surface.SurfaceFlag.HideIcon,
                            ),
                        )
                    }
                    SurfaceStore.save(appContext)
                    WallpaperConfig.load(appContext)
                }
            } finally {
                withContext(Dispatchers.IO) { asset.delete() }
            }
        }.onFailure { Log.w(TAG, "Bundled work-card image apply failed", it) }.isSuccess
        if (applied) {
            prefs.edit().putBoolean(KEY_WORK_CARD_APPLIED, true).commit()
        }
        applied
    }

    /**
     * One-time cleanup: system font, follow-system language (no more "喵"), and hide the
     * full kernel version and hook type rows on the home info card.
     */
    suspend fun applyCleanDefaultsIfNeeded(context: Context): Boolean = mutex.withLock {
        val appContext = context.applicationContext
        if (appContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getBoolean(KEY_CLEANUP_APPLIED, false)) {
            return@withLock false
        }
        applyCleanDefaults(appContext)
        true
    }

    private fun applyCleanDefaults(context: Context) {
        val settings = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (settings.getBoolean(KEY_CLEANUP_APPLIED, false)) return
        FontConfig.setFontMode(context, me.weishu.kernelsu.ui.theme.FontMode.SYSTEM_DEFAULT)
        settings.edit()
            .putBoolean("hide_home_kernel_full_version", true)
            .putBoolean("hide_home_hook_type", true)
            .putBoolean(KEY_CLEANUP_APPLIED, true)
            .commit()
        // 最后恢复跟随系统语言（Android 13+ 会由系统重建界面）
        ThemeLanguage.setTags(context, "")
    }
}
