package com.liversal.macromusic

import android.app.Activity
import android.os.Bundle

class AudioExtractionActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        IntentDispatcher.dispatch(this, intent)
        finish()
    }
}
