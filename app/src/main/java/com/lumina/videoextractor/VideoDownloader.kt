package com.lumina.videoextractor

import android.content.ContentValues
import android.content.Context
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLRequest
import java.io.File
import java.net.URI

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
        // SOOP 도메인(.com -> .co.kr) 구버전 yt-dlp 호환 폴백 추가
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
