package com.masar.organizer.core

import android.content.Context
import android.media.MediaMetadataRetriever
import androidx.core.content.pm.PackageInfoCompat
import java.io.File

/** A low-quality / suspicious finding for a video, audio or APK file. */
data class MediaQualityReport(
    val file: FileRecord,
    val detail: String,
    val reasonsAr: List<String>,
    val reasonsEn: List<String>
)

object MediaQualityAnalyzer {

    private fun isOurOutput(file: FileRecord): Boolean =
        file.name.contains("_compressed_") || file.path.contains("/MasarCompressed/")

    fun inspectVideo(
        file: FileRecord,
        minShortSide: Int = 480,
        minBitrateBps: Int = 400_000
    ): MediaQualityReport? {
        if (isOurOutput(file) || !File(file.path).exists()) return null
        val ar = mutableListOf<String>()
        val en = mutableListOf<String>()
        var detail = ""
        val retriever = MediaMetadataRetriever()
        try {
            retriever.setDataSource(file.path)
            val w = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull() ?: 0
            val h = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull() ?: 0
            val bitrate = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_BITRATE)?.toLongOrNull() ?: 0L
            if (w <= 0 || h <= 0) {
                ar.add("فيديو تالف أو غير مقروء")
                en.add("Corrupt or unreadable video")
            } else {
                val shortSide = minOf(w, h)
                if (shortSide < minShortSide) {
                    ar.add("دقة منخفضة (${w}x${h})")
                    en.add("Low resolution (${w}x${h})")
                }
                if (bitrate > 0L && bitrate < minBitrateBps) {
                    ar.add("معدل بيانات ضعيف (${bitrate / 1000} كيلوبت/ث)")
                    en.add("Low bitrate (${bitrate / 1000} kbps)")
                }
                detail = "${w}x${h} · ${bitrate / 1000} kbps"
            }
        } catch (e: Exception) {
            ar.add("فيديو تالف أو غير مقروء")
            en.add("Corrupt or unreadable video")
        } finally {
            runCatching { retriever.release() }
        }
        if (ar.isEmpty()) return null
        return MediaQualityReport(file, detail, ar, en)
    }

    fun inspectAudio(file: FileRecord, minBitrateBps: Int = 96_000): MediaQualityReport? {
        if (!File(file.path).exists()) return null
        val ar = mutableListOf<String>()
        val en = mutableListOf<String>()
        var detail = ""
        val retriever = MediaMetadataRetriever()
        try {
            retriever.setDataSource(file.path)
            val bitrate = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_BITRATE)?.toLongOrNull() ?: 0L
            val duration = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
            if (duration <= 0L) {
                ar.add("ملف صوت تالف أو غير مقروء")
                en.add("Corrupt or unreadable audio")
            } else if (bitrate > 0L && bitrate < minBitrateBps) {
                ar.add("جودة صوت ضعيفة (${bitrate / 1000} كيلوبت/ث)")
                en.add("Low audio quality (${bitrate / 1000} kbps)")
            }
            detail = "${bitrate / 1000} kbps · ${duration / 1000}s"
        } catch (e: Exception) {
            ar.add("ملف صوت تالف أو غير مقروء")
            en.add("Corrupt or unreadable audio")
        } finally {
            runCatching { retriever.release() }
        }
        if (ar.isEmpty()) return null
        return MediaQualityReport(file, detail, ar, en)
    }

    private class ApkInfo(val rec: FileRecord, val pkg: String?, val code: Long, val version: String?)

    /** Flags unreadable APKs and older versions of an app that has a newer APK in the list. */
    fun inspectApks(context: Context, apks: List<FileRecord>): List<MediaQualityReport> {
        val pm = context.packageManager
        val infos = apks.map { rec ->
            val pi = runCatching { pm.getPackageArchiveInfo(rec.path, 0) }.getOrNull()
            if (pi == null) {
                ApkInfo(rec, null, 0L, null)
            } else {
                ApkInfo(rec, pi.packageName, PackageInfoCompat.getLongVersionCode(pi), pi.versionName)
            }
        }
        val reports = mutableListOf<MediaQualityReport>()
        for (info in infos.filter { it.pkg == null }) {
            reports.add(
                MediaQualityReport(
                    file = info.rec,
                    detail = "APK",
                    reasonsAr = listOf("ملف APK تالف أو غير مقروء"),
                    reasonsEn = listOf("Corrupt or unreadable APK")
                )
            )
        }
        val groups = infos.filter { it.pkg != null }.groupBy { it.pkg!! }
        for ((pkg, list) in groups) {
            if (list.size < 2) continue
            val newest = list.maxWithOrNull(compareBy<ApkInfo>({ it.code }, { it.rec.modifiedMs })) ?: continue
            for (old in list) {
                if (old === newest) continue
                val oldV = old.version ?: old.code.toString()
                val newV = newest.version ?: newest.code.toString()
                reports.add(
                    MediaQualityReport(
                        file = old.rec,
                        detail = "$pkg · v$oldV",
                        reasonsAr = listOf("إصدار أقدم من نفس التطبيق (v$oldV)، الأحدث v$newV"),
                        reasonsEn = listOf("Older version of the same app (v$oldV), newest is v$newV")
                    )
                )
            }
        }
        return reports
    }
}
