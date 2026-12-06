package com.liversal.macromusic

import android.content.Context
import android.content.Intent

object MacroMusicContract {
    const val ACTION_EXTRACT_AUDIO = "EXTRACT_AUDIO"
    const val ACTION_EXTRACT_AUDIO_QUALIFIED = "com.liversal.macromusic.EXTRACT_AUDIO"

    const val ACTION_AUDIO_EXTRACTION_RESULT = "AUDIO_EXTRACTION_RESULT"

    const val EXTRA_TITLE = "title"
    const val EXTRA_SERVICE = "service"
    const val EXTRA_PLAYER = "player"

    const val EXTRA_RESULT = "result"
    const val EXTRA_LINK = "link"
    const val EXTRA_ERROR = "error"

    const val RESULT_SUCCESS = "success"
    const val RESULT_FAIL = "fail"

    const val ERROR_MISSING_TITLE = "Missing required extra: title"

    fun isExtractAction(action: String?): Boolean {
        return action == ACTION_EXTRACT_AUDIO || action == ACTION_EXTRACT_AUDIO_QUALIFIED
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
}
