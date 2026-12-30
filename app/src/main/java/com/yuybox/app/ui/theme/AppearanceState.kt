package com.yuybox.app.ui.theme

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import android.net.Uri
import android.os.Build
import android.util.AtomicFile
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.foundation.Canvas
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import kotlin.math.roundToInt

/** Device-local file, never included in the application's export/sync payload. */
internal class AppearanceState(context: Context) {
    private val app = context.applicationContext
    private val prefs = app.getSharedPreferences("yuybox_appearance", Context.MODE_PRIVATE)
    private val photo = AtomicFile(File(app.noBackupFilesDir, "appearance-background.jpg"))

    var palette by mutableStateOf(AppearancePalette.fromStoredPreference(prefs.getString("palette", null)))
        private set
    private var dynamicBase by mutableStateOf(AppearancePalette.fromWire(prefs.getString("dynamic_base", null))
        ?: AppearancePalette.LIQUID_GLASS)
    val activePalette: AppearancePalette get() = palette ?: dynamicBase
    private var committedOpacity by mutableIntStateOf(prefs.getInt("opacity", DEFAULT_GLASS_OPACITY)
        .coerceIn(MIN_GLASS_OPACITY, MAX_GLASS_OPACITY))
    private var previewOpacity by mutableStateOf<Int?>(null)
    val opacity: Int get() = previewOpacity ?: committedOpacity
    var photoVersion by mutableIntStateOf(0)
        private set
    var changingPhoto by mutableStateOf(false)
        private set
    var photoError by mutableStateOf(false)
        private set

    fun selectPalette(value: AppearancePalette) {
        palette = value
        prefs.edit().putString("palette", value.wire).apply()
    }

    fun followSystemPalette() {
        dynamicBase = activePalette
        palette = null
        prefs.edit().putString("palette", "dynamic").putString("dynamic_base", dynamicBase.wire).apply()
    }

    fun previewOpacity(value: Int) {
        previewOpacity = value.coerceIn(MIN_GLASS_OPACITY, MAX_GLASS_OPACITY)
    }

    fun commitOpacity() {
        val next = previewOpacity ?: return
        committedOpacity = next
        previewOpacity = null
        prefs.edit().putInt("opacity", next).apply()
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
    val photo by produceState<ImageBitmap?>(null, appearance, version) { value = appearance.readPhoto() }
    val scheme = MaterialTheme.colorScheme
    val glass = LocalGlass.current
    var dimensions by remember { mutableStateOf(IntSize.Zero) }
    var origin by remember { mutableStateOf(Offset.Zero) }
    val scene = WallpaperScene(
        appearanceBackdropColors(appearance.activePalette, scheme, glass.dark), glass.dark,
        appearance.activePalette == AppearancePalette.PURE_WHITE,
        photo, glass.photoScrim(scheme), dimensions, origin,
        scheme.primary, scheme.tertiary,
    )
    val density = androidx.compose.ui.platform.LocalDensity.current.density
    // A new theme or photo must never show a sample of the previous one, even during decoding.
    val sample = androidx.compose.runtime.key(scene, density) {
        produceState<ImageBitmap?>(null) { value = frostedSample(scene, density) }.value
    }
    Box(Modifier.fillMaxSize().onGloballyPositioned { dimensions=it.size; origin=it.positionInRoot() }) {
        Canvas(Modifier.matchParentSize()) { paintWallpaper(scene) }
        CompositionLocalProvider(LocalWallpaper provides scene, LocalFrostedSample provides sample) { content(photo != null) }
    }
}
