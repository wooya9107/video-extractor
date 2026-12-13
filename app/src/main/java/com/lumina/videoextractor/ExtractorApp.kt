package com.lumina.videoextractor

import android.app.Application
import com.yausername.ffmpeg.FFmpeg
import com.yausername.youtubedl_android.YoutubeDL
import kotlin.concurrent.thread

class ExtractorApp : Application() {
    override fun onCreate() {
        super.onCreate()
        try {
            YoutubeDL.getInstance().init(this)
            FFmpeg.getInstance().init(this)
            // 백그라운드에서 yt-dlp 최신 추출기로 자동 업데이트 (sooplive.com 등 신규 도메인 대응)
            thread(isDaemon = true) {
                try {
                    YoutubeDL.getInstance().updateYoutubeDL(this, YoutubeDL.UpdateChannel._STABLE)
                } catch (_: Exception) {
                }
            }
        } catch (_: Exception) {
            // Initialized lazily on first download if needed
        }
    }
}
