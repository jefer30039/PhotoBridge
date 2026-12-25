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
) {
    // Dos subidas de la misma clave a la vez dejarían el archivo duplicado en la galería.
    private val keyLocks = Array(16) { Mutex() }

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
                get("/status") {
                    if (!call.authorized()) return@get
                    call.respond(
                        StatusResponse(PROTOCOL_VERSION, serverId, name, store.freeBytes(), store.count()),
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
                put("/files/{key}") {
                    if (!call.authorized()) return@put
                    val file = call.incomingFile()
                        ?: return@put call.fail(HttpStatusCode.BadRequest, "faltan datos del archivo")
                    onUpload(true)
                    try {
                        keyLocks[Math.floorMod(file.key.hashCode(), keyLocks.size)].withLock {
                            call.receiveFile(file)
                        }
                    } finally {
                        onUpload(false)
                    }
                }
            }
        }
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
                pending.output.use { output ->
                    val buffer = ByteArray(128 * 1024)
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
        if (token != null && pairing.isValid(token)) return true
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
        return IncomingFile(key, filename, sha256, request.header("X-Created")?.toLongOrNull())
    }

    private suspend fun ApplicationCall.fail(status: HttpStatusCode, message: String) =
        respond(status, ErrorResponse(message))

    private companion object {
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
