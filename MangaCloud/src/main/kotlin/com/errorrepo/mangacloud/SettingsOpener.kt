package com.errorrepo.mangacloud

import android.app.Activity
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.widget.Toast

/** Opens the MangaCloud settings sheet from any thread, always with an Activity context. */
object SettingsOpener {
    fun open(
        preferredContext: Context?,
        appContext: Context,
        prefs: PrefsStore,
        bridge: AniyomiBridge
    ) {
        val host: Activity? = (preferredContext as? Activity) ?: HostApp.currentActivity()
        Handler(Looper.getMainLooper()).post {
            if (host == null || host.isFinishing) {
                Toast.makeText(
                    appContext,
                    "MangaCloud: open CloudStream first, then try again",
                    Toast.LENGTH_SHORT
                ).show()
            } else {
                runCatching { SettingsSheet(host, appContext, prefs, bridge).show() }
                    .onFailure {
                        Toast.makeText(appContext, "Settings error: ${it.message}", Toast.LENGTH_LONG).show()
                    }
            }
        }
    }
}
