package com.volam.cloneandroid.ui

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.TypedValue
import android.view.Gravity
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.HttpAuthHandler
import android.webkit.WebChromeClient
import android.webkit.WebSettings
import android.webkit.WebStorage
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import androidx.webkit.ProxyConfig
import androidx.webkit.ProxyController
import androidx.webkit.WebViewFeature
import com.volam.cloneandroid.core.CoordinatorService
import com.volam.cloneandroid.data.DEFAULT_GAME_URL
import com.volam.cloneandroid.inject.JsScripts
import org.json.JSONObject

class InspectActivity : Activity() {

    companion object {
        const val ACTION_INSPECT_CLOSED = "com.volam.cloneandroid.ACTION_INSPECT_CLOSED"
        const val EXTRA_ACCOUNT_ID = "accountId"
        const val EXTRA_USERNAME = "username"
        const val EXTRA_PASSWORD = "password"
        const val EXTRA_CHAR_NAME = "charName"
        const val EXTRA_GAME_URL = "gameUrl"
        const val EXTRA_PROXY_URL = "proxyUrl"
        const val EXTRA_PROXY_USER = "proxyUser"
        const val EXTRA_PROXY_PASS = "proxyPass"
        const val EXTRA_COOKIES = "cookies"
        const val EXTRA_LOCAL_JSON = "localJson"
        const val EXTRA_SESSION_JSON = "sessionJson"
        const val EXTRA_WAS_RUNNING = "wasRunning"
        const val EXTRA_UPDATED_LOCAL_JSON = "updatedLocalJson"
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private var webView: WebView? = null
    private var accountId: String = ""
    private var wasRunning: Boolean = false
    private var proxyUser: String = ""
    private var proxyPass: String = ""
    private var closedNotified: Boolean = false
    private var autoStepAttempt: Int = 0

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        accountId = intent.getStringExtra(EXTRA_ACCOUNT_ID) ?: ""
        val username = intent.getStringExtra(EXTRA_USERNAME) ?: ""
        val password = intent.getStringExtra(EXTRA_PASSWORD) ?: ""
        val charName = intent.getStringExtra(EXTRA_CHAR_NAME) ?: ""
        val gameUrl = (intent.getStringExtra(EXTRA_GAME_URL) ?: DEFAULT_GAME_URL).ifBlank { DEFAULT_GAME_URL }
        val proxyUrl = intent.getStringExtra(EXTRA_PROXY_URL) ?: ""
        proxyUser = intent.getStringExtra(EXTRA_PROXY_USER) ?: ""
        proxyPass = intent.getStringExtra(EXTRA_PROXY_PASS) ?: ""
        val cookies = intent.getStringExtra(EXTRA_COOKIES) ?: ""
        val localJson = intent.getStringExtra(EXTRA_LOCAL_JSON) ?: "{}"
        val sessionJson = intent.getStringExtra(EXTRA_SESSION_JSON) ?: "{}"
        wasRunning = intent.getBooleanExtra(EXTRA_WAS_RUNNING, false)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#0b101b"))
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }

        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(Color.parseColor("#111827"))
            setPadding(24, 16, 24, 16)
        }

        val titleTv = TextView(this).apply {
            text = "👁 ${charName.ifBlank { username }}"
            setTextColor(Color.parseColor("#f59e0b"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }

        val reloadBtn = Button(this).apply {
            text = "🔄 Tải lại"
            setOnClickListener { webView?.reload() }
        }

        val backBtn = Button(this).apply {
            text = "⬅ Chạy ẩn"
            setOnClickListener { closeAndReturnToHeadless() }
        }

        bar.addView(titleTv)
        bar.addView(reloadBtn)
        bar.addView(backBtn)

        val wv = WebView(this).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
        }
        webView = wv

        root.addView(bar)
        root.addView(wv)
        setContentView(root)

        val launchGame = Runnable {
            setupAndLoadWebView(wv, gameUrl, username, password, charName, cookies, localJson, sessionJson)
        }

        if (WebViewFeature.isFeatureSupported(WebViewFeature.PROXY_OVERRIDE)) {
            val ctrl = ProxyController.getInstance()
            val exec = java.util.concurrent.Executor { r -> mainHandler.post(r) }
            if (proxyUrl.isNotEmpty()) {
                val cfg = ProxyConfig.Builder()
                    .addProxyRule(proxyUrl)
                    .addBypassRule("127.0.0.1")
                    .addBypassRule("localhost")
                    .build()
                ctrl.setProxyOverride(cfg, exec, launchGame)
            } else {
                ctrl.clearProxyOverride(exec, launchGame)
            }
        } else {
            launchGame.run()
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun setupAndLoadWebView(
        wv: WebView,
        gameUrl: String,
        username: String,
        password: String,
        charName: String,
        cookies: String,
        localJson: String,
        sessionJson: String
    ) {
        val ws = wv.settings
        ws.javaScriptEnabled = true
        ws.domStorageEnabled = true
        ws.databaseEnabled = true
        ws.loadsImagesAutomatically = true
        ws.blockNetworkImage = false
        ws.useWideViewPort = true
        ws.loadWithOverviewMode = true
        ws.cacheMode = WebSettings.LOAD_DEFAULT

        val cm = CookieManager.getInstance()
        cm.setAcceptCookie(true)
        cm.setAcceptThirdPartyCookies(wv, true)
        cm.removeAllCookies(null)
        if (cookies.isNotBlank()) {
            for (part in cookies.split(';')) {
                val kv = part.trim()
                if (kv.isNotEmpty()) cm.setCookie(gameUrl, kv)
            }
        }
        cm.flush()

        val injectStorageScript = """
            (function(){try{
              window.__pcVisibleInspect = true;
              var dl = $localJson;
              if (dl && typeof dl === 'object') {
                for (var k in dl) if (Object.prototype.hasOwnProperty.call(dl, k)) {
                  var val = dl[k];
                  if (k === 'jxidle_ui' && typeof val === 'string') {
                    try { var u = JSON.parse(val); if (u && typeof u === 'object') { u.black = false; val = JSON.stringify(u); } } catch(eU) {}
                  }
                  localStorage.setItem(k, val);
                }
              }
              var ds = $sessionJson;
              if (ds && typeof ds === 'object') {
                for (var s in ds) if (Object.prototype.hasOwnProperty.call(ds, s)) sessionStorage.setItem(s, ds[s]);
              }
            }catch(e){}})();
        """.trimIndent()

        wv.webChromeClient = WebChromeClient()
        wv.webViewClient = object : WebViewClient() {
            override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                super.onPageStarted(view, url, favicon)
                view?.evaluateJavascript(injectStorageScript, null)
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                view?.evaluateJavascript(injectStorageScript, null)
                scheduleAutoAdvance(wv, username, password, charName)
            }

            override fun onReceivedHttpAuthRequest(
                view: WebView?,
                handler: HttpAuthHandler?,
                host: String?,
                realm: String?
            ) {
                if (handler != null && proxyUser.isNotEmpty()) {
                    handler.proceed(proxyUser, proxyPass)
                } else {
                    super.onReceivedHttpAuthRequest(view, handler, host, realm)
                }
            }
        }

        wv.loadUrl(gameUrl)
    }

    private fun scheduleAutoAdvance(wv: WebView, username: String, password: String, charName: String) {
        if (autoStepAttempt >= 35 || isFinishing) return
        autoStepAttempt++
        mainHandler.postDelayed({
            if (isFinishing || closedNotified) return@postDelayed
            val probe = JsScripts.buildLoginAndProbeScript(username, password, charName).trim().removeSuffix(";")
            val wrapped = "(function(){ Promise.resolve($probe).then(function(r){ if(r&&r.phase==='IN_GAME') window.__pcInspectInGame=true; }); })();"
            wv.evaluateJavascript(wrapped, null)
            wv.evaluateJavascript("(function(){return window.__pcInspectInGame?'1':'0';})();") { v ->
                if (!v.orEmpty().contains("1")) {
                    scheduleAutoAdvance(wv, username, password, charName)
                }
            }
        }, 1200L)
    }

    private fun closeAndReturnToHeadless() {
        if (closedNotified) {
            finish()
            return
        }
        closedNotified = true
        val wv = webView
        if (wv == null) {
            notifyClosed("{}")
            finish()
            return
        }
        wv.evaluateJavascript(
            "(function(){var o={};try{for(var i=0;i<localStorage.length;i++){var k=localStorage.key(i);if(k)o[k]=localStorage.getItem(k);}}catch(e){}return JSON.stringify(o);})();"
        ) { raw ->
            val snap = try {
                if (raw != null && raw.startsWith("\"")) JSONObject("{\"v\":$raw}").getString("v") else (raw ?: "{}")
            } catch (_: Exception) {
                "{}"
            }
            cleanupInspectStorage()
            notifyClosed(snap)
            finish()
            mainHandler.postDelayed({ android.os.Process.killProcess(android.os.Process.myPid()) }, 350L)
        }
    }

    private fun cleanupInspectStorage() {
        try {
            CookieManager.getInstance().removeAllCookies(null)
            CookieManager.getInstance().flush()
        } catch (_: Throwable) {}
        try {
            WebStorage.getInstance().deleteAllData()
        } catch (_: Throwable) {}
    }

    private fun notifyClosed(localJson: String) {
        sendBroadcast(Intent(ACTION_INSPECT_CLOSED).setPackage(packageName).apply {
            putExtra(EXTRA_ACCOUNT_ID, accountId)
            putExtra(EXTRA_UPDATED_LOCAL_JSON, localJson)
            putExtra(EXTRA_WAS_RUNNING, wasRunning)
        })
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        closeAndReturnToHeadless()
    }

    override fun onDestroy() {
        if (!closedNotified) {
            closedNotified = true
            cleanupInspectStorage()
            notifyClosed("")
        }
        mainHandler.removeCallbacksAndMessages(null)
        webView?.let { wv ->
            try {
                wv.stopLoading()
                wv.loadUrl("about:blank")
                wv.clearCache(false)
                wv.removeAllViews()
                wv.destroy()
            } catch (_: Throwable) {}
        }
        webView = null
        super.onDestroy()
        if (isFinishing) {
            android.os.Handler(android.os.Looper.getMainLooper()).postDelayed(
                { android.os.Process.killProcess(android.os.Process.myPid()) },
                350L
            )
        }
    }
}
