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
          var res = { url: pageURL, referer: pageURL, userAgent: navigator.userAgent, title: document.title || '', alternatives: [], resolver: null, detected: false };
          if (/(?:^|\.)(youtube\.com|youtu\.be|x\.com|twitter\.com)$/.test(host)) { res.detected = true; return JSON.stringify(res); }
          var advert = /(?:ad|ads|doubleclick|googlesyndication|goatanalytics|blank\.mp4)/i;
          var cleanUrl = function(raw) {
            if (!raw || typeof raw !== 'string') return '';
            var s = raw.trim().replace(/\\\//g, '/');
            if (!s || /^(?:blob:|data:|javascript:|#)/i.test(s)) return '';
            try {
              var u = new URL(s, pageURL).href;
              if (!/^https?:/.test(u) || advert.test(u)) return '';
              return u;
            } catch(e) { return ''; }
          };
          var iframes = Array.from(document.querySelectorAll('iframe'));
          for (var i = 0; i < iframes.length; i++) {
            var s = cleanUrl(iframes[i].getAttribute('src') || iframes[i].getAttribute('data-src') || iframes[i].getAttribute('datasrc'));
            if (!s) continue;
            if (/^https:\/\/recordplay\.biz\/e\/[a-z0-9_-]+/i.test(s)) { res.url = s; res.resolver = 'recordplay-v1'; res.detected = true; return JSON.stringify(res); }
            if (/^https:\/\/xiaoca\.top\/one\/onet\.php/i.test(s)) { res.url = s; res.resolver = 'phpsite-v1'; res.detected = true; return JSON.stringify(res); }
            if (/^https?:\/\/(?:[^\/]+\.)?(?:youtube\.com|youtu\.be|sooplive\.co\.kr|sooplive\.com|afreecatv\.com|chzzk\.naver\.com|streamable\.com|vimeo\.com|dailymotion\.com)\//i.test(s)) {
              res.url = s; res.detected = true; return JSON.stringify(res);
            }
          }
          var found = [];
          var attrs = ['src', 'data-src', 'datasrc', 'data-original', 'data-url', 'data-video-url', 'data-mp4'];
          Array.from(document.querySelectorAll('video, video source, source')).forEach(function(el){
            if (el.tagName === 'SOURCE' && /^audio\//i.test(el.type || '')) return;
            var u = cleanUrl(el.currentSrc);
            if (u) found.push(u);
            for (var k = 0; k < attrs.length; k++) {
              var au = cleanUrl(el.getAttribute(attrs[k]));
              if (au && !/\.(?:jpg|jpeg|png|gif|webp|svg|vtt|srt|mp3|aac)(?:[?#]|$)/i.test(au)) found.push(au);
            }
          });
          try {
            performance.getEntriesByType('resource').forEach(function(r){
              var ru = cleanUrl(r.name);
              if (ru && (/\.(m3u8|mpd|mp4|webm|m4v)(?:[?#]|$)|playlist\.html/i.test(ru))) found.push(ru);
            });
          } catch(e){}
          if (!found.length) {
            try {
              var html = (document.documentElement.innerHTML || '').replace(/\\\//g, '/');
              var matches = html.match(/(?:https?:)?\/\/[^\s"'<>\\]+\.(?:m3u8|mpd|mp4|m4v|webm)(?:\?[^\s"'<>\\]*)?/gi) || [];
              for (var j = 0; j < matches.length && found.length < 8; j++) {
                var mu = cleanUrl(matches[j]);
                if (mu) found.push(mu);
              }
            } catch(e){}
          }
          found = Array.from(new Set(found));
          found.sort(function(a,b){
            var wa = /master|playlist/i.test(a) ? 3 : (/\.m3u8/i.test(a) ? 2 : (/\.mp4/i.test(a) ? 1 : 0));
            var wb = /master|playlist/i.test(b) ? 3 : (/\.m3u8/i.test(b) ? 2 : (/\.mp4/i.test(b) ? 1 : 0));
            return wb - wa;
          });
          if (found.length) { res.url = found[0]; res.alternatives = found.slice(1, 5); res.detected = true; }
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
                    var detected = obj.optBoolean("detected", false)
                    val sniffedCopy = synchronized(sniffedStreams) { sniffedStreams.toList() }
                        .sortedByDescending { u ->
                            when {
                                u.contains("master", true) || u.contains("playlist", true) -> 3
                                u.contains(".m3u8", true) -> 2
                                else -> 1
                            }
                        }
                    if (!detected && sniffedCopy.isNotEmpty()) {
                        targetUrl = sniffedCopy.first()
                        alts.addAll(sniffedCopy.drop(1))
                        detected = true
                    } else if (sniffedCopy.isNotEmpty()) {
                        alts.addAll(sniffedCopy)
                    }

                    if (!detected) {
                        statusText.text = "웹뷰에서 영상을 아직 찾지 못했습니다. 아래 화면에서 영상을 한 번 재생한 뒤 다시 눌러보세요."
                        return@evaluateJavascript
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
