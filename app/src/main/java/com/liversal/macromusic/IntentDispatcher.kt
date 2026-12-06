package com.liversal.macromusic

import android.content.Context
import android.content.Intent
import androidx.core.content.ContextCompat

object IntentDispatcher {
    fun dispatch(context: Context, incomingIntent: Intent?) {
        val action = incomingIntent?.action ?: return
        if (!MacroMusicContract.isExtractAction(action)) return

        val title = incomingIntent.getStringExtra(MacroMusicContract.EXTRA_TITLE)?.trim()
        if (title.isNullOrEmpty()) {
            MacroMusicContract.sendExtractionResult(
                context = context,
                result = MacroMusicContract.RESULT_FAIL,
                link = "",
                error = MacroMusicContract.ERROR_MISSING_TITLE
            )
            return
        }

        val serviceIntent = Intent(context, AudioExtractionService::class.java).apply {
            this.action = MacroMusicContract.ACTION_EXTRACT_AUDIO
            putExtra(MacroMusicContract.EXTRA_TITLE, title)
            incomingIntent.getStringExtra(MacroMusicContract.EXTRA_SERVICE)?.let {
                putExtra(MacroMusicContract.EXTRA_SERVICE, it)
            }
            incomingIntent.getStringExtra(MacroMusicContract.EXTRA_PLAYER)?.let {
                putExtra(MacroMusicContract.EXTRA_PLAYER, it)
            }
        }

        try {
            ContextCompat.startForegroundService(context, serviceIntent)
        } catch (e: Exception) {
            val errorMsg = e.message?.trim()?.takeIf { it.isNotEmpty() } ?: e.toString()
            MacroMusicContract.sendExtractionResult(
                context = context,
                result = MacroMusicContract.RESULT_FAIL,
                link = "",
                error = errorMsg
            )
        }
    }
}
