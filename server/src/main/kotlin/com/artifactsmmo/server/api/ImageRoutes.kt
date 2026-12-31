package com.artifactsmmo.server.api

import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.response.respondBytes
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.time.Duration
import java.util.concurrent.ConcurrentHashMap

/**
 * Game images (items, monsters, ...) fetched once from the game's static site and kept on disk,
 * so the browser never talks to the game servers and repeat views cost nothing.
 * Missing images are remembered for [missTtlMillis] so they aren't re-requested on every view.
 */
class ImageCache(
    private val dir: Path,
    private val fetch: suspend (kind: String, code: String) -> ByteArray?,
    private val clock: () -> Long = System::currentTimeMillis,
    private val missTtlMillis: Long = 6 * 60 * 60_000L,
) {
    private val inFlight = ConcurrentHashMap<String, CompletableDeferred<ByteArray?>>()
    private val misses = ConcurrentHashMap<String, Long>()

    suspend fun get(kind: String, code: String): ByteArray? {
        require(kind in KINDS && CODE.matches(code)) { "bad image $kind/$code" }
        val key = "$kind/$code"
        val file = dir.resolve(kind).resolve("$code.png")
        if (Files.exists(file)) return withContext(Dispatchers.IO) { Files.readAllBytes(file) }
        misses[key]?.let { if (clock() < it) return null else misses.remove(key) }

        val mine = CompletableDeferred<ByteArray?>()
        val existing = inFlight.putIfAbsent(key, mine)
        if (existing != null) return existing.await()
        try {
            val bytes = runCatching { fetch(kind, code) }.getOrNull()
            if (bytes == null) misses[key] = clock() + missTtlMillis
            else withContext(Dispatchers.IO) {
                Files.createDirectories(file.parent)
                val tmp = Files.createTempFile(file.parent, code, ".tmp")
                Files.write(tmp, bytes)
                Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
            }
            mine.complete(bytes)
            return bytes
        } catch (e: Throwable) {
            mine.completeExceptionally(e)
            throw e
        } finally {
            inFlight.remove(key)
        }
    }

    companion object {
        val KINDS = setOf("items", "monsters", "resources", "npcs", "characters", "effects", "maps")
        private val CODE = Regex("^[a-z0-9_]{1,64}$")
        const val BASE_URL = "https://artifactsmmo.com/images"

        fun http(baseUrl: String = BASE_URL): suspend (String, String) -> ByteArray? {
            val client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10))
                .followRedirects(HttpClient.Redirect.NORMAL).build()
            return { kind, code ->
                val req = HttpRequest.newBuilder(URI.create("$baseUrl/$kind/$code.png")).timeout(Duration.ofSeconds(20)).build()
                val res = withContext(Dispatchers.IO) { client.send(req, HttpResponse.BodyHandlers.ofByteArray()) }
                res.body().takeIf { res.statusCode() == 200 && it.isNotEmpty() }
            }
        }
    }
}

/** `GET /api/images/{kind}/{code}.png` from [cache]. */
fun Route.imageRoutes(cache: ImageCache) {
    get("/images/{kind}/{file}") {
        val kind = call.parameters["kind"].orEmpty()
        val code = call.parameters["file"].orEmpty().removeSuffix(".png")
        val bytes = try { cache.get(kind, code) } catch (_: IllegalArgumentException) {
            return@get call.respond(HttpStatusCode.BadRequest, ApiError("bad image"))
        }
        if (bytes == null) {
            call.response.header(HttpHeaders.CacheControl, "private, max-age=3600")
            return@get call.respond(HttpStatusCode.NotFound, ApiError("no image"))
        }
        call.response.header(HttpHeaders.CacheControl, "private, max-age=2592000, immutable")
        call.respondBytes(bytes, ContentType.Image.PNG)
    }
}
