package io.github.jefer30039.photobridge.server

import kotlinx.serialization.Serializable

/**
 * 2: el iPhone puede enviar versiones editadas y decir cuál es la vigente (`/v1/current`).
 * 3: puede preguntar qué archivos siguen aquí antes de borrarlos del iPhone (`/v1/check`).
 * 4: la tablet demuestra quién es antes de recibir el token (`/v1/hello`), reconoce lo que ya tiene y
 *    sigue los envíos cortados (`/v1/begin`).
 */
const val PROTOCOL_VERSION = 4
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
    /** Dónde encontrarla fuera de casa: su dirección de Tailscale, si está conectado. */
    val remote: String? = null,
)

/** [nonce] es distinto cada vez, para que una respuesta vieja no sirva. */
@Serializable
data class HelloRequest(val nonce: String)

/** Una prueba por cada iPhone conectado: el suyo solo puede calcularla quien conoce su token. */
@Serializable
data class HelloResponse(val serverId: String, val proofs: List<String>)

@Serializable
data class BeginRequest(val key: String, val sha256: String)

/** Si [stored], no hace falta enviarlo. Si no, [offset] es cuánto llegó ya. */
@Serializable
data class BeginResponse(val stored: Boolean, val offset: Long = 0)

@Serializable
data class PartResponse(val offset: Long)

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
