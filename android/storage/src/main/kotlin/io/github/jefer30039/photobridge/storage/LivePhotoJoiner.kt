package io.github.jefer30039.photobridge.storage

import android.content.ContentResolver
import android.content.Context
import android.graphics.ImageDecoder
import android.net.Uri
import android.util.Log
import io.github.jefer30039.photobridge.motionphoto.MotionPhoto
import java.io.IOException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import androidx.core.net.toUri

/**
 * Cuando ya llegaron la foto y el video de una Live Photo, crea además un único archivo que Google
 * Fotos reproduce. Los dos originales se conservan.
 */
class LivePhotoJoiner(context: Context, private val dao: ReceivedDao, private val scope: CoroutineScope) {
    private val resolver: ContentResolver = context.applicationContext.contentResolver
    private val gallery = Gallery(resolver)
    private val oneAtATime = Mutex() // Cada una se carga entera en memoria.

    fun onReceived(file: ReceivedFile) {
        // La clave es «asset/archivo», y las dos mitades son del mismo asset.
        val asset = file.key.substringBeforeLast('/')
        scope.launch(Dispatchers.IO) { oneAtATime.withLock { join(asset) } }
    }

    private suspend fun join(asset: String) {
        if (dao.livePhoto(asset)?.uri != null) return
        val files = dao.filesOf("$asset/")
        val video = files.firstOrNull { it.extension == "mov" } ?: return
        val photo = files.firstOrNull { it.extension in STILLS && it.baseName == video.baseName } ?: return
        val result = try {
            LivePhoto(asset, uri = create(photo, video).toString(), problem = null)
        } catch (e: Exception) {
            Log.w("PhotoBridge", "no se pudo unir ${photo.name}", e)
            LivePhoto(asset, uri = null, problem = "${photo.name}: ${e.message ?: e.javaClass.simpleName}")
        } catch (e: OutOfMemoryError) {
            LivePhoto(asset, uri = null, problem = "${photo.name}: demasiado grande")
        }
        dao.save(result)
    }

    private fun create(photo: ReceivedFile, video: ReceivedFile): Uri {
        val videoBytes = read(video)
        val joined = MotionPhoto.create(read(photo), videoBytes)
        val date = gallery.dateTaken(photo.uri.toUri())
        val uri = gallery.insert(MotionPhoto.filename(photo.name), date, uniqueTag = photo.sha256.take(8))
        try {
            (resolver.openOutputStream(uri, "w") ?: throw IOException("no se pudo escribir")).use { it.write(joined) }
            check(uri, videoBytes)
            gallery.publish(uri, date)
        } catch (e: Throwable) {
            gallery.delete(uri)
            throw e
        }
        return uri
    }

    /** Lo relee del disco: el video tiene que estar intacto y Android tiene que poder abrir la foto. */
    private fun check(uri: Uri, video: ByteArray) {
        val written = resolver.openInputStream(uri)?.use { it.readBytes() }
        if (written == null || !MotionPhoto.contains(written, video)) throw IOException("el archivo unido no se lee bien")
        ImageDecoder.decodeBitmap(ImageDecoder.createSource(resolver, uri)) { decoder, _, _ ->
            decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
            decoder.setTargetSampleSize(8)
        }.recycle()
    }

    private fun read(file: ReceivedFile): ByteArray =
        resolver.openInputStream(file.uri.toUri())?.use { it.readBytes() } ?: throw IOException("falta ${file.name}")

    private val ReceivedFile.original get() = key.substringAfterLast('/')
    private val ReceivedFile.extension get() = original.substringAfterLast('.', "").lowercase()
    private val ReceivedFile.baseName get() = original.substringBeforeLast('.')

    private companion object {
        val STILLS = setOf("heic", "heif", "jpg", "jpeg")
    }
}
