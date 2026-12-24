package io.github.jefer30039.photobridge.motionphoto

private const val STILL_IMAGE_TIME = "com.apple.quicktime.still-image-time"

/** Lo que hace falta saber del video de una Live Photo. */
internal class LivePhotoVideo(private val data: ByteArray) {
    private val top = boxes(data)
    private val moov = top.firstOrNull { it.type == "moov" } ?: unsupported("el video no es MOV ni MP4")

    val mime: String = top.firstOrNull { it.type == "ftyp" }
        ?.let { if (it.reader(data).fourcc() == "qt  ") "video/quicktime" else "video/mp4" } ?: "video/quicktime"

    /**
     * En qué momento del video se tomó la foto. El iPhone lo marca con una pista de metadatos con
     * una sola muestra, precedida de un hueco que dura justo eso. -1 si no se sabe.
     */
    val stillTimeUs: Long = runCatching { findStillTime() }.getOrNull() ?: -1

    private fun findStillTime(): Long? {
        val movie = boxes(data, moov.body, moov.end)
        val movieScale = timescale(movie.first { it.type == "mvhd" })
        for (trak in movie.filter { it.type == "trak" }) {
            val track = boxes(data, trak.body, trak.end)
            val mdia = track.first { it.type == "mdia" }.let { boxes(data, it.body, it.end) }
            val minf = mdia.firstOrNull { it.type == "minf" }?.let { boxes(data, it.body, it.end) } ?: continue
            val stbl = minf.firstOrNull { it.type == "stbl" }?.let { boxes(data, it.body, it.end) } ?: continue
            val stsd = stbl.firstOrNull { it.type == "stsd" } ?: continue
            if (STILL_IMAGE_TIME !in String(data, stsd.body, stsd.end - stsd.body, Charsets.ISO_8859_1)) continue

            val elst = track.firstOrNull { it.type == "edts" }
                ?.let { boxes(data, it.body, it.end) }?.firstOrNull { it.type == "elst" } ?: return 0
            val reader = elst.reader(data)
            val wide = reader.uint(4) shr 24 == 1L
            var gap = 0L
            repeat(reader.uint(4).toInt()) {
                val duration = reader.uint(if (wide) 8 else 4)
                val mediaTime = reader.uint(if (wide) 8 else 4)
                reader.uint(4)
                val empty = mediaTime == if (wide) -1L else 0xffffffffL
                if (!empty) return gap * 1_000_000 / movieScale
                gap += duration
            }
            return null
        }
        return null
    }

    private fun timescale(header: Box): Long {
        val reader = header.reader(data)
        val wide = reader.uint(4) shr 24 == 1L
        repeat(2) { reader.uint(if (wide) 8 else 4) }
        return reader.uint(4)
    }
}
