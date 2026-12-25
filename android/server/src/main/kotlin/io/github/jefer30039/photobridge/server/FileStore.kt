package io.github.jefer30039.photobridge.server

import java.io.OutputStream

data class IncomingFile(
    val key: String,
    val filename: String,
    val sha256: String,
    val createdAtMillis: Long?,
)

/** Dónde terminan los archivos. En la tablet es MediaStore + Room; en las pruebas, una carpeta. */
interface FileStore {
    suspend fun sha256Of(key: String): String?
    suspend fun missing(keys: List<String>): List<String>
    suspend fun count(): Int
    fun freeBytes(): Long
    suspend fun create(file: IncomingFile): PendingFile

    /**
     * Quita las otras versiones de estos assets, solo si las de [current] ya están completas.
     * Devuelve cuántas versiones quitó.
     */
    suspend fun retireOthers(current: List<String>): Int

    /**
     * Los que se recibieron, y si siguen completos ahora mismo: el iPhone borra los suyos fiándose
     * de esta respuesta. Los que nunca llegaron no aparecen.
     */
    suspend fun check(keys: List<String>): List<CheckedFile>
}

/** Un archivo a medio recibir. No es visible para nadie hasta [commit]. */
interface PendingFile {
    val output: OutputStream
    suspend fun commit(size: Long)
    suspend fun discard()
}
