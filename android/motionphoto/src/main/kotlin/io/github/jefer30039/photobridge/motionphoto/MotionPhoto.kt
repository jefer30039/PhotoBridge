package io.github.jefer30039.photobridge.motionphoto

import java.io.File

/**
 * Une la foto y el video de una Live Photo en una Motion Photo de Google: un solo archivo que
 * sigue siendo una foto normal y lleva el video al final. No recodifica nada.
 *
 * https://developer.android.com/media/platform/motion-photo-format
 */
object MotionPhoto {
    private const val BOX_HEADER = 8

    /** @throws UnsupportedPhotoException si no se puede hacer con garantías. */
    fun create(photo: ByteArray, video: ByteArray): ByteArray {
        val live = LivePhotoVideo(video)
        return if (isJpeg(photo)) {
            val jpeg = Jpeg(photo)
            jpeg.withXmp(motionPhotoXmp(jpeg.xmp(), "image/jpeg", live.mime, video.size, 0, live.stillTimeUs)) + video
        } else {
            val heic = Heic(photo)
            // En HEIC el video va dentro de una caja propia; el «padding» es su cabecera.
            heic.withXmp(motionPhotoXmp(heic.xmp(), "image/heic", live.mime, video.size, BOX_HEADER, live.stillTimeUs)) +
                box("mpvd", video)
        }
    }

    /** Vuelve a abrir el resultado y comprueba que dentro está el mismo video. */
    fun contains(motionPhoto: ByteArray, video: ByteArray): Boolean {
        val start = motionPhoto.size - video.size
        if (start <= 0) return false
        val xmp = if (isJpeg(motionPhoto)) {
            Jpeg(motionPhoto).xmp()
        } else {
            if (boxes(motionPhoto).last().run { type != "mpvd" || body != start }) return false
            Heic(motionPhoto.copyOf(start - BOX_HEADER)).xmp()
        }
        return xmp != null && "Item:Length=\"${video.size}\"" in xmp &&
            video.indices.all { motionPhoto[start + it] == video[it] }
    }

    /** El formato pide que el nombre acabe en «MP»: `IMG_1234.HEIC` → `IMG_1234MP.HEIC`. */
    fun filename(photo: String): String {
        val dot = photo.lastIndexOf('.')
        return if (dot < 0) photo + "MP" else photo.substring(0, dot) + "MP" + photo.substring(dot)
    }

    private fun isJpeg(data: ByteArray) = data.size > 3 && data[0] == 0xff.toByte() && data[1] == 0xd8.toByte()
}

fun main(args: Array<String>) {
    val (photo, video, output) = args
    val videoBytes = File(video).readBytes()
    val result = MotionPhoto.create(File(photo).readBytes(), videoBytes)
    check(MotionPhoto.contains(result, videoBytes)) { "el resultado no se lee bien" }
    File(output).writeBytes(result)
}
