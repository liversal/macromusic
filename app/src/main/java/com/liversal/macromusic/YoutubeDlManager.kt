package com.liversal.macromusic

import android.content.Context
import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLRequest
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

object YoutubeDlManager {
    private val initMutex = Mutex()
    private val operationMutex = Mutex()

    @Volatile
    private var initialized: Boolean = false

    private data class StreamCandidate(
        val url: String,
        val formatId: String,
        val group: Int,
        val bitrate: Double,
        val height: Int,
        val totalBitrate: Double
    )

    suspend fun ensureInitialized(context: Context) {
        if (initialized) return
        initMutex.withLock {
            if (!initialized) {
                YoutubeDL.getInstance().init(context.applicationContext)
                initialized = true
            }
        }
    }

    suspend fun extractAudioUrl(
        context: Context,
        query: String,
        title: String,
        rawService: String?,
        onProgress: (String) -> Unit = {}
    ): Result<String> {
        return try {
            ensureInitialized(context)
            operationMutex.withLock {
                if (isYoutubeTarget(title, rawService)) {
                    extractYoutubeAudioUrl(
                        context = context,
                        query = query,
                        originalTitle = title,
                        onProgress = onProgress
                    )
                } else {
                    extractStandardAudioUrl(
                        context = context,
                        query = query,
                        onProgress = onProgress
                    )
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    private suspend fun extractYoutubeAudioUrl(
        context: Context,
        query: String,
        originalTitle: String,
        onProgress: (String) -> Unit
    ): Result<String> {
        val failures = mutableListOf<String>()
        var rememberedVideoUrl: String? = null

        // Pass 1: let yt-dlp choose its default YouTube client.
        onProgress("Recherche rapide...")
        val firstVideo = try {
            val response = executeYoutubeJson(
                context = context,
                query = query,
                extractorArgs = null
            )
            parseVideoObject(response.out)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            failures += "Passe 1 (clients par défaut): ${errorText(e)}"
            null
        }

        if (firstVideo != null) {
            rememberedVideoUrl = resolveVideoPageUrl(firstVideo, originalTitle)
            val candidates = extractStreamCandidates(firstVideo)

            if (candidates.isEmpty()) {
                failures += "Passe 1 (clients par défaut): aucun format audio exploitable dans le JSON"
            } else {
                val validUrl = validateCandidates(
                    candidates = candidates,
                    passLabel = "Passe 1",
                    onProgress = onProgress,
                    failures = failures
                )
                if (validUrl != null) {
                    return Result.success(validUrl)
                }
            }
        }

        // Pass 2: retry the remembered direct video URL, without repeating title search.
        val fallbackUrl = rememberedVideoUrl
            ?: originalTitle.trim().takeIf { isDirectYoutubeUrl(it) }

        if (fallbackUrl != null) {
            onProgress("Tentative de secours...")
            val secondVideo = try {
                val response = executeYoutubeJson(
                    context = context,
                    query = fallbackUrl,
                    extractorArgs = "youtube:player_client=web_embedded,android_vr,android"
                )
                parseVideoObject(response.out)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                failures += "Passe 2 (web_embedded,android_vr,android): ${errorText(e)}"
                null
            }

            if (secondVideo != null) {
                val candidates = extractStreamCandidates(secondVideo)
                if (candidates.isEmpty()) {
                    failures += "Passe 2 (web_embedded,android_vr,android): aucun format audio exploitable dans le JSON"
                } else {
                    val validUrl = validateCandidates(
                        candidates = candidates,
                        passLabel = "Passe 2",
                        onProgress = onProgress,
                        failures = failures
                    )
                    if (validUrl != null) {
                        return Result.success(validUrl)
                    }
                }
            }
        } else {
            failures += "Passe 2 ignorée : yt-dlp n'a fourni aucune URL directe de vidéo après la recherche"
        }

        return Result.failure(
            IllegalStateException(
                "Aucun flux audio valide trouvé. " + failures.joinToString(separator = " | ")
            )
        )
    }

    private suspend fun executeYoutubeJson(
        context: Context,
        query: String,
        extractorArgs: String?
    ) = withContext(Dispatchers.IO) {
        val request = newRequest(context, query).apply {
            if (!extractorArgs.isNullOrBlank()) {
                addOption("--extractor-args", extractorArgs)
            }
            addOption("-J")
        }
        YoutubeDL.getInstance().execute(request)
    }

    private fun parseVideoObject(output: String): JSONObject {
        val jsonStart = output.indexOf('{')
        val jsonEnd = output.lastIndexOf('}')
        if (jsonStart < 0 || jsonEnd < jsonStart) {
            throw IllegalStateException("yt-dlp n'a renvoyé aucun objet JSON")
        }

        val root = JSONObject(output.substring(jsonStart, jsonEnd + 1))
        val entries: JSONArray? = root.optJSONArray("entries")
        if (entries != null && entries.length() > 0) {
            return entries.optJSONObject(0)
                ?: throw IllegalStateException("La première entrée JSON n'est pas une vidéo")
        }
        return root
    }

    private fun resolveVideoPageUrl(video: JSONObject, originalTitle: String): String? {
        val webpageUrl = video.optString("webpage_url", "").trim()
        if (isHttpUrl(webpageUrl)) return webpageUrl

        val videoId = video.optString("id", "").trim()
        if (videoId.isNotEmpty()) {
            return "https://www.youtube.com/watch?v=$videoId"
        }

        return originalTitle.trim().takeIf { isDirectYoutubeUrl(it) }
    }

    private fun extractStreamCandidates(video: JSONObject): List<StreamCandidate> {
        val formats = video.optJSONArray("formats") ?: return emptyList()
        val group1 = mutableListOf<StreamCandidate>()
        val group2 = mutableListOf<StreamCandidate>()
        val group3 = mutableListOf<StreamCandidate>()

        for (index in 0 until formats.length()) {
            val format = formats.optJSONObject(index) ?: continue
            val url = format.optString("url", "").trim()
            if (!isHttpUrl(url)) continue

            val audioCodec = format.optString("acodec", "").trim()
            if (audioCodec.isEmpty() || audioCodec.equals("none", ignoreCase = true)) continue

            val videoCodec = if (format.has("vcodec") && !format.isNull("vcodec")) {
                format.optString("vcodec", "").trim()
            } else {
                ""
            }
            val audioOnly = videoCodec.isEmpty() ||
                videoCodec.equals("none", ignoreCase = true)

            val extension = format.optString("ext", "").trim().lowercase(Locale.ROOT)
            val protocol = format.optString("protocol", "").trim().lowercase(Locale.ROOT)
            val isHls = protocol == "m3u8_native" || url.contains(".m3u8", ignoreCase = true)
            val formatId = format.optString("format_id", "").trim().ifEmpty { "unknown" }
            val audioBitrate = format.optDouble("abr", 0.0)
                .takeIf { it.isFinite() && it >= 0.0 } ?: 0.0
            val totalBitrate = format.optDouble("tbr", Double.MAX_VALUE)
                .takeIf { it.isFinite() && it >= 0.0 } ?: Double.MAX_VALUE
            val height = format.optInt("height", Int.MAX_VALUE)
                .takeIf { it > 0 } ?: Int.MAX_VALUE

            when {
                audioOnly && (extension == "m4a" || isHls) -> {
                    group1 += StreamCandidate(
                        url = url,
                        formatId = formatId,
                        group = 1,
                        bitrate = audioBitrate,
                        height = height,
                        totalBitrate = totalBitrate
                    )
                }

                audioOnly -> {
                    group2 += StreamCandidate(
                        url = url,
                        formatId = formatId,
                        group = 2,
                        bitrate = audioBitrate,
                        height = height,
                        totalBitrate = totalBitrate
                    )
                }

                protocol == "https" || protocol == "http" || protocol == "m3u8_native" -> {
                    group3 += StreamCandidate(
                        url = url,
                        formatId = formatId,
                        group = 3,
                        bitrate = audioBitrate,
                        height = height,
                        totalBitrate = totalBitrate
                    )
                }
            }
        }

        val sortedGroups = listOf(
            group1.distinctBy { it.url }.sortedByDescending { it.bitrate },
            group2.distinctBy { it.url }.sortedByDescending { it.bitrate },
            group3.distinctBy { it.url }.sortedWith(
                compareBy<StreamCandidate> { it.height }
                    .thenBy { it.totalBitrate }
            )
        )

        // Select up to two unique URLs per group, deduplicating across groups.
        val selected = mutableListOf<StreamCandidate>()
        val selectedUrls = mutableSetOf<String>()
        for (groupCandidates in sortedGroups) {
            var groupCount = 0
            for (candidate in groupCandidates) {
                if (candidate.url in selectedUrls) continue
                selected += candidate
                selectedUrls += candidate.url
                groupCount += 1
                if (groupCount >= MAX_CANDIDATES_PER_GROUP) break
            }
        }
        return selected.take(MAX_TOTAL_CANDIDATES)
    }

    private suspend fun validateCandidates(
        candidates: List<StreamCandidate>,
        passLabel: String,
        onProgress: (String) -> Unit,
        failures: MutableList<String>
    ): String? {
        for ((index, candidate) in candidates.withIndex()) {
            onProgress("Validation du lien audio... (${index + 1}/${candidates.size})")
            try {
                val responseCode = withContext(Dispatchers.IO) {
                    checkStreamUrl(candidate.url)
                }
                if (responseCode in 200..299) {
                    return candidate.url.trim()
                }
                failures += "$passLabel ${candidate.formatId}: HTTP $responseCode"
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                failures += "$passLabel ${candidate.formatId}: ${errorText(e)}"
            }
        }
        return null
    }

    private suspend fun extractStandardAudioUrl(
        context: Context,
        query: String,
        onProgress: (String) -> Unit
    ): Result<String> {
        return try {
            onProgress("Extraction audio...")
            val request = newRequest(context, query).apply {
                addOption(
                    "-f",
                    "bestaudio[ext=m4a]/bestaudio[protocol=m3u8_native]/bestaudio"
                )
                addOption("-g")
            }

            val response = withContext(Dispatchers.IO) {
                YoutubeDL.getInstance().execute(request)
            }
            val directUrl = response.out
                .lineSequence()
                .map { it.trim() }
                .firstOrNull { isHttpUrl(it) }
                ?: throw IllegalStateException(
                    response.err.trim().ifEmpty {
                        "yt-dlp n'a renvoyé aucune URL audio HTTP (code ${response.exitCode})"
                    }
                )

            onProgress("Validation du lien audio...")
            val cleanUrl = directUrl.trim()
            val responseCode = withContext(Dispatchers.IO) {
                checkStreamUrl(cleanUrl)
            }
            if (responseCode in 200..299) {
                Result.success(cleanUrl)
            } else {
                Result.failure(IllegalStateException("Validation HTTP du flux audio : $responseCode"))
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    private fun newRequest(context: Context, query: String): YoutubeDLRequest {
        val cacheDir = getYtDlpCacheDirectory(context)
        return YoutubeDLRequest(query).apply {
            addOption("-4")
            addOption("--socket-timeout", "8")
            // youtubedl-android adds --no-cache-dir unless --cache-dir is explicitly set.
            addOption("--cache-dir", cacheDir.absolutePath)
            addOption("--no-playlist")
            addOption("--no-warnings")
        }
    }

    private fun getYtDlpCacheDirectory(context: Context): File {
        val directory = File(context.cacheDir, "ytdlp-cache")
        if (!directory.exists() && !directory.mkdirs()) {
            throw IOException("Impossible de créer le cache yt-dlp : ${directory.absolutePath}")
        }
        return directory
    }

    private fun isYoutubeTarget(title: String, rawService: String?): Boolean {
        val normalizedTitle = title.trim()
        if (isDirectYoutubeUrl(normalizedTitle)) return true

        val isDirectUrl = normalizedTitle.startsWith("http://", ignoreCase = true) ||
            normalizedTitle.startsWith("https://", ignoreCase = true)
        if (isDirectUrl) return false

        val normalizedService = rawService?.trim()?.lowercase(Locale.ROOT).orEmpty()
        return normalizedService.isEmpty() ||
            normalizedService == "youtube" ||
            normalizedService == "yt"
    }

    private fun isDirectYoutubeUrl(value: String): Boolean {
        if (!isHttpUrl(value)) return false
        val host = try {
            URI(value).host?.lowercase(Locale.ROOT)
        } catch (_: Exception) {
            null
        } ?: return false

        return host == "youtube.com" ||
            host.endsWith(".youtube.com") ||
            host == "youtu.be"
    }

    private fun isHttpUrl(value: String): Boolean {
        return value.startsWith("http://", ignoreCase = true) ||
            value.startsWith("https://", ignoreCase = true)
    }

    private fun checkStreamUrl(url: String): Int {
        var connection: HttpURLConnection? = null
        return try {
            connection = URL(url).openConnection() as HttpURLConnection
            connection.requestMethod = "GET"
            connection.connectTimeout = 3_000
            connection.readTimeout = 3_000
            connection.instanceFollowRedirects = true
            if (!url.contains(".m3u8", ignoreCase = true)) {
                connection.setRequestProperty("Range", "bytes=0-1")
            }
            connection.responseCode
        } finally {
            connection?.disconnect()
        }
    }

    suspend fun updateYtDlp(
        context: Context,
        onProgress: (String) -> Unit = {}
    ): Result<YoutubeDL.UpdateStatus?> {
        return try {
            ensureInitialized(context)
            operationMutex.withLock {
                onProgress("Mise à jour yt-dlp (NIGHTLY)...")
                val status = YoutubeDL.getInstance().updateYoutubeDL(
                    context.applicationContext,
                    YoutubeDL.UpdateChannel.NIGHTLY
                )

                onProgress("Nettoyage du cache yt-dlp...")
                val cacheDir = File(context.cacheDir, "ytdlp-cache")
                if (cacheDir.exists() && !cacheDir.deleteRecursively()) {
                    throw IOException("Impossible de nettoyer le cache yt-dlp : ${cacheDir.absolutePath}")
                }

                Result.success(status)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    private fun errorText(error: Throwable): String {
        return error.message?.trim()?.takeIf { it.isNotEmpty() } ?: error.toString()
    }

    private const val MAX_CANDIDATES_PER_GROUP = 2
    private const val MAX_TOTAL_CANDIDATES = 6
}
