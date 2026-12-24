package io.github.jefer30039.photobridge.motionphoto

private const val XMP_MIME = "application/rdf+xml"

/**
 * Añade metadatos XMP a un HEIC sin tocar la imagen. Los datos nuevos van al final; en el índice
 * (`meta`) se registra el elemento y se corrigen las posiciones, que se mueven porque el índice crece.
 */
internal class Heic(private val data: ByteArray) {
    private class Extent(val index: Long, val offset: Long, val length: Long)
    private class Location(val id: Long, val method: Int, val reference: Int, val base: Long, val extents: List<Extent>)

    private val top = boxes(data)
    private val meta = top.singleOrNull { it.type == "meta" } ?: unsupported("HEIC sin índice")
    private val children = boxes(data, meta.body + 4, meta.end)
    private val primary: Long
    private val xmpItem: Long?
    private val itemIds: List<Long>

    // Formato de iloc: se conserva el que trae el archivo.
    private val ilocVersion: Int
    private val offsetSize: Int
    private val lengthSize: Int
    private val baseSize: Int
    private val indexSize: Int
    private val locations: List<Location>

    init {
        if (top.any { it.type == "moov" }) unsupported("HEIC con secuencia de imágenes")
        if (top.any { it.type == "mpvd" }) unsupported("ya es una Motion Photo")

        primary = child("pitm").reader(data).run { val v = uint(4) shr 24; uint(if (v == 0L) 2 else 4) }

        val ids = mutableListOf<Long>()
        val xmpItems = mutableListOf<Long>()
        val iinf = child("iinf")
        val itemsStart = iinf.body + 4 + if (data[iinf.body].toInt() == 0) 2 else 4
        for (entry in boxes(data, itemsStart, iinf.end)) {
            val reader = entry.reader(data)
            val version = (reader.uint(4) shr 24).toInt()
            if (version < 2) unsupported("índice HEIC antiguo")
            val id = reader.uint(if (version == 2) 2 else 4)
            reader.u16()
            ids += id
            if (reader.fourcc() == "mime") {
                reader.cstring()
                if (reader.cstring() == XMP_MIME) xmpItems += id
            }
        }
        itemIds = ids
        xmpItem = xmpItems.firstOrNull { id -> references().any { (type, from, to) -> type == "cdsc" && from == id && primary in to } }

        val reader = child("iloc").reader(data)
        ilocVersion = (reader.uint(4) shr 24).toInt()
        if (ilocVersion > 2) unsupported("iloc versión $ilocVersion")
        val sizes = reader.u16()
        offsetSize = sizes shr 12
        lengthSize = sizes shr 8 and 0xf
        baseSize = sizes shr 4 and 0xf
        indexSize = if (ilocVersion > 0) sizes and 0xf else 0
        if (lengthSize < 4 || maxOf(offsetSize, baseSize) < 4) unsupported("iloc sin espacio para posiciones")
        locations = List(reader.uint(if (ilocVersion < 2) 2 else 4).toInt()) {
            Location(
                id = reader.uint(if (ilocVersion < 2) 2 else 4),
                method = if (ilocVersion > 0) reader.u16() else 0,
                reference = reader.u16(),
                base = reader.uint(baseSize),
                extents = List(reader.u16()) { Extent(reader.uint(indexSize), reader.uint(offsetSize), reader.uint(lengthSize)) },
            )
        }
    }

    private fun child(type: String) = children.firstOrNull { it.type == type } ?: unsupported("HEIC sin $type")

    private fun references(): List<Triple<String, Long, List<Long>>> {
        val iref = children.firstOrNull { it.type == "iref" } ?: return emptyList()
        val idSize = if (data[iref.body].toInt() == 0) 2 else 4
        return boxes(data, iref.body + 4, iref.end).map { box ->
            val reader = box.reader(data)
            val from = reader.uint(idSize)
            Triple(box.type, from, List(reader.u16()) { reader.uint(idSize) })
        }
    }

    /** El XMP que ya traía, si trae. */
    fun xmp(): String? {
        val location = locations.firstOrNull { it.id == xmpItem } ?: return null
        val origin = when (location.method and 0xf) {
            0 -> 0L
            1 -> child("idat").body.toLong()
            else -> unsupported("XMP en una posición desconocida")
        }
        val writer = Writer()
        for (extent in location.extents) {
            val start = origin + location.base + extent.offset
            if (start < 0 || start + extent.length > data.size) unsupported("XMP fuera del archivo")
            writer.bytes(data, start.toInt(), (start + extent.length).toInt())
        }
        return String(writer.toByteArray(), Charsets.UTF_8)
    }

    fun withXmp(xmp: ByteArray): ByteArray {
        // El tamaño del índice no depende de las posiciones: se arma una vez para medirlo.
        val growth = buildMeta(0, 0, xmp.size).size - (meta.end - meta.start)
        val xmpPosition = data.size + growth + 8L
        val last = top.last()
        val output = Writer().bytes(data, 0, meta.start).bytes(buildMeta(growth, xmpPosition, xmp.size))
        if (last !== meta && Reader(data, last.start, last.end).uint(4) == 0L) {
            // «Hasta el final del archivo» dejaría de ser cierto al añadir más cajas.
            output.bytes(data, meta.end, last.start).uint((last.end - last.start).toLong(), 4).bytes(data, last.start + 4)
        } else {
            output.bytes(data, meta.end)
        }
        return output.bytes(box("mdat", xmp)).toByteArray()
    }

    private fun buildMeta(growth: Int, xmpPosition: Long, xmpSize: Int): ByteArray {
        val id = xmpItem ?: (maxOf(itemIds.max(), locations.maxOf { it.id }) + 1)
        val body = Writer().bytes(data, meta.body, meta.body + 4)
        for (child in children) when (child.type) {
            "iloc" -> body.bytes(buildIloc(id, growth, xmpPosition, xmpSize))
            "iinf" -> body.bytes(if (xmpItem == null) buildIinf(child, id) else copy(child))
            "iref" -> body.bytes(if (xmpItem == null) buildIref(child, id) else copy(child))
            else -> body.bytes(copy(child))
        }
        if (xmpItem == null && children.none { it.type == "iref" }) body.bytes(buildIref(null, id))
        return box("meta", body.toByteArray())
    }

    private fun copy(box: Box) = data.copyOfRange(box.start, box.end)

    private fun buildIloc(xmpId: Long, growth: Int, xmpPosition: Long, xmpSize: Int): ByteArray {
        val xmp = Location(
            id = xmpId, method = 0, reference = 0,
            base = if (offsetSize >= 4) 0 else xmpPosition,
            extents = listOf(Extent(0, if (offsetSize >= 4) xmpPosition else 0, xmpSize.toLong())),
        )
        val all = locations.filter { it.id != xmpId }.map { shifted(it, growth) } + xmp
        val writer = Writer().bytes(data, child("iloc").body, child("iloc").body + 6)
            .uint(all.size.toLong(), if (ilocVersion < 2) 2 else 4)
        for (item in all) {
            writer.uint(item.id, if (ilocVersion < 2) 2 else 4)
            if (ilocVersion > 0) writer.uint(item.method.toLong(), 2)
            writer.uint(item.reference.toLong(), 2).uint(item.base, baseSize).uint(item.extents.size.toLong(), 2)
            for (extent in item.extents) {
                writer.uint(extent.index, indexSize).uint(extent.offset, offsetSize).uint(extent.length, lengthSize)
            }
        }
        return box("iloc", writer.toByteArray())
    }

    /** Solo se mueve lo que está en el archivo después del índice. */
    private fun shifted(item: Location, growth: Int): Location {
        if (item.method and 0xf != 0 || item.reference != 0) return item
        val after = item.extents.map { item.base + it.offset >= meta.end }
        if (after.none { it }) return item
        if (after.all { it } && item.base > 0) {
            return Location(item.id, item.method, 0, item.base + growth, item.extents)
        }
        return Location(
            item.id, item.method, 0, item.base,
            item.extents.mapIndexed { i, e -> if (after[i]) Extent(e.index, e.offset + growth, e.length) else e },
        )
    }

    private fun buildIinf(box: Box, id: Long): ByteArray {
        val countSize = if (data[box.body].toInt() == 0) 2 else 4
        val count = Reader(data, box.body + 4, box.end).uint(countSize)
        val wide = id > 0xffff
        val entry = Writer().uint(if (wide) 0x03000001 else 0x02000001, 4) // Oculto: no es una imagen.
            .uint(id, if (wide) 4 else 2).uint(0, 2).text("mime\u0000$XMP_MIME\u0000")
        return box(
            "iinf",
            Writer().bytes(data, box.body, box.body + 4).uint(count + 1, countSize)
                .bytes(data, box.body + 4 + countSize, box.end).bytes(box("infe", entry.toByteArray())).toByteArray(),
        )
    }

    private fun buildIref(box: Box?, id: Long): ByteArray {
        val writer = if (box == null) Writer().uint(0, 4) else Writer().bytes(data, box.body, box.end)
        val idSize = if (box == null || data[box.body].toInt() == 0) 2 else 4
        val reference = Writer().uint(id, idSize).uint(1, 2).uint(primary, idSize)
        return box("iref", writer.bytes(box("cdsc", reference.toByteArray())).toByteArray())
    }
}
