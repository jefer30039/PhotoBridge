package io.github.jefer30039.photobridge.server

import kotlinx.serialization.Serializable

const val PROTOCOL_VERSION = 1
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

@Serializable
data class StoredResponse(val stored: Boolean)

@Serializable
data class ErrorResponse(val error: String)
