// Copyright 2026 Hycnyl. SPDX-License-Identifier: GPL-3.0-or-later
package com.hippo.ehviewer.spider

import android.graphics.Bitmap
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.ehviewer.core.files.exists
import com.ehviewer.core.files.write
import com.ehviewer.core.model.BaseGalleryInfo
import com.hippo.ehviewer.EhApplication.Companion.imageCache
import com.hippo.ehviewer.Settings
import com.hippo.ehviewer.client.data.GalleryVersionNode
import com.hippo.ehviewer.client.data.GalleryVersionRef
import com.hippo.ehviewer.client.getImageKey
import com.hippo.ehviewer.coil.edit
import com.hippo.ehviewer.download.DownloadManager
import com.hippo.ehviewer.download.IncrementalDownload
import com.hippo.ehviewer.download.IncrementalPhase
import com.hippo.ehviewer.download.IncrementalRequest
import com.hippo.ehviewer.download.downloadLocation
import java.io.ByteArrayOutputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import okio.Path
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import splitties.init.appCtx

@RunWith(AndroidJUnit4::class)
class LegacyInterruptedCopyProbe {
    @Test
    fun existingGuardBlocksBothIncrementalAndNormalRetry() = runBlocking<Unit>(Dispatchers.IO) {
        checkNotNull(appCtx.getExternalFilesDir(null)).resolve("download").mkdirs()
        val root = downloadLocation
        val first = BaseGalleryInfo(System.nanoTime(), "abcdef1234", title = "Legacy source", pages = 1)
        val retry = BaseGalleryInfo(System.nanoTime(), first.token, title = "Legacy blocked", pages = 1)
        val previous = Settings.saveAsCbz.value
        val src = register(root, first)
        val dest = register(root, retry)
        val pageName = perFilename(0, "png")
        val file = dest / pageName
        val marker = dest / rescueMarkerName(pageName)
        val key = getImageKey(retry.gid, 0)
        try {
            Settings.saveAsCbz.value = false
            Settings.saveAsCbz.valueFlow().first { !it }
            val image = ByteArrayOutputStream().use { out ->
                val bitmap = Bitmap.createBitmap(2, 2, Bitmap.Config.ARGB_8888)
                try {
                    check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, out))
                    out.toByteArray()
                } finally {
                    bitmap.recycle()
                }
            }
            val tokens = mutableMapOf(0 to "1111111111")
            SpiderInfo(first.gid, first.token, 1, tokens.toMutableMap()).write(src / SpiderQueen.SPIDER_INFO_FILENAME)
            SpiderInfo(retry.gid, retry.token, 1, tokens.toMutableMap()).write(dest / SpiderQueen.SPIDER_INFO_FILENAME)
            (src / pageName).write { write(image) }
            file.write { write(byteArrayOf(1, 2)) }
            marker.write { write(pageName.encodeToByteArray()) }
            assertTrue(IncrementalDownload.start(IncrementalRequest(retry, null, false) {
                listOf(GalleryVersionNode(GalleryVersionRef(first.gid, first.token), pages = 1))
            }) { _, _, _, _, _ -> error("Unexpected metadata fetch") })
            IncrementalDownload.awaitCompletion()
            assertEquals(IncrementalPhase.NoMatch, IncrementalDownload.state.value?.phase)
            assertTrue(imageCache.edit(key) {
                data.toFile().writeBytes(image)
                metadata.toFile().writeText("png")
            })
            val den = SpiderDen(retry, dest)
            den.setMode(SpiderQueen.MODE_DOWNLOAD)
            assertFalse(0 in den)
            assertTrue(marker.exists())
            Log.i("LegacyInterruptedCopy", "REPRO incremental=NoMatch ordinary_cache_retry=false guard_remains=true")
        } finally {
            imageCache.remove(key)
            for (book in listOf(first, retry)) DownloadManager.deleteDownload(book.gid, deleteFiles = true)
            Settings.saveAsCbz.value = previous
        }
    }

    private suspend fun register(root: Path, book: BaseGalleryInfo): Path {
        val dir = root / "${book.gid}-legacy-retry"
        check(dir.toFile().mkdirs())
        writeComicInfo(book.getComicInfo(), dir / COMIC_INFO_FILE)
        check(DownloadManager.restoreFromDirectory(root, book, dir.name))
        return dir
    }
}
