package com.volam.cloneandroid.ui

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import android.view.ViewGroup
import android.webkit.JavascriptInterface
import android.webkit.JsPromptResult
import android.webkit.JsResult
import android.webkit.WebChromeClient
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.core.content.ContextCompat
import com.volam.cloneandroid.core.CoordinatorService

class MainActivity : Activity() {

    private val mainHandler = Handler(Looper.getMainLooper())
    private var webView: WebView? = null
    private var bgReleaseRunnable: Runnable? = null

    private val exitReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == CoordinatorService.ACTION_EXIT_UI) {
                finishAndRemoveTask()
            }
        }
    }

    private inner class NativeUiBridge {
        @JavascriptInterface
        fun requestBatteryOptExemption(): Boolean {
            return try {
                val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
                if (!pm.isIgnoringBatteryOptimizations(packageName)) {
                    val i = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                        data = Uri.parse("package:$packageName")
                    }
                    startActivity(i)
                }
                true
            } catch (_: Throwable) {
                false
            }
        }

        @JavascriptInterface
        fun isIgnoringBatteryOpt(): Boolean {
            return try {
                val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
                pm.isIgnoringBatteryOptimizations(packageName)
            } catch (_: Throwable) {
                false
            }
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        ContextCompat.registerReceiver(
            this,
            exitReceiver,
            IntentFilter(CoordinatorService.ACTION_EXIT_UI),
            ContextCompat.RECEIVER_NOT_EXPORTED
        )

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 101)
            }
        }

        ContextCompat.startForegroundService(this, Intent(this, CoordinatorService::class.java))
        attachDashboardWebView()
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun attachDashboardWebView() {
        if (webView != null) return
        val wv = WebView(this).apply {
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.databaseEnabled = false
            settings.cacheMode = WebSettings.LOAD_NO_CACHE
            settings.useWideViewPort = true
            settings.loadWithOverviewMode = true
            addJavascriptInterface(NativeUiBridge(), "__androidNativeUi")
            webViewClient = WebViewClient()
            webChromeClient = object : WebChromeClient() {
                override fun onJsAlert(view: WebView?, url: String?, message: String?, result: JsResult?): Boolean {
                    android.app.AlertDialog.Builder(this@MainActivity)
                        .setMessage(message)
                        .setPositiveButton("OK") { _, _ -> result?.confirm() }
                        .setOnCancelListener { result?.cancel() }
                        .show()
                    return true
                }

                override fun onJsConfirm(view: WebView?, url: String?, message: String?, result: JsResult?): Boolean {
                    android.app.AlertDialog.Builder(this@MainActivity)
                        .setMessage(message)
                        .setPositiveButton("Đồng ý") { _, _ -> result?.confirm() }
                        .setNegativeButton("Hủy") { _, _ -> result?.cancel() }
                        .setOnCancelListener { result?.cancel() }
                        .show()
                    return true
                }

                override fun onJsPrompt(
                    view: WebView?,
                    url: String?,
                    message: String?,
                    defaultValue: String?,
                    result: JsPromptResult?
                ): Boolean {
                    result?.cancel()
                    return true
                }
            }
        }

        setContentView(wv)
        webView = wv

        val port = CoordinatorService.instance?.store?.getSettings()?.port ?: 8787
        wv.postDelayed({ wv.loadUrl("http://127.0.0.1:$port") }, 300L)
    }

    private fun releaseDashboardWebView() {
        val wv = webView ?: return
        webView = null
        try {
            wv.evaluateJavascript("(function(){try{if(window.__es)window.__es.close();}catch(e){}})();", null)
            wv.stopLoading()
            wv.loadUrl("about:blank")
            wv.clearCache(false)
            (wv.parent as? ViewGroup)?.removeView(wv)
            wv.removeAllViews()
            wv.destroy()
        } catch (_: Throwable) {}
        System.gc()
    }

    override fun onStart() {
        super.onStart()
        bgReleaseRunnable?.let { mainHandler.removeCallbacks(it) }
        bgReleaseRunnable = null
        if (webView == null) {
            attachDashboardWebView()
        }
    }

    override fun onStop() {
        super.onStop()
        if (!isChangingConfigurations) {
            bgReleaseRunnable?.let { mainHandler.removeCallbacks(it) }
            val r = Runnable { releaseDashboardWebView() }
            bgReleaseRunnable = r
            mainHandler.postDelayed(r, 10_000L)
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        moveTaskToBack(true)
    }

    override fun onDestroy() {
        bgReleaseRunnable?.let { mainHandler.removeCallbacks(it) }
        bgReleaseRunnable = null
        try { unregisterReceiver(exitReceiver) } catch (_: Throwable) {}
        releaseDashboardWebView()
        super.onDestroy()
    }
}
