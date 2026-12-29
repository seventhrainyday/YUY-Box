package com.yuybox.app.util

import android.app.DownloadManager
import org.junit.Assert.assertEquals
import org.junit.Test

class UpdateDownloadTest {
    @Test
    fun statusDoesNotReportSuccessForFailedPausedOrUnrecognizedDownload() {
        assertEquals(UpdateDownload.Status.ACTIVE, UpdateDownload.classifyStatus(DownloadManager.STATUS_PAUSED))
        assertEquals(UpdateDownload.Status.COMPLETE, UpdateDownload.classifyStatus(DownloadManager.STATUS_SUCCESSFUL))
        assertEquals(UpdateDownload.Status.FAILED, UpdateDownload.classifyStatus(DownloadManager.STATUS_FAILED))
        assertEquals(UpdateDownload.Status.UNAVAILABLE, UpdateDownload.classifyStatus(-1))
    }
}
