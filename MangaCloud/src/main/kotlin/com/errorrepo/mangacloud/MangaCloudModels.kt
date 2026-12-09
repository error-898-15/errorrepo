package com.errorrepo.mangacloud

import android.content.Context
import android.content.SharedPreferences
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLDecoder

object MangaCloudConstants {
    const val PLUGIN_NAME = "MangaCloud"
    const val GITHUB_REPO_URL = "https://github.com/error-898-15/errorrepo"
    const val DEVELOPER_NAME = "error-898-15"
    const val REPO_LABEL = "errorrepo"
    const val SOURCE_KEY_MANGADEX = "builtin:mangadex"
    const val DEFAULT_MANGADEX_URL = "https://mangadex.org"
    const val KEIYOUSHI_REPO_URL =
        "https://raw.githubusercontent.com/keiyoushi/extensions/repo/index.json"
}

enum class ReaderLayoutMode(val label: String, val key: String) {
    WEBTOON("Webtoon (Vertical)", "webtoon"),
    PAGED_LTR("Paged (Left to Right)", "ltr"),
    PAGED_RTL("Paged (Right to Left)", "rtl"),
    DOUBLE_SPREAD("Double Spread", "spread");

    companion object {
        fun fromKey(key: String?): ReaderLayoutMode =
            values().firstOrNull { it.key == key } ?: WEBTOON
    }
}

enum class ReaderFitMode(val label: String, val key: String) {
    FIT_WIDTH("Fit Width", "width"),
    FIT_HEIGHT("Fit Height", "height"),
    ORIGINAL("Original Size", "original");

    companion object {
        fun fromKey(key: String?): ReaderFitMode =
            values().firstOrNull { it.key == key } ?: FIT_WIDTH
    }
}

enum class TapZonePreset(val label: String, val key: String) {
    STANDARD("Standard (L:Prev / R:Next)", "standard"),
    MANGA_RTL("Manga RTL (L:Next / R:Prev)", "manga_rtl"),
    L_SHAPED("L-Shaped (Top/Right:Next)", "l_shaped"),
    DISABLED("Tap Zones Off", "off");

    companion object {
        fun fromKey(key: String?): TapZonePreset =
            values().firstOrNull { it.key == key } ?: STANDARD
    }
}

data class RepoEntry(
    val id: String,
    val name: String,
    val indexUrl: String,
    val lastSyncedAt: Long = 0L,
    val extensionCount: Int = 0
) {
    fun baseUrl(): String {
        val trimmed = indexUrl.trimEnd('/')
        return when {
            trimmed.endsWith("/index.min.json", ignoreCase = true) ->
                trimmed.dropLast("/index.min.json".length)
            trimmed.endsWith("/index.json", ignoreCase = true) ->
                trimmed.dropLast("/index.json".length)
            else -> trimmed
        }
    }

    fun toJson(): JSONObject = JSONObject().apply {
        put("id", id)
        put("name", name)
        put("indexUrl", indexUrl)
        put("lastSyncedAt", lastSyncedAt)
        put("extensionCount", extensionCount)
    }

    companion object {
        fun fromJson(obj: JSONObject): RepoEntry = RepoEntry(
            id = obj.optString("id"),
            name = obj.optString("name", "Aniyomi Repo"),
            indexUrl = obj.optString("indexUrl"),
            lastSyncedAt = obj.optLong("lastSyncedAt", 0L),
            extensionCount = obj.optInt("extensionCount", 0)
        )
    }
}

data class RepoSourceMeta(
    val name: String,
    val lang: String,
    val id: String,
    val baseUrl: String
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("name", name)
        put("lang", lang)
        put("id", id)
        put("baseUrl", baseUrl)
    }

    companion object {
        fun fromJson(obj: JSONObject): RepoSourceMeta {
            val langVal = obj.optString("lang")
                .ifBlank { obj.optString("language") }
                .ifBlank { "en" }
            val urlVal = obj.optString("baseUrl")
                .ifBlank { obj.optString("homeUrl") }
                .ifBlank { obj.optString("url") }
            return RepoSourceMeta(
                name = obj.optString("name"),
                lang = langVal,
                id = obj.optString("id"),
                baseUrl = urlVal
            )
        }
    }
}

data class RepoExtensionItem(
    val name: String,
    val pkg: String,
    val apk: String,
    val lang: String,
    val code: Int,
    val version: String,
    val nsfw: Int,
    val repoBaseUrl: String,
    val sources: List<RepoSourceMeta>,
    val directApkUrl: String = "",
    val directIconUrl: String = ""
) {
    val apkUrl: String
        get() = when {
            directApkUrl.startsWith("http://") || directApkUrl.startsWith("https://") -> directApkUrl
            apk.startsWith("http://") || apk.startsWith("https://") -> apk
            else -> "${repoBaseUrl.trimEnd('/')}/apk/$apk"
        }

    val iconUrl: String
        get() = when {
            directIconUrl.startsWith("http://") || directIconUrl.startsWith("https://") -> directIconUrl
            else -> "${repoBaseUrl.trimEnd('/')}/icon/$pkg.png"
        }

    val displayName: String
        get() = name.removePrefix("Tachiyomi: ").removePrefix("Aniyomi: ").trim()
}

data class CatalogLoadResult(
    val items: List<RepoExtensionItem>,
    val skippedAnimeCount: Int = 0
)

data class InstalledExtension(
    val pkg: String,
    val name: String,
    val lang: String,
    val version: String,
    val versionCode: Int,
    val apkPath: String,
    val extensionClass: String,
    val sources: List<RepoSourceMeta>
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("pkg", pkg)
        put("name", name)
        put("lang", lang)
        put("version", version)
        put("versionCode", versionCode)
        put("apkPath", apkPath)
        put("extensionClass", extensionClass)
        put("sources", JSONArray().apply { sources.forEach { put(it.toJson()) } })
    }

    companion object {
        fun fromJson(obj: JSONObject): InstalledExtension {
            val arr = obj.optJSONArray("sources") ?: JSONArray()
            val list = buildList {
                for (i in 0 until arr.length()) {
                    val sObj = arr.optJSONObject(i) ?: continue
                    add(RepoSourceMeta.fromJson(sObj))
                }
            }
            return InstalledExtension(
                pkg = obj.optString("pkg"),
                name = obj.optString("name"),
                lang = obj.optString("lang", "en"),
                version = obj.optString("version", "1.0"),
                versionCode = obj.optInt("versionCode", 1),
                apkPath = obj.optString("apkPath"),
                extensionClass = obj.optString("extensionClass"),
                sources = list
            )
        }
    }
}

data class MangaSourceDescriptor(
    val sourceKey: String,
    val displayName: String,
    val lang: String,
    val baseUrl: String,
    val isBuiltIn: Boolean
)

data class MangaItem(
    val title: String,
    val url: String,
    val posterUrl: String?,
    val sourceKey: String,
    val sourceName: String,
    val posterHeaders: Map<String, String>? = null
)

data class MangaChapter(
    val name: String,
    val url: String,
    val chapterNumber: Float? = null,
    val dateUpload: Long = 0L
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("name", name)
        put("url", url)
        put("chapterNumber", chapterNumber?.toDouble() ?: -1.0)
        put("dateUpload", dateUpload)
    }

    companion object {
        fun fromJson(obj: JSONObject): MangaChapter {
            val num = obj.optDouble("chapterNumber", -1.0)
            return MangaChapter(
                name = obj.optString("name", "Chapter"),
                url = obj.optString("url"),
                chapterNumber = if (num < 0) null else num.toFloat(),
                dateUpload = obj.optLong("dateUpload", 0L)
            )
        }
    }
}

data class MangaDetails(
    val title: String,
    val url: String,
    val posterUrl: String?,
    val description: String?,
    val author: String?,
    val status: String?,
    val genres: List<String>,
    val chapters: List<MangaChapter>,
    val posterHeaders: Map<String, String>? = null
)

data class MangaPageItem(
    val index: Int,
    val imageUrl: String,
    val headers: Map<String, String> = emptyMap()
)

data class MangaChapterSession(
    val mangaTitle: String,
    val mangaUrl: String,
    val sourceKey: String,
    val sourceName: String,
    val chapters: List<MangaChapter>,
    val currentChapterIndex: Int
) {
    fun toJsonString(): String = JSONObject().apply {
        put("mangaTitle", mangaTitle)
        put("mangaUrl", mangaUrl)
        put("sourceKey", sourceKey)
        put("sourceName", sourceName)
        put("currentChapterIndex", currentChapterIndex)
        put("chapters", JSONArray().apply { chapters.forEach { put(it.toJson()) } })
    }.toString()

    companion object {
        fun fromJsonString(raw: String): MangaChapterSession {
            val obj = JSONObject(raw)
            val arr = obj.optJSONArray("chapters") ?: JSONArray()
            val list = buildList {
                for (i in 0 until arr.length()) {
                    val chObj = arr.optJSONObject(i) ?: continue
                    add(MangaChapter.fromJson(chObj))
                }
            }
            return MangaChapterSession(
                mangaTitle = obj.optString("mangaTitle", "Manga"),
                mangaUrl = obj.optString("mangaUrl"),
                sourceKey = obj.optString("sourceKey", MangaCloudConstants.SOURCE_KEY_MANGADEX),
                sourceName = obj.optString("sourceName", "MangaDex"),
                chapters = list,
                currentChapterIndex = obj.optInt("currentChapterIndex", 0)
            )
        }
    }
}

data class ReaderConfig(
    val layoutMode: ReaderLayoutMode = ReaderLayoutMode.WEBTOON,
    val fitMode: ReaderFitMode = ReaderFitMode.FIT_WIDTH,
    val tapZonePreset: TapZonePreset = TapZonePreset.STANDARD,
    val volumeKeysEnabled: Boolean = true,
    val dataSaverEnabled: Boolean = false,
    val mangadexLang: String = "en",
    val includeNsfw: Boolean = false,
    val eyeCareWarmth: Boolean = false,
    val invertColors: Boolean = false,
    val brightness: Float = -1f
)

object MangaUrlCodec {
    private const val LEGACY_PREFIX = "mangacloud://item"

    /**
     * Encodes sourceKey + targetUrl as a JSON object string.
     * CloudStream's MainAPI.fixUrl() explicitly leaves JSON strings (`{"..."}`) untouched.
     */
    fun encode(sourceKey: String, targetUrl: String): String {
        return JSONObject().apply {
            put("k", sourceKey)
            put("u", targetUrl)
        }.toString()
    }

    fun decode(encoded: String): Pair<String, String> {
        val trimmed = encoded.trim()

        // 1. JSON format: {"k":"...","u":"..."} (tolerates any accidental prefix before '{')
        val jsonStart = trimmed.indexOf('{')
        if (jsonStart >= 0 && trimmed.endsWith("}")) {
            val parsed = runCatching { JSONObject(trimmed.substring(jsonStart)) }.getOrNull()
            if (parsed != null && parsed.has("u")) {
                val key = parsed.optString("k").ifBlank { MangaCloudConstants.SOURCE_KEY_MANGADEX }
                val url = parsed.optString("u").ifBlank { trimmed }
                return key to url
            }
        }

        // 2. Legacy format: mangacloud://item?k=...&u=... (even if prefixed with https://mangadex.org/)
        val legacyIdx = trimmed.indexOf(LEGACY_PREFIX)
        if (legacyIdx >= 0) {
            val legacyPart = trimmed.substring(legacyIdx)
            val query = legacyPart.substringAfter("?", "")
            var key = MangaCloudConstants.SOURCE_KEY_MANGADEX
            var url = trimmed
            query.split("&").forEach { part ->
                val idx = part.indexOf('=')
                if (idx > 0) {
                    val pName = part.substring(0, idx)
                    val pVal = runCatching {
                        URLDecoder.decode(part.substring(idx + 1), "UTF-8")
                    }.getOrDefault(part.substring(idx + 1))
                    if (pName == "k") key = pVal
                    if (pName == "u") url = pVal
                }
            }
            return key to url
        }

        // 3. Raw URL fallback (e.g. https://mangadex.org/title/<uuid>)
        return MangaCloudConstants.SOURCE_KEY_MANGADEX to trimmed
    }
}

class PrefsStore(context: Context) {
    private val prefs: SharedPreferences =
        context.getSharedPreferences("mangacloud_prefs_v1", Context.MODE_PRIVATE)

    companion object {
        private const val KEY_REPOS = "repos_json"
        private const val KEY_INSTALLED_EXTS = "installed_exts_json"
        private const val KEY_ENABLED_SOURCES = "enabled_sources_json"
        private const val KEY_READER_LAYOUT = "reader_layout"
        private const val KEY_READER_FIT = "reader_fit"
        private const val KEY_TAP_ZONE = "tap_zone"
        private const val KEY_VOLUME_KEYS = "volume_keys"
        private const val KEY_DATA_SAVER = "data_saver"
        private const val KEY_MD_LANG = "md_lang"
        private const val KEY_NSFW = "include_nsfw"
        private const val KEY_WARMTH = "eye_care_warmth"
        private const val KEY_INVERT = "invert_colors"
        private const val KEY_BRIGHTNESS = "reader_brightness"
        private const val KEY_REPO_CATALOG_CACHE = "repo_catalog_cache_"
    }

    fun getRepos(): List<RepoEntry> {
        val raw = prefs.getString(KEY_REPOS, null) ?: return emptyList()
        return runCatching {
            val arr = JSONArray(raw)
            buildList {
                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i) ?: continue
                    add(RepoEntry.fromJson(obj))
                }
            }
        }.getOrDefault(emptyList())
    }

    fun saveRepos(repos: List<RepoEntry>) {
        val arr = JSONArray().apply { repos.forEach { put(it.toJson()) } }
        prefs.edit().putString(KEY_REPOS, arr.toString()).apply()
    }

    fun removeLegacyCachedRepoIndex(repoId: String) {
        prefs.edit().remove("$KEY_REPO_CATALOG_CACHE$repoId").apply()
    }

    fun getInstalledExtensions(): List<InstalledExtension> {
        val raw = prefs.getString(KEY_INSTALLED_EXTS, null) ?: return emptyList()
        return runCatching {
            val arr = JSONArray(raw)
            buildList {
                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i) ?: continue
                    add(InstalledExtension.fromJson(obj))
                }
            }
        }.getOrDefault(emptyList())
    }

    fun saveInstalledExtensions(list: List<InstalledExtension>) {
        val arr = JSONArray().apply { list.forEach { put(it.toJson()) } }
        prefs.edit().putString(KEY_INSTALLED_EXTS, arr.toString()).apply()
    }

    fun getEnabledSourceKeys(): Set<String> {
        val raw = prefs.getString(KEY_ENABLED_SOURCES, null)
            ?: return setOf(MangaCloudConstants.SOURCE_KEY_MANGADEX)
        return runCatching {
            val arr = JSONArray(raw)
            buildSet {
                for (i in 0 until arr.length()) {
                    add(arr.getString(i))
                }
            }
        }.getOrDefault(setOf(MangaCloudConstants.SOURCE_KEY_MANGADEX))
    }

    fun saveEnabledSourceKeys(keys: Set<String>) {
        val arr = JSONArray().apply { keys.forEach { put(it) } }
        prefs.edit().putString(KEY_ENABLED_SOURCES, arr.toString()).apply()
    }

    fun getAllKnownSources(): List<MangaSourceDescriptor> {
        val list = mutableListOf(
            MangaSourceDescriptor(
                sourceKey = MangaCloudConstants.SOURCE_KEY_MANGADEX,
                displayName = "MangaDex (Built-in)",
                lang = getReaderConfig().mangadexLang,
                baseUrl = MangaCloudConstants.DEFAULT_MANGADEX_URL,
                isBuiltIn = true
            )
        )
        getInstalledExtensions().forEach { ext ->
            if (ext.sources.isNotEmpty()) {
                ext.sources.forEach { src ->
                    list.add(
                        MangaSourceDescriptor(
                            sourceKey = "aniyomi:${ext.pkg}:${src.id.ifBlank { src.name }}",
                            displayName = src.name.ifBlank { ext.name },
                            lang = src.lang.ifBlank { ext.lang },
                            baseUrl = src.baseUrl,
                            isBuiltIn = false
                        )
                    )
                }
            } else {
                list.add(
                    MangaSourceDescriptor(
                        sourceKey = "aniyomi:${ext.pkg}:default",
                        displayName = ext.name,
                        lang = ext.lang,
                        baseUrl = "",
                        isBuiltIn = false
                    )
                )
            }
        }
        return list
    }

    fun getEnabledSources(): List<MangaSourceDescriptor> {
        val enabled = getEnabledSourceKeys()
        val all = getAllKnownSources()
        val matched = all.filter { enabled.contains(it.sourceKey) }
        return matched.ifEmpty { listOf(all.first()) }
    }

    fun getReaderConfig(): ReaderConfig = ReaderConfig(
        layoutMode = ReaderLayoutMode.fromKey(prefs.getString(KEY_READER_LAYOUT, null)),
        fitMode = ReaderFitMode.fromKey(prefs.getString(KEY_READER_FIT, null)),
        tapZonePreset = TapZonePreset.fromKey(prefs.getString(KEY_TAP_ZONE, null)),
        volumeKeysEnabled = prefs.getBoolean(KEY_VOLUME_KEYS, true),
        dataSaverEnabled = prefs.getBoolean(KEY_DATA_SAVER, false),
        mangadexLang = prefs.getString(KEY_MD_LANG, "en") ?: "en",
        includeNsfw = prefs.getBoolean(KEY_NSFW, false),
        eyeCareWarmth = prefs.getBoolean(KEY_WARMTH, false),
        invertColors = prefs.getBoolean(KEY_INVERT, false),
        brightness = prefs.getFloat(KEY_BRIGHTNESS, -1f)
    )

    fun saveReaderConfig(cfg: ReaderConfig) {
        prefs.edit()
            .putString(KEY_READER_LAYOUT, cfg.layoutMode.key)
            .putString(KEY_READER_FIT, cfg.fitMode.key)
            .putString(KEY_TAP_ZONE, cfg.tapZonePreset.key)
            .putBoolean(KEY_VOLUME_KEYS, cfg.volumeKeysEnabled)
            .putBoolean(KEY_DATA_SAVER, cfg.dataSaverEnabled)
            .putString(KEY_MD_LANG, cfg.mangadexLang)
            .putBoolean(KEY_NSFW, cfg.includeNsfw)
            .putBoolean(KEY_WARMTH, cfg.eyeCareWarmth)
            .putBoolean(KEY_INVERT, cfg.invertColors)
            .putFloat(KEY_BRIGHTNESS, cfg.brightness)
            .apply()
    }
}
