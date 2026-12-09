// Use an integer for version numbers
version = 2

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

    // This plugin uses Android UI (Dialog / WebView / DexClassLoader), so it is NOT cross platform
    isCrossPlatform = false
}

// kotlinx.coroutines is provided by the CloudStream app at runtime, so compile against it only.
// (Root build.gradle.kts does not apply the plugin via `plugins {}`, so use add() instead of accessors.)
dependencies {
    add("compileOnly", "org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
}
