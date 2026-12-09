package com.errorrepo.mangacloud

import com.lagradost.cloudstream3.app
import org.json.JSONObject
import java.net.URLEncoder

class MangaDexClient(private val prefs: PrefsStore) {

    companion object {
        private const val API_BASE = "https://api.mangadex.org"
        private const val UPLOADS_BASE = "https://uploads.mangadex.org"
    }

    private fun contentRatingParams(): String {
        val includeNsfw = prefs.getReaderConfig().includeNsfw
        return buildString {
            append("&contentRating[]=safe")
            append("&contentRating[]=suggestive")
            if (includeNsfw) {
                append("&contentRating[]=erotica")
                append("&contentRating[]=pornographic")
            }
        }
    }

    suspend fun getPopular(page: Int): List<MangaItem> {
        val offset = (page - 1).coerceAtLeast(0) * 24
        val url = "$API_BASE/manga?limit=24&offset=$offset&order[followedCount]=desc" +
            "&includes[]=cover_art${contentRatingParams()}&hasAvailableChapters=true"
        return fetchMangaList(url)
    }

    suspend fun getLatest(page: Int): List<MangaItem> {
        val offset = (page - 1).coerceAtLeast(0) * 24
        val url = "$API_BASE/manga?limit=24&offset=$offset&order[latestUploadedChapter]=desc" +
            "&includes[]=cover_art${contentRatingParams()}&hasAvailableChapters=true"
        return fetchMangaList(url)
    }

    suspend fun search(query: String): List<MangaItem> {
        val encoded = URLEncoder.encode(query.trim(), "UTF-8")
        val url = "$API_BASE/manga?limit=24&title=$encoded&order[relevance]=desc" +
            "&includes[]=cover_art${contentRatingParams()}"
        return fetchMangaList(url)
    }

    private suspend fun fetchMangaList(url: String): List<MangaItem> {
        val body = app.get(url, headers = mapOf("Accept" to "application/json")).text
        val root = JSONObject(body)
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
                        sourceName = "MangaDex"
                    )
                )
            }
        }
    }

    suspend fun getDetails(mangaUrl: String): MangaDetails {
        val mangaId = extractMangaId(mangaUrl)
        val metaJson = app.get(
            "$API_BASE/manga/$mangaId?includes[]=cover_art&includes[]=author&includes[]=artist",
            headers = mapOf("Accept" to "application/json")
        ).text
        val data = JSONObject(metaJson).getJSONObject("data")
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
            url = mangaUrl,
            posterUrl = posterUrl,
            description = description,
            author = author,
            status = status,
            genres = genres,
            chapters = chapters
        )
    }

    private suspend fun fetchAllChapters(mangaId: String): List<MangaChapter> {
        val lang = prefs.getReaderConfig().mangadexLang
        val langQuery = if (lang == "all" || lang.isBlank()) "" else "&translatedLanguage[]=$lang"
        val collected = mutableListOf<MangaChapter>()
        var offset = 0
        val limit = 100
        var total = Int.MAX_VALUE

        while (offset < total && offset < 5000) {
            val feedUrl = "$API_BASE/manga/$mangaId/feed?limit=$limit&offset=$offset" +
                "$langQuery&order[volume]=asc&order[chapter]=asc" +
                "&includes[]=scanlation_group${contentRatingParams()}"
            val json = JSONObject(
                app.get(feedUrl, headers = mapOf("Accept" to "application/json")).text
            )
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

        // Deduplicate same chapter numbers preferring first entry while preserving order
        return collected
    }

    suspend fun getChapterPages(chapterUrl: String): List<MangaPageItem> {
        val chapterId = chapterUrl.removePrefix("mangadex://chapter/").substringAfterLast("/")
        val respText = app.get(
            "$API_BASE/at-home/server/$chapterId",
            headers = mapOf("Accept" to "application/json")
        ).text
        val root = JSONObject(respText)
        val baseUrl = root.optString("baseUrl")
        val chapterObj = root.getJSONObject("chapter")
        val hash = chapterObj.optString("hash")
        val useSaver = prefs.getReaderConfig().dataSaverEnabled
        val arrayKey = if (useSaver) "dataSaver" else "data"
        val qualityPath = if (useSaver) "data-saver" else "data"
        val pagesArr = chapterObj.optJSONArray(arrayKey)
            ?: chapterObj.optJSONArray("data")
            ?: return emptyList()

        val headers = mapOf(
            "Referer" to "https://mangadex.org/",
            "User-Agent" to "MangaCloud/1.0"
        )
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
        val clean = url.substringBefore("?").trimEnd('/')
        return if (clean.contains("/title/")) {
            clean.substringAfter("/title/").substringBefore("/")
        } else {
            clean.substringAfterLast("/")
        }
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
