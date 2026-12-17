package com.masar.organizer.core

import android.content.ContentValues
import android.content.Context
import android.media.MediaMetadataRetriever
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import androidx.annotation.OptIn
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.effect.Presentation
import androidx.media3.transformer.Composition
import androidx.media3.transformer.DefaultEncoderFactory
import androidx.media3.transformer.EditedMediaItem
import androidx.media3.transformer.EditedMediaItemSequence
import androidx.media3.transformer.Effects
import androidx.media3.transformer.ExportException
import androidx.media3.transformer.ExportResult
import androidx.media3.transformer.ProgressHolder
import androidx.media3.transformer.Transformer
import androidx.media3.transformer.VideoEncoderSettings
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Every level keeps the ORIGINAL resolution (targetHeight = 0) and only lowers the bitrate to a
 * fraction of the original video's bitrate, so the file gets smaller without changing the picture size.
 */
enum class VideoCompressionPreset(
    val targetHeight: Int,
    val bitrateFraction: Double,
    val labelEn: String,
    val labelAr: String
) {
    LIGHT(0, 0.60, "Light · very close to original (smaller saving)", "خفيف · قريب جدًا من الأصلي (توفير أقل)"),
    MEDIUM(0, 0.40, "Medium · best for most videos (big saving)", "متوسط · الأفضل غالبًا (توفير كبير)"),
    STRONG(0, 0.25, "Strong · maximum saving (slightly lower quality)", "قوي · أقصى توفير (جودة أقل شوية)")
}

private const val MIN_VIDEO_BITRATE_BPS = 300_000
private const val FALLBACK_ORIGINAL_BITRATE_BPS = 2_000_000

enum class OutputLocation { MOVIES_FOLDER, NEXT_TO_ORIGINAL }

enum class AfterCompressAction { KEEP_ORIGINAL, MOVE_ORIGINAL_TO_TRASH }

data class VideoCompressionResult(
    val outputPath: String,
    val originalBytes: Long,
    val compressedBytes: Long,
    val savedPercent: Int,
    val durationMs: Long,
    val outputUri: String? = null
)

object VideoCompressor {

    fun probeVideoSizeAndDuration(context: Context, uri: Uri): Pair<Long, Long> {
        var size = 0L
        if (uri.scheme == "file" && uri.path != null) {
            size = File(uri.path!!).length()
        } else {
            runCatching {
                context.contentResolver.openAssetFileDescriptor(uri, "r")?.use { afd ->
                    if (afd.length > 0) size = afd.length
                }
            }
        }
        var duration = 0L
        val retriever = MediaMetadataRetriever()
        runCatching {
            retriever.setDataSource(context, uri)
            duration = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
        }
        runCatching { retriever.release() }
        return size to duration
    }

    fun resolveOutputFile(
        context: Context,
        inputName: String,
        sourceDir: File? = null,
        location: OutputLocation = OutputLocation.MOVIES_FOLDER
    ): File {
        val stem0 = inputName.substringBeforeLast('.').ifEmpty { "video" }
        val stamp0 = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        if (location == OutputLocation.NEXT_TO_ORIGINAL && sourceDir != null &&
            sourceDir.isDirectory && sourceDir.canWrite()
        ) {
            return File(sourceDir, "${stem0}_compressed_$stamp0.mp4")
        }
        val canWritePublic = Build.VERSION.SDK_INT < Build.VERSION_CODES.Q ||
            (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && Environment.isExternalStorageManager())
        val baseMovies = if (canWritePublic) {
            File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MOVIES), "MasarCompressed")
        } else {
            File(context.getExternalFilesDir(Environment.DIRECTORY_MOVIES), "MasarCompressed")
        }
        baseMovies.mkdirs()
        val stem = inputName.substringBeforeLast('.').ifEmpty { "video" }
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        return File(baseMovies, "${stem}_compressed_$stamp.mp4")
    }

    /** True when the app may write straight into public folders (old Android, or All Files Access granted). */
    fun hasDirectFileAccess(): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.Q ||
            (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && Environment.isExternalStorageManager())

    private fun tempDir(context: Context): File {
        val base = context.getExternalFilesDir(null) ?: context.cacheDir
        return File(base, "compress_tmp").apply { mkdirs() }
    }

    /** Copies a finished file into Movies/MasarCompressed through MediaStore (no permission needed). */
    private fun publishToMediaStore(context: Context, source: File, displayName: String): Uri? {
        val resolver = context.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.Video.Media.DISPLAY_NAME, displayName)
            put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
            put(MediaStore.Video.Media.RELATIVE_PATH, Environment.DIRECTORY_MOVIES + "/MasarCompressed")
            put(MediaStore.Video.Media.IS_PENDING, 1)
        }
        val collection = MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        val uri = resolver.insert(collection, values) ?: return null
        return try {
            val out = resolver.openOutputStream(uri) ?: throw java.io.IOException("no output stream")
            out.use { o -> source.inputStream().use { it.copyTo(o) } }
            val done = ContentValues().apply { put(MediaStore.Video.Media.IS_PENDING, 0) }
            resolver.update(uri, done, null, null)
            uri
        } catch (e: Exception) {
            runCatching { resolver.delete(uri, null, null) }
            null
        }
    }

    /** Deletes the compressed output created by [compress] (file or MediaStore item). */
    fun deleteOutput(context: Context, result: VideoCompressionResult) {
        runCatching {
            if (result.outputUri != null) {
                context.contentResolver.delete(Uri.parse(result.outputUri), null, null)
            } else {
                File(result.outputPath).delete()
            }
        }
    }

    private fun registerInMediaStore(context: Context, file: File) {
        runCatching {
            MediaScannerConnection.scanFile(
                context,
                arrayOf(file.absolutePath),
                arrayOf("video/mp4"),
                null
            )
        }
    }

    @OptIn(UnstableApi::class)
    fun compress(
        context: Context,
        inputUri: Uri,
        inputName: String,
        preset: VideoCompressionPreset,
        removeAudio: Boolean,
        sourceDir: File? = null,
        location: OutputLocation = OutputLocation.MOVIES_FOLDER,
        onProgress: (Int) -> Unit,
        onSuccess: (VideoCompressionResult) -> Unit,
        onError: (String) -> Unit
    ): () -> Unit {
        val mainHandler = Handler(Looper.getMainLooper())
        // Direct mode writes into the public folder; otherwise we render into app storage and then
        // publish through MediaStore, so no storage permission is needed.
        val direct = hasDirectFileAccess()
        val outputFile: File? = if (direct) resolveOutputFile(context, inputName, sourceDir, location) else null
        val stem = inputName.substringBeforeLast('.').ifEmpty { "video" }
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val outputName = outputFile?.name ?: "${stem}_compressed_$stamp.mp4"
        // Write to a temporary .part file and publish only on success, so an interrupted
        // compression never leaves a broken file that looks finished.
        val tempParent = outputFile?.parentFile ?: tempDir(context)
        val tempFile = File(tempParent, "$outputName.part")
        runCatching {
            tempParent.listFiles { f -> f.name.endsWith(".mp4.part") }?.forEach { it.delete() }
        }
        val (origBytes, origDurationMs) = probeVideoSizeAndDuration(context, inputUri)
        // Estimated bitrate of the original (size / duration); the target is a fraction of it.
        val origBitrateBps: Long = if (origBytes > 0L && origDurationMs > 0L) {
            origBytes * 8L * 1000L / origDurationMs
        } else {
            FALLBACK_ORIGINAL_BITRATE_BPS.toLong()
        }
        val targetBitrateBps: Int = (origBitrateBps * preset.bitrateFraction).toLong()
            .coerceIn(MIN_VIDEO_BITRATE_BPS.toLong(), 60_000_000L).toInt()
        val startedAt = System.currentTimeMillis()
        var cancelled = false
        var activeTransformer: Transformer? = null

        mainHandler.post {
            if (cancelled) return@post

            val videoSettings = VideoEncoderSettings.Builder()
                .setBitrate(targetBitrateBps)
                .build()

            val encoderFactory = DefaultEncoderFactory.Builder(context)
                .setRequestedVideoEncoderSettings(videoSettings)
                .setEnableFallback(true)
                .build()

            val transformer = Transformer.Builder(context)
                .setVideoMimeType(MimeTypes.VIDEO_H264)
                .setAudioMimeType(MimeTypes.AUDIO_AAC)
                .setEncoderFactory(encoderFactory)
                .addListener(object : Transformer.Listener {
                    override fun onCompleted(composition: Composition, exportResult: ExportResult) {
                        if (cancelled) return
                        if (!tempFile.exists() || tempFile.length() <= 0L) {
                            tempFile.delete()
                            onError("Video compression failed (output file incomplete)")
                            return
                        }
                        // Copying a big file must not block the UI thread.
                        Thread {
                            val compressedBytes = tempFile.length()
                            var publishedUri: Uri? = null
                            var finalPath: String? = null
                            if (outputFile != null) {
                                if (tempFile.renameTo(outputFile)) {
                                    finalPath = outputFile.absolutePath
                                    registerInMediaStore(context, outputFile)
                                } else {
                                    tempFile.delete()
                                }
                            } else {
                                publishedUri = publishToMediaStore(context, tempFile, outputName)
                                tempFile.delete()
                                if (publishedUri != null) {
                                    finalPath = "Movies/MasarCompressed/$outputName"
                                }
                            }
                            mainHandler.post {
                                val resultPath = finalPath
                                if (resultPath == null) {
                                    onError("Video compression failed (could not save the output)")
                                } else if (cancelled) {
                                    deleteOutput(
                                        context,
                                        VideoCompressionResult(resultPath, origBytes, compressedBytes, 0, 0, publishedUri?.toString())
                                    )
                                } else {
                                    val saved = if (origBytes > 0L) {
                                        (((origBytes - compressedBytes).toDouble() / origBytes.toDouble()) * 100.0)
                                            .toInt()
                                            .coerceIn(0, 99)
                                    } else 0
                                    onProgress(100)
                                    onSuccess(
                                        VideoCompressionResult(
                                            outputPath = resultPath,
                                            originalBytes = origBytes,
                                            compressedBytes = compressedBytes,
                                            savedPercent = saved,
                                            durationMs = System.currentTimeMillis() - startedAt,
                                            outputUri = publishedUri?.toString()
                                        )
                                    )
                                }
                            }
                        }.start()
                    }

                    override fun onError(
                        composition: Composition,
                        exportResult: ExportResult,
                        exportException: ExportException
                    ) {
                        if (cancelled) return
                        tempFile.delete()
                        onError(exportException.localizedMessage ?: "Video compression failed")
                    }
                })
                .build()

            activeTransformer = transformer

            val videoEffects = if (preset.targetHeight > 0) {
                listOf(Presentation.createForHeight(preset.targetHeight))
            } else {
                emptyList()
            }

            val editedItemBuilder = EditedMediaItem.Builder(MediaItem.fromUri(inputUri))
                .setRemoveAudio(removeAudio)
                .setEffects(Effects(emptyList(), videoEffects))

            val composition = Composition.Builder(
                EditedMediaItemSequence(editedItemBuilder.build())
            ).build()

            transformer.start(composition, tempFile.absolutePath)

            val holder = ProgressHolder()
            val pollRunnable = object : Runnable {
                override fun run() {
                    if (cancelled) return
                    val state = transformer.getProgress(holder)
                    if (state == Transformer.PROGRESS_STATE_AVAILABLE) {
                        onProgress(holder.progress.coerceIn(0, 99))
                    }
                    if (state != Transformer.PROGRESS_STATE_NOT_STARTED) {
                        mainHandler.postDelayed(this, 300)
                    }
                }
            }
            mainHandler.postDelayed(pollRunnable, 300)
        }

        return {
            cancelled = true
            mainHandler.post {
                runCatching { activeTransformer?.cancel() }
                tempFile.delete()
            }
        }
    }
}
