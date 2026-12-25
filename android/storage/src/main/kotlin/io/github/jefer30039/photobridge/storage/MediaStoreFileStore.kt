package io.github.jefer30039.photobridge.storage

import android.content.Context
import android.net.Uri
import android.os.Environment
import android.os.StatFs
import android.util.Log
import androidx.core.net.toUri
import io.github.jefer30039.photobridge.server.FileStore
import io.github.jefer30039.photobridge.server.IncomingFile
import io.github.jefer30039.photobridge.server.CheckedFile
import io.github.jefer30039.photobridge.server.PendingFile
import io.github.jefer30039.photobridge.server.assetOf
import io.github.jefer30039.photobridge.server.editionOf
import java.io.IOException
import java.io.OutputStream
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Escribe directamente en una entrada de MediaStore marcada como `IS_PENDING`. Mientras está así la
 * galería no la ve, de modo que hace de archivo temporal sin tener que copiar los datos dos veces.
 */
class MediaStoreFileStore(
    context: Context,
    private val dao: ReceivedDao,
    /** El mismo que [LivePhotoJoiner]: no se quita una versión mientras se está uniendo. */
    private val galleryLock: Mutex,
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

    override suspend fun retireOthers(current: List<String>): Int = galleryLock.withLock {
        current.groupBy(::assetOf).entries.sumOf { (asset, keys) -> retireOthers(asset, keys) }
    }

    private suspend fun retireOthers(asset: String, current: List<String>): Int {
        val edition = current.map(::editionOf).distinct().singleOrNull() ?: return 0
        val byEdition = dao.filesOf(asset).groupBy { editionOf(it.key) }
        val others = byEdition - edition
        if (others.isEmpty()) return 0

        // Antes de quitar nada, la vigente tiene que estar entera y a la vista.
        val joined = joinedFile(asset + edition)
        val arrived = byEdition[edition].orEmpty()
            .filter { joined != null || gallery.exists(it.uri.toUri()) }
            .mapTo(HashSet()) { it.key }
        if (!arrived.containsAll(current)) return 0

        return others.count { (other, files) ->
            try {
                (files.map { it.uri.toUri() } + listOfNotNull(joinedFile(asset + other)))
                    .filter(gallery::exists)
                    .forEach(gallery::trash)
                dao.forget(files.map { it.key }, livePhoto = asset + other)
                true
            } catch (e: Exception) {
                // Se queda anotada: se vuelve a intentar la próxima vez que se revise esa foto.
                Log.w("PhotoBridge", "no se pudo quitar la versión anterior de $asset", e)
                false
            }
        }
    }

    override suspend fun check(keys: List<String>): List<CheckedFile> = galleryLock.withLock {
        val files = keys.chunked(500).flatMap { dao.filesFor(it) }
        files.map { CheckedFile(it.key, it.size, it.receivedAt, present = isPresent(it)) }
    }

    private suspend fun isPresent(file: ReceivedFile): Boolean {
        val loose = file.uri.toUri()
        if (gallery.exists(loose)) return gallery.size(loose) == file.size
        // Si es la mitad de una Live Photo, está dentro del archivo unido, que ya se comprobó.
        val asset = assetOf(file.key)
        val edition = editionOf(file.key)
        val joined = dao.livePhoto(asset + edition)?.takeIf { it.finished }?.uri?.toUri() ?: return false
        val pair = dao.livePair(asset, edition) ?: return false
        if (file.key != pair.photo.key && file.key != pair.video.key) return false
        // Unirla cambia un poco los metadatos de la foto; el video va entero.
        val expected = pair.video.size + pair.photo.size * 9 / 10
        return gallery.exists(joined) && (gallery.size(joined) ?: 0) >= expected
    }

    private suspend fun joinedFile(livePhoto: String): Uri? =
        dao.livePhoto(livePhoto)?.uri?.toUri()?.takeIf(gallery::exists)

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
