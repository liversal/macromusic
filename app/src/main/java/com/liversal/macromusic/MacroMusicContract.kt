package com.liversal.macromusic

import android.content.Context
import android.content.Intent
import java.util.Locale

object MacroMusicContract {
    const val ACTION_EXTRACT_AUDIO = "EXTRACT_AUDIO"
    const val ACTION_EXTRACT_AUDIO_QUALIFIED = "com.liversal.macromusic.EXTRACT_AUDIO"
    const val ACTION_UPDATE_YTDLP = "com.liversal.macromusic.UPDATE_YTDLP"

    const val ACTION_AUDIO_EXTRACTION_RESULT = "AUDIO_EXTRACTION_RESULT"
    const val ACTION_UPDATE_YTDLP_RESULT = "com.liversal.macromusic.UPDATE_YTDLP_RESULT"

    const val EXTRA_TITLE = "title"
    const val EXTRA_SERVICE = "service"
    const val EXTRA_PLAYER = "player"

    const val EXTRA_RESULT = "result"
    const val EXTRA_LINK = "link"
    const val EXTRA_ERROR = "error"
    const val EXTRA_UPDATE_STATUS = "status"

    const val RESULT_SUCCESS = "success"
    const val RESULT_FAIL = "fail"

    const val ERROR_MISSING_TITLE = "Missing required extra: title"

    private val YT_DLP_SEARCH_PREFIX_REGEX = Regex("^[a-z0-9]+search(?:date)?(\\d+)?$")

    fun isExtractAction(action: String?): Boolean {
        return action == ACTION_EXTRACT_AUDIO || action == ACTION_EXTRACT_AUDIO_QUALIFIED
    }

    fun isUpdateAction(action: String?): Boolean {
        return action == ACTION_UPDATE_YTDLP
    }

    fun resolveQuery(title: String, rawService: String?): Result<String> {
        val trimmedTitle = title.trim()
        if (trimmedTitle.isEmpty()) {
            return Result.failure(IllegalArgumentException(ERROR_MISSING_TITLE))
        }

        if (trimmedTitle.startsWith("http://", ignoreCase = true) ||
            trimmedTitle.startsWith("https://", ignoreCase = true)
        ) {
            return Result.success(trimmedTitle)
        }

        val normalizedService = rawService?.trim()?.lowercase(Locale.ROOT).orEmpty()
        val query = when (normalizedService) {
            "", "youtube", "yt" -> "ytsearch1:$trimmedTitle"
            "soundcloud", "sc" -> "scsearch1:$trimmedTitle"
            "bilibili", "bili" -> "bilisearch1:$trimmedTitle"
            "nicovideo", "nico" -> "nicosearch1:$trimmedTitle"
            else -> {
                val cleanedPrefix = normalizedService.removeSuffix(":")
                val match = YT_DLP_SEARCH_PREFIX_REGEX.matchEntire(cleanedPrefix)
                if (match != null) {
                    val hasCount = match.groupValues[1].isNotEmpty()
                    if (hasCount) {
                        "$cleanedPrefix:$trimmedTitle"
                    } else {
                        "${cleanedPrefix}1:$trimmedTitle"
                    }
                } else {
                    return Result.failure(
                        IllegalArgumentException(
                            "Unsupported service: '$rawService'. Supported services: youtube, soundcloud, bilibili, nicovideo, or a valid yt-dlp search prefix."
                        )
                    )
                }
            }
        }

        return Result.success(query)
    }

    fun sendExtractionResult(
        context: Context,
        result: String,
        link: String,
        error: String
    ) {
        val broadcast = Intent(ACTION_AUDIO_EXTRACTION_RESULT).apply {
            addFlags(Intent.FLAG_INCLUDE_STOPPED_PACKAGES)
            putExtra(EXTRA_RESULT, result)
            putExtra(EXTRA_LINK, link)
            putExtra(EXTRA_ERROR, error)
        }
        context.applicationContext.sendBroadcast(broadcast)
    }

    fun sendUpdateResult(
        context: Context,
        result: String,
        status: String,
        error: String
    ) {
        val broadcast = Intent(ACTION_UPDATE_YTDLP_RESULT).apply {
            addFlags(Intent.FLAG_INCLUDE_STOPPED_PACKAGES)
            putExtra(EXTRA_RESULT, result)
            putExtra(EXTRA_UPDATE_STATUS, status)
            putExtra(EXTRA_ERROR, error)
        }
        context.applicationContext.sendBroadcast(broadcast)
    }
}
