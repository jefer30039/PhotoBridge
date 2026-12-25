package io.github.jefer30039.photobridge.storage

import android.content.Context
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import androidx.core.net.toUri
import androidx.room.Room
import androidx.test.platform.app.InstrumentationRegistry
import io.github.jefer30039.photobridge.server.IncomingFile
import java.security.MessageDigest
import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Con la galería de verdad: quitar una versión anterior no puede dejar al usuario sin foto. */
class EditionsTest {
    private val context: Context = InstrumentationRegistry.getInstrumentation().targetContext
    private val assets = InstrumentationRegistry.getInstrumentation().context.assets
    private val database = Room.inMemoryDatabaseBuilder(context, ReceivedDatabase::class.java).build()
    private val dao = database.received()
    private val scope = CoroutineScope(SupervisorJob())
    private val lock = Mutex()
    private val joiner = LivePhotoJoiner(context, dao, scope, lock)
    private val store = MediaStoreFileStore(context, dao, lock) { joiner.onReceived(it) }
    private val gallery = Gallery(context.contentResolver)

    private val asset = "${UUID.randomUUID()}/L0/001"
    private val name = "T${System.nanoTime()}"
    private val photo = assets.open("photo.jpg").use { it.readBytes() }
    private val video = assets.open("video.mov").use { it.readBytes() }
    // Otra foto válida: lo que va detrás del final de un JPEG se ignora.
    private val edited = photo + byteArrayOf(1, 2, 3)

    @After
    fun close() {
        scope.cancel()
        database.close()
        for (uri in visible()) context.contentResolver.delete(uri, null, null)
    }

    @Test
    fun laEditadaSustituyeAlOriginal() = runBlocking {
        val original = receive("$name.JPG", photo)
        val new = receive("$name~pb5.JPG", edited)
        assertEquals(2, visible().size)

        assertEquals(1, store.retireOthers(listOf("$asset/$name~pb5.JPG")))
        assertEquals(listOf(new), visible())
        assertRetired(original)
        assertEquals(0, store.retireOthers(listOf("$asset/$name~pb5.JPG")))
        // Si se deshace la edición, el original vuelve a hacer falta.
        assertEquals(listOf("$asset/$name.JPG"), store.missing(listOf("$asset/$name.JPG", "$asset/$name~pb5.JPG")))
    }

    @Test
    fun volverAlOriginalQuitaLaEditada() = runBlocking {
        receive("$name.JPG", photo)
        receive("$name~pb5.JPG", edited)
        store.retireOthers(listOf("$asset/$name~pb5.JPG"))
        val back = receive("$name.JPG", photo)
        assertEquals(1, store.retireOthers(listOf("$asset/$name.JPG")))
        assertEquals(listOf(back), visible())
    }

    @Test
    fun siLaNuevaNoLlegoNoSeQuitaNada() = runBlocking {
        val original = receive("$name.JPG", photo)
        assertEquals(0, store.retireOthers(listOf("$asset/$name~pb5.JPG")))
        // Llegó la foto, pero no su video.
        val new = receive("$name~pb5.JPG", edited)
        assertEquals(0, store.retireOthers(listOf("$asset/$name~pb5.JPG", "$asset/$name~pb5.MOV")))
        // Llegó, pero ya no está en la galería.
        gallery.trash(new)
        assertFalse(gallery.exists(new))
        assertEquals(0, store.retireOthers(listOf("$asset/$name~pb5.JPG")))
        assertEquals(listOf(original), visible())
    }

    @Test
    fun unaListaIncompletaDeLaMismaVersionNoQuitaNada() = runBlocking {
        receive("$name.JPG", photo)
        receive("$name.DNG", edited)
        assertEquals(0, store.retireOthers(listOf("$asset/$name.JPG")))
        assertEquals(2, visible().size)
    }

    @Test
    fun otrasFotosNoSeTocan() = runBlocking {
        val other = "${asset}9" // Empieza igual que el asset, pero es otro.
        val untouched = receive("$name.JPG", photo, other)
        receive("$name.JPG", photo)
        val new = receive("$name~pb5.JPG", edited)
        assertEquals(1, store.retireOthers(listOf("$asset/$name~pb5.JPG", "$other/$name.JPG")))
        assertEquals(setOf(untouched, new), visible().toSet())
    }

    @Test
    fun dosLivePhotosConElMismoNombreAcabanEnMP() = runBlocking {
        for (one in listOf(asset, "${asset}9")) {
            receive("$name.JPG", photo, one)
            receive("$name.MOV", video, one)
            val shown = gallery.name(joined(one)).orEmpty()
            assertTrue(shown, shown.endsWith("MP.JPG"))
        }
        assertEquals(2, visible().size)
    }

    @Test
    fun laLivePhotoEditadaSustituyeALaUnida() = runBlocking {
        receive("$name.JPG", photo)
        receive("$name.MOV", video)
        val old = joined(asset)
        receive("$name~pb5.JPG", edited)
        receive("$name~pb5.MOV", video)
        // Sin esperar a que se una la nueva: en la vida real el aviso llega enseguida.
        assertEquals(1, store.retireOthers(listOf("$asset/$name~pb5.JPG", "$asset/$name~pb5.MOV")))
        val new = joined("$asset~pb5")
        assertEquals(listOf(new), visible())
        assertRetired(old)
        assertNull(dao.livePhoto(asset))
        assertEquals(0, store.retireOthers(listOf("$asset/$name~pb5.JPG", "$asset/$name~pb5.MOV")))
        assertTrue(store.missing(listOf("$asset/$name~pb5.JPG", "$asset/$name~pb5.MOV")).isEmpty())

        // Y si se deshace la edición, vuelve la de antes.
        receive("$name.JPG", photo)
        receive("$name.MOV", video)
        assertEquals(1, store.retireOthers(listOf("$asset/$name.JPG", "$asset/$name.MOV")))
        assertEquals(listOf(joined(asset)), visible())
    }

    @Test
    fun soloConfirmaLoQueSigueEnLaGaleria() = runBlocking {
        val photoKey = "$asset/$name.JPG"
        val uri = receive("$name.JPG", photo)
        assertEquals(listOf(photoKey), kept(photoKey, "$asset/otra.JPG"))
        // Recortada desde otra app: ya no es la que envió el iPhone.
        context.contentResolver.openOutputStream(uri, "wt")!!.use { it.write(photo, 0, photo.size / 2) }
        assertTrue(kept(photoKey).isEmpty())
        gallery.trash(uri)
        assertTrue(kept(photoKey).isEmpty())
        // Sigue constando como recibida: liberar espacio en Android no hace que se reenvíe.
        assertEquals(listOf(photoKey), store.check(listOf(photoKey, "$asset/otra.JPG")).map { it.key })
        assertTrue(store.missing(listOf(photoKey)).isEmpty())
    }

    @Test
    fun confirmaLasDosMitadesDeUnaLivePhotoUnida() = runBlocking {
        val keys = arrayOf("$asset/$name.JPG", "$asset/$name.MOV")
        receive("$name.JPG", photo)
        receive("$name.MOV", video)
        val joined = joined(asset)
        assertEquals(keys.toSet(), kept(*keys).toSet())
        gallery.trash(joined)
        assertTrue(kept(*keys).isEmpty())
    }

    private suspend fun kept(vararg keys: String) = store.check(keys.toList()).filter { it.present }.map { it.key }

    private suspend fun receive(file: String, bytes: ByteArray, of: String = asset): Uri {
        val hash = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
        val shown = file.replace(Regex("~pb\\d+"), "")
        val pending = store.create(IncomingFile("$of/$file", shown, hash, 1_700_000_000_000))
        pending.output.use { it.write(bytes) }
        pending.commit(bytes.size.toLong())
        return dao.filesOf(of).single { it.key == "$of/$file" }.uri.toUri()
    }

    private suspend fun joined(id: String): Uri = withTimeout(20_000) {
        while (dao.livePhoto(id)?.finished != true) {
            check(dao.livePhoto(id)?.problem == null) { "no se unió: ${dao.livePhoto(id)?.problem}" }
            delay(50)
        }
        dao.livePhoto(id)!!.uri!!.toUri()
    }

    /** Lo de esta prueba que se ve en la galería. La papelera no sale en la consulta. */
    private fun visible(): List<Uri> = listOf(
        MediaStore.Images.Media.EXTERNAL_CONTENT_URI, MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
    ).flatMap { collection ->
        context.contentResolver.query(
            collection, arrayOf(MediaStore.MediaColumns._ID), "${MediaStore.MediaColumns.DISPLAY_NAME} LIKE ?",
            arrayOf("$name%"), null,
        )!!.use { rows -> List(rows.count) { rows.moveToPosition(it); rows.getLong(0) } }
            .map { id ->
                val volume = MediaStore.VOLUME_EXTERNAL_PRIMARY
                val base = if (collection == MediaStore.Images.Media.EXTERNAL_CONTENT_URI) {
                    MediaStore.Images.Media.getContentUri(volume)
                } else {
                    MediaStore.Video.Media.getContentUri(volume)
                }
                Uri.withAppendedPath(base, id.toString())
            }
    }

    /** En la papelera, de donde se puede recuperar. Android 10 no tiene. */
    private fun assertRetired(uri: Uri) {
        assertFalse(gallery.exists(uri))
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return
        val query = android.os.Bundle().apply { putInt(MediaStore.QUERY_ARG_MATCH_TRASHED, MediaStore.MATCH_INCLUDE) }
        val trashed = context.contentResolver.query(uri, arrayOf(MediaStore.MediaColumns.IS_TRASHED), query, null)!!
            .use { it.moveToFirst() && it.getInt(0) == 1 }
        assertTrue("no está en la papelera: $uri", trashed)
    }
}
