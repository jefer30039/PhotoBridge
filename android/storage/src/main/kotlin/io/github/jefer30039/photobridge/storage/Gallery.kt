package io.github.jefer30039.photobridge.storage

import android.content.ContentResolver
import android.content.ContentValues
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.util.Log
import java.io.File
import java.io.IOException

/** Crea archivos en `Pictures/iPhone` y `Pictures/iPhone Capturas` (en Android 10, los videos en `Movies`). Nadie más los ve hasta [publish]. */
internal class Gallery(private val resolver: ContentResolver) {
    /** @param uniqueTag se añade al nombre si MediaStore no encuentra uno libre. */
    fun insert(filename: String, createdAtMillis: Long?, uniqueTag: String, album: String = ALBUM): Uri {
        val mime = mimeTypeOf(filename)
        val volume = MediaStore.VOLUME_EXTERNAL_PRIMARY
        val (collection, folder) = when {
            mime.startsWith("image/") -> MediaStore.Images.Media.getContentUri(volume) to Environment.DIRECTORY_PICTURES
            mime.startsWith("video/") -> MediaStore.Video.Media.getContentUri(volume) to VIDEO_FOLDER
            else -> MediaStore.Downloads.getContentUri(volume) to Environment.DIRECTORY_DOWNLOADS
        }
        fun values(name: String) = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, name)
            put(MediaStore.MediaColumns.MIME_TYPE, mime)
            put(MediaStore.MediaColumns.RELATIVE_PATH, "$folder/$album")
            put(MediaStore.MediaColumns.IS_PENDING, 1)
            createdAtMillis?.let { put(MediaStore.MediaColumns.DATE_TAKEN, it) }
        }
        // MediaStore ya agrega «(1)», «(2)»… a los nombres repetidos, pero se rinde tras unos 30.
        val inserted = runCatching { resolver.insert(collection, values(filename)) }.getOrNull()
            ?: resolver.insert(collection, values(tagged(filename, uniqueTag)))
        return inserted ?: throw IOException("MediaStore no aceptó $filename")
    }

    fun publish(uri: Uri, createdAtMillis: Long?) {
        createdAtMillis?.let { setFileDate(uri, it) }
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.IS_PENDING, 0)
            createdAtMillis?.let { put(MediaStore.MediaColumns.DATE_TAKEN, it) }
        }
        if (resolver.update(uri, values, null, null) == 0) throw IOException("no se pudo publicar $uri")
    }

    fun delete(uri: Uri) {
        resolver.delete(uri, null, null)
    }

    /** A la papelera, donde Android lo guarda 30 días. Antes de Android 11 no hay papelera. */
    fun trash(uri: Uri) {
        val changed = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            resolver.update(uri, ContentValues().apply { put(MediaStore.MediaColumns.IS_TRASHED, 1) }, null, null)
        } else {
            resolver.delete(uri, null, null)
        }
        if (changed == 0) throw IOException("no se pudo quitar el archivo suelto")
    }

    /** `false` también si está en la papelera: al preguntar por un archivo concreto, Android la incluye. */
    fun exists(uri: Uri): Boolean {
        val hasTrash = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R
        val column = if (hasTrash) MediaStore.MediaColumns.IS_TRASHED else MediaStore.MediaColumns._ID
        return resolver.query(uri, arrayOf(column), null, null, null)?.use {
            it.moveToFirst() && (!hasTrash || it.getInt(0) == 0)
        } ?: false
    }

    /** Lo que ocupa en el disco, no lo que dice MediaStore. `null` si no se puede leer. */
    fun size(uri: Uri): Long? =
        runCatching { resolver.openFileDescriptor(uri, "r")?.use { it.statSize } }.getOrNull()?.takeIf { it > 0 }

    fun rename(uri: Uri, name: String) {
        val values = ContentValues().apply { put(MediaStore.MediaColumns.DISPLAY_NAME, name) }
        if (resolver.update(uri, values, null, null) == 0) throw IOException("no se pudo renombrar $uri")
    }

    fun name(uri: Uri): String? = column(uri, MediaStore.MediaColumns.DISPLAY_NAME)

    /** La fecha de la foto o, si no la lleva dentro, la del archivo, que se puso al recibirla. */
    fun dateTaken(uri: Uri): Long? = column(uri, MediaStore.MediaColumns.DATE_TAKEN)?.toLongOrNull()
        ?: column(uri, MediaStore.MediaColumns.DATE_MODIFIED)?.toLongOrNull()?.times(1000)

    /**
     * Al publicar, Android recalcula `DATE_TAKEN` con los metadatos del archivo. Las capturas de
     * pantalla y los videos sin fecha usan la del archivo, así que también se fija esa.
     */
    private fun setFileDate(uri: Uri, millis: Long) {
        val path = column(uri, MediaStore.MediaColumns.DATA) ?: return
        if (!File(path).setLastModified(millis)) Log.w("PhotoBridge", "sin fecha de archivo: $path")
    }

    private fun column(uri: Uri, name: String): String? =
        resolver.query(uri, arrayOf(name), null, null, null)?.use {
            if (it.moveToFirst()) it.getString(0) else null
        }

    fun tagged(filename: String, tag: String): String {
        val dot = filename.lastIndexOf('.')
        return if (dot < 0) "${filename}_$tag" else "${filename.substring(0, dot)}_$tag${filename.substring(dot)}"
    }

    companion object {
        const val ALBUM = "iPhone"

        /** Aparte, porque Google Fotos deja elegir qué carpetas subir. */
        const val SCREENSHOTS = "iPhone Capturas"

        // Android 10 no admite videos en Pictures.
        private val VIDEO_FOLDER: String =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) Environment.DIRECTORY_PICTURES
            else Environment.DIRECTORY_MOVIES
    }
}
