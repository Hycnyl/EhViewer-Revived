// Copyright 2026 Hycnyl. SPDX-License-Identifier: GPL-3.0-or-later
package com.hippo.ehviewer.spider

import android.graphics.Bitmap
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.ehviewer.core.database.model.DownloadInfo
import com.ehviewer.core.files.SystemFileSystem
import com.ehviewer.core.files.write
import com.ehviewer.core.model.BaseGalleryInfo
import com.hippo.ehviewer.Settings
import com.hippo.ehviewer.client.data.GalleryVersionNode
import com.hippo.ehviewer.client.data.GalleryVersionRef
import com.hippo.ehviewer.download.DownloadManager
import com.hippo.ehviewer.download.IncrementalDownload
import com.hippo.ehviewer.download.IncrementalPhase
import com.hippo.ehviewer.download.IncrementalRequest
import com.hippo.ehviewer.download.downloadLocation
import java.io.ByteArrayOutputStream
import java.util.concurrent.CountDownLatch
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okio.Path
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import splitties.init.appCtx

@RunWith(AndroidJUnit4::class)
class IncrementalForceStopProbe {
    private val source = BaseGalleryInfo(55000004391L, "abcdef1234", title = "Persistent source", pages = 2)
    private val target = BaseGalleryInfo(55000004392L, "abcdef1234", title = "Persistent target", pages = 2)

    @Test
    fun stopBetweenStagingAndPublish() = runBlocking<Unit>(Dispatchers.IO) {
        checkNotNull(appCtx.getExternalFilesDir(null)).resolve("download").mkdirs()
        Settings.saveAsCbz.value = false
        Settings.saveAsCbz.valueFlow().first { !it }
        val sourceDir = register(source)
        val targetDir = register(target)
        (sourceDir / perFilename(0, "png")).write { write(image(8)) }
        (sourceDir / perFilename(1, "png")).write { write(image(7)) }
        (targetDir / perFilename(0, "png")).write { write(image(6)) }
        val tokens = mutableMapOf(0 to "1111111111", 1 to "2222222222")
        SpiderInfo(source.gid, source.token, 2, tokens.toMutableMap()).write(sourceDir / SpiderQueen.SPIDER_INFO_FILENAME)
        SpiderInfo(target.gid, target.token, 2, tokens.toMutableMap()).write(targetDir / SpiderQueen.SPIDER_INFO_FILENAME)
        image(7).inputStream().use {
            commitLocalPage(it, targetDir / perFilename(1, "png"), "png", checkpoint = {}, beforePublish = {
                Log.i("IncrementalForceStop", "READY_TO_KILL after writing and verifying staging")
                CountDownLatch(1).await()
            }, downloadPage = true)
        }
        error("The host must stop this process at the publication boundary")
    }

    @Test
    fun retryAfterProcessDeath() = runBlocking<Unit>(Dispatchers.IO) {
        val targetDir = directory(target)
        val unfinished = perFilename(1, "png")
        assertTrue(SystemFileSystem.list(targetDir).any { it.name.startsWith(".$unfinished.") && it.name.endsWith(".tmp") })
        checkNotNull(DownloadManager.getDownloadInfo(target.gid))
        try {
            assertTrue(IncrementalDownload.start(IncrementalRequest(target, null, false) {
                listOf(GalleryVersionNode(GalleryVersionRef(source.gid, source.token), pages = 2))
            }) { _, _, _, _, _ -> error("Persistent pTokens were lost") })
            IncrementalDownload.awaitCompletion()
            assertEquals(IncrementalPhase.Queued, IncrementalDownload.state.value?.phase)
            assertEquals(1, IncrementalDownload.state.value?.reused)
            withTimeout(25_000) {
                while (DownloadManager.getDownloadState(target.gid) != DownloadInfo.STATE_FINISH) delay(50)
            }
            SpiderQueen.awaitRetired(target.gid)
            assertArrayEquals(image(6), (targetDir / perFilename(0, "png")).withRescueInput { it.readBytes() })
            assertArrayEquals(image(7), (targetDir / unfinished).withRescueInput { it.readBytes() })
            assertFalse(SystemFileSystem.list(targetDir).any { it.name.startsWith(".$unfinished.") })
            Log.i("IncrementalForceStop", "PASS force-stop retry preserved the committed page and published the remaining page")
        } finally {
            for (book in listOf(source, target)) DownloadManager.deleteDownload(book.gid, deleteFiles = true)
        }
    }

    private fun directory(book: BaseGalleryInfo) = downloadLocation / "${book.gid}-force-stop"

    private suspend fun register(book: BaseGalleryInfo): Path {
        val dir = directory(book)
        check(dir.toFile().mkdirs())
        writeComicInfo(book.getComicInfo(), dir / COMIC_INFO_FILE)
        check(DownloadManager.restoreFromDirectory(downloadLocation, book, dir.name))
        return dir
    }

    private fun image(color: Int): ByteArray = ByteArrayOutputStream().use { out ->
        val bitmap = Bitmap.createBitmap(2, 2, Bitmap.Config.ARGB_8888)
        try {
            bitmap.eraseColor(0xff000000.toInt() or color)
            check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, out))
            out.toByteArray()
        } finally {
            bitmap.recycle()
        }
    }
}
