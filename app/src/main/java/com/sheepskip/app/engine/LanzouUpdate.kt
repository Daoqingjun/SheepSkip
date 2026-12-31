package com.sheepskip.app.engine

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import java.io.IOException
import java.net.URI
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import okhttp3.Response

/** Resolve the public folder only on an explicit APK download. Never cache temporary CDN links. */
internal object LanzouUpdate {
    const val SHARE = "https://tsing.lanzoup.com/b00oebuqna?pwd=3an2#3an2"
    private const val HOST = "tsing.lanzoup.com"
    private val resources = setOf(HOST, "images.bakstotre.com", "apifile2.woozooo.com", "developer4.lanrar.com")

    fun validVersion(version: String) = version.matches(Regex("""[0-9]+\.[0-9]+\.[0-9]+(?:\.[0-9]+)?"""))

    internal fun isApkLink(url: String): Boolean = runCatching {
        val uri = URI(url)
        uri.scheme == "https" && uri.userInfo == null && uri.host?.endsWith(".lanosso.com") == true &&
            uri.port in listOf(-1, 443, 446) && uri.path.length > 1
    }.getOrDefault(false)

    // The desktop page exposes the ordinary APK link in a same-origin frame. No JS bridge.
    internal fun script(version: String): String {
        require(validVersion(version))
        return """
            (() => {
              if (location.origin !== 'https://tsing.lanzoup.com') return;
              const list = document.getElementById('infos');
              if (list && location.pathname === '/b00oebuqna') {
                const observer = new MutationObserver(() => {
                  observer.disconnect();
                  const file = Array.from(list.querySelectorAll('a')).find(a =>
                    a.origin === location.origin && a.textContent.trim() === '羊跳跳-$version-正式版.apk');
                  location.replace(file ? file.href : 'about:blank');
                });
                observer.observe(list, {childList:true, subtree:true});
                document.getElementById('pwd').value = new URL(location.href).searchParams.get('pwd');
                document.getElementById('sub').click();
                return;
              }
              const frame = document.querySelector('iframe');
              const doc = frame && frame.contentDocument;
              if (!doc) return;
              const observer = new MutationObserver(follow);
              function follow() {
                const link = Array.from(doc.links).find(a => a.textContent.trim() === '普通下载' &&
                  a.protocol === 'https:' && a.hostname.endsWith('.lanzb.com') && a.pathname.startsWith('/file/'));
                if (link) { observer.disconnect(); location.assign(link.href); }
              }
              observer.observe(doc, {childList:true, subtree:true, attributes:true});
              follow();
            })();
        """.trimIndent()
    }

    @android.annotation.SuppressLint("SetJavaScriptEnabled")
    fun open(context: Context, version: String): Response {
        val js = script(version)
        val timeout = UpdateNetwork.TIMEOUT_MS
        val start = System.nanoTime()
        val result = CompletableFuture<String>()
        val main = Handler(Looper.getMainLooper())
        var browser: WebView? = null // accessed only on the main thread
        fun fail() { result.completeExceptionally(IOException("蓝奏云未提供对应安装包")) }
        main.post {
            if (result.isDone) return@post
            try {
                val view = WebView(context.applicationContext)
                browser = view
                view.settings.apply {
                    allowFileAccess = false
                    allowContentAccess = false
                    loadsImagesAutomatically = false
                    javaScriptEnabled = true
                    userAgentString = userAgentString.replaceBefore("AppleWebKit", "Mozilla/5.0 (X11; Linux x86_64) ")
                        .replace(" Mobile", "")
                }
                view.webViewClient = object : WebViewClient() {
                    override fun shouldInterceptRequest(v: WebView, r: WebResourceRequest): WebResourceResponse? {
                        val host = r.url.host.orEmpty()
                        if (r.url.scheme == "https" && (host in resources || host.endsWith(".lanzb.com"))) return null
                        return WebResourceResponse("text/plain", "UTF-8", null)
                    }
                    override fun shouldOverrideUrlLoading(v: WebView, r: WebResourceRequest): Boolean {
                        val url = r.url.toString()
                        if (r.isForMainFrame && isApkLink(url)) { result.complete(url); return true }
                        if (r.url.scheme == "https" && (r.url.host == HOST || r.url.host.orEmpty().endsWith(".lanzb.com"))) return false
                        if (r.isForMainFrame) fail()
                        return true
                    }
                    override fun onPageFinished(v: WebView, url: String) {
                        if (result.isDone) return
                        if (url.startsWith("https://$HOST/")) v.evaluateJavascript(js, null) else fail()
                    }
                    override fun onReceivedError(v: WebView, r: WebResourceRequest, error: WebResourceError) {
                        if (r.isForMainFrame) fail()
                    }
                    override fun onRenderProcessGone(v: WebView, detail: android.webkit.RenderProcessGoneDetail): Boolean {
                        fail()
                        return true
                    }
                }
                view.setDownloadListener { url, _, _, _, _ -> if (isApkLink(url)) result.complete(url) else fail() }
                view.loadUrl(SHARE)
            } catch (e: Exception) { result.completeExceptionally(e) }
        }
        val url = try { result.get(timeout, TimeUnit.MILLISECONDS) } finally {
            result.cancel(false)
            main.post { browser?.destroy() }
        }
        val remaining = timeout - TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start)
        if (remaining <= 0) throw java.net.SocketTimeoutException()
        return UpdateNetwork.open(url, timeoutMs = remaining)
    }
}
