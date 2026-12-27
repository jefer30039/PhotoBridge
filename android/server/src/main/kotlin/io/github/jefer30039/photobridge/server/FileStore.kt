package io.github.jefer30039.photobridge.server

import java.io.InputStream
import java.io.OutputStream

data class IncomingFile(
    val key: String,
    val filename: String,
    val sha256: String,
    val createdAtMillis: Long?,
    /** Capturas y grabaciones de pantalla: van en su propia carpeta. */
    val isScreenshot: Boolean = false,
)

/** Dónde terminan los archivos. En la tablet es MediaStore + Room; en las pruebas, una carpeta. */
interface FileStore {
    suspend fun sha256Of(key: String): String?
    suspend fun missing(keys: List<String>): List<String>
    suspend fun count(): Int
    fun freeBytes(): Long

    /** @param resumable si se corta, se puede seguir con [resume], incluso después de cerrar la app. */
    suspend fun create(file: IncomingFile, resumable: Boolean = false): PendingFile

    /** Lo que quedó a medias de este archivo. Si era de otro contenido ya no sirve: se quita y devuelve `null`. */
    suspend fun resume(key: String, sha256: String): PendingFile?

    /**
     * Si el mismo contenido ya llegó con otra clave, lo da por recibido con esta también. Pasa al
     * cambiar de iPhone, que da identificadores nuevos a las mismas fotos.
     */
    suspend fun adopt(key: String, sha256: String): Boolean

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
    /** Escribe a continuación de lo que haya. */
    fun append(): OutputStream
    fun read(): InputStream
    fun size(): Long
    suspend fun commit(size: Long)
    suspend fun discard()
}
