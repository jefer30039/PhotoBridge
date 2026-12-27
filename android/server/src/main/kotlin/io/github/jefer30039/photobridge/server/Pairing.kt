package io.github.jefer30039.photobridge.server

import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Guarda solo el hash de cada token, nunca el token. */
interface TokenStore {
    fun hashes(): Set<String>
    fun add(hash: String)
    fun clear()
}

class Pairing(
    private val tokens: TokenStore,
    private val newCode: () -> String = ::randomCode,
) {
    private val _code = MutableStateFlow(newCode())
    val code: StateFlow<String> = _code.asStateFlow()

    /** Si ya se conectó algún iPhone. Al conectarse uno cambia también [code]. */
    val isPaired: Boolean get() = tokens.hashes().isNotEmpty()

    private var failures = 0

    /**
     * El código sirve una sola vez y cambia tras [MAX_FAILURES] intentos fallidos, para que
     * nadie en la red pueda probar el millón de combinaciones contra el mismo código.
     */
    @Synchronized
    fun redeem(candidate: String): String? {
        if (!constantTimeEquals(candidate, _code.value)) {
            if (++failures >= MAX_FAILURES) rotate()
            return null
        }
        val token = ByteArray(32).also(random::nextBytes)
            .let { Base64.getUrlEncoder().withoutPadding().encodeToString(it) }
        tokens.add(sha256Hex(token.toByteArray()))
        rotate()
        return token
    }

    fun isValid(token: String): Boolean = sha256Hex(token.toByteArray()) in tokens.hashes()

    /**
     * Demuestra que esta es la tablet que conoce el token, sin decirlo. Así el iPhone no se lo
     * entrega a cualquiera que tenga la misma dirección en otra red.
     */
    fun proofs(nonce: String): List<String> = tokens.hashes().map { hash ->
        Mac.getInstance("HmacSHA256").apply { init(SecretKeySpec(hash.toByteArray(), "HmacSHA256")) }
            .doFinal(nonce.toByteArray()).toHex()
    }

    fun revokeAll() = tokens.clear()

    private fun rotate() {
        failures = 0
        _code.value = newCode()
    }

    companion object {
        const val MAX_FAILURES = 5
        private val random = SecureRandom()

        fun randomCode(): String = "%06d".format(random.nextInt(1_000_000))
    }
}

private fun constantTimeEquals(a: String, b: String) =
    MessageDigest.isEqual(a.toByteArray(), b.toByteArray())

internal fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it) }

internal fun sha256Hex(bytes: ByteArray): String =
    MessageDigest.getInstance("SHA-256").digest(bytes).toHex()
