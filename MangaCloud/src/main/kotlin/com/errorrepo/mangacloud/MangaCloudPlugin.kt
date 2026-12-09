package com.errorrepo.mangacloud

import android.content.Context
import com.lagradost.cloudstream3.plugins.BasePlugin
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin

@CloudstreamPlugin
class MangaCloudPlugin : BasePlugin() {
    override fun load() {
        val appContext = HostApp.appContext()
            ?: error("MangaCloud: could not obtain Android application context")

        val prefs = PrefsStore(appContext)
        val aniyomiBridge = AniyomiBridge(appContext, prefs)

        val openSettings: (Context) -> Unit = { ctx ->
            SettingsOpener.open(ctx, appContext, prefs, aniyomiBridge)
        }

        // CloudStream shows a settings (sliders) button for plugins that expose `openSettings`.
        // BasePlugin may or may not declare it depending on the library version, so set it via reflection.
        runCatching {
            val setter = this.javaClass.methods.firstOrNull {
                it.name == "setOpenSettings" && it.parameterTypes.size == 1
            }
            setter?.invoke(this, openSettings)
        }

        registerMainAPI(
            MangaCloudProvider(
                appContext = appContext,
                prefs = prefs,
                bridge = aniyomiBridge,
                onOpenSettings = openSettings
            )
        )

        // Pre-warm installed Aniyomi extensions in background
        runCatching { aniyomiBridge.preloadInstalledExtensionsAsync() }
    }
}
