package com.volam.cloneandroid.inject

import android.content.Context
import com.volam.cloneandroid.BuildConfig
import com.volam.cloneandroid.data.AutoConfig
import com.volam.cloneandroid.data.TransferConfig
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

object JsScripts {
    const val SCRIPT_VER = "vlmauto-107"

    @Volatile
    private var cachedTemplate: String? = null

    @Volatile
    private var overrideCheckedForVersion: Int = -1

    fun invalidateTemplateCache() {
        cachedTemplate = null
    }

    fun clearStaleOverrideIfApkUpgraded(context: Context) {
        if (overrideCheckedForVersion == BuildConfig.VERSION_CODE) return
        synchronized(this) {
            if (overrideCheckedForVersion == BuildConfig.VERSION_CODE) return
            val overrideDir = File(context.filesDir, "js-override")
            val overrideFile = File(overrideDir, "autopilot-template.js")
            val metaFile = File(overrideDir, "meta.json")
            val curApkCode = BuildConfig.VERSION_CODE
            val curVer = BuildConfig.VERSION_NAME
            var prevApkCode = 0
            if (metaFile.exists()) {
                try {
                    prevApkCode = JSONObject(metaFile.readText(Charsets.UTF_8)).optInt("apkVersionCode", 0)
                } catch (_: Exception) {}
            }
            if (prevApkCode < curApkCode) {
                if (overrideFile.exists()) {
                    try { overrideFile.delete() } catch (_: Exception) {}
                }
                overrideDir.mkdirs()
                val resetMeta = JSONObject().apply {
                    put("apkVersionCode", curApkCode)
                    put("releaseTag", "v$curVer")
                    put("jsBuildId", curVer)
                    put("commitSha", "")
                }
                try { metaFile.writeText(resetMeta.toString(2), Charsets.UTF_8) } catch (_: Exception) {}
                cachedTemplate = null
            }
            overrideCheckedForVersion = curApkCode
        }
    }

    fun getTemplate(context: Context): String {
        clearStaleOverrideIfApkUpgraded(context)
        val overrideFile = File(context.filesDir, "js-override/autopilot-template.js")
        if (overrideFile.exists() && overrideFile.length() > 10_000L) {
            return overrideFile.readText(Charsets.UTF_8)
        }
        val cur = cachedTemplate
        if (cur != null) return cur
        val loaded = context.assets.open("js/autopilot-template.js").bufferedReader(Charsets.UTF_8).use { it.readText() }
        cachedTemplate = loaded
        return loaded
    }

    fun buildAutoPilotInjectScript(
        context: Context,
        tabIndex: Int = 0,
        autoConfig: AutoConfig = AutoConfig(),
        touchMs: Long = 0L,
        immediate: Boolean = true,
        deviceOpt: String = "mobile_tablet"
    ): String {
        val cfgJson = autoConfig.toJson().toString()
        return getTemplate(context)
            .replace("__TAB__", tabIndex.toString())
            .replace("__CFG__", cfgJson)
            .replace("__TOUCH__", touchMs.coerceAtLeast(0L).toString())
            .replace("__IMMEDIATE__", if (immediate) "true" else "false")
            .replace("__VER__", SCRIPT_VER)
            .replace("__DEVICE_OPT__", deviceOpt)
    }

    fun buildPushAutoConfigScript(
        autoConfig: AutoConfig,
        touchMs: Long = 0L,
        immediate: Boolean = false
    ): String {
        val cfgJson = autoConfig.toJson().toString()
        val imm = if (immediate) "if(a.orbitTick)try{a.orbitTick();}catch(_eo){}" else ""
        return "(function(){try{var a=window.__vlmAuto;if(a&&a.ver==='$SCRIPT_VER'){a.setCfg($cfgJson,${touchMs.coerceAtLeast(0L)},$immediate);${imm}if(a.tick)a.tick();return 'pushed';}return 'missing';}catch(e){return 'error:'+e.message;}})();"
    }

    fun buildPreloadScript(
        tabIndex: Int = 0,
        accountId: String = "",
        fpsHeadlessMs: Int = 130,
        disableCanvasRender: Boolean = true,
        sessionSnapshot: JSONObject? = null,
        deviceIdSeed: String = ""
    ): String {
        val snapJson = sessionSnapshot?.toString() ?: "null"
        val clampedMs = fpsHeadlessMs.coerceIn(50, 500)
        val accJson = JSONObject.quote(accountId)
        val seedJson = JSONObject.quote(deviceIdSeed)

        return """
(function () {
  'use strict';
  if (window.__pcStealthInstalled) return;
  window.__pcStealthInstalled = true;
  window.__pcTabIndex = $tabIndex;
  window.__pcAccountId = $accJson;
  window.__deviceOptProfile = 'mobile_tablet';

  try {
    var initSnap = $snapJson;
    if (initSnap && typeof initSnap === 'object') {
      var keys = Object.keys(initSnap);
      for (var i = 0; i < keys.length; i++) {
        var k = keys[i];
        if (typeof initSnap[k] === 'string') {
          localStorage.setItem(k, initSnap[k]);
        }
      }
      if (initSnap.__sessionStorage && typeof initSnap.__sessionStorage === 'object') {
        var sKeys = Object.keys(initSnap.__sessionStorage);
        for (var si = 0; si < sKeys.length; si++) {
          var sk = sKeys[si];
          if (typeof initSnap.__sessionStorage[sk] === 'string' && !sessionStorage.getItem(sk)) {
            sessionStorage.setItem(sk, initSnap.__sessionStorage[sk]);
          }
        }
      }
      if (typeof initSnap.jxidle_slot === 'string' && /^[0-9]$/.test(initSnap.jxidle_slot) && !sessionStorage.getItem('jxidle_in')) {
        sessionStorage.setItem('jxidle_in', initSnap.jxidle_slot);
      }
    }
    var seed = $seedJson;
    if (seed && !localStorage.getItem('jxDev')) {
      localStorage.setItem('jxDev', seed);
    }
  } catch (eSnap) {}

  window.__pcSnapshotStorage = function () {
    var out = {};
    try {
      for (var i = 0; i < localStorage.length; i++) {
        var k = localStorage.key(i);
        if (k) out[k] = localStorage.getItem(k);
      }
    } catch (eOut) {}
    try {
      var sessAuth = {};
      for (var j = 0; j < sessionStorage.length; j++) {
        var sk = sessionStorage.key(j);
        if (sk && (/^(h5auth_)?jxidle_auth/.test(sk) || sk === 'jxidle_in')) {
          var sv = sessionStorage.getItem(sk);
          if (typeof sv === 'string') sessAuth[sk] = sv;
        }
      }
      if (Object.keys(sessAuth).length > 0) out.__sessionStorage = sessAuth;
    } catch (eSessOut) {}
    return out;
  };

  function emitToHost(type, data) {
    try {
      var payload = JSON.stringify({
        type: type,
        tab: window.__pcTabIndex,
        accountId: window.__pcAccountId,
        at: Date.now(),
        data: data
      });
      if (window.__androidHost && typeof window.__androidHost.emit === 'function') {
        window.__androidHost.emit(payload);
      }
    } catch (eEmit) {}
  }
  window.__pcEmitHost = emitToHost;

  window.AndroidBridge = {
    onGameLog: function (tab, formatted) {
      emitToHost('gameLog', String(formatted || ''));
    },
    onLiveTelemetry: function (tab, jsonStr) {
      try {
        emitToHost('telemetry', JSON.parse(String(jsonStr || '{}')));
      } catch (eParse) {
        emitToHost('telemetry', { raw: String(jsonStr || '') });
      }
    }
  };

  try {
    window.__pcGameState = null;
    window.__pcCharName = '';
    window.__pcLastMoiId = 0;
    var lastStateEmitAt = 0;
    var lastMultiSessionEmitAt = 0;
    var lastEmitGold = null;
    var lastEmitKnb = null;
    var pendingHoi = {};
    var hoiSeq = 0;

    window.__pcQueryGame = function (k, extra, timeoutMs) {
      return new Promise(function (resolve) {
        var hid = 'pc_hoi_' + (++hoiSeq) + '_' + Date.now();
        var timer = setTimeout(function () {
          delete pendingHoi[hid];
          resolve(null);
        }, Math.max(500, Number(timeoutMs) || 4000));
        pendingHoi[hid] = function (res) {
          clearTimeout(timer);
          delete pendingHoi[hid];
          resolve(res);
        };
        try {
          var msgObj = Object.assign({ vlm: 'hoi', id: hid, k: String(k || '') }, extra && typeof extra === 'object' ? extra : {});
          window.postMessage(msgObj, location.origin);
        } catch (ePost) {
          clearTimeout(timer);
          delete pendingHoi[hid];
          resolve(null);
        }
      });
    };

    window.addEventListener('message', function (e) {
      try {
        var d = e && e.data;
        if (!d || typeof d !== 'object' || e.source !== window) return;
        if (d.vlm === 'tra' && typeof d.id === 'string' && pendingHoi[d.id]) {
          pendingHoi[d.id](d.r || null);
          return;
        }
        if (d.vlm === 'st' && d.st && typeof d.st === 'object') {
          window.__pcGameState = d.st;
          var nm = String(d.st.ten || d.st.name || '').trim();
          if (nm && nm.toLowerCase() !== 'võ lâm idle' && nm !== window.__pcCharName) {
            window.__pcCharName = nm;
            emitToHost('charName', nm);
          }
          var now = Date.now();
          if (d.st.phien === 'da' && now - lastMultiSessionEmitAt >= 60000) {
            lastMultiSessionEmitAt = now;
            emitToHost('multiSession', { ten: nm || window.__pcCharName || '', phien: 'da' });
          }
          if (Array.isArray(d.st.moi)) {
            for (var mi = 0; mi < d.st.moi.length; mi++) {
              var m = d.st.moi[mi];
              if (m && typeof m.id === 'number' && m.id > (window.__pcLastMoiId || 0)) {
                window.__pcLastMoiId = m.id;
                emitToHost('rareDrop', { id: m.id, k: m.k || '', n: m.n || '' });
              }
            }
          }
          var curKnb = typeof d.st.knb === 'number' ? d.st.knb : null;
          var curGold = typeof d.st.luong === 'number' ? d.st.luong : null;
          var changedCur = (curKnb !== lastEmitKnb || curGold !== lastEmitGold);
          if ((changedCur && now - lastStateEmitAt >= 400) || (now - lastStateEmitAt >= 2000)) {
            lastStateEmitAt = now;
            lastEmitKnb = curKnb;
            lastEmitGold = curGold;
            emitToHost('gameState', {
              ten: nm || window.__pcCharName || '',
              knb: curKnb,
              knbk: typeof d.st.knbk === 'number' ? d.st.knbk : null,
              luong: curGold,
              cap: typeof d.st.cap === 'number' ? d.st.cap : null,
              phien: d.st.phien || ''
            });
          }
        }
      } catch (eSt) {}
    });
  } catch (eMsg) {}

  try {
    Object.defineProperty(document, 'hidden', { configurable: true, get: function () { return false; } });
    Object.defineProperty(document, 'webkitHidden', { configurable: true, get: function () { return false; } });
    Object.defineProperty(document, 'visibilityState', { configurable: true, get: function () { return 'visible'; } });
    var origDocAdd = document.addEventListener.bind(document);
    document.addEventListener = function (type, listener, options) {
      if (type === 'visibilitychange' || type === 'webkitvisibilitychange') return;
      return origDocAdd(type, listener, options);
    };
    var origWinAdd = window.addEventListener.bind(window);
    window.addEventListener = function (type, listener, options) {
      if (type === 'blur' || type === 'pagehide' || type === 'visibilitychange') return;
      return origWinAdd(type, listener, options);
    };
  } catch (eVis) {}

  try {
    var origPerfNow = performance.now.bind(performance);
    var origRaf = window.requestAnimationFrame ? window.requestAnimationFrame.bind(window) : null;
    var origCancelRaf = window.cancelAnimationFrame ? window.cancelAnimationFrame.bind(window) : null;
    var targetInterval = $clampedMs;
    var rafId = 1;
    var queue = new Map();
    var lastRealNow = origPerfNow();
    var virtualNow = lastRealNow;
    var loopRunning = false;

    function flushRaf() {
      loopRunning = false;
      var nowReal = origPerfNow();
      var elapsed = nowReal - lastRealNow;
      lastRealNow = nowReal;
      var safeDelta = Math.min(Math.max(0, elapsed), 155);
      virtualNow += safeDelta;

      var items = Array.from(queue.entries());
      queue.clear();
      for (var i = 0; i < items.length; i++) {
        try { items[i][1](virtualNow); } catch (eCb) {}
      }
    }

    function scheduleTick() {
      if (loopRunning) return;
      loopRunning = true;
      var effectiveInterval = window.__vlmOrbitSpyActive
        ? Math.min(targetInterval, 40)
        : (window.__vlmOrbitTowerActive ? Math.min(targetInterval, 70) : targetInterval);
      setTimeout(flushRaf, effectiveInterval);
    }

    window.requestAnimationFrame = function (cb) {
      if (typeof cb !== 'function') return 0;
      var id = rafId++;
      queue.set(id, cb);
      scheduleTick();
      return id;
    };

    window.cancelAnimationFrame = function (id) {
      if (queue.has(id)) queue.delete(id);
      if (origCancelRaf) {
        try { origCancelRaf(id); } catch (eC) {}
      }
    };
    window.__pcOrigRaf = origRaf;
  } catch (eRaf) {}

  if (${if (disableCanvasRender) "true" else "false"}) {
    try {
      Object.defineProperty(window, 'devicePixelRatio', { configurable: true, get: function () { return 1; } });
    } catch (eDpr) {}

    try {
      var origGetCtx = HTMLCanvasElement.prototype.getContext;
      if (typeof CanvasRenderingContext2D !== 'undefined' && CanvasRenderingContext2D.prototype && !CanvasRenderingContext2D.prototype.__pcSkiaPatched) {
        CanvasRenderingContext2D.prototype.__pcSkiaPatched = true;
        var cp = CanvasRenderingContext2D.prototype;
        var wrapSkiaSkip = function (origFn) {
          if (typeof origFn !== 'function') return function () {};
          return function () {
            if (!window.__vlmOrbitSpyActive && this && this.canvas && (this.canvas.width > 240 || this.canvas.height > 240)) return;
            return origFn.apply(this, arguments);
          };
        };
        ['fill', 'stroke', 'fillRect', 'strokeRect', 'clearRect', 'fillText', 'strokeText', 'arc', 'ellipse', 'drawImage', 'putImageData'].forEach(function (fnName) {
          if (typeof cp[fnName] === 'function') cp[fnName] = wrapSkiaSkip(cp[fnName]);
        });
      }
      HTMLCanvasElement.prototype.getContext = function (kind) {
        if (kind && String(kind).toLowerCase().indexOf('webgl') >= 0) {
          return null;
        }
        var ctx = origGetCtx.apply(this, arguments);
        if (ctx && kind === '2d' && !ctx.__pcLightPatched) {
          ctx.__pcLightPatched = true;
          try {
            Object.defineProperty(ctx, 'shadowBlur', { configurable: true, get: function () { return 0; }, set: function () {} });
            ctx.imageSmoothingEnabled = false;
            var cv = ctx.canvas;
            if (cv && (cv.width > 240 || cv.height > 240)) {
              var noop = function () {};
              ctx.createLinearGradient = function () { return { addColorStop: noop }; };
              ctx.createRadialGradient = function () { return { addColorStop: noop }; };
            }
          } catch (eProp) {}
        }
        return ctx;
      };
    } catch (eCv) {}

    try {
      window.Audio = function () {
        return {
          play: function () { return Promise.resolve(); },
          pause: function () {},
          load: function () {},
          addEventListener: function () {},
          removeEventListener: function () {},
          volume: 0,
          muted: true
        };
      };
      var fakeGain = { gain: { value: 0, setValueAtTime: function () {} }, connect: function () {} };
      var fakeOsc = { connect: function () {}, start: function () {}, stop: function () {}, frequency: { value: 0 } };
      var FakeAudioCtx = function () {
        this.state = 'suspended';
        this.destination = {};
        this.createGain = function () { return fakeGain; };
        this.createOscillator = function () { return fakeOsc; };
        this.decodeAudioData = function () { return Promise.resolve(null); };
        this.close = function () { return Promise.resolve(); };
      };
      window.AudioContext = FakeAudioCtx;
      window.webkitAudioContext = FakeAudioCtx;
    } catch (eAudio) {}

    try {
      var lowStyle = document.createElement('style');
      lowStyle.id = '__vlmLowRamStyle';
      lowStyle.textContent = '*,*::before,*::after{animation:none!important;transition:none!important;box-shadow:none!important;text-shadow:none!important;filter:none!important;backdrop-filter:none!important;}';
      (document.head || document.documentElement).appendChild(lowStyle);
    } catch (eCss) {}
  }

  window.__pcTrimDom = function () {
    try {
      var boxes = document.querySelectorAll('#log, .log, #chat, .chat, #logs, #u20lines, #chatLines, #logBox, #u20log');
      for (var b = 0; b < boxes.length; b++) {
        var box = boxes[b];
        while (box.children && box.children.length > 55) {
          box.removeChild(box.firstElementChild);
        }
      }
    } catch (eDom) {}
  };
  try {
    setInterval(function () { if (window.__pcTrimDom) window.__pcTrimDom(); }, 60000);
  } catch (eInt) {}

  try {
    window.alert = function (msg) { emitToHost('alert', String(msg || '')); };
  } catch (eDlg) {}
})();
        """.trimIndent()
    }

    fun buildLoginAndProbeScript(
        username: String,
        password: String,
        charName: String = "",
        preferredServer: String = ""
    ): String {
        val uJson = JSONObject.quote(username)
        val pJson = JSONObject.quote(password)
        val cJson = JSONObject.quote(charName)
        val svJson = JSONObject.quote(preferredServer)
        return """
(async function () {
  function sleep(ms) { return new Promise(function (r) { setTimeout(r, ms); }); }
  function norm(s) {
    return String(s || '').toLowerCase().normalize('NFC').replace(/\s+/g, ' ').trim();
  }
  function isVis(el) {
    if (!el) return false;
    try {
      var cur = el;
      while (cur && cur !== document.body && cur !== document.documentElement) {
        if (cur.hidden) return false;
        if (cur.classList && cur.classList.contains('hidden')) return false;
        if (cur.getAttribute && cur.getAttribute('aria-hidden') === 'true') return false;
        var st = window.getComputedStyle ? getComputedStyle(cur) : null;
        if (st && (st.display === 'none' || st.visibility === 'hidden' || Number(st.opacity) === 0)) return false;
        cur = cur.parentElement;
      }
      if (typeof el.getClientRects === 'function') {
        return !!(el.offsetWidth || el.offsetHeight || el.getClientRects().length);
      }
      return true;
    } catch (e) {
      return !!(el.offsetWidth || el.offsetHeight);
    }
  }
  function pickVis(ids) {
    for (var i = 0; i < ids.length; i++) {
      var el = document.getElementById(ids[i]);
      if (isVis(el)) return el;
    }
    return null;
  }
  function canClickCooled(key, ms) {
    var map = (window.__pcLoginCool = window.__pcLoginCool || {});
    var now = Date.now();
    if (map[key] && now - map[key] < (ms || 2500)) return false;
    map[key] = now;
    return true;
  }
  function readAuthError() {
    var sels = ['#ngErr', '#naErr', '#ngMsg', '#naMsg', '.ng-err', '.err-msg'];
    for (var i = 0; i < sels.length; i++) {
      var el = document.querySelector(sels[i]);
      if (isVis(el)) {
        var txt = String(el.textContent || '').replace(/\s+/g, ' ').trim();
        if (txt && /lỗi|sai|không|thất bại|hết|khóa|chậm|quá|trùng|invalid|error/i.test(txt)) {
          return txt.slice(0, 140);
        }
      }
    }
    return '';
  }
  function realClick(el) {
    if (!el) return false;
    try { if (el.scrollIntoView) el.scrollIntoView({ block: 'center', inline: 'center' }); } catch (e) {}
    try { el.click(); return true; } catch (e2) {}
    return false;
  }
  function setInputVal(el, val) {
    if (!el) return;
    try {
      var proto = window.HTMLInputElement && window.HTMLInputElement.prototype;
      var desc = proto ? Object.getOwnPropertyDescriptor(proto, 'value') : null;
      if (desc && desc.set) desc.set.call(el, val);
      else el.value = val;
      el.dispatchEvent(new Event('input', { bubbles: true }));
      el.dispatchEvent(new Event('change', { bubbles: true }));
    } catch (e) { el.value = val; }
  }
  function findBtnByText(re, rootEl) {
    var scope = rootEl || document;
    var btns = scope.querySelectorAll('button, [role="button"], .btn');
    for (var i = 0; i < btns.length; i++) {
      var b = btns[i];
      if (!isVis(b) || b.disabled) continue;
      if (re.test(norm(b.innerText || b.textContent || ''))) return b;
    }
    return null;
  }

  var ssHere = document.getElementById('ssHere');
  if (isVis(ssHere)) {
    if (canClickCooled('ssHere', 2000)) realClick(ssHere);
    return { phase: 'KICK_RECOVERING', action: 'Bấm Chơi ở đây (#ssHere)' };
  }

  var fcOk = document.getElementById('fcOk');
  if (isVis(fcOk)) {
    if (canClickCooled('fcOk', 1500)) realClick(fcOk);
  }

  var utBack = document.getElementById('utBack');
  if (isVis(utBack) && !utBack.disabled) {
    if (canClickCooled('utBack', 3000)) realClick(utBack);
    return { phase: 'LOGGING_IN', action: 'Rời Ủy Thác vào lại game (#utBack)' };
  }

  var h5Bt = document.getElementById('h5bt');
  if (isVis(h5Bt)) {
    return { phase: 'MAINTENANCE', action: 'Máy chủ đang bảo trì (#h5bt)' };
  }
  var h5Lost = document.getElementById('h5lost');
  if (isVis(h5Lost)) {
    var h5Go = document.getElementById('h5lGo');
    if (isVis(h5Go) && !h5Go.disabled && canClickCooled('h5lGo', 10000)) {
      realClick(h5Go);
    }
    return { phase: 'RETRYING', action: 'Kết nối lại máy chủ H5 (#h5lGo)', loginError: readAuthError() };
  }

  var svChon = document.getElementById('svChon');
  var svOk = document.getElementById('svOk');
  if (isVis(svChon) || isVis(svOk)) {
    var svScope = svChon || document;
    var prefSv = norm($svJson);
    if (prefSv) {
      var allSv = svScope.querySelectorAll('[data-sv]');
      var matchedSv = null;
      for (var si = 0; si < allSv.length; si++) {
        if (norm(allSv[si].innerText || allSv[si].textContent || '').indexOf(prefSv) >= 0) {
          matchedSv = allSv[si];
          break;
        }
      }
      if (matchedSv) {
        if (matchedSv.classList && matchedSv.classList.contains('x')) {
          return { phase: 'SERVER_LOCKED', loginError: 'Máy chủ ' + $svJson + ' đang khóa/đầy' };
        }
        if (!(matchedSv.classList && matchedSv.classList.contains('on')) && canClickCooled('svPick', 1200)) {
          realClick(matchedSv);
          await sleep(120);
        }
      }
    } else {
      var activeSv = svScope.querySelector('[data-sv].on:not(.x)');
      if (!activeSv) {
        var firstSv = svScope.querySelector('[data-sv]:not(.x)');
        if (firstSv && canClickCooled('svPick', 1200)) {
          realClick(firstSv);
          await sleep(120);
        }
      }
    }
    if (isVis(svOk) && !svOk.disabled && canClickCooled('svOk', 2500)) {
      realClick(svOk);
    }
    return { phase: 'SERVER_SELECT', action: 'Chọn máy chủ & xác nhận (#svOk)' };
  }

  var retryBtn = pickVis(['ngRetry', 'sfRe']);
  if (retryBtn && !retryBtn.disabled) {
    if (canClickCooled('retry_' + retryBtn.id, 2500)) realClick(retryBtn);
    return { phase: 'RETRYING', action: 'Thử kết nối lại (#' + retryBtn.id + ')', loginError: readAuthError() };
  }

  var ngU = document.getElementById('ngU');
  var ngP = document.getElementById('ngP');
  var naU = document.getElementById('naU');
  var naP = document.getElementById('naP');
  var ngPair = isVis(ngU) && isVis(ngP);
  var naPair = !ngPair && isVis(naU) && isVis(naP);

  if (ngPair || naPair) {
    var uEl = ngPair ? ngU : naU;
    var pEl = ngPair ? ngP : naP;
    if (uEl.value !== $uJson) setInputVal(uEl, $uJson);
    if (pEl.value !== $pJson) setInputVal(pEl, $pJson);

    var submitBtn = ngPair
      ? (pickVis(['ngIn']) || findBtnByText(/đăng nhập|vào game|bắt đầu/i))
      : (pickVis(['naIn']) || findBtnByText(/đăng nhập|xác nhận/i));
    var errTxt = readAuthError();

    if (submitBtn && !submitBtn.disabled) {
      if (canClickCooled('loginSubmit', 4500)) {
        realClick(submitBtn);
      }
      return {
        phase: 'LOGGING_IN',
        action: 'Đã gửi đăng nhập (' + (ngPair ? '#ngIn' : '#naIn') + ')',
        loginError: errTxt
      };
    }
    return {
      phase: 'LOGGING_IN',
      action: 'Đang chờ xác thực máy chủ...',
      loginError: errTxt
    };
  }

  var cselEl = document.getElementById('csel');
  var csGoEl = document.getElementById('csGo');
  if (isVis(csGoEl) || isVis(cselEl)) {
    var ipDuUntil = 0;
    try { ipDuUntil = Number(localStorage.getItem('h5_ipdu') || 0) || 0; } catch (eIp) {}
    var ipFullToast = '';
    try {
      var warnEls = document.querySelectorAll('#toast, .toast, [class*="toast"], .cs-warn');
      for (var wi = 0; wi < warnEls.length; wi++) {
        if (!isVis(warnEls[wi])) continue;
        var wTxt = String(warnEls[wi].innerText || warnEls[wi].textContent || '').replace(/\s+/g, ' ').trim();
        if (wTxt && /đã đủ số tài khoản đang chơi|tối đa.*tài khoản.*ip|ip_du/i.test(wTxt)) {
          ipFullToast = wTxt.slice(0, 140);
          break;
        }
      }
    } catch (eWarn) {}
    if ((ipDuUntil && ipDuUntil > Date.now()) || ipFullToast) {
      return {
        phase: 'IP_FULL',
        action: ipFullToast || 'IP này đã đủ số tài khoản đang chơi (ip_du)',
        loginError: ipFullToast || 'IP đã đủ 8 tài khoản đang chơi (ip_du)',
        ipFullUntil: ipDuUntil > Date.now() ? ipDuUntil : (Date.now() + 180000)
      };
    }

    var targetChar = norm($cJson);
    var cardScope = isVis(cselEl) ? cselEl : document;
    var cards = cardScope.querySelectorAll('[data-slot], .cs-slot, .slot-card, .cs-card');
    var pickedCard = false;
    var hasSelected = false;
    for (var hc = 0; hc < cards.length; hc++) {
      if (!isVis(cards[hc])) continue;
      if (cards[hc].classList && (cards[hc].classList.contains('active') || cards[hc].classList.contains('selected') || cards[hc].classList.contains('on'))) {
        hasSelected = true;
        break;
      }
    }
    if (targetChar) {
      for (var c = 0; c < cards.length; c++) {
        if (!isVis(cards[c])) continue;
        if (norm(cards[c].innerText || cards[c].textContent || '').indexOf(targetChar) >= 0) {
          realClick(cards[c]);
          pickedCard = true;
          break;
        }
      }
    }
    if (!pickedCard && (!hasSelected || (csGoEl && csGoEl.disabled))) {
      for (var fc = 0; fc < cards.length; fc++) {
        var card = cards[fc];
        if (!isVis(card)) continue;
        var cTxt = norm(card.innerText || card.textContent || '');
        if (!cTxt || cTxt.indexOf('tạo mới') >= 0 || cTxt.indexOf('ô trống') >= 0) continue;
        realClick(card);
        pickedCard = true;
        break;
      }
    }
    if (pickedCard) await sleep(150);
    if (isVis(csGoEl) && !csGoEl.disabled && canClickCooled('csGo', 2500)) {
      realClick(csGoEl);
    }
    return { phase: 'CHAR_SELECT', action: 'Chọn nhân vật & vào game (#csGo)' };
  }

  var ngStart = pickVis(['ngStart']);
  if (ngStart && !ngStart.disabled) {
    if (canClickCooled('ngStart', 2000)) realClick(ngStart);
    return { phase: 'SPLASH', action: 'Bấm Bắt đầu (#ngStart)' };
  }
  var ngGate = pickVis(['netGate', 'ngGate']);
  if (ngGate) {
    var gateBtn = findBtnByText(/bắt đầu|chơi ngay|vào game|đăng nhập|thử lại|tiếp tục/i, ngGate);
    if (gateBtn && canClickCooled('ngGateBtn', 2000)) {
      realClick(gateBtn);
    }
    return {
      phase: 'SPLASH',
      action: gateBtn ? ('Bấm ' + (gateBtn.textContent || '').trim()) : 'Đang chờ màn hình đăng nhập...',
      loginError: readAuthError()
    };
  }

  var globalStartBtn = findBtnByText(/bắt đầu trò chơi|bắt đầu ngay|chơi ngay/i, document);
  if (globalStartBtn && canClickCooled('globalStartBtn', 2000)) {
    realClick(globalStartBtn);
    return { phase: 'SPLASH', action: 'Bấm ' + (globalStartBtn.textContent || 'Bắt đầu trò chơi').trim() };
  }

  var netBtn = document.getElementById('netBtn');
  var tabs = document.getElementById('tabs');
  var mdEl = document.getElementById('modal');
  var mdOpenTxt = (mdEl && !mdEl.classList.contains('hidden')) ? norm(mdEl.innerText || mdEl.textContent || '') : '';
  var authModalLoading = !!(mdOpenTxt && (
    mdOpenTxt.indexOf('đang đăng nhập') >= 0 ||
    mdOpenTxt.indexOf('đang kết nối') >= 0 ||
    mdOpenTxt.indexOf('đang tải nhân vật') >= 0 ||
    mdOpenTxt.indexOf('bắt đầu trò chơi') >= 0
  ));
  if (authModalLoading) {
    return { phase: 'LOGGING_IN', action: 'Đang kết nối vào máy chủ...' };
  }

  var anyAuthBlocking = !!pickVis(['ngU', 'ngP', 'ngStart', 'ngIn', 'svChon', 'svOk', 'h5lost', 'h5bt', 'csel', 'csGo', 'sfRe', 'ngRetry', 'ssHere', 'netGate', 'ngGate', 'utBack']);
  var hasHudEl = !!(
    isVis(document.getElementById('hud')) ||
    isVis(document.getElementById('ktcBtn')) ||
    isVis(document.getElementById('giftBtn')) ||
    isVis(document.getElementById('bHp')) ||
    isVis(document.getElementById('modeSw')) ||
    isVis(document.getElementById('mswBtn')) ||
    isVis(tabs) ||
    (isVis(netBtn) && isVis(document.getElementById('t-char')))
  );
  var inGameHud = !anyAuthBlocking && document.readyState === 'complete' && hasHudEl;

  if (inGameHud) {
    if (mdOpenTxt && (mdOpenTxt.indexOf('ủy thác') >= 0 || mdOpenTxt.indexOf('rời mạng') >= 0) && !mdEl.querySelector('#utBack')) {
      var utClose = document.getElementById('mClose') || findBtnByText(/^đóng$|^nhận$|^xác nhận$/i, mdEl);
      if (utClose && canClickCooled('utModalClose', 2000)) realClick(utClose);
    }
    if (isVis(netBtn)) {
      var netTxt = norm(netBtn.textContent || '');
      if (netTxt.indexOf('chưa đăng nhập') >= 0 || netTxt === 'đăng nhập' || netTxt.indexOf('offline') >= 0) {
        if (canClickCooled('netBtnOpen', 4000)) realClick(netBtn);
        return { phase: 'OPENING_NET', action: 'Mở khung đăng nhập Cloud (#netBtn)' };
      }
    }

    var autoState = null;
    try {
      if (window.__vlmAuto && window.__vlmAuto.trangThai) {
        autoState = window.__vlmAuto.trangThai();
      }
    } catch (eAuto) {}

    var charText = '';
    var goldNum = 0;
    var knbNum = 0;
    var mapText = '';
    try {
      var stObj = window.__pcGameState || null;
      if (window.__pcCharName && norm(window.__pcCharName) !== 'võ lâm idle') {
        charText = String(window.__pcCharName).trim();
      } else if (stObj && (stObj.ten || stObj.name)) {
        var stNm = String(stObj.ten || stObj.name).trim();
        if (stNm && norm(stNm) !== 'võ lâm idle') charText = stNm;
      }
      if (!charText) {
        var nameEl = document.querySelector('#hName, #charName, .h-name, [data-char-name], #heroName');
        if (nameEl) {
          var rawName = (nameEl.textContent || '').trim();
          if (rawName && norm(rawName) !== 'võ lâm idle') charText = rawName;
        }
      }

      var parseAmt = function (raw) {
        var s = String(raw || '').trim();
        if (!s) return 0;
        var m = s.match(/([\d.,]+)\s*(v[ạa]n|[kmb])?/i);
        if (!m) return 0;
        var u = (m[2] || '').toLowerCase();
        var val = 0;
        if (u) {
          val = parseFloat(m[1].replace(/,/g, '.')) || 0;
          if (u === 'k') val *= 1e3;
          else if (u === 'm') val *= 1e6;
          else if (u === 'b') val *= 1e9;
          else val *= 1e4;
        } else {
          val = parseInt(m[1].replace(/[.,]/g, ''), 10) || 0;
        }
        return Math.max(0, Math.round(val));
      };

      if (stObj && typeof stObj.luong === 'number' && isFinite(stObj.luong) && stObj.luong > 0) {
        goldNum = Math.round(stObj.luong);
      } else {
        var goldEl = document.getElementById('gold');
        if (goldEl) {
          goldNum = parseAmt(goldEl.textContent || '');
        } else {
          var hudText = (document.getElementById('hud') || document.body).innerText || '';
          var mGold = hudText.match(/B[ạa]c[:\s]*([\d.,]+\s*(?:v[ạa]n|[KMB])?)/i);
          if (mGold) goldNum = parseAmt(mGold[1]);
        }
      }

      if (stObj && typeof stObj.knb === 'number' && isFinite(stObj.knb) && stObj.knb >= 0) {
        knbNum = Math.round(stObj.knb);
      } else {
        var knbEl = document.getElementById('knbTop');
        if (knbEl) {
          knbNum = parseAmt(String(knbEl.textContent || '').split('🔒')[0]);
        } else {
          var hudKnbText = (document.getElementById('hud') || document.body).innerText || '';
          var mKnb = hudKnbText.match(/(?:KNB|Kim Nguyên Bảo)[:\s]*([\d.,]+\s*(?:v[ạa]n|[KMB])?)/i);
          if (mKnb) knbNum = parseAmt(mKnb[1]);
        }
      }

      var stageEl = document.getElementById('stageLbl');
      if (stageEl) {
        mapText = (stageEl.textContent || '').replace(/^[^\p{L}\d]+/u, '').split('·')[0].trim();
      } else {
        var mapEl = document.querySelector('#mapName, .map-name, #hMap');
        if (mapEl) mapText = (mapEl.textContent || '').trim();
      }
    } catch (eHud) {}

    return {
      phase: 'IN_GAME',
      charName: charText,
      gold: goldNum,
      knb: knbNum,
      mapName: mapText,
      autoState: autoState
    };
  }

  var startBtn = findBtnByText(/bắt đầu trò chơi|bắt đầu|chơi ngay|vào game|tài khoản|đăng nhập/i);
  if (startBtn) {
    if (canClickCooled('splashStart', 2000)) realClick(startBtn);
    return { phase: 'SPLASH', action: 'Bấm ' + (startBtn.textContent || '').trim() };
  }

  if (isVis(netBtn) && !inGameHud) {
    if (canClickCooled('netBtnFallback', 4000)) realClick(netBtn);
    return { phase: 'OPENING_NET', action: 'Bấm #netBtn' };
  }

  return {
    phase: 'LOADING',
    title: document.title || '',
    readyState: document.readyState || '',
    loginError: readAuthError()
  };
})();
        """.trimIndent()
    }

    fun buildCleanLogoutScript(enableUyThac: Boolean = false): String {
        val wantFlag = if (enableUyThac) "true" else "false"
        return """
(async function () {
  function sleep(ms) { return new Promise(function (r) { setTimeout(r, ms); }); }
  function click(el) { if (el) { el.click(); return true; } return false; }

  var wantUyThac = $wantFlag;
  if (wantUyThac) {
    try {
      var h5 = window.H5;
      var callFn = h5 && (typeof h5.cmd === 'function' ? h5.cmd : (typeof h5.call === 'function' ? h5.call : null));
      if (h5 && h5.inGame && callFn) {
        if (h5.st && h5.st.run && h5.st.run.mode) {
          try { await callFn.call(h5, 'mode.leave', {}); await sleep(500); } catch (eLv) {}
        }
        var dayLeft = (h5.st && h5.st.ut && typeof h5.st.ut.dayLeftSecs === 'number') ? h5.st.ut.dayLeftSecs : null;
        if (dayLeft === null || dayLeft >= 60) {
          var utRes = await callFn.call(h5, 'uythac.start', {});
          await sleep(300);
          try {
            var netObj = h5.G ? h5.G('NET') : null;
            if (netObj && netObj.sb && netObj.sb.auth) {
              netObj.loggingOut = true;
              await netObj.sb.auth.signOut();
            }
          } catch (eSo) {}
          return { loggedOut: true, uyThac: true, dayLeftSecs: (utRes && typeof utRes.dayLeftSecs === 'number') ? utRes.dayLeftSecs : 0 };
        }
      }
    } catch (eUt) {}
  }

  var netBtn = document.getElementById('u20mail') || document.getElementById('netBtn');
  if (netBtn) {
    click(netBtn);
    await sleep(600);
  }
  var accTab = document.querySelector('#netTabs [data-nt="acc"]');
  if (accTab) {
    click(accTab);
    await sleep(600);
  }
  var btns = document.querySelectorAll('button, .btn');
  for (var i = 0; i < btns.length; i++) {
    var txt = (btns[i].textContent || '').toLowerCase();
    if (txt.indexOf('đăng xuất') >= 0 || txt.indexOf('thoát tài khoản') >= 0) {
      click(btns[i]);
      await sleep(500);
      break;
    }
  }
  var loY = document.getElementById('loY');
  if (loY) {
    click(loY);
    await sleep(700);
    return { loggedOut: true };
  }
  return { loggedOut: false };
})();
    """.trimIndent()
    }

    fun buildScanCharNameScript(): String = """
(async function () {
  function sleep(ms) { return new Promise(function (r) { setTimeout(r, ms); }); }
  function validName(raw) {
    var s = String(raw || '').trim();
    if (!s || s.toLowerCase() === 'võ lâm idle') return '';
    return s;
  }

  var quick = validName(window.__pcCharName || (window.__pcGameState && (window.__pcGameState.ten || window.__pcGameState.name)));
  if (quick) return { ok: true, charName: quick, source: 'bridge' };

  for (var w = 0; w < 10; w++) {
    await sleep(250);
    var polled = validName(window.__pcCharName || (window.__pcGameState && (window.__pcGameState.ten || window.__pcGameState.name)));
    if (polled) return { ok: true, charName: polled, source: 'bridge' };
  }

  var onlineBtn = document.getElementById('u20mail') || document.getElementById('netBtn');
  if (!onlineBtn) return { ok: false, charName: '', source: 'no_button' };
  onlineBtn.click();
  await sleep(700);
  var accTab = document.querySelector('#netTabs [data-nt="acc"], [data-nt="acc"]');
  if (accTab) {
    accTab.click();
    await sleep(700);
  }
  var found = '';
  var md = document.getElementById('modal');
  if (md) {
    var txt = String(md.innerText || md.textContent || '').replace(/\s+/g, ' ');
    var m = txt.match(/Nhân vật đang chơi[:\s]+([^·\n]+)/i);
    if (m) found = validName(m[1]);
  }
  var closeBtn = document.getElementById('mClose');
  if (closeBtn) try { closeBtn.click(); } catch (e) {}
  return { ok: !!found, charName: found, source: 'acc_tab' };
})();
    """.trimIndent()

    fun buildCloneSendMailScript(
        targetMainCharName: String,
        keepKnb: Int = 0,
        sendKnbThreshold: Int = 1000,
        categories: List<String> = TransferConfig.DEFAULT_CATEGORIES,
        note: String = "Auto Android"
    ): String {
        val targetJson = JSONObject.quote(targetMainCharName.trim())
        val catsJson = JSONArray(categories).toString()
        val noteJson = JSONObject.quote(note)
        val keepK = keepKnb.coerceAtLeast(0)
        val threshK = sendKnbThreshold.coerceAtLeast(0)

        return """
(async function () {
  function sleep(ms) { return new Promise(function (r) { setTimeout(r, ms); }); }
  function noAccent(s) {
    return String(s || '').toLowerCase().normalize('NFD').replace(/[\u0300-\u036f]/g, '').replace(/đ/g, 'd').trim();
  }
  function parseUnboundKnb(raw) {
    var left = String(raw || '').split('🔒')[0].trim();
    if (!left) return 0;
    var m = left.match(/([\d.,]+)\s*(?:(v[ạa]n|[kmb])(?![a-zA-Z]))?/i);
    if (!m) return 0;
    var numStr = m[1];
    var unit = (m[2] || '').toLowerCase();
    var val = 0;
    if (unit) {
      val = parseFloat(numStr.replace(/,/g, '.')) || 0;
      if (unit === 'k') val *= 1e3;
      else if (unit === 'm') val *= 1e6;
      else if (unit === 'b') val *= 1e9;
      else val *= 1e4;
    } else {
      val = parseInt(numStr.replace(/[.,]/g, ''), 10) || 0;
    }
    return Math.max(0, Math.floor(val));
  }
  function setInputVal(el, val) {
    if (!el) return;
    try {
      var proto = window.HTMLInputElement && window.HTMLInputElement.prototype;
      var desc = proto ? Object.getOwnPropertyDescriptor(proto, 'value') : null;
      if (desc && desc.set) desc.set.call(el, val);
      else el.value = val;
      el.dispatchEvent(new Event('input', { bubbles: true }));
      el.dispatchEvent(new Event('change', { bubbles: true }));
    } catch (e) { el.value = val; }
  }
  function isVis(el) {
    if (!el) return false;
    try {
      var cur = el;
      while (cur && cur !== document.body && cur !== document.documentElement) {
        if (cur.hidden) return false;
        if (cur.classList && cur.classList.contains('hidden')) return false;
        var st = window.getComputedStyle ? getComputedStyle(cur) : null;
        if (st && (st.display === 'none' || st.visibility === 'hidden' || Number(st.opacity) === 0)) return false;
        cur = cur.parentElement;
      }
      return !!(el.offsetWidth || el.offsetHeight || (el.getClientRects && el.getClientRects().length));
    } catch (e) {
      return !!(el.offsetWidth || el.offsetHeight);
    }
  }
  function isLockedEl(el) {
    var html = el.innerHTML || '';
    var txt = el.textContent || '';
    return txt.indexOf('🔒') >= 0 || html.indexOf('lock') >= 0 || el.dataset.lock === '1';
  }
  function matchCat(labelText, imgSrc, clsRaw, cats) {
    if (!cats || !cats.length) return null;
    if (cats.indexOf('all') >= 0) return 'all';
    var txt = noAccent(labelText || '');
    var cls = String(clsRaw || '').toLowerCase();
    var img = String(imgSrc || '').toLowerCase();
    for (var i = 0; i < cats.length; i++) {
      var c = String(cats[i]).toLowerCase();
      if (c === 'vlmt' && (txt.indexOf('vo lam mat tich') >= 0 || /\bvlmt\b/.test(txt) || /\/vlmt\./i.test(img))) return 'vlmt';
      if (c === 'ttk' && (txt.indexOf('tay tuy kinh') >= 0 || /\bttk\b/.test(txt) || /\/ttk\./i.test(img))) return 'ttk';
      if (c === 'rngua' && (txt.indexOf('ruong ngua') >= 0 || txt.indexOf('chien ma') >= 0 || /rngua|horse/i.test(img))) return 'rngua';
      if (c === 'hkmp' && (txt.indexOf('hoang kim mon phai') >= 0 || /\bhkmp\b/.test(txt) || cls.indexOf('hkmp') >= 0)) return 'hkmp';
      if (c === 'hk' && (txt.indexOf('hoang kim') >= 0 || cls.indexOf('gold') >= 0 || cls.indexOf('r-hk') >= 0 || /\br4\b/.test(cls))) return 'hk';
      if (c === 'bk' && (txt.indexOf('bach kim') >= 0 || cls.indexOf('plat') >= 0 || cls.indexOf('r-bk') >= 0 || /\br5\b/.test(cls))) return 'bk';
      if (c === 'dophotim' && (txt.indexOf('do pho') >= 0 || /\/dp[^/]*\./i.test(img))) return 'dophotim';
      if (c === 'htbt' && (
        txt.indexOf('huyen tinh') >= 0 || txt.indexOf('thuy tinh') >= 0 ||
        txt.indexOf('tinh hong bao thach') >= 0 || txt.indexOf('bao thach') >= 0 ||
        /\/(thbt|dtbk|ht|ttsp)\./i.test(img)
      )) return 'htbt';
    }
    return null;
  }
  function readMailUnboundKnb() {
    if (window.__pcGameState && typeof window.__pcGameState.knb === 'number' && isFinite(window.__pcGameState.knb)) {
      return Math.max(0, Math.floor(window.__pcGameState.knb));
    }
    var haveEl = document.querySelector('#modal .ml-have, .ml-have');
    if (haveEl) return parseUnboundKnb(haveEl.textContent || '');
    var knbEl = document.getElementById('knbTop');
    if (knbEl) return parseUnboundKnb(knbEl.textContent || '');
    var topEl = document.getElementById('top');
    if (topEl) {
      var mTop = (topEl.innerText || '').match(/([\d.,]+\s*(?:v[ạa]n|[kmb])?)\s*🔒/i);
      if (mTop) return parseUnboundKnb(mTop[1]);
    }
    return 0;
  }
  function readDomHaveKnb() {
    var haveEl = document.querySelector('#modal .ml-have, .ml-have');
    if (haveEl) return parseUnboundKnb(haveEl.textContent || '');
    return null;
  }
  function readMailError() {
    var els = document.querySelectorAll('#toast, .toast, #nmMsg, #nmErr, .err, .msg-err, #modal .err, #modal .warn');
    for (var i = 0; i < els.length; i++) {
      if (!isVis(els[i])) continue;
      var t = String(els[i].textContent || '').replace(/\s+/g, ' ').trim();
      if (t && /lỗi|không|cần|thiếu|thẻ giao dịch|tối thiểu|chưa|quá|tự gửi|sai/i.test(t)) {
        return t.slice(0, 160);
      }
    }
    return '';
  }
  function closeModals() {
    var btns = document.querySelectorAll('#mClose, .mclose, [data-close-modal], .modal .close');
    for (var i = 0; i < btns.length; i++) {
      try { btns[i].click(); } catch (e) {}
    }
    try { document.dispatchEvent(new KeyboardEvent('keydown', { key: 'Escape', bubbles: true })); } catch (e2) {}
  }

  var target = $targetJson;
  if (!target) return { ok: false, error: 'Chưa cấu hình tên nhân vật Chính nhận Thư' };

  var onlineBtn = document.getElementById('u20mail') || document.getElementById('netBtn');
  if (!onlineBtn) return { ok: false, error: 'Chưa vào game (#u20mail/#netBtn không tồn tại)' };
  onlineBtn.click();
  await sleep(750);

  var mailTab = document.querySelector('#netTabs [data-nt="mail"], [data-nt="mail"]');
  if (mailTab) {
    mailTab.click();
    await sleep(900);
  }

  var nmTo = document.getElementById('nmTo');
  var nmGold = document.getElementById('nmGold');
  var nmNote = document.getElementById('nmNote');
  var nmSend = document.getElementById('nmSend');
  var nmGdOn = document.getElementById('nmGdOn');
  if (!nmTo || !nmSend) {
    closeModals();
    return { ok: false, error: 'Không mở được khung gửi Thư (#nmTo/#nmSend thiếu)' };
  }

  if (nmGdOn && nmGdOn.checked) {
    try { nmGdOn.click(); } catch (eGd) { nmGdOn.checked = false; }
    await sleep(80);
  }

  var knbBefore = readMailUnboundKnb();
  var domHaveBefore = readDomHaveKnb();
  if (domHaveBefore !== null && domHaveBefore < knbBefore) knbBefore = domHaveBefore;

  var keepK = $keepK;
  var thresholdK = $threshK;
  var knbToSend = 0;
  if (knbBefore > Math.max(keepK, thresholdK)) {
    knbToSend = knbBefore - keepK;
  }

  var cats = $catsJson;
  var nmInv = document.getElementById('nmInv');
  var selBox = document.getElementById('nmSel') || (nmInv ? nmInv.nextElementSibling : null);
  function getSelText() {
    return selBox ? String(selBox.textContent || '').replace(/\s+/g, ' ').trim() : '';
  }
  function getTipText() {
    var tip = document.querySelector('#tip, .tip, .tooltip');
    return (tip && isVis(tip)) ? String(tip.textContent || '').replace(/\s+/g, ' ').trim() : '';
  }

  var invNodes = Array.prototype.slice.call(document.querySelectorAll('#nmInv [data-uid]'));
  var invCountBefore = invNodes.length;
  var selected = [];
  var scanStartAt = Date.now();

  for (var i = 0; i < invNodes.length && selected.length < 10; i++) {
    if (Date.now() - scanStartAt > 14000) break;
    var node = invNodes[i];
    if (isLockedEl(node)) continue;
    var imgEl = node.querySelector('img');
    var imgSrc = imgEl ? (imgEl.getAttribute('src') || '') : '';
    var titleTxt = node.getAttribute('title') || node.getAttribute('aria-label') || node.getAttribute('data-name') || node.getAttribute('data-tip') || '';
    var nodeTxt = String(node.textContent || '').replace(/\s+/g, ' ').trim();
    var knownLabel = [titleTxt, nodeTxt].join(' ').trim();

    if (matchCat(knownLabel, imgSrc, node.className, cats)) {
      node.click();
      await sleep(35);
      selected.push({ uid: node.dataset.uid, label: (titleTxt || nodeTxt || imgSrc || node.dataset.uid).slice(0, 60) });
      continue;
    }
    if (titleTxt && titleTxt.trim().length >= 6) {
      continue;
    }

    var beforeSel = getSelText();
    node.click();
    await sleep(45);
    var afterSel = getSelText();
    var addedLabel = titleTxt || getTipText();
    if (afterSel && afterSel !== beforeSel && afterSel.indexOf('Chưa chọn món nào') < 0) {
      if (beforeSel.indexOf('Chưa chọn món nào') >= 0 || !beforeSel) {
        addedLabel = afterSel;
      } else if (afterSel.length > beforeSel.length) {
        addedLabel = afterSel.slice(beforeSel.length).replace(/^[,·\s]+/, '').trim();
      }
    }
    var combinedLabel = [addedLabel, nodeTxt].join(' ').trim();
    if (matchCat(combinedLabel, imgSrc, node.className, cats)) {
      selected.push({ uid: node.dataset.uid, label: (addedLabel || imgSrc || node.dataset.uid).slice(0, 60) });
    } else {
      node.click();
      await sleep(30);
    }
  }

  if (knbToSend <= 0 && selected.length === 0) {
    closeModals();
    return {
      ok: true,
      skipped: true,
      reason: 'Không có KNB không khóa dư hoặc vật phẩm cần dồn',
      sentKnb: 0,
      sentItems: 0,
      knbAfter: knbBefore
    };
  }

  setInputVal(nmTo, target);
  if (nmGold) setInputVal(nmGold, knbToSend > 0 ? String(knbToSend) : '');
  if (nmNote) setInputVal(nmNote, $noteJson);
  await sleep(100);
  nmSend.click();
  await sleep(500);

  var cfBtn = document.querySelector('#cfY, #cfOk, #x1Ok, #mOk');
  if (cfBtn && isVis(cfBtn) && !cfBtn.disabled) {
    cfBtn.click();
  } else {
    var modalBtns = document.querySelectorAll('button, .btn');
    for (var b = 0; b < modalBtns.length; b++) {
      var bt = (modalBtns[b].textContent || '').replace(/\s+/g, ' ').trim();
      if (modalBtns[b] !== nmSend && isVis(modalBtns[b]) && !modalBtns[b].disabled &&
          /^(gửi|gửi thư|xác nhận|đồng ý|ok)$/i.test(bt)) {
        modalBtns[b].click();
        break;
      }
    }
  }

  var knbNow = knbBefore;
  var invCountNow = invCountBefore;
  var errMsg = '';
  var formCleared = false;
  var waitDeadline = Date.now() + 3200;
  while (Date.now() < waitDeadline) {
    await sleep(250);
    var curStateKnb = readMailUnboundKnb();
    var curDomKnb = readDomHaveKnb();
    knbNow = (curDomKnb !== null && curDomKnb < curStateKnb) ? curDomKnb : curStateKnb;
    invCountNow = document.querySelectorAll('#nmInv [data-uid]').length;
    formCleared = (nmGold && nmGold.value === '') || (nmTo && nmTo.value === '');
    errMsg = readMailError();
    if (errMsg || (knbToSend > 0 && knbNow < knbBefore) || (selected.length > 0 && invCountNow < invCountBefore)) {
      break;
    }
  }

  var actualSentKnb = knbToSend > 0 ? Math.min(knbToSend, Math.max(0, knbBefore - knbNow)) : 0;
  var actualSentItems = selected.length > 0 ? Math.max(0, Math.min(selected.length, invCountBefore - invCountNow)) : 0;
  if (actualSentItems === 0 && selected.length > 0 && formCleared && !errMsg && (knbToSend === 0 || actualSentKnb > 0)) {
    actualSentItems = selected.length;
  }

  closeModals();

  if (actualSentKnb === 0 && actualSentItems === 0) {
    return {
      ok: false,
      skipped: false,
      error: errMsg || 'Gửi thư không thành công (KNB & vật phẩm không giảm — kiểm tra Thẻ Giao Dịch hoặc tên nhân vật nhận)',
      sentKnb: 0,
      sentItems: 0,
      knbAfter: knbNow
    };
  }

  return {
    ok: true,
    skipped: false,
    sentKnb: actualSentKnb,
    sentItems: actualSentItems,
    knbAfter: knbNow,
    items: selected
  };
})();
        """.trimIndent()
    }

    fun buildMainClaimMailScript(): String = """
(async function () {
  function sleep(ms) { return new Promise(function (r) { setTimeout(r, ms); }); }
  function closeModals() {
    var btns = document.querySelectorAll('#mClose, .mclose, [data-close-modal], .modal .close');
    for (var i = 0; i < btns.length; i++) { try { btns[i].click(); } catch (e) {} }
    try { document.dispatchEvent(new KeyboardEvent('keydown', { key: 'Escape', bubbles: true })); } catch (e2) {}
  }

  var onlineBtn = document.getElementById('u20mail') || document.getElementById('netBtn');
  if (!onlineBtn) return { ok: false, error: 'Chưa vào game (#u20mail/#netBtn thiếu)' };
  onlineBtn.click();
  await sleep(750);

  var mailTab = document.querySelector('#netTabs [data-nt="mail"], [data-nt="mail"]');
  if (mailTab) {
    mailTab.click();
    await sleep(900);
  }

  var mailCount = document.querySelectorAll('[data-take]').length;
  var nmAll = document.getElementById('nmAll');
  if (!mailCount || !nmAll) {
    closeModals();
    return { ok: true, claimed: 0, message: 'Không có thư mới' };
  }

  nmAll.click();
  await sleep(1600);
  var remaining = document.querySelectorAll('[data-take]').length;
  closeModals();
  return {
    ok: true,
    claimed: Math.max(0, mailCount - remaining),
    remaining: remaining
  };
})();
    """.trimIndent()
}
