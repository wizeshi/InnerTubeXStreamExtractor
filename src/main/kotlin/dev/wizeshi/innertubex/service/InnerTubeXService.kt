package dev.wizeshi.innertubex.service

import com.metrolist.innertubex.InnerTube
import com.metrolist.innertubex.InnerTubeLogger
import com.metrolist.innertubex.cipher.PlayerConfigRepository
import com.metrolist.innertubex.cipher.RemotePlayerConfigStore
import com.metrolist.innertubex.cipher.YouTubeCipherService
import com.metrolist.innertubex.extraction.AudioQuality
import com.metrolist.innertubex.extraction.ContentHints
import com.metrolist.innertubex.extraction.InnerTubeExtractor
import com.metrolist.innertubex.extraction.YtConfigParserImpl
import com.metrolist.innertubex.models.YouTubeClient
import com.metrolist.innertubex.models.response.AccountMenuResponse
import com.metrolist.innertubex.models.response.AccountsListResponse
import com.metrolist.innertubex.models.response.PlayerResponse
import com.metrolist.innertubex.sabr.ExperimentalSabrApi
import com.metrolist.innertubex.sabr.SabrAudioStream
import com.metrolist.innertubex.sabr.SabrBootstrap
import dev.wizeshi.innertubex.models.*
import io.ktor.client.*
import io.ktor.client.call.*
import io.ktor.client.engine.cio.*
import io.ktor.client.plugins.contentnegotiation.*
import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*
import io.ktor.serialization.kotlinx.json.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*
import org.slf4j.LoggerFactory
import java.util.concurrent.ConcurrentHashMap

data class ResolveOptions(
    val quality: AudioQuality = AudioQuality.HIGH,
    val clientOverrideId: String? = null,
    val allowProgressive: Boolean = true,
    val allowSabr: Boolean = true
)

@OptIn(ExperimentalSabrApi::class)
data class CachedSabrBootstrap(
    val requestedVideoId: String,
    val resolvedVideoId: String,
    val bootstrap: SabrBootstrap,
    val mimeType: String?,
    val contentLengthBytes: Long?,
    val expiresAtEpochMs: Long,
    val sessionGeneration: Long,
    val cachedAtMs: Long = System.currentTimeMillis()
)

@OptIn(ExperimentalSabrApi::class)
data class SabrStreamInfo(
    val videoId: String,
    val mimeType: String,
    val contentLengthBytes: Long?,
    val bootstrap: SabrBootstrap
)

@OptIn(ExperimentalSabrApi::class)
data class SabrStreamSession(
    val info: SabrStreamInfo,
    val stream: SabrAudioStream
)

class InnerTubeXService {
    companion object {
        private const val MAX_SABR_CACHE_ENTRIES = 20
        private const val DEFAULT_SABR_TTL_MS = 5 * 60 * 1000L
        private const val MAX_SABR_TTL_MS = 30 * 60 * 1000L
    }

    private val slf4jLogger = LoggerFactory.getLogger(InnerTubeXService::class.java)
    private val innerTubeLogger: InnerTubeLogger = Slf4jInnerTubeLogger()

    private val httpClient = HttpClient(CIO) {
        engine {
            requestTimeout = 0
        }
        install(ContentNegotiation) {
            json(Json {
                ignoreUnknownKeys = true
                isLenient = true
            })
        }
    }

    private val innerTube = InnerTube(httpClient = httpClient, logger = innerTubeLogger)
    private val configStore = RemotePlayerConfigStore(
        httpClient = httpClient,
        repository = PlayerConfigRepository.disabled(),
        logger = innerTubeLogger
    )
    private val cipherService = YouTubeCipherService(
        httpClient = httpClient,
        remotePlayerConfigStore = configStore,
        logger = innerTubeLogger
    )
    private val extractor = InnerTubeExtractor(
        configParser = YtConfigParserImpl(
            httpClient = httpClient,
            innerTube = innerTube,
            remotePlayerConfigStore = configStore,
            logger = innerTubeLogger,
            cipherService = cipherService
        ),
        cipherService = cipherService,
        innerTube = innerTube,
        logger = innerTubeLogger
    )

    private val jsonParser = Json {
        ignoreUnknownKeys = true
        isLenient = true
    }

    private val sessionCookies = ConcurrentHashMap<String, String>()
    private val sabrBootstrapCache = ConcurrentHashMap<String, CachedSabrBootstrap>()
    @Volatile
    private var authenticatedUser: AuthStatusResponse = AuthStatusResponse(authenticated = false)

    private suspend fun fetchAccountDisplayName(): String? {
        try {
            val resp = innerTube.accountMenu(YouTubeClient.WEB_REMIX)
            val body = resp.body<AccountMenuResponse>()
            val header = body.actions.firstOrNull()?.openPopupAction?.popup?.multiPageMenuRenderer?.header
            val info = header?.activeAccountHeaderRenderer?.toAccountInfo()
            val name = info?.name?.takeIf { it.isNotBlank() } ?: info?.channelHandle?.takeIf { it.isNotBlank() }
            if (!name.isNullOrBlank()) return name
        } catch (_: Exception) {}

        try {
            val listResp = innerTube.accountsList(YouTubeClient.WEB_REMIX)
            val accounts = listResp.body<AccountsListResponse>().extractAccounts()
            val sel = accounts.firstOrNull { it.isSelected } ?: accounts.firstOrNull()
            val name = sel?.name?.takeIf { it.isNotBlank() }
                ?: sel?.displayName?.takeIf { it.isNotBlank() }
                ?: sel?.channelHandle?.takeIf { it.isNotBlank() }
            if (!name.isNullOrBlank()) return name
        } catch (_: Exception) {}

        return null
    }

    suspend fun updateSession(request: AuthSessionRequest): AuthStatusResponse = withContext(Dispatchers.IO) {
        sessionCookies.clear()
        sessionCookies.putAll(request.cookies)
        sabrBootstrapCache.clear()

        val cookieStr = request.cookies.entries
            .joinToString("; ") { "${it.key}=${it.value}" }
            .ifBlank { null }

        innerTube.replaceSession(
            cookie = cookieStr,
            visitorData = request.visitorData,
            dataSyncId = request.dataSyncId,
            authUser = request.authUser,
            useLoginForBrowse = request.useLoginForBrowse,
            delegatedSessionId = request.delegatedSessionId
        )

        val snapshot = innerTube.sessionSnapshot()
        val hasAuthCookies = innerTube.hasSapCookieAuth(snapshot) ||
            request.cookies.containsKey("SAPISID") ||
            request.cookies.containsKey("LOGIN_INFO")

        val realName = if (hasAuthCookies) fetchAccountDisplayName() else null
        authenticatedUser = if (hasAuthCookies) {
            AuthStatusResponse(
                authenticated = true,
                userDisplayName = realName ?: "YouTube Music User",
                userId = request.cookies["SAPISID"]?.hashCode()?.toString(),
                delegatedSessionId = snapshot.delegatedSessionId,
                hasBrandAccount = !snapshot.delegatedSessionId.isNullOrBlank()
            )
        } else {
            AuthStatusResponse(
                authenticated = false,
                delegatedSessionId = snapshot.delegatedSessionId,
                hasBrandAccount = !snapshot.delegatedSessionId.isNullOrBlank()
            )
        }
        authenticatedUser
    }

    suspend fun updateSessionCookies(cookies: Map<String, String>): AuthStatusResponse =
        updateSession(AuthSessionRequest(cookies = cookies))

    fun getAuthStatus(): AuthStatusResponse = authenticatedUser

    fun clearSession(): AuthStatusResponse {
        sessionCookies.clear()
        sabrBootstrapCache.clear()
        innerTube.replaceSession(
            cookie = null,
            visitorData = null,
            dataSyncId = null,
            authUser = "0",
            useLoginForBrowse = false,
            delegatedSessionId = null
        )
        authenticatedUser = AuthStatusResponse(authenticated = false)
        return authenticatedUser
    }

    @OptIn(ExperimentalSabrApi::class)
    private fun cacheSabrBootstrap(
        requestedVideoId: String,
        resolvedVideoId: String,
        bootstrap: SabrBootstrap,
        mimeType: String?,
        contentLengthBytes: Long?,
        expiresAtEpochMs: Long?
    ) {
        val now = System.currentTimeMillis()
        val ttlExpiry = if (expiresAtEpochMs != null && expiresAtEpochMs > now) {
            minOf(expiresAtEpochMs, now + MAX_SABR_TTL_MS)
        } else {
            now + DEFAULT_SABR_TTL_MS
        }
        val entry = CachedSabrBootstrap(
            requestedVideoId = requestedVideoId,
            resolvedVideoId = resolvedVideoId,
            bootstrap = bootstrap,
            mimeType = mimeType ?: bootstrap.mimeType,
            contentLengthBytes = contentLengthBytes ?: bootstrap.contentLengthBytes,
            expiresAtEpochMs = ttlExpiry,
            sessionGeneration = innerTube.sessionSnapshot().generation,
            cachedAtMs = now
        )
        sabrBootstrapCache[requestedVideoId] = entry
        if (resolvedVideoId != requestedVideoId) {
            sabrBootstrapCache[resolvedVideoId] = entry
        }
        pruneSabrCache(now)
    }

    private fun pruneSabrCache(now: Long) {
        sabrBootstrapCache.entries.removeIf { it.value.expiresAtEpochMs <= now }
        while (sabrBootstrapCache.size > MAX_SABR_CACHE_ENTRIES) {
            val oldestKey = sabrBootstrapCache.entries.minByOrNull { it.value.cachedAtMs }?.key ?: break
            sabrBootstrapCache.remove(oldestKey)
        }
    }

    @OptIn(ExperimentalSabrApi::class)
    suspend fun resolveStream(
        videoId: String,
        basePort: Int,
        options: ResolveOptions = ResolveOptions()
    ): ResolveResponse? = withContext(Dispatchers.IO) {
        try {
            val hints = ContentHints(
                wantVideo = false,
                playbackClientOverrideId = options.clientOverrideId
            ).withStreamCapabilities(
                allowHls = true,
                allowSabr = options.allowSabr,
                allowBoundedRange = true,
                allowProgressive = options.allowProgressive
            )

            val stream = extractor.extract(
                videoId = videoId,
                hints = hints,
                audioQuality = options.quality
            ) ?: return@withContext null

            val bootstrap = stream.sabrBootstrap
            val isSabr = bootstrap != null
            if (!isSabr && stream.audioUrl.isBlank()) {
                return@withContext null
            }

            val expiresAtEpochMs = stream.expiresAt?.toEpochMilliseconds()
            if (bootstrap != null) {
                cacheSabrBootstrap(
                    requestedVideoId = videoId,
                    resolvedVideoId = stream.videoId,
                    bootstrap = bootstrap,
                    mimeType = stream.mimeType,
                    contentLengthBytes = stream.contentLengthBytes,
                    expiresAtEpochMs = expiresAtEpochMs
                )
            }

            val resolvedUrl = if (isSabr) {
                "http://127.0.0.1:$basePort/stream/sabr/$videoId"
            } else {
                stream.audioUrl
            }

            val effectiveMimeType = stream.mimeType ?: bootstrap?.mimeType
            val isProgressive = !isSabr &&
                (effectiveMimeType?.startsWith("video/", ignoreCase = true) == true || stream.itag == 18)
            val isOpus = effectiveMimeType?.contains("webm", ignoreCase = true) == true ||
                effectiveMimeType?.contains("opus", ignoreCase = true) == true
            val format = when {
                isOpus -> "opus"
                isProgressive -> "mp4"
                else -> "m4a"
            }
            val bitrate = (stream.bitrate ?: 160_000) / 1000

            ResolveResponse(
                videoId = videoId,
                url = resolvedUrl,
                format = format,
                bitrate = bitrate,
                isSabr = isSabr,
                resolvedVideoId = stream.videoId.takeIf { it != videoId },
                mimeType = effectiveMimeType,
                itag = stream.itag,
                isProgressive = isProgressive,
                headers = if (isSabr) emptyMap() else stream.headers,
                contentLengthBytes = stream.contentLengthBytes ?: bootstrap?.contentLengthBytes,
                expiresAtEpochMs = expiresAtEpochMs
            )
        } catch (e: Exception) {
            slf4jLogger.warn("InnerTubeExtractor failed for {}: {}", videoId, e.message)
            if (e is com.metrolist.innertubex.extraction.StreamResolveException) {
                slf4jLogger.warn("Diagnostics reason: {}", e.reason)
                e.diagnostics?.attempts?.forEach { attempt ->
                    slf4jLogger.debug(
                        "Attempt client={}, profile={}, outcome={}",
                        attempt.clientName,
                        attempt.profileId,
                        attempt.outcome
                    )
                }
            }
            null
        }
    }

    @OptIn(ExperimentalSabrApi::class)
    suspend fun resolveSabrBootstrap(videoId: String): SabrStreamInfo? = withContext(Dispatchers.IO) {
        val now = System.currentTimeMillis()
        val currentGeneration = innerTube.sessionSnapshot().generation
        val cached = sabrBootstrapCache[videoId]
        if (cached != null && cached.expiresAtEpochMs > now && cached.sessionGeneration == currentGeneration) {
            return@withContext SabrStreamInfo(
                videoId = cached.resolvedVideoId,
                mimeType = cached.mimeType ?: "audio/webm",
                contentLengthBytes = cached.contentLengthBytes,
                bootstrap = cached.bootstrap
            )
        }

        sabrBootstrapCache.remove(videoId)

        try {
            val hints = ContentHints(
                wantVideo = false,
                sabrFirst = true
            ).withStreamCapabilities(
                allowHls = true,
                allowSabr = true,
                allowBoundedRange = true,
                allowProgressive = false
            )
            val stream = extractor.extract(
                videoId = videoId,
                hints = hints,
                audioQuality = AudioQuality.HIGH
            ) ?: return@withContext null

            val bootstrap = stream.sabrBootstrap ?: return@withContext null
            val expiresAtEpochMs = stream.expiresAt?.toEpochMilliseconds()
            cacheSabrBootstrap(
                requestedVideoId = videoId,
                resolvedVideoId = stream.videoId,
                bootstrap = bootstrap,
                mimeType = stream.mimeType,
                contentLengthBytes = stream.contentLengthBytes,
                expiresAtEpochMs = expiresAtEpochMs
            )

            SabrStreamInfo(
                videoId = stream.videoId,
                mimeType = stream.mimeType ?: bootstrap.mimeType.ifBlank { "audio/webm" },
                contentLengthBytes = stream.contentLengthBytes ?: bootstrap.contentLengthBytes,
                bootstrap = bootstrap
            )
        } catch (e: Exception) {
            slf4jLogger.warn("Failed to re-extract SABR bootstrap for {}: {}", videoId, e.message)
            null
        }
    }

    @OptIn(ExperimentalSabrApi::class)
    suspend fun openSabrStream(
        videoId: String,
        tokenSupplier: (suspend (SabrBootstrap) -> ByteArray?)? = null
    ): SabrStreamSession? {
        val info = resolveSabrBootstrap(videoId) ?: return null
        val boundTokenSupplier: (suspend () -> ByteArray?)? = tokenSupplier?.let { supplier ->
            { supplier(info.bootstrap) }
        }
        val sabrStream = SabrAudioStream(
            httpClient = httpClient,
            bootstrap = info.bootstrap,
            logger = innerTubeLogger,
            tokenSupplier = boundTokenSupplier
        )
        return SabrStreamSession(info = info, stream = sabrStream)
    }

    suspend fun prewarm() = withContext(Dispatchers.IO) {
        runCatching { extractor.prewarm() }
            .onFailure { slf4jLogger.warn("InnertubeX prewarm failed: {}", it.message) }
        Unit
    }

    suspend fun close() {
        sabrBootstrapCache.clear()
        runCatching { cipherService.dispose() }
        runCatching { innerTube.close() }
        runCatching { httpClient.close() }
    }

    suspend fun getTrackDetails(videoId: String): TrackDetails = withContext(Dispatchers.IO) {
        try {
            val res = innerTube.player(YouTubeClient.WEB, videoId)
            val player = res.body<PlayerResponse>()
            val details = player.videoDetails
            val streamingData = player.streamingData

            val title = details?.title ?: "Unknown Title"
            val author = details?.author ?: "Unknown Artist"
            val authorId = details?.channelId
            val lengthSec = details?.lengthSeconds?.toLongOrNull() ?: 0L
            val thumbUrl = details?.thumbnail?.thumbnails?.lastOrNull()?.url
                ?: "https://i.ytimg.com/vi/$videoId/hqdefault.jpg"

            val formats = mutableListOf<FormatInfo>()
            streamingData?.adaptiveFormats?.forEach { format ->
                if (format.mimeType.startsWith("audio/")) {
                    formats.add(
                        FormatInfo(
                            itag = format.itag,
                            mimeType = format.mimeType,
                            bitrate = format.bitrate / 1000,
                            url = format.url,
                            contentLength = format.contentLength,
                            sampleRate = format.audioSampleRate,
                            isSabr = false,
                        )
                    )
                }
            }

            TrackDetails(
                videoId = videoId,
                title = title,
                author = author,
                authorId = authorId,
                durationSeconds = lengthSec,
                thumbnailUrl = thumbUrl,
                formats = formats,
                hasLyrics = true,
                isSabrAvailable = false
            )
        } catch (e: Exception) {
            System.err.println("Failed to fetch track details for $videoId: ${e.message}")
            TrackDetails(
                videoId = videoId,
                title = "Unknown",
                author = "Unknown Artist",
                durationSeconds = 0,
                thumbnailUrl = "",
                formats = emptyList(),
                hasLyrics = false,
                isSabrAvailable = false
            )
        }
    }

    private fun extractRunsText(element: JsonElement?): String? {
        if (element == null) return null
        if (element is JsonPrimitive) return element.contentOrNull
        if (element is JsonObject) {
            val runs = element["runs"]?.jsonArray
            if (runs != null) {
                return runs.mapNotNull { it.jsonObject["text"]?.jsonPrimitive?.contentOrNull }
                    .joinToString("")
                    .trim()
                    .ifEmpty { null }
            }
            val simpleText = element["simpleText"]?.jsonPrimitive?.contentOrNull
            if (simpleText != null) return simpleText
        }
        return null
    }

    private fun extractThumbnailUrl(element: JsonElement?): String? {
        if (element == null) return null
        val obj = if (element is JsonObject) element else return null
        val thumbs = obj["thumbnails"]?.jsonArray
            ?: obj["musicThumbnailRenderer"]?.jsonObject?.get("thumbnail")?.jsonObject?.get("thumbnails")?.jsonArray
            ?: obj["thumbnail"]?.jsonObject?.get("thumbnails")?.jsonArray
            ?: obj["croppedSquareThumbnailRenderer"]?.jsonObject?.get("thumbnail")?.jsonObject?.get("thumbnails")?.jsonArray
        return thumbs?.lastOrNull()?.jsonObject?.get("url")?.jsonPrimitive?.contentOrNull
    }

    private fun parseDurationSeconds(text: String?): Long? {
        if (text.isNullOrBlank()) return null
        val parts = text.trim().split(":")
        return when (parts.size) {
            1 -> parts[0].toLongOrNull()
            2 -> {
                val m = parts[0].toLongOrNull() ?: return null
                val s = parts[1].toLongOrNull() ?: return null
                m * 60 + s
            }
            3 -> {
                val h = parts[0].toLongOrNull() ?: return null
                val m = parts[1].toLongOrNull() ?: return null
                val s = parts[2].toLongOrNull() ?: return null
                h * 3600 + m * 60 + s
            }
            else -> null
        }
    }

    private fun parseResponsiveListItem(itemObj: JsonObject): SearchResultItem? {
        val r = itemObj["musicResponsiveListItemRenderer"]?.jsonObject ?: itemObj
        val flexCols = r["flexColumns"]?.jsonArray ?: return null
        if (flexCols.isEmpty()) return null

        val col0Text = flexCols.getOrNull(0)?.jsonObject?.get("musicResponsiveListItemFlexColumnRenderer")?.jsonObject?.get("text")
        val title = extractRunsText(col0Text) ?: return null

        val col1Text = flexCols.getOrNull(1)?.jsonObject?.get("musicResponsiveListItemFlexColumnRenderer")?.jsonObject?.get("text")
        val col1Runs = col1Text?.jsonObject?.get("runs")?.jsonArray

        var itemType = "track"
        var artist: String? = null
        var album: String? = null

        if (col1Runs != null && col1Runs.isNotEmpty()) {
            val nonBulletRuns = col1Runs.mapNotNull { it.jsonObject["text"]?.jsonPrimitive?.contentOrNull?.trim() }
                .filter { it.isNotEmpty() && it != "•" && it != "·" && it != " - " }

            if (nonBulletRuns.isNotEmpty()) {
                val first = nonBulletRuns[0].lowercase()
                if (first == "artist") {
                    itemType = "artist"
                    artist = title
                } else if (first == "album" || first == "ep" || first == "single") {
                    itemType = "album"
                    artist = nonBulletRuns.getOrNull(1)
                } else if (first == "playlist") {
                    itemType = "playlist"
                    artist = nonBulletRuns.getOrNull(1)
                } else if (first == "song" || first == "video") {
                    itemType = "track"
                    artist = nonBulletRuns.getOrNull(1)
                    album = nonBulletRuns.getOrNull(2)
                } else {
                    artist = nonBulletRuns[0]
                    album = nonBulletRuns.getOrNull(1)
                }
            }
        }

        val fixedCols = r["fixedColumns"]?.jsonArray
        val durationText = extractRunsText(fixedCols?.getOrNull(0)?.jsonObject?.get("musicResponsiveListItemFixedColumnRenderer")?.jsonObject?.get("text"))
            ?: col1Runs?.mapNotNull { it.jsonObject["text"]?.jsonPrimitive?.contentOrNull }?.lastOrNull { it.contains(":") }
        val durationSec = parseDurationSeconds(durationText)

        val thumbUrl = extractThumbnailUrl(r["thumbnail"])

        val nav = r["navigationEndpoint"]?.jsonObject
        val watchNav = nav?.get("watchEndpoint")?.jsonObject
        val playBtnNav = r["overlay"]?.jsonObject?.get("musicItemThumbnailOverlayRenderer")?.jsonObject
            ?.get("content")?.jsonObject?.get("musicPlayButtonRenderer")?.jsonObject
            ?.get("playNavigationEndpoint")?.jsonObject?.get("watchEndpoint")?.jsonObject

        val videoId = r["playlistItemData"]?.jsonObject?.get("videoId")?.jsonPrimitive?.contentOrNull
            ?: playBtnNav?.get("videoId")?.jsonPrimitive?.contentOrNull
            ?: watchNav?.get("videoId")?.jsonPrimitive?.contentOrNull

        val browseId = nav?.get("browseEndpoint")?.jsonObject?.get("browseId")?.jsonPrimitive?.contentOrNull

        val id = if (itemType == "track") (videoId ?: browseId) else (browseId ?: videoId)
        if (id.isNullOrBlank()) return null

        return SearchResultItem(
            id = id,
            title = title,
            artist = artist,
            album = album,
            durationSeconds = durationSec,
            thumbnailUrl = thumbUrl,
            type = itemType
        )
    }

    private fun parseTwoRowItem(itemObj: JsonObject): SearchResultItem? {
        val r = itemObj["musicTwoRowItemRenderer"]?.jsonObject ?: itemObj
        val title = extractRunsText(r["title"]) ?: return null
        val subtitle = extractRunsText(r["subtitle"])
        val thumbUrl = extractThumbnailUrl(r["thumbnailRenderer"])

        val nav = r["navigationEndpoint"]?.jsonObject
        val browseId = nav?.get("browseEndpoint")?.jsonObject?.get("browseId")?.jsonPrimitive?.contentOrNull
        val videoId = nav?.get("watchEndpoint")?.jsonObject?.get("videoId")?.jsonPrimitive?.contentOrNull

        var itemType = "album"
        val subLower = subtitle?.lowercase() ?: ""
        if (subLower.contains("artist")) {
            itemType = "artist"
        } else if (subLower.contains("playlist")) {
            itemType = "playlist"
        } else if (subLower.contains("single") || subLower.contains("ep") || subLower.contains("album")) {
            itemType = "album"
        } else if (subLower.contains("song")) {
            itemType = "track"
        } else if (browseId?.startsWith("UC") == true) {
            itemType = "artist"
        } else if (browseId?.startsWith("MPRE") == true) {
            itemType = "album"
        } else if (browseId?.startsWith("VL") == true) {
            itemType = "playlist"
        }

        val id = browseId ?: videoId ?: return null

        return SearchResultItem(
            id = id,
            title = title,
            artist = subtitle,
            album = null,
            durationSeconds = null,
            thumbnailUrl = thumbUrl,
            type = itemType
        )
    }

    private fun collectSearchResultItems(element: JsonElement, items: MutableList<SearchResultItem>) {
        when (element) {
            is JsonObject -> {
                if (element.containsKey("musicResponsiveListItemRenderer")) {
                    parseResponsiveListItem(element)?.let { items.add(it) }
                    return
                }
                if (element.containsKey("musicTwoRowItemRenderer")) {
                    parseTwoRowItem(element)?.let { items.add(it) }
                    return
                }
                for (value in element.values) {
                    collectSearchResultItems(value, items)
                }
            }
            is JsonArray -> {
                for (item in element) {
                    collectSearchResultItems(item, items)
                }
            }
            else -> {}
        }
    }

    private fun findHeaderRenderer(element: JsonElement): JsonObject? {
        if (element is JsonObject) {
            if (element.containsKey("musicResponsiveHeaderRenderer")) return element["musicResponsiveHeaderRenderer"]?.jsonObject
            if (element.containsKey("musicDetailHeaderRenderer")) return element["musicDetailHeaderRenderer"]?.jsonObject
            if (element.containsKey("musicImmersiveHeaderRenderer")) return element["musicImmersiveHeaderRenderer"]?.jsonObject
            if (element.containsKey("musicVisualHeaderRenderer")) return element["musicVisualHeaderRenderer"]?.jsonObject
            if (element.containsKey("musicHeaderRenderer")) return element["musicHeaderRenderer"]?.jsonObject
            if (element.containsKey("musicEditablePlaylistDetailHeaderRenderer")) return element["musicEditablePlaylistDetailHeaderRenderer"]?.jsonObject
            for (value in element.values) {
                val found = findHeaderRenderer(value)
                if (found != null) return found
            }
        } else if (element is JsonArray) {
            for (item in element) {
                val found = findHeaderRenderer(item)
                if (found != null) return found
            }
        }
        return null
    }

    suspend fun search(query: String, type: String?, limit: Int): dev.wizeshi.innertubex.models.SearchResponse = withContext(Dispatchers.IO) {
        try {
            val response: HttpResponse = innerTube.search(
                client = YouTubeClient.WEB_REMIX,
                query = query,
                setLogin = innerTube.hasSapCookieAuth()
            )
            val jsonBody = jsonParser.parseToJsonElement(response.bodyAsText())
            val allItems = mutableListOf<SearchResultItem>()
            collectSearchResultItems(jsonBody, allItems)

            var filtered = if (!type.isNullOrBlank()) {
                val target = type.lowercase()
                allItems.filter { it.type.lowercase() == target }
            } else {
                allItems
            }

            if (filtered.isEmpty() && allItems.isNotEmpty()) {
                filtered = allItems
            }

            dev.wizeshi.innertubex.models.SearchResponse(items = filtered.take(limit))
        } catch (e: Exception) {
            System.err.println("InnerTube search failed: ${e.message}")
            e.printStackTrace()
            dev.wizeshi.innertubex.models.SearchResponse(items = emptyList())
        }
    }

    suspend fun getAlbumDetails(browseId: String): AlbumDetails = withContext(Dispatchers.IO) {
        try {
            val response: HttpResponse = innerTube.browse(
                client = YouTubeClient.WEB_REMIX,
                browseId = browseId,
                setLogin = innerTube.hasSapCookieAuth()
            )
            val jsonBody = jsonParser.parseToJsonElement(response.bodyAsText())
            val header = findHeaderRenderer(jsonBody)

            val title = extractRunsText(header?.get("title")) ?: "Unknown Album"
            val artist = extractRunsText(header?.get("straplineTextOne") ?: header?.get("subtitle")) ?: "Unknown Artist"
            val artistId = header?.get("straplineTextOne")?.jsonObject?.get("runs")?.jsonArray?.getOrNull(0)
                ?.jsonObject?.get("navigationEndpoint")?.jsonObject?.get("browseEndpoint")?.jsonObject?.get("browseId")?.jsonPrimitive?.contentOrNull
            val subtitleText = extractRunsText(header?.get("subtitle"))
            val year = subtitleText?.split("•", "·", " ")?.firstOrNull { it.trim().length == 4 && it.trim().all { c -> c.isDigit() } }?.trim()
            val thumbUrl = extractThumbnailUrl(header?.get("thumbnail")) ?: "https://i.ytimg.com/vi/$browseId/hqdefault.jpg"

            val rawItems = mutableListOf<SearchResultItem>()
            collectSearchResultItems(jsonBody, rawItems)
            val trackItems = rawItems.filter { it.type == "track" }

            val tracks = trackItems.mapIndexed { idx, it ->
                AlbumTrack(
                    videoId = it.id,
                    title = it.title,
                    artist = it.artist ?: artist,
                    durationSeconds = it.durationSeconds ?: 0L,
                    index = idx + 1
                )
            }

            AlbumDetails(
                browseId = browseId,
                title = title,
                artist = artist,
                artistId = artistId,
                year = year,
                thumbnailUrl = thumbUrl,
                trackCount = tracks.size,
                tracks = tracks
            )
        } catch (e: Exception) {
            System.err.println("Failed to get album details for $browseId: ${e.message}")
            AlbumDetails(
                browseId = browseId,
                title = "Album $browseId",
                artist = "Unknown Artist",
                thumbnailUrl = "https://i.ytimg.com/vi/$browseId/hqdefault.jpg",
                trackCount = 0,
                tracks = emptyList()
            )
        }
    }

    suspend fun getArtistDetails(browseId: String): ArtistDetails = withContext(Dispatchers.IO) {
        try {
            val response: HttpResponse = innerTube.browse(
                client = YouTubeClient.WEB_REMIX,
                browseId = browseId,
                setLogin = innerTube.hasSapCookieAuth()
            )
            val jsonBody = jsonParser.parseToJsonElement(response.bodyAsText())
            val header = findHeaderRenderer(jsonBody)

            val name = extractRunsText(header?.get("title")) ?: "Artist"
            val avatarUrl = extractThumbnailUrl(header?.get("thumbnail")) ?: "https://i.ytimg.com/vi/$browseId/hqdefault.jpg"

            var bio: String? = null
            if (jsonBody is JsonObject) {
                fun findDescription(e: JsonElement): String? {
                    if (e is JsonObject) {
                        if (e.containsKey("musicDescriptionShelfRenderer")) {
                            return extractRunsText(e["musicDescriptionShelfRenderer"]?.jsonObject?.get("description"))
                        }
                        for (v in e.values) {
                            val desc = findDescription(v)
                            if (desc != null) return desc
                        }
                    } else if (e is JsonArray) {
                        for (v in e) {
                            val desc = findDescription(v)
                            if (desc != null) return desc
                        }
                    }
                    return null
                }
                bio = findDescription(jsonBody)
            }

            val allItems = mutableListOf<SearchResultItem>()
            collectSearchResultItems(jsonBody, allItems)

            val topTracks = allItems.filter { it.type == "track" }
            val albums = allItems.filter { it.type == "album" }

            ArtistDetails(
                browseId = browseId,
                name = name,
                bio = bio,
                avatarUrl = avatarUrl,
                topTracks = topTracks,
                albums = albums,
                singles = emptyList()
            )
        } catch (e: Exception) {
            System.err.println("Failed to get artist details for $browseId: ${e.message}")
            ArtistDetails(
                browseId = browseId,
                name = "Artist $browseId",
                bio = "Official YouTube Music artist channel.",
                avatarUrl = "https://i.ytimg.com/vi/$browseId/hqdefault.jpg"
            )
        }
    }

    suspend fun getPlaylistDetails(browseId: String): PlaylistDetails = withContext(Dispatchers.IO) {
        try {
            val targetBrowseId = if (browseId.startsWith("PL")) "VL$browseId" else browseId
            var response = innerTube.browse(
                client = YouTubeClient.WEB_REMIX,
                browseId = targetBrowseId,
                setLogin = innerTube.hasSapCookieAuth()
            )
            var jsonBody = jsonParser.parseToJsonElement(response.bodyAsText())
            var header = findHeaderRenderer(jsonBody)

            if (header == null) {
                // Fallback to WEB client
                response = innerTube.browse(
                    client = YouTubeClient.WEB,
                    browseId = targetBrowseId,
                    setLogin = innerTube.hasSapCookieAuth()
                )
                jsonBody = jsonParser.parseToJsonElement(response.bodyAsText())
                header = findHeaderRenderer(jsonBody)
            }

            val title = extractRunsText(header?.get("title")) ?: "Playlist"
            val author = extractRunsText(header?.get("subtitle") ?: header?.get("ownerText")) ?: "YouTube"
            val description = extractRunsText(header?.get("description"))
            val thumbUrl = extractThumbnailUrl(header?.get("thumbnail")) ?: "https://i.ytimg.com/vi/$browseId/hqdefault.jpg"

            val allItems = mutableListOf<SearchResultItem>()
            collectSearchResultItems(jsonBody, allItems)
            val tracks = allItems.filter { it.type == "track" }

            PlaylistDetails(
                browseId = browseId,
                title = title,
                author = author,
                description = description,
                trackCount = tracks.size,
                thumbnailUrl = thumbUrl,
                tracks = tracks
            )
        } catch (e: Exception) {
            System.err.println("Failed to get playlist details for $browseId: ${e.message}")
            PlaylistDetails(
                browseId = browseId,
                title = "Playlist $browseId",
                author = "YouTube",
                trackCount = 0,
                thumbnailUrl = "https://i.ytimg.com/vi/$browseId/hqdefault.jpg"
            )
        }
    }

    suspend fun getLikedTracks(): dev.wizeshi.innertubex.models.SearchResponse = withContext(Dispatchers.IO) {
        try {
            val response: HttpResponse = innerTube.browse(
                client = YouTubeClient.WEB_REMIX,
                browseId = "FEmusic_liked_videos",
                setLogin = true
            )
            val jsonBody = jsonParser.parseToJsonElement(response.bodyAsText())
            val allItems = mutableListOf<SearchResultItem>()
            collectSearchResultItems(jsonBody, allItems)
            dev.wizeshi.innertubex.models.SearchResponse(items = allItems.filter { it.type == "track" })
        } catch (e: Exception) {
            System.err.println("Failed to fetch liked tracks: ${e.message}")
            dev.wizeshi.innertubex.models.SearchResponse(items = emptyList())
        }
    }
}
