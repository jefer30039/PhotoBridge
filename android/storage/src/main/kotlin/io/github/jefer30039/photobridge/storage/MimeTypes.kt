package io.github.jefer30039.photobridge.storage

import android.webkit.MimeTypeMap

/** Los formatos del iPhone van a mano: no todos los Android conocen HEIC o DNG por su extensión. */
private val iphoneTypes = mapOf(
    "heic" to "image/heic",
    "heif" to "image/heif",
    "jpg" to "image/jpeg",
    "jpeg" to "image/jpeg",
    "png" to "image/png",
    "gif" to "image/gif",
    "webp" to "image/webp",
    "dng" to "image/x-adobe-dng",
    "tif" to "image/tiff",
    "tiff" to "image/tiff",
    "mov" to "video/quicktime",
    "mp4" to "video/mp4",
    "m4v" to "video/mp4",
)

internal fun mimeTypeOf(filename: String): String {
    val extension = filename.substringAfterLast('.', "").lowercase()
    return iphoneTypes[extension]
        ?: MimeTypeMap.getSingleton().getMimeTypeFromExtension(extension)
        ?: "application/octet-stream"
}
