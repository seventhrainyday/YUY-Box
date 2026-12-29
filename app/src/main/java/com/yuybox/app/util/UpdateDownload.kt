package com.yuybox.app.util

import android.app.DownloadManager
import android.content.Context
import android.net.Uri
import android.os.Environment
import androidx.annotation.RequiresApi
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.util.UUID

/** Hands a validated release asset to Android; does not start an installer. Requires API 29+. */
internal object UpdateDownload {
    enum class Status { ACTIVE, COMPLETE, FAILED, UNAVAILABLE }

    @RequiresApi(29)
    fun enqueue(context: Context, assetUrl: String, assetName: String): Long {
        val url = assetUrl.toHttpUrlOrNull()
        require(url != null && url.isHttps && url.host == "github.com" && url.pathSegments.last() == assetName)
        require(assetName.matches(Regex("[A-Za-z0-9_.+-]+[.]apk")))
        val manager = checkNotNull(context.getSystemService(DownloadManager::class.java))
        val request = DownloadManager.Request(Uri.parse(url.toString()))
            .setTitle(assetName)
            .setMimeType("application/vnd.android.package-archive")
            .setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
            // Never overwrite an APK from a previous attempt, even if the release uses a generic CI filename.
            .setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, "YUY-Box-${UUID.randomUUID()}-$assetName")
        return manager.enqueue(request).also { check(it >= 0) }
    }

    fun status(context: Context, id: Long): Status = try {
        val manager = checkNotNull(context.getSystemService(DownloadManager::class.java))
        manager.query(DownloadManager.Query().setFilterById(id))?.use { cursor ->
            if (!cursor.moveToFirst()) Status.UNAVAILABLE
            else classifyStatus(cursor.getInt(cursor.getColumnIndexOrThrow(DownloadManager.COLUMN_STATUS)))
        } ?: Status.UNAVAILABLE
    } catch (_: Exception) {
        Status.UNAVAILABLE
    }

    fun classifyStatus(status: Int): Status = when (status) {
        DownloadManager.STATUS_PENDING, DownloadManager.STATUS_RUNNING, DownloadManager.STATUS_PAUSED -> Status.ACTIVE
        DownloadManager.STATUS_SUCCESSFUL -> Status.COMPLETE
        DownloadManager.STATUS_FAILED -> Status.FAILED
        else -> Status.UNAVAILABLE
    }
}
