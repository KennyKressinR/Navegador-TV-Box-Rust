package com.tvbrowser.rusttv

import android.app.Activity
import android.app.ActivityManager
import android.app.DownloadManager
import android.content.Context
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.webkit.WebStorage
import android.os.Environment
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.webkit.CookieManager
import android.webkit.DownloadListener
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.webkit.ScriptHandler
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import android.widget.*
import java.io.File
import org.json.JSONArray

private data class BrowserTab(var url: String, var title: String)

class MainActivity : Activity() {
    private lateinit var web: WebView
    private lateinit var address: EditText
    private lateinit var status: TextView
    private lateinit var shield: Button
    private lateinit var tabsButton: Button
    private val tabs = mutableListOf<BrowserTab>()
    private var activeTab = 0
    private val maxTabs = 4
    private val lowRam by lazy { (getSystemService(ACTIVITY_SERVICE) as ActivityManager).isLowRamDevice }
    private var imagesEnabled = true
    private var privateMode = false
    private var normalTabsSnapshot: List<BrowserTab> = emptyList()
    private var normalActiveSnapshot = 0
    private lateinit var privateButton: Button
    private lateinit var imagesButton: Button
    private var documentStartHandler: ScriptHandler? = null
    private val prefs by lazy { getSharedPreferences("browser_state", Context.MODE_PRIVATE) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        BrowserNative.nativeResetBlockedCount()
        restoreTabs()
        restoreHistory()
        imagesEnabled = prefs.getBoolean("images_enabled", !lowRam)
        restoreSiteExceptions()
        BrowserNative.nativeSetBlocking(prefs.getBoolean("blocking_enabled", true))
        if (prefs.getBoolean("private_cleanup_required", false)) {
            clearWebDataNow()
            prefs.edit().putBoolean("private_cleanup_required", false).apply()
        }
        buildInterface()
        createWebView()
        refreshToolbar()
        // Restore the last compiled rule set off the UI thread before the first navigation.
        Thread {
            loadSavedFilterLists()
            runOnUiThread {
                if (!isFinishing && !isDestroyed) {
                    loadAddress(tabs[activeTab].url)
                    maybeScheduleFilterUpdate()
                }
            }
        }.start()
    }

    private fun restoreTabs() {
        val raw = prefs.getString("tabs", null)
        if (raw != null) {
            try {
                val array = JSONArray(raw)
                for (i in 0 until minOf(array.length(), maxTabs)) {
                    val item = array.getJSONObject(i)
                    tabs.add(BrowserTab(item.optString("url", "https://www.google.com"), item.optString("title", "Nueva pestaña")))
                }
                activeTab = prefs.getInt("active_tab", 0).coerceIn(0, maxOf(0, tabs.size - 1))
            } catch (_: Exception) { tabs.clear() }
        }
        if (tabs.isEmpty()) tabs.add(BrowserTab("https://www.google.com", "Nueva pestaña"))
    }

    private fun persistTabs() {
        if (privateMode) return
        val array = JSONArray()
        tabs.forEach { tab ->
            array.put(org.json.JSONObject().put("url", tab.url).put("title", tab.title))
        }
        prefs.edit().putString("tabs", array.toString()).putInt("active_tab", activeTab).apply()
    }

    private fun buildInterface() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.rgb(16, 18, 22))
            setPadding(12, 8, 12, 8)
        }
        val toolbarScroll = HorizontalScrollView(this).apply { isHorizontalScrollBarEnabled = false }
        val toolbar = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        address = EditText(this).apply {
            hint = "Buscar o escribir dirección"
            singleLine = true
            textSize = 17f
            setTextColor(Color.WHITE)
            setHintTextColor(Color.LTGRAY)
            setPadding(14, 2, 14, 2)
            background = getDrawable(R.drawable.tv_focus)
            imeOptions = EditorInfo.IME_ACTION_GO
            setOnEditorActionListener { _, action, event ->
                if (action == EditorInfo.IME_ACTION_GO || event?.keyCode == KeyEvent.KEYCODE_ENTER) {
                    loadAddress(text.toString()); true
                } else false
            }
        }
        address.textSize = 18f
        address.setSelectAllOnFocus(true)
        toolbar.addView(address, LinearLayout.LayoutParams(420, 58))
        toolbar.addView(makeButton("◀") { if (web.canGoBack()) web.goBack() })
        toolbar.addView(makeButton("▶") { if (web.canGoForward()) web.goForward() })
        toolbar.addView(makeButton("↻") { web.reload() })
        toolbar.addView(makeButton("Inicio") { showHomePage() })
        tabsButton = makeButton("Pestañas") { showTabs() }
        toolbar.addView(tabsButton)
        toolbar.addView(makeButton("★") { addBookmark() })
        toolbar.addView(makeButton("Favoritos") { showBookmarks() })
        toolbar.addView(makeButton("Historial") { showHistory() })
        toolbar.addView(makeButton("Descargas") { showDownloads() })
        toolbar.addView(makeButton("Filtros") { showFilterManager() })
        privateButton = makeButton("Privado") { togglePrivateMode() }
        toolbar.addView(privateButton)
        imagesButton = makeButton("Imágenes") { toggleImages() }
        toolbar.addView(imagesButton)
        shield = makeButton("Escudo") { toggleBlocker() }
        shield.setOnLongClickListener {
            val host = Uri.parse(web.url ?: "").host.orEmpty()
            if (host.isNotEmpty()) {
                val enabled = !BrowserNative.nativeIsSiteBlockingEnabled(host)
                BrowserNative.nativeSetSiteBlocking(host, enabled)
                if (!enabled) addSiteException(host) else removeSiteException(host)
                Toast.makeText(this, if (enabled) "Bloqueo activado en $host" else "Excepción para $host", Toast.LENGTH_SHORT).show()
                updateStatus()
            }
            true
        }
        toolbar.addView(shield)
        toolbar.addView(makeButton("Limpiar") { clearPageData() })
        toolbarScroll.addView(toolbar)
        root.addView(toolbarScroll)
        status = TextView(this).apply {
            setTextColor(Color.rgb(160, 175, 190)); textSize = 12f
            setPadding(8, 4, 8, 6)
        }
        root.addView(status)
        val webPlaceholder = FrameLayout(this)
        root.addView(webPlaceholder, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        setContentView(root)
        refreshToolbar()
    }

    private fun makeButton(label: String, action: () -> Unit): Button = Button(this).apply {
        text = label; isFocusable = true; isFocusableInTouchMode = true; isAllCaps = false; textSize = 15f
        minWidth = 76; minHeight = 56
        setPadding(14, 8, 14, 8)
        background = getDrawable(R.drawable.tv_focus)
        setTextColor(Color.WHITE)
        setOnClickListener { action() }
        val lp = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, 52)
        lp.marginStart = 5
        layoutParams = lp
    }

    private fun createWebView() {
        web = WebView(this).apply {
            setBackgroundColor(Color.WHITE)
            isFocusable = true; isFocusableInTouchMode = true
            settings.apply {
                javaScriptEnabled = true
                domStorageEnabled = true
                databaseEnabled = false
                loadsImagesAutomatically = imagesEnabled
                blockNetworkImage = !imagesEnabled
                javaScriptCanOpenWindowsAutomatically = false
                setSupportMultipleWindows(false)
                builtInZoomControls = true
                displayZoomControls = false
                cacheMode = WebSettings.LOAD_DEFAULT
                mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
                mediaPlaybackRequiresUserGesture = true
                setSupportZoom(true)
                geolocationEnabled = false
                saveFormData = false
                offscreenPreRaster = false
            }
            webChromeClient = object : WebChromeClient() {
                override fun onReceivedTitle(view: WebView, title: String?) {
                    if (tabs.isNotEmpty()) {
                        tabs[activeTab].title = title?.take(80) ?: tabs[activeTab].title
                        persistTabs(); refreshToolbar()
                    }
                }
            }
            webViewClient = object : WebViewClient() {
                override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                    if (request.isForMainFrame && (request.url.scheme == "http" || request.url.scheme == "https")) {
                        prepareDocumentStartScript(request.url.toString())
                    }
                    return false
                }
                override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? {
                    val url = request.url.toString()
                    val kind = if (request.isForMainFrame) "document" else resourceKind(url, request.requestHeaders["Accept"] ?: "")
                    val source = if (request.isForMainFrame) url else (view.url ?: url)
                    return if (BrowserNative.nativeShouldBlock(url, source, kind, request.method)) {
                        WebResourceResponse("text/plain", "utf-8", 204, "Blocked", emptyMap(), java.io.ByteArrayInputStream(ByteArray(0)))
                    } else null
                }
                override fun onPageStarted(view: WebView, url: String, favicon: android.graphics.Bitmap?) {
                    val isHome = Uri.parse(url).host == "rust-tv.home"
                    address.setText(if (isHome) "Inicio" else url)
                    if (tabs.isNotEmpty()) tabs[activeTab].url = if (isHome) "about:home" else url
                    if (!isHome && !privateMode) {
                        BrowserNative.nativeHistoryAdd(url)
                        persistHistory()
                    }
                    persistTabs(); updateStatus()
                }
                override fun onPageFinished(view: WebView, url: String) {
                    val isHome = Uri.parse(url).host == "rust-tv.home"
                    address.setText(if (isHome) "Inicio" else url)
                    if (tabs.isNotEmpty()) tabs[activeTab].url = if (isHome) "about:home" else url
                    if (isHome) view.evaluateJavascript("document.querySelector('.tile')?.focus()", null)
                    else if (documentStartHandler == null) {
                        val lateProtection = buildCosmeticRuntimeScript(url)
                        if (lateProtection.isNotBlank()) view.evaluateJavascript(lateProtection, null)
                    }
                    persistTabs(); updateStatus()
                }
                override fun onRenderProcessGone(view: WebView, detail: android.webkit.RenderProcessGoneDetail): Boolean {
                    val rawLastUrl = view.url ?: tabs.getOrNull(activeTab)?.url ?: "https://www.google.com"
                    val lastUrl = if (Uri.parse(rawLastUrl).host == "rust-tv.home") "about:home" else rawLastUrl
                    view.stopLoading()
                    createWebView()
                    loadTabUrl(lastUrl)
                    Toast.makeText(this@MainActivity, "La página consumió demasiados recursos y se ha recuperado", Toast.LENGTH_LONG).show()
                    return true
                }
            }
            setDownloadListener(DownloadListener { url, userAgent, contentDisposition, mimeType, _ ->
                enqueueDownload(url, userAgent, contentDisposition, mimeType)
            })
        }
        // Replace the previous view in the root while retaining a single live WebView.
        val root = findViewById<ViewGroup>(android.R.id.content).getChildAt(0) as? LinearLayout
        if (root != null) {
            val old = root.getChildAt(root.childCount - 1)
            if (old !== web) {
                root.removeView(old)
                if (old is WebView) { old.stopLoading(); old.removeAllViews(); old.destroy() }
            }
            root.addView(web, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        }
    }

    private fun showHomePage() {
        val favorites = loadBookmarkList()
        val favoriteTiles = StringBuilder()
        for (i in 0 until minOf(favorites.length(), 12)) {
            val item = favorites.optJSONObject(i) ?: continue
            val url = item.optString("url")
            val title = item.optString("title", url)
            if (url.startsWith("https://") || url.startsWith("http://")) {
                favoriteTiles.append("<a class='tile' href=\"").append(htmlEscape(url)).append("\">")
                    .append(htmlEscape(title.take(42))).append("</a>")
            }
        }
        val html = """<!doctype html><html><head><meta name='viewport' content='width=device-width, initial-scale=1'><meta charset='utf-8'><style>
            *{box-sizing:border-box}body{margin:0;background:#10151d;color:#f4f7fb;font-family:Arial,sans-serif;padding:34px}
            h1{font-size:34px;margin:0 0 8px}p{font-size:18px;color:#aebdca;margin:0 0 28px}
            .grid{display:grid;grid-template-columns:repeat(3,minmax(180px,1fr));gap:18px;max-width:1100px}
            .tile{display:flex;align-items:center;justify-content:center;min-height:112px;padding:18px;background:#202b38;border:2px solid #435368;border-radius:14px;color:#fff;text-decoration:none;font-size:22px;font-weight:bold;text-align:center}
            .tile:focus,.tile:hover{outline:4px solid #65d6a6;border-color:#65d6a6;background:#29463d}
            .section{font-size:16px;color:#65d6a6;margin:28px 0 14px}
            @media(max-width:700px){.grid{grid-template-columns:repeat(2,minmax(140px,1fr))}body{padding:20px}}
            </style></head><body><h1>Rust TV Browser</h1><p>Navega con las flechas del mando y pulsa OK para abrir.</p>
            <div class='section'>ACCESOS RÁPIDOS</div><div class='grid'>
            <a class='tile' href='https://www.google.com'>Buscar en Google</a>
            <a class='tile' href='https://www.youtube.com'>YouTube</a>
            <a class='tile' href='https://www.wikipedia.org'>Wikipedia</a>
            <a class='tile' href='https://www.archive.org'>Internet Archive</a>
            <a class='tile' href='https://www.openstreetmap.org'>Mapas</a>
            <a class='tile' href='https://www.duckduckgo.com'>DuckDuckGo</a>
            </div><div class='section'>TUS FAVORITOS</div><div class='grid'>$favoriteTiles</div></body></html>"""
        if (tabs.isNotEmpty()) tabs[activeTab].url = "about:home"
        address.setText("Inicio")
        web.loadDataWithBaseURL("https://rust-tv.home/", html, "text/html", "UTF-8", null)
        persistTabs()
    }

    private fun htmlEscape(value: String): String = value
        .replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
        .replace("\"", "&quot;").replace("'", "&#39;")

    private fun resourceKind(url: String, accept: String): String {
        val path = url.substringBefore('?')
        return when {
            path.endsWith(".js", true) || path.endsWith(".mjs", true) || accept.contains("javascript", true) -> "script"
            path.endsWith(".css", true) || accept.contains("text/css", true) -> "stylesheet"
            Regex(""".*\.(png|jpe?g|gif|webp|svg|ico)$""", RegexOption.IGNORE_CASE).matches(path) || accept.contains("image", true) -> "image"
            Regex(""".*\.(woff2?|ttf|otf|eot)$""", RegexOption.IGNORE_CASE).matches(path) || accept.contains("font", true) -> "font"
            Regex(""".*\.(mp4|webm|mp3|m3u8|mpd)$""", RegexOption.IGNORE_CASE).matches(path) || accept.contains("video", true) || accept.contains("audio", true) -> "media"
            else -> "other"
        }
    }

    private fun loadAddress(raw: String) {
        val value = raw.trim()
        if (value.equals("about:home", true)) { showHomePage(); return }
        if (value.isEmpty()) return
        val target = when {
            value.startsWith("https://") || value.startsWith("http://") -> value
            value.contains(".") && !value.contains(" ") -> "https://$value"
            else -> "https://www.google.com/search?q=" + java.net.URLEncoder.encode(value, "UTF-8")
        }
        address.clearFocus()
        (getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager).hideSoftInputFromWindow(address.windowToken, 0)
        tabs[activeTab].url = target
        persistTabs()
        web.requestFocus()
        prepareDocumentStartScript(target)
        web.loadUrl(target)
    }

    private fun showTabs() {
        val labels = tabs.mapIndexed { i, tab -> "${if (i == activeTab) "● " else ""}${i + 1}. ${tab.title}" }.toMutableList()
        if (tabs.size < maxTabs) labels.add("+ Nueva pestaña")
        labels.add("Cerrar pestaña actual")
        android.app.AlertDialog.Builder(this).setTitle("Pestañas (${tabs.size}/$maxTabs)")
            .setItems(labels.toTypedArray()) { _, which ->
                when {
                    which < tabs.size -> switchTab(which)
                    which == tabs.size && tabs.size < maxTabs -> newTab()
                    else -> closeCurrentTab()
                }
            }.setNegativeButton("Cancelar", null).show()
    }

    private fun newTab() {
        if (tabs.size >= maxTabs) return
        tabs.add(BrowserTab("about:home", "Nueva pestaña"))
        activeTab = tabs.lastIndex
        persistTabs()
        web.stopLoading()
        loadTabUrl(tabs[activeTab].url)
        refreshToolbar()
    }

    private fun loadTabUrl(url: String) {
        if (url.equals("about:home", true)) showHomePage() else {
            prepareDocumentStartScript(url)
            web.loadUrl(url)
        }
    }

    private fun switchTab(index: Int) {
        if (index !in tabs.indices || index == activeTab) return
        val currentUrl = web.url ?: tabs[activeTab].url
        tabs[activeTab].url = if (Uri.parse(currentUrl).host == "rust-tv.home") "about:home" else currentUrl
        activeTab = index
        persistTabs()
        web.stopLoading()
        loadTabUrl(tabs[activeTab].url)
        address.setText(tabs[activeTab].url)
        refreshToolbar()
    }

    private fun closeCurrentTab() {
        if (tabs.size == 1) {
            tabs[0] = BrowserTab("about:home", "Nueva pestaña")
            loadTabUrl(tabs[0].url)
        } else {
            tabs.removeAt(activeTab)
            activeTab = activeTab.coerceAtMost(tabs.lastIndex)
            web.stopLoading()
            loadTabUrl(tabs[activeTab].url)
        }
        persistTabs(); refreshToolbar()
    }

    private fun addBookmark() {
        if (privateMode) { Toast.makeText(this, "Los favoritos están desactivados en modo privado", Toast.LENGTH_SHORT).show(); return }
        val url = web.url ?: return
        val title = web.title ?: url
        val items = loadBookmarkList()
        if (items.any { it.optString("url") == url }) {
            Toast.makeText(this, "Ya está en favoritos", Toast.LENGTH_SHORT).show(); return
        }
        items.put(org.json.JSONObject().put("title", title).put("url", url))
        saveBookmarkList(items)
        Toast.makeText(this, "Añadido a favoritos", Toast.LENGTH_SHORT).show()
    }

    private fun loadBookmarkList() = try { JSONArray(prefs.getString("bookmarks", "[]")) } catch (_: Exception) { JSONArray() }
    private fun saveBookmarkList(array: JSONArray) { prefs.edit().putString("bookmarks", array.toString()).apply() }

    private fun showBookmarks() {
        val items = loadBookmarkList()
        if (items.length() == 0) { Toast.makeText(this, "No hay favoritos guardados", Toast.LENGTH_SHORT).show(); return }
        val labels = Array(items.length()) { i -> items.getJSONObject(i).optString("title", "Favorito") }
        android.app.AlertDialog.Builder(this).setTitle("Favoritos")
            .setItems(labels) { _, which -> loadAddress(items.getJSONObject(which).optString("url")) }
            .setNeutralButton("Eliminar último", null)
            .setNegativeButton("Cerrar", null).show().getButton(-3)?.setOnClickListener {
                if (items.length() > 0) { items.remove(items.length() - 1); saveBookmarkList(items); Toast.makeText(this, "Último favorito eliminado", Toast.LENGTH_SHORT).show() }
            }
    }

    private fun restoreHistory() {
        val raw = prefs.getString("history", "[]") ?: "[]"
        try {
            val array = JSONArray(raw)
            for (i in 0 until minOf(array.length(), 200)) {
                BrowserNative.nativeHistoryAdd(array.getString(i))
            }
        } catch (_: Exception) { prefs.edit().remove("history").apply() }
    }

    private fun persistHistory() {
        if (privateMode) return
        val array = JSONArray()
        for (i in BrowserNative.nativeHistoryCount() - 1 downTo 0) {
            array.put(BrowserNative.nativeHistoryAt(i))
        }
        prefs.edit().putString("history", array.toString()).apply()
    }

    private fun showHistory() {
        val count = BrowserNative.nativeHistoryCount()
        if (count == 0) { Toast.makeText(this, "Todavía no hay historial", Toast.LENGTH_SHORT).show(); return }
        val entries = Array(count) { index -> BrowserNative.nativeHistoryAt(index) }
        val dialog = android.app.AlertDialog.Builder(this).setTitle("Historial reciente")
            .setItems(entries) { _, which -> loadAddress(entries[which]) }
            .setNeutralButton("Borrar historial", null)
            .setNegativeButton("Cerrar", null).show()
        dialog.getButton(android.app.AlertDialog.BUTTON_NEUTRAL).setOnClickListener {
            BrowserNative.nativeHistoryClear()
            prefs.edit().remove("history").apply()
            dialog.dismiss()
            Toast.makeText(this, "Historial eliminado", Toast.LENGTH_SHORT).show()
        }
    }

    private fun prepareDocumentStartScript(targetUrl: String) {
        if (!::web.isInitialized) return
        try { documentStartHandler?.remove() } catch (_: Exception) { }
        documentStartHandler = null
        if (!BrowserNative.nativeIsBlockingEnabled()) return
        val uri = Uri.parse(targetUrl)
        val scheme = uri.scheme ?: return
        val host = uri.host ?: return
        if (scheme != "http" && scheme != "https") return
        if (!BrowserNative.nativeIsSiteBlockingEnabled(host)) return
        if (!WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) return
        val safeScript = buildCosmeticRuntimeScript(targetUrl)
        if (safeScript.isBlank()) return
        val origins = mutableSetOf("$scheme://$host", "$scheme://*.$host")
        if (host == "youtube.com" || host.endsWith(".youtube.com")) {
            origins.add("$scheme://youtube.com")
            origins.add("$scheme://*.youtube.com")
        }
        try {
            documentStartHandler = WebViewCompat.addDocumentStartJavaScript(web, safeScript, origins)
        } catch (_: Exception) { documentStartHandler = null }
    }

    private fun buildCosmeticRuntimeScript(pageUrl: String): String {
        val bundle = try { org.json.JSONObject(BrowserNative.nativeCosmeticBundle(pageUrl)) } catch (_: Exception) { return "" }
        val scriptlets = bundle.optString("scriptlets", "")
        val css = bundle.optString("css", "")
        val proceduralJson = bundle.optJSONArray("procedural")?.toString() ?: "[]"
        if (scriptlets.isBlank() && css.isBlank() && (proceduralJson.isBlank() || proceduralJson == "[]")) return ""
        val pieces = StringBuilder()
        if (css.isNotBlank()) {
            val quotedCss = org.json.JSONObject.quote(css)
            pieces.append("(function(){var css=$quotedCss;function apply(){if(!document.documentElement)return false;var s=document.getElementById('__rust_tv_adblock_css');if(!s){s=document.createElement('style');s.id='__rust_tv_adblock_css';(document.head||document.documentElement).appendChild(s);}s.textContent=css;return true;}if(!apply()){var mo=new MutationObserver(function(){if(apply())mo.disconnect();});mo.observe(document,{childList:true,subtree:true});}})();\n")
        }
        if (proceduralJson.isNotBlank() && proceduralJson != "[]") {
            pieces.append(buildProceduralFilterScript(proceduralJson)).append("\n")
        }
        if (scriptlets.isNotBlank()) pieces.append("(function(){try{\n").append(scriptlets).append("\n}catch(e){}})();")
        return pieces.toString()
    }

    // Small, incremental interpreter for the common uBO/ABP procedural operators.
    // It handles text/attribute/CSS checks and actions without rescanning the whole document
    // after every mutation, which matters on low-memory TV hardware.
    private fun buildProceduralFilterScript(json: String): String {
        val quoted = org.json.JSONObject.quote(json)
        return """
            (function(){
              var raw=$quoted, rules=[];
              try{rules=JSON.parse(raw);}catch(e){return;}
              var applied=rules.map(function(){return new WeakSet();});
              function valueMatch(value,pattern){
                var p=String(pattern||'');
                if(p.length>2 && p.charAt(0)==='/' && p.lastIndexOf('/')>0){
                  var i=p.lastIndexOf('/');try{return new RegExp(p.slice(1,i),p.slice(i+1)).test(String(value||''));}catch(e){return false;}
                }
                return String(value||'').toLowerCase().indexOf(p.toLowerCase())!==-1;
              }
              function check(el,op){
                var a=String(op.arg||'');
                if(op.type==='has-text') return valueMatch(el.textContent||'',a);
                if(op.type==='matches-attr'){
                  var i=a.indexOf('=');if(i<0)return el.hasAttribute(a);
                  return el.hasAttribute(a.slice(0,i)) && valueMatch(el.getAttribute(a.slice(0,i)),a.slice(i+1));
                }
                if(op.type==='matches-css' || op.type==='matches-css-before' || op.type==='matches-css-after'){
                  var i=a.indexOf(':');if(i<0)return false;
                  var pseudo=op.type==='matches-css-before'?'::before':(op.type==='matches-css-after'?'::after':null);
                  var actual=getComputedStyle(el,pseudo).getPropertyValue(a.slice(0,i).trim());
                  return valueMatch(actual,a.slice(i+1).trim());
                }
                if(op.type==='min-text-length') return (el.textContent||'').trim().length>=parseInt(a,10);
                if(op.type==='matches-path') return valueMatch(location.pathname,a);
                if(op.type==='css-selector') {try{return el.matches(a);}catch(e){return false;}}
                return false;
              }
              function runRule(el,rule,index){
                if(!(el instanceof Element))return;
                var ops=rule.selector||[];if(!ops.length || ops[0].type!=='css-selector')return;
                try{if(!el.matches(ops[0].arg))return;}catch(e){return;}
                var target=el;
                for(var j=1;j<ops.length;j++){
                  var op=ops[j];
                  if(op.type==='upward'){
                    var arg=String(op.arg||''),n=parseInt(arg,10);
                    if(!isNaN(n)){while(n-->0 && target)target=target.parentElement;}
                    else {try{if(target.closest)target=target.closest(arg);else{var cur=target;while(cur && !cur.matches(arg))cur=cur.parentElement;target=cur;}}catch(e){target=null;}}
                    if(!target)return;
                  } else if(!check(target,op)) return;
                }
                if(applied[index].has(target))return;
                applied[index].add(target);
                var action=rule.action;
                if(!action){target.style.setProperty('display','none','important');return;}
                if(action.type==='remove')target.remove();
                else if(action.type==='style')target.style.cssText+=';'+String(action.arg||'');
                else if(action.type==='remove-attr')target.removeAttribute(String(action.arg||''));
                else if(action.type==='remove-class')target.classList.remove(String(action.arg||''));
              }
              function checkElement(node){
                if(!(node instanceof Element))return;
                rules.forEach(function(rule,index){
                  var ops=rule.selector||[];if(!ops.length || ops[0].type!=='css-selector')return;
                  try{if(node.matches(ops[0].arg))runRule(node,rule,index);}catch(e){}
                });
              }
              function scan(node){
                if(!(node instanceof Element))return;
                checkElement(node);
                rules.forEach(function(rule,index){
                  var ops=rule.selector||[];if(!ops.length || ops[0].type!=='css-selector')return;
                  try{Array.prototype.forEach.call(node.querySelectorAll(ops[0].arg),function(el){runRule(el,rule,index);});}catch(e){}
                });
              }
              function changed(el){var depth=0;while(el && depth++<5){checkElement(el);el=el.parentElement;}}
              function observe(){
                if(!document.documentElement)return false;
                scan(document.documentElement);
                var observer=new MutationObserver(function(records){records.forEach(function(r){
                  if(r.type==='childList')Array.prototype.forEach.call(r.addedNodes,function(n){if(n.nodeType===1)scan(n);else if(n.parentElement)changed(n.parentElement);});
                  else if(r.type==='characterData' && r.target.parentElement)changed(r.target.parentElement);
                  else if(r.type==='attributes')changed(r.target);
                });});
                observer.observe(document.documentElement,{subtree:true,childList:true,characterData:true,attributes:true,attributeFilter:['class','id','aria-label']});
                return true;
              }
              if(!observe()){var boot=new MutationObserver(function(){if(observe())boot.disconnect();});boot.observe(document,{childList:true,subtree:true});}
            })();
        """.trimIndent()
    }

    private fun loadSavedFilterLists() {
        try {
            val names = listOf("easylist.txt", "easyprivacy.txt", "ublock-filters.txt", "brave-unbreak.txt")
            val files = names.map { File(filesDir, it) }
            if (files.all { it.isFile && it.length() in 1..20_000_000L }) {
                BrowserNative.nativeReloadFilters(files[0].readText(), files[1].readText(), files[2].readText(), files[3].readText())
            }
        } catch (_: Exception) { }
    }

    private fun maybeScheduleFilterUpdate() {
        val lastUpdate = prefs.getLong("filter_update_ms", 0L)
        val oneDay = 24L * 60L * 60L * 1000L
        if (System.currentTimeMillis() - lastUpdate >= oneDay) updateFilterLists(showMessages = false)
    }

    private fun updateFilterLists(showMessages: Boolean = true) {
        if (showMessages) Toast.makeText(this, "Actualizando protección contra anuncios…", Toast.LENGTH_SHORT).show()
        Thread {
            try {
                val sources = linkedMapOf(
                    "easylist.txt" to "https://easylist.to/easylist/easylist.txt",
                    "easyprivacy.txt" to "https://easylist.to/easylist/easyprivacy.txt",
                    "ublock-filters.txt" to "https://raw.githubusercontent.com/uBlockOrigin/uAssets/master/filters/filters.txt",
                    "brave-unbreak.txt" to "https://raw.githubusercontent.com/brave/adblock-lists/master/brave-unbreak.txt"
                )
                val downloaded = sources.mapValues { (_, url) -> downloadFilter(url) }.toMutableMap()
                val quickFixes = downloadFilter("https://raw.githubusercontent.com/uBlockOrigin/uAssets/master/filters/quick-fixes.txt")
                downloaded["ublock-filters.txt"] = downloaded.getValue("ublock-filters.txt") + "\n" + quickFixes
                val braveFirstParty = downloadFilter("https://raw.githubusercontent.com/brave/adblock-lists/master/brave-lists/brave-firstparty.txt")
                downloaded["brave-unbreak.txt"] = downloaded.getValue("brave-unbreak.txt") + "\n" + braveFirstParty
                if (downloaded.getValue("ublock-filters.txt").length > 20_000_000) throw IllegalStateException("Lista uBlock demasiado grande")
                if (downloaded.getValue("brave-unbreak.txt").length > 20_000_000) throw IllegalStateException("Lista Brave demasiado grande")
                val files = sources.keys.map { File(filesDir, it) }
                files.forEach { file -> writeAtomically(file, downloaded.getValue(file.name)) }
                val loaded = BrowserNative.nativeReloadFilters(
                    downloaded.getValue("easylist.txt"), downloaded.getValue("easyprivacy.txt"),
                    downloaded.getValue("ublock-filters.txt"), downloaded.getValue("brave-unbreak.txt")
                )
                runOnUiThread {
                    if (loaded) {
                        prefs.edit().putLong("filter_update_ms", System.currentTimeMillis()).apply()
                        prepareDocumentStartScript(web.url ?: "")
                        web.reload()
                        if (showMessages) Toast.makeText(this, "Protección actualizada: EasyList, EasyPrivacy, uBlock Quick Fixes, Brave Unbreak y Firstparty", Toast.LENGTH_LONG).show()
                    } else if (showMessages) Toast.makeText(this, "No se pudieron activar los filtros descargados", Toast.LENGTH_LONG).show()
                }
            } catch (e: Exception) {
                runOnUiThread {
                    if (showMessages) Toast.makeText(this, "Falló la actualización: ${e.message ?: "sin conexión"}", Toast.LENGTH_LONG).show()
                }
            }
        }.start()
    }

    private fun downloadFilter(address: String): String {
        val connection = java.net.URL(address).openConnection()
        connection.connectTimeout = 12000
        connection.readTimeout = 20000
        connection.setRequestProperty("User-Agent", "RustTVBrowser/0.5.0")
        val bytes = connection.getInputStream().use { input ->
            val output = java.io.ByteArrayOutputStream()
            val buffer = ByteArray(8192)
            var total = 0
            while (true) {
                val n = input.read(buffer)
                if (n < 0) break
                total += n
                if (total > 20_000_000) throw IllegalStateException("Lista demasiado grande")
                output.write(buffer, 0, n)
            }
            output.toByteArray()
        }
        val text = bytes.toString(Charsets.UTF_8)
        if (text.length < 1000 || !text.contains("!")) throw IllegalStateException("Respuesta de filtros no válida")
        return text
    }

    private fun writeAtomically(target: File, content: String) {
        val temp = File(filesDir, target.name + ".tmp")
        temp.writeText(content)
        if (target.exists() && !target.delete()) throw IllegalStateException("No se pudo reemplazar ${target.name}")
        if (!temp.renameTo(target)) throw IllegalStateException("No se pudo guardar ${target.name}")
    }

    private fun enqueueDownload(url: String, userAgent: String, disposition: String, mime: String) {
        try {
            val request = DownloadManager.Request(Uri.parse(url))
                .setMimeType(mime)
                .addRequestHeader("User-Agent", userAgent)
                .addRequestHeader("Cookie", CookieManager.getInstance().getCookie(url) ?: "")
                .setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
                .setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, android.webkit.URLUtil.guessFileName(url, disposition, mime))
            (getSystemService(DOWNLOAD_SERVICE) as DownloadManager).enqueue(request)
            Toast.makeText(this, "Descarga iniciada", Toast.LENGTH_SHORT).show()
        } catch (e: Exception) {
            Toast.makeText(this, "No se pudo iniciar la descarga: ${e.message}", Toast.LENGTH_LONG).show()
        }
    }

    private fun showDownloads() {
        val intent = android.content.Intent(DownloadManager.ACTION_VIEW_DOWNLOADS)
        try { startActivity(intent) } catch (_: Exception) { Toast.makeText(this, "El gestor de descargas no está disponible", Toast.LENGTH_SHORT).show() }
    }

    private fun clearPageData() {
        web.clearCache(true)
        web.clearFormData()
        CookieManager.getInstance().removeSessionCookies(null)
        Toast.makeText(this, "Caché local y cookies de sesión limpiadas", Toast.LENGTH_SHORT).show()
    }

    private fun toggleImages() {
        imagesEnabled = !imagesEnabled
        prefs.edit().putBoolean("images_enabled", imagesEnabled).apply()
        web.settings.loadsImagesAutomatically = imagesEnabled
        web.settings.blockNetworkImage = !imagesEnabled
        refreshToolbar()
        Toast.makeText(this, if (imagesEnabled) "Imágenes activadas" else "Imágenes desactivadas para ahorrar RAM y datos", Toast.LENGTH_SHORT).show()
        web.reload()
    }

    private fun togglePrivateMode() {
        if (!privateMode) {
            android.app.AlertDialog.Builder(this)
                .setTitle("Iniciar sesión privada")
                .setMessage("No guardará historial, pestañas ni favoritos. Al salir se borrarán cookies, caché y almacenamiento web de esta aplicación. No es un perfil aislado del sistema WebView.")
                .setPositiveButton("Iniciar") { _, _ -> enterPrivateMode() }
                .setNegativeButton("Cancelar", null).show()
        } else {
            android.app.AlertDialog.Builder(this)
                .setTitle("Salir de sesión privada")
                .setMessage("Se eliminarán los datos web temporales y volverás a tus pestañas normales.")
                .setPositiveButton("Salir") { _, _ -> exitPrivateMode() }
                .setNegativeButton("Seguir navegando", null).show()
        }
    }

    private fun enterPrivateMode() {
        persistTabs()
        normalTabsSnapshot = tabs.map { it.copy() }
        normalActiveSnapshot = activeTab
        privateMode = true
        prefs.edit().putBoolean("private_cleanup_required", true).apply()
        clearWebDataNow()
        tabs.clear()
        tabs.add(BrowserTab("https://www.google.com", "Sesión privada"))
        activeTab = 0
        web.loadUrl("https://www.google.com")
        refreshToolbar()
    }

    private fun exitPrivateMode() {
        clearWebDataNow()
        prefs.edit().putBoolean("private_cleanup_required", false).apply()
        privateMode = false
        tabs.clear()
        tabs.addAll(normalTabsSnapshot.ifEmpty { listOf(BrowserTab("https://www.google.com", "Nueva pestaña")) })
        activeTab = normalActiveSnapshot.coerceIn(0, tabs.lastIndex)
        persistTabs()
        loadTabUrl(tabs[activeTab].url)
        refreshToolbar()
    }

    private fun clearWebDataNow() {
        if (::web.isInitialized) {
            web.stopLoading()
            web.clearCache(true)
            web.clearFormData()
            web.clearHistory()
        }
        CookieManager.getInstance().removeAllCookies(null)
        CookieManager.getInstance().flush()
        WebStorage.getInstance().deleteAllData()
    }

    private fun restoreSiteExceptions() {
        try {
            val array = JSONArray(prefs.getString("site_exceptions", "[]"))
            for (i in 0 until array.length()) {
                val host = array.optString(i).lowercase()
                if (host.isNotBlank()) BrowserNative.nativeSetSiteBlocking(host, false)
            }
        } catch (_: Exception) { prefs.edit().remove("site_exceptions").apply() }
    }

    private fun addSiteException(host: String) {
        val old = JSONArray(prefs.getString("site_exceptions", "[]"))
        val values = (0 until old.length()).map { old.optString(it) }.toMutableSet()
        values.add(host)
        val array = JSONArray(); values.forEach { array.put(it) }
        prefs.edit().putString("site_exceptions", array.toString()).apply()
    }

    private fun removeSiteException(host: String) {
        val old = JSONArray(prefs.getString("site_exceptions", "[]"))
        val array = JSONArray()
        for (i in 0 until old.length()) if (old.optString(i) != host) array.put(old.optString(i))
        prefs.edit().putString("site_exceptions", array.toString()).apply()
    }

    private fun showFilterManager() {
        val labels = arrayOf(
            "Bloqueador global: ${if (BrowserNative.nativeIsBlockingEnabled()) "ACTIVO" else "INACTIVO"}",
            "Actualizar todas las listas de protección",
            "Restablecer excepciones del sitio actual",
            "Información del perfil de rendimiento"
        )
        android.app.AlertDialog.Builder(this).setTitle("Protección y rendimiento")
            .setItems(labels) { _, which ->
                when (which) {
                    0 -> toggleBlocker()
                    1 -> updateFilterLists()
                    2 -> {
                        val host = Uri.parse(web.url ?: "").host.orEmpty()
                        if (host.isNotBlank()) {
                            BrowserNative.nativeSetSiteBlocking(host, true)
                            val old = JSONArray(prefs.getString("site_exceptions", "[]"))
                            val updated = JSONArray()
                            for (i in 0 until old.length()) if (old.optString(i) != host) updated.put(old.optString(i))
                            prefs.edit().putString("site_exceptions", updated.toString()).apply()
                            Toast.makeText(this, "Bloqueo activado para $host", Toast.LENGTH_SHORT).show()
                            updateStatus()
                        }
                    }
                    3 -> android.app.AlertDialog.Builder(this)
                        .setTitle("Perfil de memoria")
                        .setMessage(if (lowRam) "Android identifica este TV Box como dispositivo de RAM baja. Las imágenes se pueden desactivar para reducir memoria y tráfico." else "Perfil estándar. Puedes desactivar imágenes manualmente si el dispositivo se queda corto de memoria.")
                        .setPositiveButton("Entendido", null).show()
                }
            }.setNegativeButton("Cerrar", null).show()
    }

    private fun toggleBlocker() {
        BrowserNative.nativeSetBlocking(!BrowserNative.nativeIsBlockingEnabled())
        prefs.edit().putBoolean("blocking_enabled", BrowserNative.nativeIsBlockingEnabled()).apply()
        refreshToolbar()
        Toast.makeText(this, if (BrowserNative.nativeIsBlockingEnabled()) "Bloqueador activado" else "Bloqueador desactivado", Toast.LENGTH_SHORT).show()
    }

    private fun refreshToolbar() {
        if (::shield.isInitialized) shield.text = if (BrowserNative.nativeIsBlockingEnabled()) "Escudo ON" else "Escudo OFF"
        if (::tabsButton.isInitialized) tabsButton.text = "Pestañas ${tabs.size}/$maxTabs"
        if (::privateButton.isInitialized) privateButton.text = if (privateMode) "Privado ON" else "Privado"
        if (::imagesButton.isInitialized) imagesButton.text = if (imagesEnabled) "Imágenes ON" else "Imágenes OFF"
        updateStatus()
    }

    private fun updateStatus() {
        if (::status.isInitialized) status.text = "Rust TV${if (lowRam) " · RAM baja" else ""}${if (privateMode) " · SESIÓN PRIVADA" else ""} · Bloqueados: ${BrowserNative.nativeBlockedCount()} · Pestaña ${activeTab + 1}/${tabs.size}"
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        if (keyCode == KeyEvent.KEYCODE_BACK) {
            if (web.canGoBack()) { web.goBack(); return true }
            if (tabs.size > 1) { closeCurrentTab(); return true }
            return super.onKeyDown(keyCode, event)
        }
        if (keyCode == KeyEvent.KEYCODE_MENU) { address.requestFocus(); return true }
        return super.onKeyDown(keyCode, event)
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (!::web.isInitialized) return
        when {
            level >= TRIM_MEMORY_UI_HIDDEN -> {
                web.onPause()
                web.pauseTimers()
                web.clearCache(false)
            }
            level >= TRIM_MEMORY_RUNNING_LOW -> {
                // Drop the in-memory WebView cache only; do not erase the disk cache on every warning.
                web.clearCache(false)
            }
        }
    }

    override fun onLowMemory() {
        super.onLowMemory()
        if (::web.isInitialized) web.clearCache(false)
    }

    override fun onResume() { super.onResume(); if (::web.isInitialized) web.resumeTimers() }
    override fun onPause() { if (::web.isInitialized) { web.onPause(); web.pauseTimers() }; super.onPause() }

    override fun onDestroy() {
        try { documentStartHandler?.remove() } catch (_: Exception) { }
        documentStartHandler = null
        if (::web.isInitialized) {
            web.stopLoading()
            web.loadUrl("about:blank")
            web.clearHistory()
            web.removeAllViews()
            web.destroy()
        }
        persistTabs()
        super.onDestroy()
    }
}
