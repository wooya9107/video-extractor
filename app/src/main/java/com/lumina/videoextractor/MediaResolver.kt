package com.lumina.videoextractor

import android.util.Base64
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL

data class MediaJob(
    val url: String,
    val referer: String = "",
    val userAgent: String = "",
    val cookie: String = "",
    val alternatives: List<String> = emptyList(),
    val resolver: String? = null,
    val title: String = ""
)

class DrmProtectedException(message: String) : RuntimeException(message)

object MediaResolver {
    private const val DEFAULT_UA =
        "Mozilla/5.0 (Linux; Android 14; Mobile) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"

    private val drmHlsRegex = Regex(
        """KEYFORMAT\s*=\s*["'][^"']*(?:widevine|playready|fairplay|streamingkeydelivery|edef8ba9|9a04f079|94ce86fb)[^"']*["']|METHOD\s*=\s*SAMPLE-AES(?:-CTR|-CENC)?\b""",
        RegexOption.IGNORE_CASE
    )
    private val drmMpdRegex = Regex(
        """urn:uuid:(?:edef8ba9-79d6-4ace-a3c8-27dcd51d21ed|9a04f079-9840-4286-ab92-e65be0885f95)|<\s*(?:[a-z0-9_-]+:)?pssh\b|urn:mpeg:dash:mp4protection:2011""",
        RegexOption.IGNORE_CASE
    )
    private val directMediaRegex = Regex(
        """\.(?:m3u8|mpd|mp4|m4v|webm|mov|mkv|ts|m4s)(?:[?#]|$)""",
        RegexOption.IGNORE_CASE
    )
    private val ytdlpNativeHostRegex = Regex(
        """(?:^|\.)(youtube\.com|youtu\.be|sooplive\.co\.kr|sooplive\.com|afreecatv\.com|chzzk\.naver\.com|streamable\.com|vimeo\.com|dailymotion\.com|tiktok\.com|instagram\.com|x\.com|twitter\.com)$""",
        RegexOption.IGNORE_CASE
    )
    private val adUrlRegex = Regex(
        """doubleclick|googlesyndication|adservice|exoclick|juicyads|trafficjunky|popads|popcash|propellerads|adsterra|/ads?/|/preroll/|/vast|/vpaid""",
        RegexOption.IGNORE_CASE
    )

    fun checkManifestDrm(url: String, headers: Map<String, String>) {
        if (!Regex("""\.(m3u8|mpd)(?:[?#]|$)""", RegexOption.IGNORE_CASE).containsMatchIn(url)) return
        try {
            val text = httpGetText(url, headers, maxBytes = 200_000)
            if (drmHlsRegex.containsMatchIn(text)) {
                throw DrmProtectedException("DRM으로 보호된 HLS 영상은 다운로드를 지원하지 않습니다.")
            }
            if (drmMpdRegex.containsMatchIn(text)) {
                throw DrmProtectedException("DRM으로 보호된 DASH 영상은 다운로드를 지원하지 않습니다.")
            }
        } catch (e: DrmProtectedException) {
            throw e
        } catch (_: Exception) {
            // Non-fatal pre-check
        }
    }

    fun resolveJustInTime(job: MediaJob): MediaJob {
        val uri = try { URI(job.url) } catch (_: Exception) { return job }
        val host = (uri.host ?: "").lowercase()
        val path = uri.path ?: ""
        val kind = job.resolver ?: when {
            host == "recordplay.biz" && Regex("""^/e/[a-zA-Z0-9_-]+/?$""").matches(path) -> "recordplay-v1"
            host == "xiaoca.top" && path == "/one/onet.php" -> "phpsite-v1"
            else -> null
        }
        val headers = buildMap {
            if (job.referer.isNotBlank() && job.referer != job.url) put("Referer", job.referer)
            put("User-Agent", job.userAgent.ifBlank { DEFAULT_UA })
            put("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
            put("Accept-Language", "ko-KR,ko;q=0.9,en-US;q=0.8,en;q=0.7")
            if (job.cookie.isNotBlank()) put("Cookie", job.cookie)
        }
        return when (kind) {
            "phpsite-v1" -> {
                val html = httpGetText(job.url, headers)
                val enc = Regex("""\bvar\s+phpsiteEc2\s*=\s*["']([A-Za-z0-9+/=]+)["']""").find(html)?.groupValues?.get(1)
                    ?: throw IllegalStateException("플레이어가 영상 정보를 반환하지 않았습니다.")
                val key = Regex("""\bvar\s+phpsitekey3\s*=\s*["']([A-Za-z0-9_-]+)["']""").find(html)?.groupValues?.get(1)
                    ?: throw IllegalStateException("플레이어 키를 찾지 못했습니다.")
                val data = Base64.decode(enc, Base64.DEFAULT)
                val secret = key.toByteArray(Charsets.US_ASCII)
                val xored = ByteArray(data.size) { i -> (data[i].toInt() xor secret[i % secret.size].toInt()).toByte() }
                val mediaUrl = String(Base64.decode(xored, Base64.DEFAULT), Charsets.UTF_8).trim()
                job.copy(url = mediaUrl, referer = job.url)
            }
            "recordplay-v1" -> {
                val html = httpGetText(job.url, headers)
                val packed = Regex("""\}\('(.*?)',36,\d+,'([^']*)'\.split\('\|'\)""").findAll(html)
                for (block in packed) {
                    val words = block.groupValues[2].split("|")
                    val unpacked = Regex("""\b[0-9a-z]{1,5}\b""").replace(block.groupValues[1]) { m ->
                        val n = m.value.toIntOrNull(36)
                        if (n != null && n < words.size && words[n].isNotEmpty()) words[n] else m.value
                    }
                    val hls = Regex(""""hls4"\s*:\s*"(/stream/[A-Za-z0-9_.,~/-]+/master\.m3u8)"""").find(unpacked)?.groupValues?.get(1)
                    if (hls != null && !hls.split("/").contains("..")) {
                        return job.copy(url = "https://recordplay.biz$hls", referer = job.url)
                    }
                }
                throw IllegalStateException("본문의 전체 화질 목록을 찾지 못했습니다.")
            }
            else -> {
                if (!directMediaRegex.containsMatchIn(job.url) && !ytdlpNativeHostRegex.containsMatchIn(host)) {
                    extractFromHtmlPage(job, headers) ?: job
                } else {
                    job
                }
            }
        }
    }

    /**
     * 일반 웹페이지 HTML에서 표준 HTML5 <video>, <source>(src/data-src/datasrc/data-original),
     * og:video, VideoObject JSON-LD, 1단계 <iframe> 내부 영상 및 임베드 플랫폼 주소를 범용 추적한다.
     */
    private fun extractFromHtmlPage(job: MediaJob, headers: Map<String, String>): MediaJob? {
        return try {
            var (status, contentType, html) = httpGetHtml(job.url, headers)
            // 403/430 봇 차단 시 모바일(m.) 도메인 1회 보조 시도
            if (status in setOf(403, 430)) {
                val parsed = URI(job.url)
                val host = (parsed.host ?: "").lowercase()
                if (host.startsWith("www.")) {
                    val mobileUrl = job.url.replaceFirst("://www.", "://m.", ignoreCase = true)
                    val mRes = httpGetHtml(mobileUrl, headers)
                    if (mRes.first in 200..299) {
                        status = mRes.first
                        contentType = mRes.second
                        html = mRes.third
                    }
                }
            }
            if (status !in 200..299) return null
            if (!contentType.contains("html", ignoreCase = true) && !html.trimStart().startsWith("<")) {
                return null
            }
            val pageTitle = Regex("""<title[^>]*>(.*?)</title>""", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
                .find(html)?.groupValues?.get(1)
                ?.replace(Regex("""\s+"""), " ")
                ?.trim()
                .orEmpty()

            val candidates = LinkedHashSet<String>()
            collectMediaUrls(html, job.url, candidates)

            // 1단계 iframe 추적 (최대 4개, 유튜브/SOOP/아프리카/치지직/스트리머블 임베드 포함)
            if (candidates.isEmpty()) {
                val iframeRegex = Regex("""<iframe[^>]+(?:src|data-src|datasrc|data-original)\s*=\s*["']([^"']+)["']""", RegexOption.IGNORE_CASE)
                val iframes = iframeRegex.findAll(html)
                    .mapNotNull { resolveRelativeUrl(job.url, it.groupValues[1]) }
                    .filter { !adUrlRegex.containsMatchIn(it) }
                    .distinct()
                    .take(4)
                    .toList()
                val iframeHeaders = headers + ("Referer" to job.url)
                for (iframeUrl in iframes) {
                    val ifHost = try { URI(iframeUrl).host.orEmpty().lowercase() } catch (_: Exception) { "" }
                    if (ytdlpNativeHostRegex.containsMatchIn(ifHost)) {
                        candidates.add(iframeUrl)
                        break
                    }
                    try {
                        val (st, _, subHtml) = httpGetHtml(iframeUrl, iframeHeaders, maxBytes = 500_000)
                        if (st in 200..299) {
                            collectMediaUrls(subHtml, iframeUrl, candidates)
                            if (candidates.isNotEmpty()) break
                        }
                    } catch (_: Exception) {
                    }
                }
            }

            if (candidates.isEmpty()) return null
            val sorted = candidates.sortedByDescending { scoreCandidate(it) }
            val best = sorted.first()
            val alts = (sorted.drop(1) + job.alternatives).distinct().take(4)
            job.copy(
                url = best,
                referer = job.referer.ifBlank { job.url },
                alternatives = alts,
                title = job.title.ifBlank { pageTitle }
            )
        } catch (_: Exception) {
            null
        }
    }

    private fun collectMediaUrls(html: String, baseUrl: String, out: MutableSet<String>) {
        // 1. <video> / <source> (src, data-src, datasrc, data-original, data-video-src, data-mp4)
        val tagRegex = Regex(
            """<(?:video|source)\b[^>]*(?:src|data-src|datasrc|data-original|data-video-src|data-mp4)\s*=\s*["']([^"']+)["']""",
            RegexOption.IGNORE_CASE
        )
        for (m in tagRegex.findAll(html)) {
            resolveRelativeUrl(baseUrl, m.groupValues[1])?.let { url ->
                if (!adUrlRegex.containsMatchIn(url)) out.add(url)
            }
        }
        // 2. OpenGraph og:video
        val ogRegex = Regex(
            """<meta[^>]+(?:property|name)\s*=\s*["']og:video(?::url|:secure_url)?["'][^>]+content\s*=\s*["']([^"']+)["']""",
            RegexOption.IGNORE_CASE
        )
        for (m in ogRegex.findAll(html)) {
            resolveRelativeUrl(baseUrl, m.groupValues[1])?.let { url ->
                if (directMediaRegex.containsMatchIn(url) && !adUrlRegex.containsMatchIn(url)) out.add(url)
            }
        }
        // 3. VideoObject JSON-LD contentUrl
        val jsonLdRegex = Regex(""""contentUrl"\s*:\s*"([^"]+)"""")
        for (m in jsonLdRegex.findAll(html)) {
            val raw = m.groupValues[1].replace("\\/", "/")
            resolveRelativeUrl(baseUrl, raw)?.let { url ->
                if (directMediaRegex.containsMatchIn(url) && !adUrlRegex.containsMatchIn(url)) out.add(url)
            }
        }
        // 4. 일반 HTML/JSON 내 직접 미디어 URL(.m3u8, .mp4, .webm, .mpd — JSON 이스케이프 \/ 포함)
        val unescaped = html.replace("\\/", "/")
        val directRegex = Regex(
            """(?:https?:)?//[^\s"'<>\\]+\.(?:m3u8|mpd|mp4|m4v|webm)(?:\?[^\s"'<>\\]*)?""",
            RegexOption.IGNORE_CASE
        )
        for (m in directRegex.findAll(unescaped)) {
            resolveRelativeUrl(baseUrl, m.value)?.let { url ->
                if (!adUrlRegex.containsMatchIn(url)) out.add(url)
            }
        }
    }

    private fun resolveRelativeUrl(baseUrl: String, raw: String): String? {
        val cleaned = raw.trim().replace("&amp;", "&").replace("\\/", "/")
        if (cleaned.isBlank() || cleaned.startsWith("blob:") || cleaned.startsWith("data:") || cleaned.startsWith("javascript:")) {
            return null
        }
        return try {
            val resolved = URI(baseUrl).resolve(cleaned).toString()
            if (resolved.startsWith("http://") || resolved.startsWith("https://")) resolved else null
        } catch (_: Exception) {
            null
        }
    }

    private fun scoreCandidate(url: String): Int {
        val lower = url.lowercase()
        var score = 0
        if (lower.contains(".m3u8")) score += 40
        if (lower.contains("master")) score += 20
        if (lower.contains(".mp4") || lower.contains(".m4v")) score += 30
        if (lower.contains("1080") || lower.contains("2160") || lower.contains("4k")) score += 15
        if (lower.contains("720")) score += 8
        if (lower.contains("preview") || lower.contains("thumb") || lower.contains("teaser")) score -= 40
        return score
    }

    private fun httpGetText(url: String, headers: Map<String, String>, maxBytes: Int = 1_000_000): String {
        return httpGetHtml(url, headers, maxBytes).third
    }

    private fun httpGetHtml(url: String, headers: Map<String, String>, maxBytes: Int = 1_000_000): Triple<Int, String, String> {
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            instanceFollowRedirects = true
            connectTimeout = 15_000
            readTimeout = 20_000
            headers.forEach { (k, v) -> setRequestProperty(k, v) }
        }
        try {
            val code = conn.responseCode
            val contentType = conn.contentType.orEmpty()
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val bytes = stream?.readBytes()?.take(maxBytes)?.toByteArray() ?: ByteArray(0)
            return Triple(code, contentType, String(bytes, Charsets.UTF_8))
        } finally {
            conn.disconnect()
        }
    }
}
