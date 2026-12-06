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
        val priority: Int,
        val bitrate: Double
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

        // Pass 1: one lightweight metadata request using Android VR and iOS clients.
        onProgress("Recherche rapide...")
        val firstVideo = try {
            val response = executeYoutubeJson(
                context = context,
                query = query,
                playerClients = "android_vr,ios"
            )
            parseVideoObject(response.out)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            failures += "Passe 1 (android_vr,ios): ${errorText(e)}"
            null
        }

        if (firstVideo != null) {
            rememberedVideoUrl = resolveVideoPageUrl(firstVideo, originalTitle)
            val candidates = extractStreamCandidates(firstVideo)

            if (candidates.isEmpty()) {
                failures += "Passe 1 (android_vr,ios): aucun format audio exploitable dans le JSON"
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

        // Pass 2: do not repeat a search; retry only with the remembered video URL.
        val fallbackUrl = rememberedVideoUrl
            ?: originalTitle.trim().takeIf { isDirectYoutubeUrl(it) }

        if (fallbackUrl != null) {
            onProgress("Tentative de secours...")
            val secondVideo = try {
                val response = executeYoutubeJson(
                    context = context,
                    query = fallbackUrl,
                    playerClients = "tv,web_safari"
                )
                parseVideoObject(response.out)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                failures += "Passe 2 (tv,web_safari): ${errorText(e)}"
                null
            }

            if (secondVideo != null) {
                val candidates = extractStreamCandidates(secondVideo)
                if (candidates.isEmpty()) {
                    failures += "Passe 2 (tv,web_safari): aucun format audio exploitable dans le JSON"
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
        playerClients: String
    ) = withContext(Dispatchers.IO) {
        val request = newRequest(context, query).apply {
            addOption("--extractor-args", "youtube:player_client=$playerClients")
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
        val candidates = mutableListOf<StreamCandidate>()

        for (index in 0 until formats.length()) {
            val format = formats.optJSONObject(index) ?: continue
            val url = format.optString("url", "").trim()
            if (!isHttpUrl(url)) continue

            val audioCodec = format.optString("acodec", "").trim()
            if (audioCodec.isEmpty() || audioCodec.equals("none", ignoreCase = true)) continue

            val hasVideoCodec = format.has("vcodec") && !format.isNull("vcodec")
            val videoCodec = if (hasVideoCodec) {
                format.optString("vcodec", "").trim()
            } else {
                ""
            }
            val audioOnly = !hasVideoCodec || videoCodec.equals("none", ignoreCase = true)

            val extension = format.optString("ext", "").trim().lowercase(Locale.ROOT)
            val protocol = format.optString("protocol", "").trim().lowercase(Locale.ROOT)
            val isHls = protocol == "m3u8_native" || url.contains(".m3u8", ignoreCase = true)
            val preferredAudioOnly = audioOnly && (extension == "m4a" || isHls)

            val priority = when {
                preferredAudioOnly -> 0
                audioOnly -> 1
                else -> 2
            }
            val bitrate = format.optDouble("abr", 0.0).takeIf { it.isFinite() } ?: 0.0

            candidates += StreamCandidate(
                url = url,
                priority = priority,
                bitrate = bitrate
            )
        }

        return candidates
            .distinctBy { it.url }
            .sortedWith(
                compareBy<StreamCandidate> { it.priority }
                    .thenByDescending { it.bitrate }
            )
            .take(MAX_STREAM_CANDIDATES)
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
                failures += "$passLabel, candidat ${index + 1}: HTTP $responseCode"
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                failures += "$passLabel, candidat ${index + 1}: ${errorText(e)}"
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

    private const val MAX_STREAM_CANDIDATES = 4
}
