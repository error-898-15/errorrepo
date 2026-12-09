// Use an integer for version numbers
version = 4

cloudstream {
    description = "Aniyomi manga repository support, built-in MangaDex, multi-source browsing and an advanced gesture manga reader."
    authors = listOf("error-898-15")

    /**
     * Status int as one of the following:
     * 0: Down
     * 1: Ok
     * 2: Slow
     * 3: Beta-only
     */
    status = 1

    tvTypes = listOf("Anime", "Others")

    language = "en"

    iconUrl = "https://raw.githubusercontent.com/error-898-15/errorrepo/main/assets/logo.png"

    // This plugin uses Android UI (Dialog / WebView / DexClassLoader / Plugin.openSettings), so it is NOT cross platform
    isCrossPlatform = false
}

// Exclude the cross-platform `library` artifact for MangaCloud only so it compiles cleanly
// against the full CloudStream Android app stubs (which include `Plugin`, `openSettings`, and `MainActivity`).
configurations.configureEach {
    exclude(mapOf("group" to "com.github.recloudstream.cloudstream", "module" to "library"))
}

// Root build.gradle.kts does not apply plugins via `plugins {}`, so use add() instead of generated accessors.
dependencies {
    add("cloudstream", "com.lagradost:cloudstream3:pre-release")
    add("compileOnly", "org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
}
