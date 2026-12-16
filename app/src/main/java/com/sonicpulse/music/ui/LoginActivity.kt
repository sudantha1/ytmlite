package com.sonicpulse.music.ui

import android.annotation.SuppressLint
import android.os.Bundle
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import com.sonicpulse.music.R
import com.sonicpulse.music.data.AccountPrefs
import com.sonicpulse.music.data.YouTubeMusicEngine

class LoginActivity : AppCompatActivity() {

    private lateinit var webView: WebView
    private var loginCaptured = false

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        AccountPrefs.init(this)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(getColor(R.color.bg_dark))
        }

        val header = TextView(this).apply {
            text = "Sign in to YouTube Music (Google Account)"
            setTextColor(0xFFFFFFFF.toInt())
            textSize = 16f
            setPadding(40, 36, 40, 28)
        }
        root.addView(header)

        webView = WebView(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                0,
                1f
            )
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.cacheMode = WebSettings.LOAD_DEFAULT
            // Remove "; wv" so Google Sign-In allows login inside WebView
            val cleanUa = settings.userAgentString.replace("; wv", "")
            settings.userAgentString = cleanUa
        }

        CookieManager.getInstance().setAcceptCookie(true)
        CookieManager.getInstance().setAcceptThirdPartyCookies(webView, true)

        webView.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(
                view: WebView?,
                request: WebResourceRequest?
            ): Boolean = false

            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                if (url != null && url.startsWith("https://music.youtube.com")) {
                    checkAndCaptureSession(view)
                }
            }
        }

        root.addView(webView)
        setContentView(root)

        webView.loadUrl(
            "https://accounts.google.com/ServiceLogin?service=youtube&continue=https%3A%2F%2Fmusic.youtube.com"
        )
    }

    private fun checkAndCaptureSession(view: WebView?) {
        if (loginCaptured) return
        val cookies = CookieManager.getInstance().getCookie("https://music.youtube.com").orEmpty()
        if (AccountPrefs.extractSapisid(cookies) == null) return

        loginCaptured = true
        AccountPrefs.cookie = cookies
        CookieManager.getInstance().flush()

        val js = """
            (function() {
                try {
                    var cfg = window.ytcfg;
                    var vd = cfg ? (cfg.get('VISITOR_DATA') || '') : '';
                    var ds = cfg ? (cfg.get('DATASYNC_ID') || '') : '';
                    return vd + '||' + ds;
                } catch(e) {
                    return '||';
                }
            })();
        """.trimIndent()

        view?.evaluateJavascript(js) { rawResult ->
            val cleaned = rawResult?.trim('"')?.replace("\\\"", "\"") ?: "||"
            val parts = cleaned.split("||")
            if (parts.isNotEmpty() && parts[0].isNotBlank()) {
                AccountPrefs.visitorData = parts[0]
            }
            if (parts.size > 1 && parts[1].isNotBlank()) {
                AccountPrefs.dataSyncId = parts[1]
            }
            AccountPrefs.accountName = "Google Account Connected"
            YouTubeMusicEngine.clearAllStreamCache()
            Toast.makeText(this, "Google Account connected!", Toast.LENGTH_SHORT).show()
            setResult(RESULT_OK)
            finish()
        }
    }

    override fun onDestroy() {
        webView.destroy()
        super.onDestroy()
    }
}
