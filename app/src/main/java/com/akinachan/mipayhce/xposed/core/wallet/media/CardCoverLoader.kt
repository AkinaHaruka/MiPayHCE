package com.akinachan.mipayhce.xposed.core.wallet.media

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Shader
import android.os.ParcelFileDescriptor
import android.util.Log
import android.util.LruCache
import androidx.core.graphics.ColorUtils
import com.akinachan.mipayhce.data.constants.SharedConstants
import com.akinachan.mipayhce.data.model.InjectedHceCard
import com.akinachan.mipayhce.enhance.EnhanceServiceClient
import com.akinachan.mipayhce.enhance.ResolvedEnhancedCard
import com.akinachan.mipayhce.xposed.MiPayHceModule
import io.github.libxposed.api.XposedModule
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.Executors

/**
 * Pure Bitmap cover loader for injected and extended HCE cards.
 * Performs remote file decoding, 3-tier enhanced cover resolution, LruCache memoization,
 * disk caching, and gradient fallback generation without any View/Drawable/Icon coupling.
 */
internal class CardCoverLoader(private val module: XposedModule) {

    private val coverCache = object : LruCache<String, Bitmap>(16) {}

    fun evictAll() {
        coverCache.evictAll()
    }

    fun loadStandardCover(card: InjectedHceCard): Bitmap {
        val cacheKey = "${card.id}_${card.coverFileName}_${card.accentColor}"
        coverCache.get(cacheKey)?.let { if (!it.isRecycled) return it }

        val fileName = card.coverFileName
        if (!fileName.isNullOrBlank()) {
            decodeRemoteCover(fileName)?.let { decoded ->
                coverCache.put(cacheKey, decoded)
                return decoded
            }
        }

        val fallback = createGradientCover(card.accentColor)
        coverCache.put(cacheKey, fallback)
        return fallback
    }

    fun loadEnhancedCover(context: Context, resolved: ResolvedEnhancedCard): Bitmap {
        val cacheKey = "enh_${resolved.syntheticAid}_${resolved.card.coverUri}_${resolved.effectiveAccentColor}"
        coverCache.get(cacheKey)?.let { if (!it.isRecycled) return it }

        val serviceKey = resolved.service.serviceKey
        val cardId = resolved.card.cardId
        val coverUri = resolved.card.coverUri

        if (!coverUri.isNullOrBlank()) {
            // Tier 1: live read from target ContentProvider
            val decoded = EnhanceServiceClient.decodeCoverFromUri(context, coverUri)
            if (decoded != null) {
                coverCache.put(cacheKey, decoded)
                persistEnhancedCoverAsync(context, serviceKey, cardId, decoded)
                return decoded
            }

            // Tier 2: wallet local disk cache from previous live/background fetch
            loadEnhancedCoverFromDisk(context, serviceKey, cardId)?.let { diskBmp ->
                coverCache.put(cacheKey, diskBmp)
                return diskBmp
            }

            // Tier 3: remote cover synced by MiPayHCE main app via XposedService
            val remoteFileName = SharedConstants.enhancedCoverFileName(serviceKey, cardId)
            decodeRemoteCover(remoteFileName)?.let { remoteBmp ->
                coverCache.put(cacheKey, remoteBmp)
                return remoteBmp
            }

            // Avoid pinning gradient fallback in coverCache when coverUri was requested so
            // subsequent draws pick up real covers as soon as background wake finishes.
            return createGradientCover(resolved.effectiveAccentColor)
        }

        val fallback = createGradientCover(resolved.effectiveAccentColor)
        coverCache.put(cacheKey, fallback)
        return fallback
    }

    private fun decodeRemoteCover(fileName: String): Bitmap? {
        return try {
            val pfd: ParcelFileDescriptor = module.openRemoteFile(fileName)
            pfd.use { descriptor ->
                ParcelFileDescriptor.AutoCloseInputStream(descriptor).use { stream ->
                    BitmapFactory.decodeStream(stream)
                }
            }
        } catch (t: Throwable) {
            module.log(Log.WARN, MiPayHceModule.TAG, "Could not load remote cover $fileName", t)
            null
        }
    }

    private fun createGradientCover(accentColor: Int): Bitmap {
        val w = SharedConstants.COVER_WIDTH
        val h = SharedConstants.COVER_HEIGHT
        val bitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        val start = ColorUtils.blendARGB(accentColor, Color.WHITE, 0.14f)
        val end = ColorUtils.blendARGB(accentColor, Color.BLACK, 0.35f)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            shader = LinearGradient(0f, 0f, w.toFloat(), h.toFloat(), start, end, Shader.TileMode.CLAMP)
        }
        canvas.drawRect(0f, 0f, w.toFloat(), h.toFloat(), paint)
        return bitmap
    }

    companion object {
        private const val DISK_CACHE_DIR = "mipay_hce_enh_covers"

        private val diskWriteExecutor = Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "MiPayHCE-CoverCache").apply { isDaemon = true }
        }

        private fun coverCacheFile(context: Context, serviceKey: String, cardId: String): File {
            val appCtx = context.applicationContext ?: context
            val dir = File(appCtx.cacheDir, DISK_CACHE_DIR)
            if (!dir.exists()) dir.mkdirs()
            return File(dir, SharedConstants.enhancedCoverFileName(serviceKey, cardId))
        }

        fun persistEnhancedCoverSync(context: Context, serviceKey: String, cardId: String, bitmap: Bitmap) {
            if (bitmap.isRecycled) return
            try {
                val file = coverCacheFile(context, serviceKey, cardId)
                val tmp = File(file.parentFile, "${file.name}.tmp")
                FileOutputStream(tmp).use { out ->
                    bitmap.compress(Bitmap.CompressFormat.JPEG, 90, out)
                }
                if (!tmp.renameTo(file)) {
                    tmp.copyTo(file, overwrite = true)
                    tmp.delete()
                }
            } catch (_: Throwable) {
            }
        }

        fun persistEnhancedCoverAsync(context: Context, serviceKey: String, cardId: String, bitmap: Bitmap) {
            val appCtx = context.applicationContext ?: context
            diskWriteExecutor.execute {
                persistEnhancedCoverSync(appCtx, serviceKey, cardId, bitmap)
            }
        }

        fun loadEnhancedCoverFromDisk(context: Context, serviceKey: String, cardId: String): Bitmap? {
            return try {
                val file = coverCacheFile(context, serviceKey, cardId)
                if (!file.isFile || file.length() <= 0L) return null
                BitmapFactory.decodeFile(file.absolutePath)
            } catch (_: Throwable) {
                null
            }
        }
    }
}
