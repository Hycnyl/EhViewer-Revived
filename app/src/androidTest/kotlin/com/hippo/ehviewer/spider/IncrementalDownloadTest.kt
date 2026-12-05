// Copyright 2026 Hycnyl. SPDX-License-Identifier: GPL-3.0-or-later
package com.hippo.ehviewer.spider

import android.graphics.Bitmap
import android.net.Uri
import android.provider.DocumentsContract
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.ehviewer.core.database.model.DownloadInfo
import com.ehviewer.core.files.exists
import com.ehviewer.core.files.toOkioPath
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
import com.hippo.ehviewer.download.tempDownloadDir
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okio.Path
import okio.Path.Companion.toOkioPath
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import splitties.init.appCtx

@RunWith(AndroidJUnit4::class)
class IncrementalDownloadTest {
    @Before
    fun prepareDownloads() {
        checkNotNull(appCtx.getExternalFilesDir(null)).resolve("download").mkdirs()
    }

    private fun gallery(label: String, pages: Int = 6) = BaseGalleryInfo(System.nanoTime(), "abcdef1234", title = label, pages = pages)

    private fun png(color: Int): ByteArray = ByteArrayOutputStream().use { out ->
        val bitmap = Bitmap.createBitmap(2, 2, Bitmap.Config.ARGB_8888)
        try {
            bitmap.eraseColor(color or 0xff000000.toInt())
            check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, out))
            out.toByteArray()
        } finally {
            bitmap.recycle()
        }
    }

    private suspend fun register(book: BaseGalleryInfo): Path {
        val path = downloadLocation / "${book.gid}-incremental-test"
        check(path.toFile().mkdirs())
        writeComicInfo(book.getComicInfo(), path / COMIC_INFO_FILE)
        assertTrue(DownloadManager.restoreFromDirectory(downloadLocation, book, path.name))
        return path
    }

    @Test
    fun reusesLooseTemporarySparseArchiveAndCacheForBothTargetFormats() = runBlocking(Dispatchers.IO) {
        val previous = Settings.saveAsCbz.value
        val loose = gallery("Loose and incomplete")
        val archive = gallery("Historic sparse CBZ")
        val targets = listOf(gallery("Target loose"), gallery("Target CBZ"))
        val looseDir = register(loose)
        val archiveDir = register(archive)
        val targetDirs = targets.map { register(it) }
        val temporary = checkNotNull(loose.tempDownloadDir).toFile().apply { check(mkdirs()) }
        val files = listOf(png(1), png(2), png(3), png(4))
        val keep = png(77)
        val a = "1111111111"
        val b = "2222222222"
        val c = "3333333333"
        val d = "4444444444"
        val preserved = "5555555555"
        val sparse = archiveDir.toFile().resolve("${archive.gid}.cbz")
        try {
            looseDir.toFile().resolve(perFilename(2, "png")).writeBytes(files[0])
            temporary.resolve(perFilename(5, "png")).writeBytes(files[1])
            // The unusable loose candidate must fall through to the archived candidate.
            looseDir.toFile().resolve(perFilename(3, "png")).writeBytes(byteArrayOf(1, 2))
            assertTrue(
                imageCache.edit(getImageKey(loose.gid, 4)) {
                    metadata.toFile().writeText("png")
                    data.toFile().writeBytes(files[3])
                },
            )
            SpiderInfo(loose.gid, loose.token, 6, mutableMapOf(2 to a, 5 to b, 3 to c, 4 to d)).write(looseDir / SpiderQueen.SPIDER_INFO_FILENAME)
            ZipOutputStream(sparse.outputStream()).use { zip ->
                zip.putNextEntry(ZipEntry(perFilename(4, "png")))
                zip.write(files[2])
                zip.closeEntry()
            }
            val originalZip = sparse.readBytes()
            val records = listOf(loose, archive).map { DownloadManager.getDownloadInfo(it.gid) }
            for ((idx, target) in targets.withIndex()) {
                val asCbz = idx == 1
                Settings.saveAsCbz.value = asCbz
                Settings.saveAsCbz.valueFlow().first { it == asCbz }
                val dir = targetDirs[idx]
                dir.toFile().resolve(perFilename(0, "png")).writeBytes(keep)
                val desired = mutableMapOf(0 to preserved, 1 to c, 2 to a, 3 to d, 4 to b, 5 to a)
                assertTrue(SpiderInfo(target.gid, target.token, 6, desired).saveToCache())
                val request = IncrementalRequest(target, null, false) {
                    listOf(loose, archive).map { GalleryVersionNode(GalleryVersionRef(it.gid, it.token), pages = it.pages) }
                }
                assertTrue(
                    IncrementalDownload.start(request) { gid, token, _, _, _ ->
                        assertEquals(archive.gid, gid)
                        SpiderInfoFetch(SpiderInfo(gid, token, 6, mutableMapOf(4 to c)))
                    },
                )
                IncrementalDownload.awaitCompletion()
                val result = IncrementalDownload.state.value
                assertEquals(IncrementalPhase.Queued, result?.phase)
                assertEquals(5, result?.reused)
                assertEquals(0, result?.remaining)
                withTimeout(25_000) {
                    while (DownloadManager.getDownloadState(target.gid) != DownloadInfo.STATE_FINISH) delay(100)
                }
                SpiderQueen.awaitRetired(target.gid)
                val expected = listOf(keep, files[2], files[0], files[3], files[1], files[0])
                if (asCbz) {
                    ZipFile(dir.toFile().resolve("${target.gid}.cbz")).use { zip ->
                        expected.forEachIndexed { page, bytes ->
                            assertArrayEquals(bytes, zip.getInputStream(zip.getEntry(perFilename(page, "png"))).use { it.readBytes() })
                        }
                    }
                } else {
                    expected.forEachIndexed { page, bytes -> assertArrayEquals(bytes, dir.toFile().resolve(perFilename(page, "png")).readBytes()) }
                }
                assertEquals(desired, readCompatFromPath(dir / SpiderQueen.SPIDER_INFO_FILENAME)?.pTokenMap)
            }
            assertNotNull(readCompatFromPath(archiveDir / SpiderQueen.SPIDER_INFO_FILENAME))
            assertArrayEquals(originalZip, sparse.readBytes())
            assertArrayEquals(files[1], temporary.resolve(perFilename(5, "png")).readBytes())
            assertEquals(records, listOf(loose, archive).map { DownloadManager.getDownloadInfo(it.gid) })
        } finally {
            IncrementalDownload.cancel()
            IncrementalDownload.awaitCompletion()
            for (book in listOf(loose, archive) + targets) {
                DownloadManager.deleteDownload(book.gid, deleteFiles = true)
            }
            imageCache.remove(getImageKey(loose.gid, 4))
            Settings.saveAsCbz.value = previous
        }
    }

    @Test
    fun retains650PhysicalRescuePagesWhileTheServerTotalRemains600() = runBlocking(Dispatchers.IO) {
        val book = gallery("Higher offline bound", 600)
        val dir = register(book)
        val meta = dir / SpiderQueen.SPIDER_INFO_FILENAME
        try {
            SpiderInfo(book.gid, book.token, 600, mutableMapOf(0 to "1111111111")).write(meta)
            val last = png(9)
            dir.toFile().resolve(perFilename(649, "png")).writeBytes(last)
            val reader = SpiderQueen.obtainSpiderQueen(book, SpiderQueen.MODE_READ)
            try {
                reader.awaitReady()
                assertEquals(650, reader.size)
                assertTrue(reader.isOfflinePage(649))
                assertFalse(reader.isOfflinePage(599))
                reader.spiderDen.getImageSource(649, localOnly = true).use { assertArrayEquals(last, it.source.toFile().readBytes()) }
            } finally {
                SpiderQueen.releaseSpiderQueen(reader, SpiderQueen.MODE_READ)
                withTimeout(20_000) { reader.coroutineContext.job.join() }
            }
            assertEquals(600, readCompatFromPath(meta)?.authoritativePages)
            assertEquals(600, readFromCache(book.gid)?.authoritativePages)
        } finally {
            DownloadManager.deleteDownload(book.gid, deleteFiles = true)
        }
    }

    @Test
    fun copiesToSafAndPreservesCommittedDataOnCancellation() {
        val tree = DocumentsContract.buildTreeDocumentUri(SpiderInfoTestProvider.AUTHORITY, "root")
        val root = DocumentsContract.buildDocumentUriUsingTree(tree, "root").toOkioPath()
        val authority = Uri.parse("content://${SpiderInfoTestProvider.AUTHORITY}")
        val resolver = appCtx.contentResolver
        val first = root / "00000001.png"
        val second = root / "00000002.png"
        val bytes = png(55)
        resolver.call(authority, "reset", null, null)
        try {
            bytes.inputStream().use { commitLocalPage(it, first, "png", checkpoint = {}) }
            assertThrows(CancellationException::class.java) {
                bytes.inputStream().use {
                    commitLocalPage(it, second, "png", checkpoint = {}, beforePublish = { throw CancellationException() })
                }
            }
            assertArrayEquals(bytes, first.withRescueInput { it.readBytes() })
            assertFalse(second.exists())
        } finally {
            resolver.call(authority, "reset", null, null)
        }
    }
}
