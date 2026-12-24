package io.github.jefer30039.photobridge.storage

import android.content.Context
import android.net.Uri
import android.os.Environment
import android.os.StatFs
import io.github.jefer30039.photobridge.server.FileStore
import io.github.jefer30039.photobridge.server.IncomingFile
import io.github.jefer30039.photobridge.server.PendingFile
import java.io.IOException
import java.io.OutputStream

/**
 * Escribe directamente en una entrada de MediaStore marcada como `IS_PENDING`. Mientras está así la
 * galería no la ve, de modo que hace de archivo temporal sin tener que copiar los datos dos veces.
 */
class MediaStoreFileStore(
    context: Context,
    private val dao: ReceivedDao,
    /** Se llama con cada archivo ya verificado y publicado. */
    private val onReceived: (ReceivedFile) -> Unit = {},
) : FileStore {
    private val resolver = context.applicationContext.contentResolver
    private val gallery = Gallery(resolver)

    override suspend fun sha256Of(key: String) = dao.sha256Of(key)

    override suspend fun missing(keys: List<String>): List<String> {
        // SQLite limita la cantidad de parámetros por consulta.
        val existing = keys.chunked(500).flatMapTo(HashSet()) { dao.existing(it) }
        return keys.filterNot(existing::contains)
    }

    override suspend fun count() = dao.count()

    override fun freeBytes() = StatFs(Environment.getExternalStorageDirectory().path).availableBytes

    override suspend fun create(file: IncomingFile): PendingFile {
        val uri = gallery.insert(file.filename, file.createdAtMillis, uniqueTag = file.sha256.take(8))
        val output = try {
            resolver.openOutputStream(uri, "w") ?: throw IOException("no se pudo abrir $uri")
        } catch (e: Exception) {
            gallery.delete(uri)
            throw e
        }
        return MediaStorePendingFile(uri, output, file)
    }

    private inner class MediaStorePendingFile(
        private val uri: Uri,
        override val output: OutputStream,
        private val file: IncomingFile,
    ) : PendingFile {
        override suspend fun commit(size: Long) {
            gallery.publish(uri, file.createdAtMillis)
            val received = ReceivedFile(
                key = file.key,
                sha256 = file.sha256,
                name = gallery.name(uri) ?: file.filename,
                uri = uri.toString(),
                size = size,
                receivedAt = System.currentTimeMillis(),
            )
            dao.save(received)
            onReceived(received)
        }

        override suspend fun discard() {
            runCatching { output.close() }
            gallery.delete(uri)
        }
    }
}
