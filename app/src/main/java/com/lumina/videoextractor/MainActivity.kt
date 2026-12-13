package com.lumina.videoextractor

import android.annotation.SuppressLint
import android.content.Intent
import android.os.Bundle
import android.view.View
import android.webkit.CookieManager
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.EditText
import android.widget.ProgressBar
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.util.Collections

class MainActivity : AppCompatActivity() {

    private lateinit var urlInput: EditText
    private lateinit var btnDownload: Button
    private lateinit var btnOpenWeb: Button
    private lateinit var btnScanWeb: Button
    private lateinit var statusText: TextView
    private lateinit var progressBar: ProgressBar
    private lateinit var webView: WebView

    private val sniffedStreams = Collections.synchronizedList(mutableListOf<String>())
    private val streamRegex = Regex("""\.(?:m3u8|mpd|mp4|m4v|webm|mov)(?:[?#]|$)|/(?:master|playlist)\.m3u8""", RegexOption.IGNORE_CASE)
    private val ignoreRegex = Regex("""\.(?:ts|m4s|aac|jpg|jpeg|png|gif|webp|css|js|svg|vtt|srt)(?:[?#]|$)|ad|ads|doubleclick|googlesyndication|goatanalytics|blank\.mp4""", RegexOption.IGNORE_CASE)

    private val detectorJs = """
        (function(){
          var pageURL = location.href, host = location.hostname.toLowerCase();
          var res = { url: pageURL, referer: pageURL, userAgent: navigator.userAgent, title: document.title || '', alternatives: [], resolver: null };
          if (/(?:^|\.)(youtube\.com|youtu\.be|x\.com|twitter\.com)$/.test(host)) return JSON.stringify(res);
          var iframes = Array.from(document.querySelectorAll('iframe[src]'));
          for (var i = 0; i < iframes.length; i++) {
            var s = iframes[i].src || '';
            if (/^https:\/\/recordplay\.biz\/e\/[a-z0-9_-]+/i.test(s)) { res.url = s; res.resolver = 'recordplay-v1'; return JSON.stringify(res); }
            if (/^https:\/\/xiaoca\.top\/one\/onet\.php/i.test(s)) { res.url = s; res.resolver = 'phpsite-v1'; return JSON.stringify(res); }
          }
          var found = [];
          var advert = /(?:ad|ads|doubleclick|googlesyndication|goatanalytics|blank\.mp4)/i;
          Array.from(document.querySelectorAll('video, video source')).forEach(function(el){
            var u = el.currentSrc || el.src || el.getAttribute('data-src') || el.getAttribute('datasrc') || '';
            if (/^https?:/.test(u) && !advert.test(u)) found.push(u);
          });
          try {
            performance.getEntriesByType('resource').forEach(function(r){
              if (/^https?:/.test(r.name) && /\.(m3u8|mpd|mp4)(?:[?#]|$)|playlist\.html/i.test(r.name) && !advert.test(r.name)) found.push(r.name);
            });
          } catch(e){}
          found = Array.from(new Set(found));
          found.sort(function(a,b){
            var wa = /master|playlist/i.test(a) ? 2 : (/\.m3u8/i.test(a) ? 1 : 0);
            var wb = /master|playlist/i.test(b) ? 2 : (/\.m3u8/i.test(b) ? 1 : 0);
            return wb - wa;
          });
          if (found.length) { res.url = found[0]; res.alternatives = found.slice(1, 5); }
          return JSON.stringify(res);
        })();
    """.trimIndent()

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        urlInput = findViewById(R.id.urlInput)
        btnDownload = findViewById(R.id.btnDownload)
        btnOpenWeb = findViewById(R.id.btnOpenWeb)
        btnScanWeb = findViewById(R.id.btnScanWeb)
        statusText = findViewById(R.id.statusText)
        progressBar = findViewById(R.id.progressBar)
        webView = findViewById(R.id.webView)

        webView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            mediaPlaybackRequiresUserGesture = false
        }
        webView.webViewClient = object : WebViewClient() {
            override fun shouldInterceptRequest(view: WebView?, request: WebResourceRequest?): WebResourceResponse? {
                val u = request?.url?.toString().orEmpty()
                if (u.startsWith("http") && streamRegex.containsMatchIn(u) && !ignoreRegex.containsMatchIn(u)) {
                    synchronized(sniffedStreams) {
                        if (!sniffedStreams.contains(u)) {
                            sniffedStreams.add(0, u)
                        }
                    }
                }
                return super.shouldInterceptRequest(view, request)
            }
        }
        webView.webChromeClient = WebChromeClient()

        btnDownload.setOnClickListener {
            val url = extractFirstUrl(urlInput.text.toString())
            if (url == null) {
                statusText.text = "올바른 HTTP/HTTPS 주소를 입력해 주세요."
                return@setOnClickListener
            }
            startDownload(MediaJob(url = url))
        }

        btnOpenWeb.setOnClickListener {
            val url = extractFirstUrl(urlInput.text.toString()) ?: return@setOnClickListener
            synchronized(sniffedStreams) { sniffedStreams.clear() }
            webView.visibility = View.VISIBLE
            btnScanWeb.visibility = View.VISIBLE
            webView.loadUrl(url)
            statusText.text = "웹페이지에서 영상을 재생한 뒤 [페이지 영상 감지 후 다운로드]를 누르세요."
        }

        btnScanWeb.setOnClickListener {
            webView.evaluateJavascript(detectorJs) { raw ->
                try {
                    val unquoted = JSONObject("{\"v\":$raw}").getString("v")
                    val obj = JSONObject(unquoted)
                    val alts = mutableListOf<String>()
                    val arr = obj.optJSONArray("alternatives")
                    if (arr != null) for (i in 0 until arr.length()) alts.add(arr.getString(i))

                    val pageUrl = webView.url ?: ""
                    var targetUrl = obj.getString("url")
                    val sniffedCopy = synchronized(sniffedStreams) { sniffedStreams.toList() }
                        .sortedByDescending { u ->
                            when {
                                u.contains("master", true) || u.contains("playlist", true) -> 3
                                u.contains(".m3u8", true) -> 2
                                else -> 1
                            }
                        }
                    if (targetUrl == pageUrl && sniffedCopy.isNotEmpty()) {
                        targetUrl = sniffedCopy.first()
                        alts.addAll(sniffedCopy.drop(1))
                    } else if (sniffedCopy.isNotEmpty()) {
                        alts.addAll(sniffedCopy)
                    }

                    val cookies = CookieManager.getInstance().getCookie(targetUrl)
                        ?: CookieManager.getInstance().getCookie(pageUrl) ?: ""
                    startDownload(
                        MediaJob(
                            url = targetUrl,
                            referer = obj.optString("referer", pageUrl),
                            userAgent = obj.optString("userAgent", webView.settings.userAgentString),
                            cookie = cookies,
                            alternatives = alts.distinct().filter { it != targetUrl }.take(4),
                            resolver = obj.optString("resolver").takeIf { it.isNotBlank() && it != "null" },
                            title = obj.optString("title", "")
                        )
                    )
                } catch (e: Exception) {
                    statusText.text = "감지 실패: ${e.message}"
                }
            }
        }

        handleShareIntent(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleShareIntent(intent)
    }

    private fun handleShareIntent(intent: Intent?) {
        if (intent?.action == Intent.ACTION_SEND && intent.type == "text/plain") {
            val shared = intent.getStringExtra(Intent.EXTRA_TEXT) ?: return
            val url = extractFirstUrl(shared) ?: return
            urlInput.setText(url)
            statusText.text = "공유된 링크를 받았습니다. [바로 다운로드] 또는 [웹에서 열기]를 누르세요."
        }
    }

    private fun extractFirstUrl(text: String): String? =
        Regex("""https?://[^\s<>]+""").find(text)?.value?.trimEnd('.', ',', ';', '!', '?', ')', ']')

    private fun startDownload(job: MediaJob) {
        btnDownload.isEnabled = false
        btnScanWeb.isEnabled = false
        progressBar.visibility = View.VISIBLE
        progressBar.progress = 0
        lifecycleScope.launch {
            try {
                val savedName = withContext(Dispatchers.IO) {
                    VideoDownloader.downloadAndSaveToGallery(this@MainActivity, job) { msg, pct ->
                        runOnUiThread {
                            statusText.text = msg
                            progressBar.progress = pct
                        }
                    }
                }
                statusText.text = "완료 · 갤러리(Movies/VideoExtractor)에 저장됨: $savedName"
            } catch (e: DrmProtectedException) {
                statusText.text = "다운로드 불가 · ${e.message}"
            } catch (e: Exception) {
                statusText.text = "실패 · ${e.message}"
            } finally {
                btnDownload.isEnabled = true
                btnScanWeb.isEnabled = true
            }
        }
    }
}
