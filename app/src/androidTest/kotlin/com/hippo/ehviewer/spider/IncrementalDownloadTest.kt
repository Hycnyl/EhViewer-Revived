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
import com.hippo.ehviewer.client.data.GalleryVersionChain
import com.hippo.ehviewer.client.data.GalleryVersionLink
import com.hippo.ehviewer.client.data.GalleryVersionNode
import com.hippo.ehviewer.client.data.GalleryVersionRef
import com.hippo.ehviewer.client.getImageKey
import com.hippo.ehviewer.coil.edit
import com.hippo.ehviewer.download.DownloadManager
import com.hippo.ehviewer.download.IncrementalDownload
import com.hippo.ehviewer.download.IncrementalPhase
import com.hippo.ehviewer.download.IncrementalRequest
import com.hippo.ehviewer.download.IncrementalSourceIssue
import com.hippo.ehviewer.download.IncrementalSourceOffer
import com.hippo.ehviewer.download.downloadLocation
import com.hippo.ehviewer.download.tempDownloadDir
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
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

    private fun offer(book: BaseGalleryInfo, confirmedPages: Int? = book.pages.takeIf { it > 0 }) = IncrementalSourceOffer(
        GalleryVersionNode(GalleryVersionRef(book.gid, book.token), pages = confirmedPages),
        checkNotNull(book.title),
        DownloadInfo.STATE_NONE,
    )

    @Test
    fun reusesLooseTemporarySparseArchiveAndCacheForBothTargetFormats() = runBlocking(Dispatchers.IO) {
        val previous = Settings.saveAsCbz.value
        val loose = gallery("Loose and incomplete")
        val archive = gallery("Historic sparse CBZ", pages = 0)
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
            // EhBridge keeps original numbered entries even when ComicInfo contains
            // a historical, smaller count for this sparse archive.
            writeComicInfo(archive.getComicInfo().copy(pageCount = 2), archiveDir / COMIC_INFO_FILE)
            val originalZip = sparse.readBytes()
            val requests = AtomicInteger()
            val records = listOf(loose, archive).map { DownloadManager.getDownloadInfo(it.gid) }
            for ((idx, target) in targets.withIndex()) {
                val asCbz = idx == 1
                Settings.saveAsCbz.value = asCbz
                Settings.saveAsCbz.valueFlow().first { it == asCbz }
                val dir = targetDirs[idx]
                dir.toFile().resolve(perFilename(0, "png")).writeBytes(keep)
                val desired = mutableMapOf(0 to preserved, 1 to c, 2 to a, 3 to d, 4 to b, 5 to a)
                assertTrue(SpiderInfo(target.gid, target.token, 6, desired).saveToCache())
                val request = IncrementalRequest(target, null, listOf(offer(loose), offer(archive)))
                assertTrue(
                    IncrementalDownload.start(request) { gid, token, knownPages, _, _ ->
                        assertEquals(archive.gid, gid)
                        assertEquals(0, knownPages)
                        requests.incrementAndGet()
                        SpiderInfoFetch(SpiderInfo(gid, token, 6, mutableMapOf(4 to c)))
                    },
                )
                IncrementalDownload.awaitCompletion()
                val result = checkNotNull(IncrementalDownload.state.value)
                assertEquals(IncrementalPhase.Queued, result.phase)
                assertEquals(6, result.total)
                assertEquals(1, result.existing)
                assertEquals(5, result.planned)
                assertEquals(5, result.reused)
                assertEquals(1, result.sources.getValue(archive.gid).reused)
                assertTrue(IncrementalSourceIssue.ReadFailed in result.sources.getValue(loose.gid).issues)
                assertEquals(0, result.remaining)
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
            assertEquals(1, requests.get())
            assertEquals(6, readCompatFromPath(archiveDir / SpiderQueen.SPIDER_INFO_FILENAME)?.authoritativePages)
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
    fun reacquiresCompletedArchiveAndKeepsItsUpdatedLocalFingerprint() = runBlocking(Dispatchers.IO) {
        val previous = Settings.saveAsCbz.value
        val source = gallery("Archiving source", 1)
        val target = gallery("Reordered target", 1)
        val sourceDir = register(source)
        val targetDir = register(target)
        val sourceImage = png(63)
        val localToken = "1111111111"
        val oldCloudToken = "2222222222"
        try {
            Settings.saveAsCbz.value = true
            Settings.saveAsCbz.valueFlow().first { it }
            sourceDir.toFile().resolve(perFilename(0, "png")).writeBytes(sourceImage)
            SpiderInfo(target.gid, target.token, 1, mutableMapOf(0 to localToken)).write(targetDir / SpiderQueen.SPIDER_INFO_FILENAME)
            assertTrue(
                IncrementalDownload.start(IncrementalRequest(target, null, listOf(offer(source)))) { gid, token, _, _, _ ->
                    assertEquals(source.gid, gid)
                    SpiderInfo(gid, token, 1, mutableMapOf(0 to localToken)).write(sourceDir / SpiderQueen.SPIDER_INFO_FILENAME)
                    DownloadManager.startRangeDownload(longArrayOf(source.gid, target.gid))
                    assertEquals(DownloadInfo.STATE_NONE, DownloadManager.getDownloadState(target.gid))
                    withTimeout(25_000) {
                        while (DownloadManager.getDownloadState(source.gid) != DownloadInfo.STATE_FINISH) delay(100)
                    }
                    SpiderQueen.awaitRetired(source.gid)
                    assertTrue((sourceDir / "${source.gid}.cbz").exists())
                    SpiderInfoFetch(SpiderInfo(gid, token, 1, mutableMapOf(0 to oldCloudToken)))
                },
            )
            withTimeout(30_000) { IncrementalDownload.awaitCompletion() }
            val result = IncrementalDownload.state.value
            assertEquals(IncrementalPhase.Queued, result?.phase)
            assertEquals(1, result?.reused)
            assertEquals(0, result?.remaining)
            assertEquals(localToken, readCompatFromPath(sourceDir / SpiderQueen.SPIDER_INFO_FILENAME)?.pTokenMap?.get(0))
            withTimeout(25_000) {
                while (DownloadManager.getDownloadState(target.gid) != DownloadInfo.STATE_FINISH) delay(100)
            }
            SpiderQueen.awaitRetired(target.gid)
            for ((book, dir) in listOf(source to sourceDir, target to targetDir)) {
                ZipFile(dir.toFile().resolve("${book.gid}.cbz")).use { zip ->
                    assertArrayEquals(sourceImage, zip.getInputStream(zip.getEntry(perFilename(0, "png"))).use { it.readBytes() })
                }
            }
        } finally {
            IncrementalDownload.cancel()
            IncrementalDownload.awaitCompletion()
            DownloadManager.deleteDownload(source.gid, deleteFiles = true)
            DownloadManager.deleteDownload(target.gid, deleteFiles = true)
            Settings.saveAsCbz.value = previous
        }
    }

    @Test
    fun analysisWithoutSourcesWaitsForConfirmationAndQueuesExistingPages() = runBlocking(Dispatchers.IO) {
        val target = gallery("Locally complete", 1)
        val dir = register(target)
        val ref = GalleryVersionRef(target.gid, target.token)
        val node = GalleryVersionNode(ref, pages = 1)
        val image = png(101)
        try {
            dir.toFile().resolve(perFilename(0, "png")).writeBytes(image)
            assertTrue(
                IncrementalDownload.analyze(target) {
                    GalleryVersionChain(ref.gid, GalleryVersionLink.to(ref), GalleryVersionLink.None, GalleryVersionLink.to(ref), mapOf(ref.gid to node), listOf(ref.gid), false)
                },
            )
            val preview = withTimeout(10_000) {
                IncrementalDownload.state.first { it?.isTarget(ref) == true && it.phase == IncrementalPhase.Confirming }
            }
            assertTrue(checkNotNull(preview).sources.isEmpty())
            assertEquals(DownloadInfo.STATE_NONE, DownloadManager.getDownloadState(target.gid))
            assertTrue(IncrementalDownload.confirm(ref, label = null, authorized = emptySet(), reuseSources = false))
            withTimeout(15_000) { IncrementalDownload.awaitCompletion() }
            val result = IncrementalDownload.state.value
            assertEquals(IncrementalPhase.Queued, result?.phase)
            assertEquals(1, result?.existing)
            assertEquals(0, result?.planned)
            assertEquals(0, result?.reused)
            assertEquals(0, result?.remaining)
            withTimeout(25_000) {
                while (DownloadManager.getDownloadState(target.gid) != DownloadInfo.STATE_FINISH) delay(100)
            }
            SpiderQueen.awaitRetired(target.gid)
        } finally {
            IncrementalDownload.cancel()
            IncrementalDownload.awaitCompletion()
            DownloadManager.deleteDownload(target.gid, deleteFiles = true)
        }
    }

    @Test
    fun zeroResolvedMatchesStillQueuesAndLeavesNewlyBusySourceAlone() = runBlocking(Dispatchers.IO) {
        val source = gallery("Source now queued", 1)
        val other = gallery("Source with no matching fingerprint", 1)
        val target = gallery("Needs remaining data", 2)
        val sourceDir = register(source)
        val otherDir = register(other)
        val targetDir = register(target)
        val localImage = png(80)
        val lateSource = checkNotNull(DownloadManager.getDownloadInfo(source.gid))
        try {
            sourceDir.toFile().resolve(perFilename(0, "png")).writeBytes(png(66))
            otherDir.toFile().resolve(perFilename(0, "png")).writeBytes(png(67))
            targetDir.toFile().resolve(perFilename(0, "png")).writeBytes(localImage)
            SpiderInfo(other.gid, other.token, 1, mutableMapOf(0 to "1111111111")).write(otherDir / SpiderQueen.SPIDER_INFO_FILENAME)
            SpiderInfo(target.gid, target.token, 2, mutableMapOf(0 to "2222222222", 1 to "3333333333")).write(targetDir / SpiderQueen.SPIDER_INFO_FILENAME)
            val first = offer(source).node.copy(parent = GalleryVersionLink.None, parentVerified = true)
            val middle = offer(other).node.copy(parent = GalleryVersionLink.to(first.ref), parentVerified = true)
            val last = offer(target).node.copy(parent = GalleryVersionLink.to(middle.ref), parentVerified = true)
            val nodes = listOf(first, middle, last).associateBy { it.ref.gid }
            assertTrue(
                IncrementalDownload.analyze(target) {
                    GalleryVersionChain(last.ref.gid, GalleryVersionLink.to(first.ref), last.parent, GalleryVersionLink.to(last.ref), nodes, nodes.keys.toList(), true)
                },
            )
            val preview = withTimeout(10_000) {
                checkNotNull(IncrementalDownload.state.first { it?.isTarget(last.ref) == true && it.phase == IncrementalPhase.Confirming })
            }
            assertEquals(setOf(source.gid, other.gid), preview.sources.keys)
            assertEquals(checkNotNull(source.title), preview.sources.getValue(source.gid).offer.title)
            assertEquals(DownloadInfo.STATE_NONE, preview.sources.getValue(source.gid).offer.downloadState)
            lateSource.state = DownloadInfo.STATE_WAIT
            assertTrue(IncrementalDownload.confirm(last.ref, label = null, authorized = setOf(first.ref), reuseSources = true))
            withTimeout(15_000) { IncrementalDownload.awaitCompletion() }
            val result = checkNotNull(IncrementalDownload.state.value)
            assertEquals(IncrementalPhase.Queued, result.phase)
            assertEquals(0, result.reused)
            assertEquals(1, result.existing)
            assertEquals(1, result.remaining)
            assertEquals(setOf(IncrementalSourceIssue.Busy), result.sources.getValue(source.gid).issues)
            assertFalse(result.sources.getValue(source.gid).paused)
            assertEquals(setOf(IncrementalSourceIssue.NoMatch), result.sources.getValue(other.gid).issues)
            assertArrayEquals(localImage, targetDir.toFile().resolve(perFilename(0, "png")).readBytes())
        } finally {
            lateSource.state = DownloadInfo.STATE_NONE
            IncrementalDownload.cancel()
            IncrementalDownload.awaitCompletion()
            for (book in listOf(target, source, other)) DownloadManager.deleteDownload(book.gid, deleteFiles = true)
        }
    }

    @Test
    fun partialReuseQueuesMissingPagesAndCountsEachTargetPageOnce() = runBlocking(Dispatchers.IO) {
        val previous = Settings.saveAsCbz.value
        val source = gallery("Partial match", 1)
        val target = gallery("Partial target", 3)
        val sourceDir = register(source)
        val targetDir = register(target)
        val stored = png(90)
        val reused = png(91)
        val same = "1111111111"
        try {
            Settings.saveAsCbz.value = false
            Settings.saveAsCbz.valueFlow().first { !it }
            sourceDir.toFile().resolve(perFilename(0, "png")).writeBytes(reused)
            targetDir.toFile().resolve(perFilename(0, "png")).writeBytes(stored)
            SpiderInfo(source.gid, source.token, 1, mutableMapOf(0 to same)).write(sourceDir / SpiderQueen.SPIDER_INFO_FILENAME)
            SpiderInfo(target.gid, target.token, 3, mutableMapOf(0 to same, 1 to same, 2 to "2222222222")).write(targetDir / SpiderQueen.SPIDER_INFO_FILENAME)
            assertTrue(
                IncrementalDownload.start(IncrementalRequest(target, null, listOf(offer(source)))) { _, _, _, _, _ ->
                    error("Both books already have their required fingerprints")
                },
            )
            withTimeout(15_000) { IncrementalDownload.awaitCompletion() }
            val result = checkNotNull(IncrementalDownload.state.value)
            assertEquals(IncrementalPhase.Queued, result.phase)
            assertEquals(1, result.existing)
            assertEquals(1, result.planned)
            assertEquals(1, result.reused)
            assertEquals(1, result.remaining)
            assertArrayEquals(stored, targetDir.toFile().resolve(perFilename(0, "png")).readBytes())
            assertArrayEquals(reused, targetDir.toFile().resolve(perFilename(1, "png")).readBytes())
        } finally {
            IncrementalDownload.cancelAndAwait()
            DownloadManager.deleteDownload(target.gid, deleteFiles = true)
            DownloadManager.deleteDownload(source.gid, deleteFiles = true)
            Settings.saveAsCbz.value = previous
        }
    }

    @Test
    fun changingLocationWaitsForPreparationAndKeepsPublishedData() = runBlocking(Dispatchers.IO) {
        val source = gallery("Local source", 1)
        val target = gallery("Target with data", 2)
        val targetDir = register(target)
        val image = png(85)
        val waiting = CompletableDeferred<Unit>()
        try {
            targetDir.toFile().resolve(perFilename(0, "png")).writeBytes(image)
            assertTrue(
                IncrementalDownload.start(IncrementalRequest(target, null, listOf(offer(source)))) { _, _, _, _, _ ->
                    waiting.complete(Unit)
                    awaitCancellation()
                },
            )
            withTimeout(10_000) { waiting.await() }
            DownloadManager.startDownload(target, null)
            assertEquals(DownloadInfo.STATE_NONE, DownloadManager.getDownloadState(target.gid))
            withTimeout(10_000) {
                IncrementalDownload.withDownloadLocationChange {
                    assertEquals(IncrementalPhase.Cancelled, IncrementalDownload.state.value?.phase)
                    assertEquals(DownloadInfo.STATE_NONE, DownloadManager.getDownloadState(target.gid))
                    assertArrayEquals(image, targetDir.toFile().resolve(perFilename(0, "png")).readBytes())
                }
            }
        } finally {
            IncrementalDownload.cancel()
            IncrementalDownload.awaitCompletion()
            DownloadManager.deleteDownload(target.gid, deleteFiles = true)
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
