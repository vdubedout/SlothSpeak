package com.slothspeak

import android.app.Application
import com.slothspeak.data.PiperTtsModelManager
import com.slothspeak.data.db.SlothSpeakDatabase
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

class SlothSpeakApplication : Application() {

    lateinit var database: SlothSpeakDatabase
        private set

    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun onCreate() {
        super.onCreate()
        database = SlothSpeakDatabase.getInstance(this)
        // Warm the installed-Piper-voice cache off the main thread: it walks the
        // downloaded voice directories (~400 files), and ApiKeyManager answers
        // isTtsConfigured() for the Piper provider on the main thread.
        appScope.launch {
            PiperTtsModelManager(this@SlothSpeakApplication).installedVoices()
        }
    }
}
