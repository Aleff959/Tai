package com.tai.app.storage

import android.app.ActivityManager
import android.content.ContentValues
import android.content.Context
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import com.tai.app.util.AppLogger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream

data class SavedMediaResult(
    val uri: Uri,
    val file: File,
    val mimeType: String
)

class MediaStorageManager(private val context: Context) {

    private val folderName = "Tai"

    private fun sanitizeFileName(name: String): String {
        return name.replace(Regex("""[\\/:*?"<>|\s]+"""), "_")
    }

    fun getTargetDirectory(): File {
        val downloadsDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
        val taiDir = File(downloadsDir, folderName)
        if (!taiDir.exists()) {
            taiDir.mkdirs()
        }
        return taiDir
    }

    suspend fun saveMediaStream(
        inputStream: InputStream,
        fileName: String,
        mimeType: String,
        contentLength: Long = -1L,
        onProgress: (Int) -> Unit = {},
        onDiskProgress: (Int) -> Unit = {}
    ): SavedMediaResult = withContext(Dispatchers.IO) {
        val safeName = sanitizeFileName(fileName)
        val targetDir = getTargetDirectory()
        val targetFile = File(targetDir, safeName)

        // Grava no disco após acumular 20% na RAM (ou antes, se a RAM livre cair)
        copyStreamWithRamSpill(
            input = inputStream,
            targetFile = targetFile,
            totalBytes = contentLength,
            onProgress = onProgress,
            onDiskProgress = onDiskProgress
        )

        var resultUri: Uri? = null

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            try {
                val resolver = context.contentResolver
                val contentValues = ContentValues().apply {
                    put(MediaStore.Downloads.DISPLAY_NAME, safeName)
                    put(MediaStore.Downloads.MIME_TYPE, mimeType)
                    put(MediaStore.Downloads.RELATIVE_PATH, "${Environment.DIRECTORY_DOWNLOADS}/$folderName")
                }
                resultUri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, contentValues)
            } catch (e: Exception) {
                AppLogger.e("Storage", "Aviso ao registrar no MediaStore", e)
            }
        }

        // Garante indexação no MediaScanner para galeria e gerenciador
        MediaScannerConnection.scanFile(
            context,
            arrayOf(targetFile.absolutePath),
            arrayOf(mimeType)
        ) { path, scannedUri ->
            AppLogger.i("MediaScanner", "Arquivo indexado: $path -> $scannedUri")
        }

        val finalUri = resultUri ?: Uri.fromFile(targetFile)
        SavedMediaResult(uri = finalUri, file = targetFile, mimeType = mimeType)
    }

    suspend fun saveLocalFile(
        sourceFile: File,
        targetFileName: String,
        mimeType: String
    ): SavedMediaResult = withContext(Dispatchers.IO) {
        val safeName = sanitizeFileName(targetFileName)
        val targetDir = getTargetDirectory()
        val targetFile = File(targetDir, safeName)

        sourceFile.copyTo(targetFile, overwrite = true)

        var resultUri: Uri? = null
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            try {
                val resolver = context.contentResolver
                val contentValues = ContentValues().apply {
                    put(MediaStore.Downloads.DISPLAY_NAME, safeName)
                    put(MediaStore.Downloads.MIME_TYPE, mimeType)
                    put(MediaStore.Downloads.RELATIVE_PATH, "${Environment.DIRECTORY_DOWNLOADS}/$folderName")
                }
                resultUri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, contentValues)
            } catch (e: Exception) {
                AppLogger.e("Storage", "Aviso ao registrar no MediaStore", e)
            }
        }

        MediaScannerConnection.scanFile(
            context,
            arrayOf(targetFile.absolutePath),
            arrayOf(mimeType)
        ) { path, scannedUri ->
            AppLogger.i("MediaScanner", "Arquivo indexado: $path -> $scannedUri")
        }

        val finalUri = resultUri ?: Uri.fromFile(targetFile)
        SavedMediaResult(uri = finalUri, file = targetFile, mimeType = mimeType)
    }

    private fun getAvailableRamBytes(): Long? {
        return try {
            val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
                ?: return null
            val info = ActivityManager.MemoryInfo()
            am.getMemoryInfo(info)
            info.availMem
        } catch (_: Exception) {
            null
        }
    }

    private fun copyStreamWithRamSpill(
        input: InputStream,
        targetFile: File,
        totalBytes: Long,
        onProgress: (Int) -> Unit,
        onDiskProgress: (Int) -> Unit
    ) {
        val buffer = ByteArray(64 * 1024)
        val ramChunks = mutableListOf<ByteArray>()
        var bytesRead: Int
        var downloaded = 0L
        var written = 0L
        var diskOutput: BufferedOutputStream? = null

        val maxRamBufferBytes = 400L * 1024L * 1024L // 20% de 2 GB = ~400 MB
        val spillThreshold = if (totalBytes > 0) {
            (totalBytes * 0.20).toLong().coerceIn(1L, maxRamBufferBytes)
        } else {
            maxRamBufferBytes
        }
        val minFreeRamSafety = 256L * 1024L * 1024L // 256 MB safety margin on Android

        fun flushRamToDisk() {
            val out = BufferedOutputStream(FileOutputStream(targetFile), 1024 * 1024)
            for (chunk in ramChunks) {
                out.write(chunk)
                written += chunk.size
                if (totalBytes > 0) {
                    onDiskProgress(((written * 100) / totalBytes).coerceIn(0, 100).toInt())
                }
            }
            ramChunks.clear()
            diskOutput = out
        }

        try {
            while (input.read(buffer).also { bytesRead = it } != -1) {
                downloaded += bytesRead
                if (totalBytes > 0) {
                    onProgress(((downloaded * 100) / totalBytes).coerceIn(0, 100).toInt())
                }

                val currentOut = diskOutput
                if (currentOut != null) {
                    currentOut.write(buffer, 0, bytesRead)
                    written += bytesRead
                    if (totalBytes > 0) {
                        onDiskProgress(((written * 100) / totalBytes).coerceIn(0, 100).toInt())
                    }
                    continue
                }

                ramChunks.add(buffer.copyOf(bytesRead))

                val lowRam = if (downloaded % (16L * 1024L * 1024L) < bytesRead) {
                    val avail = getAvailableRamBytes()
                    avail != null && avail < minFreeRamSafety
                } else {
                    false
                }

                if (downloaded >= spillThreshold || lowRam) {
                    flushRamToDisk()
                }
            }

            if (diskOutput == null) {
                flushRamToDisk()
            }
            diskOutput?.flush()
            if (totalBytes > 0) {
                onDiskProgress(100)
            }
        } finally {
            ramChunks.clear()
            diskOutput?.close()
        }
    }
}
