package com.akinachan.mipayhce.data.bridge

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.ParcelFileDescriptor
import android.util.Log
import com.akinachan.mipayhce.data.constants.SharedConstants
import com.akinachan.mipayhce.enhance.EnhanceCard
import io.github.libxposed.service.XposedService
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream

/**
 * Manages local cover image files and streams them to/from libxposed remote file storage.
 */
object RemoteCoverStore {
    private const val TAG = "MiPayHCE-CoverStore"

    fun getLocalCoversDir(context: Context): File {
        val dir = File(context.filesDir, SharedConstants.LOCAL_COVERS_DIR)
        if (!dir.exists()) dir.mkdirs()
        return dir
    }

    fun getLocalCoverFile(context: Context, fileName: String): File {
        return File(getLocalCoversDir(context), fileName)
    }

    fun saveCoverImage(
        context: Context,
        fileName: String,
        bitmap: Bitmap,
        service: XposedService? = XposedServiceBridge.currentService()
    ): Boolean {
        return try {
            val localFile = getLocalCoverFile(context, fileName)
            FileOutputStream(localFile).use { out ->
                bitmap.compress(Bitmap.CompressFormat.JPEG, 90, out)
            }
            pushCoverFileToRemote(fileName, localFile, service)
            true
        } catch (t: Throwable) {
            Log.e(TAG, "Failed to save cover image $fileName", t)
            false
        }
    }

    fun loadLocalCoverBitmap(context: Context, fileName: String?): Bitmap? {
        if (fileName.isNullOrBlank()) return null
        val file = getLocalCoverFile(context, fileName)
        if (!file.exists()) return null
        return try {
            BitmapFactory.decodeFile(file.absolutePath)
        } catch (_: Throwable) {
            null
        }
    }

    fun deleteCoverImage(
        context: Context,
        fileName: String?,
        service: XposedService? = XposedServiceBridge.currentService()
    ) {
        if (fileName.isNullOrBlank()) return
        try {
            val localFile = getLocalCoverFile(context, fileName)
            if (localFile.exists()) localFile.delete()
        } catch (_: Throwable) {
        }
        try {
            service?.deleteRemoteFile(fileName)
        } catch (_: Throwable) {
        }
    }

    fun loadLocalEnhancedCoverBitmaps(
        context: Context,
        cardsByService: Map<String, List<EnhanceCard>>
    ): Map<String, Bitmap> {
        return buildMap {
            for ((serviceKey, cards) in cardsByService) {
                for (card in cards) {
                    val uri = card.coverUri ?: continue
                    if (uri in this) continue
                    val fileName = SharedConstants.enhancedCoverFileName(serviceKey, card.cardId)
                    loadLocalCoverBitmap(context, fileName)?.let { bmp ->
                        put(uri, bmp)
                    }
                }
            }
        }
    }

    fun syncEnhancedCovers(
        context: Context,
        cardsByService: Map<String, List<EnhanceCard>>,
        coverBitmaps: Map<String, Bitmap>,
        service: XposedService? = XposedServiceBridge.currentService()
    ) {
        val activeFileNames = HashSet<String>()
        for ((serviceKey, cards) in cardsByService) {
            for (card in cards) {
                val uri = card.coverUri ?: continue
                val fileName = SharedConstants.enhancedCoverFileName(serviceKey, card.cardId)
                activeFileNames.add(fileName)
                val bmp = coverBitmaps[uri] ?: continue
                saveCoverImage(context, fileName, bmp, service)
            }
        }
        val dir = getLocalCoversDir(context)
        val files = dir.listFiles() ?: return
        for (file in files) {
            if (file.isFile &&
                file.name.startsWith(SharedConstants.ENHANCED_COVER_PREFIX) &&
                file.name !in activeFileNames
            ) {
                deleteCoverImage(context, file.name, service)
            }
        }
    }

    internal fun pushAllLocalCoversToRemote(context: Context, service: XposedService?) {
        if (service == null) return
        val dir = getLocalCoversDir(context)
        val files = dir.listFiles() ?: return
        for (file in files) {
            if (file.isFile && file.length() > 0L) {
                pushCoverFileToRemote(file.name, file, service)
            }
        }
    }

    private fun pushCoverFileToRemote(fileName: String, localFile: File, service: XposedService?) {
        if (service == null) return
        try {
            val pfd: ParcelFileDescriptor = service.openRemoteFile(fileName)
            pfd.use { descriptor ->
                ParcelFileDescriptor.AutoCloseOutputStream(descriptor).use { remoteOut ->
                    remoteOut.channel.truncate(0)
                    FileInputStream(localFile).use { localIn ->
                        localIn.copyTo(remoteOut)
                    }
                }
            }
            Log.i(TAG, "Synced cover file $fileName (${localFile.length()} bytes)")
        } catch (t: Throwable) {
            Log.e(TAG, "Failed to sync cover file $fileName to remote", t)
        }
    }
}
