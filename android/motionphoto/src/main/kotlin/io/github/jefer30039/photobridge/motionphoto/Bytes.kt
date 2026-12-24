package io.github.jefer30039.photobridge.motionphoto

import java.io.ByteArrayOutputStream

/** El archivo no es como se espera. Quien llama deja los originales como están. */
class UnsupportedPhotoException(message: String) : Exception(message)

internal fun unsupported(message: String): Nothing = throw UnsupportedPhotoException(message)

/** Lector big-endian sobre un tramo de [data]. */
internal class Reader(private val data: ByteArray, var position: Int, private val end: Int) {
    val hasMore get() = position < end

    /** Un entero sin signo de [size] bytes (0 da 0, como en `iloc`). */
    fun uint(size: Int): Long {
        if (size > 8 || position + size > end) unsupported("datos cortados")
        var value = 0L
        repeat(size) { value = (value shl 8) or (data[position++].toLong() and 0xff) }
        return value
    }

    fun u8() = uint(1).toInt()
    fun u16() = uint(2).toInt()
    fun fourcc() = uint(4).let { v -> String(CharArray(4) { (v shr (24 - 8 * it) and 0xff).toInt().toChar() }) }

    fun cstring(): String {
        val start = position
        while (position < end && data[position] != 0.toByte()) position++
        return String(data, start, position - start, Charsets.UTF_8).also { if (position < end) position++ }
    }
}

internal class Writer {
    private val out = ByteArrayOutputStream()

    fun uint(value: Long, size: Int) = apply {
        if (size < 8 && value ushr (8 * size) != 0L) unsupported("un valor no cabe en su campo")
        for (i in size - 1 downTo 0) out.write((value ushr (8 * i)).toInt() and 0xff)
    }

    fun bytes(value: ByteArray, from: Int = 0, to: Int = value.size) = apply { out.write(value, from, to - from) }
    fun text(value: String) = bytes(value.toByteArray(Charsets.ISO_8859_1))
    fun toByteArray(): ByteArray = out.toByteArray()
}

/** Una caja ISO BMFF, la estructura común de HEIC, MOV y MP4. */
internal class Box(val type: String, val start: Int, val body: Int, val end: Int) {
    fun reader(data: ByteArray) = Reader(data, body, end)
}

internal fun boxes(data: ByteArray, from: Int = 0, to: Int = data.size): List<Box> {
    val found = mutableListOf<Box>()
    var position = from
    while (to - position >= 8) {
        val reader = Reader(data, position, to)
        var size = reader.uint(4)
        val type = reader.fourcc()
        if (size == 1L) size = reader.uint(8)
        if (size == 0L) size = (to - position).toLong()
        if (size < reader.position - position || size > to - position) unsupported("caja $type dañada")
        found += Box(type, position, reader.position, position + size.toInt())
        position += size.toInt()
    }
    return found
}

internal fun box(type: String, body: ByteArray): ByteArray =
    Writer().uint(body.size + 8L, 4).text(type).bytes(body).toByteArray()
