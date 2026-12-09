// Use an integer for version numbers
version = 1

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
