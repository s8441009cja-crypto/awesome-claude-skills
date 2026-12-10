package com.example.ytdownloader

import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import android.os.Build

class App : Application() {
    override fun onCreate() {
        super.onCreate()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID, getString(R.string.channel_name), NotificationManager.IMPORTANCE_LOW
            )
            getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        }
        // 在背景先把 yt-dlp / Python / FFmpeg 解壓好，第一次下載就不用等
        Thread { Downloader.ensureInit(this) }.start()
    }

    companion object {
        const val CHANNEL_ID = "downloads"
    }
}
