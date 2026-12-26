package com.akinachan.mipayhce.enhance

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.Parcel
import android.os.ResultReceiver
import android.util.Log
import com.akinachan.mipayhce.data.constants.SharedConstants
import com.akinachan.mipayhce.data.media.CoverImageUtils
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

object EnhanceServiceClient {
    private const val TAG = "MiPayHCE-Enhance"
    const val CALL_TIMEOUT_MS = 1_500L
    const val WAKE_TIMEOUT_MS = 2_500L

    private val queryExecutor = Executors.newFixedThreadPool(4) { runnable ->
        Thread(runnable, "MiPayHCE-EnhanceQuery").apply { isDaemon = true }
    }

    private val callbackExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "MiPayHCE-EnhanceCallback").apply { isDaemon = true }
    }

    private val wakeCallbackHandler: Handler by lazy {
        val thread = HandlerThread("MiPayHCE-WakeCallback").apply {
            isDaemon = true
            start()
        }
        Handler(thread.looper)
    }

    /**
     * Asks com.android.nfc (or com.google.android.nfc) to transiently bind the target
     * HostApduService, waking up a non-running Extended HCE process on HyperOS so
     * subsequent ContentProvider calls can succeed.
     */
    fun wakeEnhancedServiceViaNfc(
        context: Context,
        packageName: String,
        serviceName: String,
        timeoutMs: Long = WAKE_TIMEOUT_MS
    ): Boolean {
        val appContext = context.applicationContext ?: context
        val latch = CountDownLatch(1)
        val woke = AtomicBoolean(false)
        val ipcReceiver = createIpcResultReceiver { resultCode ->
            if (resultCode == Activity.RESULT_OK && woke.compareAndSet(false, true)) {
                latch.countDown()
            }
        }

        val baseIntent = Intent(SharedConstants.ACTION_WAKE_ENHANCE_HCE).apply {
            putExtra(SharedConstants.EXTRA_PACKAGE_NAME, packageName)
            putExtra(SharedConstants.EXTRA_SERVICE_NAME, serviceName)
            putExtra(SharedConstants.EXTRA_RESULT_RECEIVER, ipcReceiver)
        }

        var sentAny = false
        for (nfcPkg in listOf(SharedConstants.PKG_ANDROID_NFC, SharedConstants.PKG_GOOGLE_NFC)) {
            try {
                appContext.sendBroadcast(Intent(baseIntent).setPackage(nfcPkg))
                sentAny = true
            } catch (t: Throwable) {
                Log.w(TAG, "Wake broadcast to $nfcPkg failed for $packageName/$serviceName", t)
            }
        }
        if (!sentAny) return false

        return try {
            latch.await(timeoutMs, TimeUnit.MILLISECONDS)
            woke.get()
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        }
    }

    fun queryProtocolVersion(
        context: Context,
        authority: String,
        serviceName: String,
        packageName: String? = null,
        allowWake: Boolean = false,
        timeoutMs: Long = CALL_TIMEOUT_MS
    ): Int? {
        val extras = Bundle().apply {
            putString(EnhanceProtocol.KEY_SERVICE_NAME, serviceName)
        }
        var result = callWithTimeout(
            context = context,
            authority = authority,
            method = EnhanceProtocol.METHOD_GET_PROTOCOL_VERSION,
            arg = null,
            extras = extras,
            timeoutMs = timeoutMs
        )
        if (result == null && allowWake && !packageName.isNullOrBlank()) {
            if (wakeEnhancedServiceViaNfc(context, packageName, serviceName)) {
                result = callWithTimeout(
                    context = context,
                    authority = authority,
                    method = EnhanceProtocol.METHOD_GET_PROTOCOL_VERSION,
                    arg = null,
                    extras = extras,
                    timeoutMs = CALL_TIMEOUT_MS
                )
            }
        }
        val version = result?.getInt(EnhanceProtocol.KEY_PROTOCOL_VERSION, -1) ?: -1
        return version.takeIf { it > 0 }
    }

    fun queryCards(
        context: Context,
        authority: String,
        serviceName: String,
        packageName: String? = null,
        allowWake: Boolean = false,
        timeoutMs: Long = CALL_TIMEOUT_MS
    ): List<EnhanceCard>? {
        val extras = Bundle().apply {
            putString(EnhanceProtocol.KEY_SERVICE_NAME, serviceName)
        }
        var result = callWithTimeout(
            context = context,
            authority = authority,
            method = EnhanceProtocol.METHOD_GET_CARDS,
            arg = null,
            extras = extras,
            timeoutMs = timeoutMs
        )
        if (result == null && allowWake && !packageName.isNullOrBlank()) {
            if (wakeEnhancedServiceViaNfc(context, packageName, serviceName)) {
                result = callWithTimeout(
                    context = context,
                    authority = authority,
                    method = EnhanceProtocol.METHOD_GET_CARDS,
                    arg = null,
                    extras = extras,
                    timeoutMs = CALL_TIMEOUT_MS
                )
            }
        }
        if (result == null) return null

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

    fun notifyCardSelectedSync(
        context: Context,
        authority: String,
        serviceName: String,
        cardId: String,
        timeoutMs: Long = CALL_TIMEOUT_MS
    ): Boolean {
        val extras = Bundle().apply {
            putString(EnhanceProtocol.KEY_CARD_ID, cardId)
            putString(EnhanceProtocol.KEY_SERVICE_NAME, serviceName)
            putLong(EnhanceProtocol.KEY_TIMESTAMP, System.currentTimeMillis())
        }
        return callWithTimeout(
            context = context,
            authority = authority,
            method = EnhanceProtocol.METHOD_ON_CARD_SELECTED,
            arg = cardId,
            extras = extras,
            timeoutMs = timeoutMs
        ) != null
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
    ): Bitmap? = CoverImageUtils.decodeContentCover(context, coverUri, targetW, targetH)

    private fun createIpcResultReceiver(onResult: (Int) -> Unit): ResultReceiver {
        val local = object : ResultReceiver(wakeCallbackHandler) {
            override fun onReceiveResult(resultCode: Int, resultData: Bundle?) {
                onResult(resultCode)
            }
        }
        val parcel = Parcel.obtain()
        return try {
            local.writeToParcel(parcel, 0)
            parcel.setDataPosition(0)
            ResultReceiver.CREATOR.createFromParcel(parcel)
        } finally {
            parcel.recycle()
        }
    }

    private fun callWithTimeout(
        context: Context,
        authority: String,
        method: String,
        arg: String?,
        extras: Bundle,
        timeoutMs: Long = CALL_TIMEOUT_MS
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
            future.get(timeoutMs, TimeUnit.MILLISECONDS)
        } catch (t: Throwable) {
            future.cancel(true)
            Log.w(TAG, "ContentResolver.call($authority, $method) timed out or failed", t)
            null
        }
    }

    private fun buildAuthorityUri(authority: String): Uri = Uri.parse("content://$authority")
}
