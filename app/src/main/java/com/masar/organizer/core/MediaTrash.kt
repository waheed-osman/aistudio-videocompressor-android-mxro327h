package com.masar.organizer.core

import android.content.ContentUris
import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.MediaStore

/** Helpers to move original videos to the system trash (Android 11+) without any storage permission. */
object MediaTrash {

    /** Best-effort conversion of a picked/scanned video to its MediaStore Uri. */
    fun toMediaStoreUri(context: Context, uri: Uri, path: String?): Uri? {
        val videoCollection = MediaStore.Video.Media.EXTERNAL_CONTENT_URI
        if (uri.scheme == "content") {
            if (uri.authority == MediaStore.AUTHORITY) {
                // content://media/external/video/media/123  or the photo-picker form ending in the id
                val id = uri.pathSegments.lastOrNull()?.toLongOrNull()
                if (id != null) return ContentUris.withAppendedId(videoCollection, id)
            }
            if (uri.authority == "com.android.providers.media.documents") {
                val docId = runCatching { DocumentsContract.getDocumentId(uri) }.getOrNull()
                val parts = docId?.split(":")
                if (parts != null && parts.size == 2 && parts[0] == "video") {
                    val id = parts[1].toLongOrNull()
                    if (id != null) return ContentUris.withAppendedId(videoCollection, id)
                }
            }
        }
        if (path != null) {
            runCatching {
                context.contentResolver.query(
                    videoCollection,
                    arrayOf(MediaStore.Video.Media._ID),
                    "${MediaStore.Video.Media.DATA}=?",
                    arrayOf(path),
                    null
                )?.use { c ->
                    if (c.moveToFirst()) return ContentUris.withAppendedId(videoCollection, c.getLong(0))
                }
            }
        }
        return null
    }
}
