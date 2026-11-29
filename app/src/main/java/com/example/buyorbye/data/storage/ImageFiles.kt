package com.example.buyorbye.data.storage

import android.content.ContentResolver
import android.net.Uri
import android.webkit.MimeTypeMap

/**
 * The real MIME type of a picked image (JPEG, PNG, WebP, HEIC, ...), so uploads keep their format.
 * Uses the ContentResolver for content:// URIs and the file extension otherwise.
 * Returns null when the file is not an image (storage.rules only accept "image/" content types).
 */
fun imageMimeTypeOf(contentResolver: ContentResolver, uri: Uri): String? {
    val type = runCatching { contentResolver.getType(uri) }.getOrNull()
        ?: MimeTypeMap.getFileExtensionFromUrl(uri.toString())
            ?.takeIf { it.isNotBlank() }
            ?.let { MimeTypeMap.getSingleton().getMimeTypeFromExtension(it.lowercase()) }
    return type?.lowercase()?.takeIf { it.startsWith("image/") }
}

/** File extension for an image MIME type, e.g. image/png -> png. */
fun imageFileExtensionFor(mimeType: String): String =
    MimeTypeMap.getSingleton().getExtensionFromMimeType(mimeType) ?: "img"
