package com.errorrepo.mangacloud

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.os.Handler
import android.os.Looper
import android.widget.Toast

/** Opens the MangaCloud settings sheet from any thread, always unwrapping an Activity context. */
object SettingsOpener {
    fun open(
        preferredContext: Context?,
        appContext: Context,
        prefs: PrefsStore,
        bridge: AniyomiBridge,
        onSaved: () -> Unit = {}
    ) {
        val host: Activity? = unwrapActivity(preferredContext) ?: HostApp.currentActivity()
        Handler(Looper.getMainLooper()).post {
            if (host == null || host.isFinishing) {
                Toast.makeText(
                    appContext,
                    "MangaCloud: open CloudStream first, then try again",
                    Toast.LENGTH_SHORT
                ).show()
            } else {
                runCatching { SettingsSheet(host, appContext, prefs, bridge, onSaved).show() }
                    .onFailure {
                        Toast.makeText(appContext, "Settings error: ${it.message}", Toast.LENGTH_LONG).show()
                    }
            }
        }
    }

    private fun unwrapActivity(ctx: Context?): Activity? {
        var current = ctx
        while (current is ContextWrapper) {
            if (current is Activity) return current
            current = current.baseContext
        }
        return current as? Activity
    }
}
