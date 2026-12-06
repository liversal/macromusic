package com.liversal.macromusic

import org.schabi.newpipe.extractor.MediaFormat
import org.schabi.newpipe.extractor.NewPipe
import org.schabi.newpipe.extractor.ServiceList
import org.schabi.newpipe.extractor.StreamingService
import org.schabi.newpipe.extractor.localization.ContentCountry
import org.schabi.newpipe.extractor.localization.Localization
import org.schabi.newpipe.extractor.search.SearchInfo
import org.schabi.newpipe.extractor.stream.AudioStream
import org.schabi.newpipe.extractor.stream.AudioTrackType
import org.schabi.newpipe.extractor.stream.DeliveryMethod
import org.schabi.newpipe.extractor.stream.StreamInfo
import org.schabi.newpipe.extractor.stream.StreamInfoItem
import org.schabi.newpipe.extractor.stream.StreamType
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

            val diagnostics = mutableListOf<String>()

            if (isHttpUrl(cleanTitle)) {
                val streamingService = NewPipe.getServiceByUrl(cleanTitle)
                onProgress("Extraction du flux audio...")
                val streamInfo = StreamInfo.getInfo(streamingService, cleanTitle)
                val validUrl = validateStreamInfo(
                    streamInfo = streamInfo,
                    resultNumber = null,
                    resultCount = null,
                    diagnostics = diagnostics,
                    onProgress = onProgress
                )

                if (validUrl != null) {
                    return@withContext Result.success(validUrl)
                }

                return@withContext Result.failure(
                    IllegalStateException(
                        "Aucun flux valide pour l'URL directe. " +
                            diagnostics.joinToString(" | ")
                    )
                )
            }

            val streamingService = resolveService(rawService)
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
            val candidates = searchInfo.relatedItems
                .orEmpty()
                .filterIsInstance<StreamInfoItem>()
                .filter {
                    it.streamType != StreamType.LIVE_STREAM &&
                        it.streamType != StreamType.AUDIO_LIVE_STREAM
                }
                .take(MAX_SEARCH_RESULTS)

            if (candidates.isEmpty()) {
                throw IllegalStateException(
                    "Aucun résultat audio/vidéo exploitable trouvé pour « $cleanTitle » " +
                        "sur ${streamingService.serviceInfo.name}."
                )
            }

            for ((index, item) in candidates.withIndex()) {
                val resultNumber = index + 1
                onProgress("Extraction (résultat $resultNumber/${candidates.size})...")

                try {
                    val streamInfo = StreamInfo.getInfo(streamingService, item.url)
                    val validUrl = validateStreamInfo(
                        streamInfo = streamInfo,
                        resultNumber = resultNumber,
                        resultCount = candidates.size,
                        diagnostics = diagnostics,
                        onProgress = onProgress
                    )

                    if (validUrl != null) {
                        return@withContext Result.success(validUrl)
                    }

                    if (diagnostics.none { it.startsWith("Résultat $resultNumber:") }) {
                        diagnostics += "Résultat $resultNumber (${shortText(item.name)}): aucun lien HTTP valide"
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    diagnostics += "Résultat $resultNumber (${shortText(item.name)}): ${shortError(e)}"
                }
            }

            Result.failure(
                IllegalStateException(
                    "Aucun des ${candidates.size} premiers résultats n'a fourni de flux audio valide. " +
                        diagnostics.joinToString(" | ")
                )
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    private suspend fun validateStreamInfo(
        streamInfo: StreamInfo,
        resultNumber: Int?,
        resultCount: Int?,
        diagnostics: MutableList<String>,
        onProgress: (String) -> Unit
    ): String? {
        val candidates = buildCandidates(
            audioStreams = streamInfo.audioStreams,
            videoStreams = streamInfo.videoStreams,
            hlsUrl = streamInfo.hlsUrl
        ).take(MAX_CANDIDATES)

        if (candidates.isEmpty()) {
            val prefix = resultNumber?.let { "Résultat $it: " }.orEmpty()
            diagnostics += prefix + "aucun flux HTTP direct exploitable"
            return null
        }

        for ((index, candidate) in candidates.withIndex()) {
            val progress = if (resultNumber != null && resultCount != null) {
                "Validation du lien (résultat $resultNumber/$resultCount, candidat ${index + 1}/${candidates.size})..."
            } else {
                "Validation du lien (candidat ${index + 1}/${candidates.size})..."
            }
            onProgress(progress)

            try {
                val responseCode = checkStreamUrl(candidate)
                if (responseCode in 200..299) {
                    return candidate
                }

                val prefix = resultNumber?.let { "Résultat $it: " }.orEmpty()
                diagnostics += prefix + "candidat ${index + 1}: HTTP $responseCode"
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val prefix = resultNumber?.let { "Résultat $it: " }.orEmpty()
                diagnostics += prefix + "candidat ${index + 1}: ${shortError(e)}"
            }
        }

        return null
    }

    private fun resolveService(rawService: String?): StreamingService {
        return when (rawService?.trim()?.lowercase(Locale.ROOT).orEmpty().ifEmpty { "youtube" }) {
            "youtube" -> ServiceList.YouTube
            "soundcloud" -> ServiceList.SoundCloud
            "bandcamp" -> ServiceList.Bandcamp
            "peertube" -> ServiceList.PeerTube
            "media.ccc.de" -> ServiceList.MediaCCC
            else -> throw IllegalArgumentException(
                "Service non reconnu : '$rawService'. Services pris en charge : youtube, soundcloud, bandcamp, peertube, media.ccc.de."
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

        val all = audioCandidates + videoCandidates + listOfNotNull(
            hlsUrl?.trim()?.takeIf { it.isNotEmpty() && isHttpUrl(it) }
        )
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

    private fun shortError(error: Throwable): String {
        val message = error.message
            ?.lineSequence()
            ?.firstOrNull()
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?: error.javaClass.simpleName
        return message.take(MAX_ERROR_LENGTH)
    }

    private fun shortText(value: String?): String {
        return value?.trim()?.takeIf { it.isNotEmpty() }?.take(MAX_ITEM_NAME_LENGTH)
            ?: "titre inconnu"
    }

    private const val HTTP_TIMEOUT_MS = 3_000
    private const val MAX_CANDIDATES = 5
    private const val MAX_SEARCH_RESULTS = 5
    private const val MAX_ERROR_LENGTH = 180
    private const val MAX_ITEM_NAME_LENGTH = 70
    private val RESOLUTION_REGEX = Regex("(\\d+)")
}

object NewPipeInitializer {
    @Volatile
    private var initialized = false

    @Synchronized
    fun initialize() {
        if (initialized) return

        val locale = java.util.Locale.getDefault()
        val localization = Localization.fromLocale(locale)
        val countryCode = locale.country.takeIf { it.length == 2 } ?: "US"

        NewPipe.init(
            OkHttpDownloader.instance,
            localization,
            ContentCountry(countryCode)
        )
        initialized = true
    }
}
