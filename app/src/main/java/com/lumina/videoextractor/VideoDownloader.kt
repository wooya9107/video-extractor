package com.lumina.videoextractor

import android.content.ContentValues
import android.content.Context
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLRequest
import java.io.File
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL

object VideoDownloader {

    fun downloadAndSaveToGallery(
        context: Context,
        rawJob: MediaJob,
        onStatus: (String, Int) -> Unit
    ): String {
        onStatus("최신 영상 주소 확인 중…", 3)
        val job = MediaResolver.resolveJustInTime(rawJob)
        val headers = buildMap {
            if (job.referer.isNotBlank()) put("Referer", job.referer)
            if (job.userAgent.isNotBlank()) put("User-Agent", job.userAgent)
            if (job.cookie.isNotBlank()) put("Cookie", job.cookie)
        }
        MediaResolver.checkManifestDrm(job.url, headers)

        val baseList = mutableListOf(job.url)
        val host = try { URI(job.url).host.orEmpty().lowercase() } catch (_: Exception) { "" }
        if (host == "sooplive.com" || host.endsWith(".sooplive.com")) {
            baseList.add(job.url.replaceFirst("sooplive.com", "sooplive.co.kr", ignoreCase = true))
        }
        baseList.addAll(job.alternatives)
        val candidates = baseList.distinct().take(5)

        val workRoot = File(context.cacheDir, "ve_downloads/${System.currentTimeMillis()}").apply { mkdirs() }
        var lastError: Exception? = null
        var producedFile: File? = null

        for ((index, candidate) in candidates.withIndex()) {
            onStatus("다운로드 중 (${index + 1}/${candidates.size})…", 8)
            val attemptDir = File(workRoot, "try_$index").apply { mkdirs() }
            try {
                val request = YoutubeDLRequest(candidate).apply {
                    addOption("--no-playlist")
                    addOption("--continue")
                    addOption("--retries", "3")
                    addOption("--fragment-retries", "3")
                    addOption("-f", "bestvideo*+bestaudio/best/bestvideo")
                    addOption("-S", "res,fps,ext:mp4:m4a,codec:avc:m4a")
                    addOption("--merge-output-format", "mp4")
                    addOption("-o", File(attemptDir, "video.%(ext)s").absolutePath)
                    if (job.referer.isNotBlank() && job.referer != candidate) addOption("--referer", job.referer)
                    if (job.userAgent.isNotBlank()) addOption("--user-agent", job.userAgent)
                    if (job.cookie.isNotBlank()) addOption("--add-header", "Cookie: ${job.cookie}")
                }
                YoutubeDL.getInstance().execute(request) { progress, eta, _ ->
                    val pct = progress.toInt().coerceIn(0, 95)
                    val etaTxt = if (eta > 0) " · 남은 시간 ${eta}초" else ""
                    onStatus("다운로드 ${pct}%$etaTxt", pct)
                }
                val file = attemptDir.listFiles()
                    ?.filter { it.isFile && it.length() > 0 && !it.name.endsWith(".part") && !it.name.endsWith(".ytdl") }
                    ?.maxByOrNull { it.length() }
                    ?: throw IllegalStateException("영상 파일이 생성되지 않았습니다.")
                producedFile = file
                break
            } catch (e: Exception) {
                val msg = e.message.orEmpty()
                if (msg.contains("DRM", ignoreCase = true) || msg.contains("Widevine", ignoreCase = true)) {
                    throw DrmProtectedException("DRM으로 보호된 영상은 다운로드를 지원하지 않습니다.")
                }
                // 직접 MP4/WebM 파일에서 yt-dlp가 실패하면 HttpURLConnection 직접 다운로드로 폴백
                val directFile = tryDirectDownload(candidate, attemptDir, job, onStatus)
                if (directFile != null) {
                    producedFile = directFile
                    break
                }
                lastError = e
                if (index == candidates.lastIndex) throw e
                onStatus("대체 소스 재시도 중 (${index + 2}/${candidates.size})…", 8)
            }
        }

        val finalFile = producedFile ?: throw (lastError ?: IllegalStateException("다운로드 실패"))
        onStatus("갤러리(Movies/VideoExtractor)에 저장 중…", 97)
        val displayName = sanitizeName(job.title.ifBlank { "video_${System.currentTimeMillis()}" }) + "." + finalFile.extension.ifBlank { "mp4" }
        saveToMediaStore(context, finalFile, displayName)
        workRoot.deleteRecursively()
        onStatus("저장 완료: $displayName", 100)
        return displayName
    }

    private fun tryDirectDownload(
        url: String,
        attemptDir: File,
        job: MediaJob,
        onStatus: (String, Int) -> Unit
    ): File? {
        val extMatch = Regex("""\.(mp4|m4v|webm|mov)(?:[?#]|$)""", RegexOption.IGNORE_CASE).find(url) ?: return null
        val ext = extMatch.groupValues[1].lowercase()
        val dest = File(attemptDir, "video.$ext")
        return try {
            val conn = (URL(url).openConnection() as HttpURLConnection).apply {
                instanceFollowRedirects = true
                connectTimeout = 15_000
                readTimeout = 30_000
                if (job.referer.isNotBlank() && job.referer != url) setRequestProperty("Referer", job.referer)
                if (job.userAgent.isNotBlank()) setRequestProperty("User-Agent", job.userAgent)
                if (job.cookie.isNotBlank()) setRequestProperty("Cookie", job.cookie)
            }
            try {
                if (conn.responseCode !in 200..299) return null
                val ct = conn.contentType.orEmpty().lowercase()
                if (ct.contains("text/html")) return null
                val total = conn.contentLengthLong
                var written = 0L
                conn.inputStream.use { input ->
                    dest.outputStream().use { out ->
                        val buf = ByteArray(65536)
                        while (true) {
                            val n = input.read(buf)
                            if (n <= 0) break
                            out.write(buf, 0, n)
                            written += n
                            if (total > 0) {
                                val pct = ((written * 95) / total).toInt().coerceIn(0, 95)
                                onStatus("직접 다운로드 ${pct}%", pct)
                            }
                        }
                    }
                }
                if (dest.exists() && dest.length() > 0) dest else null
            } finally {
                conn.disconnect()
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun sanitizeName(raw: String): String =
        raw.replace(Regex("""[\\/:*?"<>|\r\n\t]+"""), " ").trim().take(80).ifBlank { "video" }

    private fun saveToMediaStore(context: Context, file: File, displayName: String) {
        val values = ContentValues().apply {
            put(MediaStore.Video.Media.DISPLAY_NAME, displayName)
            put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                put(MediaStore.Video.Media.RELATIVE_PATH, Environment.DIRECTORY_MOVIES + "/VideoExtractor")
                put(MediaStore.Video.Media.IS_PENDING, 1)
            }
        }
        val resolver = context.contentResolver
        val uri = resolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values)
            ?: throw IllegalStateException("갤러리 저장 URI 생성 실패")
        resolver.openOutputStream(uri)?.use { out ->
            file.inputStream().use { input -> input.copyTo(out) }
        } ?: throw IllegalStateException("갤러리 출력 스트림 열기 실패")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            values.clear()
            values.put(MediaStore.Video.Media.IS_PENDING, 0)
            resolver.update(uri, values, null, null)
        }
    }
}
