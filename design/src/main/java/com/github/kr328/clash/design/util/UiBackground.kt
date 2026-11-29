package com.github.kr328.clash.design.util

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import com.github.kr328.clash.design.model.WallpaperPlaybackMode
import com.github.kr328.clash.design.util.wallpaper.WALLPAPER_DEFAULT_INTERVAL_SECONDS
import com.github.kr328.clash.design.util.wallpaper.WALLPAPER_MANIFEST_NAME
import com.github.kr328.clash.design.util.wallpaper.WALLPAPER_MAX_PACK_BYTES
import com.github.kr328.clash.design.util.wallpaper.WallpaperItem
import com.github.kr328.clash.design.util.wallpaper.WallpaperManifest
import com.github.kr328.clash.design.util.wallpaper.WallpaperPackCodec
import com.github.kr328.clash.design.util.wallpaper.safeWallpaperFileName
import kotlinx.serialization.json.Json
import java.io.File
import java.lang.ref.WeakReference
import java.util.UUID
import kotlin.random.Random

/** 应用自定义背景图库：多图、随机轮换、WebDAV 包，行为对齐看板 Wallpaper library。 */
object UiBackground {
    const val FILE_NAME = "ui_background"
    const val DIR_NAME = "ui_backgrounds"
    const val MANIFEST_NAME = WALLPAPER_MANIFEST_NAME
    const val PACK_FILE_NAME = "clash-ui-wallpapers.zip"
    const val REMOTE_DIR = "clash-verge-rev-backup"
    const val DEFAULT_OVERLAY_PERCENT = 40
    const val MAX_OVERLAY_PERCENT = 70
    const val DEFAULT_CARD_OPACITY_PERCENT = 100
    const val MIN_CARD_OPACITY_PERCENT = 35
    const val DEFAULT_INTERVAL_SECONDS = WALLPAPER_DEFAULT_INTERVAL_SECONDS
    const val MAX_PACK_BYTES = WALLPAPER_MAX_PACK_BYTES

    val overlayPercents = arrayOf(0, 20, DEFAULT_OVERLAY_PERCENT, 60)
    val cardOpacityPercents = arrayOf(DEFAULT_CARD_OPACITY_PERCENT, 85, 70, 50)
    val intervalOptions = arrayOf(30, 60, 300, 900, 3600)

    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val mainHandler = Handler(Looper.getMainLooper())
    private val imageViews = mutableListOf<WeakReference<ImageView>>()
    private val chromeViews = mutableListOf<WeakReference<View>>()
    private val rotateRunnable = Runnable { rotateIfNeeded() }

    @Volatile
    private var cachedCover: Bitmap? = null

    @Volatile
    private var cachedFrost: Bitmap? = null

    @Volatile
    private var cachedCoverId: String = ""

    @Volatile
    private var cachedManifest: WallpaperManifest? = null

    @Volatile
    private var legacyChecked: Boolean = false

    fun dir(context: Context): File = File(context.filesDir, DIR_NAME)

    fun file(context: Context): File = File(context.filesDir, FILE_NAME)

    fun exists(context: Context): Boolean = loadManifest(context).items.isNotEmpty()

    fun count(context: Context): Int = loadManifest(context).items.size

    fun overlayColor(context: Context, percent: Int): Int {
        val clamped = percent.coerceIn(0, MAX_OVERLAY_PERCENT)
        val alpha = (clamped * 255 / 100f).toInt().coerceIn(0, 255)
        val base = context.resolveThemedColor(android.R.attr.windowBackground)
        return Color.argb(alpha, Color.red(base), Color.green(base), Color.blue(base))
    }

    fun cardSurfaceAlpha(context: Context, opacityPercent: Int): Int {
        if (!exists(context)) return 255
        val clamped = opacityPercent.coerceIn(MIN_CARD_OPACITY_PERCENT, DEFAULT_CARD_OPACITY_PERCENT)
        return (clamped * 255 / 100f).toInt().coerceIn(0, 255)
    }

    fun playbackMode(context: Context): WallpaperPlaybackMode {
        return if (loadManifest(context).playback.equals("random", ignoreCase = true)) {
            WallpaperPlaybackMode.Random
        } else {
            WallpaperPlaybackMode.Fixed
        }
    }

    fun setPlaybackMode(context: Context, mode: WallpaperPlaybackMode) {
        val current = loadManifest(context)
        saveManifest(
            context,
            current.copy(playback = if (mode == WallpaperPlaybackMode.Random) "random" else "fixed"),
        )
        scheduleRotation(context)
    }

    fun intervalSeconds(context: Context): Int {
        val value = loadManifest(context).intervalSeconds
        return if (intervalOptions.contains(value)) value else DEFAULT_INTERVAL_SECONDS
    }

    fun setIntervalSeconds(context: Context, seconds: Int) {
        val clamped = if (intervalOptions.contains(seconds)) seconds else DEFAULT_INTERVAL_SECONDS
        saveManifest(context, loadManifest(context).copy(intervalSeconds = clamped))
        scheduleRotation(context)
    }

    fun wrap(context: Context, content: View, overlayPercent: Int): View {
        val image = decodeCover(context) ?: return content
        val frame = FrameLayout(context).apply {
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            )
        }
        val imageView = ImageView(context).apply {
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
            )
            scaleType = ImageView.ScaleType.CENTER_CROP
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            setImageBitmap(image)
        }
        watchImage(imageView)
        frame.addView(imageView)
        if (overlayPercent > 0) {
            frame.addView(View(context).apply {
                layoutParams = FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.MATCH_PARENT,
                )
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                setBackgroundColor(overlayColor(context, overlayPercent))
            })
        }
        content.layoutParams = FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT,
            FrameLayout.LayoutParams.MATCH_PARENT,
        )
        (content.parent as? ViewGroup)?.removeView(content)
        frame.addView(content)
        WallpaperReadability.install(content)
        scheduleRotation(context)
        return frame
    }

    fun import(context: Context, uri: Uri): Boolean {
        val destDir = dir(context).apply { mkdirs() }
        val id = UUID.randomUUID().toString().replace("-", "")
        val tmp = File(context.cacheDir, "$DIR_NAME-$id.tmp")
        return try {
            context.contentResolver.openInputStream(uri)?.use { input ->
                tmp.outputStream().use { output -> input.copyTo(output) }
            } ?: return false
            if (!isValidWallpaperImage(tmp)) {
                tmp.delete()
                return false
            }
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(tmp.absolutePath, bounds)
            val ext = guessExt(bounds.outMimeType)
            val fileName = "$id.$ext"
            tmp.copyTo(File(destDir, fileName), overwrite = true)
            val current = loadManifest(context)
            val items = current.items + WallpaperItem(id = id, fileName = fileName)
            saveManifest(
                context,
                current.copy(
                    items = items,
                    activeId = current.activeId.ifBlank { id },
                ),
            )
            invalidateCache()
            true
        } catch (_: Exception) {
            false
        } finally {
            tmp.delete()
        }
    }

    fun clear(context: Context) {
        dir(context).deleteRecursively()
        file(context).delete()
        invalidateCache()
        mainHandler.removeCallbacks(rotateRunnable)
        notifyViews(null)
    }

    fun encodePack(context: Context): ByteArray? {
        return WallpaperPackCodec.encode(dir(context), loadManifest(context))
    }

    fun applyPack(context: Context, bytes: ByteArray): Boolean {
        return try {
            WallpaperPackCodec.apply(
                filesDir = context.filesDir,
                liveDirectoryName = DIR_NAME,
                bytes = bytes,
                validateImage = ::isValidWallpaperImage,
            ).also { applied ->
                if (applied) invalidateCache()
            }
        } catch (_: Exception) {
            false
        }
    }

    fun frostedCover(context: Context): Bitmap? {
        decodeCover(context) ?: return null
        return cachedFrost
    }

    fun watchChrome(view: View) {
        pruneGone(chromeViews)
        chromeViews.add(WeakReference(view))
    }

    fun scheduleRotation(context: Context) {
        mainHandler.removeCallbacks(rotateRunnable)
        val manifest = loadManifest(context)
        if (!manifest.playback.equals("random", ignoreCase = true) || manifest.items.size < 2) {
            return
        }
        val delay = (intervalSeconds(context) * 1000L).coerceAtLeast(5_000L)
        mainHandler.postDelayed(rotateRunnable, delay)
    }

    private fun rotateIfNeeded() {
        val context = imageViews.firstNotNullOfOrNull { it.get()?.context?.applicationContext }
            ?: chromeViews.firstNotNullOfOrNull { it.get()?.context?.applicationContext }
            ?: return
        val manifest = loadManifest(context)
        if (!manifest.playback.equals("random", ignoreCase = true) || manifest.items.size < 2) {
            return
        }
        val current = resolveActive(manifest)
        var next = current
        var guard = 0
        while (next.id == current.id && guard < 8) {
            next = manifest.items[Random.nextInt(manifest.items.size)]
            guard++
        }
        saveManifest(context, manifest.copy(activeId = next.id))
        invalidateCache()
        notifyViews(decodeCover(context))
        scheduleRotation(context)
    }

    private fun watchImage(view: ImageView) {
        pruneGone(imageViews)
        imageViews.add(WeakReference(view))
    }

    private fun notifyViews(bitmap: Bitmap?) {
        pruneGone(imageViews)
        pruneGone(chromeViews)
        imageViews.forEach { ref ->
            ref.get()?.let { view ->
                if (bitmap != null) view.setImageBitmap(bitmap)
            }
        }
        chromeViews.forEach { it.get()?.invalidate() }
    }

    private fun <T> pruneGone(list: MutableList<WeakReference<T>>) {
        val iterator = list.iterator()
        while (iterator.hasNext()) {
            if (iterator.next().get() == null) iterator.remove()
        }
    }

    private fun decodeCover(context: Context): Bitmap? {
        migrateLegacy(context)
        val manifest = loadManifest(context)
        val active = resolveActive(manifest)
        if (active.id.isEmpty()) return null
        val fileName = safeWallpaperFileName(active.fileName) ?: return null
        if (cachedCover != null && cachedCoverId == active.id) return cachedCover
        val destDir = dir(context)
        val target = File(destDir, fileName)
        if (target.canonicalFile.parentFile?.canonicalFile != destDir.canonicalFile) return null
        if (!target.isFile || target.length() <= 0L) return null
        val metrics = context.resources.displayMetrics
        val reqW = metrics.widthPixels.coerceAtLeast(1)
        val reqH = metrics.heightPixels.coerceAtLeast(1)
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(target.absolutePath, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        var sample = 1
        while (bounds.outWidth / sample > reqW * 2 || bounds.outHeight / sample > reqH * 2) {
            sample *= 2
        }
        val decoded = BitmapFactory.decodeFile(
            target.absolutePath,
            BitmapFactory.Options().apply { inSampleSize = sample },
        ) ?: return null
        cachedCover = decoded
        cachedFrost = Bitmap.createScaledBitmap(
            decoded,
            (decoded.width / 8).coerceAtLeast(1),
            (decoded.height / 8).coerceAtLeast(1),
            true,
        )
        cachedCoverId = active.id
        return decoded
    }

    private fun invalidateCache() {
        cachedCover = null
        cachedFrost = null
        cachedCoverId = ""
        cachedManifest = null
    }

    private fun isValidWallpaperImage(file: File): Boolean {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.absolutePath, bounds)
        return bounds.outWidth > 0 && bounds.outHeight > 0
    }

    private fun loadManifest(context: Context): WallpaperManifest {
        cachedManifest?.let { return it }
        synchronized(this) {
            cachedManifest?.let { return it }
            if (!legacyChecked) {
                legacyChecked = true
                migrateLegacy(context)
            }
            val file = File(dir(context), MANIFEST_NAME)
            val loaded = if (!file.isFile) {
                WallpaperManifest()
            } else {
                try {
                    json.decodeFromString(WallpaperManifest.serializer(), file.readText())
                } catch (_: Exception) {
                    WallpaperManifest()
                }
            }
            cachedManifest = loaded
            return loaded
        }
    }

    private fun saveManifest(context: Context, manifest: WallpaperManifest) {
        val destDir = dir(context).apply { mkdirs() }
        File(destDir, MANIFEST_NAME).writeText(
            json.encodeToString(WallpaperManifest.serializer(), manifest),
        )
        cachedManifest = manifest
    }

    private fun resolveActive(manifest: WallpaperManifest): WallpaperItem {
        if (manifest.items.isEmpty()) return WallpaperItem("", "")
        return manifest.items.find { it.id == manifest.activeId } ?: manifest.items.first()
    }

    private fun migrateLegacy(context: Context) {
        val legacy = file(context)
        if (!legacy.isFile || legacy.length() <= 0L) return
        val destDir = dir(context)
        if (File(destDir, MANIFEST_NAME).isFile) {
            legacy.delete()
            return
        }
        destDir.mkdirs()
        val id = "legacy"
        val fileName = "$id.jpg"
        legacy.copyTo(File(destDir, fileName), overwrite = true)
        saveManifest(
            context,
            WallpaperManifest(
                items = listOf(WallpaperItem(id = id, fileName = fileName)),
                activeId = id,
            ),
        )
        legacy.delete()
    }

    private fun guessExt(mime: String?): String {
        return when (mime?.lowercase()) {
            "image/png" -> "png"
            "image/webp" -> "webp"
            "image/gif" -> "gif"
            "image/bmp", "image/x-ms-bmp" -> "bmp"
            else -> "jpg"
        }
    }
}
