package com.errorrepo.mangacloud

import android.content.Context
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.ExtractorLink
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap

class MangaCloudProvider(
    private val appContext: Context,
    private val prefs: PrefsStore,
    private val bridge: AniyomiBridge,
    private val onOpenSettings: (Context) -> Unit
) : MainAPI() {

    private val mangaDex = MangaDexClient(prefs)

    // Chapter lists are cached here so every episode only needs a tiny payload string.
    private val sessionCache = ConcurrentHashMap<String, MangaChapterSession>()

    override var mainUrl = MangaCloudConstants.DEFAULT_MANGADEX_URL
    override var name = MangaCloudConstants.PLUGIN_NAME
    override val hasMainPage = true
    override var lang = "en"
    override val hasQuickSearch = false
    override val supportedTypes = setOf(TvType.Anime, TvType.Others)

    override val mainPage: List<MainPageData>
        get() {
            val enabled = runCatching { prefs.getEnabledSources() }.getOrDefault(emptyList<MangaSourceDescriptor>())
            val showSettings = runCatching { prefs.getReaderConfig().showHomeSettingsCard }.getOrDefault(true)
            val pairs = mutableListOf<Pair<String, String>>()

            if (showSettings) {
                pairs.add(SETTINGS_DATA to "⚙ MangaCloud Settings")
            }

            enabled.forEach { src ->
                if (src.isBuiltIn) {
                    pairs.add("md:popular" to "MangaDex • Popular")
                    pairs.add("md:latest" to "MangaDex • Latest Updates")
                } else {
                    pairs.add("ani:pop:${src.sourceKey}" to "${src.displayName} • Popular")
                    pairs.add("ani:lat:${src.sourceKey}" to "${src.displayName} • Latest")
                }
            }
            if (pairs.none { it.first != SETTINGS_DATA }) {
                pairs.add("md:popular" to "MangaDex • Popular")
                pairs.add("md:latest" to "MangaDex • Latest Updates")
            }
            return mainPageOf(*pairs.toTypedArray())
        }

    override suspend fun getMainPage(
        page: Int,
        request: MainPageRequest
    ): HomePageResponse {
        val data = request.data
        val currentPage = page.coerceAtLeast(1)

        if (data == SETTINGS_DATA) {
            if (currentPage > 1) return newHomePageResponse(emptyList(), hasNext = false)
            val card = newAnimeSearchResponse(
                "Open MangaCloud Settings",
                MangaCloudConstants.SETTINGS_TRIGGER_URL,
                TvType.Anime
            ) {
                this.posterUrl = MangaCloudConstants.SETTINGS_CARD_POSTER
            }
            return newHomePageResponse(
                listOf(HomePageList(request.name, listOf(card), isHorizontalImages = false)),
                hasNext = false
            )
        }

        val items: List<MangaItem> = runCatching {
            when {
                data == "md:popular" -> mangaDex.getPopular(currentPage)
                data == "md:latest" -> mangaDex.getLatest(currentPage)
                data.startsWith("ani:pop:") -> {
                    val src = findSource(data.removePrefix("ani:pop:"))
                    if (src == null) emptyList<MangaItem>() else bridge.getPopular(src, currentPage)
                }
                data.startsWith("ani:lat:") -> {
                    val src = findSource(data.removePrefix("ani:lat:"))
                    if (src == null) emptyList<MangaItem>() else bridge.getLatest(src, currentPage)
                }
                else -> emptyList<MangaItem>()
            }
        }.getOrDefault(emptyList<MangaItem>())

        val searchItems = items.map { it.toSearchResponse() }
        return newHomePageResponse(
            listOf(HomePageList(request.name, searchItems, isHorizontalImages = false)),
            hasNext = searchItems.isNotEmpty()
        )
    }

    override suspend fun search(query: String, page: Int): SearchResponseList {
        val clean = query.trim()
        if (clean.isEmpty() || page > 1) return newSearchResponseList(emptyList(), false)

        val enabled = prefs.getEnabledSources()
        val results = coroutineScope {
            enabled.map { src ->
                async {
                    runCatching {
                        val found = if (src.isBuiltIn) mangaDex.search(clean) else bridge.search(src, clean)
                        found.map {
                            it.copy(title = "[${src.displayName}] ${it.title}").toSearchResponse()
                        }
                    }.getOrDefault(emptyList<SearchResponse>())
                }
            }.awaitAll().flatten()
        }
        return newSearchResponseList(results, false)
    }

    override suspend fun load(url: String): LoadResponse {
        if (url == MangaCloudConstants.SETTINGS_TRIGGER_URL) {
            onOpenSettings(HostApp.currentActivity() ?: appContext)
            val openEp = newEpisode(MangaCloudConstants.SETTINGS_TRIGGER_URL) {
                this.name = "Tap to Open MangaCloud Settings"
                this.season = 1
                this.episode = 1
            }
            return newAnimeLoadResponse("MangaCloud Settings", url, TvType.Anime) {
                this.posterUrl = MangaCloudConstants.SETTINGS_CARD_POSTER
                this.plot = "Manage Aniyomi repositories, download manga providers, select multiple active sources, and configure reader gestures."
                addEpisodes(DubStatus.Subbed, listOf(openEp))
            }
        }

        val (sourceKey, targetUrl) = MangaUrlCodec.decode(url)
        val src = findSource(sourceKey)

        val details = if (sourceKey == MangaCloudConstants.SOURCE_KEY_MANGADEX || src == null) {
            mangaDex.getDetails(targetUrl)
        } else {
            bridge.getDetails(src, targetUrl)
        }

        val sourceName = src?.displayName ?: "MangaDex"
        val chapters = details.chapters
        if (chapters.isEmpty()) {
            error("No chapters found for ${details.title}")
        }

        val effectiveKey = if (src == null) MangaCloudConstants.SOURCE_KEY_MANGADEX else sourceKey
        sessionCache[cacheKey(effectiveKey, targetUrl)] = MangaChapterSession(
            mangaTitle = details.title,
            mangaUrl = targetUrl,
            sourceKey = effectiveKey,
            sourceName = sourceName,
            chapters = chapters,
            currentChapterIndex = 0
        )

        val episodes = chapters.mapIndexed { idx, ch ->
            val payload = JSONObject().apply {
                put("k", effectiveKey)
                put("u", targetUrl)
                put("i", idx)
            }.toString()

            newEpisode(payload) {
                this.name = ch.name
                this.season = 1
                this.episode = ch.chapterNumber?.toInt() ?: (idx + 1)
            }
        }

        return newAnimeLoadResponse(details.title, url, TvType.Anime) {
            this.posterUrl = details.posterUrl
            this.plot = buildString {
                append("Source: $sourceName")
                if (!details.author.isNullOrBlank()) append(" • Author: ${details.author}")
                if (!details.description.isNullOrBlank()) {
                    append("\n\n")
                    append(details.description)
                }
            }
            this.tags = details.genres.takeIf { it.isNotEmpty() }
            addEpisodes(DubStatus.Subbed, episodes)
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        if (data == MangaCloudConstants.SETTINGS_TRIGGER_URL) {
            onOpenSettings(HostApp.currentActivity() ?: appContext)
            return true
        }

        val session = resolveSession(data) ?: error("Could not restore manga chapter session")
        val pages = resolvePages(session)
        if (pages.isEmpty()) {
            error("Could not load manga chapter pages")
        }

        val host = HostApp.currentActivity()
            ?: error("MangaCloud reader needs CloudStream in the foreground")

        withContext(Dispatchers.Main) {
            MangaReaderPlayer.open(
                hostContext = host,
                initialSession = session,
                initialPages = pages,
                prefs = prefs,
                pageLoader = { nextSession -> resolvePages(nextSession) }
            )
        }
        return true
    }

    private suspend fun resolveSession(data: String): MangaChapterSession? {
        val obj = runCatching { JSONObject(data) }.getOrNull() ?: return null
        val key = obj.optString("k")
        val mangaUrl = obj.optString("u")
        val index = obj.optInt("i", 0)
        if (key.isBlank() || mangaUrl.isBlank()) return null

        val cached = sessionCache[cacheKey(key, mangaUrl)]
        val base = cached ?: run {
            val src = findSource(key)
            val details = if (key == MangaCloudConstants.SOURCE_KEY_MANGADEX || src == null) {
                mangaDex.getDetails(mangaUrl)
            } else {
                bridge.getDetails(src, mangaUrl)
            }
            MangaChapterSession(
                mangaTitle = details.title,
                mangaUrl = mangaUrl,
                sourceKey = key,
                sourceName = src?.displayName ?: "MangaDex",
                chapters = details.chapters,
                currentChapterIndex = 0
            ).also { sessionCache[cacheKey(key, mangaUrl)] = it }
        }
        if (base.chapters.isEmpty()) return null
        return base.copy(currentChapterIndex = index.coerceIn(0, base.chapters.lastIndex))
    }

    private suspend fun resolvePages(session: MangaChapterSession): List<MangaPageItem> {
        val chapter = session.chapters.getOrNull(session.currentChapterIndex) ?: return emptyList()
        if (session.sourceKey == MangaCloudConstants.SOURCE_KEY_MANGADEX) {
            return mangaDex.getChapterPages(chapter.url)
        }
        val src = findSource(session.sourceKey) ?: return emptyList()
        return bridge.getPages(src, chapter.url)
    }

    private fun cacheKey(sourceKey: String, mangaUrl: String) = "$sourceKey|$mangaUrl"

    private fun findSource(sourceKey: String): MangaSourceDescriptor? =
        prefs.getAllKnownSources().firstOrNull { it.sourceKey == sourceKey }

    private fun MangaItem.toSearchResponse(): SearchResponse {
        val encoded = MangaUrlCodec.encode(sourceKey, url)
        val poster = this.posterUrl
        return newAnimeSearchResponse(title, encoded, TvType.Anime) {
            this.posterUrl = poster
        }
    }

    companion object {
        private const val SETTINGS_DATA = "mc:settings"
    }
}
