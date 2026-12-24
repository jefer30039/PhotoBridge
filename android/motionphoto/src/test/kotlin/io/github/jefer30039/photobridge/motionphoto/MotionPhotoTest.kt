package io.github.jefer30039.photobridge.motionphoto

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class MotionPhotoTest {
    private fun resource(name: String) = javaClass.getResourceAsStream("/$name")!!.readBytes()
    private val video = resource("video.mov")

    @Test
    fun `une un HEIC y conserva la imagen`() {
        val photo = resource("photo.heic")
        val result = MotionPhoto.create(photo, video)
        assertTrue(MotionPhoto.contains(result, video))
        // Los datos de la imagen siguen ahí, byte a byte, solo que movidos.
        val before = boxes(photo).single { it.type == "mdat" }
        val after = boxes(result).first { it.type == "mdat" }
        assertContentEquals(photo.copyOfRange(before.start, before.end), result.copyOfRange(after.start, after.end))
        assertEquals(listOf("ftyp", "meta", "mdat", "mdat", "mpvd"), boxes(result).map { it.type })
    }

    @Test
    fun `conserva los metadatos que ya traia`() {
        val result = MotionPhoto.create(resource("rated.heic"), video)
        val xmp = Heic(result.copyOf(result.size - video.size - 8)).xmp()!!
        assertTrue("xmp:Rating=\"5\"" in xmp)
        assertTrue("GCamera:MotionPhoto=\"1\"" in xmp)
    }

    @Test
    fun `une un JPEG`() {
        val result = MotionPhoto.create(resource("photo.jpg"), video)
        assertTrue(MotionPhoto.contains(result, video))
        assertTrue("Item:Mime=\"image/jpeg\"" in Jpeg(result).xmp()!!)
    }

    @Test
    fun `no une dos veces ni acepta otra cosa`() {
        val photo = resource("photo.heic")
        assertFailsWith<UnsupportedPhotoException> { MotionPhoto.create(MotionPhoto.create(photo, video), video) }
        assertFailsWith<UnsupportedPhotoException> { MotionPhoto.create(photo.copyOf(photo.size / 2), video) }
        assertFailsWith<UnsupportedPhotoException> { MotionPhoto.create(photo, ByteArray(100)) }
        assertFalse(MotionPhoto.contains(photo, video))
    }

    @Test
    fun `lee el momento de la foto`() {
        assertEquals(-1, LivePhotoVideo(video).stillTimeUs)
        // Pista de metadatos con un hueco de 900/600 s antes de la única muestra.
        val elst = Writer().uint(0, 4).uint(2, 4)
            .uint(900, 4).uint(0xffffffff, 4).uint(0x10000, 4)
            .uint(1, 4).uint(0, 4).uint(0x10000, 4).toByteArray()
        val stsd = box("stsd", Writer().uint(0, 4).uint(1, 4).text("....mebxcom.apple.quicktime.still-image-time").toByteArray())
        val trak = box("trak", box("edts", box("elst", elst)) + box("mdia", box("minf", box("stbl", stsd))))
        val mvhd = box("mvhd", Writer().uint(0, 4).uint(0, 8).uint(600, 4).uint(2000, 4).toByteArray())
        assertEquals(1_500_000, LivePhotoVideo(box("moov", mvhd + trak)).stillTimeUs)
    }

    @Test
    fun `nombre con MP al final`() {
        assertEquals("IMG_1234MP.HEIC", MotionPhoto.filename("IMG_1234.HEIC"))
        assertEquals("IMG_1234 (1)MP.HEIC", MotionPhoto.filename("IMG_1234 (1).HEIC"))
    }
}
