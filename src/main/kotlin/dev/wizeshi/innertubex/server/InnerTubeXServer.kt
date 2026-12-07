package dev.wizeshi.innertubex.server

import com.metrolist.innertubex.extraction.AudioQuality
import com.metrolist.innertubex.sabr.ExperimentalSabrApi
import dev.wizeshi.innertubex.models.*
import dev.wizeshi.innertubex.service.InnerTubeXService
import dev.wizeshi.innertubex.service.ResolveOptions
import io.ktor.http.*
import io.ktor.serialization.kotlinx.json.*
import io.ktor.server.application.*
import io.ktor.server.cio.*
import io.ktor.server.engine.*
import io.ktor.server.plugins.contentnegotiation.*
import io.ktor.server.plugins.cors.routing.*
import io.ktor.server.request.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import io.ktor.utils.io.writeFully
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json

class InnerTubeXServer(
    private val service: InnerTubeXService = InnerTubeXService()
) {
    private var actualPort: Int = 0
    private var server: EmbeddedServer<CIOApplicationEngine, CIOApplicationEngine.Configuration>? = null

    @OptIn(ExperimentalSabrApi::class)
    fun start(port: Int = 0): Int {
        val embedded = embeddedServer(CIO, port = port, host = "127.0.0.1") {
            install(ContentNegotiation) {
                json(Json {
                    prettyPrint = true
                    isLenient = true
                    ignoreUnknownKeys = true
                })
            }

            install(CORS) {
                anyHost()
                allowHeader(HttpHeaders.ContentType)
                allowHeader(HttpHeaders.Authorization)
                allowHeader(HttpHeaders.Range)
            }

            routing {
                get("/health") {
                    call.respond(mapOf("status" to "ok"))
                }

                post("/search") {
                    val req = call.receive<SearchRequest>()
                    val res = service.search(req.query, req.type, req.limit)
                    call.respond(res)
                }

                get("/track/{videoId}") {
                    val videoId = call.parameters["videoId"]
                    if (videoId.isNullOrBlank()) {
                        call.respond(HttpStatusCode.BadRequest, "Missing videoId")
                        return@get
                    }
                    val details = service.getTrackDetails(videoId)
                    call.respond(details)
                }

                get("/album/{browseId}") {
                    val browseId = call.parameters["browseId"]
                    if (browseId.isNullOrBlank()) {
                        call.respond(HttpStatusCode.BadRequest, "Missing browseId")
                        return@get
                    }
                    val details = service.getAlbumDetails(browseId)
                    call.respond(details)
                }

                get("/artist/{browseId}") {
                    val browseId = call.parameters["browseId"]
                    if (browseId.isNullOrBlank()) {
                        call.respond(HttpStatusCode.BadRequest, "Missing browseId")
                        return@get
                    }
                    val details = service.getArtistDetails(browseId)
                    call.respond(details)
                }

                get("/playlist/{browseId}") {
                    val browseId = call.parameters["browseId"]
                    if (browseId.isNullOrBlank()) {
                        call.respond(HttpStatusCode.BadRequest, "Missing browseId")
                        return@get
                    }
                    val details = service.getPlaylistDetails(browseId)
                    call.respond(details)
                }

                post("/auth/session") {
                    val req = call.receive<AuthSessionRequest>()
                    val status = service.updateSession(req)
                    call.respond(status)
                }

                get("/auth/status") {
                    call.respond(service.getAuthStatus())
                }

                post("/auth/logout") {
                    call.respond(service.clearSession())
                }

                get("/library/liked") {
                    call.respond(service.getLikedTracks())
                }

                get("/resolve/{videoId}") {
                    val videoId = call.parameters["videoId"]
                    if (videoId.isNullOrBlank()) {
                        call.respond(HttpStatusCode.BadRequest, "Missing videoId")
                        return@get
                    }

                    val qualityParam = call.request.queryParameters["quality"]?.trim()
                    val quality = when (qualityParam?.uppercase()) {
                        null, "" -> AudioQuality.HIGH
                        "HIGH" -> AudioQuality.HIGH
                        "LOW" -> AudioQuality.LOW
                        "AUTO", "MEDIUM" -> AudioQuality.AUTO
                        "MP4" -> AudioQuality.MP4
                        else -> {
                            call.respond(
                                HttpStatusCode.BadRequest,
                                mapOf("error" to "Invalid quality '$qualityParam'. Expected HIGH, LOW, AUTO, or MP4.")
                            )
                            return@get
                        }
                    }

                    val allowProgressiveParam = call.request.queryParameters["allowProgressive"]?.trim()
                    val allowProgressive = when (allowProgressiveParam?.lowercase()) {
                        null, "" -> true
                        "true" -> true
                        "false" -> false
                        else -> {
                            call.respond(
                                HttpStatusCode.BadRequest,
                                mapOf("error" to "Invalid allowProgressive '$allowProgressiveParam'. Expected true or false.")
                            )
                            return@get
                        }
                    }

                    val allowSabrParam = call.request.queryParameters["allowSabr"]?.trim()
                    val allowSabr = when (allowSabrParam?.lowercase()) {
                        null, "" -> true
                        "true" -> true
                        "false" -> false
                        else -> {
                            call.respond(
                                HttpStatusCode.BadRequest,
                                mapOf("error" to "Invalid allowSabr '$allowSabrParam'. Expected true or false.")
                            )
                            return@get
                        }
                    }

                    val clientOverride = call.request.queryParameters["client"]?.trim()?.takeIf { it.isNotEmpty() }

                    val result = service.resolveStream(
                        videoId = videoId,
                        basePort = actualPort,
                        options = ResolveOptions(
                            quality = quality,
                            clientOverrideId = clientOverride,
                            allowProgressive = allowProgressive,
                            allowSabr = allowSabr
                        )
                    )
                    if (result == null || result.url.isBlank()) {
                        call.respond(HttpStatusCode.NotFound, mapOf("error" to "Stream unavailable for $videoId"))
                    } else {
                        call.respond(result)
                    }
                }

                get("/stream/sabr/{videoId}") {
                    val videoId = call.parameters["videoId"]
                    if (videoId.isNullOrBlank()) {
                        call.respond(HttpStatusCode.BadRequest, "Missing videoId")
                        return@get
                    }

                    val rangeHeader = call.request.headers[HttpHeaders.Range]?.trim()

                    // Handle Wisp's 1-byte validity probe instantaneously without starting an upstream SABR transfer.
                    if (rangeHeader.equals("bytes=0-0", ignoreCase = true)) {
                        val info = service.resolveSabrBootstrap(videoId)
                        if (info == null) {
                            call.respond(HttpStatusCode.NotFound, mapOf("error" to "SABR stream unavailable for $videoId"))
                            return@get
                        }
                        val contentType = parseAudioContentType(info.mimeType)
                        call.response.header(HttpHeaders.AcceptRanges, "none")
                        call.response.header(HttpHeaders.CacheControl, "no-store")
                        val totalLen = info.contentLengthBytes?.takeIf { it > 0 }?.toString() ?: "*"
                        call.response.header(HttpHeaders.ContentRange, "bytes 0-0/$totalLen")
                        call.respondBytes(ByteArray(0), contentType = contentType, status = HttpStatusCode.PartialContent)
                        return@get
                    }

                    if (rangeHeader != null && rangeHeader.startsWith("bytes=", ignoreCase = true)) {
                        val startToken = rangeHeader.substring(6).substringBefore('-').trim()
                        val startOffset = startToken.toLongOrNull()
                        if (startOffset == null || startOffset > 0L) {
                            call.response.header(HttpHeaders.AcceptRanges, "none")
                            call.respond(HttpStatusCode.RequestedRangeNotSatisfiable, "Sequential SABR stream does not support non-zero byte ranges")
                            return@get
                        }
                    }

                    val session = service.openSabrStream(videoId)
                    if (session == null) {
                        call.respond(HttpStatusCode.NotFound, mapOf("error" to "SABR stream unavailable for $videoId"))
                        return@get
                    }

                    val contentType = parseAudioContentType(session.info.mimeType)
                    call.response.header(HttpHeaders.AcceptRanges, "none")
                    call.response.header(HttpHeaders.CacheControl, "no-store")
                    val contentLen = session.info.contentLengthBytes
                    if (contentLen != null && contentLen > 0L) {
                        call.response.header(HttpHeaders.ContentLength, contentLen.toString())
                    }

                    call.respondBytesWriter(contentType = contentType, status = HttpStatusCode.OK) {
                        try {
                            session.stream.bytes().collect { chunk ->
                                if (chunk.isNotEmpty()) {
                                    writeFully(chunk, 0, chunk.size)
                                    flush()
                                }
                            }
                        } catch (e: CancellationException) {
                            throw e
                        } catch (_: Throwable) {
                            // Client disconnected mid-stream; stop upstream SABR collection silently.
                        }
                    }
                }
            }
        }.start(wait = false)

        server = embedded
        actualPort = runBlocking {
            embedded.engine.resolvedConnectors().first().port
        }
        return actualPort
    }

    suspend fun prewarm() = service.prewarm()

    fun stop() {
        server?.stop(gracePeriodMillis = 300, timeoutMillis = 1200)
        server = null
        runBlocking {
            withTimeoutOrNull(1000) {
                service.close()
            }
        }
    }

    private fun parseAudioContentType(mimeType: String): ContentType {
        val baseType = mimeType.substringBefore(';').trim()
        return runCatching { ContentType.parse(baseType) }
            .getOrDefault(ContentType.Application.OctetStream)
    }
}
