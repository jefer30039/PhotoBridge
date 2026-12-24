package io.github.jefer30039.photobridge.storage

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Environment
import android.os.StatFs
import android.provider.MediaStore
import android.util.Log
import io.github.jefer30039.photobridge.server.FileStore
import io.github.jefer30039.photobridge.server.IncomingFile
import io.github.jefer30039.photobridge.server.PendingFile
import java.io.File
import java.io.IOException
import java.io.OutputStream

/**
 * Escribe directamente en una entrada de MediaStore marcada como `IS_PENDING`. Mientras está así la
 * galería no la ve, de modo que hace de archivo temporal sin tener que copiar los datos dos veces.
 */
class MediaStoreFileStore(context: Context, private val dao: ReceivedDao) : FileStore {
    private val resolver = context.applicationContext.contentResolver

    override suspend fun sha256Of(key: String) = dao.sha256Of(key)

    override suspend fun missing(keys: List<String>): List<String> {
        // SQLite limita la cantidad de parámetros por consulta.
        val existing = keys.chunked(500).flatMapTo(HashSet()) { dao.existing(it) }
        return keys.filterNot(existing::contains)
    }

    override suspend fun count() = dao.count()

    override fun freeBytes() = StatFs(Environment.getExternalStorageDirectory().path).availableBytes

    override suspend fun create(file: IncomingFile): PendingFile {
        val uri = insert(file)
        val output = try {
            resolver.openOutputStream(uri, "w") ?: throw IOException("no se pudo abrir $uri")
        } catch (e: Exception) {
            resolver.delete(uri, null, null)
            throw e
        }
        return MediaStorePendingFile(uri, output, file)
    }

    private fun insert(file: IncomingFile): Uri {
        val mime = mimeTypeOf(file.filename)
        val volume = MediaStore.VOLUME_EXTERNAL_PRIMARY
        val (collection, folder) = when {
            mime.startsWith("image/") -> MediaStore.Images.Media.getContentUri(volume) to Environment.DIRECTORY_PICTURES
            mime.startsWith("video/") -> MediaStore.Video.Media.getContentUri(volume) to Environment.DIRECTORY_PICTURES
            else -> MediaStore.Downloads.getContentUri(volume) to Environment.DIRECTORY_DOWNLOADS
        }
        fun values(name: String) = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, name)
            put(MediaStore.MediaColumns.MIME_TYPE, mime)
            put(MediaStore.MediaColumns.RELATIVE_PATH, "$folder/$ALBUM")
            put(MediaStore.MediaColumns.IS_PENDING, 1)
            file.createdAtMillis?.let { put(MediaStore.MediaColumns.DATE_TAKEN, it) }
        }
        // MediaStore ya agrega «(1)», «(2)»… a los nombres repetidos, pero se rinde tras unos 30.
        val inserted = runCatching { resolver.insert(collection, values(file.filename)) }.getOrNull()
            ?: resolver.insert(collection, values(uniqueName(file)))
        return inserted ?: throw IOException("MediaStore no aceptó ${file.filename}")
    }

    private fun uniqueName(file: IncomingFile): String {
        val base = file.filename.substringBeforeLast('.')
        val extension = file.filename.substringAfterLast('.', "")
        val suffixed = "${base}_${file.sha256.take(8)}"
        return if (extension.isEmpty()) suffixed else "$suffixed.$extension"
    }

    private inner class MediaStorePendingFile(
        private val uri: Uri,
        override val output: OutputStream,
        private val file: IncomingFile,
    ) : PendingFile {
        override suspend fun commit(size: Long) {
            file.createdAtMillis?.let(::setFileDate)
            val published = ContentValues().apply {
                put(MediaStore.MediaColumns.IS_PENDING, 0)
                file.createdAtMillis?.let { put(MediaStore.MediaColumns.DATE_TAKEN, it) }
            }
            if (resolver.update(uri, published, null, null) == 0) throw IOException("no se pudo publicar $uri")
            dao.save(
                ReceivedFile(
                    key = file.key,
                    sha256 = file.sha256,
                    name = column(MediaStore.MediaColumns.DISPLAY_NAME) ?: file.filename,
                    uri = uri.toString(),
                    size = size,
                    receivedAt = System.currentTimeMillis(),
                ),
            )
        }

        override suspend fun discard() {
            runCatching { output.close() }
            resolver.delete(uri, null, null)
        }

        /**
         * Al publicar, Android recalcula `DATE_TAKEN` con los metadatos del archivo. Las capturas de
         * pantalla y los videos sin fecha usan la del archivo, así que también se fija esa.
         */
        private fun setFileDate(millis: Long) {
            val path = column(MediaStore.MediaColumns.DATA) ?: return
            if (!File(path).setLastModified(millis)) Log.w("PhotoBridge", "sin fecha de archivo: $path")
        }

        private fun column(name: String): String? =
            resolver.query(uri, arrayOf(name), null, null, null)?.use {
                if (it.moveToFirst()) it.getString(0) else null
            }
    }

    private companion object {
        const val ALBUM = "iPhone"
    }
}
