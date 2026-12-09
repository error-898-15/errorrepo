package com.errorrepo.mangacloud

import android.annotation.SuppressLint
import android.app.Dialog
import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.Window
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
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import com.lagradost.cloudstream3.app
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap

/**
 * Fullscreen Manga Player / Reader launched from CloudStream's chapter playback lifecycle.
 * Uses an OkHttp header-proxied WebView canvas with native Volume-Key navigation,
 * animated HUD bars, SeekBar scrubber, Webtoon/LTR/RTL/Spread layouts,
 * 3x3 tap zones, double-tap focal zoom, pinch-to-zoom, edge brightness swipe, and long-press menu.
 */
object MangaReaderPlayer {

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
        var currentPage = 1
        var totalPages = initialPages.size.coerceAtLeast(1)
        var hudVisible = true

        // Map proxy token -> original MangaPageItem so OkHttp fetches with source headers/Referer
        val proxyMap = ConcurrentHashMap<String, MangaPageItem>()

        val dialog = Dialog(hostContext, android.R.style.Theme_Black_NoTitleBar_Fullscreen).apply {
            requestWindowFeature(Window.FEATURE_NO_TITLE)
            window?.setBackgroundDrawable(ColorDrawable(Color.BLACK))
            window?.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            if (config.brightness in 0.05f..1.0f) {
                window?.let { w ->
                    val lp = w.attributes
                    lp.screenBrightness = config.brightness
                    w.attributes = lp
                }
            }
        }

        val root = FrameLayout(hostContext).apply {
            setBackgroundColor(Color.BLACK)
        }

        val webView = WebView(hostContext).apply {
            setBackgroundColor(Color.BLACK)
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.useWideViewPort = true
            settings.loadWithOverviewMode = true
            settings.builtInZoomControls = false
            settings.displayZoomControls = false
            settings.mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
            settings.cacheMode = WebSettings.LOAD_DEFAULT
        }

        val loadingOverlay = FrameLayout(hostContext).apply {
            setBackgroundColor(Color.parseColor("#99000000"))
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

        // --- Top & Bottom HUD Bars ---
        val topHud = LinearLayout(hostContext).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM,
                intArrayOf(Color.parseColor("#E606090F"), Color.parseColor("#0006090F"))
            )
            setPadding(dp(hostContext, 12), dp(hostContext, 14), dp(hostContext, 12), dp(hostContext, 20))
        }

        val backBtn = hudButton(hostContext, "✕") { dialog.dismiss() }
        val titleCol = LinearLayout(hostContext).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            setPadding(dp(hostContext, 10), 0, dp(hostContext, 10), 0)
        }
        val mangaTitleTv = TextView(hostContext).apply {
            text = session.mangaTitle
            setTextColor(Color.WHITE)
            typeface = Typeface.DEFAULT_BOLD
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            maxLines = 1
        }
        val chapterTitleTv = TextView(hostContext).apply {
            text = session.chapters.getOrNull(session.currentChapterIndex)?.name ?: "Chapter"
            setTextColor(Color.parseColor("#5CC8F2"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            maxLines = 1
        }
        titleCol.addView(mangaTitleTv)
        titleCol.addView(chapterTitleTv)

        val pageBadgeTv = TextView(hostContext).apply {
            text = "1 / $totalPages"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = Typeface.DEFAULT_BOLD
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#243247"))
                cornerRadius = dp(hostContext, 10).toFloat()
            }
            setPadding(dp(hostContext, 10), dp(hostContext, 6), dp(hostContext, 10), dp(hostContext, 6))
        }

        topHud.addView(backBtn)
        topHud.addView(titleCol)
        topHud.addView(pageBadgeTv)

        val bottomHud = LinearLayout(hostContext).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable(
                GradientDrawable.Orientation.BOTTOM_TOP,
                intArrayOf(Color.parseColor("#F206090F"), Color.parseColor("#0006090F"))
            )
            setPadding(dp(hostContext, 14), dp(hostContext, 20), dp(hostContext, 14), dp(hostContext, 14))
        }

        val seekRow = LinearLayout(hostContext).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val seekLeftTv = TextView(hostContext).apply {
            text = "1"
            setTextColor(Color.parseColor("#94A3B8"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
        }
        val seekBar = SeekBar(hostContext).apply {
            max = (totalPages - 1).coerceAtLeast(0)
            progress = 0
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        val seekRightTv = TextView(hostContext).apply {
            text = "$totalPages"
            setTextColor(Color.parseColor("#94A3B8"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
        }
        seekRow.addView(seekLeftTv)
        seekRow.addView(seekBar)
        seekRow.addView(seekRightTv)

        val controlsRow = LinearLayout(hostContext).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(0, dp(hostContext, 10), 0, 0)
        }

        fun updatePageIndicator(page: Int, total: Int) {
            currentPage = page.coerceIn(1, total.coerceAtLeast(1))
            totalPages = total.coerceAtLeast(1)
            pageBadgeTv.text = "$currentPage / $totalPages"
            seekRightTv.text = "$totalPages"
            seekBar.max = (totalPages - 1).coerceAtLeast(0)
            seekBar.progress = (currentPage - 1).coerceAtLeast(0)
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
            pages.forEachIndexed { idx, item ->
                val token = "p_${System.currentTimeMillis()}_$idx"
                proxyMap[token] = item
                val proxyUrl = "https://mangacloud.local/img?t=${URLEncoder.encode(token, "UTF-8")}"
                arr.put(JSONObject().apply {
                    put("index", idx + 1)
                    put("url", proxyUrl)
                    put("rawUrl", item.imageUrl)
                })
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
                chapterTitleTv.text = session.chapters[targetIndex].name
                updatePageIndicator(1, pages.size)
                val pagesJson = buildProxyPagesJson(pages)
                val hasPrev = targetIndex > 0
                val hasNext = targetIndex < session.chapters.lastIndex
                webView.evaluateJavascript(
                    "window.mcLoadChapter && window.mcLoadChapter($pagesJson, $hasPrev, $hasNext);",
                    null
                )
            }
        }

        val prevChBtn = hudPill(hostContext, "◀ Ch") {
            loadChapterIntoReader(session.currentChapterIndex - 1)
        }
        val layoutBtn = hudPill(hostContext, config.layoutMode.label) { btn ->
            val modes = ReaderLayoutMode.values()
            val next = modes[(modes.indexOf(config.layoutMode) + 1) % modes.size]
            config = config.copy(layoutMode = next)
            prefs.saveReaderConfig(config)
            btn.text = next.label
            pushConfigToWebView()
        }
        val fitBtn = hudPill(hostContext, config.fitMode.label) { btn ->
            val fits = ReaderFitMode.values()
            val next = fits[(fits.indexOf(config.fitMode) + 1) % fits.size]
            config = config.copy(fitMode = next)
            prefs.saveReaderConfig(config)
            btn.text = next.label
            pushConfigToWebView()
        }
        val filterBtn = hudPill(hostContext, "Filter") {
            config = when {
                !config.eyeCareWarmth && !config.invertColors -> config.copy(eyeCareWarmth = true)
                config.eyeCareWarmth && !config.invertColors -> config.copy(eyeCareWarmth = false, invertColors = true)
                else -> config.copy(eyeCareWarmth = false, invertColors = false)
            }
            prefs.saveReaderConfig(config)
            pushConfigToWebView()
            val label = when {
                config.eyeCareWarmth -> "Eye-Care Warm On"
                config.invertColors -> "Inverted Colors On"
                else -> "Filters Reset"
            }
            Toast.makeText(hostContext, label, Toast.LENGTH_SHORT).show()
        }
        val nextChBtn = hudPill(hostContext, "Ch ▶") {
            loadChapterIntoReader(session.currentChapterIndex + 1)
        }

        controlsRow.addView(prevChBtn)
        controlsRow.addView(layoutBtn)
        controlsRow.addView(fitBtn)
        controlsRow.addView(filterBtn)
        controlsRow.addView(nextChBtn)

        bottomHud.addView(seekRow)
        bottomHud.addView(controlsRow)

        seekBar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                if (fromUser) {
                    val target = progress + 1
                    pageBadgeTv.text = "$target / $totalPages"
                    webView.evaluateJavascript("window.mcJumpToPage && window.mcJumpToPage($target);", null)
                }
            }
            override fun onStartTrackingTouch(sb: SeekBar?) {}
            override fun onStopTrackingTouch(sb: SeekBar?) {}
        })

        // --- JS Bridge ---
        val bridgeObj = object {
            @JavascriptInterface
            fun onToggleHud() {
                scope.launch {
                    hudVisible = !hudVisible
                    val vis = if (hudVisible) View.VISIBLE else View.GONE
                    topHud.visibility = vis
                    bottomHud.visibility = vis
                }
            }

            @JavascriptInterface
            fun onPageChanged(page: Int, total: Int) {
                scope.launch { updatePageIndicator(page, total) }
            }

            @JavascriptInterface
            fun onAdjustBrightness(delta: Float) {
                scope.launch {
                    val w = dialog.window ?: return@launch
                    val attrs = w.attributes
                    val cur = if (attrs.screenBrightness < 0f) 0.5f else attrs.screenBrightness
                    val updated = (cur + delta).coerceIn(0.05f, 1.0f)
                    attrs.screenBrightness = updated
                    w.attributes = attrs
                    config = config.copy(brightness = updated)
                    prefs.saveReaderConfig(config)
                }
            }

            @JavascriptInterface
            fun onPrevChapter() {
                scope.launch { loadChapterIntoReader(session.currentChapterIndex - 1) }
            }

            @JavascriptInterface
            fun onNextChapter() {
                scope.launch { loadChapterIntoReader(session.currentChapterIndex + 1) }
            }

            @JavascriptInterface
            fun onCycleFit() {
                scope.launch { fitBtn.performClick() }
            }

            @JavascriptInterface
            fun onCycleLayout() {
                scope.launch { layoutBtn.performClick() }
            }
        }
        webView.addJavascriptInterface(bridgeObj, "MCBridge")

        // Intercept proxied image URLs and fetch via OkHttp with custom source headers
        webView.webViewClient = object : WebViewClient() {
            override fun shouldInterceptRequest(
                view: WebView?,
                request: WebResourceRequest?
            ): WebResourceResponse? {
                val uri = request?.url ?: return super.shouldInterceptRequest(view, request)
                if (uri.host == "mangacloud.local" && uri.path == "/img") {
                    val token = uri.getQueryParameter("t") ?: return null
                    val pageItem = proxyMap[token] ?: return null
                    return fetchProxiedImage(pageItem)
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
            }
        }

        // Volume key page turning
        dialog.setOnKeyListener { _, keyCode, event ->
            if (!config.volumeKeysEnabled) return@setOnKeyListener false
            if (event.action == KeyEvent.ACTION_DOWN) {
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
            webView.destroy()
            scope.cancel()
        }

        root.addView(
            webView,
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        )
        root.addView(
            topHud,
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP)
        )
        root.addView(
            bottomHud,
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM)
        )
        root.addView(loadingOverlay)

        dialog.setContentView(root)
        dialog.window?.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        webView.loadDataWithBaseURL("https://mangacloud.local/", READER_HTML, "text/html", "UTF-8", null)
        dialog.show()
    }

    private fun fetchProxiedImage(pageItem: MangaPageItem): WebResourceResponse? {
        return runCatching {
            val reqBuilder = Request.Builder().url(pageItem.imageUrl)
            pageItem.headers.forEach { (k, v) -> reqBuilder.header(k, v) }
            val resp = app.baseClient.newCall(reqBuilder.build()).execute()
            if (!resp.isSuccessful) return null
            val bytes = resp.body?.bytes() ?: return null
            val mime = resp.header("Content-Type")?.substringBefore(";")?.trim() ?: "image/jpeg"
            WebResourceResponse(mime, null, ByteArrayInputStream(bytes))
        }.getOrNull()
    }

    private fun hudButton(ctx: Context, text: String, onClick: () -> Unit): TextView =
        TextView(ctx).apply {
            this.text = text
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#1D283A"))
                cornerRadius = dp(ctx, 12).toFloat()
            }
            setPadding(dp(ctx, 12), dp(ctx, 7), dp(ctx, 12), dp(ctx, 7))
            setOnClickListener { onClick() }
        }

    private fun hudPill(ctx: Context, label: String, onClick: (TextView) -> Unit): TextView =
        TextView(ctx).apply {
            text = label
            setTextColor(Color.parseColor("#E2E8F0"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            typeface = Typeface.DEFAULT_BOLD
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#162030"))
                cornerRadius = dp(ctx, 10).toFloat()
                setStroke(dp(ctx, 1), Color.parseColor("#2A3B54"))
            }
            setPadding(dp(ctx, 10), dp(ctx, 7), dp(ctx, 10), dp(ctx, 7))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                marginStart = dp(ctx, 4)
                marginEnd = dp(ctx, 4)
            }
            setOnClickListener { onClick(this) }
        }

    private fun dp(ctx: Context, v: Int): Int =
        TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP,
            v.toFloat(),
            ctx.resources.displayMetrics
        ).toInt()

    // Self-contained HTML5 + Touch Gesture Manga Reader Engine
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
  #stage.warm { filter: sepia(0.28) brightness(0.94); }
  #stage.invert { filter: invert(1) hue-rotate(180deg); }
  #canvas {
    width: 100%; height: 100%; transform-origin: 0 0;
  }
  /* Webtoon mode */
  .mode-webtoon #canvas {
    overflow-y: auto; overflow-x: hidden;
    -webkit-overflow-scrolling: touch;
    touch-action: pan-y pinch-zoom;
    display: flex; flex-direction: column; align-items: center;
    padding: 56px 0 80px 0;
  }
  .mode-webtoon .page-wrap { width: 100%; display: flex; justify-content: center; margin: 0; }
  /* Paged LTR / RTL / Spread */
  .mode-paged #canvas {
    display: flex; align-items: center; justify-content: center;
    width: 100%; height: 100%;
  }
  .mode-paged .page-wrap {
    display: none; width: 100%; height: 100%;
    align-items: center; justify-content: center;
  }
  .mode-paged .page-wrap.active { display: flex; }
  .mode-spread .page-wrap.active-pair { display: flex; width: 50%; }

  img.page-img { display: block; transition: opacity 0.2s ease; }
  .fit-width img.page-img { width: 100%; height: auto; max-height: none; object-fit: contain; }
  .mode-paged.fit-width img.page-img { max-width: 100%; max-height: 100%; width: 100%; height: auto; }
  .fit-height img.page-img { height: 100vh; width: auto; max-width: 100%; object-fit: contain; }
  .fit-original img.page-img { width: auto; height: auto; max-width: none; }

  .ch-nav-bar {
    width: 100%; padding: 20px 16px; display: flex; gap: 12px; justify-content: center;
  }
  .ch-btn {
    background: #141c29; color: #5cc8f2; border: 1px solid #26354d;
    border-radius: 12px; padding: 12px 18px; font-weight: 700; font-size: 14px;
  }
  #toast {
    position: fixed; top: 72px; left: 50%; transform: translateX(-50%);
    background: rgba(15, 23, 36, 0.92); color: #7dd3fc;
    border: 1px solid #2c415e; padding: 8px 14px; border-radius: 999px;
    font-size: 12px; font-weight: 700; opacity: 0; pointer-events: none;
    transition: opacity 0.18s ease; z-index: 40;
  }
  #toast.show { opacity: 1; }
  #contextMenu {
    position: fixed; inset: 0; background: rgba(0,0,0,0.68);
    display: none; align-items: center; justify-content: center; z-index: 50;
  }
  #contextMenu.open { display: flex; }
  .menu-box {
    width: 82%; max-width: 320px; background: #111824;
    border: 1px solid #28364d; border-radius: 18px; padding: 14px;
    display: flex; flex-direction: column; gap: 8px;
  }
  .menu-item {
    background: #172030; color: #e2e8f0; border-radius: 10px;
    padding: 12px; font-size: 14px; font-weight: 600; text-align: center;
  }
</style>
</head>
<body>
<div id="stage" class="mode-webtoon fit-width">
  <div id="canvas"></div>
</div>
<div id="toast"></div>
<div id="contextMenu" onclick="this.classList.remove('open')">
  <div class="menu-box" onclick="event.stopPropagation()">
    <div class="menu-item" onclick="reloadVisiblePage()">Reload Current Page</div>
    <div class="menu-item" onclick="MCBridge.onCycleLayout(); closeMenu();">Switch Reading Mode</div>
    <div class="menu-item" onclick="MCBridge.onCycleFit(); closeMenu();">Cycle Image Fit Mode</div>
    <div class="menu-item" onclick="resetZoom(); closeMenu();">Reset Zoom (1.0x)</div>
    <div class="menu-item" onclick="closeMenu()" style="color:#94a3b8;">Close</div>
  </div>
</div>

<script>
const stage = document.getElementById('stage');
const canvas = document.getElementById('canvas');
const toastEl = document.getElementById('toast');
const ctxMenu = document.getElementById('contextMenu');

let pages = [];
let hasPrevCh = false;
let hasNextCh = false;
let currentPage = 1;
let cfg = { layout: 'webtoon', fit: 'width', tapZone: 'standard', warmth: false, invert: false };

// Transform state for Pinch-to-Zoom & Double-Tap Zoom
let scale = 1, panX = 0, panY = 0;
let lastTapTime = 0, tapTimer = null, longPressTimer = null;
let startTouches = [], startScale = 1, startPanX = 0, startPanY = 0;
let swipeStartX = 0, swipeStartY = 0, isEdgeBrightness = false, didMove = false;

function showToast(msg) {
  toastEl.textContent = msg;
  toastEl.classList.add('show');
  clearTimeout(showToast._t);
  showToast._t = setTimeout(() => toastEl.classList.remove('show'), 1100);
}
function closeMenu() { ctxMenu.classList.remove('open'); }
function applyTransform() {
  const maxX = Math.max(0, (stage.clientWidth * (scale - 1)) / 2);
  const maxY = Math.max(0, (stage.clientHeight * (scale - 1)) / 2);
  panX = Math.max(-maxX, Math.min(maxX, panX));
  panY = Math.max(-maxY, Math.min(maxY, panY));
  canvas.style.transform = scale === 1
    ? 'none'
    : 'translate3d(' + panX + 'px,' + panY + 'px,0) scale(' + scale + ')';
}
function resetZoom() {
  scale = 1; panX = 0; panY = 0;
  applyTransform();
}

window.mcApplyConfig = function(newCfg) {
  cfg = Object.assign(cfg, newCfg);
  stage.classList.remove('mode-webtoon', 'mode-paged', 'mode-spread', 'fit-width', 'fit-height', 'fit-original', 'warm', 'invert');
  if (cfg.layout === 'webtoon') stage.classList.add('mode-webtoon');
  else if (cfg.layout === 'spread') stage.classList.add('mode-paged', 'mode-spread');
  else stage.classList.add('mode-paged');
  stage.classList.add('fit-' + cfg.fit);
  if (cfg.warmth) stage.classList.add('warm');
  if (cfg.invert) stage.classList.add('invert');
  resetZoom();
  renderCurrentView();
};

window.mcLoadChapter = function(list, prevCh, nextCh) {
  pages = list || [];
  hasPrevCh = !!prevCh;
  hasNextCh = !!nextCh;
  currentPage = 1;
  resetZoom();
  buildDom();
  renderCurrentView();
  preloadAround(1);
};

window.mcJumpToPage = function(p) {
  if (!pages.length) return;
  currentPage = Math.max(1, Math.min(pages.length, p));
  renderCurrentView(true);
  preloadAround(currentPage);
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
    renderCurrentView();
    preloadAround(currentPage);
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
    renderCurrentView();
    preloadAround(currentPage);
    MCBridge.onPageChanged(currentPage, pages.length);
  } else if (hasPrevCh) {
    showToast('Loading previous chapter...');
    MCBridge.onPrevChapter();
  } else {
    showToast('First page');
  }
};

function buildDom() {
  canvas.innerHTML = '';
  pages.forEach((p, idx) => {
    const wrap = document.createElement('div');
    wrap.className = 'page-wrap';
    wrap.dataset.page = String(idx + 1);
    const img = document.createElement('img');
    img.className = 'page-img';
    img.alt = 'Page ' + (idx + 1);
    img.loading = 'eager';
    img.src = p.url;
    wrap.appendChild(img);
    canvas.appendChild(wrap);
  });
  const nav = document.createElement('div');
  nav.className = 'ch-nav-bar';
  if (hasPrevCh) {
    const b1 = document.createElement('button');
    b1.className = 'ch-btn'; b1.textContent = '◀ Previous Chapter';
    b1.onclick = () => MCBridge.onPrevChapter();
    nav.appendChild(b1);
  }
  if (hasNextCh) {
    const b2 = document.createElement('button');
    b2.className = 'ch-btn'; b2.textContent = 'Next Chapter ▶';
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

function preloadAround(p) {
  for (let i = p; i < Math.min(pages.length, p + 5); i++) {
    const pre = new Image();
    pre.src = pages[i].url;
  }
}

function reloadVisiblePage() {
  const wrap = canvas.querySelector('.page-wrap[data-page="' + currentPage + '"] img');
  if (wrap) {
    const base = wrap.src.split('&r=')[0];
    wrap.src = base + '&r=' + Date.now();
    showToast('Reloading page ' + currentPage);
  }
  closeMenu();
}

// Track Webtoon scroll position -> page indicator
canvas.addEventListener('scroll', () => {
  if (cfg.layout !== 'webtoon' || !pages.length) return;
  const wraps = canvas.querySelectorAll('.page-wrap');
  const mid = canvas.scrollTop + stage.clientHeight * 0.35;
  for (let i = 0; i < wraps.length; i++) {
    const el = wraps[i];
    if (el.offsetTop + el.offsetHeight >= mid) {
      if (currentPage !== i + 1) {
        currentPage = i + 1;
        preloadAround(currentPage);
        MCBridge.onPageChanged(currentPage, pages.length);
      }
      break;
    }
  }
}, { passive: true });

// Custom Touch Gesture Engine (Tap Zones, Double-Tap Zoom, Pinch/Pan, Brightness Edge Swipe, Long-Press)
function dist(t1, t2) {
  return Math.hypot(t2.clientX - t1.clientX, t2.clientY - t1.clientY);
}

stage.addEventListener('touchstart', (e) => {
  didMove = false;
  clearTimeout(longPressTimer);
  if (e.touches.length === 1) {
    const t = e.touches[0];
    swipeStartX = t.clientX;
    swipeStartY = t.clientY;
    startPanX = panX;
    startPanY = panY;
    isEdgeBrightness = (t.clientX < 36 || t.clientX > stage.clientWidth - 36);
    longPressTimer = setTimeout(() => {
      if (!didMove) ctxMenu.classList.add('open');
    }, 520);
  } else if (e.touches.length === 2) {
    startTouches = [e.touches[0], e.touches[1]];
    startScale = scale;
  }
}, { passive: true });

stage.addEventListener('touchmove', (e) => {
  if (e.touches.length === 2 && startTouches.length === 2) {
    didMove = true;
    clearTimeout(longPressTimer);
    const ratio = dist(e.touches[0], e.touches[1]) / dist(startTouches[0], startTouches[1]);
    scale = Math.max(1, Math.min(4.0, startScale * ratio));
    applyTransform();
    return;
  }
  if (e.touches.length === 1) {
    const t = e.touches[0];
    const dx = t.clientX - swipeStartX;
    const dy = t.clientY - swipeStartY;
    if (Math.hypot(dx, dy) > 10) {
      didMove = true;
      clearTimeout(longPressTimer);
    }
    if (isEdgeBrightness && Math.abs(dy) > Math.abs(dx) && Math.abs(dy) > 16) {
      const delta = -dy / stage.clientHeight * 0.6;
      swipeStartY = t.clientY;
      MCBridge.onAdjustBrightness(delta);
      showToast('Brightness adjusted');
    } else if (scale > 1.05) {
      panX = startPanX + dx;
      panY = startPanY + dy;
      applyTransform();
    }
  }
}, { passive: true });

stage.addEventListener('touchend', (e) => {
  clearTimeout(longPressTimer);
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

  if (now - lastTapTime < 260) {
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
  }, 265);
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
