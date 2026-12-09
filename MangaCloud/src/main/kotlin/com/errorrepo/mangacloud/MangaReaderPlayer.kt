package com.errorrepo.mangacloud

import android.annotation.SuppressLint
import android.app.Dialog
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.text.TextUtils
import android.util.LruCache
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.WindowManager
import android.webkit.JavascriptInterface
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import com.lagradost.cloudstream3.app
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.roundToInt

/**
 * Full-screen immersive Manga Reader modeled after modern Mihon / Tachiyomi UI:
 * - Edge-to-edge full screen behind cutouts and navigation bars
 * - Translucent frosted top bar (Back, Title + Chapter/Page subtitle, Chapters, More)
 * - Floating bottom pill row (Prev Chapter, dotted Material-3 page scrubber, Next Chapter)
 * - Frosted 5-icon bottom toolbar (Reading Mode, Crop/Fit, Chapter List, Filters & Brightness, Settings)
 * - High-speed 36MB LRU page cache + bounded background prefetcher + lazy JS loading + auto-retry
 */
object MangaReaderPlayer {

    private data class CachedPage(val mime: String, val bytes: ByteArray)

    private const val MAX_CACHE_BYTES = 36 * 1024 * 1024 // 36 MB bounded LRU

    @SuppressLint("SetJavaScriptEnabled")
    fun open(
        hostContext: Context,
        initialSession: MangaChapterSession,
        initialPages: List<MangaPageItem>,
        prefs: PrefsStore,
        pageLoader: suspend (MangaChapterSession) -> List<MangaPageItem>
    ) {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
        var session = initialSession
        var config = prefs.getReaderConfig()
        var totalPages = initialPages.size.coerceAtLeast(1)
        var currentPage = 1
        var hudVisible = true

        // Bounded LRU byte cache + per-token locks to prevent duplicate simultaneous downloads
        val pageCache = object : LruCache<String, CachedPage>(MAX_CACHE_BYTES) {
            override fun sizeOf(key: String, value: CachedPage): Int =
                value.bytes.size.coerceAtLeast(1)
        }
        val proxyMap = ConcurrentHashMap<String, MangaPageItem>()
        val currentTokens = mutableListOf<String>()
        val inFlightLocks = ConcurrentHashMap<String, Any>()
        val prefetchSemaphore = Semaphore(4)

        val statusBarH = getSystemBarHeight(hostContext, "status_bar_height", dp(hostContext, 28))
        val navBarH = getSystemBarHeight(hostContext, "navigation_bar_height", dp(hostContext, 18))

        val dialog = Dialog(hostContext, android.R.style.Theme_Black_NoTitleBar_Fullscreen).apply {
            requestWindowFeature(Window.FEATURE_NO_TITLE)
            window?.setBackgroundDrawable(ColorDrawable(Color.BLACK))
            window?.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                window?.attributes = window?.attributes?.apply {
                    layoutInDisplayCutoutMode =
                        WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
                }
            }
        }

        fun applyImmersiveSystemBars(showBars: Boolean) {
            val win = dialog.window ?: return
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                win.setDecorFitsSystemWindows(false)
                val ctrl = win.insetsController ?: return
                if (showBars) {
                    ctrl.show(WindowInsets.Type.statusBars() or WindowInsets.Type.navigationBars())
                } else {
                    ctrl.systemBarsBehavior =
                        WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
                    ctrl.hide(WindowInsets.Type.statusBars() or WindowInsets.Type.navigationBars())
                }
            } else {
                @Suppress("DEPRECATION")
                win.decorView.systemUiVisibility = if (showBars) {
                    View.SYSTEM_UI_FLAG_LAYOUT_STABLE or
                        View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or
                        View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                } else {
                    View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY or
                        View.SYSTEM_UI_FLAG_LAYOUT_STABLE or
                        View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or
                        View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION or
                        View.SYSTEM_UI_FLAG_FULLSCREEN or
                        View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                }
            }
        }

        fun applyWindowBrightness(value: Float) {
            val lp = dialog.window?.attributes ?: return
            lp.screenBrightness = if (value < 0f) WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
            else value.coerceIn(0.05f, 1.0f)
            dialog.window?.attributes = lp
        }
        applyWindowBrightness(config.brightness)

        fun fetchAndCacheSync(token: String, forceReload: Boolean = false): CachedPage? {
            if (!forceReload) {
                pageCache.get(token)?.let { return it }
            }
            val item = proxyMap[token] ?: return null
            val lock = inFlightLocks.computeIfAbsent(token) { Any() }
            synchronized(lock) {
                if (!forceReload) {
                    pageCache.get(token)?.let { return it }
                }
                val fetched = downloadWithRetry(item)
                if (fetched != null) {
                    pageCache.put(token, fetched)
                }
                return fetched
            }
        }

        fun prefetchAround(pageOneBased: Int) {
            val tokensSnapshot = synchronized(currentTokens) { currentTokens.toList() }
            if (tokensSnapshot.isEmpty()) return
            val startIdx = (pageOneBased - 1).coerceIn(0, tokensSnapshot.lastIndex)
            val endIdx = (startIdx + 4).coerceAtMost(tokensSnapshot.lastIndex)
            for (idx in startIdx..endIdx) {
                val tok = tokensSnapshot[idx]
                if (pageCache.get(tok) != null) continue
                scope.launch(Dispatchers.IO) {
                    prefetchSemaphore.withPermit {
                        if (pageCache.get(tok) == null) {
                            fetchAndCacheSync(tok, forceReload = false)
                        }
                    }
                }
            }
        }

        val root = FrameLayout(hostContext).apply {
            setBackgroundColor(Color.BLACK)
        }

        val webView = WebView(hostContext).apply {
            setBackgroundColor(Color.BLACK)
            overScrollMode = View.OVER_SCROLL_NEVER
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.useWideViewPort = true
            settings.loadWithOverviewMode = true
            settings.builtInZoomControls = false
            settings.displayZoomControls = false
            settings.mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
            settings.cacheMode = WebSettings.LOAD_DEFAULT
        }
        root.addView(
            webView,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        )

        // Center loading indicator for chapter switches
        val loadingOverlay = FrameLayout(hostContext).apply {
            setBackgroundColor(Color.parseColor("#B8000000"))
            visibility = View.GONE
            addView(
                ProgressBar(hostContext),
                FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    Gravity.CENTER
                )
            )
        }

        // Subtle floating corner indicator when HUD is hidden
        val cornerPagePill = TextView(hostContext).apply {
            text = "1 / $totalPages"
            setTextColor(Color.parseColor("#DCE4F0"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            typeface = Typeface.DEFAULT_BOLD
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#990C0F14"))
                cornerRadius = dp(hostContext, 12).toFloat()
            }
            setPadding(dp(hostContext, 10), dp(hostContext, 4), dp(hostContext, 10), dp(hostContext, 4))
            visibility = View.GONE
        }

        // Live scrub bubble shown while dragging the dotted scrubber
        val scrubBubbleTv = TextView(hostContext).apply {
            text = "Page 1 / $totalPages"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
            typeface = Typeface.DEFAULT_BOLD
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#EB1D222B"))
                cornerRadius = dp(hostContext, 16).toFloat()
                setStroke(dp(hostContext, 1), Color.parseColor("#39465E"))
            }
            setPadding(dp(hostContext, 16), dp(hostContext, 8), dp(hostContext, 16), dp(hostContext, 8))
            visibility = View.GONE
        }

        // ── TOP FROSTED BAR (Horimiya / Mihon style) ─────────────────────────
        val topHud = LinearLayout(hostContext).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#E31A1D24"))
                cornerRadii = floatArrayOf(
                    0f, 0f, 0f, 0f,
                    dp(hostContext, 20).toFloat(), dp(hostContext, 20).toFloat(),
                    dp(hostContext, 20).toFloat(), dp(hostContext, 20).toFloat()
                )
            }
            setPadding(dp(hostContext, 10), statusBarH + dp(hostContext, 6), dp(hostContext, 10), dp(hostContext, 4))
        }

        val topRow = LinearLayout(hostContext).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        val backBtn = VectorIconView(hostContext, VectorIcon.BACK, Color.WHITE).apply {
            layoutParams = LinearLayout.LayoutParams(dp(hostContext, 42), dp(hostContext, 42))
            setOnClickListener { dialog.dismiss() }
        }

        val titleCol = LinearLayout(hostContext).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            setPadding(dp(hostContext, 8), 0, dp(hostContext, 8), 0)
        }
        val mangaTitleTv = TextView(hostContext).apply {
            text = session.mangaTitle
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f)
            typeface = Typeface.DEFAULT_BOLD
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        val chapterSubTv = TextView(hostContext).apply {
            val chName = session.chapters.getOrNull(session.currentChapterIndex)?.name ?: "Chapter 1"
            text = "$chName • 1 / $totalPages"
            setTextColor(Color.parseColor("#B0BAC9"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        titleCol.addView(mangaTitleTv)
        titleCol.addView(chapterSubTv)

        val bookmarkBtn = VectorIconView(hostContext, VectorIcon.BOOKMARK, Color.WHITE).apply {
            layoutParams = LinearLayout.LayoutParams(dp(hostContext, 42), dp(hostContext, 42))
        }
        val moreBtn = VectorIconView(hostContext, VectorIcon.MORE, Color.WHITE).apply {
            layoutParams = LinearLayout.LayoutParams(dp(hostContext, 42), dp(hostContext, 42))
        }

        topRow.addView(backBtn)
        topRow.addView(titleCol)
        topRow.addView(bookmarkBtn)
        topRow.addView(moreBtn)

        val collapseChevron = VectorIconView(hostContext, VectorIcon.CHEVRON_DOWN, Color.parseColor("#A0AEC0")).apply {
            layoutParams = LinearLayout.LayoutParams(dp(hostContext, 36), dp(hostContext, 18)).apply {
                gravity = Gravity.CENTER_HORIZONTAL
            }
        }

        topHud.addView(topRow)
        topHud.addView(collapseChevron)

        // ── BOTTOM HUD WRAPPER (Floating Scrubber Row + Frosted 5-Icon Bar) ──
        val bottomWrapper = LinearLayout(hostContext).apply {
            orientation = LinearLayout.VERTICAL
        }

        val scrubberRow = LinearLayout(hostContext).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(hostContext, 12), 0, dp(hostContext, 12), dp(hostContext, 10))
        }

        val prevChCircle = FrameLayout(hostContext).apply {
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#E31E222B"))
                shape = GradientDrawable.OVAL
            }
            layoutParams = LinearLayout.LayoutParams(dp(hostContext, 44), dp(hostContext, 44))
            addView(
                VectorIconView(hostContext, VectorIcon.SKIP_PREV, Color.WHITE),
                FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT
                )
            )
        }

        val scrubberPill = FrameLayout(hostContext).apply {
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#E31E222B"))
                cornerRadius = dp(hostContext, 24).toFloat()
            }
            layoutParams = LinearLayout.LayoutParams(0, dp(hostContext, 44), 1f).apply {
                marginStart = dp(hostContext, 8)
                marginEnd = dp(hostContext, 8)
            }
            setPadding(dp(hostContext, 10), 0, dp(hostContext, 10), 0)
        }

        val scrubberView = MangaScrubberView(hostContext).apply {
            setRange(totalPages, 1)
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }
        scrubberPill.addView(scrubberView)

        val nextChCircle = FrameLayout(hostContext).apply {
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#E31E222B"))
                shape = GradientDrawable.OVAL
            }
            layoutParams = LinearLayout.LayoutParams(dp(hostContext, 44), dp(hostContext, 44))
            addView(
                VectorIconView(hostContext, VectorIcon.SKIP_NEXT, Color.WHITE),
                FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT
                )
            )
        }

        scrubberRow.addView(prevChCircle)
        scrubberRow.addView(scrubberPill)
        scrubberRow.addView(nextChCircle)

        // Bottom frosted 5-icon toolbar
        val bottomBar = LinearLayout(hostContext).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#EB181B22"))
                cornerRadii = floatArrayOf(
                    dp(hostContext, 22).toFloat(), dp(hostContext, 22).toFloat(),
                    dp(hostContext, 22).toFloat(), dp(hostContext, 22).toFloat(),
                    0f, 0f, 0f, 0f
                )
            }
            setPadding(dp(hostContext, 12), dp(hostContext, 10), dp(hostContext, 12), navBarH + dp(hostContext, 10))
        }

        fun makeToolbarBtn(icon: VectorIcon, onClick: () -> Unit): View {
            return FrameLayout(hostContext).apply {
                layoutParams = LinearLayout.LayoutParams(0, dp(hostContext, 44), 1f)
                addView(
                    VectorIconView(hostContext, icon, Color.parseColor("#E8EEF7")),
                    FrameLayout.LayoutParams(dp(hostContext, 42), dp(hostContext, 42), Gravity.CENTER)
                )
                setOnClickListener { onClick() }
            }
        }

        // Helpers shared across HUD controls and JS bridge
        fun updatePageIndicator(page: Int, total: Int) {
            currentPage = page.coerceIn(1, total.coerceAtLeast(1))
            totalPages = total.coerceAtLeast(1)
            val chName = session.chapters.getOrNull(session.currentChapterIndex)?.name ?: "Chapter"
            chapterSubTv.text = "$chName • $currentPage / $totalPages"
            cornerPagePill.text = "$currentPage / $totalPages"
            scrubberView.setRange(totalPages, currentPage)
            prefetchAround(currentPage)
        }

        fun setHudVisible(visible: Boolean) {
            hudVisible = visible
            applyImmersiveSystemBars(visible)
            val targetVis = if (visible) View.VISIBLE else View.GONE
            topHud.visibility = targetVis
            bottomWrapper.visibility = targetVis
            cornerPagePill.visibility = if (visible) View.GONE else View.VISIBLE
        }

        fun pushConfigToWebView() {
            val jsCfg = JSONObject().apply {
                put("layout", config.layoutMode.key)
                put("fit", config.fitMode.key)
                put("tapZone", config.tapZonePreset.key)
                put("warmth", config.eyeCareWarmth)
                put("invert", config.invertColors)
            }
            webView.evaluateJavascript("window.mcApplyConfig && window.mcApplyConfig($jsCfg);", null)
        }

        fun buildProxyPagesJson(pages: List<MangaPageItem>): String {
            proxyMap.clear()
            val arr = JSONArray()
            val newTokens = mutableListOf<String>()
            val stamp = System.currentTimeMillis()
            pages.forEachIndexed { idx, item ->
                val token = "p_${stamp}_$idx"
                proxyMap[token] = item
                newTokens.add(token)
                val proxyUrl = "https://mangacloud.local/img?t=${URLEncoder.encode(token, "UTF-8")}"
                arr.put(JSONObject().apply {
                    put("index", idx + 1)
                    put("url", proxyUrl)
                })
            }
            synchronized(currentTokens) {
                currentTokens.clear()
                currentTokens.addAll(newTokens)
            }
            return arr.toString()
        }

        fun loadChapterIntoReader(targetIndex: Int) {
            if (targetIndex !in session.chapters.indices) {
                Toast.makeText(hostContext, "No more chapters in this direction", Toast.LENGTH_SHORT).show()
                return
            }
            loadingOverlay.visibility = View.VISIBLE
            scope.launch {
                val nextSession = session.copy(currentChapterIndex = targetIndex)
                val pages = runCatching { pageLoader(nextSession) }.getOrDefault(emptyList())
                loadingOverlay.visibility = View.GONE
                if (pages.isEmpty()) {
                    Toast.makeText(hostContext, "No pages found for chapter", Toast.LENGTH_SHORT).show()
                    return@launch
                }
                session = nextSession
                val pagesJson = buildProxyPagesJson(pages)
                updatePageIndicator(1, pages.size)
                val hasPrev = targetIndex > 0
                val hasNext = targetIndex < session.chapters.lastIndex
                webView.evaluateJavascript(
                    "window.mcLoadChapter && window.mcLoadChapter($pagesJson, $hasPrev, $hasNext);",
                    null
                )
            }
        }

        fun showModalSheet(title: String, builder: (Dialog, LinearLayout) -> Unit) {
            val sheet = Dialog(hostContext).apply {
                requestWindowFeature(Window.FEATURE_NO_TITLE)
                window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            }
            val overlay = FrameLayout(hostContext).apply {
                setBackgroundColor(Color.parseColor("#99000000"))
                setOnClickListener { sheet.dismiss() }
            }
            val card = LinearLayout(hostContext).apply {
                orientation = LinearLayout.VERTICAL
                background = GradientDrawable().apply {
                    setColor(Color.parseColor("#F5141820"))
                    cornerRadii = floatArrayOf(
                        dp(hostContext, 22).toFloat(), dp(hostContext, 22).toFloat(),
                        dp(hostContext, 22).toFloat(), dp(hostContext, 22).toFloat(),
                        0f, 0f, 0f, 0f
                    )
                    setStroke(dp(hostContext, 1), Color.parseColor("#2A3446"))
                }
                setPadding(dp(hostContext, 18), dp(hostContext, 16), dp(hostContext, 18), navBarH + dp(hostContext, 18))
                setOnClickListener { /* absorb click */ }
            }

            val headerRow = LinearLayout(hostContext).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, 0, 0, dp(hostContext, 12))
            }
            headerRow.addView(TextView(hostContext).apply {
                text = title
                setTextColor(Color.WHITE)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f)
                typeface = Typeface.DEFAULT_BOLD
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            })
            headerRow.addView(TextView(hostContext).apply {
                text = "Close"
                setTextColor(Color.parseColor("#8AB4F8"))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                typeface = Typeface.DEFAULT_BOLD
                setPadding(dp(hostContext, 10), dp(hostContext, 6), dp(hostContext, 4), dp(hostContext, 6))
                setOnClickListener { sheet.dismiss() }
            })

            val scroll = ScrollView(hostContext).apply {
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                )
            }
            val inner = LinearLayout(hostContext).apply {
                orientation = LinearLayout.VERTICAL
            }
            scroll.addView(inner)

            card.addView(headerRow)
            card.addView(scroll)
            overlay.addView(
                card,
                FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    Gravity.BOTTOM
                )
            )
            builder(sheet, inner)
            sheet.setContentView(overlay)
            sheet.window?.setLayout(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
            sheet.show()
        }

        fun makeOptionRow(label: String, selected: Boolean, onClick: () -> Unit): View {
            return TextView(hostContext).apply {
                text = if (selected) "●  $label" else "○  $label"
                setTextColor(if (selected) Color.parseColor("#8AB4F8") else Color.parseColor("#E2E8F0"))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f)
                typeface = if (selected) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
                background = GradientDrawable().apply {
                    setColor(if (selected) Color.parseColor("#1D293B") else Color.parseColor("#1A1F2A"))
                    cornerRadius = dp(hostContext, 12).toFloat()
                    if (selected) setStroke(dp(hostContext, 1), Color.parseColor("#8AB4F8"))
                }
                setPadding(dp(hostContext, 14), dp(hostContext, 12), dp(hostContext, 14), dp(hostContext, 12))
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = dp(hostContext, 8) }
                setOnClickListener { onClick() }
            }
        }

        fun openReadingModeSheet() {
            showModalSheet("Reading Mode") { sheet, body ->
                ReaderLayoutMode.values().forEach { mode ->
                    body.addView(makeOptionRow(mode.label, config.layoutMode == mode) {
                        config = config.copy(layoutMode = mode)
                        prefs.saveReaderConfig(config)
                        pushConfigToWebView()
                        sheet.dismiss()
                    })
                }
            }
        }

        fun openFitModeSheet() {
            showModalSheet("Image Scaling / Crop") { sheet, body ->
                ReaderFitMode.values().forEach { fit ->
                    body.addView(makeOptionRow(fit.label, config.fitMode == fit) {
                        config = config.copy(fitMode = fit)
                        prefs.saveReaderConfig(config)
                        pushConfigToWebView()
                        sheet.dismiss()
                    })
                }
            }
        }

        fun openChapterListSheet() {
            showModalSheet("Chapters (${session.chapters.size})") { sheet, body ->
                val maxHeight = (hostContext.resources.displayMetrics.heightPixels * 0.55f).toInt()
                val listScroll = ScrollView(hostContext).apply {
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        maxHeight
                    )
                }
                val col = LinearLayout(hostContext).apply {
                    orientation = LinearLayout.VERTICAL
                }
                session.chapters.forEachIndexed { idx, ch ->
                    val isCur = idx == session.currentChapterIndex
                    col.addView(makeOptionRow(ch.name, isCur) {
                        sheet.dismiss()
                        if (!isCur) loadChapterIntoReader(idx)
                    })
                }
                listScroll.addView(col)
                body.addView(listScroll)
            }
        }

        fun openDisplayFiltersSheet() {
            showModalSheet("Display & Color Filters") { sheet, body ->
                val bLabel = TextView(hostContext).apply {
                    val pct = if (config.brightness < 0f) "Auto" else "${(config.brightness * 100).roundToInt()}%"
                    text = "Screen Brightness: $pct"
                    setTextColor(Color.parseColor("#CBD5E1"))
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
                    setPadding(dp(hostContext, 4), dp(hostContext, 4), 0, dp(hostContext, 6))
                }
                val bSeek = SeekBar(hostContext).apply {
                    max = 100
                    progress = if (config.brightness < 0f) 50 else (config.brightness * 100).roundToInt().coerceIn(5, 100)
                    setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                        override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) {
                            if (fromUser) {
                                val f = (p.coerceAtLeast(5)) / 100f
                                config = config.copy(brightness = f)
                                prefs.saveReaderConfig(config)
                                applyWindowBrightness(f)
                                bLabel.text = "Screen Brightness: ${p.coerceAtLeast(5)}%"
                            }
                        }
                        override fun onStartTrackingTouch(sb: SeekBar?) {}
                        override fun onStopTrackingTouch(sb: SeekBar?) {}
                    })
                }
                body.addView(bLabel)
                body.addView(bSeek)
                body.addView(makeOptionRow("Reset Brightness to System Default", config.brightness < 0f) {
                    config = config.copy(brightness = -1f)
                    prefs.saveReaderConfig(config)
                    applyWindowBrightness(-1f)
                    sheet.dismiss()
                })
                body.addView(makeOptionRow("Eye-Care Warm Tint", config.eyeCareWarmth) {
                    config = config.copy(eyeCareWarmth = !config.eyeCareWarmth)
                    prefs.saveReaderConfig(config)
                    pushConfigToWebView()
                    sheet.dismiss()
                })
                body.addView(makeOptionRow("Invert Colors (Night Manga)", config.invertColors) {
                    config = config.copy(invertColors = !config.invertColors)
                    prefs.saveReaderConfig(config)
                    pushConfigToWebView()
                    sheet.dismiss()
                })
            }
        }

        fun openQuickSettingsSheet() {
            showModalSheet("Reader Settings") { sheet, body ->
                body.addView(makeOptionRow("Tap Zones: ${config.tapZonePreset.label}", true) {
                    val zones = TapZonePreset.values()
                    val next = zones[(zones.indexOf(config.tapZonePreset) + 1) % zones.size]
                    config = config.copy(tapZonePreset = next)
                    prefs.saveReaderConfig(config)
                    pushConfigToWebView()
                    sheet.dismiss()
                    openQuickSettingsSheet()
                })
                body.addView(makeOptionRow("Volume Keys Turn Pages", config.volumeKeysEnabled) {
                    config = config.copy(volumeKeysEnabled = !config.volumeKeysEnabled)
                    prefs.saveReaderConfig(config)
                    sheet.dismiss()
                    openQuickSettingsSheet()
                })
                body.addView(makeOptionRow("MangaDex Data Saver (Faster Loading)", config.dataSaverEnabled) {
                    config = config.copy(dataSaverEnabled = !config.dataSaverEnabled)
                    prefs.saveReaderConfig(config)
                    Toast.makeText(hostContext, "Reloading chapter with new quality...", Toast.LENGTH_SHORT).show()
                    sheet.dismiss()
                    loadChapterIntoReader(session.currentChapterIndex)
                })
                body.addView(makeOptionRow("Reload Current Page", false) {
                    sheet.dismiss()
                    webView.evaluateJavascript("window.mcReloadCurrentPage && window.mcReloadCurrentPage();", null)
                })
                body.addView(makeOptionRow("Reset Zoom (1.0x)", false) {
                    sheet.dismiss()
                    webView.evaluateJavascript("window.mcResetZoom && window.mcResetZoom();", null)
                })
            }
        }

        // Wire top bar & scrubber buttons
        collapseChevron.setOnClickListener { setHudVisible(false) }
        bookmarkBtn.setOnClickListener { openChapterListSheet() }
        moreBtn.setOnClickListener { openQuickSettingsSheet() }
        prevChCircle.setOnClickListener { loadChapterIntoReader(session.currentChapterIndex - 1) }
        nextChCircle.setOnClickListener { loadChapterIntoReader(session.currentChapterIndex + 1) }

        scrubberView.onScrub = { targetPage, isTracking ->
            scrubBubbleTv.text = "Page $targetPage / $totalPages"
            scrubBubbleTv.visibility = if (isTracking) View.VISIBLE else View.GONE
            if (!isTracking) {
                currentPage = targetPage
                updatePageIndicator(targetPage, totalPages)
                webView.evaluateJavascript("window.mcGoToPage && window.mcGoToPage($targetPage);", null)
            }
        }

        // Add the 5 crisp icons to bottom frosted bar (matching Horimiya reference layout)
        bottomBar.addView(makeToolbarBtn(VectorIcon.ORIENTATION) { openReadingModeSheet() })
        bottomBar.addView(makeToolbarBtn(VectorIcon.CROP) { openFitModeSheet() })
        bottomBar.addView(makeToolbarBtn(VectorIcon.CHAPTERS) { openChapterListSheet() })
        bottomBar.addView(makeToolbarBtn(VectorIcon.FILTERS) { openDisplayFiltersSheet() })
        bottomBar.addView(makeToolbarBtn(VectorIcon.SETTINGS) { openQuickSettingsSheet() })

        bottomWrapper.addView(scrubberRow)
        bottomWrapper.addView(bottomBar)

        root.addView(
            topHud,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.TOP
            )
        )
        root.addView(
            bottomWrapper,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM
            )
        )
        root.addView(
            cornerPagePill,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            ).apply { bottomMargin = navBarH + dp(hostContext, 10) }
        )
        root.addView(
            scrubBubbleTv,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            ).apply { bottomMargin = navBarH + dp(hostContext, 132) }
        )
        root.addView(
            loadingOverlay,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        )

        // JavaScript <-> Kotlin Bridge
        webView.addJavascriptInterface(object {
            @JavascriptInterface
            fun onToggleHud() {
                scope.launch { setHudVisible(!hudVisible) }
            }

            @JavascriptInterface
            fun onPageChanged(page: Int, total: Int) {
                scope.launch { updatePageIndicator(page, total) }
            }

            @JavascriptInterface
            fun onNextChapter() {
                scope.launch { loadChapterIntoReader(session.currentChapterIndex + 1) }
            }

            @JavascriptInterface
            fun onPrevChapter() {
                scope.launch { loadChapterIntoReader(session.currentChapterIndex - 1) }
            }

            @JavascriptInterface
            fun onAdjustBrightness(delta: Float) {
                scope.launch {
                    val base = if (config.brightness < 0f) 0.5f else config.brightness
                    val next = (base + delta).coerceIn(0.05f, 1.0f)
                    config = config.copy(brightness = next)
                    prefs.saveReaderConfig(config)
                    applyWindowBrightness(next)
                }
            }

            @JavascriptInterface
            fun onOpenChapters() {
                scope.launch { openChapterListSheet() }
            }

            @JavascriptInterface
            fun onOpenSettings() {
                scope.launch { openQuickSettingsSheet() }
            }
        }, "MCBridge")

        webView.webViewClient = object : WebViewClient() {
            override fun shouldInterceptRequest(
                view: WebView?,
                request: WebResourceRequest?
            ): WebResourceResponse? {
                val uri = request?.url ?: return null
                if (uri.host == "mangacloud.local" && uri.path == "/img") {
                    val token = uri.getQueryParameter("t") ?: return null
                    val forceReload = uri.getQueryParameter("r") != null
                    val cached = fetchAndCacheSync(token, forceReload = forceReload) ?: return null
                    return WebResourceResponse(cached.mime, null, ByteArrayInputStream(cached.bytes))
                }
                return super.shouldInterceptRequest(view, request)
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                val pagesJson = buildProxyPagesJson(initialPages)
                val hasPrev = session.currentChapterIndex > 0
                val hasNext = session.currentChapterIndex < session.chapters.lastIndex
                pushConfigToWebView()
                webView.evaluateJavascript(
                    "window.mcLoadChapter && window.mcLoadChapter($pagesJson, $hasPrev, $hasNext);",
                    null
                )
                prefetchAround(1)
            }
        }

        // Volume keys turn pages when enabled
        dialog.setOnKeyListener { _, keyCode, event ->
            if (config.volumeKeysEnabled && event.action == KeyEvent.ACTION_DOWN) {
                when (keyCode) {
                    KeyEvent.KEYCODE_VOLUME_DOWN -> {
                        webView.evaluateJavascript("window.mcNextPage && window.mcNextPage();", null)
                        return@setOnKeyListener true
                    }
                    KeyEvent.KEYCODE_VOLUME_UP -> {
                        webView.evaluateJavascript("window.mcPrevPage && window.mcPrevPage();", null)
                        return@setOnKeyListener true
                    }
                }
            }
            false
        }

        dialog.setOnDismissListener {
            scope.cancel()
            proxyMap.clear()
            pageCache.evictAll()
            webView.destroy()
        }

        dialog.setContentView(root)
        dialog.window?.setLayout(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.MATCH_PARENT
        )
        setHudVisible(true)
        webView.loadDataWithBaseURL("https://mangacloud.local/", READER_HTML, "text/html", "UTF-8", null)
        dialog.show()
    }

    private fun downloadWithRetry(pageItem: MangaPageItem): CachedPage? {
        for (attempt in 0..2) {
            val result = runCatching {
                val reqBuilder = Request.Builder().url(pageItem.imageUrl)
                pageItem.headers.forEach { (k, v) -> reqBuilder.header(k, v) }
                app.baseClient.newCall(reqBuilder.build()).execute().use { resp ->
                    if (!resp.isSuccessful) return@runCatching null
                    val bytes = resp.body?.bytes() ?: return@runCatching null
                    if (bytes.isEmpty()) return@runCatching null
                    val mime = resp.header("Content-Type")?.substringBefore(";")?.trim()
                        ?.takeIf { it.startsWith("image/") } ?: "image/jpeg"
                    CachedPage(mime, bytes)
                }
            }.getOrNull()
            if (result != null) return result
            if (attempt < 2) {
                runCatching { Thread.sleep(250L * (attempt + 1)) }
            }
        }
        return null
    }

    private fun getSystemBarHeight(ctx: Context, name: String, fallback: Int): Int {
        val resId = ctx.resources.getIdentifier(name, "dimen", "android")
        return if (resId > 0) ctx.resources.getDimensionPixelSize(resId) else fallback
    }

    private fun dp(ctx: Context, v: Int): Int =
        TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP,
            v.toFloat(),
            ctx.resources.displayMetrics
        ).toInt()

    // ── CUSTOM DOTTED MATERIAL-3 SCRUBBER (Matching Horimiya Reference) ──────
    private class MangaScrubberView(context: Context) : View(context) {
        private var total = 1
        private var current = 1
        private var dragging = false
        var onScrub: ((page: Int, isTracking: Boolean) -> Unit)? = null

        private val activePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#8AB4F8")
            style = Paint.Style.FILL
        }
        private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#353C4A")
            style = Paint.Style.FILL
        }
        private val dotActivePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#1D2636")
            style = Paint.Style.FILL
        }
        private val dotInactivePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#9BA8BD")
            style = Paint.Style.FILL
        }
        private val handlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#A8C7FA")
            style = Paint.Style.FILL
        }
        private val rect = RectF()

        fun setRange(totalPages: Int, currentPage: Int) {
            total = totalPages.coerceAtLeast(1)
            if (!dragging) {
                current = currentPage.coerceIn(1, total)
                invalidate()
            }
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val padX = dp(context, 10).toFloat()
            val w = (width - padX * 2).coerceAtLeast(1f)
            val cy = height / 2f
            val trackH = dp(context, 14).toFloat()
            val radius = trackH / 2f
            val ratio = if (total <= 1) 1f else (current - 1).toFloat() / (total - 1).toFloat()
            val thumbX = padX + w * ratio

            // Background pill track
            rect.set(padX, cy - radius, padX + w, cy + radius)
            canvas.drawRoundRect(rect, radius, radius, trackPaint)

            // Active filled pill track on the left
            val activeEnd = (thumbX - dp(context, 5)).coerceAtLeast(padX + trackH)
            rect.set(padX, cy - radius, activeEnd.coerceAtMost(padX + w), cy + radius)
            canvas.drawRoundRect(rect, radius, radius, activePaint)

            // Discrete dots along track (cap at 14 visual dots for clean spacing)
            val dotCount = total.coerceIn(2, 14)
            val dotR = dp(context, 2).toFloat()
            for (i in 0 until dotCount) {
                val frac = i.toFloat() / (dotCount - 1).toFloat()
                val dx = padX + radius + (w - trackH) * frac
                if (kotlin.math.abs(dx - thumbX) < dp(context, 7)) continue
                canvas.drawCircle(dx, cy, dotR, if (dx < thumbX) dotActivePaint else dotInactivePaint)
            }

            // Crisp vertical capsule thumb handle
            val handleW = dp(context, 4).toFloat()
            val handleH = dp(context, 24).toFloat()
            rect.set(thumbX - handleW / 2f, cy - handleH / 2f, thumbX + handleW / 2f, cy + handleH / 2f)
            canvas.drawRoundRect(rect, handleW / 2f, handleW / 2f, handlePaint)
        }

        @SuppressLint("ClickableViewAccessibility")
        override fun onTouchEvent(event: MotionEvent): Boolean {
            val padX = dp(context, 10).toFloat()
            val w = (width - padX * 2).coerceAtLeast(1f)
            val frac = ((event.x - padX) / w).coerceIn(0f, 1f)
            val target = if (total <= 1) 1 else (1 + (frac * (total - 1)).roundToInt()).coerceIn(1, total)

            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    dragging = true
                    current = target
                    invalidate()
                    onScrub?.invoke(current, true)
                    return true
                }
                MotionEvent.ACTION_MOVE -> {
                    if (current != target) {
                        current = target
                        invalidate()
                        onScrub?.invoke(current, true)
                    }
                    return true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    dragging = false
                    current = target
                    invalidate()
                    onScrub?.invoke(current, false)
                    return true
                }
            }
            return super.onTouchEvent(event)
        }
    }

    // ── CRISP VECTOR ICONS DRAWN ON CANVAS (Zero external drawables needed) ──
    private enum class VectorIcon {
        BACK, BOOKMARK, MORE, CHEVRON_DOWN,
        SKIP_PREV, SKIP_NEXT,
        ORIENTATION, CROP, CHAPTERS, FILTERS, SETTINGS
    }

    private class VectorIconView(
        context: Context,
        private val icon: VectorIcon,
        tint: Int
    ) : View(context) {
        private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = tint
            style = Paint.Style.STROKE
            strokeWidth = dp(context, 2).toFloat()
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }
        private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = tint
            style = Paint.Style.FILL
        }
        private val path = Path()

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val cx = width / 2f
            val cy = height / 2f
            val s = dp(context, 9).toFloat()
            path.reset()

            when (icon) {
                VectorIcon.BACK -> {
                    canvas.drawLine(cx - s * 0.7f, cy, cx + s * 0.85f, cy, strokePaint)
                    path.moveTo(cx - s * 0.1f, cy - s * 0.65f)
                    path.lineTo(cx - s * 0.75f, cy)
                    path.lineTo(cx - s * 0.1f, cy + s * 0.65f)
                    canvas.drawPath(path, strokePaint)
                }
                VectorIcon.BOOKMARK -> {
                    path.moveTo(cx - s * 0.55f, cy - s * 0.85f)
                    path.lineTo(cx + s * 0.55f, cy - s * 0.85f)
                    path.lineTo(cx + s * 0.55f, cy + s * 0.85f)
                    path.lineTo(cx, cy + s * 0.42f)
                    path.lineTo(cx - s * 0.55f, cy + s * 0.85f)
                    path.close()
                    canvas.drawPath(path, strokePaint)
                }
                VectorIcon.MORE -> {
                    val r = dp(context, 2).toFloat()
                    canvas.drawCircle(cx, cy - s * 0.6f, r, fillPaint)
                    canvas.drawCircle(cx, cy, r, fillPaint)
                    canvas.drawCircle(cx, cy + s * 0.6f, r, fillPaint)
                }
                VectorIcon.CHEVRON_DOWN -> {
                    val c = dp(context, 5).toFloat()
                    path.moveTo(cx - c, cy - c * 0.35f)
                    path.lineTo(cx, cy + c * 0.45f)
                    path.lineTo(cx + c, cy - c * 0.35f)
                    canvas.drawPath(path, strokePaint)
                }
                VectorIcon.SKIP_PREV -> {
                    canvas.drawLine(cx - s * 0.55f, cy - s * 0.55f, cx - s * 0.55f, cy + s * 0.55f, strokePaint)
                    path.moveTo(cx + s * 0.55f, cy - s * 0.55f)
                    path.lineTo(cx - s * 0.25f, cy)
                    path.lineTo(cx + s * 0.55f, cy + s * 0.55f)
                    path.close()
                    canvas.drawPath(path, fillPaint)
                }
                VectorIcon.SKIP_NEXT -> {
                    canvas.drawLine(cx + s * 0.55f, cy - s * 0.55f, cx + s * 0.55f, cy + s * 0.55f, strokePaint)
                    path.moveTo(cx - s * 0.55f, cy - s * 0.55f)
                    path.lineTo(cx + s * 0.25f, cy)
                    path.lineTo(cx - s * 0.55f, cy + s * 0.55f)
                    path.close()
                    canvas.drawPath(path, fillPaint)
                }
                VectorIcon.ORIENTATION -> {
                    canvas.save()
                    canvas.rotate(-45f, cx, cy)
                    canvas.drawRoundRect(
                        RectF(cx - s * 0.48f, cy - s * 0.78f, cx + s * 0.48f, cy + s * 0.78f),
                        dp(context, 2).toFloat(), dp(context, 2).toFloat(), strokePaint
                    )
                    canvas.restore()
                    canvas.drawArc(
                        RectF(cx - s * 0.95f, cy - s * 0.95f, cx + s * 0.95f, cy + s * 0.95f),
                        -70f, 80f, false, strokePaint
                    )
                }
                VectorIcon.CROP -> {
                    canvas.drawLine(cx - s * 0.55f, cy - s * 0.85f, cx - s * 0.55f, cy + s * 0.55f, strokePaint)
                    canvas.drawLine(cx - s * 0.55f, cy + s * 0.55f, cx + s * 0.85f, cy + s * 0.55f, strokePaint)
                    canvas.drawLine(cx - s * 0.85f, cy - s * 0.55f, cx + s * 0.55f, cy - s * 0.55f, strokePaint)
                    canvas.drawLine(cx + s * 0.55f, cy - s * 0.55f, cx + s * 0.55f, cy + s * 0.85f, strokePaint)
                }
                VectorIcon.CHAPTERS -> {
                    for (dy in listOf(-s * 0.52f, 0f, s * 0.52f)) {
                        canvas.drawLine(cx - s * 0.72f, cy + dy, cx + s * 0.72f, cy + dy, strokePaint)
                    }
                }
                VectorIcon.FILTERS -> {
                    // 4-point sparkle star
                    path.moveTo(cx, cy - s * 0.85f)
                    path.quadTo(cx, cy, cx + s * 0.85f, cy)
                    path.quadTo(cx, cy, cx, cy + s * 0.85f)
                    path.quadTo(cx, cy, cx - s * 0.85f, cy)
                    path.quadTo(cx, cy, cx, cy - s * 0.85f)
                    path.close()
                    canvas.drawPath(path, fillPaint)
                    canvas.drawCircle(cx + s * 0.65f, cy - s * 0.65f, dp(context, 2).toFloat(), fillPaint)
                }
                VectorIcon.SETTINGS -> {
                    canvas.drawCircle(cx, cy, s * 0.34f, strokePaint)
                    canvas.drawCircle(cx, cy, s * 0.70f, strokePaint)
                    for (deg in 0 until 360 step 45) {
                        val rad = Math.toRadians(deg.toDouble())
                        val x1 = cx + (s * 0.70f * kotlin.math.cos(rad)).toFloat()
                        val y1 = cy + (s * 0.70f * kotlin.math.sin(rad)).toFloat()
                        val x2 = cx + (s * 0.94f * kotlin.math.cos(rad)).toFloat()
                        val y2 = cy + (s * 0.94f * kotlin.math.sin(rad)).toFloat()
                        canvas.drawLine(x1, y1, x2, y2, strokePaint)
                    }
                }
            }
        }
    }

    private const val READER_HTML = """
<!DOCTYPE html>
<html>
<head>
<meta charset="utf-8" />
<meta name="viewport" content="width=device-width,initial-scale=1,maximum-scale=1,user-scalable=no" />
<style>
  * { box-sizing: border-box; -webkit-tap-highlight-color: transparent; user-select: none; }
  html, body {
    margin: 0; padding: 0; width: 100%; height: 100%;
    background: #000; color: #fff; overflow: hidden;
    font-family: -apple-system, BlinkMacSystemFont, Roboto, sans-serif;
  }
  #stage {
    width: 100%; height: 100%; position: relative;
    overflow: hidden; touch-action: none;
    transition: filter 0.2s ease;
  }
  #stage.warm { filter: sepia(0.26) brightness(0.94); }
  #stage.invert { filter: invert(1) hue-rotate(180deg); }
  #canvas {
    width: 100%; height: 100%; transform-origin: 0 0;
  }
  .mode-webtoon #canvas {
    overflow-y: auto; overflow-x: hidden;
    -webkit-overflow-scrolling: touch;
    touch-action: pan-y pinch-zoom;
    display: flex; flex-direction: column; align-items: center;
    padding: 0;
  }
  .mode-webtoon .page-wrap {
    width: 100%; min-height: 240px; position: relative;
    display: flex; align-items: center; justify-content: center;
    margin: 0; background: #05070b;
  }
  .mode-webtoon .page-wrap.loaded { min-height: 0; background: #000; }

  .mode-paged #canvas {
    display: flex; align-items: center; justify-content: center;
    width: 100%; height: 100%;
  }
  .mode-paged .page-wrap {
    display: none; width: 100%; height: 100%; position: relative;
    align-items: center; justify-content: center;
  }
  .mode-paged .page-wrap.active { display: flex; }
  .mode-spread .page-wrap.active-pair { display: flex; width: 50%; }

  img.page-img {
    display: block; opacity: 0; transition: opacity 0.16s ease;
  }
  .page-wrap.loaded img.page-img { opacity: 1; }

  .fit-width img.page-img { width: 100%; height: auto; max-height: none; object-fit: contain; }
  .mode-paged.fit-width img.page-img { max-width: 100%; max-height: 100%; width: 100%; height: auto; }
  .fit-height img.page-img { height: 100vh; width: auto; max-width: 100%; object-fit: contain; }
  .fit-original img.page-img { width: auto; height: auto; max-width: none; }

  .page-status {
    position: absolute; inset: 0;
    display: flex; flex-direction: column; align-items: center; justify-content: center;
    gap: 10px; pointer-events: none;
  }
  .page-wrap.loaded .page-status { display: none; }
  .spinner {
    width: 30px; height: 30px; border-radius: 50%;
    border: 3px solid rgba(138, 180, 248, 0.2);
    border-top-color: #8ab4f8;
    animation: spin 0.75s linear infinite;
  }
  @keyframes spin { to { transform: rotate(360deg); } }
  .page-num-label { color: #7e8da3; font-size: 13px; font-weight: 600; }
  .retry-btn {
    pointer-events: auto; display: none;
    background: #1d2738; color: #8ab4f8; border: 1px solid #354969;
    border-radius: 10px; padding: 8px 16px; font-size: 13px; font-weight: 700;
  }
  .page-wrap.failed .spinner { display: none; }
  .page-wrap.failed .retry-btn { display: inline-block; }

  /* Chapter footer bar ONLY visible in Webtoon vertical scroll mode */
  .ch-nav-bar {
    display: none; width: 100%; padding: 28px 16px 96px 16px;
    gap: 12px; justify-content: center; background: #000;
  }
  .mode-webtoon .ch-nav-bar { display: flex; }
  .ch-btn {
    background: #181d27; color: #8ab4f8; border: 1px solid #2b364a;
    border-radius: 14px; padding: 12px 20px; font-weight: 700; font-size: 14px;
  }

  #toast {
    position: fixed; top: 88px; left: 50%; transform: translateX(-50%);
    background: rgba(20, 24, 32, 0.92); color: #a8c7fa;
    border: 1px solid #2e3b52; padding: 8px 14px; border-radius: 999px;
    font-size: 12px; font-weight: 700; opacity: 0; pointer-events: none;
    transition: opacity 0.16s ease; z-index: 40;
  }
  #toast.show { opacity: 1; }
</style>
</head>
<body>
<div id="stage" class="mode-webtoon fit-width">
  <div id="canvas"></div>
</div>
<div id="toast"></div>

<script>
const stage = document.getElementById('stage');
const canvas = document.getElementById('canvas');
const toastEl = document.getElementById('toast');

let pages = [];
let hasPrevCh = false;
let hasNextCh = false;
let currentPage = 1;
let cfg = { layout: 'webtoon', fit: 'width', tapZone: 'standard', warmth: false, invert: false };

let scale = 1, panX = 0, panY = 0;
let lastTapTime = 0, tapTimer = null;
let startTouches = [], startScale = 1, startPanX = 0, startPanY = 0;
let swipeStartX = 0, swipeStartY = 0, isEdgeBrightness = false, didMove = false;

function showToast(msg) {
  toastEl.textContent = msg;
  toastEl.classList.add('show');
  clearTimeout(showToast._t);
  showToast._t = setTimeout(() => toastEl.classList.remove('show'), 1300);
}

function applyTransform() {
  if (scale <= 1.01) { scale = 1; panX = 0; panY = 0; }
  canvas.style.transform = 'translate3d(' + panX + 'px,' + panY + 'px,0) scale(' + scale + ')';
}

function resetZoom() {
  scale = 1; panX = 0; panY = 0;
  applyTransform();
}
window.mcResetZoom = resetZoom;

window.mcApplyConfig = function(newCfg) {
  cfg = Object.assign(cfg, newCfg || {});
  stage.className = '';
  if (cfg.layout === 'webtoon') stage.classList.add('mode-webtoon');
  else if (cfg.layout === 'spread') stage.classList.add('mode-paged', 'mode-spread');
  else stage.classList.add('mode-paged');

  if (cfg.fit === 'height') stage.classList.add('fit-height');
  else if (cfg.fit === 'original') stage.classList.add('fit-original');
  else stage.classList.add('fit-width');

  if (cfg.warmth) stage.classList.add('warm');
  if (cfg.invert) stage.classList.add('invert');

  resetZoom();
  renderCurrentView(true);
  loadWindowAround(currentPage);
};

window.mcLoadChapter = function(newPages, prevFlag, nextFlag) {
  pages = newPages || [];
  hasPrevCh = !!prevFlag;
  hasNextCh = !!nextFlag;
  currentPage = 1;
  resetZoom();
  buildDom();
  renderCurrentView(true);
  loadWindowAround(1);
  if (cfg.layout === 'webtoon') canvas.scrollTop = 0;
};

window.mcGoToPage = function(p) {
  if (!pages.length) return;
  currentPage = Math.max(1, Math.min(pages.length, p));
  resetZoom();
  renderCurrentView(true);
  loadWindowAround(currentPage);
};

window.mcReloadCurrentPage = function() {
  const wrap = canvas.querySelector('.page-wrap[data-page="' + currentPage + '"]');
  if (wrap) reloadWrap(wrap, true);
};

window.mcNextPage = function() {
  if (cfg.layout === 'webtoon') {
    canvas.scrollBy({ top: stage.clientHeight * 0.85, behavior: 'smooth' });
    return;
  }
  const step = (cfg.layout === 'spread') ? 2 : 1;
  if (currentPage + step <= pages.length) {
    currentPage += step;
    resetZoom();
    renderCurrentView(false);
    loadWindowAround(currentPage);
    MCBridge.onPageChanged(currentPage, pages.length);
  } else if (hasNextCh) {
    showToast('Loading next chapter...');
    MCBridge.onNextChapter();
  } else {
    showToast('Last page');
  }
};

window.mcPrevPage = function() {
  if (cfg.layout === 'webtoon') {
    canvas.scrollBy({ top: -stage.clientHeight * 0.85, behavior: 'smooth' });
    return;
  }
  const step = (cfg.layout === 'spread') ? 2 : 1;
  if (currentPage - step >= 1) {
    currentPage = Math.max(1, currentPage - step);
    resetZoom();
    renderCurrentView(false);
    loadWindowAround(currentPage);
    MCBridge.onPageChanged(currentPage, pages.length);
  } else if (hasPrevCh) {
    showToast('Loading previous chapter...');
    MCBridge.onPrevChapter();
  } else {
    showToast('First page');
  }
};

function reloadWrap(wrap, forceBypass) {
  const img = wrap.querySelector('img.page-img');
  if (!img) return;
  const baseUrl = wrap.dataset.url;
  wrap.classList.remove('loaded', 'failed');
  wrap.dataset.requested = '1';
  img.src = forceBypass ? (baseUrl + '&r=' + Date.now()) : baseUrl;
}

function loadWindowAround(centerPage) {
  if (!pages.length) return;
  const start = Math.max(1, centerPage - 2);
  const end = Math.min(pages.length, centerPage + 4);
  for (let p = start; p <= end; p++) {
    const wrap = canvas.querySelector('.page-wrap[data-page="' + p + '"]');
    if (wrap && !wrap.dataset.requested) {
      reloadWrap(wrap, false);
    }
  }
}

function buildDom() {
  canvas.innerHTML = '';
  pages.forEach((p, idx) => {
    const pNum = idx + 1;
    const wrap = document.createElement('div');
    wrap.className = 'page-wrap';
    wrap.dataset.page = String(pNum);
    wrap.dataset.url = p.url;

    const status = document.createElement('div');
    status.className = 'page-status';
    const spin = document.createElement('div');
    spin.className = 'spinner';
    const lbl = document.createElement('div');
    lbl.className = 'page-num-label';
    lbl.textContent = 'Page ' + pNum;
    const retry = document.createElement('button');
    retry.className = 'retry-btn';
    retry.textContent = 'Tap to Retry';
    retry.onclick = (e) => {
      e.stopPropagation();
      reloadWrap(wrap, true);
    };
    status.appendChild(spin);
    status.appendChild(lbl);
    status.appendChild(retry);

    const img = document.createElement('img');
    img.className = 'page-img';
    img.alt = 'Page ' + pNum;
    img.onload = () => {
      wrap.classList.remove('failed');
      wrap.classList.add('loaded');
    };
    img.onerror = () => {
      wrap.classList.remove('loaded');
      wrap.classList.add('failed');
    };

    wrap.appendChild(img);
    wrap.appendChild(status);
    canvas.appendChild(wrap);
  });

  const nav = document.createElement('div');
  nav.className = 'ch-nav-bar';
  if (hasPrevCh) {
    const b1 = document.createElement('button');
    b1.className = 'ch-btn';
    b1.textContent = '◀ Previous Chapter';
    b1.onclick = () => MCBridge.onPrevChapter();
    nav.appendChild(b1);
  }
  if (hasNextCh) {
    const b2 = document.createElement('button');
    b2.className = 'ch-btn';
    b2.textContent = 'Next Chapter ▶';
    b2.onclick = () => MCBridge.onNextChapter();
    nav.appendChild(b2);
  }
  canvas.appendChild(nav);
}

function renderCurrentView(fromScrubber) {
  const wraps = canvas.querySelectorAll('.page-wrap');
  wraps.forEach((w, idx) => {
    w.classList.remove('active', 'active-pair');
    const pNum = idx + 1;
    if (cfg.layout === 'spread') {
      if (pNum === currentPage || pNum === currentPage + 1) {
        w.classList.add('active', 'active-pair');
      }
    } else if (cfg.layout !== 'webtoon') {
      if (pNum === currentPage) w.classList.add('active');
    }
  });
  if (cfg.layout === 'webtoon' && fromScrubber) {
    const target = wraps[currentPage - 1];
    if (target) target.scrollIntoView({ behavior: 'auto', block: 'start' });
  }
}

canvas.addEventListener('scroll', () => {
  if (cfg.layout !== 'webtoon' || !pages.length) return;
  const wraps = canvas.querySelectorAll('.page-wrap');
  const mid = canvas.scrollTop + stage.clientHeight * 0.35;
  for (let i = 0; i < wraps.length; i++) {
    const el = wraps[i];
    if (el.offsetTop + el.offsetHeight >= mid) {
      if (currentPage !== i + 1) {
        currentPage = i + 1;
        loadWindowAround(currentPage);
        MCBridge.onPageChanged(currentPage, pages.length);
      }
      break;
    }
  }
}, { passive: true });

function dist(t1, t2) {
  return Math.hypot(t2.clientX - t1.clientX, t2.clientY - t1.clientY);
}

stage.addEventListener('touchstart', (e) => {
  didMove = false;
  if (e.touches.length === 1) {
    const t = e.touches[0];
    swipeStartX = t.clientX;
    swipeStartY = t.clientY;
    startPanX = panX;
    startPanY = panY;
    isEdgeBrightness = (t.clientX < 28 || t.clientX > stage.clientWidth - 28);
  } else if (e.touches.length === 2) {
    startTouches = [e.touches[0], e.touches[1]];
    startScale = scale;
  }
}, { passive: true });

stage.addEventListener('touchmove', (e) => {
  if (e.touches.length === 2 && startTouches.length === 2) {
    didMove = true;
    const ratio = dist(e.touches[0], e.touches[1]) / dist(startTouches[0], startTouches[1]);
    scale = Math.max(1, Math.min(4.0, startScale * ratio));
    applyTransform();
    return;
  }
  if (e.touches.length === 1) {
    const t = e.touches[0];
    const dx = t.clientX - swipeStartX;
    const dy = t.clientY - swipeStartY;
    if (Math.hypot(dx, dy) > 10) didMove = true;
    if (isEdgeBrightness && Math.abs(dy) > Math.abs(dx) && Math.abs(dy) > 16) {
      const delta = -dy / stage.clientHeight * 0.6;
      swipeStartY = t.clientY;
      MCBridge.onAdjustBrightness(delta);
    } else if (scale > 1.05) {
      panX = startPanX + dx;
      panY = startPanY + dy;
      applyTransform();
    }
  }
}, { passive: true });

stage.addEventListener('touchend', (e) => {
  if (e.touches.length > 0) return;

  if (didMove && scale === 1 && cfg.layout !== 'webtoon' && !isEdgeBrightness) {
    const endX = (e.changedTouches[0] || {}).clientX || swipeStartX;
    const dx = endX - swipeStartX;
    if (Math.abs(dx) > 55) {
      const rtl = cfg.layout === 'rtl';
      if (dx < 0) { rtl ? window.mcPrevPage() : window.mcNextPage(); }
      else { rtl ? window.mcNextPage() : window.mcPrevPage(); }
      return;
    }
  }

  if (didMove) return;

  const now = Date.now();
  const touch = e.changedTouches[0];
  if (!touch) return;

  if (now - lastTapTime < 250) {
    clearTimeout(tapTimer);
    lastTapTime = 0;
    if (scale > 1.1) {
      resetZoom();
    } else {
      scale = 2.2;
      panX = (stage.clientWidth / 2 - touch.clientX) * 1.1;
      panY = (stage.clientHeight / 2 - touch.clientY) * 1.1;
      applyTransform();
    }
    return;
  }
  lastTapTime = now;

  tapTimer = setTimeout(() => {
    handleTapZone(touch.clientX / stage.clientWidth, touch.clientY / stage.clientHeight);
  }, 255);
});

function handleTapZone(nx, ny) {
  if (cfg.tapZone === 'off') {
    MCBridge.onToggleHud();
    return;
  }
  if (cfg.tapZone === 'l_shaped') {
    if (ny < 0.25 || nx > 0.66) window.mcNextPage();
    else if (nx < 0.33) window.mcPrevPage();
    else MCBridge.onToggleHud();
    return;
  }
  const rtl = (cfg.tapZone === 'manga_rtl') || (cfg.tapZone === 'standard' && cfg.layout === 'rtl');
  if (nx < 0.30) {
    rtl ? window.mcNextPage() : window.mcPrevPage();
  } else if (nx > 0.70) {
    rtl ? window.mcPrevPage() : window.mcNextPage();
  } else {
    MCBridge.onToggleHud();
  }
}
</script>
</body>
</html>
"""
}
