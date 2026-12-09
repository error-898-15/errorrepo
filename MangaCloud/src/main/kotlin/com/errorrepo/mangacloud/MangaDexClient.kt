package com.errorrepo.mangacloud

import android.net.Uri
import com.lagradost.cloudstream3.app
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Request
import org.json.JSONObject

class MangaDexClient(private val prefs: PrefsStore) {

    companion object {
        private const val API_BASE = "https://api.mangadex.org"
        private const val UPLOADS_BASE = "https://uploads.mangadex.org"
        const val MD_USER_AGENT =
            "MangaCloud/1.0 (https://github.com/error-898-15/errorrepo)"

        // Overrides CloudStream's default browser User-Agent so uploads.mangadex.org
        // serves cover images directly instead of redirecting to the bot challenge page.
        val COVER_HEADERS: Map<String, String> = mapOf(
            "User-Agent" to MD_USER_AGENT
        )

        private val UUID_REGEX = Regex(
            "[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}"
        )
    }

    private suspend fun httpGetJson(url: String): JSONObject = withContext(Dispatchers.IO) {
        val req = Request.Builder()
            .url(url)
            .header("Accept", "application/json")
            .header("User-Agent", MD_USER_AGENT)
            .build()
        app.baseClient.newCall(req).execute().use { resp ->
            val body = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) {
                error("MangaDex HTTP ${resp.code}: ${body.take(160)}")
            }
            JSONObject(body)
        }
    }

    private fun buildMangaQueryUrl(
        limit: Int,
        offset: Int,
        orderField: String,
        query: String? = null
    ): String {
        val builder = Uri.parse("$API_BASE/manga").buildUpon()
            .appendQueryParameter("limit", limit.toString())
            .appendQueryParameter("offset", offset.toString())
            .appendQueryParameter("includes[]", "cover_art")
            .appendQueryParameter("contentRating[]", "safe")
            .appendQueryParameter("contentRating[]", "suggestive")

        if (prefs.getReaderConfig().includeNsfw) {
            builder.appendQueryParameter("contentRating[]", "erotica")
            builder.appendQueryParameter("contentRating[]", "pornographic")
        }

        if (!query.isNullOrBlank()) {
            builder.appendQueryParameter("title", query.trim())
            builder.appendQueryParameter("order[relevance]", "desc")
        } else {
            builder.appendQueryParameter("order[$orderField]", "desc")
            builder.appendQueryParameter("hasAvailableChapters", "true")
        }
        return builder.build().toString()
    }

    suspend fun getPopular(page: Int): List<MangaItem> {
        val offset = (page - 1).coerceAtLeast(0) * 24
        val url = buildMangaQueryUrl(limit = 24, offset = offset, orderField = "followedCount")
        return fetchMangaList(url)
    }

    suspend fun getLatest(page: Int): List<MangaItem> {
        val offset = (page - 1).coerceAtLeast(0) * 24
        val url = buildMangaQueryUrl(limit = 24, offset = offset, orderField = "latestUploadedChapter")
        return fetchMangaList(url)
    }

    suspend fun search(query: String): List<MangaItem> {
        val url = buildMangaQueryUrl(limit = 24, offset = 0, orderField = "relevance", query = query)
        return fetchMangaList(url)
    }

    private suspend fun fetchMangaList(url: String): List<MangaItem> {
        val root = httpGetJson(url)
        val data = root.optJSONArray("data") ?: return emptyList()

        return buildList {
            for (i in 0 until data.length()) {
                val item = data.getJSONObject(i)
                val id = item.optString("id")
                if (id.isBlank()) continue
                val attrs = item.optJSONObject("attributes") ?: continue
                val title = extractLocalizedTitle(attrs)
                val coverFile = extractCoverFileName(item)
                val poster = coverFile?.let { "$UPLOADS_BASE/covers/$id/$it.256.jpg" }
                add(
                    MangaItem(
                        title = title,
                        url = "https://mangadex.org/title/$id",
                        posterUrl = poster,
                        sourceKey = MangaCloudConstants.SOURCE_KEY_MANGADEX,
                        sourceName = "MangaDex",
                        posterHeaders = COVER_HEADERS
                    )
                )
            }
        }
    }

    suspend fun getDetails(mangaUrl: String): MangaDetails {
        val mangaId = extractMangaId(mangaUrl)
        val metaUrl = Uri.parse("$API_BASE/manga/$mangaId").buildUpon()
            .appendQueryParameter("includes[]", "cover_art")
            .appendQueryParameter("includes[]", "author")
            .appendQueryParameter("includes[]", "artist")
            .build()
            .toString()

        val data = httpGetJson(metaUrl).getJSONObject("data")
        val attrs = data.getJSONObject("attributes")
        val title = extractLocalizedTitle(attrs)
        val descObj = attrs.optJSONObject("description")
        val description = descObj?.optString("en")?.takeIf { it.isNotBlank() }
            ?: descObj?.keys()?.asSequence()?.firstOrNull()?.let { descObj.optString(it) }

        val coverFile = extractCoverFileName(data)
        val posterUrl = coverFile?.let { "$UPLOADS_BASE/covers/$mangaId/$it.512.jpg" }

        val genres = buildList {
            val tags = attrs.optJSONArray("tags")
            if (tags != null) {
                for (i in 0 until tags.length()) {
                    val tagName = tags.getJSONObject(i)
                        .optJSONObject("attributes")
                        ?.optJSONObject("name")
                        ?.optString("en")
                    if (!tagName.isNullOrBlank()) add(tagName)
                }
            }
        }

        val author = extractRelationshipName(data, "author")
            ?: extractRelationshipName(data, "artist")
        val status = attrs.optString("status", "")

        val chapters = fetchAllChapters(mangaId)
        return MangaDetails(
            title = title,
            url = "https://mangadex.org/title/$mangaId",
            posterUrl = posterUrl,
            description = description,
            author = author,
            status = status,
            genres = genres,
            chapters = chapters,
            posterHeaders = COVER_HEADERS
        )
    }

    private suspend fun fetchAllChapters(mangaId: String): List<MangaChapter> {
        val cfg = prefs.getReaderConfig()
        val lang = cfg.mangadexLang
        val collected = mutableListOf<MangaChapter>()
        var offset = 0
        val limit = 100
        var total = Int.MAX_VALUE

        while (offset < total && offset < 5000) {
            val builder = Uri.parse("$API_BASE/manga/$mangaId/feed").buildUpon()
                .appendQueryParameter("limit", limit.toString())
                .appendQueryParameter("offset", offset.toString())
                .appendQueryParameter("order[volume]", "asc")
                .appendQueryParameter("order[chapter]", "asc")
                .appendQueryParameter("includes[]", "scanlation_group")
                .appendQueryParameter("contentRating[]", "safe")
                .appendQueryParameter("contentRating[]", "suggestive")

            if (cfg.includeNsfw) {
                builder.appendQueryParameter("contentRating[]", "erotica")
                builder.appendQueryParameter("contentRating[]", "pornographic")
            }
            if (lang != "all" && lang.isNotBlank()) {
                builder.appendQueryParameter("translatedLanguage[]", lang)
            }

            val json = httpGetJson(builder.build().toString())
            total = json.optInt("total", 0)
            val arr = json.optJSONArray("data") ?: break
            if (arr.length() == 0) break

            for (i in 0 until arr.length()) {
                val ch = arr.getJSONObject(i)
                val chId = ch.optString("id")
                val attrs = ch.optJSONObject("attributes") ?: continue
                val externalUrl = attrs.optString("externalUrl", "")
                val pagesCount = attrs.optInt("pages", 0)
                if (externalUrl.isNotBlank() && pagesCount == 0) continue

                val vol = attrs.optString("volume", "")
                val chNumStr = attrs.optString("chapter", "")
                val chTitle = attrs.optString("title", "")
                val label = buildString {
                    if (vol.isNotBlank()) append("Vol.$vol ")
                    if (chNumStr.isNotBlank()) append("Ch.$chNumStr") else append("Oneshot")
                    if (chTitle.isNotBlank()) append(" — $chTitle")
                }.trim()

                collected.add(
                    MangaChapter(
                        name = label,
                        url = "mangadex://chapter/$chId",
                        chapterNumber = chNumStr.toFloatOrNull()
                    )
                )
            }
            offset += limit
        }
        return collected
    }

    suspend fun getChapterPages(chapterUrl: String): List<MangaPageItem> {
        val chapterId = chapterUrl.removePrefix("mangadex://chapter/").substringAfterLast("/")
        val root = httpGetJson("$API_BASE/at-home/server/$chapterId")
        val baseUrl = root.optString("baseUrl")
        val chapterObj = root.getJSONObject("chapter")
        val hash = chapterObj.optString("hash")
        val useSaver = prefs.getReaderConfig().dataSaverEnabled
        val arrayKey = if (useSaver) "dataSaver" else "data"
        val qualityPath = if (useSaver) "data-saver" else "data"
        val pagesArr = chapterObj.optJSONArray(arrayKey)
            ?: chapterObj.optJSONArray("data")
            ?: return emptyList()

        // MangaDex @Home CDN nodes prefer clean User-Agent without Referer spoofing
        val headers = mapOf("User-Agent" to MD_USER_AGENT)
        return buildList {
            for (i in 0 until pagesArr.length()) {
                val fileName = pagesArr.getString(i)
                add(
                    MangaPageItem(
                        index = i,
                        imageUrl = "$baseUrl/$qualityPath/$hash/$fileName",
                        headers = headers
                    )
                )
            }
        }
    }

    private fun extractMangaId(url: String): String {
        val clean = url.substringBefore("?").substringBefore("#").trimEnd('/')
        if (clean.contains("/title/")) {
            val fromTitle = clean.substringAfter("/title/").substringBefore("/")
            if (fromTitle.isNotBlank()) return fromTitle
        }
        UUID_REGEX.find(url)?.value?.let { return it }
        return clean.substringAfterLast("/")
    }

    private fun extractLocalizedTitle(attrs: JSONObject): String {
        val titleObj = attrs.optJSONObject("title")
        if (titleObj != null) {
            val en = titleObj.optString("en")
            if (en.isNotBlank()) return en
            val jaRo = titleObj.optString("ja-ro")
            if (jaRo.isNotBlank()) return jaRo
            titleObj.keys().asSequence().firstOrNull()?.let { k ->
                val v = titleObj.optString(k)
                if (v.isNotBlank()) return v
            }
        }
        val altArr = attrs.optJSONArray("altTitles")
        if (altArr != null) {
            for (i in 0 until altArr.length()) {
                val obj = altArr.getJSONObject(i)
                val enAlt = obj.optString("en")
                if (enAlt.isNotBlank()) return enAlt
            }
        }
        return "Untitled Manga"
    }

    private fun extractCoverFileName(dataObj: JSONObject): String? {
        val rels = dataObj.optJSONArray("relationships") ?: return null
        for (i in 0 until rels.length()) {
            val rel = rels.getJSONObject(i)
            if (rel.optString("type") == "cover_art") {
                val fileName = rel.optJSONObject("attributes")?.optString("fileName")
                if (!fileName.isNullOrBlank()) return fileName
            }
        }
        return null
    }

    private fun extractRelationshipName(dataObj: JSONObject, type: String): String? {
        val rels = dataObj.optJSONArray("relationships") ?: return null
        for (i in 0 until rels.length()) {
            val rel = rels.getJSONObject(i)
            if (rel.optString("type") == type) {
                val name = rel.optJSONObject("attributes")?.optString("name")
                if (!name.isNullOrBlank()) return name
            }
        }
        return null
    }
}
