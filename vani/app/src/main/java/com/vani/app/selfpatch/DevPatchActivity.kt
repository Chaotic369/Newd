package com.vani.app.selfpatch

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.app.AppOpsManager
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.Process
import android.os.VibrationEffect
import android.os.Vibrator
import android.provider.Settings
import android.text.InputType
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.webkit.ConsoleMessage
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.TextView
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import com.vani.app.BuildConfig

class DevPatchActivity : Activity() {

    private lateinit var engine: PatchEngine
    private lateinit var updater: GitHubUpdater
    private lateinit var clipboard: ClipboardManager

    private val mainHandler = Handler(Looper.getMainLooper())
    private var dp = 1f

    // Patch bar state
        private var autoMode = true
        @Volatile private var busy = false
        private var eventFlushPending = false
        private var tries = 0
    private var savedReq = ""
    private val collectedTags = mutableListOf<String>()
    private val sentTags = mutableListOf<String>()
    private var lastSeenClip: String? = null
    private var previewSource = "ASSET"
    private var previewMain = false   // false = selfpatch sandbox page, true = the real Vani UI (assets/ui/index.html)
    private val previewJsErrors = mutableListOf<String>()
    private var overlayView: View? = null
    private var permDrawerOpen = false

    // UI references
        private lateinit var previewWeb: WebView
        private lateinit var nativeBar: LinearLayout
        private lateinit var permScroll: HorizontalScrollView
    private lateinit var permRow: LinearLayout
    private lateinit var insInput: EditText
    private lateinit var statusLine: TextView
    private lateinit var bAuto: Button
    private lateinit var bUndo: Button
    private lateinit var bRedo: Button
    private lateinit var bPush: Button
    private lateinit var bDiff: Button
    private lateinit var bPerm: Button
    private lateinit var flashLayer: FrameLayout
    private lateinit var flashBox: LinearLayout
    private lateinit var flashTitle: TextView
    private lateinit var flashSub: TextView
    private var flashRunnable: Runnable? = null

    private val watchRunnable = object : Runnable {
        override fun run() {
            if (autoMode && !busy && hasWindowFocus()) {
                checkClipboardForAuto()
            }
            mainHandler.postDelayed(this, 800)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        dp = resources.displayMetrics.density
        engine = PatchEngine(this)
        updater = GitHubUpdater(this)
        clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager

        setContentView(buildRootLayout())

        MyAccessibilityService.onEventCallback = {
                    if (!eventFlushPending) {
                        eventFlushPending = true
                        mainHandler.postDelayed({
                            eventFlushPending = false
                            if (!isDestroyed && ::previewWeb.isInitialized) {
                                previewWeb.evaluateJavascript("window.onNativeEvent && window.onNativeEvent();", null)
                            }
                        }, 250)
                    }
                }

        renderPermissionsBar()
        loadLivePreview()
        refreshStatus()

        if (updater.isConfigured() && engine.workspace.isEmpty()) {
            doSyncFromGitHub()
        }
    }

    override fun onResume() {
        super.onResume()
        renderPermissionsBar()
        refreshStatus()
        if (::previewWeb.isInitialized) {
            previewWeb.evaluateJavascript("window.onNativeEvent && window.onNativeEvent();", null)
        }
        mainHandler.removeCallbacks(watchRunnable)
        mainHandler.postDelayed(watchRunnable, 600)
    }

    override fun onPause() {
        super.onPause()
        mainHandler.removeCallbacks(watchRunnable)
    }

    override fun onDestroy() {
            super.onDestroy()
            MyAccessibilityService.onEventCallback = null
            mainHandler.removeCallbacksAndMessages(null)
            fileCb?.onReceiveValue(null)
            fileCb = null
            toolDialog?.dismiss()
            removeOverlayBadge()
            if (::previewWeb.isInitialized) {
                previewWeb.removeJavascriptInterface("NativeBridge")
                previewWeb.destroy()
            }
        }

    // ---------- Layout Builder: Full Edge-to-Edge Preview Above + Unified Bottom Toolbar ----------
    private fun boxBg(fill: Int, stroke: Int = Color.WHITE, radiusDp: Float = 4f): GradientDrawable =
        GradientDrawable().apply {
                    setColor(
                        when (fill) {
                            0xFF0A0F5A.toInt() -> 0xFF1E1E24.toInt()
                            0xFF000432.toInt() -> 0xFF050505.toInt()
                            else -> fill
                        }
                    )
                    if (stroke != Color.WHITE) setStroke((1.5f * dp).toInt().coerceAtLeast(2), stroke)
                    cornerRadius = maxOf(radiusDp, 16f) * dp
                }

    @SuppressLint("SetJavaScriptEnabled")
    @Suppress("DEPRECATION")
    private fun buildRootLayout(): View {
        val gap = (2 * dp).toInt().coerceAtLeast(2)

        val root = FrameLayout(this).apply {
                    setBackgroundColor(Color.parseColor("#050505"))
        }

        val mainCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        }

        // 100% Top & Middle Area: Edge-to-Edge Live Interactive Simulation Preview
        previewWeb = WebView(this).apply {
            setBackgroundColor(Color.parseColor("#050505"))
                        layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f)
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.allowFileAccess = true
            settings.allowFileAccessFromFileURLs = true
            settings.allowUniversalAccessFromFileURLs = true
            settings.cacheMode = WebSettings.LOAD_NO_CACHE
            addJavascriptInterface(NativeBridge(), "NativeBridge")
            webViewClient = WebViewClient()
            webChromeClient = object : WebChromeClient() {
                override fun onConsoleMessage(cm: ConsoleMessage?): Boolean {
                    if (cm != null && cm.messageLevel() == ConsoleMessage.MessageLevel.ERROR) {
                        val err = "${cm.message()} (line ${cm.lineNumber()})"
                        previewJsErrors.add(err)
                        if (previewJsErrors.size > 10) previewJsErrors.removeAt(0)
                        engine.log("JS_ERR", err)
                        flash("PREVIEW JS ERROR", err, "err", 3200)
                    }
                    return super.onConsoleMessage(cm)
                }
            }
        }
        mainCol.addView(previewWeb)

        // Divider between Preview and Bottom Patching Toolbar
        mainCol.addView(View(this).apply {
            setBackgroundColor(Color.parseColor("#1E1E24"))
                        layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp.toInt().coerceAtLeast(1))
        })

        // Unified Bottom Patching & Controls Toolbar
                val padH = gap * 2
                val padTop = gap * 2
                val padBottomBase = (8 * dp).toInt()
                val bar = LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL
                    setBackgroundColor(Color.parseColor("#050505"))
                    setPadding(padH, padTop, padH, padBottomBase)
                    setOnApplyWindowInsetsListener { v, insets ->
                        val navBottom = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                            insets.getInsets(
                                android.view.WindowInsets.Type.navigationBars() or
                                    android.view.WindowInsets.Type.ime()
                            ).bottom
                        } else {
                            @Suppress("DEPRECATION")
                            insets.systemWindowInsetBottom
                        }
                        v.setPadding(padH, padTop, padH, navBottom + padBottomBase)
                        insets
                    }
                }

        // Expandable Permissions Strip (hidden by default; toggled via PERM button in bottom toolbar)
        permScroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            visibility = View.GONE
            setPadding(0, 0, 0, gap)
        }
        permRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        permScroll.addView(permRow)
        bar.addView(permScroll)

        // Row 1: Prompt Input + Primary Patch Actions
        val row1 = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = gap }
        }
        insInput = EditText(this).apply {
                    hint = "What should change? (@part / @name)"
                    setHintTextColor(Color.parseColor("#99FFFFFF"))
                    setTextColor(Color.WHITE)
                    textSize = 10f
                    typeface = Typeface.MONOSPACE
                    isSingleLine = true
                    background = boxBg(Color.parseColor("#0A0F5A"), Color.WHITE, 4f)
                    setPadding((6 * dp).toInt(), (1 * dp).toInt(), (6 * dp).toInt(), (1 * dp).toInt())
                    layoutParams = LinearLayout.LayoutParams(0, (26 * dp).toInt(), 1f).apply {
                        marginEnd = gap
                    }
                }
                row1.addView(insInput)

                val bPay = barBtn("▲", 26) { doPayload(forceFull = false) }
                bPay.setOnLongClickListener { doPayload(forceFull = true); true }
                row1.addView(bPay)

                bAuto = barBtn("⚡", 26) {
                    autoMode = !autoMode
                    lastSeenClip = null
                    refreshStatus()
                    flash(
                        if (autoMode) "AUTO MODE ON" else "AUTO MODE OFF",
                        if (autoMode) "Clipboard patch -> Instant Preview (manual ⬆ push)" else "Manual apply mode",
                        if (autoMode) "ok" else "warn",
                        1800
                    )
                }
                row1.addView(bAuto)
                row1.addView(barBtn("⌘", 26) { doApplyClipboard() })
                row1.addView(barBtn("+", 26) { showCompilerPopup() })

                bPush = barBtn("⬆", 30) { doPushStagedAndBuild(forceAll = false) }
        bPush.setOnLongClickListener { doPushStagedAndBuild(forceAll = true); true }
        row1.addView(bPush)
        bar.addView(row1)

        // Row 2: All Secondary Controls & Settings in a Scrollable Strip
        val ctlScroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = gap }
        }
        val row2 = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        bUndo = pillBtn("↶") { doStepHistory(undo = true) }
        row2.addView(bUndo)
        bRedo = pillBtn("↷") { doStepHistory(undo = false) }
        row2.addView(bRedo)
        bDiff = pillBtn("👁 DIFF") { showDiffDialog() }
        row2.addView(bDiff)
        row2.addView(pillBtn("◧ VIEW") {
            previewMain = !previewMain
            loadLivePreview()
            flash(if (previewMain) "VANI UI PREVIEW" else "SANDBOX PREVIEW", "Tap VIEW again to switch", "info", 1400)
        })
        row2.addView(pillBtn("✕ EXIT") { finish() })
        row2.addView(pillBtn("↻ RELOAD") {
            loadLivePreview()
            flash("PREVIEW RELOADED", previewSource, "info", 1400)
        })
        row2.addView(pillBtn("SYNC") { doSyncFromGitHub() })
        row2.addView(pillBtn("UPD") { doCheckUpdate() })

        bPerm = pillBtn("PERM") {
            permDrawerOpen = !permDrawerOpen
            permScroll.visibility = if (permDrawerOpen) View.VISIBLE else View.GONE
            renderPermissionsBar()
        }
        row2.addView(bPerm)

        row2.addView(pillBtn("CFG") { showConfigDialog() })
        row2.addView(pillBtn("☰ LOG") { showLogDialog() })

        ctlScroll.addView(row2)
        bar.addView(ctlScroll)

        // Compact Status Strip
        statusLine = TextView(this).apply {
            setTextColor(Color.parseColor("#D0FFFFFF"))
            textSize = 9.5f
            typeface = Typeface.MONOSPACE
            isSingleLine = true
            ellipsize = TextUtils.TruncateAt.END
            setPadding((2 * dp).toInt(), 0, (2 * dp).toInt(), 0)
        }
        bar.addView(statusLine)

        mainCol.addView(bar)
                nativeBar = bar
                nativeBar.visibility = if (previewMain) View.VISIBLE else View.GONE
                root.addView(mainCol)

        // Full-app Visual Flash Banner
        flashLayer = FrameLayout(this).apply {
            visibility = View.GONE
            setBackgroundColor(Color.parseColor("#B0000000"))
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        }
        flashBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding((20 * dp).toInt(), (16 * dp).toInt(), (20 * dp).toInt(), (16 * dp).toInt())
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER
            ).apply {
                setMargins((20 * dp).toInt(), (20 * dp).toInt(), (20 * dp).toInt(), (20 * dp).toInt())
            }
        }
        flashTitle = TextView(this).apply {
            textSize = 20f
            typeface = Typeface.MONOSPACE
            setTypeface(typeface, Typeface.BOLD)
            gravity = Gravity.CENTER
        }
        flashSub = TextView(this).apply {
            textSize = 12f
            typeface = Typeface.MONOSPACE
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            setPadding(0, (6 * dp).toInt(), 0, 0)
        }
        flashBox.addView(flashTitle)
        flashBox.addView(flashSub)
        flashLayer.addView(flashBox)
        root.addView(flashLayer)

        return root
    }

    // ---------- Compiler popup (+ button) ----------
        private var toolDialog: android.app.Dialog? = null
        private var toolWeb: WebView? = null
        private var fileCb: android.webkit.ValueCallback<Array<Uri>>? = null

        @SuppressLint("SetJavaScriptEnabled")
        @Suppress("DEPRECATION")
        private fun showCompilerPopup() {
            if (toolDialog?.isShowing == true) return
            try {
                assets.open("selfpatch/compiler.html").close()
            } catch (_: Exception) {
                flash("COMPILER FILE MISSING", "Add assets/selfpatch/compiler.html to the repo, then SYNC and build", "warn", 3600)
                return
            }
            val web = WebView(this).apply {
                setBackgroundColor(Color.parseColor("#050505"))
                settings.javaScriptEnabled = true
                settings.domStorageEnabled = true
                settings.allowFileAccess = true
                settings.javaScriptCanOpenWindowsAutomatically = true
                webViewClient = WebViewClient()
                webChromeClient = object : WebChromeClient() {
                    override fun onShowFileChooser(
                        view: WebView?,
                        callback: android.webkit.ValueCallback<Array<Uri>>?,
                        params: WebChromeClient.FileChooserParams?
                    ): Boolean {
                        fileCb?.onReceiveValue(null)
                        fileCb = callback
                        return try {
                            startActivityForResult(params!!.createIntent(), 7701)
                            true
                        } catch (e: Exception) {
                            fileCb = null
                            false
                        }
                    }
                }
                loadUrl("file:///android_asset/selfpatch/compiler.html")
            }
            toolWeb = web

            val col = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setBackgroundColor(Color.parseColor("#050505"))
                fitsSystemWindows = true
            }
            val top = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding((12 * dp).toInt(), (6 * dp).toInt(), (8 * dp).toInt(), (6 * dp).toInt())
            }
            top.addView(TextView(this).apply {
                text = "COMPILER"
                setTextColor(Color.parseColor("#ECECEC"))
                textSize = 13f
                setTypeface(Typeface.DEFAULT_BOLD)
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            })
            top.addView(pillBtn("↻") { web.reload() })
            top.addView(pillBtn("✕ CLOSE") { toolDialog?.dismiss() })
            col.addView(top)
            col.addView(web, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))

            val d = android.app.Dialog(this, android.R.style.Theme_Black_NoTitleBar)
            d.setContentView(col)
            d.setOnKeyListener { _, keyCode, ev ->
                if (keyCode == android.view.KeyEvent.KEYCODE_BACK && ev.action == android.view.KeyEvent.ACTION_UP) {
                    if (web.canGoBack()) web.goBack() else d.dismiss()
                    true
                } else false
            }
            d.setOnDismissListener {
                (web.parent as? android.view.ViewGroup)?.removeView(web)
                web.destroy()
                toolWeb = null
                toolDialog = null
            }
            d.show()
            d.window?.setLayout(WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT)
            toolDialog = d
        }

        @Suppress("DEPRECATION")
        override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
            if (requestCode == 7701) {
                fileCb?.onReceiveValue(WebChromeClient.FileChooserParams.parseResult(resultCode, data))
                fileCb = null
                return
            }
            super.onActivityResult(requestCode, resultCode, data)
        }

        private fun loadLivePreview() {
                mainHandler.post {
                    previewJsErrors.clear()
                    if (::nativeBar.isInitialized) {
                        nativeBar.visibility = if (previewMain) View.VISIBLE else View.GONE
                    }
                    val rel = if (previewMain) "ui/index.html" else "selfpatch/index.html"
            val wsUi = File(engine.wsDir, "vani/app/src/main/assets/$rel")
            val tag = if (previewMain) "VANI UI" else "SANDBOX"
            previewWeb.clearCache(true)
            if (wsUi.exists()) {
                previewSource = "$tag (WORKSPACE)"
                previewWeb.loadUrl("file://${wsUi.absolutePath}?t=${System.currentTimeMillis()}")
            } else {
                previewSource = "$tag (BAKED)"
                previewWeb.loadUrl("file:///android_asset/$rel")
            }
        }
    }

    // ---------- Native Bridge for Live Pre-Push Interaction ----------
    inner class NativeBridge {
        @JavascriptInterface
        fun getStatusJson(): String {
            val dirty = engine.getDirtyFiles()
            return JSONObject().apply {
                put("versionName", BuildConfig.VERSION_NAME)
                put("versionCode", BuildConfig.VERSION_CODE)
                put("previewSource", previewSource)
                put("accessibilityRunning", isAccessibilityEnabled())
                put("eventCount", MyAccessibilityService.eventCount)
                put("lastPackage", MyAccessibilityService.lastPackage)
                put("lastEventText", MyAccessibilityService.lastEventText)
                put("dirtyCount", dirty.size)
                                put("dirtyFiles", JSONArray(dirty))
                                put("hasNativeStaged", engine.hasNativeFiles(dirty))
                                put("autoMode", autoMode)
                                put("undoCount", engine.undoStack.size)
                                put("redoCount", engine.redoStack.size)
                                put("ghLabel", if (updater.isConfigured()) "${updater.repo}@${updater.branch}" else "CFG NOT SET")
                                put("perms", buildPermsJson())
                            }.toString()
                        }

        @JavascriptInterface
        fun getRecentEventsJson(): String = MyAccessibilityService.getRecentEventsJson()

        @JavascriptInterface
        fun performGlobalAction(actionId: Int): Boolean = MyAccessibilityService.triggerGlobalAction(actionId)

        @JavascriptInterface
        fun openApp(pkg: String): Boolean {
            return try {
                val i = packageManager.getLaunchIntentForPackage(pkg) ?: return false
                i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                startActivity(i)
                true
            } catch (_: Exception) {
                false
            }
        }

        @JavascriptInterface
        @Suppress("DEPRECATION")
        fun vibrate(ms: Long) {
            try {
                val vib = getSystemService(Context.VIBRATOR_SERVICE) as Vibrator
                vib.vibrate(VibrationEffect.createOneShot(ms.coerceIn(10L, 1000L), VibrationEffect.DEFAULT_AMPLITUDE))
            } catch (_: Exception) {}
        }

        @JavascriptInterface
        fun toast(title: String, msg: String, tone: String) {
            flash(title, msg, tone.ifBlank { "info" }, 1800)
        }

        @JavascriptInterface
        fun copyText(text: String) {
            mainHandler.post { this@DevPatchActivity.copyText(text) }
        }

        @JavascriptInterface
        fun readClipboard(): String = this@DevPatchActivity.readClipboard()

        @JavascriptInterface
        fun showOverlayBadge(label: String) {
            mainHandler.post { showSystemOverlay(label) }
        }

        @JavascriptInterface
                fun hideOverlayBadge() {
                    mainHandler.post { removeOverlayBadge() }
                }

                @JavascriptInterface
                fun makePayload(ins: String, forceFull: Boolean) {
                    mainHandler.post { doPayload(forceFull, ins) }
                }

                @JavascriptInterface
                fun toggleAuto() {
                    mainHandler.post {
                        autoMode = !autoMode
                        lastSeenClip = null
                        refreshStatus()
                        flash(
                            if (autoMode) "AUTO MODE ON" else "AUTO MODE OFF",
                            if (autoMode) "Clipboard patch -> Instant Preview (manual ⬆ push)" else "Manual apply mode",
                            if (autoMode) "ok" else "warn",
                            1800
                        )
                    }
                }

                @JavascriptInterface
                fun applyClipboard() {
                    mainHandler.post { doApplyClipboard() }
                }

                @JavascriptInterface
                fun openCompiler() {
                    mainHandler.post { showCompilerPopup() }
                }

                @JavascriptInterface
                fun pushStaged(forceAll: Boolean) {
                    mainHandler.post { doPushStagedAndBuild(forceAll) }
                }

                @JavascriptInterface
                fun undo() {
                    mainHandler.post { doStepHistory(undo = true) }
                }

                @JavascriptInterface
                fun redo() {
                    mainHandler.post { doStepHistory(undo = false) }
                }

                @JavascriptInterface
                fun openDiff() {
                    mainHandler.post { showDiffDialog() }
                }

                @JavascriptInterface
                fun toggleView() {
                    mainHandler.post {
                        previewMain = !previewMain
                        loadLivePreview()
                        flash(if (previewMain) "VANI UI PREVIEW" else "SANDBOX PREVIEW", "Tap VIEW again to switch", "info", 1400)
                    }
                }

                @JavascriptInterface
                fun exitPatcher() {
                    mainHandler.post { finish() }
                }

                @JavascriptInterface
                fun reloadPreview() {
                    mainHandler.post {
                        loadLivePreview()
                        flash("PREVIEW RELOADED", previewSource, "info", 1400)
                    }
                }

                @JavascriptInterface
                fun syncRepo() {
                    mainHandler.post { doSyncFromGitHub() }
                }

                @JavascriptInterface
                fun checkUpdate() {
                    mainHandler.post { doCheckUpdate() }
                }

                @JavascriptInterface
                fun openConfig() {
                    mainHandler.post { showConfigDialog() }
                }

                @JavascriptInterface
                fun openLog() {
                    mainHandler.post { showLogDialog() }
                }

                @JavascriptInterface
                fun requestPerm(name: String) {
                    mainHandler.post { openPermissionSetting(name) }
                }
            }

    private fun showSystemOverlay(label: String) {
        if (!Settings.canDrawOverlays(this)) {
            flash("OVERLAY PERM NEEDED", "Tap PERM -> OVERLAY in bottom bar to allow", "warn", 2600)
            return
        }
        removeOverlayBadge()
        val wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        val tv = TextView(this).apply {
            text = label
            setTextColor(Color.parseColor("#000432"))
            textSize = 11f
            typeface = Typeface.MONOSPACE
            setTypeface(typeface, Typeface.BOLD)
            background = boxBg(Color.parseColor("#00FF85"), Color.WHITE, 6f)
            setPadding((10 * dp).toInt(), (6 * dp).toInt(), (10 * dp).toInt(), (6 * dp).toInt())
            setOnClickListener { removeOverlayBadge() }
        }
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.END
            x = (10 * dp).toInt()
            y = (70 * dp).toInt()
        }
        try {
            wm.addView(tv, params)
            overlayView = tv
        } catch (e: Exception) {
            flash("OVERLAY ERR", e.message ?: "Failed", "err", 2400)
        }
    }

    private fun removeOverlayBadge() {
        val v = overlayView ?: return
        overlayView = null
        try {
            val wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
            wm.removeView(v)
        } catch (_: Exception) {}
    }

    private fun barBtn(label: String, widthDp: Int, onClick: () -> Unit): Button {
            val gap = (2 * dp).toInt().coerceAtLeast(2)
            return Button(this).apply {
                text = label
                setTextColor(Color.WHITE)
                textSize = 10.5f
                typeface = Typeface.MONOSPACE
                setTypeface(typeface, Typeface.BOLD)
                background = boxBg(Color.TRANSPARENT, Color.WHITE, 4f)
                minWidth = 0
                minimumWidth = 0
                minHeight = 0
                minimumHeight = 0
                setPadding(0, 0, 0, 0)
                layoutParams = LinearLayout.LayoutParams((widthDp * dp).toInt(), (26 * dp).toInt()).apply {
                    marginStart = gap
                }
                setOnClickListener { onClick() }
            }
        }

        private fun pillBtn(label: String, onClick: () -> Unit): Button {
            val gap = (2 * dp).toInt().coerceAtLeast(2)
            return Button(this).apply {
                text = label
                setTextColor(Color.WHITE)
                textSize = 9f
                typeface = Typeface.MONOSPACE
                setTypeface(typeface, Typeface.BOLD)
                background = boxBg(Color.parseColor("#0A0F5A"), Color.WHITE, 4f)
                minWidth = 0
                minimumWidth = 0
                minHeight = 0
                minimumHeight = 0
                setPadding((6 * dp).toInt(), 0, (6 * dp).toInt(), 0)
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    (22 * dp).toInt()
                ).apply { marginEnd = gap }
                setOnClickListener { onClick() }
            }
        }

    private fun flash(title: String, sub: String, tone: String = "info", ms: Long = 2400L) {
        mainHandler.post {
            val col = when (tone) {
                "ok" -> Color.parseColor("#00FF85")
                "warn" -> Color.parseColor("#FFD400")
                "err" -> Color.parseColor("#FF3D5A")
                else -> Color.parseColor("#00E5FF")
            }
            flashBox.background = boxBg(Color.parseColor("#F0141418"), col, 20f)
            flashTitle.setTextColor(col)
            flashTitle.text = title.uppercase()
            flashSub.text = sub
            flashSub.visibility = if (sub.isBlank()) View.GONE else View.VISIBLE
            flashLayer.visibility = View.VISIBLE
            flashRunnable?.let { mainHandler.removeCallbacks(it) }
            val hide = Runnable { flashLayer.visibility = View.GONE }
            flashRunnable = hide
            mainHandler.postDelayed(hide, ms)
        }
    }

    // ---------- Native Permissions (Now Inside Bottom Toolbar Drawer) ----------
    private fun isAccessibilityEnabled(): Boolean {
        if (MyAccessibilityService.isRunning) return true
        val enabled = Settings.Secure.getString(contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES) ?: return false
        return enabled.contains("$packageName/${MyAccessibilityService::class.java.name}") ||
            enabled.contains("$packageName/.selfpatch.MyAccessibilityService")
    }

    @Suppress("DEPRECATION")
    private fun isUsageAccessGranted(): Boolean {
        val appOps = getSystemService(Context.APP_OPS_SERVICE) as AppOpsManager
        val mode = appOps.checkOpNoThrow(AppOpsManager.OPSTR_GET_USAGE_STATS, Process.myUid(), packageName)
        return mode == AppOpsManager.MODE_ALLOWED
    }

    private fun isBatteryIgnored(): Boolean {
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        return pm.isIgnoringBatteryOptimizations(packageName)
    }

    private fun isNotifyGranted(): Boolean {
            return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
            } else true
        }

        private fun buildPermsJson(): JSONArray {
            val arr = JSONArray()
            listOf(
                "ACCESSIBILITY" to isAccessibilityEnabled(),
                "INSTALL APK" to packageManager.canRequestPackageInstalls(),
                "OVERLAY" to Settings.canDrawOverlays(this),
                "USAGE" to isUsageAccessGranted(),
                "BATTERY" to isBatteryIgnored(),
                "NOTIFY" to isNotifyGranted()
            ).forEach { (name, granted) ->
                arr.put(JSONObject().apply {
                    put("name", name)
                    put("granted", granted)
                })
            }
            return arr
        }

        private fun openPermissionSetting(name: String) {
            try {
                when (name) {
                    "ACCESSIBILITY" -> startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
                    "INSTALL APK" -> startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:$packageName")))
                    "OVERLAY" -> startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
                    "USAGE" -> startActivity(Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS))
                    "BATTERY" -> startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName")))
                    "NOTIFY" -> {
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 101)
                        }
                    }
                }
            } catch (e: Exception) {
                flash("PERM ERR", e.message ?: "Cannot open setting", "err", 2400)
            }
        }

    private fun renderPermissionsBar() {
        val gap = (2 * dp).toInt().coerceAtLeast(2)
        val items = listOf(
            Triple("ACCESSIBILITY", isAccessibilityEnabled()) {
                startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
            },
            Triple("INSTALL APK", packageManager.canRequestPackageInstalls()) {
                startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:$packageName")))
            },
            Triple("OVERLAY", Settings.canDrawOverlays(this)) {
                startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
            },
            Triple("USAGE", isUsageAccessGranted()) {
                startActivity(Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS))
            },
            Triple("BATTERY", isBatteryIgnored()) {
                startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName")))
            },
            Triple("NOTIFY", isNotifyGranted()) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 101)
                }
            }
        )

        val grantedCount = items.count { it.second }
        val allOk = grantedCount == items.size
        bPerm.text = "${if (permDrawerOpen) "▾" else "▴"} PERM $grantedCount/${items.size}"
        bPerm.setTextColor(Color.parseColor("#000432"))
        bPerm.background = boxBg(
            if (allOk) Color.parseColor("#00FF85") else Color.parseColor("#FF3D5A"),
            Color.WHITE,
            4f
        )

        permRow.removeAllViews()
        items.forEach { (name, granted, action) ->
            val btn = Button(this).apply {
                            text = if (granted) "✓ $name" else "✕ $name"
                            setTextColor(Color.parseColor("#000432"))
                            textSize = 9f
                            typeface = Typeface.MONOSPACE
                            setTypeface(typeface, Typeface.BOLD)
                            background = boxBg(
                                if (granted) Color.parseColor("#00FF85") else Color.parseColor("#FF3D5A"),
                                Color.WHITE,
                                4f
                            )
                            minWidth = 0
                            minimumWidth = 0
                            minHeight = 0
                            minimumHeight = 0
                            setPadding((6 * dp).toInt(), 0, (6 * dp).toInt(), 0)
                            layoutParams = LinearLayout.LayoutParams(
                                LinearLayout.LayoutParams.WRAP_CONTENT,
                                (22 * dp).toInt()
                            ).apply { marginEnd = gap }
                setOnClickListener {
                    try { action() } catch (e: Exception) { flash("PERM ERR", e.message ?: "Cannot open setting", "err", 2400) }
                }
            }
            permRow.addView(btn)
        }
    }

    // ---------- Clipboard & Staged Pre-Push Patch Flow ----------
    private fun copyText(text: String) {
        lastSeenClip = text
        clipboard.setPrimaryClip(ClipData.newPlainText("selfpatch", text))
    }

    private fun readClipboard(): String {
        val clip = clipboard.primaryClip ?: return ""
        if (clip.itemCount == 0) return ""
        return clip.getItemAt(0)?.coerceToText(this)?.toString() ?: ""
    }

    private fun refreshStatus() {
        mainHandler.post {
            val dirty = engine.getDirtyFiles()
            val ghTxt = if (updater.isConfigured()) "${updater.repo}@${updater.branch}" else "CFG NOT SET"
            val stageTxt = if (dirty.isNotEmpty()) " | STAGED ${dirty.size}" else ""
            statusLine.text = "v${BuildConfig.VERSION_NAME} | $previewSource$stageTxt | $ghTxt | undo ${engine.undoStack.size}" +
                if (autoMode) " | AUTO" else ""

            bUndo.isEnabled = engine.undoStack.isNotEmpty()
            bUndo.alpha = if (bUndo.isEnabled) 1f else 0.35f
            bRedo.isEnabled = engine.redoStack.isNotEmpty()
            bRedo.alpha = if (bRedo.isEnabled) 1f else 0.35f

            bAuto.background = boxBg(if (autoMode) Color.parseColor("#00FF85") else Color.TRANSPARENT, Color.WHITE, 4f)
            bAuto.setTextColor(if (autoMode) Color.parseColor("#000432") else Color.WHITE)

            if (dirty.isNotEmpty()) {
                bPush.text = "⬆${dirty.size}"
                bPush.background = boxBg(Color.parseColor("#FFD400"), Color.WHITE, 4f)
                bPush.setTextColor(Color.parseColor("#000432"))
                bDiff.text = "👁 DIFF(${dirty.size})"
                bDiff.background = boxBg(Color.parseColor("#00E5FF"), Color.WHITE, 4f)
                bDiff.setTextColor(Color.parseColor("#000432"))
            } else {
                bPush.text = "⬆"
                bPush.background = boxBg(Color.TRANSPARENT, Color.WHITE, 4f)
                bPush.setTextColor(Color.WHITE)
                bDiff.text = "👁 DIFF"
                bDiff.background = boxBg(Color.parseColor("#0A0F5A"), Color.WHITE, 4f)
                                bDiff.setTextColor(Color.WHITE)
                            }
                            if (::previewWeb.isInitialized && !previewMain) {
                                previewWeb.evaluateJavascript("window.onNativeEvent && window.onNativeEvent();", null)
                            }
                        }
                    }

                    private fun doPayload(forceFull: Boolean, overrideIns: String? = null) {
                        val ins = (overrideIns ?: insInput.text.toString()).trim()
        val typed = Regex("@[\\w$-]+").findAll(ins).map { it.value }.filter { !it.equals("@auto", ignoreCase = true) }.toList()
        val fresh = typed.filter { !sentTags.contains(it) }
        val followUp = !forceFull && sentTags.isNotEmpty() && typed.isNotEmpty()
        val r = if (followUp) {
            engine.makePayload((if (fresh.isNotEmpty()) fresh else typed).joinToString(" "), deltaOnly = true, previewErrors = previewJsErrors)
        } else {
            engine.makePayload(ins, deltaOnly = false, previewErrors = previewJsErrors)
        }
        if (!r.ok) {
            flash("PAYLOAD FAILED", r.error, "err", 3200)
            return
        }
        copyText(r.text)
        when {
            r.idx -> flash("INDEX COPIED", if (autoMode) "Paste to AI & copy reply — Auto handles rest" else "Paste to AI, copy reply, tap Apply", "info", 2400)
            followUp -> flash("NEW PARTS COPIED", (if (fresh.isNotEmpty()) fresh else typed).joinToString(" "), "info", 2200)
            else -> flash("PAYLOAD COPIED", if (typed.isNotEmpty()) typed.joinToString(" ") else "Full prompt ready to paste into AI", "info", 2200)
        }
        if (r.hasTags) {
            insInput.setText(ins.replace(Regex("\\s*@[\\w$-]+"), "").trim())
        }
        if (r.idx && autoMode) {
            savedReq = ins
            collectedTags.clear()
            sentTags.clear()
        } else if (!r.hasTags) {
            savedReq = ""
            collectedTags.clear()
            sentTags.clear()
        } else {
            typed.forEach { if (!sentTags.contains(it)) sentTags.add(it) }
        }
        tries = 0
    }

    private fun doApplyClipboard() {
        val text = readClipboard()
        if (!text.contains(PatchEngine.DEV_SPLIT)) {
            flash("NO PATCH FOUND", "Copy an AI patch reply to clipboard first", "warn", 2400)
            return
        }
        doApply(text)
    }

    private fun doApply(text: String) {
        if (busy) return
        busy = true
        val r = engine.applyPatch(text)
        busy = false
        refreshStatus()
        if (r.ok) {
            tries = 0
            savedReq = ""
            collectedTags.clear()
            sentTags.clear()
            loadLivePreview()
            val hasNative = engine.hasNativeFiles(r.changed)
            if (hasNative) {
                flash(
                    "STAGED (NATIVE + LIVE)",
                    "${r.label} — Tap 👁 DIFF, ↶ undo, or ⬆ to build APK",
                    "warn",
                    3600
                )
            } else {
                flash(
                    "LIVE PREVIEW UPDATED",
                    "${r.label} — Test interactively now! Tap ⬆ when ready",
                    "ok",
                    2600
                )
            }
        } else if (r.noop) {
            flash("NO CHANGES", r.error, "warn", 2400)
        } else {
            if (autoMode && r.report.isNotEmpty() && tries < 3) {
                tries++
                copyText(r.report)
                flash("ERROR REPORT COPIED", "Try $tries/3 [${r.reasonCode}] — paste to AI", "err", 3600)
            } else {
                flash("PATCH REJECTED", "[${r.reasonCode}] ${r.error}", "err", 4000)
            }
        }
    }

    private fun checkClipboardForAuto() {
        val text = try { readClipboard() } catch (_: Exception) { return }
        if (lastSeenClip == null) {
            lastSeenClip = text
            return
        }
        if (text == lastSeenClip) return
        lastSeenClip = text
        if (text.isBlank()) return

        val c = engine.classify(text)
        if (c.kind == "patch") {
            doApply(text)
            return
        }
        if (c.kind == "tags") {
            if (c.req.isNotBlank()) savedReq = c.req
            c.tags.forEach { if (!collectedTags.contains(it)) collectedTags.add(it) }
            val fresh = c.tags.filter { !sentTags.contains(it) }
            val ask = if (fresh.isNotEmpty()) fresh else c.tags
            val followUp = sentTags.isNotEmpty()
            val r = if (followUp) {
                engine.makePayload(ask.joinToString(" "), deltaOnly = true, previewErrors = previewJsErrors)
            } else {
                engine.makePayload("$savedReq ${collectedTags.joinToString(" ")}".trim(), deltaOnly = false, previewErrors = previewJsErrors)
            }
            if (r.ok) {
                ask.forEach { if (!sentTags.contains(it)) sentTags.add(it) }
                copyText(r.text)
                flash("AUTO: ${ask.size} PART(S) COPIED", ask.joinToString(" "), "info", 2400)
            }
        }
    }

    private fun doStepHistory(undo: Boolean) {
        val r = engine.stepHistory(undo)
        refreshStatus()
        if (!r.ok) {
            flash(if (undo) "UNDO FAILED" else "REDO FAILED", r.error, "err", 2500)
            return
        }
        loadLivePreview()
        flash(if (undo) "UNDONE" else "REDONE", "${r.label} — Live preview refreshed", "ok", 2200)
    }

    private fun doPushStagedAndBuild(forceAll: Boolean) {
        if (busy) return
        val targets = if (forceAll) engine.workspace.keys.toList() else engine.getDirtyFiles()
        if (targets.isEmpty()) {
            flash("NOTHING STAGED", "Apply a patch first (or long-press ⬆ to force push all)", "warn", 2600)
            return
        }
        busy = true
        val msg = "SelfPatch: " + targets.take(4).joinToString(", ") { it.substringAfterLast("/") } +
            if (targets.size > 4) " +${targets.size - 4} more" else ""
        updater.pushChangedAndAutoUpdate(
            engine,
            targets,
            msg,
            onProgress = { t, s -> flash(t, s, "warn", 15000) },
            onDone = { ok, info ->
                            mainHandler.post {
                                busy = false
                                if (ok) engine.markPushed(targets)
                                loadLivePreview()
                                refreshStatus()
                                flash(if (ok) "APK READY" else "PUSH FAILED", info, if (ok) "ok" else "err", 4200)
                            }
                        }
                    )
                }

                private fun doSyncFromGitHub() {
                    if (busy) return
                    busy = true
                    updater.pullWorkspace(
                        engine,
                        onProgress = { s -> flash("SYNCING REPO", s, "info", 15000) },
                        onDone = { ok, msg ->
                            mainHandler.post {
                                busy = false
                                if (ok) loadLivePreview()
                                flash(if (ok) "SYNCED" else "SYNC FAILED", msg, if (ok) "ok" else "err", 3000)
                                refreshStatus()
                            }
                        }
                    )
                }

                private fun doCheckUpdate() {
                    if (busy) return
                    busy = true
                    updater.checkLatestRelease(
                        engine,
                        onProgress = { t, s -> flash(t, s, "info", 15000) },
                        onDone = { ok, msg ->
                            mainHandler.post {
                                busy = false
                                flash(if (ok) "UPDATE" else "UPDATE FAILED", msg, if (ok) "ok" else "err", 3600)
                            }
                        }
                    )
                }

    // ---------- Dialogs ----------
    private fun showDiffDialog() {
        val diffTxt = engine.getStagedDiffSummary()
        AlertDialog.Builder(this)
            .setTitle("Staged Pre-Push Diff (${engine.getDirtyFiles().size} files)")
            .setMessage(diffTxt)
            .setPositiveButton("Push & Build APK") { _, _ -> doPushStagedAndBuild(forceAll = false) }
            .setNeutralButton("Copy Diff") { _, _ ->
                copyText(diffTxt)
                flash("COPIED", "Diff copied to clipboard", "info", 1500)
            }
            .setNegativeButton("Close", null)
            .show()
    }

    private fun showConfigDialog() {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding((16 * dp).toInt(), (10 * dp).toInt(), (16 * dp).toInt(), (6 * dp).toInt())
        }
        val repoIn = EditText(this).apply {
            hint = "owner/repo (e.g. Chaotic369/Meow)"
            setText(updater.repo)
        }
        val branchIn = EditText(this).apply {
            hint = "branch (default: main)"
            setText(updater.branch)
        }
        val tokenIn = EditText(this).apply {
            hint = "GitHub PAT (contents + actions write)"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            setText(updater.token)
        }
        box.addView(repoIn)
        box.addView(branchIn)
        box.addView(tokenIn)

        AlertDialog.Builder(this)
            .setTitle("GitHub Self-Patch Config")
            .setView(box)
            .setPositiveButton("Save & Sync") { _, _ ->
                updater.repo = repoIn.text.toString()
                updater.branch = branchIn.text.toString()
                updater.token = tokenIn.text.toString()
                refreshStatus()
                doSyncFromGitHub()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun showLogDialog() {
            val recent = engine.getRecentLogs(40)
            val txt = if (recent.isEmpty()) "(log empty)" else recent.joinToString("\n")
        AlertDialog.Builder(this)
            .setTitle("SelfPatch Log")
            .setMessage(txt)
            .setPositiveButton("Copy Log") { _, _ ->
                copyText(txt)
                flash("COPIED", "Log copied to clipboard", "info", 1600)
            }
            .setNegativeButton("Close", null)
            .show()
    }
}