package io.github.jefer30039.photobridge.devserver

import io.github.jefer30039.photobridge.server.DEFAULT_PORT
import io.github.jefer30039.photobridge.server.FileStore
import io.github.jefer30039.photobridge.server.IncomingFile
import io.github.jefer30039.photobridge.server.CheckedFile
import io.github.jefer30039.photobridge.server.Pairing
import io.github.jefer30039.photobridge.server.PendingFile
import io.github.jefer30039.photobridge.server.PhotoBridgeServer
import io.github.jefer30039.photobridge.server.TokenStore
import io.github.jefer30039.photobridge.server.assetOf
import io.github.jefer30039.photobridge.server.editionOf
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.ConcurrentHashMap

/**
 * La misma API que la tablet, pero guardando en una carpeta: sirve para probar el iPhone sin tablet.
 *
 *     ./gradlew :devserver:run --args="/tmp/recibidas 8765 123456"
 */
fun main(args: Array<String>) {
    val directory = File(args.getOrElse(0) { "received" }).apply { mkdirs() }
    val port = args.getOrNull(1)?.toInt() ?: DEFAULT_PORT
    val fixedCode = args.getOrNull(2)

    val pairing = Pairing(MemoryTokens(), newCode = { fixedCode ?: Pairing.randomCode() })
    println("Guardando en ${directory.absolutePath}, puerto $port, código ${pairing.code.value}")
    PhotoBridgeServer(DirectoryStore(directory), pairing, serverId = "devserver", name = "Servidor de pruebas")
        .engine(port)
        .start(wait = true)
}

private class MemoryTokens : TokenStore {
    private val all = ConcurrentHashMap.newKeySet<String>()
    override fun hashes(): Set<String> = all
    override fun add(hash: String) { all += hash }
    override fun clear() = all.clear()
}

private class DirectoryStore(private val directory: File) : FileStore {
    private class Stored(val sha256: String, val file: File) {
        val receivedAt = System.currentTimeMillis()
    }

    private val known = ConcurrentHashMap<String, Stored>()

    override suspend fun sha256Of(key: String) = known[key]?.sha256
    override suspend fun missing(keys: List<String>) = keys.filterNot(known::containsKey)
    override suspend fun count() = known.size
    override fun freeBytes() = directory.usableSpace

    // Los cortados se siguen mientras no se cierre: el servidor los recuerda.
    override suspend fun resume(key: String, sha256: String): PendingFile? = null

    override suspend fun adopt(key: String, sha256: String): Boolean {
        known[key] = known.values.firstOrNull { it.sha256 == sha256 } ?: return false
        println("RECONOCIDO $sha256 $key")
        return true
    }

    override suspend fun create(file: IncomingFile, resumable: Boolean): PendingFile {
        val temporary = File.createTempFile("incoming", ".part", directory)
        return object : PendingFile {
            override fun append() = FileOutputStream(temporary, true)
            override fun read() = temporary.inputStream()
            override fun size() = temporary.length()

            override suspend fun commit(size: Long) {
                val target = freeName(file.filename)
                check(temporary.renameTo(target)) { "no se pudo mover a $target" }
                file.createdAtMillis?.let(target::setLastModified)
                known[file.key] = Stored(file.sha256, target)
                println("RECIBIDO ${target.name} $size ${file.sha256} ${file.key}${if (file.isScreenshot) " captura" else ""}${if (resumable) " por partes" else ""}")
            }

            override suspend fun discard() {
                temporary.delete()
            }
        }
    }

    override suspend fun retireOthers(current: List<String>): Int {
        val retired = current.groupBy(::assetOf).flatMap { (asset, keys) ->
            val edition = editionOf(keys.first())
            if (!known.keys.containsAll(keys)) emptyList()
            else known.keys.filter { assetOf(it) == asset && editionOf(it) != edition }
        }
        for (key in retired) {
            known.remove(key)?.file?.delete()
            println("RETIRADO $key")
        }
        return retired.distinctBy { assetOf(it) + editionOf(it) }.size
    }

    override suspend fun check(keys: List<String>) = keys.mapNotNull { key ->
        known[key]?.let { CheckedFile(key, it.file.length(), it.receivedAt, present = it.file.exists()) }
    }

    private fun freeName(name: String): File {
        val base = name.substringBeforeLast('.')
        val extension = name.substringAfterLast('.', "").let { if (it.isEmpty()) "" else ".$it" }
        return generateSequence(0) { it + 1 }
            .map { File(directory, if (it == 0) name else "$base ($it)$extension") }
            .first { !it.exists() }
    }
}
