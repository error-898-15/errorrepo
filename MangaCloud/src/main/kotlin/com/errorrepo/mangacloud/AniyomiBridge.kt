package com.errorrepo.mangacloud

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import com.lagradost.cloudstream3.app
import dalvik.system.DexClassLoader
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import org.jsoup.nodes.Document
import java.io.File
import java.io.FileOutputStream
import java.lang.reflect.Method
import java.net.URI
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap

/**
 * Parses Tachiyomi / Aniyomi (`index.min.json` JSONArray) AND modern Mihon / Keiyoushi v2
 * (`index.json` JSONObject with `extensionList.extensions`), caches indexes on disk,
 * downloads extension APKs, loads classes via `DexClassLoader`, and provides a
 * Universal Theme/DOM fallback when an APK requires host-only DI bytecode.
 */
class AniyomiBridge(
    private val context: Context,
    private val prefs: PrefsStore
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val extDir: File by lazy {
        File(context.filesDir, "mangacloud_exts").apply { mkdirs() }
    }
    private val repoCacheDir: File by lazy {
        File(context.filesDir, "mangacloud_repo_cache").apply { mkdirs() }
    }
    private val dexOutDir: File by lazy {
        File(context.codeCacheDir, "mangacloud_dex").apply { mkdirs() }
    }

    private val dexSourceCache = ConcurrentHashMap<String, Any>()
    private val dexLoadAttempted = ConcurrentHashMap<String, Boolean>()

    fun preloadInstalledExtensionsAsync() {
        scope.launch {
            prefs.getInstalledExtensions().forEach { ext ->
                runCatching { ensureDexLoaded(ext) }
            }
        }
    }

    private fun repoCacheFile(repoId: String): File = File(repoCacheDir, "$repoId.json")

    private fun writeRepoCache(repoId: String, rawJson: String) {
        runCatching {
            repoCacheFile(repoId).writeText(rawJson, Charsets.UTF_8)
            prefs.removeLegacyCachedRepoIndex(repoId)
        }
    }

    private fun readRepoCache(repoId: String): String? {
        val f = repoCacheFile(repoId)
        if (!f.exists() || f.length() == 0L) return null
        return runCatching { f.readText(Charsets.UTF_8) }.getOrNull()
    }

    private data class ParsedRepoIndex(
        val repoName: String?,
        val items: List<RepoExtensionItem>,
        val skippedAnimeCount: Int
    )

    suspend fun fetchAndRegisterRepo(rawInputUrl: String): Result<RepoEntry> = withContext(Dispatchers.IO) {
        runCatching {
            val candidates = buildRepoCandidateUrls(rawInputUrl)
            var lastError: Throwable? = null
            var chosenUrl: String? = null
            var chosenRaw: String? = null
            var chosenParsed: ParsedRepoIndex? = null

            for (candidateUrl in candidates) {
                val attempt = runCatching {
                    val req = Request.Builder()
                        .url(candidateUrl)
                        .header("Accept", "application/json")
                        .header("User-Agent", "MangaCloud/1.0")
                        .build()
                    val raw = app.baseClient.newCall(req).execute().use { resp ->
                        if (!resp.isSuccessful) error("HTTP ${resp.code} fetching repo index")
                        resp.body?.string()?.trim().orEmpty()
                    }
                    if (raw.isBlank()) error("Empty response from repo URL")
                    val base = deriveBaseUrl(candidateUrl)
                    val parsed = parseRepoIndexJson(raw, base)
                    if (parsed.items.isEmpty() && parsed.skippedAnimeCount == 0) {
                        error("Repo JSON contains 0 extensions")
                    }
                    Triple(candidateUrl, raw, parsed)
                }
                if (attempt.isSuccess) {
                    val (url, raw, parsed) = attempt.getOrThrow()
                    chosenUrl = url
                    chosenRaw = raw
                    chosenParsed = parsed
                    break
                } else {
                    lastError = attempt.exceptionOrNull()
                }
            }

            val finalUrl = chosenUrl ?: throw (lastError ?: IllegalStateException("Failed to fetch repo"))
            val finalRaw = chosenRaw!!
            val parsed = chosenParsed!!

            val repoName = parsed.repoName?.takeIf { it.isNotBlank() } ?: deriveRepoName(finalUrl)
            val repoId = finalUrl.hashCode().toUInt().toString(16)
            val entry = RepoEntry(
                id = repoId,
                name = repoName,
                indexUrl = finalUrl,
                lastSyncedAt = System.currentTimeMillis(),
                extensionCount = parsed.items.size
            )

            writeRepoCache(repoId, finalRaw)
            val updated = prefs.getRepos().filterNot { it.indexUrl == finalUrl || it.id == repoId } + entry
            prefs.saveRepos(updated)
            entry
        }
    }

    suspend fun syncRepo(repo: RepoEntry): Result<RepoEntry> = fetchAndRegisterRepo(repo.indexUrl)

    fun removeRepo(repo: RepoEntry) {
        runCatching { repoCacheFile(repo.id).delete() }
        prefs.removeLegacyCachedRepoIndex(repo.id)
        prefs.saveRepos(prefs.getRepos().filterNot { it.id == repo.id })
    }

    suspend fun loadCatalogFromAllRepos(forceRefresh: Boolean = false): CatalogLoadResult =
        withContext(Dispatchers.IO) {
            val repos = prefs.getRepos()
            val all = mutableListOf<RepoExtensionItem>()
            var totalSkippedAnime = 0

            for (repo in repos) {
                val cached = if (!forceRefresh) readRepoCache(repo.id) else null
                val jsonText = cached ?: runCatching {
                    val req = Request.Builder()
                        .url(repo.indexUrl)
                        .header("Accept", "application/json")
                        .header("User-Agent", "MangaCloud/1.0")
                        .build()
                    app.baseClient.newCall(req).execute().use { resp ->
                        if (!resp.isSuccessful) return@runCatching null
                        val fresh = resp.body?.string()?.trim().orEmpty()
                        if (fresh.isNotBlank()) {
                            writeRepoCache(repo.id, fresh)
                            fresh
                        } else null
                    }
                }.getOrNull() ?: continue

                runCatching {
                    val parsed = parseRepoIndexJson(jsonText, repo.baseUrl())
                    all.addAll(parsed.items)
                    totalSkippedAnime += parsed.skippedAnimeCount
                }
            }

            val deduped = all
                .distinctBy { "${it.pkg}:${it.code}" }
                .sortedBy { it.displayName.lowercase() }

            CatalogLoadResult(items = deduped, skippedAnimeCount = totalSkippedAnime)
        }

    /**
     * Parses:
     * 1. Classic Tachiyomi/Aniyomi JSONArray: [ { name, pkg, apk, lang, code, version, nsfw, sources: [...] } ]
     * 2. Modern Mihon/Keiyoushi v2 JSONObject: { name, extensionList: { extensions: [ { name, packageName, resources: { apkUrl, iconUrl }, versionCode, versionName, contentWarning, sources: [ { id, name, language, homeUrl } ] } ] } }
     * 3. Wrapper JSONObject: { extensions: [...] } or { items: [...] } or { plugins: [...] }
     */
    private fun parseRepoIndexJson(rawJson: String, repoBaseUrl: String): ParsedRepoIndex {
        val trimmed = rawJson.trim().removePrefix("\uFEFF")
        var repoName: String? = null
        val extArray: JSONArray = when {
            trimmed.startsWith("[") -> JSONArray(trimmed)
            trimmed.startsWith("{") -> {
                val root = JSONObject(trimmed)
                repoName = cleanStr(root, "name").ifBlank { null }
                root.optJSONObject("extensionList")?.optJSONArray("extensions")
                    ?: root.optJSONArray("extensions")
                    ?: root.optJSONArray("items")
                    ?: root.optJSONArray("plugins")
                    ?: error("Unsupported repo JSON format (no extensions array found)")
            }
            else -> error("Invalid JSON response (expected '[' or '{')")
        }

        val items = mutableListOf<RepoExtensionItem>()
        var skippedAnime = 0

        for (i in 0 until extArray.length()) {
            runCatching {
                val obj = extArray.optJSONObject(i) ?: return@runCatching
                val pkg = cleanStr(obj, "pkg").ifBlank { cleanStr(obj, "packageName") }
                if (pkg.isBlank()) return@runCatching

                if (pkg.contains(".animeextension.", ignoreCase = true)) {
                    skippedAnime++
                    return@runCatching
                }

                val resourcesObj = obj.optJSONObject("resources")
                val directApkUrl = resourcesObj?.let { cleanStr(it, "apkUrl") }.orEmpty()
                val directIconUrl = resourcesObj?.let { cleanStr(it, "iconUrl") }.orEmpty()

                val apk = cleanStr(obj, "apk").ifBlank {
                    directApkUrl.substringAfterLast("/")
                }
                if (apk.isBlank() && directApkUrl.isBlank()) return@runCatching

                val sourcesArr = obj.optJSONArray("sources") ?: JSONArray()
                val sources = buildList {
                    for (s in 0 until sourcesArr.length()) {
                        val sObj = sourcesArr.optJSONObject(s) ?: continue
                        add(RepoSourceMeta.fromJson(sObj))
                    }
                }

                val lang = cleanStr(obj, "lang")
                    .ifBlank { cleanStr(obj, "language") }
                    .ifBlank {
                        val distinctLangs = sources.map { it.lang }.filter { it.isNotBlank() }.distinct()
                        when {
                            distinctLangs.isEmpty() -> "all"
                            distinctLangs.size == 1 -> distinctLangs.first()
                            else -> "all"
                        }
                    }

                val code = cleanStr(obj, "versionCode").toIntOrNull()
                    ?: obj.optInt("code", obj.optInt("versionCode", 1))

                val version = cleanStr(obj, "version")
                    .ifBlank { cleanStr(obj, "versionName") }
                    .ifBlank { "1.0" }

                val contentWarning = cleanStr(obj, "contentWarning").uppercase()
                val nsfw = when {
                    obj.has("nsfw") -> obj.optInt("nsfw", 0)
                    contentWarning.contains("NSFW") || contentWarning.contains("MIXED") -> 1
                    else -> 0
                }

                val name = cleanStr(obj, "name").ifBlank {
                    sources.firstOrNull()?.name?.ifBlank { null } ?: pkg
                }

                items.add(
                    RepoExtensionItem(
                        name = name,
                        pkg = pkg,
                        apk = apk,
                        lang = lang,
                        code = code,
                        version = version,
                        nsfw = nsfw,
                        repoBaseUrl = repoBaseUrl,
                        sources = sources,
                        directApkUrl = directApkUrl,
                        directIconUrl = directIconUrl
                    )
                )
            }
        }

        return ParsedRepoIndex(repoName = repoName, items = items, skippedAnimeCount = skippedAnime)
    }

    private fun cleanStr(obj: JSONObject, key: String): String {
        if (!obj.has(key) || obj.isNull(key)) return ""
        val v = obj.optString(key, "").trim()
        return if (v.equals("null", ignoreCase = true)) "" else v
    }

    suspend fun downloadAndInstallExtension(
        item: RepoExtensionItem,
        onProgress: (Int) -> Unit = {}
    ): Result<InstalledExtension> = withContext(Dispatchers.IO) {
        runCatching {
            val apkFile = File(extDir, "${item.pkg}.apk")
            val tempFile = File(extDir, "${item.pkg}.apk.tmp")
            if (tempFile.exists()) tempFile.delete()

            val request = Request.Builder()
                .url(item.apkUrl)
                .header("User-Agent", "MangaCloud/1.0")
                .build()

            app.baseClient.newCall(request).execute().use { resp ->
                if (!resp.isSuccessful) error("Download failed: HTTP ${resp.code}")
                val body = resp.body ?: error("Empty APK response body")
                val totalBytes = body.contentLength()
                body.byteStream().use { input ->
                    FileOutputStream(tempFile).use { output ->
                        val buf = ByteArray(16 * 1024)
                        var downloaded = 0L
                        var read: Int
                        while (input.read(buf).also { read = it } != -1) {
                            output.write(buf, 0, read)
                            downloaded += read
                            if (totalBytes > 0) {
                                onProgress(((downloaded * 100) / totalBytes).toInt().coerceIn(0, 99))
                            }
                        }
                        output.flush()
                    }
                }
            }

            if (apkFile.exists()) {
                apkFile.setWritable(true)
                apkFile.delete()
            }
            if (!tempFile.renameTo(apkFile)) {
                tempFile.copyTo(apkFile, overwrite = true)
                tempFile.delete()
            }
            apkFile.setReadOnly()

            val extClass = inspectExtensionClassFromApk(apkFile, item.pkg)
            val installed = InstalledExtension(
                pkg = item.pkg,
                name = item.displayName,
                lang = item.lang,
                version = item.version,
                versionCode = item.code,
                apkPath = apkFile.absolutePath,
                extensionClass = extClass,
                sources = item.sources
            )

            val existing = prefs.getInstalledExtensions().filterNot { it.pkg == item.pkg }
            prefs.saveInstalledExtensions(existing + installed)

            val enabled = prefs.getEnabledSourceKeys().toMutableSet()
            if (installed.sources.isNotEmpty()) {
                installed.sources.forEach { src ->
                    enabled.add("aniyomi:${installed.pkg}:${src.id.ifBlank { src.name }}")
                }
            } else {
                enabled.add("aniyomi:${installed.pkg}:default")
            }
            prefs.saveEnabledSourceKeys(enabled)

            dexLoadAttempted.remove(installed.pkg)
            ensureDexLoaded(installed)
            onProgress(100)
            installed
        }
    }

    fun uninstallExtension(pkg: String) {
        val current = prefs.getInstalledExtensions()
        val target = current.firstOrNull { it.pkg == pkg }
        if (target != null) {
            runCatching {
                val f = File(target.apkPath)
                if (f.exists()) {
                    f.setWritable(true)
                    f.delete()
                }
            }
        }
        prefs.saveInstalledExtensions(current.filterNot { it.pkg == pkg })
        val enabled = prefs.getEnabledSourceKeys().filterNot { it.startsWith("aniyomi:$pkg:") }.toSet()
        prefs.saveEnabledSourceKeys(enabled)
        dexSourceCache.keys.filter { it.startsWith("aniyomi:$pkg:") }.forEach { dexSourceCache.remove(it) }
        dexLoadAttempted.remove(pkg)
    }

    private fun inspectExtensionClassFromApk(apkFile: File, fallbackPkg: String): String {
        return runCatching {
            val pm = context.packageManager
            val flags = PackageManager.GET_META_DATA or PackageManager.GET_CONFIGURATIONS
            val info = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.getPackageArchiveInfo(apkFile.absolutePath, PackageManager.PackageInfoFlags.of(flags.toLong()))
            } else {
                @Suppress("DEPRECATION")
                pm.getPackageArchiveInfo(apkFile.absolutePath, flags)
            }
            val meta = info?.applicationInfo?.metaData
            val rawClass = meta?.getString("tachiyomi.extension.class")
                ?: meta?.getString("tachiyomi.animeextension.class")
                ?: ""
            rawClass.split(";").firstOrNull()?.trim()?.let { cls ->
                if (cls.startsWith(".")) "$fallbackPkg$cls" else cls
            }.orEmpty()
        }.getOrDefault("")
    }

    private fun ensureDexLoaded(ext: InstalledExtension) {
        if (dexLoadAttempted[ext.pkg] == true) return
        dexLoadAttempted[ext.pkg] = true
        if (ext.extensionClass.isBlank()) return
        val apkFile = File(ext.apkPath)
        if (!apkFile.exists()) return

        runCatching {
            apkFile.setReadOnly()
            val loader = DexClassLoader(
                apkFile.absolutePath,
                dexOutDir.absolutePath,
                null,
                this::class.java.classLoader
            )
            val clazz = loader.loadClass(ext.extensionClass)
            val instance = clazz.getDeclaredConstructor().newInstance()
            val getSourcesMethod = clazz.methods.firstOrNull {
                it.name == "getSources" && it.parameterTypes.isEmpty()
            }
            if (getSourcesMethod != null) {
                val sourcesList = getSourcesMethod.invoke(instance) as? List<*>
                sourcesList?.forEachIndexed { idx, srcObj ->
                    if (srcObj != null) {
                        val meta = ext.sources.getOrNull(idx)
                        val key = if (meta != null) {
                            "aniyomi:${ext.pkg}:${meta.id.ifBlank { meta.name }}"
                        } else {
                            "aniyomi:${ext.pkg}:default"
                        }
                        dexSourceCache[key] = srcObj
                    }
                }
            } else {
                val firstMeta = ext.sources.firstOrNull()
                val key = if (firstMeta != null) {
                    "aniyomi:${ext.pkg}:${firstMeta.id.ifBlank { firstMeta.name }}"
                } else {
                    "aniyomi:${ext.pkg}:default"
                }
                dexSourceCache[key] = instance
            }
        }
    }

    suspend fun getPopular(source: MangaSourceDescriptor, page: Int): List<MangaItem> =
        withContext(Dispatchers.IO) {
            tryDexCatalog(source, "popularMangaRequest", "popularMangaParse", page)?.let {
                if (it.isNotEmpty()) return@withContext it
            }
            universalBrowse(source, page, isLatest = false)
        }

    suspend fun getLatest(source: MangaSourceDescriptor, page: Int): List<MangaItem> =
        withContext(Dispatchers.IO) {
            tryDexCatalog(source, "latestUpdatesRequest", "latestUpdatesParse", page)?.let {
                if (it.isNotEmpty()) return@withContext it
            }
            universalBrowse(source, page, isLatest = true)
        }

    suspend fun search(source: MangaSourceDescriptor, query: String): List<MangaItem> =
        withContext(Dispatchers.IO) {
            tryDexSearch(source, query, 1)?.let {
                if (it.isNotEmpty()) return@withContext it
            }
            universalSearch(source, query)
        }

    suspend fun getDetails(source: MangaSourceDescriptor, mangaUrl: String): MangaDetails =
        withContext(Dispatchers.IO) {
            tryDexDetails(source, mangaUrl)?.let {
                if (it.chapters.isNotEmpty()) return@withContext it
            }
            universalDetails(source, mangaUrl)
        }

    suspend fun getPages(source: MangaSourceDescriptor, chapterUrl: String): List<MangaPageItem> =
        withContext(Dispatchers.IO) {
            tryDexPages(source, chapterUrl)?.let {
                if (it.isNotEmpty()) return@withContext it
            }
            universalPages(source, chapterUrl)
        }

    private fun resolveDexSource(source: MangaSourceDescriptor): Any? {
        val pkg = source.sourceKey.removePrefix("aniyomi:").substringBefore(":")
        prefs.getInstalledExtensions().firstOrNull { it.pkg == pkg }?.let { ensureDexLoaded(it) }
        return dexSourceCache[source.sourceKey]
    }

    private fun executeDexRequest(srcObj: Any, request: Request): okhttp3.Response {
        val clientField = findFieldRecursive(srcObj.javaClass, "client")
        val okClient = (clientField?.apply { isAccessible = true }?.get(srcObj) as? okhttp3.OkHttpClient)
            ?: app.baseClient
        return okClient.newCall(request).execute()
    }

    private fun tryDexCatalog(
        source: MangaSourceDescriptor,
        reqMethodName: String,
        parseMethodName: String,
        page: Int
    ): List<MangaItem>? = runCatching {
        val srcObj = resolveDexSource(source) ?: return null
        val reqMethod = findMethodRecursive(srcObj.javaClass, reqMethodName, Int::class.javaPrimitiveType!!)
            ?: return null
        val req = reqMethod.invoke(srcObj, page) as? Request ?: return null
        val resp = executeDexRequest(srcObj, req)
        val parseMethod = findMethodRecursive(srcObj.javaClass, parseMethodName, okhttp3.Response::class.java)
            ?: return null
        val mangasPage = parseMethod.invoke(srcObj, resp) ?: return null
        extractSMangaList(mangasPage, source)
    }.getOrNull()

    private fun tryDexSearch(
        source: MangaSourceDescriptor,
        query: String,
        page: Int
    ): List<MangaItem>? = runCatching {
        val srcObj = resolveDexSource(source) ?: return null
        val reqMethod = srcObj.javaClass.methods.firstOrNull {
            it.name == "searchMangaRequest" && it.parameterTypes.size == 3
        } ?: return null
        val filterListClass = reqMethod.parameterTypes[2]
        val emptyFilters = runCatching {
            filterListClass.getConstructor(List::class.java).newInstance(emptyList<Any>())
        }.getOrNull() ?: return null

        val req = reqMethod.invoke(srcObj, page, query, emptyFilters) as? Request ?: return null
        val resp = executeDexRequest(srcObj, req)
        val parseMethod = findMethodRecursive(srcObj.javaClass, "searchMangaParse", okhttp3.Response::class.java)
            ?: return null
        val mangasPage = parseMethod.invoke(srcObj, resp) ?: return null
        extractSMangaList(mangasPage, source)
    }.getOrNull()

    private suspend fun tryDexDetails(source: MangaSourceDescriptor, mangaUrl: String): MangaDetails? = runCatching {
        val srcObj = resolveDexSource(source) ?: return null
        val baseUrl = getSourceBaseUrl(srcObj, source.baseUrl)
        val fullUrl = resolveUrl(baseUrl, mangaUrl)

        val doc = app.get(fullUrl, headers = defaultHeaders(baseUrl)).document
        val mangaDetails = universalDetailsFromDoc(source, fullUrl, doc)

        val sMangaClass = srcObj.javaClass.classLoader?.loadClass("eu.kanade.tachiyomi.source.model.SManga")
        if (sMangaClass != null) {
            val createMethod = sMangaClass.methods.firstOrNull { it.name == "create" && it.parameterTypes.isEmpty() }
            val sManga = createMethod?.invoke(null)
            if (sManga != null) {
                sMangaClass.methods.firstOrNull { it.name == "setUrl" }
                    ?.invoke(sManga, mangaUrl.removePrefix(baseUrl))
                val chReqMethod = findMethodRecursive(srcObj.javaClass, "chapterListRequest", sMangaClass)
                val chParseMethod = findMethodRecursive(srcObj.javaClass, "chapterListParse", okhttp3.Response::class.java)
                if (chReqMethod != null && chParseMethod != null) {
                    val req = chReqMethod.invoke(srcObj, sManga) as? Request
                    if (req != null) {
                        val resp = executeDexRequest(srcObj, req)
                        val rawChapters = chParseMethod.invoke(srcObj, resp) as? List<*>
                        if (!rawChapters.isNullOrEmpty()) {
                            val mapped = rawChapters.mapNotNull { chObj ->
                                chObj ?: return@mapNotNull null
                                val cName = readProp(chObj, "getName") as? String ?: "Chapter"
                                val cUrl = readProp(chObj, "getUrl") as? String ?: return@mapNotNull null
                                val cNum = (readProp(chObj, "getChapter_number") as? Float)?.takeIf { it >= 0f }
                                MangaChapter(cName, resolveUrl(baseUrl, cUrl), cNum)
                            }.reversed()
                            return mangaDetails.copy(chapters = mapped)
                        }
                    }
                }
            }
        }
        mangaDetails
    }.getOrNull()

    private fun tryDexPages(source: MangaSourceDescriptor, chapterUrl: String): List<MangaPageItem>? = runCatching {
        val srcObj = resolveDexSource(source) ?: return null
        val baseUrl = getSourceBaseUrl(srcObj, source.baseUrl)
        val sChapterClass = srcObj.javaClass.classLoader?.loadClass("eu.kanade.tachiyomi.source.model.SChapter")
            ?: return null
        val sChapter = sChapterClass.methods.firstOrNull { it.name == "create" && it.parameterTypes.isEmpty() }
            ?.invoke(null) ?: return null
        sChapterClass.methods.firstOrNull { it.name == "setUrl" }
            ?.invoke(sChapter, chapterUrl.removePrefix(baseUrl))

        val pageReqMethod = findMethodRecursive(srcObj.javaClass, "pageListRequest", sChapterClass) ?: return null
        val pageParseMethod = findMethodRecursive(srcObj.javaClass, "pageListParse", okhttp3.Response::class.java) ?: return null
        val req = pageReqMethod.invoke(srcObj, sChapter) as? Request ?: return null
        val resp = executeDexRequest(srcObj, req)
        val pages = pageParseMethod.invoke(srcObj, resp) as? List<*> ?: return null
        val headers = defaultHeaders(baseUrl)
        pages.mapIndexedNotNull { idx, pObj ->
            pObj ?: return@mapIndexedNotNull null
            val imgUrl = (readProp(pObj, "getImageUrl") as? String)
                ?: (readProp(pObj, "getUrl") as? String)
                ?: return@mapIndexedNotNull null
            MangaPageItem(idx, resolveUrl(baseUrl, imgUrl), headers)
        }
    }.getOrNull()

    private fun extractSMangaList(mangasPage: Any, source: MangaSourceDescriptor): List<MangaItem> {
        val list = readProp(mangasPage, "getMangas") as? List<*> ?: return emptyList()
        val headers = source.baseUrl.takeIf { it.isNotBlank() }?.let { defaultHeaders(it) }
        return list.mapNotNull { item ->
            item ?: return@mapNotNull null
            val title = readProp(item, "getTitle") as? String ?: return@mapNotNull null
            val url = readProp(item, "getUrl") as? String ?: return@mapNotNull null
            val thumb = readProp(item, "getThumbnail_url") as? String
            MangaItem(
                title = title,
                url = resolveUrl(source.baseUrl, url),
                posterUrl = thumb?.let { resolveUrl(source.baseUrl, it) },
                sourceKey = source.sourceKey,
                sourceName = source.displayName,
                posterHeaders = headers
            )
        }
    }

    private suspend fun universalBrowse(
        source: MangaSourceDescriptor,
        page: Int,
        isLatest: Boolean
    ): List<MangaItem> {
        val base = source.baseUrl.trimEnd('/')
        if (base.isBlank()) return emptyList()
        val candidateUrls = if (isLatest) {
            listOf(
                "$base/manga/?m_orderby=latest&page=$page",
                "$base/manga/?order=update&page=$page",
                "$base/latest-updates/?page=$page",
                "$base/page/$page/"
            )
        } else {
            listOf(
                "$base/manga/?m_orderby=views&page=$page",
                "$base/manga/?order=popular&page=$page",
                "$base/popular/?page=$page",
                "$base/"
            )
        }
        for (target in candidateUrls) {
            val items = runCatching {
                val doc = app.get(target, headers = defaultHeaders(base)).document
                extractMangaCardsFromDoc(doc, source, base)
            }.getOrNull().orEmpty()
            if (items.isNotEmpty()) return items
        }
        return emptyList()
    }

    private suspend fun universalSearch(source: MangaSourceDescriptor, query: String): List<MangaItem> {
        val base = source.baseUrl.trimEnd('/')
        if (base.isBlank()) return emptyList()
        val q = URLEncoder.encode(query.trim(), "UTF-8")
        val candidates = listOf(
            "$base/?s=$q&post_type=wp-manga",
            "$base/?s=$q",
            "$base/search?q=$q"
        )
        for (target in candidates) {
            val items = runCatching {
                val doc = app.get(target, headers = defaultHeaders(base)).document
                extractMangaCardsFromDoc(doc, source, base)
            }.getOrNull().orEmpty()
            if (items.isNotEmpty()) return items
        }
        return emptyList()
    }

    private suspend fun universalDetails(source: MangaSourceDescriptor, mangaUrl: String): MangaDetails {
        val base = source.baseUrl.trimEnd('/')
        val doc = app.get(mangaUrl, headers = defaultHeaders(base)).document
        return universalDetailsFromDoc(source, mangaUrl, doc)
    }

    private fun universalDetailsFromDoc(
        source: MangaSourceDescriptor,
        mangaUrl: String,
        doc: Document
    ): MangaDetails {
        val base = source.baseUrl.trimEnd('/')
        val headers = base.takeIf { it.isNotBlank() }?.let { defaultHeaders(it) }
        val title = doc.selectFirst("div.post-title h1, h1.entry-title, h1")?.text()?.trim()
            ?: doc.title().substringBefore(" - ").trim()
        val poster = doc.selectFirst("div.summary_image img, div.thumb img, meta[property=og:image]")
            ?.let { el ->
                if (el.tagName() == "meta") el.attr("content")
                else el.attr("data-src").ifBlank { el.attr("data-lazy-src") }.ifBlank { el.attr("src") }
            }?.let { resolveUrl(base, it) }

        val desc = doc.selectFirst("div.summary__content p, div.entry-content p, meta[property=og:description]")
            ?.let { if (it.tagName() == "meta") it.attr("content") else it.text() }

        val genres = doc.select("div.genres-content a, span.mgen a, a[rel=tag]")
            .map { it.text().trim() }.filter { it.isNotBlank() }.distinct()

        val chapterEls = doc.select(
            "li.wp-manga-chapter a, div#chapterlist ul li a, ul.main.version-chap li a, div.chapter-list a"
        )
        val chapters = chapterEls.mapIndexedNotNull { idx, el ->
            val href = el.attr("abs:href").ifBlank { resolveUrl(base, el.attr("href")) }
            if (href.isBlank()) return@mapIndexedNotNull null
            val name = el.selectFirst("span.chapternum")?.text()?.trim()
                ?: el.text().trim().ifBlank { "Chapter ${chapterEls.size - idx}" }
            val num = Regex("""(\d+(?:\.\d+)?)""").find(name)?.groupValues?.getOrNull(1)?.toFloatOrNull()
            MangaChapter(name = name, url = href, chapterNumber = num)
        }.reversed()

        return MangaDetails(
            title = title.ifBlank { source.displayName },
            url = mangaUrl,
            posterUrl = poster,
            description = desc,
            author = null,
            status = null,
            genres = genres,
            chapters = chapters,
            posterHeaders = headers
        )
    }

    private suspend fun universalPages(source: MangaSourceDescriptor, chapterUrl: String): List<MangaPageItem> {
        val base = source.baseUrl.trimEnd('/')
        val headers = defaultHeaders(base)
        val doc = app.get(chapterUrl, headers = headers).document

        val scriptData = doc.select("script").joinToString("\n") { it.data() }
        val tsMatch = Regex("""ts_reader\.run\((\{.*?\})\)""", RegexOption.DOT_MATCHES_ALL)
            .find(scriptData)?.groupValues?.getOrNull(1)
        if (!tsMatch.isNullOrBlank()) {
            val pages = runCatching {
                val obj = JSONObject(tsMatch)
                val sourcesArr = obj.optJSONArray("sources") ?: JSONArray()
                val imgs = sourcesArr.optJSONObject(0)?.optJSONArray("images") ?: JSONArray()
                buildList {
                    for (i in 0 until imgs.length()) {
                        add(MangaPageItem(i, resolveUrl(base, imgs.getString(i)), headers))
                    }
                }
            }.getOrNull().orEmpty()
            if (pages.isNotEmpty()) return pages
        }

        val imgSelectors = listOf(
            "div.reading-content img.wp-manga-chapter-img",
            "div#readerarea img",
            "div.page-break img",
            "div.chapter-content img",
            "article img"
        )
        for (sel in imgSelectors) {
            val imgs = doc.select(sel).mapIndexedNotNull { idx, img ->
                val raw = img.attr("data-src")
                    .ifBlank { img.attr("data-lazy-src") }
                    .ifBlank { img.attr("data-original") }
                    .ifBlank { img.attr("src") }
                    .trim()
                if (raw.isBlank() || raw.startsWith("data:image/gif")) null
                else MangaPageItem(idx, resolveUrl(base, raw), headers)
            }
            if (imgs.isNotEmpty()) return imgs
        }
        return emptyList()
    }

    private fun extractMangaCardsFromDoc(
        doc: Document,
        source: MangaSourceDescriptor,
        base: String
    ): List<MangaItem> {
        val headers = base.takeIf { it.isNotBlank() }?.let { defaultHeaders(it) }
        val cards = doc.select(
            "div.page-item-detail, div.c-tabs-item__content, div.bs div.bsx, div.utao div.uta, article.manga"
        )
        return cards.mapNotNull { card ->
            val link = card.selectFirst("div.post-title a, a[title], h3 a, h4 a, a")
                ?: return@mapNotNull null
            val href = link.attr("abs:href").ifBlank { resolveUrl(base, link.attr("href")) }
            if (href.isBlank()) return@mapNotNull null
            val title = link.attr("title").ifBlank { link.text() }.trim()
            if (title.isBlank()) return@mapNotNull null
            val img = card.selectFirst("img")
            val poster = img?.let {
                it.attr("data-src").ifBlank { it.attr("data-lazy-src") }.ifBlank { it.attr("src") }
            }?.let { resolveUrl(base, it) }
            MangaItem(title, href, poster, source.sourceKey, source.displayName, posterHeaders = headers)
        }.distinctBy { it.url }
    }

    private fun buildRepoCandidateUrls(input: String): List<String> {
        val trimmed = input.trim()
        return when {
            trimmed.endsWith(".json", ignoreCase = true) -> listOf(trimmed)
            else -> {
                val base = trimmed.trimEnd('/')
                listOf("$base/index.json", "$base/index.min.json")
            }
        }
    }

    private fun deriveBaseUrl(indexUrl: String): String {
        val trimmed = indexUrl.trimEnd('/')
        return when {
            trimmed.endsWith("/index.min.json", ignoreCase = true) ->
                trimmed.dropLast("/index.min.json".length)
            trimmed.endsWith("/index.json", ignoreCase = true) ->
                trimmed.dropLast("/index.json".length)
            else -> trimmed
        }
    }

    private fun deriveRepoName(url: String): String {
        return runCatching {
            val uri = URI(url)
            val segments = uri.path.split("/").filter { it.isNotBlank() && !it.endsWith(".json") }
            val label = segments.take(2).joinToString(" / ")
            if (label.isNotBlank()) label else (uri.host ?: "Aniyomi Repo")
        }.getOrDefault("Aniyomi Repo")
    }

    private fun resolveUrl(base: String, target: String): String {
        val clean = target.trim()
        if (clean.startsWith("http://") || clean.startsWith("https://")) return clean
        if (clean.startsWith("//")) return "https:$clean"
        if (base.isBlank()) return clean
        val b = base.trimEnd('/')
        return if (clean.startsWith("/")) "$b$clean" else "$b/$clean"
    }

    private fun defaultHeaders(baseUrl: String): Map<String, String> = mapOf(
        "Referer" to "${baseUrl.trimEnd('/')}/",
        "User-Agent" to "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Mobile Safari/537.36"
    )

    private fun getSourceBaseUrl(srcObj: Any, fallback: String): String =
        (readProp(srcObj, "getBaseUrl") as? String)?.takeIf { it.isNotBlank() } ?: fallback

    private fun readProp(target: Any, methodName: String): Any? =
        runCatching { findMethodRecursive(target.javaClass, methodName)?.invoke(target) }.getOrNull()

    private fun findFieldRecursive(cls: Class<*>?, name: String): java.lang.reflect.Field? {
        var cur = cls
        while (cur != null) {
            val f = cur.declaredFields.firstOrNull { it.name == name }
            if (f != null) return f
            cur = cur.superclass
        }
        return null
    }

    private fun findMethodRecursive(cls: Class<*>?, name: String, vararg params: Class<*>): Method? {
        var cur = cls
        while (cur != null) {
            val m = runCatching { cur.getDeclaredMethod(name, *params) }.getOrNull()
            if (m != null) {
                m.isAccessible = true
                return m
            }
            cur = cur.superclass
        }
        return cls?.methods?.firstOrNull { it.name == name && it.parameterTypes.size == params.size }
    }
}
