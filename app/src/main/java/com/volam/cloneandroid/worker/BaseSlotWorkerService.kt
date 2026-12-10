package com.volam.cloneandroid.worker

import android.annotation.SuppressLint
import android.app.Service
import android.content.Intent
import android.graphics.Bitmap
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.os.Process
import android.util.Base64
import android.view.View
import android.webkit.CookieManager
import android.webkit.HttpAuthHandler
import android.webkit.JavascriptInterface
import android.webkit.JsResult
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebStorage
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.webkit.ProxyConfig
import androidx.webkit.ProxyController
import androidx.webkit.WebViewFeature
import com.volam.cloneandroid.data.AutoConfig
import com.volam.cloneandroid.data.DEFAULT_GAME_URL
import com.volam.cloneandroid.data.TransferConfig
import com.volam.cloneandroid.inject.JsScripts
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.lang.ref.WeakReference
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

open class BaseSlotWorkerService : Service() {

    companion object {
        private val TRANSPARENT_PNG = Base64.decode(
            "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAACklEQVR4nGMAAQAABQABDQottAAAAABJRU5ErkJggg==",
            Base64.DEFAULT
        )
        private val EMPTY_BYTES = ByteArray(0)
        private val IMAGE_EXT_REGEX = Regex(".*\\.(png|jpe?g|gif|webp|ico|bmp|svg)(\\?.*)?$", RegexOption.IGNORE_CASE)
        private val MEDIA_FONT_EXT_REGEX = Regex(".*\\.(mp3|ogg|wav|m4a|aac|woff2?|ttf|otf)(\\?.*)?$", RegexOption.IGNORE_CASE)
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val asyncCounter = AtomicInteger(1)
    private val pendingAsync = ConcurrentHashMap<Int, (String) -> Unit>()

    private var replyTo: Messenger? = null
    private var webView: WebView? = null

    private var accountId: String = ""
    private var username: String = ""
    private var password: String = ""
    private var charName: String = ""
    private var role: String = "CLONE"
    private var gameUrl: String = DEFAULT_GAME_URL
    private var proxyUrl: String = ""
    private var proxyUser: String = ""
    private var proxyPass: String = ""
    private var autoConfig: AutoConfig = AutoConfig()
    private var sessionSnapshot: JSONObject? = null
    private var tabIndex: Int = 0
    private var fpsMs: Int = 130
    private var blockAssets: Boolean = true
    private var lightCanvas: Boolean = true
    private var softReloadMin: Int = 90

    private var currentStatus: String = "STOPPED"
    private var currentPhase: String = "OFFLINE"
    private var autoInstalled: Boolean = false
    private var lastAutoPushAt: Long = 0L
    private var lastReloadAt: Long = 0L
    private var lastSnapshotAt: Long = 0L
    private var loadingSince: Long = 0L
    private var lastStuckReloadAt: Long = 0L
    private var isActive: Boolean = false
    private var pollBusy: Boolean = false
    private var transferBusy: Boolean = false

    private val pollRunnable = object : Runnable {
        override fun run() {
            if (!isActive) return
            runPollStep()
            mainHandler.postDelayed(this, 2500L)
        }
    }

    private class IncomingHandler(service: BaseSlotWorkerService) : Handler(Looper.getMainLooper()) {
        private val ref = WeakReference(service)
        override fun handleMessage(msg: Message) {
            ref.get()?.handleCommand(msg)
        }
    }

    private val incomingMessenger = Messenger(IncomingHandler(this))

    override fun onBind(intent: Intent?): IBinder = incomingMessenger.binder

    private inner class AndroidHostBridge {
        @JavascriptInterface
        fun emit(payloadJson: String) {
            mainHandler.post {
                if (!isActive) return@post
                sendEvent(SlotProtocol.EVT_BRIDGE_MSG, Bundle().apply {
                    putString(SlotProtocol.KEY_ACCOUNT_ID, accountId)
                    putString(SlotProtocol.KEY_PAYLOAD, payloadJson)
                })
            }
        }

        @JavascriptInterface
        fun onAsyncResult(cbId: Int, jsonStr: String) {
            val cb = pendingAsync.remove(cbId) ?: return
            mainHandler.post { cb(jsonStr) }
        }
    }

    private fun handleCommand(msg: Message) {
        if (msg.replyTo != null) {
            replyTo = msg.replyTo
        }
        val b = msg.data
        when (msg.what) {
            SlotProtocol.CMD_REGISTER_CLIENT -> {}
            SlotProtocol.CMD_START -> startSession(b)
            SlotProtocol.CMD_STOP -> stopSession(
                gracefulLogout = b.getBoolean(SlotProtocol.KEY_GRACEFUL_LOGOUT, false),
                requestId = b.getString(SlotProtocol.KEY_REQUEST_ID, "")
            )
            SlotProtocol.CMD_PUSH_AUTO -> {
                val acStr = b.getString(SlotProtocol.KEY_AUTO_CONFIG, "")
                val imm = b.getBoolean(SlotProtocol.KEY_IMMEDIATE, true)
                if (acStr.isNotEmpty()) {
                    try {
                        autoConfig = AutoConfig.fromJson(JSONObject(acStr), role)
                    } catch (_: Exception) {}
                }
                pushAutoToPage(imm)
            }
            SlotProtocol.CMD_RUN_TRANSFER -> runTransfer(b)
            SlotProtocol.CMD_RUN_CLAIM_MAIL -> runClaimMail(b.getString(SlotProtocol.KEY_REQUEST_ID, ""))
            SlotProtocol.CMD_SCAN_CHAR_NAME -> runScanCharName(b.getString(SlotProtocol.KEY_REQUEST_ID, ""))
            SlotProtocol.CMD_FREE_RAM -> freeRamNow()
            SlotProtocol.CMD_EXPORT_INSPECT_SESSION -> exportInspectSession(b.getString(SlotProtocol.KEY_REQUEST_ID, ""))
            SlotProtocol.CMD_KILL_PROCESS -> {
                isActive = false
                mainHandler.removeCallbacksAndMessages(null)
                destroyWebView()
                stopSelf()
                Process.killProcess(Process.myPid())
            }
        }
    }

    private fun startSession(b: Bundle) {
        isActive = true
        autoInstalled = false
        pollBusy = false
        transferBusy = false

        accountId = b.getString(SlotProtocol.KEY_ACCOUNT_ID, "")
        username = b.getString(SlotProtocol.KEY_USERNAME, "")
        password = b.getString(SlotProtocol.KEY_PASSWORD, "")
        charName = b.getString(SlotProtocol.KEY_CHAR_NAME, "")
        role = b.getString(SlotProtocol.KEY_ROLE, "CLONE")
        gameUrl = b.getString(SlotProtocol.KEY_GAME_URL, DEFAULT_GAME_URL).ifBlank { DEFAULT_GAME_URL }
        proxyUrl = b.getString(SlotProtocol.KEY_PROXY_URL, "")
        proxyUser = b.getString(SlotProtocol.KEY_PROXY_USER, "")
        proxyPass = b.getString(SlotProtocol.KEY_PROXY_PASS, "")
        tabIndex = b.getInt(SlotProtocol.KEY_TAB_INDEX, 0)
        fpsMs = b.getInt(SlotProtocol.KEY_FPS_MS, 130)
        blockAssets = b.getBoolean(SlotProtocol.KEY_BLOCK_ASSETS, true)
        lightCanvas = b.getBoolean(SlotProtocol.KEY_LIGHT_CANVAS, true)
        softReloadMin = b.getInt(SlotProtocol.KEY_SOFT_RELOAD_MIN, 90).coerceIn(30, 1440)

        val acStr = b.getString(SlotProtocol.KEY_AUTO_CONFIG, "")
        autoConfig = try {
            if (acStr.isNotEmpty()) AutoConfig.fromJson(JSONObject(acStr), role) else AutoConfig.defaultForRole(role)
        } catch (_: Exception) {
            AutoConfig.defaultForRole(role)
        }

        val snapStr = b.getString(SlotProtocol.KEY_SNAPSHOT, "")
        sessionSnapshot = try {
            if (snapStr.isNotEmpty()) JSONObject(snapStr) else null
        } catch (_: Exception) {
            null
        }

        currentStatus = "LOGGING_IN"
        currentPhase = "NAVIGATING"
        lastReloadAt = System.currentTimeMillis()
        lastSnapshotAt = System.currentTimeMillis()
        loadingSince = System.currentTimeMillis()
        lastStuckReloadAt = 0L

        applyProxyAndLaunch()
    }

    private fun applyProxyAndLaunch() {
        val afterProxy = Runnable {
            if (!isActive) return@Runnable
            createAndLoadWebView()
            mainHandler.removeCallbacks(pollRunnable)
            mainHandler.postDelayed(pollRunnable, 1800L)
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
                ctrl.setProxyOverride(cfg, exec, afterProxy)
            } else {
                ctrl.clearProxyOverride(exec, afterProxy)
            }
        } else {
            afterProxy.run()
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun createAndLoadWebView() {
        destroyWebView()
        clearBrowserDataSync()

        val wv = WebView(applicationContext)
        wv.setLayerType(View.LAYER_TYPE_NONE, null)
        wv.layout(0, 0, 360, 640)

        val ws = wv.settings
        ws.javaScriptEnabled = true
        ws.domStorageEnabled = true
        ws.databaseEnabled = true
        ws.mediaPlaybackRequiresUserGesture = true
        ws.useWideViewPort = true
        ws.loadWithOverviewMode = true
        ws.cacheMode = WebSettings.LOAD_DEFAULT
        if (blockAssets) {
            ws.loadsImagesAutomatically = false
            ws.blockNetworkImage = true
        } else {
            ws.loadsImagesAutomatically = true
            ws.blockNetworkImage = false
        }

        val cm = CookieManager.getInstance()
        cm.setAcceptCookie(true)
        cm.setAcceptThirdPartyCookies(wv, true)

        wv.addJavascriptInterface(AndroidHostBridge(), "__androidHost")
        wv.webChromeClient = object : WebChromeClient() {
            override fun onJsAlert(view: WebView?, url: String?, message: String?, result: JsResult?): Boolean {
                result?.confirm()
                return true
            }

            override fun onJsConfirm(view: WebView?, url: String?, message: String?, result: JsResult?): Boolean {
                result?.confirm()
                return true
            }
        }

        wv.webViewClient = object : WebViewClient() {
            override fun shouldInterceptRequest(view: WebView?, request: WebResourceRequest?): WebResourceResponse? {
                if (!blockAssets || request == null) return super.shouldInterceptRequest(view, request)
                val urlStr = request.url?.toString() ?: return null
                if (urlStr.startsWith("data:") || urlStr.startsWith("blob:")) return null
                if (IMAGE_EXT_REGEX.matches(urlStr)) {
                    return WebResourceResponse("image/png", "binary", ByteArrayInputStream(TRANSPARENT_PNG))
                }
                if (MEDIA_FONT_EXT_REGEX.matches(urlStr)) {
                    return WebResourceResponse("application/octet-stream", "binary", ByteArrayInputStream(EMPTY_BYTES))
                }
                return super.shouldInterceptRequest(view, request)
            }

            override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                super.onPageStarted(view, url, favicon)
                val preload = JsScripts.buildPreloadScript(
                    tabIndex = tabIndex,
                    accountId = accountId,
                    fpsHeadlessMs = fpsMs,
                    disableCanvasRender = lightCanvas,
                    sessionSnapshot = sessionSnapshot
                )
                view?.evaluateJavascript(preload, null)
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                val preload = JsScripts.buildPreloadScript(
                    tabIndex = tabIndex,
                    accountId = accountId,
                    fpsHeadlessMs = fpsMs,
                    disableCanvasRender = lightCanvas,
                    sessionSnapshot = sessionSnapshot
                )
                view?.evaluateJavascript(preload, null)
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

        webView = wv
        wv.loadUrl(gameUrl)
    }

    private fun evalAsyncJs(script: String, timeoutMs: Long = 10_000L, onDone: (JSONObject?) -> Unit) {
        val wv = webView
        if (wv == null || !isActive) {
            onDone(null)
            return
        }
        val cbId = asyncCounter.getAndIncrement()
        val timeoutRun = Runnable {
            val removed = pendingAsync.remove(cbId)
            if (removed != null) onDone(null)
        }
        pendingAsync[cbId] = { rawJson ->
            mainHandler.removeCallbacks(timeoutRun)
            val parsed = try {
                val wrap = JSONObject(rawJson)
                if (wrap.optBoolean("ok", false)) wrap else null
            } catch (_: Exception) {
                null
            }
            onDone(parsed)
        }
        mainHandler.postDelayed(timeoutRun, timeoutMs)

        val trimmed = script.trim().removeSuffix(";")
        val wrapper = """
(function(){
  var __id = $cbId;
  try {
    Promise.resolve($trimmed).then(
      function(r){ try { window.__androidHost && window.__androidHost.onAsyncResult(__id, JSON.stringify({ok:true,result:r})); } catch(e){} },
      function(err){ try { window.__androidHost && window.__androidHost.onAsyncResult(__id, JSON.stringify({ok:false,error:(err&&err.message)?err.message:String(err)})); } catch(e){} }
    );
  } catch (eSync) {
    try { window.__androidHost && window.__androidHost.onAsyncResult(__id, JSON.stringify({ok:false,error:eSync.message})); } catch(e2){}
  }
})();
        """.trimIndent()
        wv.evaluateJavascript(wrapper, null)
    }

    private fun runPollStep() {
        val wv = webView ?: return
        if (!isActive || pollBusy) return
        pollBusy = true

        val probeScript = JsScripts.buildLoginAndProbeScript(username, password, charName)
        evalAsyncJs(probeScript, 8000L) { wrap ->
            try {
                if (!isActive) return@evalAsyncJs
                val probe = wrap?.optJSONObject("result") ?: return@evalAsyncJs
                val phase = probe.optString("phase", "")
                val action = probe.optString("action", "")
                val loginErr = probe.optString("loginError", "")
                val detChar = probe.optString("charName", "")
                if (detChar.isNotEmpty()) charName = detChar
                val gold = probe.optLong("gold", 0L)
                val knb = probe.optLong("knb", 0L)
                val mapName = probe.optString("mapName", "")
                val autoState = probe.opt("autoState")

                val now = System.currentTimeMillis()
                if (phase == "IN_GAME") {
                    currentStatus = "RUNNING"
                    currentPhase = "IN_GAME"
                    loadingSince = 0L

                    val verOk = autoState != null && autoState != JSONObject.NULL
                    if (!autoInstalled || !verOk) {
                        val autoScript = JsScripts.buildAutoPilotInjectScript(
                            context = applicationContext,
                            tabIndex = tabIndex,
                            autoConfig = autoConfig,
                            touchMs = 0L,
                            immediate = true
                        )
                        wv.evaluateJavascript(autoScript, null)
                        autoInstalled = true
                        lastAutoPushAt = now
                    } else if (now - lastAutoPushAt > 45_000L) {
                        pushAutoToPage(false)
                    }

                    if (now - lastSnapshotAt >= 55_000L) {
                        lastSnapshotAt = now
                        wv.evaluateJavascript("(function(){return window.__pcSnapshotStorage?window.__pcSnapshotStorage():null;})();") { raw ->
                            saveSnapshotFromEval(raw)
                        }
                    }
                } else {
                    if (currentStatus == "RUNNING") {
                        currentStatus = "LOGGING_IN"
                        autoInstalled = false
                    }
                    currentPhase = phase.ifBlank { currentPhase }
                    if (phase == "LOADING") {
                        if (loadingSince == 0L) loadingSince = now
                        if (now - loadingSince >= 45_000L && now - lastStuckReloadAt >= 45_000L) {
                            lastStuckReloadAt = now
                            loadingSince = now
                            autoInstalled = false
                            wv.reload()
                        }
                    } else {
                        loadingSince = 0L
                    }
                }

                // Read JS heap estimate + runtime memory
                wv.evaluateJavascript(
                    "(function(){try{var p=window.performance&&performance.memory;return p?Math.round((p.usedJSHeapSize/1048576)*10)/10:0;}catch(e){return 0;}})();"
                ) { heapStr ->
                    val jsHeap = heapStr?.trim()?.toDoubleOrNull() ?: 0.0
                    val heapFinal = if (jsHeap > 0) jsHeap else {
                        val rt = Runtime.getRuntime()
                        ((rt.totalMemory() - rt.freeMemory()) / (1024.0 * 1024.0) * 10).toLong() / 10.0
                    }

                    sendEvent(SlotProtocol.EVT_STATUS, Bundle().apply {
                        putString(SlotProtocol.KEY_ACCOUNT_ID, accountId)
                        putString(SlotProtocol.KEY_STATUS, currentStatus)
                        putString(SlotProtocol.KEY_PHASE, currentPhase)
                        putString(SlotProtocol.KEY_ERROR, if (phase == "IN_GAME") "" else loginErr)
                        putString(SlotProtocol.KEY_CHAR_NAME, detChar)
                        putLong(SlotProtocol.KEY_GOLD, gold)
                        putLong(SlotProtocol.KEY_KNB, knb)
                        putString(SlotProtocol.KEY_MAP_NAME, mapName)
                        if (phase != "IN_GAME" && action.isNotEmpty()) {
                            putString(SlotProtocol.KEY_ACTION_STATUS, action)
                        }
                        putDouble(SlotProtocol.KEY_HEAP_MB, heapFinal)
                        putBoolean(SlotProtocol.KEY_AUTO_INSTALLED, autoInstalled)
                    })
                }

                // Soft reload guard
                val reloadMs = softReloadMin * 60_000L
                if (lastReloadAt > 0L && (now - lastReloadAt) >= reloadMs) {
                    lastReloadAt = now
                    wv.evaluateJavascript("(function(){return window.__pcSnapshotStorage?window.__pcSnapshotStorage():null;})();") { raw ->
                        saveSnapshotFromEval(raw)
                        autoInstalled = false
                        wv.clearCache(false)
                        wv.reload()
                    }
                }
            } finally {
                pollBusy = false
            }
        }
    }

    private fun saveSnapshotFromEval(raw: String?) {
        val clean = raw?.trim() ?: return
        if (clean.isEmpty() || clean == "null" || clean == "undefined") return
        try {
            val obj = JSONObject(clean)
            sessionSnapshot = obj
            sendEvent(SlotProtocol.EVT_SNAPSHOT, Bundle().apply {
                putString(SlotProtocol.KEY_ACCOUNT_ID, accountId)
                putString(SlotProtocol.KEY_SNAPSHOT, obj.toString())
            })
        } catch (_: Exception) {}
    }

    private fun pushAutoToPage(immediate: Boolean) {
        val wv = webView ?: return
        if (!isActive || currentStatus != "RUNNING") return
        val script = JsScripts.buildPushAutoConfigScript(autoConfig, 0L, immediate)
        wv.evaluateJavascript(script, null)
        lastAutoPushAt = System.currentTimeMillis()
    }

    private fun runTransfer(b: Bundle) {
        val reqId = b.getString(SlotProtocol.KEY_REQUEST_ID, "")
        val targetMainChar = b.getString(SlotProtocol.KEY_TARGET_MAIN_CHAR, "")
        val tcStr = b.getString(SlotProtocol.KEY_TRANSFER_CONFIG, "")
        val tc = try {
            if (tcStr.isNotEmpty()) TransferConfig.fromJson(JSONObject(tcStr)) else TransferConfig()
        } catch (_: Exception) {
            TransferConfig()
        }

        if (!isActive || webView == null || currentStatus != "RUNNING") {
            sendEvent(SlotProtocol.EVT_TRANSFER_RESULT, Bundle().apply {
                putString(SlotProtocol.KEY_REQUEST_ID, reqId)
                putString(SlotProtocol.KEY_ACCOUNT_ID, accountId)
                putString(SlotProtocol.KEY_PAYLOAD, JSONObject().apply {
                    put("ok", false)
                    put("error", "Tài khoản chưa sẵn sàng trong game")
                }.toString())
            })
            return
        }
        if (transferBusy) {
            sendEvent(SlotProtocol.EVT_TRANSFER_RESULT, Bundle().apply {
                putString(SlotProtocol.KEY_REQUEST_ID, reqId)
                putString(SlotProtocol.KEY_ACCOUNT_ID, accountId)
                putString(SlotProtocol.KEY_PAYLOAD, JSONObject().apply {
                    put("ok", false)
                    put("error", "Đang thực hiện dồn thư trên tab này...")
                }.toString())
            })
            return
        }
        transferBusy = true

        val isMain = role == "MAIN"
        if (isMain) {
            evalAsyncJs(JsScripts.buildMainClaimMailScript(), 12_000L) { claimWrap ->
                val claimRes = claimWrap?.optJSONObject("result")
                val claimed = claimRes?.optInt("claimed", 0) ?: 0
                if (targetMainChar.isEmpty()) {
                    transferBusy = false
                    sendEvent(SlotProtocol.EVT_TRANSFER_RESULT, Bundle().apply {
                        putString(SlotProtocol.KEY_REQUEST_ID, reqId)
                        putString(SlotProtocol.KEY_ACCOUNT_ID, accountId)
                        putString(SlotProtocol.KEY_PAYLOAD, JSONObject().apply {
                            put("ok", true)
                            put("claimed", claimed)
                            put("sentKnb", 0)
                            put("sentItems", 0)
                            put("note", "Main chỉ nhận thư")
                        }.toString())
                    })
                    return@evalAsyncJs
                }
                mainHandler.postDelayed({
                    runSendMailBatchLoop(reqId, targetMainChar, tc, claimed, 0, 0L, 0, -1L, null)
                }, 800L)
            }
        } else {
            runSendMailBatchLoop(reqId, targetMainChar, tc, 0, 0, 0L, 0, -1L, null)
        }
    }

    private fun runSendMailBatchLoop(
        reqId: String,
        targetChar: String,
        tc: TransferConfig,
        claimed: Int,
        batchIdx: Int,
        accKnb: Long,
        accItems: Int,
        knbAfter: Long,
        lastErr: String?
    ) {
        if (!isActive || batchIdx >= 5) {
            transferBusy = false
            sendTransferFinal(reqId, claimed, accKnb, accItems, knbAfter, lastErr)
            return
        }
        val script = JsScripts.buildCloneSendMailScript(
            targetMainCharName = targetChar,
            keepKnb = tc.keepKnb,
            sendKnbThreshold = tc.sendKnbThreshold,
            categories = tc.categories,
            note = "Android Funnel - $username"
        )
        evalAsyncJs(script, 15_000L) { wrap ->
            val res = wrap?.optJSONObject("result")
            if (res == null || !res.optBoolean("ok", false)) {
                transferBusy = false
                val err = res?.optString("error", "") ?: wrap?.optString("error", "") ?: "Gửi thư thất bại"
                sendTransferFinal(reqId, claimed, accKnb, accItems, knbAfter, err)
                return@evalAsyncJs
            }
            if (res.optBoolean("skipped", false)) {
                transferBusy = false
                val ka = if (res.has("knbAfter")) res.optLong("knbAfter", knbAfter) else knbAfter
                sendTransferFinal(reqId, claimed, accKnb, accItems, ka, null)
                return@evalAsyncJs
            }
            val sKnb = res.optLong("sentKnb", 0L)
            val sItems = res.optInt("sentItems", 0)
            val ka = if (res.has("knbAfter")) res.optLong("knbAfter", knbAfter) else knbAfter
            val newKnb = accKnb + sKnb
            val newItems = accItems + sItems
            if (sItems < 10) {
                transferBusy = false
                sendTransferFinal(reqId, claimed, newKnb, newItems, ka, null)
            } else {
                mainHandler.postDelayed({
                    runSendMailBatchLoop(reqId, targetChar, tc, claimed, batchIdx + 1, newKnb, newItems, ka, null)
                }, 800L)
            }
        }
    }

    private fun sendTransferFinal(
        reqId: String,
        claimed: Int,
        totalKnb: Long,
        totalItems: Int,
        knbAfter: Long,
        errorMsg: String?
    ) {
        val ok = totalKnb > 0 || totalItems > 0 || errorMsg.isNullOrBlank()
        val payload = JSONObject().apply {
            put("ok", ok)
            put("claimed", claimed)
            put("sentKnb", totalKnb)
            put("sentItems", totalItems)
            put("knbAfter", knbAfter)
            if (!errorMsg.isNullOrBlank()) put("error", errorMsg)
        }
        sendEvent(SlotProtocol.EVT_TRANSFER_RESULT, Bundle().apply {
            putString(SlotProtocol.KEY_REQUEST_ID, reqId)
            putString(SlotProtocol.KEY_ACCOUNT_ID, accountId)
            putString(SlotProtocol.KEY_PAYLOAD, payload.toString())
        })
    }

    private fun runClaimMail(reqId: String) {
        if (!isActive || webView == null || currentStatus != "RUNNING") {
            sendEvent(SlotProtocol.EVT_CLAIM_RESULT, Bundle().apply {
                putString(SlotProtocol.KEY_REQUEST_ID, reqId)
                putString(SlotProtocol.KEY_ACCOUNT_ID, accountId)
                putString(SlotProtocol.KEY_PAYLOAD, """{"ok":false,"claimed":0}""")
            })
            return
        }
        evalAsyncJs(JsScripts.buildMainClaimMailScript(), 12_000L) { wrap ->
            val res = wrap?.optJSONObject("result") ?: JSONObject("""{"ok":false,"claimed":0}""")
            sendEvent(SlotProtocol.EVT_CLAIM_RESULT, Bundle().apply {
                putString(SlotProtocol.KEY_REQUEST_ID, reqId)
                putString(SlotProtocol.KEY_ACCOUNT_ID, accountId)
                putString(SlotProtocol.KEY_PAYLOAD, res.toString())
            })
        }
    }

    private fun runScanCharName(reqId: String) {
        if (!isActive || webView == null || currentStatus != "RUNNING") {
            sendEvent(SlotProtocol.EVT_SCAN_NAME_RESULT, Bundle().apply {
                putString(SlotProtocol.KEY_REQUEST_ID, reqId)
                putString(SlotProtocol.KEY_ACCOUNT_ID, accountId)
                putString(SlotProtocol.KEY_CHAR_NAME, "")
            })
            return
        }
        evalAsyncJs(JsScripts.buildScanCharNameScript(), 10_000L) { wrap ->
            val found = wrap?.optJSONObject("result")?.optString("charName", "") ?: ""
            sendEvent(SlotProtocol.EVT_SCAN_NAME_RESULT, Bundle().apply {
                putString(SlotProtocol.KEY_REQUEST_ID, reqId)
                putString(SlotProtocol.KEY_ACCOUNT_ID, accountId)
                putString(SlotProtocol.KEY_CHAR_NAME, found)
            })
        }
    }

    private fun exportInspectSession(reqId: String) {
        val wv = webView
        val cookies = try {
            CookieManager.getInstance().getCookie(gameUrl) ?: ""
        } catch (_: Exception) {
            ""
        }
        if (wv == null || !isActive) {
            sendEvent(SlotProtocol.EVT_INSPECT_SESSION, Bundle().apply {
                putString(SlotProtocol.KEY_REQUEST_ID, reqId)
                putString(SlotProtocol.KEY_ACCOUNT_ID, accountId)
                putString(SlotProtocol.KEY_COOKIES, cookies)
                putString(SlotProtocol.KEY_LOCAL_JSON, sessionSnapshot?.toString() ?: "{}")
                putString(SlotProtocol.KEY_SESSION_JSON, "{}")
            })
            return
        }
        wv.evaluateJavascript(
            "(function(){var l={},s={};try{for(var i=0;i<localStorage.length;i++){var k=localStorage.key(i);if(k)l[k]=localStorage.getItem(k);}}catch(e){}try{for(var j=0;j<sessionStorage.length;j++){var sk=sessionStorage.key(j);if(sk)s[sk]=sessionStorage.getItem(sk);}}catch(e2){}return JSON.stringify({l:l,s:s});})();"
        ) { raw ->
            var localJson = sessionSnapshot?.toString() ?: "{}"
            var sessJson = "{}"
            try {
                val decodedStr = if (raw != null && raw.startsWith("\"")) JSONObject("{\"v\":$raw}").getString("v") else raw
                if (!decodedStr.isNullOrBlank()) {
                    val obj = JSONObject(decodedStr)
                    obj.optJSONObject("l")?.let { localJson = it.toString() }
                    obj.optJSONObject("s")?.let { sessJson = it.toString() }
                }
            } catch (_: Exception) {}
            sendEvent(SlotProtocol.EVT_INSPECT_SESSION, Bundle().apply {
                putString(SlotProtocol.KEY_REQUEST_ID, reqId)
                putString(SlotProtocol.KEY_ACCOUNT_ID, accountId)
                putString(SlotProtocol.KEY_COOKIES, cookies)
                putString(SlotProtocol.KEY_LOCAL_JSON, localJson)
                putString(SlotProtocol.KEY_SESSION_JSON, sessJson)
            })
        }
    }

    private fun freeRamNow() {
        webView?.let { wv ->
            wv.clearCache(false)
            wv.evaluateJavascript(
                "(function(){try{if(window.gc)window.gc();}catch(e){}})();",
                null
            )
        }
        System.gc()
    }

    private fun stopSession(gracefulLogout: Boolean, requestId: String) {
        val wv = webView
        if (wv == null) {
            finishStop(gracefulLogout, requestId)
            return
        }
        wv.evaluateJavascript("(function(){return window.__pcSnapshotStorage?window.__pcSnapshotStorage():null;})();") { raw ->
            saveSnapshotFromEval(raw)
            if (gracefulLogout) {
                evalAsyncJs(JsScripts.buildCleanLogoutScript(), 5000L) {
                    finishStop(true, requestId)
                }
            } else {
                finishStop(false, requestId)
            }
        }
    }

    private fun finishStop(gracefulLogout: Boolean, requestId: String) {
        isActive = false
        pollBusy = false
        transferBusy = false
        autoInstalled = false
        currentStatus = "STOPPED"
        currentPhase = "OFFLINE"
        mainHandler.removeCallbacksAndMessages(null)
        pendingAsync.clear()
        destroyWebView()
        clearBrowserDataSync()
        sendEvent(SlotProtocol.EVT_STOPPED, Bundle().apply {
            putString(SlotProtocol.KEY_REQUEST_ID, requestId)
            putString(SlotProtocol.KEY_ACCOUNT_ID, accountId)
            putBoolean(SlotProtocol.KEY_GRACEFUL_LOGOUT, gracefulLogout)
        })
    }

    private fun destroyWebView() {
        webView?.let { wv ->
            try {
                wv.stopLoading()
                wv.loadUrl("about:blank")
                wv.clearHistory()
                wv.clearCache(true)
                wv.removeAllViews()
                wv.destroy()
            } catch (_: Throwable) {}
        }
        webView = null
    }

    private fun clearBrowserDataSync() {
        try {
            val cm = CookieManager.getInstance()
            cm.removeAllCookies(null)
            cm.flush()
        } catch (_: Throwable) {}
        try {
            WebStorage.getInstance().deleteAllData()
        } catch (_: Throwable) {}
    }

    private fun sendEvent(what: Int, data: Bundle) {
        val target = replyTo ?: return
        try {
            val m = Message.obtain(null, what)
            m.data = data
            target.send(m)
        } catch (_: Throwable) {}
    }

    override fun onDestroy() {
        isActive = false
        mainHandler.removeCallbacksAndMessages(null)
        destroyWebView()
        super.onDestroy()
    }
}
