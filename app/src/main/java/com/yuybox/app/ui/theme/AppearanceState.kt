package com.yuybox.app.ui.theme

import android.content.Context
import android.content.SharedPreferences
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import android.net.Uri
import android.os.Build
import android.util.AtomicFile
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.runtime.key
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.foundation.Canvas
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import kotlin.math.roundToInt

/** Device-local file, never included in the application's export/sync payload. */
internal class AppearanceState(
    context: Context,
    private val prefs: SharedPreferences = context.applicationContext.getSharedPreferences("yuybox_appearance", Context.MODE_PRIVATE),
) {
    private val app = context.applicationContext
    private val photo = AtomicFile(File(app.noBackupFilesDir, "appearance-background.jpg"))

    private var storedPalette by mutableStateOf(AppearancePalette.fromStoredPreference(prefs.getString("palette", null)))
    private var dynamicBase by mutableStateOf(AppearancePalette.fromWire(prefs.getString("dynamic_base", null))
        ?: AppearancePalette.LIQUID_GLASS)
    var preview by mutableStateOf<AppearancePalette?>(null)
        private set
    val palette: AppearancePalette? get() = preview ?: storedPalette
    val activePalette: AppearancePalette get() = palette ?: dynamicBase
    private val clear get() = activePalette == AppearancePalette.TRANSPARENT
    private val keyPrefix get() = if (clear) "transparent_" else ""
    var options by mutableStateOf(readOptions())
        private set
    // The transparent palette has its own photo and card settings. Keep both drafts in memory
    // while comparing palettes, but only persist the one the user confirms.
    private var otherDraft: AppearanceOptions? = null
    val opacity: Int get() = options.opacity
    var photoVersion by mutableIntStateOf(0)
        private set
    var changingPhoto by mutableStateOf(false)
        private set
    var photoError by mutableStateOf(false)
        private set

    private fun readOptions(): AppearanceOptions {
        val defaults = AppearanceOptions.defaults(clear)
        val argb = prefs.getInt("accent", 0)
        return AppearanceOptions(
            opacity = prefs.getInt(keyPrefix + "opacity", defaults.opacity),
            photoBlur = prefs.getInt(keyPrefix + "photo_blur", defaults.photoBlur),
            dim = prefs.getInt(keyPrefix + "photo_dim", defaults.dim),
            cardBlur = prefs.getInt(keyPrefix + "card_blur", defaults.cardBlur),
            corners = CornerSize.fromWire(prefs.getString("corners", null)),
            compactNodes = prefs.getBoolean("compact_nodes", false),
            accent = if (argb ushr 24 == 255) Color(argb) else null,
        ).clamped(clear)
    }

    private fun SharedPreferences.Editor.writeOptions() =
        putInt(keyPrefix + "opacity", options.opacity)
            .putInt(keyPrefix + "photo_blur", options.photoBlur)
            .putInt(keyPrefix + "photo_dim", options.dim)
            .putInt(keyPrefix + "card_blur", options.cardBlur)
            .putString("corners", options.corners.wire)
            .putBoolean("compact_nodes", options.compactNodes)
            .putInt("accent", options.accent?.toArgb() ?: 0)

    fun updateOptions(value: AppearanceOptions, finished: Boolean = true) {
        options = value.clamped(clear)
        if (finished && preview == null) prefs.edit().writeOptions().apply()
    }

    fun previewPalette(value: AppearancePalette) {
        val previousClear = clear
        preview = value
        if (clear != previousClear) {
            val previous = options
            options = (otherDraft ?: readOptions()).copy(
                corners = previous.corners, compactNodes = previous.compactNodes, accent = previous.accent,
            )
            otherDraft = previous
        }
    }

    private fun endPreview() {
        preview = null
        otherDraft = null
    }

    fun cancelPreview() {
        endPreview()
        options = readOptions()
    }

    fun selectPalette(value: AppearancePalette) {
        val useDraft = preview == value
        storedPalette = value
        endPreview()
        val edit = prefs.edit().putString("palette", value.wire)
        if (useDraft) edit.writeOptions() else options = readOptions()
        edit.apply()
    }

    fun followSystemPalette() {
        dynamicBase = activePalette
        storedPalette = null
        endPreview()
        options = readOptions()
        prefs.edit().putString("palette", "dynamic").putString("dynamic_base", dynamicBase.wire).apply()
    }

    suspend fun readPhoto(): ImageBitmap? = withContext(Dispatchers.IO) {
        photoEdit.withLock {
            try {
                photo.openRead().use { BitmapFactory.decodeStream(it)?.asImageBitmap() }
            } catch (_: IOException) {
                // First install, deleted or damaged file: retain the palette backdrop.
                null
            }
        }
    }

    suspend fun replacePhoto(uri: Uri) = changePhoto { importPhoto(uri) }

    suspend fun resetPhoto() = changePhoto {
        photoEdit.withLock {
            withContext(Dispatchers.IO) { photo.delete() }
            photoVersion++
        }
        true
    }

    private suspend fun changePhoto(change: suspend () -> Boolean) {
        if (changingPhoto) return
        changingPhoto = true
        photoError = false
        try {
            photoError = !change()
        } finally {
            changingPhoto = false
        }
    }

    private suspend fun importPhoto(uri: Uri): Boolean = photoEdit.withLock {
        val written = withContext(Dispatchers.IO) {
            try {
                val bitmap = decode(uri) ?: return@withContext false
                try {
                    val output = photo.startWrite()
                    try {
                        if (!bitmap.compress(Bitmap.CompressFormat.JPEG, 88, output)) throw IOException("Image encoding failed")
                        photo.finishWrite(output)
                    } catch (error: Exception) {
                        photo.failWrite(output)
                        throw error
                    }
                } finally {
                    bitmap.recycle()
                }
                true
            } catch (_: IOException) {
                false
            } catch (_: SecurityException) {
                false
            } catch (_: IllegalArgumentException) {
                false
            }
        }
        if (written) photoVersion++
        written
    }

    private fun decode(uri: Uri): Bitmap? {
        val resolver = app.contentResolver
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            return ImageDecoder.decodeBitmap(ImageDecoder.createSource(resolver, uri)) { decoder, info, _ ->
                val size = info.size
                val scale = minOf(1f, PHOTO_EDGE_LIMIT.toFloat() / maxOf(size.width, size.height))
                decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                decoder.setTargetSize((size.width * scale).roundToInt().coerceAtLeast(1),
                    (size.height * scale).roundToInt().coerceAtLeast(1))
            }
        }
        val options = BitmapFactory.Options().apply {
            inJustDecodeBounds = true
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        resolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, options) }
        if (options.outWidth <= 0 || options.outHeight <= 0) return null
        var sample = 1
        while (maxOf(options.outWidth, options.outHeight) / sample > PHOTO_EDGE_LIMIT) sample *= 2
        options.inJustDecodeBounds = false
        options.inSampleSize = sample
        return resolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, options) }
    }

    private companion object {
        const val PHOTO_EDGE_LIMIT = 2048
        val photoEdit = Mutex()
    }
}

@Composable
internal fun AppearanceBackdrop(appearance: AppearanceState, content: @Composable (hasPhoto: Boolean) -> Unit) {
    val version = appearance.photoVersion
    val photo = key(appearance, version) { produceState<ImageBitmap?>(null) { value = appearance.readPhoto() }.value }
    val options = appearance.options
    val scheme = MaterialTheme.colorScheme
    val glass = LocalGlass.current
    var dimensions by remember { mutableStateOf(IntSize.Zero) }
    var origin by remember { mutableStateOf(Offset.Zero) }
    val scene = WallpaperScene(
        appearanceBackdropColors(appearance.activePalette, scheme, glass.dark), glass.dark,
        appearance.activePalette == AppearancePalette.PURE_WHITE,
        photo, glass.photoScrim(scheme), dimensions, origin,
        scheme.primary, scheme.tertiary, dim = if (photo == null) 0 else options.dim,
    )
    val density = LocalDensity.current.density
    val backdropBlur = if (photo == null) 0 else options.photoBlur
    // Dimming, scrims and screen position only affect composition. Dragging a slider must not
    // discard the current photo or start another pair of blurs for each tint change.
    val source = scene.sampleSource()
    val backdrop = rememberBlurredScene(source, density, backdropBlur)
    // An extra local blur must never reveal a sharper copy than the intentionally blurred photo.
    val frost = if (options.cardBlur == 0) 0 else backdropBlur + options.cardBlur
    val card = rememberBlurredScene(source, density, frost)
    val frame = scene.displayFrame(backdropBlur, backdrop, card)
    val typography = MaterialTheme.typography
    val photoType = remember(typography, glass.dark, density, glass.clear, photo != null) {
        if (glass.clear && photo != null) typography.withPhotoHalo(glass.photoInkHalo(), density) else typography
    }
    Box(Modifier.fillMaxSize().onGloballyPositioned { dimensions = it.size; origin = it.positionInRoot() }) {
        Canvas(Modifier.matchParentSize()) { paintWallpaper(frame.scene, frame.backdrop) }
        CompositionLocalProvider(LocalWallpaper provides frame.scene, LocalFrostedSample provides frame.card) {
            MaterialTheme(typography = photoType) { content(photo != null) }
        }
    }
}

@Composable
internal fun rememberBlurredScene(scene: WallpaperScene, density: Float, blur: Int): WallpaperSample? {
    if (blur == 0) return null
    // Keep the previous radius during a drag. The transparent preset owns a separate blur
    // setting, so neither its backdrop nor its card sample may survive a preset switch.
    return key(scene, density, LocalGlass.current.clear) {
        produceState<WallpaperSample?>(null, blur) {
            value = frostedSample(scene, density, blur)?.let { WallpaperSample(it, blur) }
        }.value
    }
}
