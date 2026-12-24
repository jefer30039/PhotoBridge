package io.github.jefer30039.photobridge.motionphoto

private const val XMP_HEADER = "http://ns.adobe.com/xap/1.0/\u0000"

/** Añade metadatos XMP a un JPEG sin tocar la imagen. */
internal class Jpeg(private val data: ByteArray) {
    private class Segment(val marker: Int, val start: Int, val end: Int)

    private val segments = buildList {
        var position = 2
        while (position + 4 <= data.size && data[position] == 0xff.toByte()) {
            val marker = data[position + 1].toInt() and 0xff
            if (marker == 0xda) break // Empieza la imagen.
            val length = Reader(data, position + 2, data.size).u16()
            if (length < 2 || position + 2 + length > data.size) unsupported("JPEG dañado")
            add(Segment(marker, position, position + 2 + length))
            position += 2 + length
        }
    }

    private fun Segment.startsWith(header: String) =
        end - start >= 4 + header.length && String(data, start + 4, header.length, Charsets.ISO_8859_1) == header

    private val xmpSegment = segments.firstOrNull { it.marker == 0xe1 && it.startsWith(XMP_HEADER) }

    fun xmp(): String? = xmpSegment?.let {
        val from = it.start + 4 + XMP_HEADER.length
        String(data, from, it.end - from, Charsets.UTF_8)
    }

    fun withXmp(xmp: ByteArray): ByteArray {
        val length = 2 + XMP_HEADER.length + xmp.size
        if (length > 0xffff) unsupported("demasiados metadatos para un JPEG")
        val segment = Writer().uint(0xffe1, 2).uint(length.toLong(), 2).text(XMP_HEADER).bytes(xmp).toByteArray()
        // Tras JFIF y EXIF, que deben ir primero.
        val insertAt = xmpSegment?.start
            ?: segments.takeWhile { it.marker == 0xe0 || it.marker == 0xe1 }.lastOrNull()?.end ?: 2
        return Writer().bytes(data, 0, insertAt).bytes(segment).bytes(data, xmpSegment?.end ?: insertAt).toByteArray()
    }
}
