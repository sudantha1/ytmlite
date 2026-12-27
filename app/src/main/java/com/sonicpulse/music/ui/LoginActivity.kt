package com.sonicpulse.music.ui

import android.annotation.SuppressLint
import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.os.Message
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.SystemBarStyle
import androidx.activity.enableEdgeToEdge
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.lifecycleScope
import com.metrolist.innertubex.models.response.AccountsListResponse
import com.sonicpulse.music.R
import com.sonicpulse.music.data.AccountPrefs
import com.sonicpulse.music.data.AuthManager
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

class LoginActivity : AppCompatActivity() {

    private enum class Stage {
        AUTHENTICATING,
        CHECKING_ACCOUNTS,
        SELECTING_ACCOUNT,
        SWITCHING_ACCOUNT,
        COMPLETING
    }

    private data class AuthData(
        val cookie: String,
        val visitorData: String,
        val dataSyncId: String,
        val authUser: String
    )

    private lateinit var webView: WebView
    private lateinit var loadingBar: ProgressBar
    private lateinit var btnDone: Button
    private val popupWebViews = mutableSetOf<WebView>()
    private var stage = Stage.AUTHENTICATING
    private var onYouTubeMusic = false

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(Color.TRANSPARENT)
        )
        com.sonicpulse.music.ui.motion.Motion.applyMode(this)
        super.onCreate(savedInstanceState)
        AccountPrefs.init(this)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(getColor(R.color.bg_dark))
        }
        ViewCompat.setOnApplyWindowInsetsListener(root) { v, insets ->
            val sys = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            v.setPadding(0, sys.top, 0, sys.bottom)
            insets
        }

        val topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(getColor(R.color.surface_dark))
            setPadding(24, 24, 24, 24)
        }

        val btnBack = Button(this).apply {
            text = "Close"
            isAllCaps = false
            setTextColor(Color.WHITE)
            setBackgroundColor(Color.TRANSPARENT)
            setOnClickListener { finish() }
        }
        topBar.addView(btnBack)

        val titleView = TextView(this).apply {
            text = "Sign in to YouTube Music"
            setTextColor(Color.WHITE)
            textSize = 16f
            setPadding(16, 0, 16, 0)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        topBar.addView(titleView)

        btnDone = Button(this).apply {
            text = "Done"
            isAllCaps = false
            setTextColor(getColor(R.color.accent_pulse))
            setBackgroundColor(Color.TRANSPARENT)
            visibility = View.GONE
            setOnClickListener {
                if (onYouTubeMusic && stage == Stage.AUTHENTICATING) {
                    handleMusicPageLoaded(webView.url, manual = true)
                }
            }
        }
        topBar.addView(btnDone)
        root.addView(topBar)

        loadingBar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            isIndeterminate = true
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 8)
            visibility = View.VISIBLE
        }
        root.addView(loadingBar)

        val webContainer = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
        }

        webView = WebView(this).apply {
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
            configureWebSettings(settings, WebSettings.getDefaultUserAgent(this@LoginActivity))
        }

        CookieManager.getInstance().setAcceptCookie(true)
        CookieManager.getInstance().setAcceptThirdPartyCookies(webView, true)

        webView.webViewClient = object : WebViewClient() {
            override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                super.onPageStarted(view, url, favicon)
                loadingBar.visibility = View.VISIBLE
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                loadingBar.visibility = View.GONE
                handleMusicPageLoaded(url, manual = false)
            }

            override fun doUpdateVisitedHistory(view: WebView?, url: String?, isReload: Boolean) {
                super.doUpdateVisitedHistory(view, url, isReload)
                updateOnMusicHost(url)
            }

            override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                if (request == null || !request.isForMainFrame) return false
                val uri = request.url ?: return true
                return !isSafeLoginUri(uri)
            }

            override fun onReceivedError(view: WebView?, request: WebResourceRequest?, error: WebResourceError?) {
                super.onReceivedError(view, request, error)
                if (request?.isForMainFrame == true) {
                    loadingBar.visibility = View.GONE
                }
            }
        }

        webView.webChromeClient = object : WebChromeClient() {
            override fun onCreateWindow(
                view: WebView,
                isDialog: Boolean,
                isUserGesture: Boolean,
                resultMsg: Message
            ): Boolean {
                val transport = resultMsg.obj as? WebView.WebViewTransport ?: return false
                val popup = WebView(view.context).apply {
                    configureWebSettings(settings, view.settings.userAgentString)
                    webViewClient = object : WebViewClient() {
                        override fun onPageStarted(popupView: WebView, url: String?, favicon: Bitmap?) {
                            super.onPageStarted(popupView, url, favicon)
                            if (url != null && !url.equals("about:blank", ignoreCase = true)) {
                                if (isSafeLoginUri(Uri.parse(url))) {
                                    view.loadUrl(url)
                                }
                                disposePopup(view, popupView)
                            }
                        }

                        override fun shouldOverrideUrlLoading(popupView: WebView, request: WebResourceRequest): Boolean {
                            if (!request.isForMainFrame) return false
                            val url = request.url.toString()
                            if (url.equals("about:blank", ignoreCase = true)) return false
                            if (isSafeLoginUri(request.url)) {
                                view.loadUrl(url)
                            }
                            disposePopup(view, popupView)
                            return true
                        }
                    }
                }
                popupWebViews += popup
                transport.webView = popup
                resultMsg.sendToTarget()
                return true
            }
        }

        webContainer.addView(webView)
        root.addView(webContainer)
        setContentView(root)

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (webView.canGoBack() && stage == Stage.AUTHENTICATING) {
                    webView.goBack()
                } else {
                    finish()
                }
            }
        })

        webView.loadUrl("https://accounts.google.com/ServiceLogin?continue=https%3A%2F%2Fmusic.youtube.com")
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun configureWebSettings(settings: WebSettings, userAgent: String) {
        settings.javaScriptEnabled = true
        settings.domStorageEnabled = true
        settings.mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
        settings.allowFileAccess = false
        settings.allowContentAccess = false
        settings.setSupportZoom(true)
        settings.builtInZoomControls = true
        settings.displayZoomControls = false
        settings.cacheMode = WebSettings.LOAD_DEFAULT
        settings.setSupportMultipleWindows(true)
        settings.userAgentString = userAgent
    }

    private fun isSafeLoginUri(uri: Uri): Boolean {
        val scheme = uri.scheme?.lowercase() ?: return false
        val host = uri.host ?: return false
        return scheme == "https" && host.isNotBlank() && uri.userInfo == null
    }

    private fun disposePopup(parent: WebView, popup: WebView) {
        parent.post {
            if (popupWebViews.remove(popup)) {
                popup.stopLoading()
                popup.removeAllViews()
                popup.destroy()
            }
        }
    }

    private fun updateOnMusicHost(url: String?) {
        val uri = url?.let { runCatching { Uri.parse(it) }.getOrNull() }
        onYouTubeMusic = uri?.scheme == "https" && uri.host == "music.youtube.com"
        btnDone.visibility = if (onYouTubeMusic && stage == Stage.AUTHENTICATING) View.VISIBLE else View.GONE
    }

    private fun handleMusicPageLoaded(url: String?, manual: Boolean) {
        updateOnMusicHost(url)
        if (!onYouTubeMusic) return

        when (stage) {
            Stage.AUTHENTICATING -> {
                val cookies = CookieManager.getInstance().getCookie("https://music.youtube.com").orEmpty()
                if (!AccountPrefs.hasSupportedYouTubeAuthCookie(cookies)) {
                    if (manual) {
                        Toast.makeText(this, "Please sign in to your Google account first", Toast.LENGTH_SHORT).show()
                    }
                    return
                }
                stage = Stage.CHECKING_ACCOUNTS
                loadingBar.visibility = View.VISIBLE
                lifecycleScope.launch {
                    val authData = extractAuthData()
                    if (authData == null) {
                        stage = Stage.AUTHENTICATING
                        loadingBar.visibility = View.GONE
                        Toast.makeText(this@LoginActivity, "Could not read YouTube session, retrying...", Toast.LENGTH_SHORT).show()
                        return@launch
                    }
                    checkAccountsAndComplete(authData)
                }
            }

            Stage.SWITCHING_ACCOUNT -> {
                stage = Stage.COMPLETING
                loadingBar.visibility = View.VISIBLE
                lifecycleScope.launch {
                    val authData = extractAuthData()
                    if (authData == null) {
                        stage = Stage.AUTHENTICATING
                        loadingBar.visibility = View.GONE
                        Toast.makeText(this@LoginActivity, "Could not switch account", Toast.LENGTH_SHORT).show()
                        return@launch
                    }
                    finalizeLogin(authData, null)
                }
            }

            else -> Unit
        }
    }

    private suspend fun extractAuthData(): AuthData? {
        val viewUrl = webView.url ?: return null
        val uri = runCatching { Uri.parse(viewUrl) }.getOrNull() ?: return null
        if (uri.scheme != "https" || uri.host != "music.youtube.com") return null
        val cookie = CookieManager.getInstance().getCookie("https://music.youtube.com").orEmpty()
        if (!AccountPrefs.hasSupportedYouTubeAuthCookie(cookie)) return null

        fun readConfig(key: String): Deferred<String?> {
            val deferred = CompletableDeferred<String?>()
            val script = """
                (function() {
                    if (window.location.origin !== 'https://music.youtube.com') return null;
                    if (window.yt && window.yt.config_ && window.yt.config_.$key !== undefined) {
                        return String(window.yt.config_.$key);
                    }
                    if (window.ytcfg && typeof window.ytcfg.get === 'function') {
                        var v = window.ytcfg.get('$key');
                        return v !== undefined && v !== null ? String(v) : null;
                    }
                    return null;
                })();
            """.trimIndent()
            webView.evaluateJavascript(script) { value ->
                val parsed = runCatching {
                    (Json.parseToJsonElement(value) as? JsonPrimitive)?.contentOrNull
                }.getOrNull()
                deferred.complete(parsed)
            }
            return deferred
        }

        return withTimeoutOrNull(5_000L) {
            fun String?.clean() = this?.takeUnless { it.isBlank() || it == "null" || it == "undefined" }
            val visitor = readConfig("VISITOR_DATA").await().clean().orEmpty()
            val dataSyncId = readConfig("DATASYNC_ID").await().clean().orEmpty()
            val authUser = readConfig("SESSION_INDEX").await().clean().orEmpty()
            AuthData(
                cookie = cookie,
                visitorData = visitor,
                dataSyncId = dataSyncId,
                authUser = authUser
            )
        }
    }

    private suspend fun checkAccountsAndComplete(authData: AuthData) {
        val accounts = runCatching {
            AuthManager.fetchAccounts(
                cookie = authData.cookie,
                visitorData = authData.visitorData,
                dataSyncId = authData.dataSyncId,
                authUser = authData.authUser
            )
        }.getOrDefault(emptyList())

        if (accounts.size > 1) {
            stage = Stage.SELECTING_ACCOUNT
            loadingBar.visibility = View.GONE
            showChannelPicker(authData, accounts)
        } else {
            val resolvedSyncId = AuthManager.activeAccountDataSyncId(authData.dataSyncId, accounts)
            finalizeLogin(authData.copy(dataSyncId = resolvedSyncId), accounts)
        }
    }

    private fun showChannelPicker(authData: AuthData, accounts: List<AccountsListResponse.Account>) {
        val labels = accounts.map { acc ->
            val sub = acc.channelHandle ?: acc.byline
            if (!sub.isNullOrBlank()) "${acc.name} ($sub)" else acc.name
        }.toTypedArray()

        var selectedIdx = accounts.indexOfFirst { it.isSelected }.coerceAtLeast(0)

        AlertDialog.Builder(this)
            .setTitle("Choose YouTube Channel")
            .setSingleChoiceItems(labels, selectedIdx) { _, which ->
                selectedIdx = which
            }
            .setCancelable(false)
            .setPositiveButton("Continue") { _, _ ->
                val chosen = accounts.getOrNull(selectedIdx) ?: return@setPositiveButton
                val identity = AuthManager.selectionDataSyncId(chosen, authData.dataSyncId)
                if (identity != null) {
                    stage = Stage.COMPLETING
                    loadingBar.visibility = View.VISIBLE
                    lifecycleScope.launch {
                        finalizeLogin(authData.copy(dataSyncId = identity), accounts)
                    }
                } else if (!chosen.signinUrl.isNullOrBlank()) {
                    val url = chosen.signinUrl!!
                    val absolute = when {
                        url.startsWith("http://") || url.startsWith("https://") -> url
                        url.startsWith("/") -> "https://music.youtube.com$url"
                        else -> "https://music.youtube.com/$url"
                    }
                    stage = Stage.SWITCHING_ACCOUNT
                    loadingBar.visibility = View.VISIBLE
                    webView.loadUrl(absolute)
                } else {
                    stage = Stage.COMPLETING
                    loadingBar.visibility = View.VISIBLE
                    lifecycleScope.launch { finalizeLogin(authData, accounts) }
                }
            }
            .setNegativeButton("Cancel") { _, _ ->
                finish()
            }
            .show()
    }

    private suspend fun finalizeLogin(authData: AuthData, accounts: List<AccountsListResponse.Account>?) {
        stage = Stage.COMPLETING
        val accountInfo = AuthManager.validateAndSaveCredentials(
            cookie = authData.cookie,
            visitorData = authData.visitorData,
            dataSyncId = authData.dataSyncId,
            authUser = authData.authUser,
            knownAccounts = accounts
        )
        if (accountInfo == null) {
            loadingBar.visibility = View.GONE
            stage = Stage.AUTHENTICATING
            Toast.makeText(this, "Could not validate YouTube Music account. Please try again.", Toast.LENGTH_LONG).show()
            return
        }

        CookieManager.getInstance().flush()
        delay(200L)
        webView.stopLoading()
        webView.clearHistory()
        webView.clearCache(true)
        webView.clearFormData()

        Toast.makeText(this, "Signed in as ${accountInfo.name}", Toast.LENGTH_SHORT).show()
        setResult(RESULT_OK)
        finish()
    }

    override fun onDestroy() {
        popupWebViews.toList().forEach {
            it.stopLoading()
            it.removeAllViews()
            it.destroy()
        }
        popupWebViews.clear()
        webView.stopLoading()
        webView.removeAllViews()
        webView.destroy()
        super.onDestroy()
    }
}
