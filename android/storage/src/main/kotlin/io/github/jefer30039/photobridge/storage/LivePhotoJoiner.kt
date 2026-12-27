package io.github.jefer30039.photobridge.storage

import android.content.Context
import android.graphics.ImageDecoder
import android.net.Uri
import android.util.Log
import androidx.core.net.toUri
import io.github.jefer30039.photobridge.motionphoto.MotionPhoto
import io.github.jefer30039.photobridge.server.assetOf
import io.github.jefer30039.photobridge.server.editionOf
import java.io.IOException
import java.security.MessageDigest
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Cuando ya llegaron la foto y el video de una Live Photo, los sustituye por un único archivo que
 * Google Fotos reproduce. Los sueltos van a la papelera solo después de comprobar el nuevo.
 */
class LivePhotoJoiner(
    context: Context,
    private val dao: ReceivedDao,
    private val scope: CoroutineScope,
    /** De una en una: cada una se carga entera en memoria. */
    private val galleryLock: Mutex,
) {
    private val resolver = context.applicationContext.contentResolver
    private val gallery = Gallery(resolver)

    private val _remaining = MutableStateFlow(0)
    /** Cuántas quedan por unir de las que ya estaban en la tablet. */
    val remaining: StateFlow<Int> = _remaining.asStateFlow()

    fun onReceived(file: ReceivedFile) {
        scope.launch(Dispatchers.IO) { galleryLock.withLock { join(assetOf(file.key), editionOf(file.key)) } }
    }

    /** Las recibidas antes, y las que se quedaron a medias si Android cerró la app. */
    fun joinEarlier() {
        scope.launch(Dispatchers.IO) {
            val finished = dao.finishedLivePhotos().toSet()
            val assets = dao.pairedKeys().map { assetOf(it) to editionOf(it) }.distinct()
                .filter { (asset, edition) -> asset + edition !in finished }
            assets.forEachIndexed { index, (asset, edition) ->
                _remaining.value = assets.size - index
                galleryLock.withLock { join(asset, edition) }
            }
            _remaining.value = 0
        }
    }

    private suspend fun join(asset: String, edition: String) {
        val id = asset + edition
        val known = dao.livePhoto(id)
        if (known?.finished == true) return
        val pair = dao.livePair(asset, edition) ?: return
        val photo = pair.photo
        val video = pair.video
        val hasPhoto = gallery.exists(photo.uri.toUri())
        val hasVideo = gallery.exists(video.uri.toUri())

        var joined = known?.uri?.toUri()?.takeIf(gallery::exists)
        // Si alguien ya borró una de las dos en la galería, no hay nada que unir.
        // Se anota para no volver a mirarla, y así tampoco se queda un aviso de cuando no se pudo unir.
        if (joined == null && !(hasPhoto && hasVideo)) return dao.save(LivePhoto(id, null, problem = null, finished = true))
        try {
            if (joined == null) {
                joined = create(photo, video, read(video))
                dao.save(LivePhoto(id, joined.toString(), problem = null)) // Antes de tocar los originales.
            } else {
                check(joined, if (hasVideo) read(video) else null)
            }
            if (hasVideo) gallery.trash(video.uri.toUri())
            if (hasPhoto) gallery.trash(photo.uri.toUri())
            dao.save(LivePhoto(id, joined.toString(), problem = null, finished = true))
        } catch (e: Exception) {
            Log.w("PhotoBridge", "no se pudo unir ${photo.name}", e)
            dao.save(LivePhoto(id, joined?.toString(), "${photo.name}: ${e.message ?: e.javaClass.simpleName}"))
        } catch (e: OutOfMemoryError) {
            dao.save(LivePhoto(id, joined?.toString(), "${photo.name}: demasiado grande"))
        }
    }

    private fun create(photo: ReceivedFile, video: ReceivedFile, videoBytes: ByteArray): Uri {
        val joined = MotionPhoto.create(read(photo), videoBytes)
        val date = gallery.dateTaken(photo.uri.toUri())
        val tag = photo.sha256.take(8)
        val name = MotionPhoto.filename(photo.name)
        val uri = gallery.insert(name, date, uniqueTag = tag)
        try {
            (resolver.openOutputStream(uri, "w") ?: throw IOException("no se pudo escribir")).use { it.write(joined) }
            check(uri, videoBytes)
            gallery.publish(uri, date)
            // Con el nombre ocupado, MediaStore añade «(1)» detrás de «MP», y el formato no lo admite.
            if (gallery.name(uri) != name) gallery.rename(uri, MotionPhoto.filename(gallery.tagged(photo.name, tag)))
        } catch (e: Throwable) {
            gallery.delete(uri)
            throw e
        }
        return uri
    }

    /** Lo relee del disco: el video tiene que estar intacto y Android tiene que poder abrir la foto. */
    private fun check(uri: Uri, video: ByteArray?) {
        val written = resolver.openInputStream(uri)?.use { it.readBytes() }
        if (written == null || (video != null && !MotionPhoto.contains(written, video))) {
            throw IOException("el archivo unido no se lee bien")
        }
        ImageDecoder.decodeBitmap(ImageDecoder.createSource(resolver, uri)) { decoder, _, _ ->
            decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
            decoder.setTargetSampleSize(8)
        }.recycle()
    }

    /** Lee un original y confirma que sigue siendo el que envió el iPhone. */
    private fun read(file: ReceivedFile): ByteArray {
        val bytes = resolver.openInputStream(file.uri.toUri())?.use { it.readBytes() }
            ?: throw IOException("falta ${file.name}")
        val hash = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
        if (hash != file.sha256) throw IOException("${file.name} cambió desde que llegó")
        return bytes
    }
}
