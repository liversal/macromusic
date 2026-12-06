package com.liversal.macromusic

import org.schabi.newpipe.extractor.MediaFormat
import org.schabi.newpipe.extractor.NewPipe
import org.schabi.newpipe.extractor.ServiceList
import org.schabi.newpipe.extractor.StreamingService
import org.schabi.newpipe.extractor.localization.Localization
import org.schabi.newpipe.extractor.search.SearchInfo
import org.schabi.newpipe.extractor.stream.AudioStream
import org.schabi.newpipe.extractor.stream.AudioTrackType
import org.schabi.newpipe.extractor.stream.DeliveryMethod
import org.schabi.newpipe.extractor.stream.StreamInfo
import org.schabi.newpipe.extractor.stream.StreamInfoItem
import org.schabi.newpipe.extractor.stream.VideoStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

object NewPipeAudioExtractor {

    suspend fun extractAudioUrl(
        title: String,
        rawService: String?,
        onProgress: (String) -> Unit = {}
    ): Result<String> = withContext(Dispatchers.IO) {
        try {
            NewPipeInitializer.initialize()

            val cleanTitle = title.trim()
            if (cleanTitle.isEmpty()) {
                throw IllegalArgumentException(MacroMusicContract.ERROR_MISSING_TITLE)
            }

            val streamingService: StreamingService
            val streamUrl: String

            if (isHttpUrl(cleanTitle)) {
                streamingService = NewPipe.getServiceByUrl(cleanTitle)
                streamUrl = cleanTitle
            } else {
                streamingService = resolveService(rawService)
                onProgress("Recherche du titre...")
                val queryHandler = if (streamingService === ServiceList.YouTube) {
                    streamingService.searchQHFactory.fromQuery(
                        cleanTitle,
                        listOf("videos"),
                        null
                    )
                } else {
                    streamingService.searchQHFactory.fromQuery(cleanTitle)
                }

                val searchInfo = SearchInfo.getInfo(streamingService, queryHandler)
                val firstStream = searchInfo.relatedItems
                    .orEmpty()
                    .firstOrNull { it is StreamInfoItem } as? StreamInfoItem
                    ?: throw IllegalStateException(
                        "Aucun résultat vidéo trouvé pour « $cleanTitle » sur ${streamingService.serviceInfo.name}."
                    )
                streamUrl = firstStream.url
            }

            onProgress("Extraction du flux audio...")
            val streamInfo = StreamInfo.getInfo(streamingService, streamUrl)
            val candidates = buildCandidates(streamInfo.audioStreams, streamInfo.videoStreams, streamInfo.hlsUrl)

            if (candidates.isEmpty()) {
                throw IllegalStateException("Aucun flux audio HTTP exploitable n'a été fourni par NewPipeExtractor.")
            }

            val failures = mutableListOf<String>()
            for ((index, candidate) in candidates.take(MAX_CANDIDATES).withIndex()) {
                onProgress("Validation du lien... (${index + 1}/${minOf(candidates.size, MAX_CANDIDATES)})")
                try {
                    val code = checkStreamUrl(candidate)
                    if (code in 200..299) {
                        return@withContext Result.success(candidate)
                    }
                    failures += "Candidat ${index + 1}: HTTP $code"
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    failures += "Candidat ${index + 1}: ${errorText(e)}"
                }
            }

            Result.failure(
                IllegalStateException(
                    "Aucun flux audio valide après validation HTTP. " +
                        failures.joinToString(" | ")
                )
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    private fun resolveService(rawService: String?): StreamingService {
        return when (rawService?.trim()?.lowercase(Locale.ROOT).orEmpty().ifEmpty { "youtube" }) {
            "youtube" -> ServiceList.YouTube
            "soundcloud" -> ServiceList.SoundCloud
            "bandcamp" -> ServiceList.Bandcamp
            "peertube" -> ServiceList.PeerTube
            "media.ccc.de" -> ServiceList.MediaCCC
            else -> throw IllegalArgumentException(
                "Service non reconnu : '${rawService}'. Services pris en charge : youtube, soundcloud, bandcamp, peertube, media.ccc.de."
            )
        }
    }

    private fun buildCandidates(
        audioStreams: List<AudioStream>,
        videoStreams: List<VideoStream>,
        hlsUrl: String?
    ): List<String> {
        val audioCandidates = audioStreams
            .asSequence()
            .filter { it.isUrl && isHttpUrl(it.content.trim()) }
            .sortedWith(
                compareBy<AudioStream> {
                    when (it.audioTrackType) {
                        null, AudioTrackType.ORIGINAL -> 0
                        else -> 1
                    }
                }.thenBy {
                    when (it.format) {
                        MediaFormat.M4A -> 0
                        MediaFormat.MP3 -> 1
                        MediaFormat.WEBMA -> 2
                        MediaFormat.OPUS -> 3
                        else -> 4
                    }
                }.thenByDescending { it.averageBitrate }
            )
            .map { it.content.trim() }
            .toList()

        val videoCandidates = videoStreams
            .asSequence()
            .filter {
                it.isUrl &&
                    !it.isVideoOnly &&
                    it.deliveryMethod == DeliveryMethod.PROGRESSIVE_HTTP &&
                    isHttpUrl(it.content.trim())
            }
            .sortedBy { resolutionHeight(it.resolution) }
            .map { it.content.trim() }
            .toList()

        val all = (audioCandidates + videoCandidates + listOfNotNull(
            hlsUrl?.trim()?.takeIf { it.isNotEmpty() && isHttpUrl(it) }
        ))
        return all.distinct()
    }

    private fun checkStreamUrl(url: String): Int {
        var connection: HttpURLConnection? = null
        return try {
            connection = URL(url).openConnection() as HttpURLConnection
            connection.requestMethod = "GET"
            connection.connectTimeout = HTTP_TIMEOUT_MS
            connection.readTimeout = HTTP_TIMEOUT_MS
            connection.instanceFollowRedirects = true
            if (!url.contains(".m3u8", ignoreCase = true)) {
                connection.setRequestProperty("Range", "bytes=0-1")
            }
            connection.responseCode
        } finally {
            connection?.disconnect()
        }
    }

    private fun resolutionHeight(resolution: String?): Int {
        return RESOLUTION_REGEX.find(resolution.orEmpty())
            ?.groupValues
            ?.getOrNull(1)
            ?.toIntOrNull()
            ?: Int.MAX_VALUE
    }

    private fun isHttpUrl(value: String): Boolean {
        return value.startsWith("http://", ignoreCase = true) ||
            value.startsWith("https://", ignoreCase = true)
    }

    private fun errorText(error: Throwable): String {
        return error.message?.trim()?.takeIf { it.isNotEmpty() } ?: error.toString()
    }

    private const val HTTP_TIMEOUT_MS = 3_000
    private const val MAX_CANDIDATES = 5
    private val RESOLUTION_REGEX = Regex("(\\d+)")
}

object NewPipeInitializer {
    @Volatile
    private var initialized = false

    @Synchronized
    fun initialize() {
        if (initialized) return
        NewPipe.init(OkHttpDownloader.instance, Localization.DEFAULT)
        initialized = true
    }
}
