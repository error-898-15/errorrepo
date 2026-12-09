package com.errorrepo.mangacloud

import android.content.Context
import com.lagradost.cloudstream3.MainActivity
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin

@CloudstreamPlugin
class MangaCloudPlugin : Plugin() {
    override fun load(context: Context) {
        val appContext = context.applicationContext ?: context
        val prefs = PrefsStore(appContext)
        val aniyomiBridge = AniyomiBridge(appContext, prefs)

        // Exposes the native CloudStream plugin settings (sliders) button in Extensions
        this.openSettings = { ctx: Context ->
            SettingsOpener.open(
                preferredContext = ctx,
                appContext = appContext,
                prefs = prefs,
                bridge = aniyomiBridge,
                onSaved = {
                    runCatching { MainActivity.reloadHomeEvent.invoke(true) }
                }
            )
        }

        registerMainAPI(
            MangaCloudProvider(
                appContext = appContext,
                prefs = prefs,
                bridge = aniyomiBridge
            )
        )

        // Pre-warm installed Aniyomi extensions in background
        runCatching { aniyomiBridge.preloadInstalledExtensionsAsync() }
    }
}
