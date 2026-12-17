package com.masar.organizer.ui

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Environment
import androidx.core.content.ContextCompat
import com.masar.organizer.core.ActionExecutor
import com.masar.organizer.core.AfterCompressAction
import com.masar.organizer.core.MediaTrash
import com.masar.organizer.core.OutputLocation
import com.masar.organizer.core.VideoCompressionPreset
import com.masar.organizer.core.VideoCompressionResult
import com.masar.organizer.core.VideoCompressor
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.UUID

enum class JobState { PENDING, RUNNING, DONE, FAILED }

data class VideoJob(
    val id: String,
    val uri: Uri,
    val name: String,
    val sizeBytes: Long,
    val sourcePath: String?,
    val state: JobState = JobState.PENDING,
    val result: VideoCompressionResult? = null,
    val error: String? = null,
    val originalMovedTo: String? = null,
    val noteKey: String? = null,
    val attempts: Int = 0
)

private val FOLDER_VIDEO_EXTS = setOf("mp4", "mkv", "avi", "mov", "wmv", "flv", "webm", "m4v", "3gp")

/**
 * Process-wide owner of the video compression queue. It lives outside the Activity/ViewModel so the
 * queue keeps running (inside CompressionService) when the user leaves the app or the screen turns off.
 */
object CompressionManager {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private val _queue = MutableStateFlow<List<VideoJob>>(emptyList())
    val queue: StateFlow<List<VideoJob>> = _queue.asStateFlow()

    private val _preset = MutableStateFlow(VideoCompressionPreset.MEDIUM)
    val preset: StateFlow<VideoCompressionPreset> = _preset.asStateFlow()

    private val _removeAudio = MutableStateFlow(false)
    val removeAudio: StateFlow<Boolean> = _removeAudio.asStateFlow()

    private val _outputLocation = MutableStateFlow(OutputLocation.MOVIES_FOLDER)
    val outputLocation: StateFlow<OutputLocation> = _outputLocation.asStateFlow()

    private val _afterAction = MutableStateFlow(AfterCompressAction.KEEP_ORIGINAL)
    val afterAction: StateFlow<AfterCompressAction> = _afterAction.asStateFlow()

    private val _isCompressing = MutableStateFlow(false)
    val isCompressing: StateFlow<Boolean> = _isCompressing.asStateFlow()

    private val _progress = MutableStateFlow(0)
    val progress: StateFlow<Int> = _progress.asStateFlow()

    // Originals waiting for the system "move to trash" confirmation (Android 11+).
    private val _pendingTrash = MutableStateFlow<List<Uri>>(emptyList())
    val pendingTrash: StateFlow<List<Uri>> = _pendingTrash.asStateFlow()

    fun clearPendingTrash() { _pendingTrash.value = emptyList() }

    private var cancelFn: (() -> Unit)? = null

    @Suppress("DEPRECATION")
    private fun trashFolder(): File = File(Environment.getExternalStorageDirectory(), ".MasarTrash")

    fun setPreset(p: VideoCompressionPreset) { _preset.value = p }
    fun setRemoveAudio(v: Boolean) { _removeAudio.value = v }
    fun setOutputLocation(v: OutputLocation) { _outputLocation.value = v }
    fun setAfterAction(v: AfterCompressAction) { _afterAction.value = v }

    fun addVideo(context: Context, uri: Uri, displayName: String, sourcePath: String?) {
        if (_isCompressing.value) return
        val key = sourcePath ?: uri.toString()
        if (_queue.value.any { (it.sourcePath ?: it.uri.toString()) == key }) return
        val (size, _) = VideoCompressor.probeVideoSizeAndDuration(context.applicationContext, uri)
        _queue.value = _queue.value + VideoJob(
            id = UUID.randomUUID().toString(),
            uri = uri,
            name = displayName,
            sizeBytes = size,
            sourcePath = sourcePath
        )
    }

    fun addFolder(folderPath: String) {
        if (_isCompressing.value) return
        scope.launch {
            val existing = _queue.value.mapNotNull { it.sourcePath }.toSet()
            val jobs = withContext(Dispatchers.IO) {
                val root = File(folderPath)
                if (!root.isDirectory) {
                    emptyList<VideoJob>()
                } else {
                    root.walkTopDown()
                        .onEnter { d -> d == root || (!d.name.startsWith(".") && d.name != "MasarCompressed") }
                        .filter { f ->
                            f.isFile &&
                                f.extension.lowercase() in FOLDER_VIDEO_EXTS &&
                                !f.name.contains("_compressed_") &&
                                f.path !in existing
                        }
                        .map { f ->
                            VideoJob(
                                id = UUID.randomUUID().toString(),
                                uri = Uri.fromFile(f),
                                name = f.name,
                                sizeBytes = f.length(),
                                sourcePath = f.path
                            )
                        }
                        .toList()
                }
            }
            _queue.value = _queue.value + jobs
        }
    }

    fun removeJob(id: String) {
        if (_isCompressing.value) return
        _queue.value = _queue.value.filterNot { it.id == id }
    }

    fun clearQueue() {
        if (_isCompressing.value) return
        _queue.value = emptyList()
    }

    private fun updateJob(id: String, transform: (VideoJob) -> VideoJob) {
        _queue.value = _queue.value.map { if (it.id == id) transform(it) else it }
    }

    fun start(context: Context) {
        if (_isCompressing.value) return
        if (_queue.value.none { it.state == JobState.PENDING || it.state == JobState.FAILED }) return
        val app = context.applicationContext
        // Failed jobs are retried
        _queue.value = _queue.value.map {
            if (it.state == JobState.FAILED) it.copy(state = JobState.PENDING, error = null, noteKey = null, attempts = 0) else it
        }
        _isCompressing.value = true
        _progress.value = 0
        // The foreground service keeps the process alive (and shows progress) while we work.
        ContextCompat.startForegroundService(app, Intent(app, CompressionService::class.java))
        runNextJob(app)
    }

    private fun runNextJob(app: Context) {
        if (!_isCompressing.value) return
        val job = _queue.value.firstOrNull { it.state == JobState.PENDING }
        if (job == null) {
            _isCompressing.value = false
            _progress.value = 0
            cancelFn = null
            return
        }
        updateJob(job.id) { it.copy(state = JobState.RUNNING) }
        _progress.value = 0
        val sourceFile = job.sourcePath?.let { File(it) }

        cancelFn = VideoCompressor.compress(
            context = app,
            inputUri = job.uri,
            inputName = job.name,
            preset = _preset.value,
            removeAudio = _removeAudio.value,
            sourceDir = sourceFile?.parentFile,
            location = _outputLocation.value,
            onProgress = { pct -> _progress.value = pct },
            onSuccess = { res -> finishJob(app, job, sourceFile, res) },
            onError = { err ->
                if (job.attempts < 1) {
                    // One automatic retry: failures when the screen turns off are often transient.
                    updateJob(job.id) { it.copy(state = JobState.PENDING, attempts = it.attempts + 1) }
                } else {
                    updateJob(job.id) { it.copy(state = JobState.FAILED, error = err) }
                }
                runNextJob(app)
            }
        )
    }

    private fun finishJob(app: Context, job: VideoJob, sourceFile: File?, res: VideoCompressionResult) {
        val smaller = res.originalBytes <= 0L || res.compressedBytes < res.originalBytes
        val action = _afterAction.value
        scope.launch {
            var mediaUri: Uri? = null
            val outcome: Pair<String?, String?> = withContext(Dispatchers.IO) {
                var movedTo: String? = null
                var note: String? = null
                if (!smaller) {
                    // Compression did not help: keep the original, drop the useless output.
                    VideoCompressor.deleteOutput(app, res)
                    note = "NOT_SMALLER"
                } else if (action == AfterCompressAction.MOVE_ORIGINAL_TO_TRASH) {
                    // Only touch the original after the compressed file is confirmed saved.
                    val outputOk = res.outputUri != null ||
                        File(res.outputPath).let { it.exists() && it.length() > 0L }
                    if (!outputOk) {
                        note = "MOVE_FAILED"
                    } else if (sourceFile != null && VideoCompressor.hasDirectFileAccess()) {
                        movedTo = ActionExecutor.moveToTrash(sourceFile, trashFolder())?.path
                        if (movedTo == null) note = "MOVE_FAILED"
                    } else {
                        // No file access: ask Android (one system dialog) to move it to the trash.
                        val mu = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                            MediaTrash.toMediaStoreUri(app, job.uri, job.sourcePath)
                        } else null
                        if (mu != null) mediaUri = mu else note = "NO_PATH"
                    }
                }
                movedTo to note
            }
            val queuedForTrash = mediaUri
            if (queuedForTrash != null) _pendingTrash.value = _pendingTrash.value + queuedForTrash
            updateJob(job.id) {
                it.copy(
                    state = if (smaller) JobState.DONE else JobState.FAILED,
                    result = if (smaller) res else null,
                    error = if (smaller) null else "NOT_SMALLER",
                    originalMovedTo = outcome.first,
                    noteKey = outcome.second
                )
            }
            runNextJob(app)
        }
    }

    fun cancel() {
        cancelFn?.invoke()
        cancelFn = null
        _isCompressing.value = false
        _progress.value = 0
        _queue.value = _queue.value.map {
            if (it.state == JobState.RUNNING) it.copy(state = JobState.PENDING) else it
        }
    }
}
