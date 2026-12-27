package com.editerya.data

import android.content.ContentValues
import android.content.Context
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import androidx.core.content.FileProvider
import com.editerya.domain.AppLanguageController
import com.editerya.domain.FfmpegMath
import java.io.File
import java.io.FileInputStream

data class SavedMediaResult(
    val uri: Uri,
    val displayPath: String,
    val sizeBytes: Long,
    val mimeType: String
)

object MediaStoreSaver {

    const val SUBFOLDER = "Editerya"

    /**
     * Saves a finished file into Movies/Editerya (for video) or Music/Editerya /
     * Pictures/Editerya / Download/Editerya (for audio/images/subtitles/other) via MediaStore
     * on API 29+ so it immediately appears in Android Gallery & Recent Files without needing
     * storage permissions or external scanners.
     */
    fun saveToPublicStorage(
        context: Context,
        sourceFile: File,
        desiredFileName: String
    ): SavedMediaResult {
        val mimeType = FfmpegMath.resolveMimeType(desiredFileName)
        val isVideo = FfmpegMath.isVideoFileName(desiredFileName)
        val isAudio = mimeType.startsWith("audio/")
        val isImage = mimeType.startsWith("image/")

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            // Try primary collection first (Movies/Editerya for video, Music/Editerya for audio, Pictures/Editerya for images/GIFs)
            val candidates: List<Pair<Uri, String>> = when {
                isVideo -> listOf(
                    MediaStore.Video.Media.EXTERNAL_CONTENT_URI to "${Environment.DIRECTORY_MOVIES}/$SUBFOLDER",
                    MediaStore.Downloads.EXTERNAL_CONTENT_URI to "${Environment.DIRECTORY_DOWNLOADS}/$SUBFOLDER"
                )
                isAudio -> listOf(
                    MediaStore.Audio.Media.EXTERNAL_CONTENT_URI to "${Environment.DIRECTORY_MUSIC}/$SUBFOLDER",
                    MediaStore.Downloads.EXTERNAL_CONTENT_URI to "${Environment.DIRECTORY_DOWNLOADS}/$SUBFOLDER"
                )
                isImage -> listOf(
                    MediaStore.Images.Media.EXTERNAL_CONTENT_URI to "${Environment.DIRECTORY_PICTURES}/$SUBFOLDER",
                    MediaStore.Downloads.EXTERNAL_CONTENT_URI to "${Environment.DIRECTORY_DOWNLOADS}/$SUBFOLDER"
                )
                else -> listOf(
                    MediaStore.Downloads.EXTERNAL_CONTENT_URI to "${Environment.DIRECTORY_DOWNLOADS}/$SUBFOLDER"
                )
            }

            var lastError: Throwable? = null
            for ((collection, relativePath) in candidates) {
                try {
                    val values = ContentValues().apply {
                        put(MediaStore.MediaColumns.DISPLAY_NAME, desiredFileName)
                        put(MediaStore.MediaColumns.MIME_TYPE, mimeType)
                        put(MediaStore.MediaColumns.RELATIVE_PATH, relativePath)
                        put(MediaStore.MediaColumns.IS_PENDING, 1)
                    }
                    val resolver = context.contentResolver
                    val s = AppLanguageController.currentStrings()
                    val insertedUri = resolver.insert(collection, values)
                        ?: throw IllegalStateException(s.errMediaStoreInsertFailed)

                    try {
                        resolver.openOutputStream(insertedUri)?.use { out ->
                            FileInputStream(sourceFile).use { input ->
                                input.copyTo(out, bufferSize = 256 * 1024)
                            }
                        } ?: throw IllegalStateException(s.errOutputStreamFailed)

                        val completeValues = ContentValues().apply {
                            put(MediaStore.MediaColumns.IS_PENDING, 0)
                        }
                        resolver.update(insertedUri, completeValues, null, null)

                        return SavedMediaResult(
                            uri = insertedUri,
                            displayPath = "$relativePath/$desiredFileName",
                            sizeBytes = sourceFile.length(),
                            mimeType = mimeType
                        )
                    } catch (e: Throwable) {
                        runCatching { resolver.delete(insertedUri, null, null) }
                        throw e
                    }
                } catch (e: Throwable) {
                    lastError = e
                }
            }
            val s = AppLanguageController.currentStrings()
            throw IllegalStateException(
                s.errSaveFailed(lastError?.message ?: s.errUnknownMediaStore),
                lastError
            )
        } else {
            // API 24-28 fallback: /sdcard/{Movies|Music|Pictures|Download}/Editerya + MediaScannerConnection
            val baseDirType = when {
                isVideo -> Environment.DIRECTORY_MOVIES
                isAudio -> Environment.DIRECTORY_MUSIC
                isImage -> Environment.DIRECTORY_PICTURES
                else -> Environment.DIRECTORY_DOWNLOADS
            }
            @Suppress("DEPRECATION")
            val primaryPublicDir = File(
                Environment.getExternalStoragePublicDirectory(baseDirType),
                SUBFOLDER
            )
            val writeResult = runCatching {
                if (!primaryPublicDir.exists()) primaryPublicDir.mkdirs()
                val pubTarget = File(primaryPublicDir, desiredFileName)
                FileInputStream(sourceFile).use { input ->
                    pubTarget.outputStream().use { out ->
                        input.copyTo(out, bufferSize = 256 * 1024)
                    }
                }
                pubTarget to "$baseDirType/$SUBFOLDER/$desiredFileName"
            }.getOrElse {
                // Fallback on API 24-28 if WRITE_EXTERNAL_STORAGE is denied: app-scoped external storage needs no permission
                val fallbackRoot = context.getExternalFilesDir(baseDirType) ?: context.filesDir
                val fallbackDir = File(fallbackRoot, SUBFOLDER).apply { if (!exists()) mkdirs() }
                val fallbackTarget = File(fallbackDir, desiredFileName)
                FileInputStream(sourceFile).use { input ->
                    fallbackTarget.outputStream().use { out ->
                        input.copyTo(out, bufferSize = 256 * 1024)
                    }
                }
                fallbackTarget to "Android/data/${context.packageName}/files/$baseDirType/$SUBFOLDER/$desiredFileName"
            }
            val (targetFile, displayPath) = writeResult
            MediaScannerConnection.scanFile(
                context,
                arrayOf(targetFile.absolutePath),
                arrayOf(mimeType),
                null
            )
            val uri = FileProvider.getUriForFile(
                context,
                "${context.packageName}.fileprovider",
                targetFile
            )
            return SavedMediaResult(
                uri = uri,
                displayPath = displayPath,
                sizeBytes = targetFile.length(),
                mimeType = mimeType
            )
        }
    }
}
