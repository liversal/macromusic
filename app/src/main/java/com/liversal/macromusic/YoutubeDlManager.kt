package com.liversal.macromusic

import android.content.Context
import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLRequest
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

object YoutubeDlManager {
    private val initMutex = Mutex()
    private val updateMutex = Mutex()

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
        rawService: String?
    ): Result<String> {
        return try {
            ensureInitialized(context)

            val youtubeTarget = isYoutubeTarget(title, rawService)
            val clients: List<String?> = if (youtubeTarget) {
                listOf("android", "tv", "web_safari", "ios", null)
            } else {
                listOf(null)
            }
            val failures = mutableListOf<String>()

            for (client in clients) {
                val clientLabel = client ?: if (youtubeTarget) {
                    "default (sans extractor-args)"
                } else {
                    "standard"
                }

                try {
                    val request = YoutubeDLRequest(query).apply {
                        addOption(
                            "-f",
                            "bestaudio[ext=m4a]/bestaudio[protocol=m3u8_native]/bestaudio"
                        )
                        addOption("--no-cache-dir")
                        addOption("--no-playlist")
                        addOption("--no-warnings")
                        addOption("-g")

                        if (client != null) {
                            addOption(
                                "--extractor-args",
                                "youtube:player_client=$client"
                            )
                        }
                    }

                    val response = YoutubeDL.getInstance().execute(request)
                    val directUrl = response.out
                        .orEmpty()
                        .lineSequence()
                        .map { it.trim() }
                        .firstOrNull {
                            it.startsWith("http://", ignoreCase = true) ||
                                it.startsWith("https://", ignoreCase = true)
                        }

                    if (directUrl == null) {
                        val errText = response.err?.trim().orEmpty()
                        val outText = response.out?.trim().orEmpty()
                        val detail = when {
                            errText.isNotEmpty() -> errText
                            outText.isNotEmpty() -> outText
                            else -> "yt-dlp did not return an HTTP audio URL (exit code ${response.exitCode})"
                        }
                        failures += "Client $clientLabel: $detail"
                        continue
                    }

                    val cleanUrl = directUrl.trim()
                    val responseCode = withContext(Dispatchers.IO) {
                        checkStreamUrl(cleanUrl)
                    }

                    if (responseCode in 200..299) {
                        return Result.success(cleanUrl)
                    }

                    failures += "Client $clientLabel: HTTP $responseCode"
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    val detail = e.message?.trim()?.takeIf { it.isNotEmpty() } ?: e.toString()
                    failures += "Client $clientLabel: $detail"
                }
            }

            Result.failure(
                IllegalStateException(
                    "No valid audio URL found. " + failures.joinToString(separator = " | ")
                )
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    private fun isYoutubeTarget(title: String, rawService: String?): Boolean {
        val normalizedTitle = title.trim()
        val isDirectUrl = normalizedTitle.startsWith("http://", ignoreCase = true) ||
            normalizedTitle.startsWith("https://", ignoreCase = true)

        if (isDirectUrl) {
            val host = try {
                URI(normalizedTitle).host?.lowercase(Locale.ROOT)
            } catch (_: Exception) {
                null
            } ?: return false

            return host == "youtube.com" ||
                host.endsWith(".youtube.com") ||
                host == "youtu.be" ||
                host.endsWith(".youtu.be")
        }

        val normalizedService = rawService?.trim()?.lowercase(Locale.ROOT).orEmpty()
        return normalizedService.isEmpty() ||
            normalizedService == "youtube" ||
            normalizedService == "yt"
    }

    private fun checkStreamUrl(url: String): Int {
        var connection: HttpURLConnection? = null
        return try {
            connection = URL(url).openConnection() as HttpURLConnection
            connection.requestMethod = "GET"
            connection.connectTimeout = 5_000
            connection.readTimeout = 5_000
            connection.instanceFollowRedirects = true
            connection.setRequestProperty("Range", "bytes=0-1")
            connection.responseCode
        } finally {
            connection?.disconnect()
        }
    }

    suspend fun updateYtDlp(context: Context): Result<YoutubeDL.UpdateStatus?> {
        return try {
            ensureInitialized(context)
            val status = updateMutex.withLock {
                YoutubeDL.getInstance().updateYoutubeDL(
                    context.applicationContext,
                    YoutubeDL.UpdateChannel.NIGHTLY
                )
            }
            Result.success(status)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.failure(e)
        }
    }
}
