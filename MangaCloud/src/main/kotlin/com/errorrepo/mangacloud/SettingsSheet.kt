package com.errorrepo.mangacloud

import android.app.Dialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.text.Editable
import android.text.TextWatcher
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.widget.CheckBox
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Dark glassmorphic bottom-sheet settings UI featuring:
 * Add Repo, Download Provider, Select Multiple, Reader & Gestures, and GitHub & Developer.
 */
class SettingsSheet(
    private val hostContext: Context,
    private val appContext: Context,
    private val prefs: PrefsStore,
    private val bridge: AniyomiBridge,
    private val onSaved: () -> Unit = {}
) {
    private val uiScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var draftEnabledSources = prefs.getEnabledSourceKeys().toMutableSet()
    private var draftReaderConfig = prefs.getReaderConfig()
    private lateinit var mainDialog: Dialog
    private lateinit var bodyContainer: LinearLayout

    fun show() {
        mainDialog = Dialog(hostContext).apply {
            requestWindowFeature(Window.FEATURE_NO_TITLE)
            window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        }

        val rootFrame = FrameLayout(hostContext).apply {
            setBackgroundColor(Color.parseColor("#B3000000"))
            setPadding(dp(10), dp(28), dp(10), dp(14))
        }

        val sheetCard = LinearLayout(hostContext).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM,
                intArrayOf(
                    Color.parseColor("#112236"),
                    Color.parseColor("#0B0F17"),
                    Color.parseColor("#080B10")
                )
            ).apply {
                cornerRadius = dp(24).toFloat()
                setStroke(dp(1), Color.parseColor("#243247"))
            }
            setPadding(dp(18), dp(20), dp(18), dp(18))
        }

        sheetCard.addView(buildHeader())

        val scroll = ScrollView(hostContext).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                0,
                1f
            )
            isVerticalScrollBarEnabled = false
        }
        bodyContainer = LinearLayout(hostContext).apply {
            orientation = LinearLayout.VERTICAL
        }
        scroll.addView(bodyContainer)
        sheetCard.addView(scroll)

        sheetCard.addView(buildFooter())

        rootFrame.addView(
            sheetCard,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { gravity = Gravity.BOTTOM }
        )

        mainDialog.setContentView(rootFrame)
        mainDialog.window?.setLayout(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.MATCH_PARENT
        )
        mainDialog.setOnDismissListener { uiScope.cancel() }

        renderMainCards()
        mainDialog.show()
    }

    private fun buildHeader(): View {
        return LinearLayout(hostContext).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, 0, 0, dp(16))

            val titleRow = LinearLayout(hostContext).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            val iconBadge = TextView(hostContext).apply {
                text = "☁"
                setTextColor(Color.WHITE)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 22f)
                setPadding(0, 0, dp(10), 0)
            }
            val titleText = TextView(hostContext).apply {
                text = MangaCloudConstants.PLUGIN_NAME
                setTextColor(Color.WHITE)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 22f)
                typeface = Typeface.DEFAULT_BOLD
            }
            titleRow.addView(iconBadge)
            titleRow.addView(titleText)

            val subtitle = TextView(hostContext).apply {
                text = "Configure Aniyomi / Mihon repos, providers & manga reader"
                setTextColor(Color.parseColor("#5CC8F2"))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
                setPadding(0, dp(4), 0, 0)
            }

            addView(titleRow)
            addView(subtitle)
        }
    }

    private fun renderMainCards() {
        bodyContainer.removeAllViews()
        val repos = prefs.getRepos()
        val installed = prefs.getInstalledExtensions()
        val allSources = prefs.getAllKnownSources()
        val enabledCount = allSources.count { draftEnabledSources.contains(it.sourceKey) }

        bodyContainer.addView(
            buildSettingCard(
                emoji = "🔗",
                title = "Add Repo",
                subtitle = if (repos.isEmpty()) "Add Keiyoushi / Aniyomi index.json or index.min.json URLs"
                else "${repos.size} repo(s) • ${repos.sumOf { it.extensionCount }} manga providers",
                trailingText = "${repos.size}",
                trailingAccent = true
            ) { openAddRepoModal() }
        )

        bodyContainer.addView(
            buildSettingCard(
                emoji = "⬇️",
                title = "Download Provider",
                subtitle = if (installed.isEmpty()) "Browse & install manga providers from added repos"
                else "${installed.size} provider APK(s) installed locally",
                trailingText = "${installed.size}",
                trailingAccent = installed.isNotEmpty()
            ) { openDownloadProviderModal() }
        )

        bodyContainer.addView(
            buildSettingCard(
                emoji = "📡",
                title = "Select Multiple",
                subtitle = "Toggle MangaDex & Aniyomi sources on Home & Search",
                trailingText = "$enabledCount/${allSources.size}",
                trailingAccent = true
            ) { openSelectMultipleModal() }
        )

        bodyContainer.addView(
            buildSettingCard(
                emoji = "📖",
                title = "Reader & Gestures",
                subtitle = "${draftReaderConfig.layoutMode.label} • ${draftReaderConfig.tapZonePreset.label}",
                trailingText = "Config",
                trailingAccent = false
            ) { openReaderConfigModal() }
        )

        bodyContainer.addView(
            buildSettingCard(
                emoji = "🐙",
                title = "GitHub & Developer",
                subtitle = "${MangaCloudConstants.DEVELOPER_NAME} • ${MangaCloudConstants.REPO_LABEL}",
                trailingText = "v4",
                trailingAccent = false
            ) { openGithubDeveloperModal() }
        )
    }

    private fun buildSettingCard(
        emoji: String,
        title: String,
        subtitle: String,
        trailingText: String,
        trailingAccent: Boolean,
        onClick: () -> Unit
    ): View {
        val card = LinearLayout(hostContext).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#131924"))
                cornerRadius = dp(16).toFloat()
                setStroke(dp(1), Color.parseColor("#202A3A"))
            }
            setPadding(dp(14), dp(14), dp(14), dp(14))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(10) }
            setOnClickListener { onClick() }
        }

        val iconView = TextView(hostContext).apply {
            text = emoji
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 19f)
            setPadding(0, 0, dp(12), 0)
        }

        val textCol = LinearLayout(hostContext).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        val titleTv = TextView(hostContext).apply {
            text = title
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15.5f)
            typeface = Typeface.DEFAULT_BOLD
        }
        val subTv = TextView(hostContext).apply {
            text = subtitle
            setTextColor(Color.parseColor("#8C9BB0"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setPadding(0, dp(2), 0, 0)
        }
        textCol.addView(titleTv)
        textCol.addView(subTv)

        val trailTv = TextView(hostContext).apply {
            text = "$trailingText  ▸"
            setTextColor(
                if (trailingAccent) Color.parseColor("#5CC8F2")
                else Color.parseColor("#7C8CA3")
            )
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(8), 0, 0, 0)
        }

        card.addView(iconView)
        card.addView(textCol)
        card.addView(trailTv)
        return card
    }

    private fun buildFooter(): View {
        return LinearLayout(hostContext).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(10), 0, 0)

            val watermark = TextView(hostContext).apply {
                text = "☁  ${MangaCloudConstants.REPO_LABEL.uppercase()}  •  MANGACLOUD EXTENSION"
                gravity = Gravity.CENTER
                setTextColor(Color.parseColor("#6B7B93"))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                setPadding(0, dp(4), 0, dp(14))
            }

            val btnRow = LinearLayout(hostContext).apply {
                orientation = LinearLayout.HORIZONTAL
            }

            val cancelBtn = TextView(hostContext).apply {
                text = "Cancel"
                gravity = Gravity.CENTER
                setTextColor(Color.parseColor("#CBD5E1"))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f)
                typeface = Typeface.DEFAULT_BOLD
                background = GradientDrawable().apply {
                    setColor(Color.parseColor("#111620"))
                    cornerRadius = dp(14).toFloat()
                    setStroke(dp(1), Color.parseColor("#242E40"))
                }
                setPadding(0, dp(13), 0, dp(13))
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginEnd = dp(10)
                }
                setOnClickListener { mainDialog.dismiss() }
            }

            val saveBtn = TextView(hostContext).apply {
                text = "Save & Close"
                gravity = Gravity.CENTER
                setTextColor(Color.parseColor("#041521"))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f)
                typeface = Typeface.DEFAULT_BOLD
                background = GradientDrawable(
                    GradientDrawable.Orientation.LEFT_RIGHT,
                    intArrayOf(
                        Color.parseColor("#47C7F5"),
                        Color.parseColor("#86E2FF")
                    )
                ).apply { cornerRadius = dp(14).toFloat() }
                setPadding(0, dp(13), 0, dp(13))
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.35f)
                setOnClickListener {
                    if (draftEnabledSources.isEmpty()) {
                        draftEnabledSources.add(MangaCloudConstants.SOURCE_KEY_MANGADEX)
                    }
                    prefs.saveEnabledSourceKeys(draftEnabledSources)
                    prefs.saveReaderConfig(draftReaderConfig)
                    toast("MangaCloud settings saved")
                    mainDialog.dismiss()
                    onSaved()
                }
            }

            btnRow.addView(cancelBtn)
            btnRow.addView(saveBtn)
            addView(watermark)
            addView(btnRow)
        }
    }

    private fun openAddRepoModal() {
        val (dlg, content) = createSubDialog("Add Manga Repo", "Supports index.json (Keiyoushi/Mihon) & index.min.json")

        val input = EditText(hostContext).apply {
            hint = "https://raw.githubusercontent.com/.../index.json"
            setHintTextColor(Color.parseColor("#5C6C82"))
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#131924"))
                cornerRadius = dp(12).toFloat()
                setStroke(dp(1), Color.parseColor("#28354A"))
            }
            setPadding(dp(12), dp(12), dp(12), dp(12))
            isSingleLine = true
        }

        val statusLabel = TextView(hostContext).apply {
            setTextColor(Color.parseColor("#5CC8F2"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setPadding(0, dp(6), 0, dp(6))
            visibility = View.GONE
        }

        val listContainer = LinearLayout(hostContext).apply {
            orientation = LinearLayout.VERTICAL
        }

        fun refreshRepoRows() {
            listContainer.removeAllViews()
            val repos = prefs.getRepos()
            if (repos.isEmpty()) {
                listContainer.addView(TextView(hostContext).apply {
                    text = "No repositories added yet. Tap Quick Add Keiyoushi or paste a repo URL above."
                    setTextColor(Color.parseColor("#7C8CA3"))
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                    setPadding(0, dp(12), 0, dp(12))
                })
                return
            }
            repos.forEach { repo ->
                val row = LinearLayout(hostContext).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    background = GradientDrawable().apply {
                        setColor(Color.parseColor("#131924"))
                        cornerRadius = dp(12).toFloat()
                        setStroke(dp(1), Color.parseColor("#202A3A"))
                    }
                    setPadding(dp(12), dp(10), dp(12), dp(10))
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply { bottomMargin = dp(8) }
                }
                val infoCol = LinearLayout(hostContext).apply {
                    orientation = LinearLayout.VERTICAL
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                }
                infoCol.addView(TextView(hostContext).apply {
                    text = repo.name
                    setTextColor(Color.WHITE)
                    typeface = Typeface.DEFAULT_BOLD
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                })
                infoCol.addView(TextView(hostContext).apply {
                    text = "${repo.extensionCount} manga providers • ${repo.indexUrl}"
                    setTextColor(Color.parseColor("#8C9BB0"))
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                    maxLines = 2
                })

                val syncBtn = buildPillButton("Sync", "#1E293B", "#5CC8F2") {
                    statusLabel.visibility = View.VISIBLE
                    statusLabel.text = "Syncing ${repo.name}..."
                    uiScope.launch {
                        val res = bridge.syncRepo(repo)
                        statusLabel.text = res.fold(
                            onSuccess = { "Synced ${it.name} (${it.extensionCount} manga providers)" },
                            onFailure = { "Sync failed: ${it.message?.take(200)}" }
                        )
                        refreshRepoRows()
                        renderMainCards()
                    }
                }
                val delBtn = buildPillButton("Delete", "#2A151B", "#FB7185") {
                    bridge.removeRepo(repo)
                    refreshRepoRows()
                    renderMainCards()
                }
                row.addView(infoCol)
                row.addView(syncBtn)
                row.addView(delBtn)
                listContainer.addView(row)
            }
        }

        fun submitRepoUrl(rawUrl: String) {
            val url = rawUrl.trim()
            if (url.isBlank()) {
                toast("Enter a repo URL first")
                return
            }
            statusLabel.visibility = View.VISIBLE
            statusLabel.text = "Fetching & validating repository..."
            uiScope.launch {
                val res = bridge.fetchAndRegisterRepo(url)
                res.fold(
                    onSuccess = { entry ->
                        input.setText("")
                        statusLabel.text = if (entry.extensionCount > 0) {
                            "Added ${entry.name} (${entry.extensionCount} manga providers)"
                        } else {
                            "Added ${entry.name} (0 manga providers — looks like an anime-only repo)"
                        }
                        refreshRepoRows()
                        renderMainCards()
                    },
                    onFailure = { err ->
                        statusLabel.text = "Error: ${err.message?.take(220) ?: "Failed to add repo"}"
                    }
                )
            }
        }

        val addBtn = buildPrimaryButton("Add & Validate Repo") {
            submitRepoUrl(input.text.toString())
        }

        val quickAddKeiyoushi = TextView(hostContext).apply {
            text = "⚡ Quick Add: Keiyoushi Manga Repo (1,700+ providers)"
            gravity = Gravity.CENTER
            setTextColor(Color.parseColor("#86E2FF"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            typeface = Typeface.DEFAULT_BOLD
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#132234"))
                cornerRadius = dp(12).toFloat()
                setStroke(dp(1), Color.parseColor("#2A4B6C"))
            }
            setPadding(dp(12), dp(10), dp(12), dp(10))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(8) }
            setOnClickListener { submitRepoUrl(MangaCloudConstants.KEIYOUSHI_REPO_URL) }
        }

        content.addView(input)
        content.addView(addBtn)
        content.addView(quickAddKeiyoushi)
        content.addView(statusLabel)
        content.addView(listContainer)
        refreshRepoRows()
        dlg.show()
    }

    private fun openDownloadProviderModal() {
        val (dlg, content) = createSubDialog("Download Provider", "Install manga extensions from added repos")

        val topRow = LinearLayout(hostContext).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(8) }
        }

        val searchBox = EditText(hostContext).apply {
            hint = "Search provider or lang (e.g. en, mangapark, asura)..."
            setHintTextColor(Color.parseColor("#5C6C82"))
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#131924"))
                cornerRadius = dp(12).toFloat()
                setStroke(dp(1), Color.parseColor("#28354A"))
            }
            setPadding(dp(12), dp(10), dp(12), dp(10))
            isSingleLine = true
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }

        val loadingBar = ProgressBar(hostContext).apply {
            visibility = View.VISIBLE
            setPadding(0, dp(12), 0, dp(12))
        }
        val summaryTv = TextView(hostContext).apply {
            setTextColor(Color.parseColor("#7C8CA3"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            setPadding(0, 0, 0, dp(8))
            visibility = View.GONE
        }
        val listContainer = LinearLayout(hostContext).apply {
            orientation = LinearLayout.VERTICAL
        }

        var catalogResult = CatalogLoadResult(emptyList(), 0)

        fun renderCatalog(filter: String) {
            listContainer.removeAllViews()
            val q = filter.trim().lowercase()
            val installedMap = prefs.getInstalledExtensions().associateBy { it.pkg }
            val allMatched = catalogResult.items.filter { item ->
                q.isBlank() ||
                    item.displayName.lowercase().contains(q) ||
                    item.lang.lowercase().contains(q) ||
                    item.sources.any {
                        it.name.lowercase().contains(q) || it.lang.lowercase().contains(q)
                    }
            }
            val shown = allMatched.take(100)

            summaryTv.visibility = View.VISIBLE
            summaryTv.text = when {
                allMatched.isNotEmpty() ->
                    "Showing ${shown.size} of ${allMatched.size} manga provider(s)" +
                        if (allMatched.size > shown.size) " — type in search to filter" else ""
                else -> ""
            }

            if (shown.isEmpty()) {
                val msg = when {
                    prefs.getRepos().isEmpty() ->
                        "Add a manga repo (like Keiyoushi) in 'Add Repo' first."
                    catalogResult.items.isEmpty() && catalogResult.skippedAnimeCount > 0 ->
                        "${catalogResult.skippedAnimeCount} extension(s) in your repo are Aniyomi Anime extensions (not Manga).\n\nPlease add a Manga repo such as Keiyoushi in 'Add Repo'."
                    q.isNotBlank() ->
                        "No manga providers matching \"$filter\"."
                    else ->
                        "No manga providers found. Tap Refresh above or sync your repo."
                }
                listContainer.addView(TextView(hostContext).apply {
                    text = msg
                    setTextColor(Color.parseColor("#94A3B8"))
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                    setPadding(dp(4), dp(14), dp(4), dp(14))
                })
                return
            }

            shown.forEach { item ->
                val isInstalled = installedMap.containsKey(item.pkg)
                val row = LinearLayout(hostContext).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    background = GradientDrawable().apply {
                        setColor(Color.parseColor("#131924"))
                        cornerRadius = dp(12).toFloat()
                        setStroke(dp(1), Color.parseColor("#202A3A"))
                    }
                    setPadding(dp(12), dp(10), dp(12), dp(10))
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply { bottomMargin = dp(8) }
                }

                val infoCol = LinearLayout(hostContext).apply {
                    orientation = LinearLayout.VERTICAL
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                }
                infoCol.addView(TextView(hostContext).apply {
                    text = item.displayName
                    setTextColor(Color.WHITE)
                    typeface = Typeface.DEFAULT_BOLD
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f)
                })
                infoCol.addView(TextView(hostContext).apply {
                    text = "${item.lang.uppercase()} • v${item.version}" +
                        if (item.nsfw > 0) " • 18+" else ""
                    setTextColor(Color.parseColor("#8C9BB0"))
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                })

                val actionBtn = TextView(hostContext).apply {
                    text = if (isInstalled) "Remove" else "Download"
                    setTextColor(if (isInstalled) Color.parseColor("#FB7185") else Color.parseColor("#041521"))
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                    typeface = Typeface.DEFAULT_BOLD
                    background = GradientDrawable().apply {
                        setColor(
                            if (isInstalled) Color.parseColor("#2A151B")
                            else Color.parseColor("#5CC8F2")
                        )
                        cornerRadius = dp(10).toFloat()
                    }
                    setPadding(dp(12), dp(8), dp(12), dp(8))
                }

                actionBtn.setOnClickListener {
                    if (isInstalled) {
                        bridge.uninstallExtension(item.pkg)
                        draftEnabledSources = prefs.getEnabledSourceKeys().toMutableSet()
                        renderCatalog(searchBox.text.toString())
                        renderMainCards()
                        toast("Removed ${item.displayName}")
                    } else {
                        actionBtn.isEnabled = false
                        actionBtn.text = "0%"
                        uiScope.launch {
                            val res = bridge.downloadAndInstallExtension(item) { pct ->
                                uiScope.launch(Dispatchers.Main) {
                                    actionBtn.text = "$pct%"
                                }
                            }
                            res.fold(
                                onSuccess = {
                                    draftEnabledSources = prefs.getEnabledSourceKeys().toMutableSet()
                                    toast("Installed ${item.displayName}")
                                    renderCatalog(searchBox.text.toString())
                                    renderMainCards()
                                },
                                onFailure = { err ->
                                    actionBtn.isEnabled = true
                                    actionBtn.text = "Retry"
                                    toast("Install error: ${err.message}")
                                }
                            )
                        }
                    }
                }

                row.addView(infoCol)
                row.addView(actionBtn)
                listContainer.addView(row)
            }
        }

        fun loadCatalog(force: Boolean) {
            loadingBar.visibility = View.VISIBLE
            summaryTv.visibility = View.GONE
            listContainer.removeAllViews()
            uiScope.launch {
                catalogResult = withContext(Dispatchers.IO) {
                    bridge.loadCatalogFromAllRepos(forceRefresh = force)
                }
                loadingBar.visibility = View.GONE
                renderCatalog(searchBox.text.toString())
            }
        }

        val refreshBtn = buildPillButton("Refresh", "#1E293B", "#5CC8F2") {
            loadCatalog(force = true)
        }

        topRow.addView(searchBox)
        topRow.addView(refreshBtn)

        content.addView(topRow)
        content.addView(summaryTv)
        content.addView(loadingBar)
        content.addView(listContainer)

        searchBox.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                renderCatalog(s?.toString().orEmpty())
            }
            override fun afterTextChanged(s: Editable?) {}
        })

        loadCatalog(force = false)
        dlg.show()
    }

    private fun openSelectMultipleModal() {
        val (dlg, content) = createSubDialog("Select Multiple Sources", "Active providers for Home & Search")
        val allSources = prefs.getAllKnownSources()

        val quickRow = LinearLayout(hostContext).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, 0, 0, dp(10))
        }
        val listContainer = LinearLayout(hostContext).apply {
            orientation = LinearLayout.VERTICAL
        }

        fun renderRows() {
            listContainer.removeAllViews()
            allSources.forEach { src ->
                val checked = draftEnabledSources.contains(src.sourceKey)
                val row = LinearLayout(hostContext).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    background = GradientDrawable().apply {
                        setColor(Color.parseColor("#131924"))
                        cornerRadius = dp(12).toFloat()
                        setStroke(
                            dp(1),
                            if (checked) Color.parseColor("#47C7F5") else Color.parseColor("#202A3A")
                        )
                    }
                    setPadding(dp(12), dp(10), dp(12), dp(10))
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply { bottomMargin = dp(8) }
                }

                val cb = CheckBox(hostContext).apply {
                    isChecked = checked
                    setOnCheckedChangeListener { _, isChecked ->
                        if (isChecked) draftEnabledSources.add(src.sourceKey)
                        else draftEnabledSources.remove(src.sourceKey)
                        renderMainCards()
                    }
                }
                val col = LinearLayout(hostContext).apply {
                    orientation = LinearLayout.VERTICAL
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                    setPadding(dp(8), 0, 0, 0)
                }
                col.addView(TextView(hostContext).apply {
                    text = src.displayName
                    setTextColor(Color.WHITE)
                    typeface = Typeface.DEFAULT_BOLD
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f)
                })
                col.addView(TextView(hostContext).apply {
                    text = if (src.isBuiltIn) "Built-in API v5 • ${src.lang.uppercase()}"
                    else "Aniyomi Extension • ${src.lang.uppercase()}"
                    setTextColor(Color.parseColor("#8C9BB0"))
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                })

                row.setOnClickListener { cb.isChecked = !cb.isChecked }
                row.addView(cb)
                row.addView(col)
                listContainer.addView(row)
            }
        }

        quickRow.addView(buildPillButton("Select All", "#18283B", "#5CC8F2") {
            allSources.forEach { draftEnabledSources.add(it.sourceKey) }
            renderRows()
            renderMainCards()
        })
        quickRow.addView(buildPillButton("Only MangaDex", "#182230", "#CBD5E1") {
            draftEnabledSources.clear()
            draftEnabledSources.add(MangaCloudConstants.SOURCE_KEY_MANGADEX)
            renderRows()
            renderMainCards()
        })

        content.addView(quickRow)
        content.addView(listContainer)
        renderRows()
        dlg.show()
    }

    private fun openReaderConfigModal() {
        val (dlg, content) = createSubDialog("Reader & Gestures", "Customize default manga player behavior")

        fun addCycleOption(title: String, currentValue: () -> String, onCycle: () -> Unit) {
            val row = buildSettingCard("⚙️", title, currentValue(), "Tap", true) {
                onCycle()
                dlg.dismiss()
                openReaderConfigModal()
                renderMainCards()
            }
            content.addView(row)
        }

        addCycleOption("Reading Layout", { draftReaderConfig.layoutMode.label }) {
            val modes = ReaderLayoutMode.values()
            val next = modes[(modes.indexOf(draftReaderConfig.layoutMode) + 1) % modes.size]
            draftReaderConfig = draftReaderConfig.copy(layoutMode = next)
        }

        addCycleOption("Image Fit Mode", { draftReaderConfig.fitMode.label }) {
            val fits = ReaderFitMode.values()
            val next = fits[(fits.indexOf(draftReaderConfig.fitMode) + 1) % fits.size]
            draftReaderConfig = draftReaderConfig.copy(fitMode = next)
        }

        addCycleOption("Tap Zone Preset", { draftReaderConfig.tapZonePreset.label }) {
            val zones = TapZonePreset.values()
            val next = zones[(zones.indexOf(draftReaderConfig.tapZonePreset) + 1) % zones.size]
            draftReaderConfig = draftReaderConfig.copy(tapZonePreset = next)
        }

        addCycleOption("Volume Key Page Turn", { if (draftReaderConfig.volumeKeysEnabled) "Enabled" else "Disabled" }) {
            draftReaderConfig = draftReaderConfig.copy(volumeKeysEnabled = !draftReaderConfig.volumeKeysEnabled)
        }

        addCycleOption("MangaDex Data Saver", { if (draftReaderConfig.dataSaverEnabled) "On (Faster)" else "Off (Original)" }) {
            draftReaderConfig = draftReaderConfig.copy(dataSaverEnabled = !draftReaderConfig.dataSaverEnabled)
        }

        addCycleOption("MangaDex Language", { draftReaderConfig.mangadexLang.uppercase() }) {
            val langs = listOf("en", "all", "ja", "es", "fr", "pt-br", "id")
            val next = langs[(langs.indexOf(draftReaderConfig.mangadexLang) + 1).coerceAtLeast(0) % langs.size]
            draftReaderConfig = draftReaderConfig.copy(mangadexLang = next)
        }

        addCycleOption("Include 18+ / NSFW", { if (draftReaderConfig.includeNsfw) "Enabled" else "Disabled" }) {
            draftReaderConfig = draftReaderConfig.copy(includeNsfw = !draftReaderConfig.includeNsfw)
        }

        dlg.show()
    }

    private fun openGithubDeveloperModal() {
        val (dlg, content) = createSubDialog("GitHub & Developer", "Repository & extension metadata")

        val infoCard = LinearLayout(hostContext).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#131924"))
                cornerRadius = dp(16).toFloat()
                setStroke(dp(1), Color.parseColor("#202A3A"))
            }
            setPadding(dp(16), dp(16), dp(16), dp(16))
        }

        infoCard.addView(TextView(hostContext).apply {
            text = "MangaCloud for CloudStream3"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f)
            typeface = Typeface.DEFAULT_BOLD
        })
        infoCard.addView(TextView(hostContext).apply {
            text = "Developer: ${MangaCloudConstants.DEVELOPER_NAME}\n" +
                "Repository: ${MangaCloudConstants.GITHUB_REPO_URL}\n" +
                "Engines: Mihon/Keiyoushi v2 + Aniyomi + DexClassLoader + MangaDex API v5"
            setTextColor(Color.parseColor("#94A3B8"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setPadding(0, dp(8), 0, dp(14))
        })

        val openBtn = buildPrimaryButton("Open GitHub Repository") {
            runCatching {
                hostContext.startActivity(
                    Intent(Intent.ACTION_VIEW, Uri.parse(MangaCloudConstants.GITHUB_REPO_URL))
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                )
            }.onFailure { toast("Cannot open browser on this device") }
        }

        val copyBtn = buildPillButton("Copy Repo URL", "#182230", "#CBD5E1") {
            val cm = hostContext.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
            cm?.setPrimaryClip(ClipData.newPlainText("MangaCloud Repo", MangaCloudConstants.GITHUB_REPO_URL))
            toast("Copied ${MangaCloudConstants.GITHUB_REPO_URL}")
        }

        infoCard.addView(openBtn)
        infoCard.addView(copyBtn)
        content.addView(infoCard)
        dlg.show()
    }

    private fun createSubDialog(title: String, subtitle: String): Pair<Dialog, LinearLayout> {
        val dlg = Dialog(hostContext).apply {
            requestWindowFeature(Window.FEATURE_NO_TITLE)
            window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        }

        val root = FrameLayout(hostContext).apply {
            setBackgroundColor(Color.parseColor("#BF000000"))
            setPadding(dp(12), dp(36), dp(12), dp(18))
        }

        val card = LinearLayout(hostContext).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#0C1018"))
                cornerRadius = dp(22).toFloat()
                setStroke(dp(1), Color.parseColor("#243247"))
            }
            setPadding(dp(16), dp(16), dp(16), dp(16))
        }

        val topBar = LinearLayout(hostContext).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, dp(12))
        }
        val titleCol = LinearLayout(hostContext).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        titleCol.addView(TextView(hostContext).apply {
            text = title
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
            typeface = Typeface.DEFAULT_BOLD
        })
        titleCol.addView(TextView(hostContext).apply {
            text = subtitle
            setTextColor(Color.parseColor("#5CC8F2"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
        })
        val closeBtn = buildPillButton("Done", "#182230", "#E2E8F0") { dlg.dismiss() }
        topBar.addView(titleCol)
        topBar.addView(closeBtn)

        val scroll = ScrollView(hostContext).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                0,
                1f
            )
        }
        val inner = LinearLayout(hostContext).apply {
            orientation = LinearLayout.VERTICAL
        }
        scroll.addView(inner)

        card.addView(topBar)
        card.addView(scroll)
        root.addView(
            card,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        )
        dlg.setContentView(root)
        dlg.window?.setLayout(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.MATCH_PARENT
        )
        return dlg to inner
    }

    private fun buildPrimaryButton(label: String, onClick: () -> Unit): TextView =
        TextView(hostContext).apply {
            text = label
            gravity = Gravity.CENTER
            setTextColor(Color.parseColor("#041521"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
            typeface = Typeface.DEFAULT_BOLD
            background = GradientDrawable(
                GradientDrawable.Orientation.LEFT_RIGHT,
                intArrayOf(Color.parseColor("#47C7F5"), Color.parseColor("#86E2FF"))
            ).apply { cornerRadius = dp(12).toFloat() }
            setPadding(dp(12), dp(11), dp(12), dp(11))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = dp(8)
                bottomMargin = dp(6)
            }
            setOnClickListener { onClick() }
        }

    private fun buildPillButton(label: String, bgHex: String, fgHex: String, onClick: () -> Unit): TextView =
        TextView(hostContext).apply {
            text = label
            setTextColor(Color.parseColor(fgHex))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = Typeface.DEFAULT_BOLD
            background = GradientDrawable().apply {
                setColor(Color.parseColor(bgHex))
                cornerRadius = dp(10).toFloat()
            }
            setPadding(dp(10), dp(7), dp(10), dp(7))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { marginStart = dp(6) }
            setOnClickListener { onClick() }
        }

    private fun toast(msg: String) {
        Toast.makeText(appContext, msg, Toast.LENGTH_SHORT).show()
    }

    private fun dp(v: Int): Int =
        TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP,
            v.toFloat(),
            hostContext.resources.displayMetrics
        ).toInt()
}
