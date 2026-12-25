package io.github.jefer30039.photobridge.server

import kotlinx.serialization.Serializable

/**
 * 2: el iPhone puede enviar versiones editadas y decir cuál es la vigente (`/v1/current`).
 * 3: puede preguntar qué archivos siguen aquí antes de borrarlos del iPhone (`/v1/check`).
 */
const val PROTOCOL_VERSION = 3
const val DEFAULT_PORT = 8765
const val SERVICE_TYPE = "_photobridge._tcp"

@Serializable
data class StatusResponse(
    val version: Int,
    /** Cambia si se reinstala la app de la tablet: le dice al iPhone que su registro ya no vale. */
    val serverId: String,
    val name: String,
    val freeBytes: Long,
    val received: Int,
)

@Serializable
data class PairRequest(val code: String, val device: String = "iPhone")

@Serializable
data class PairResponse(val token: String, val serverId: String, val name: String)

@Serializable
data class MissingRequest(val keys: List<String>)

@Serializable
data class MissingResponse(val missing: List<String>)

/** Todos los archivos de cada asset, tal como se ven ahora en el iPhone. */
@Serializable
data class CurrentRequest(val keys: List<String>)

@Serializable
data class CurrentResponse(val retired: Int)

@Serializable
data class CheckRequest(val keys: List<String>)

@Serializable
data class CheckedFile(
    val key: String,
    val size: Long,
    val receivedAt: Long,
    /** Sigue completo en la galería. Si no, se recibió pero ya no se puede comprobar. */
    val present: Boolean,
)

@Serializable
data class CheckResponse(val files: List<CheckedFile>)

@Serializable
data class StoredResponse(val stored: Boolean)

@Serializable
data class ErrorResponse(val error: String)
