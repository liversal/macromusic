package com.liversal.macromusic

import android.content.Context
import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLRequest
import kotlinx.coroutines.CancellationException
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

    suspend fun extractAudioUrl(context: Context, query: String): Result<String> {
        return try {
            ensureInitialized(context)

            val request = YoutubeDLRequest(query).apply {
                addOption("-f", "bestaudio[ext=m4a]/bestaudio")
                addOption("-g")
                addOption("--no-playlist")
                addOption("--no-warnings")
            }

            val response = YoutubeDL.getInstance().execute(request)
            val directUrl = response.out
                .orEmpty()
                .lineSequence()
                .map { it.trim() }
                .firstOrNull { it.isNotEmpty() && it.startsWith("http", ignoreCase = true) }

            if (directUrl != null) {
                Result.success(directUrl)
            } else {
                val errText = response.err?.trim().orEmpty()
                val outText = response.out?.trim().orEmpty()
                val message = when {
                    errText.isNotEmpty() -> errText
                    outText.isNotEmpty() -> outText
                    else -> "yt-dlp did not return an HTTP audio URL (exit code ${response.exitCode})"
                }
                Result.failure(IllegalStateException(message))
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    suspend fun updateYtDlp(context: Context): Result<YoutubeDL.UpdateStatus?> {
        return try {
            ensureInitialized(context)
            val status = updateMutex.withLock {
                YoutubeDL.getInstance().updateYoutubeDL(
                    context.applicationContext,
                    YoutubeDL.UpdateChannel.STABLE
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
