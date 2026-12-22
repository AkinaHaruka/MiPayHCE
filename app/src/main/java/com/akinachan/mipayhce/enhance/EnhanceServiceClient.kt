package com.akinachan.mipayhce.enhance

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Rect
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.util.Log
import com.akinachan.mipayhce.data.constants.SharedConstants
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

object EnhanceServiceClient {
    private const val TAG = "MiPayHCE-Enhance"
    private const val CALL_TIMEOUT_MS = 1_500L

    private val queryExecutor = Executors.newFixedThreadPool(2) { runnable ->
        Thread(runnable, "MiPayHCE-EnhanceQuery").apply { isDaemon = true }
    }

    private val callbackExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "MiPayHCE-EnhanceCallback").apply { isDaemon = true }
    }

    fun queryProtocolVersion(
        context: Context,
        authority: String,
        serviceName: String
    ): Int? {
        val extras = Bundle().apply {
            putString(EnhanceProtocol.KEY_SERVICE_NAME, serviceName)
        }
        val result = callWithTimeout(
            context = context,
            authority = authority,
            method = EnhanceProtocol.METHOD_GET_PROTOCOL_VERSION,
            arg = null,
            extras = extras
        ) ?: return null

        val version = result.getInt(EnhanceProtocol.KEY_PROTOCOL_VERSION, -1)
        return version.takeIf { it > 0 }
    }

    fun queryCards(
        context: Context,
        authority: String,
        serviceName: String
    ): List<EnhanceCard>? {
        val extras = Bundle().apply {
            putString(EnhanceProtocol.KEY_SERVICE_NAME, serviceName)
        }
        val result = callWithTimeout(
            context = context,
            authority = authority,
            method = EnhanceProtocol.METHOD_GET_CARDS,
            arg = null,
            extras = extras
        ) ?: return null

        val rawList: ArrayList<Bundle>? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            result.getParcelableArrayList(EnhanceProtocol.KEY_CARDS, Bundle::class.java)
        } else {
            @Suppress("DEPRECATION")
            result.getParcelableArrayList(EnhanceProtocol.KEY_CARDS)
        }
        if (rawList == null) {
            return emptyList()
        }

        val seen = LinkedHashSet<String>()
        val cards = ArrayList<EnhanceCard>(rawList.size)
        for (bundle in rawList) {
            val card = EnhanceCard.fromBundle(bundle) ?: continue
            if (seen.add(card.cardId)) {
                cards.add(card)
            }
        }
        return cards
    }

    fun notifyCardSelectedAsync(
        context: Context,
        authority: String,
        serviceName: String,
        cardId: String,
        onError: ((Throwable) -> Unit)? = null
    ) {
        val appContext = context.applicationContext ?: context
        val extras = Bundle().apply {
            putString(EnhanceProtocol.KEY_CARD_ID, cardId)
            putString(EnhanceProtocol.KEY_SERVICE_NAME, serviceName)
            putLong(EnhanceProtocol.KEY_TIMESTAMP, System.currentTimeMillis())
        }
        callbackExecutor.execute {
            try {
                appContext.contentResolver.call(
                    buildAuthorityUri(authority),
                    EnhanceProtocol.METHOD_ON_CARD_SELECTED,
                    cardId,
                    extras
                )
            } catch (t: Throwable) {
                Log.w(TAG, "on_card_selected failed for $authority ($cardId)", t)
                onError?.invoke(t)
            }
        }
    }

    fun notifyCardDeselectedAsync(
        context: Context,
        authority: String,
        serviceName: String,
        cardId: String,
        onError: ((Throwable) -> Unit)? = null
    ) {
        val appContext = context.applicationContext ?: context
        val extras = Bundle().apply {
            putString(EnhanceProtocol.KEY_CARD_ID, cardId)
            putString(EnhanceProtocol.KEY_SERVICE_NAME, serviceName)
            putLong(EnhanceProtocol.KEY_TIMESTAMP, System.currentTimeMillis())
        }
        callbackExecutor.execute {
            try {
                appContext.contentResolver.call(
                    buildAuthorityUri(authority),
                    EnhanceProtocol.METHOD_ON_CARD_DESELECTED,
                    cardId,
                    extras
                )
            } catch (t: Throwable) {
                // Optional callback on provider side; swallow silently unless caller wants notice.
                onError?.invoke(t)
            }
        }
    }

    fun decodeCoverFromUri(
        context: Context,
        coverUri: String?,
        targetW: Int = SharedConstants.COVER_WIDTH,
        targetH: Int = SharedConstants.COVER_HEIGHT
    ): Bitmap? {
        if (coverUri.isNullOrBlank()) return null
        val uri = try {
            Uri.parse(coverUri)
        } catch (_: Throwable) {
            return null
        }
        if (!"content".equals(uri.scheme, ignoreCase = true)) {
            return null
        }

        return try {
            val resolver = context.contentResolver
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            resolver.openInputStream(uri)?.use { stream ->
                BitmapFactory.decodeStream(stream, null, bounds)
            }
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null

            var sampleSize = 1
            while (bounds.outWidth / (sampleSize * 2) >= targetW &&
                bounds.outHeight / (sampleSize * 2) >= targetH
            ) {
                sampleSize *= 2
            }

            val opts = BitmapFactory.Options().apply { inSampleSize = sampleSize }
            val decoded = resolver.openInputStream(uri)?.use { stream ->
                BitmapFactory.decodeStream(stream, null, opts)
            } ?: return null

            val srcW = decoded.width
            val srcH = decoded.height
            val targetRatio = targetW.toFloat() / targetH.toFloat()
            val srcRatio = srcW.toFloat() / srcH.toFloat()

            val srcRect = if (srcRatio > targetRatio) {
                val cropW = (srcH * targetRatio).toInt().coerceAtLeast(1)
                val left = (srcW - cropW) / 2
                Rect(left, 0, left + cropW, srcH)
            } else {
                val cropH = (srcW / targetRatio).toInt().coerceAtLeast(1)
                val top = (srcH - cropH) / 2
                Rect(0, top, srcW, top + cropH)
            }

            val output = Bitmap.createBitmap(targetW, targetH, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(output)
            canvas.drawBitmap(decoded, srcRect, Rect(0, 0, targetW, targetH), null)
            if (decoded !== output) {
                decoded.recycle()
            }
            output
        } catch (t: Throwable) {
            Log.w(TAG, "Failed to decode cover from $coverUri", t)
            null
        }
    }

    private fun callWithTimeout(
        context: Context,
        authority: String,
        method: String,
        arg: String?,
        extras: Bundle
    ): Bundle? {
        val appContext = context.applicationContext ?: context
        val future = queryExecutor.submit(Callable<Bundle?> {
            try {
                appContext.contentResolver.call(
                    buildAuthorityUri(authority),
                    method,
                    arg,
                    extras
                )
            } catch (t: Throwable) {
                Log.w(TAG, "ContentResolver.call($authority, $method) failed", t)
                null
            }
        })
        return try {
            future.get(CALL_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        } catch (t: Throwable) {
            future.cancel(true)
            Log.w(TAG, "ContentResolver.call($authority, $method) timed out or failed", t)
            null
        }
    }

    private fun buildAuthorityUri(authority: String): Uri = Uri.parse("content://$authority")
}
