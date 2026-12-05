package com.liversal.macromusic

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

class AudioExtractionReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        IntentDispatcher.dispatch(context, intent)
    }
}
