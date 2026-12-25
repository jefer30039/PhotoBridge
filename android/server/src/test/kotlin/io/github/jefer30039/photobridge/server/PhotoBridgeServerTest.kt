package io.github.jefer30039.photobridge.server

import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.http.encodeURLPathPart
import io.ktor.server.testing.testApplication
import java.io.ByteArrayOutputStream
import java.util.Base64
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.serialization.json.Json

class PhotoBridgeServerTest {
    private val store = MemoryStore()
    private val pairing = Pairing(MemoryTokens())
    private val server = PhotoBridgeServer(store, pairing, "id-1", "Tablet")

    private fun run(block: suspend (HttpClient) -> Unit) = testApplication {
        application { with(server) { module() } }
        block(client)
    }

    private suspend fun HttpClient.pair(code: String) = post("/v1/pair") {
        contentType(ContentType.Application.Json)
        setBody("""{"code":"$code"}""")
    }

    private suspend fun HttpClient.token() =
        Json.decodeFromString<PairResponse>(pair(pairing.code.value).bodyAsText()).token

    private suspend fun HttpClient.upload(
        token: String,
        key: String,
        body: ByteArray,
        sha: String = sha256Hex(body),
        name: String = "IMG_1.HEIC",
    ): HttpResponse = put("/v1/files/" + Base64.getUrlEncoder().withoutPadding().encodeToString(key.toByteArray())) {
        header("Authorization", "Bearer $token")
        header("X-Sha256", sha)
        header("X-Filename", name.encodeURLPathPart())
        header("X-Created", "1700000000000")
        setBody(body)
    }

    @Test
    fun `sin token no se entra`() = run { client ->
        assertEquals(HttpStatusCode.Unauthorized, client.get("/v1/status").status)
        assertEquals(HttpStatusCode.Unauthorized, client.upload("falso", "a/L0/001/x", byteArrayOf(1)).status)
        assertTrue(store.files.isEmpty())
    }

    @Test
    fun `el codigo sirve una sola vez`() = run { client ->
        val code = pairing.code.value
        assertEquals(HttpStatusCode.OK, client.pair(code).status)
        if (pairing.code.value != code) assertEquals(HttpStatusCode.Forbidden, client.pair(code).status)
    }

    @Test
    fun `el codigo cambia tras cinco intentos fallidos`() = run { client ->
        val codes = ArrayDeque(listOf("111111", "222222"))
        val rotating = Pairing(MemoryTokens(), newCode = { codes.removeFirst() })
        repeat(Pairing.MAX_FAILURES) { assertNull(rotating.redeem("000000")) }
        assertEquals("222222", rotating.code.value)
        assertNull(rotating.redeem("111111"))
    }

    @Test
    fun `subir y dejar de faltar`() = run { client ->
        val token = client.token()
        val key = "ABC-123/L0/001/IMG_ñ 1.HEIC"
        val body = ByteArray(700_000) { it.toByte() }
        assertEquals(HttpStatusCode.Created, client.upload(token, key, body, name = "IMG_ñ 1.HEIC").status)
        assertContentEquals(body, store.files.getValue(key))
        assertEquals("IMG_ñ 1.HEIC", store.names.getValue(key))
        assertEquals(HttpStatusCode.OK, client.upload(token, key, body).status)

        val response = client.post("/v1/missing") {
            header("Authorization", "Bearer $token")
            contentType(ContentType.Application.Json)
            setBody("""{"keys":["$key","otra"]}""")
        }
        assertEquals(listOf("otra"), Json.decodeFromString<MissingResponse>(response.bodyAsText()).missing)
    }

    @Test
    fun `un hash distinto se descarta`() = run { client ->
        val token = client.token()
        val response = client.upload(token, "k", byteArrayOf(1, 2, 3), sha = "0".repeat(64))
        assertEquals(HttpStatusCode.Conflict, response.status)
        assertFalse("k" in store.files)
        assertEquals(1, store.discarded)
    }

    @Test
    fun `sin espacio responde 507`() = run { client ->
        val token = client.token()
        store.free = 10
        assertEquals(HttpStatusCode.InsufficientStorage, client.upload(token, "k", byteArrayOf(1)).status)
    }

    @Test
    fun `avisa cual es la version vigente`() = run { client ->
        val body = """{"keys":["a/L0/001/IMG_1~pb5.HEIC"]}"""
        suspend fun current(token: String) = client.post("/v1/current") {
            header("Authorization", "Bearer $token")
            contentType(ContentType.Application.Json)
            setBody(body)
        }
        assertEquals(HttpStatusCode.Unauthorized, current("falso").status)
        assertTrue(store.current.isEmpty())
        val response = current(client.token())
        assertEquals(1, Json.decodeFromString<CurrentResponse>(response.bodyAsText()).retired)
        assertEquals(listOf("a/L0/001/IMG_1~pb5.HEIC"), store.current)
    }

    @Test
    fun `dice que archivos siguen guardados`() = run { client ->
        suspend fun check(token: String) = client.post("/v1/check") {
            header("Authorization", "Bearer $token")
            contentType(ContentType.Application.Json)
            setBody("""{"keys":["k","otra"]}""")
        }
        assertEquals(HttpStatusCode.Unauthorized, check("falso").status)
        val token = client.token()
        client.upload(token, "k", byteArrayOf(1, 2, 3))
        assertEquals(
            listOf(CheckedFile("k", 3, receivedAt = 7, present = true)),
            Json.decodeFromString<CheckResponse>(check(token).bodyAsText()).files,
        )
    }

    @Test
    fun `la clave dice el asset y la edicion`() {
        assertEquals("A/L0/001", assetOf("A/L0/001/IMG_1~pb5.HEIC"))
        assertEquals("~pb1735001234567", editionOf("A/L0/001/IMG_1~pb1735001234567.HEIC"))
        assertEquals("", editionOf("A/L0/001/IMG_1.HEIC"))
        assertEquals("", editionOf("A/L0/001/20200101~2.jpg")) // Nombres reales de otras cámaras.
        assertEquals("", editionOf("A/L0/001/x~pb5.copia.jpg"))
        assertEquals("", editionOf("A~pb5/L0/001/x.jpg"))
    }

    @Test
    fun `el nombre no puede salir de la carpeta`() {
        assertEquals("passwd", safeFilename("../../etc/passwd"))
        assertEquals("x.jpg", safeFilename("..\\x.jpg"))
        assertNull(safeFilename("../.."))
        assertNotEquals("", safeFilename("IMG.HEIC"))
    }
}

private class MemoryTokens : TokenStore {
    private val all = mutableSetOf<String>()
    override fun hashes(): Set<String> = all
    override fun add(hash: String) { all += hash }
    override fun clear() = all.clear()
}

private class MemoryStore : FileStore {
    val files = mutableMapOf<String, ByteArray>()
    val names = mutableMapOf<String, String>()
    var discarded = 0
    var current = emptyList<String>()
    var free = Long.MAX_VALUE / 2

    override suspend fun sha256Of(key: String) = files[key]?.let(::sha256Hex)
    override suspend fun missing(keys: List<String>) = keys.filterNot(files::containsKey)
    override suspend fun count() = files.size
    override fun freeBytes() = free
    override suspend fun retireOthers(current: List<String>) = 1.also { this.current = current }
    override suspend fun check(keys: List<String>) = keys.mapNotNull { key -> files[key]?.let { CheckedFile(key, it.size.toLong(), receivedAt = 7, present = true) } }
    override suspend fun create(file: IncomingFile) = object : PendingFile {
        override val output = ByteArrayOutputStream()
        override suspend fun commit(size: Long) {
            files[file.key] = output.toByteArray()
            names[file.key] = file.filename
        }
        override suspend fun discard() { discarded++ }
    }
}
