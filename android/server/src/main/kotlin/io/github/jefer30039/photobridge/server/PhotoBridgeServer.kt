package io.github.jefer30039.photobridge.server

import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.decodeURLPart
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.install
import io.ktor.server.cio.CIO
import io.ktor.server.engine.EmbeddedServer
import io.ktor.server.engine.embeddedServer
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.request.contentLength
import io.ktor.server.request.header
import io.ktor.server.request.receive
import io.ktor.server.request.receiveChannel
import io.ktor.server.response.respond
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.put
import io.ktor.server.routing.route
import io.ktor.server.routing.routing
import io.ktor.utils.io.discard
import io.ktor.utils.io.readAvailable
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json

class PhotoBridgeServer(
    private val store: FileStore,
    private val pairing: Pairing,
    private val serverId: String,
    private val name: String,
    /** Avisa cuándo empieza y termina cada subida (la tablet lo usa para no dormirse a mitad). */
    private val onUpload: (active: Boolean) -> Unit = {},
    /** Un iPhone conectado acaba de preguntar algo. */
    private val onContact: () -> Unit = {},
    private val remoteAddress: () -> String? = { null },
) {
    // Dos subidas de la misma clave a la vez dejarían el archivo duplicado en la galería.
    private val keyLocks = Array(16) { Mutex() }

    /** Los archivos grandes llegan por partes. El hash se va calculando para no releerlos al final. */
    private class Partial(val sha256: String, val file: PendingFile, val digest: MessageDigest, var size: Long)
    private val partials = ConcurrentHashMap<String, Partial>()

    fun engine(port: Int = DEFAULT_PORT): EmbeddedServer<*, *> =
        embeddedServer(CIO, port = port, host = "0.0.0.0") { module() }

    fun Application.module() {
        install(ContentNegotiation) { json(Json { ignoreUnknownKeys = true }) }
        routing {
            route("/v1") {
                post("/pair") {
                    val request = call.receive<PairRequest>()
                    val token = pairing.redeem(request.code)
                        ?: return@post call.fail(HttpStatusCode.Forbidden, "código incorrecto")
                    call.respond(PairResponse(token, serverId, name))
                }
                post("/hello") {
                    val nonce = call.receive<HelloRequest>().nonce
                    if (nonce.length !in 16..128) return@post call.fail(HttpStatusCode.BadRequest, "nonce no válido")
                    call.respond(HelloResponse(serverId, pairing.proofs(nonce)))
                }
                get("/status") {
                    if (!call.authorized()) return@get
                    call.respond(
                        StatusResponse(
                            PROTOCOL_VERSION, serverId, name, store.freeBytes(), store.count(), remoteAddress(),
                        ),
                    )
                }
                post("/missing") {
                    if (!call.authorized()) return@post
                    call.respond(MissingResponse(store.missing(call.receive<MissingRequest>().keys)))
                }
                post("/current") {
                    if (!call.authorized()) return@post
                    val current = call.receive<CurrentRequest>().keys
                    // Que el iPhone corte la conexión no debe dejarlo a medias.
                    val retired = withContext(NonCancellable) { store.retireOthers(current) }
                    call.respond(CurrentResponse(retired))
                }
                post("/check") {
                    if (!call.authorized()) return@post
                    call.respond(CheckResponse(store.check(call.receive<CheckRequest>().keys)))
                }
                post("/begin") {
                    if (!call.authorized()) return@post
                    val request = call.receive<BeginRequest>()
                    if (request.key.isEmpty() || !SHA256.matches(request.sha256)) {
                        return@post call.fail(HttpStatusCode.BadRequest, "faltan datos del archivo")
                    }
                    call.respond(lockOf(request.key).withLock { begin(request.key, request.sha256) })
                }
                put("/files/{key}") {
                    if (!call.authorized()) return@put
                    val file = call.incomingFile()
                        ?: return@put call.fail(HttpStatusCode.BadRequest, "faltan datos del archivo")
                    val offset = call.request.header("X-Offset")?.toLongOrNull()
                    val total = call.request.header("X-Size")?.toLongOrNull()
                    onUpload(true)
                    try {
                        lockOf(file.key).withLock {
                            if (offset != null && total != null) call.receivePart(file, offset, total)
                            else call.receiveFile(file)
                        }
                    } finally {
                        onUpload(false)
                    }
                }
            }
        }
    }

    private fun lockOf(key: String) = keyLocks[Math.floorMod(key.hashCode(), keyLocks.size)]

    private suspend fun begin(key: String, sha256: String): BeginResponse {
        if (store.sha256Of(key) == sha256 || store.adopt(key, sha256)) return BeginResponse(stored = true)
        return BeginResponse(stored = false, offset = partial(key, sha256)?.size ?: 0)
    }

    private suspend fun partial(key: String, sha256: String): Partial? {
        partials[key]?.let { if (it.sha256 == sha256 && it.file.size() == it.size) return it }
        partials.remove(key)
        // Se cerró la app a mitad: se vuelve a calcular el hash de lo que hay en el disco.
        val file = store.resume(key, sha256) ?: return null
        val digest = MessageDigest.getInstance("SHA-256")
        var size = 0L
        withContext(Dispatchers.IO) {
            file.read().use { input ->
                val buffer = ByteArray(BUFFER)
                while (true) {
                    val read = input.read(buffer)
                    if (read < 0) break
                    digest.update(buffer, 0, read)
                    size += read
                }
            }
        }
        return Partial(sha256, file, digest, size).also { partials[key] = it }
    }

    private suspend fun ApplicationCall.receivePart(file: IncomingFile, offset: Long, total: Long) {
        val body = receiveChannel()
        if (store.sha256Of(file.key) == file.sha256) {
            body.discard()
            return respond(StoredResponse(stored = false))
        }
        var partial = partial(file.key, file.sha256)
        if (offset != (partial?.size ?: 0L)) {
            body.discard()
            return fail(HttpStatusCode.RequestedRangeNotSatisfiable, "esa parte no es la que sigue")
        }
        if (total - offset + SPACE_MARGIN > store.freeBytes()) {
            return fail(HttpStatusCode.InsufficientStorage, "la tablet no tiene espacio")
        }
        if (partial == null) {
            partial = Partial(file.sha256, store.create(file, resumable = true), MessageDigest.getInstance("SHA-256"), 0)
            partials[file.key] = partial
        }
        // Si se corta aquí, lo que llegó se queda para la próxima vez.
        withContext(Dispatchers.IO) {
            partial.file.append().use { output ->
                val buffer = ByteArray(BUFFER)
                while (true) {
                    val read = body.readAvailable(buffer)
                    if (read < 0) break
                    output.write(buffer, 0, read)
                    partial.digest.update(buffer, 0, read)
                    partial.size += read
                }
            }
        }
        if (partial.size < total) return respond(HttpStatusCode.Accepted, PartResponse(partial.size))

        partials.remove(file.key)
        val matches = partial.size == total && partial.digest.digest().toHex() == file.sha256
        withContext(NonCancellable) { if (matches) partial.file.commit(total) else partial.file.discard() }
        if (matches) respond(HttpStatusCode.Created, StoredResponse(stored = true))
        else fail(HttpStatusCode.Conflict, "el hash no coincide")
    }

    private suspend fun ApplicationCall.receiveFile(file: IncomingFile) {
        val body = receiveChannel()
        if (store.sha256Of(file.key) == file.sha256) {
            body.discard()
            return respond(StoredResponse(stored = false))
        }
        val expected = request.contentLength()
        if (expected != null && expected + SPACE_MARGIN > store.freeBytes()) {
            return fail(HttpStatusCode.InsufficientStorage, "la tablet no tiene espacio")
        }

        val pending = store.create(file)
        var finished = false
        try {
            val digest = MessageDigest.getInstance("SHA-256")
            var size = 0L
            withContext(Dispatchers.IO) {
                pending.append().use { output ->
                    val buffer = ByteArray(BUFFER)
                    while (true) {
                        val read = body.readAvailable(buffer)
                        if (read < 0) break
                        digest.update(buffer, 0, read)
                        output.write(buffer, 0, read)
                        size += read
                    }
                }
            }
            if (digest.digest().toHex() != file.sha256) {
                return fail(HttpStatusCode.Conflict, "el hash no coincide")
            }
            // Una vez verificado, que el iPhone corte la conexión no debe dejarlo a medio publicar.
            withContext(NonCancellable) { pending.commit(size) }
            finished = true
            respond(HttpStatusCode.Created, StoredResponse(stored = true))
        } finally {
            if (!finished) withContext(NonCancellable) { pending.discard() }
        }
    }

    private suspend fun ApplicationCall.authorized(): Boolean {
        val token = request.header(HttpHeaders.Authorization)
            ?.takeIf { it.startsWith("Bearer ") }
            ?.removePrefix("Bearer ")
        if (token != null && pairing.isValid(token)) {
            onContact()
            return true
        }
        fail(HttpStatusCode.Unauthorized, "token no válido")
        return false
    }

    private fun ApplicationCall.incomingFile(): IncomingFile? {
        val key = parameters["key"]?.let(::decodeKey) ?: return null
        val sha256 = request.header("X-Sha256")?.lowercase()?.takeIf(SHA256::matches) ?: return null
        // Llega con percent-encoding porque una cabecera HTTP no admite UTF-8.
        val filename = request.header("X-Filename")
            ?.let { runCatching { it.decodeURLPart() }.getOrNull() }
            ?.let(::safeFilename) ?: return null
        return IncomingFile(
            key, filename, sha256, request.header("X-Created")?.toLongOrNull(),
            isScreenshot = request.header("X-Kind") == "screenshot",
        )
    }

    private suspend fun ApplicationCall.fail(status: HttpStatusCode, message: String) =
        respond(status, ErrorResponse(message))

    private companion object {
        const val BUFFER = 128 * 1024
        const val SPACE_MARGIN = 200L * 1024 * 1024
        val SHA256 = Regex("[0-9a-f]{64}")
    }
}

internal fun decodeKey(encoded: String): String? =
    runCatching { Base64.getUrlDecoder().decode(encoded).decodeToString(throwOnInvalidSequence = true) }
        .getOrNull()?.takeIf(String::isNotEmpty)

/** El nombre viene de fuera: nunca debe poder salir de la carpeta de destino. */
internal fun safeFilename(raw: String): String? =
    raw.substringAfterLast('/').substringAfterLast('\\')
        .filterNot { it.isISOControl() || it in ":*?\"<>|" }
        .trim().trimStart('.')
        .takeLast(200)
        .takeIf(String::isNotEmpty)
