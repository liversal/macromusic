package com.liversal.macromusic

import android.content.Context
import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLRequest
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import java.net.URLEncoder
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

object YoutubeDlManager {
    private val initMutex = Mutex()
    private val operationMutex = Mutex()

    @Volatile
    private var initialized: Boolean = false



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

        // Resolve a title to a direct watch URL without invoking yt-dlp's JS deciphering.
        val trimmedTitle = originalTitle.trim()
        val isTitleSearch = !trimmedTitle.startsWith("http://", ignoreCase = true) &&
            !trimmedTitle.startsWith("https://", ignoreCase = true)

        val extractionTarget = if (isTitleSearch) {
            onProgress("Recherche du titre...")
            val directUrl = try {
                searchYoutubeVideoUrl(trimmedTitle)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                failures += "Recherche native: ${errorText(e)}"
                null
            }

            if (directUrl != null) {
                directUrl
            } else {
                failures += "Recherche native: aucun ID vidéo trouvé; utilisation de ytsearch1 en repli"
                query
            }
        } else {
            trimmedTitle
        }

        // Pass 1: fast clients, skipping webpage/config retrieval.
        onProgress("Extraction rapide...")
        val firstUrls = try {
            executeYoutubeGet(
                context = context,
                target = extractionTarget,
                extractorArgs = "youtube:player_client=android_vr,web_embedded;player_skip=webpage,configs"
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            failures += "Passe 1 (android_vr,web_embedded): ${errorText(e)}"
            emptyList()
        }

        if (firstUrls.isEmpty()) {
            failures += "Passe 1 (android_vr,web_embedded): aucune URL HTTP retournée par yt-dlp"
        } else {
            val validUrl = validateYoutubeUrls(
                urls = firstUrls,
                passLabel = "Passe 1",
                onProgress = onProgress,
                failures = failures
            )
            if (validUrl != null) return Result.success(validUrl)
        }

        // Pass 2: yt-dlp default client selection, against the same URL/search target.
        onProgress("Extraction de secours...")
        val secondUrls = try {
            executeYoutubeGet(
                context = context,
                target = extractionTarget,
                extractorArgs = null
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            failures += "Passe 2 (clients par défaut): ${errorText(e)}"
            emptyList()
        }

        if (secondUrls.isEmpty()) {
            failures += "Passe 2 (clients par défaut): aucune URL HTTP retournée par yt-dlp"
        } else {
            val validUrl = validateYoutubeUrls(
                urls = secondUrls,
                passLabel = "Passe 2",
                onProgress = onProgress,
                failures = failures
            )
            if (validUrl != null) return Result.success(validUrl)
        }

        return Result.failure(
            IllegalStateException(
                "Aucun flux audio YouTube valide. " + failures.joinToString(separator = " | ")
            )
        )
    }

    private suspend fun searchYoutubeVideoUrl(title: String): String? = withContext(Dispatchers.IO) {
        var connection: HttpURLConnection? = null
        try {
            val encodedTitle = URLEncoder.encode(title, "UTF-8")
            val searchUrl = URL(
                "https://www.youtube.com/results?search_query=$encodedTitle&sp=EgIQAQ%3D%3D"
            )
            connection = searchUrl.openConnection() as HttpURLConnection
            connection.requestMethod = "GET"
            connection.connectTimeout = YOUTUBE_SEARCH_TIMEOUT_MS
            connection.readTimeout = YOUTUBE_SEARCH_TIMEOUT_MS
            connection.instanceFollowRedirects = true
            connection.setRequestProperty("User-Agent", BROWSER_USER_AGENT)
            connection.setRequestProperty("Accept", "text/html")

            if (connection.responseCode !in 200..299) {
                return@withContext null
            }

            val html = connection.inputStream.bufferedReader(Charsets.UTF_8).use { reader ->
                buildString {
                    val buffer = CharArray(8192)
                    var totalRead = 0
                    while (totalRead < MAX_SEARCH_HTML_CHARS) {
                        val count = reader.read(
                            buffer,
                            0,
                            minOf(buffer.size, MAX_SEARCH_HTML_CHARS - totalRead)
                        )
                        if (count <= 0) break
                        append(buffer, 0, count)
                        totalRead += count
                        if (VIDEO_ID_REGEX.containsMatchIn(this)) break
                    }
                }
            }

            val videoId = VIDEO_ID_REGEX.find(html)?.groupValues?.getOrNull(1)
            videoId?.let { "https://www.youtube.com/watch?v=$it" }
        } finally {
            connection?.disconnect()
        }
    }

    private suspend fun executeYoutubeGet(
        context: Context,
        target: String,
        extractorArgs: String?
    ): List<String> = withContext(Dispatchers.IO) {
        val request = newRequest(context, target).apply {
            addOption(
                "-f",
                "bestaudio[ext=m4a]/bestaudio,18/worst[acodec!=none][vcodec!=none]"
            )
            addOption("-g")
            if (!extractorArgs.isNullOrBlank()) {
                addOption("--extractor-args", extractorArgs)
            }
        }

        val response = YoutubeDL.getInstance().execute(request)
        response.out
            .lineSequence()
            .map { it.trim() }
            .filter { isHttpUrl(it) }
            .distinct()
            .toList()
    }

    private suspend fun validateYoutubeUrls(
        urls: List<String>,
        passLabel: String,
        onProgress: (String) -> Unit,
        failures: MutableList<String>
    ): String? {
        for ((index, url) in urls.withIndex()) {
            onProgress("Vérification du flux... (${index + 1}/${urls.size})")
            try {
                val responseCode = withContext(Dispatchers.IO) {
                    checkStreamUrl(url)
                }
                if (responseCode in 200..299) {
                    return url.trim()
                }
                failures += "$passLabel candidat ${index + 1}: HTTP $responseCode"
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                failures += "$passLabel candidat ${index + 1}: ${errorText(e)}"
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

    private const val YOUTUBE_SEARCH_TIMEOUT_MS = 4_000
    private const val MAX_SEARCH_HTML_CHARS = 2 * 1024 * 1024
    private const val BROWSER_USER_AGENT =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
    private val VIDEO_ID_REGEX = Regex("\\"videoId\\":\\"([a-zA-Z0-9_-]{11})\\"")
}
