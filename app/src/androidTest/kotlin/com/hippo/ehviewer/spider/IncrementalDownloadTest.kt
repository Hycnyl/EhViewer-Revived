// Copyright 2026 Hycnyl. SPDX-License-Identifier: GPL-3.0-or-later
package com.hippo.ehviewer.spider

import android.graphics.Bitmap
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.ehviewer.core.database.model.DownloadInfo
import com.ehviewer.core.files.SystemFileSystem
import com.ehviewer.core.files.exists
import com.ehviewer.core.files.openFileDescriptor
import com.ehviewer.core.files.toOkioPath
import com.ehviewer.core.files.toUri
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
import com.hippo.ehviewer.jni.archiveFdBatch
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
        SystemFileSystem.createDirectory(path, mustCreate = true)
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
    fun reusesNativeCbzOnlySourceOnDisk() = runBlocking(Dispatchers.IO) {
        verifyNativeCbzReuse(pipeSource = false)
    }

    @Test
    fun reusesNativeCbzOnlySourceThroughSafPipe() = runBlocking(Dispatchers.IO) {
        verifyNativeCbzReuse(pipeSource = true)
    }

    private suspend fun verifyNativeCbzReuse(pipeSource: Boolean) {
        val previousLocation = downloadLocation
        val previousFormat = Settings.saveAsCbz.value
        val resolver = appCtx.contentResolver
        val authority = Uri.parse("content://${SpiderInfoTestProvider.AUTHORITY}")
        val book = gallery("Native CBZ with sparse original page numbers")
        val targets = listOf(gallery("Loose output", 3), gallery("CBZ output", 3))
        val red = png(0xff3300)
        val blue = png(0x0033ff)
        val a = "1111111111"
        val b = "2222222222"
        try {
            if (pipeSource) {
                resolver.call(authority, "reset", null, null)
                val tree = DocumentsContract.buildTreeDocumentUri(SpiderInfoTestProvider.AUTHORITY, "root")
                val safRoot = DocumentsContract.buildDocumentUriUsingTree(tree, "root").toOkioPath()
                selectDownloadRoot(safRoot)
                assertFalse(downloadLocation.isAbsolute)
            }
            val sourceDir = register(book)
            val archive = sourceDir / "${book.gid}.cbz"
            writeNativeCbz(archive, perFilename(1, "png") to red, perFilename(4, "png") to blue)
            SpiderInfo(book.gid, book.token, book.pages, mutableMapOf(1 to a, 4 to b)).write(sourceDir / SpiderQueen.SPIDER_INFO_FILENAME)
            val original = archive.withRescueInput { it.readBytes() }
            assertEquals(8, original[6].toInt() and 8) // Data descriptor
            assertEquals(0, original[8].toInt()) // STORED
            assertEquals(setOf(archive.name, COMIC_INFO_FILE, SpiderQueen.SPIDER_INFO_FILENAME), SystemFileSystem.list(sourceDir).map { it.name }.toSet())
            assertFalse(checkNotNull(book.tempDownloadDir).exists())
            for (page in 0 until book.pages) {
                imageCache.remove(getImageKey(book.gid, page))
                assertFalse(hasIncrementalCachedPage(book.gid, page))
            }
            if (pipeSource) {
                resolver.call(authority, "pipeDocument", DocumentsContract.getDocumentId(archive.toUri()), null)
                archive.openFileDescriptor("r").use { assertEquals(-1L, it.statSize) }
            }

            for ((index, target) in targets.withIndex()) {
                val asCbz = index == 1
                Settings.saveAsCbz.value = asCbz
                Settings.saveAsCbz.valueFlow().first { it == asCbz }
                val dir = register(target)
                val tokens = mutableMapOf(0 to b, 1 to a, 2 to a)
                assertTrue(SpiderInfo(target.gid, target.token, target.pages, tokens).saveToCache())
                val request = IncrementalRequest(target, null, false) {
                    listOf(GalleryVersionNode(GalleryVersionRef(book.gid, book.token), pages = book.pages))
                }
                assertTrue(IncrementalDownload.start(request) { _, _, _, _, _ -> throw AssertionError("The fixture already has all available pTokens") })
                IncrementalDownload.awaitCompletion()
                val state = IncrementalDownload.state.value
                assertEquals(IncrementalPhase.Queued, state?.phase)
                assertEquals(3, state?.reused)
                assertEquals(0, state?.remaining)

                // With network disabled, download can finish only by skipping the copied pages.
                withTimeout(25_000) {
                    while (DownloadManager.getDownloadState(target.gid) != DownloadInfo.STATE_FINISH) delay(100)
                }
                SpiderQueen.awaitRetired(target.gid)
                val expected = listOf(blue, red, red)
                if (asCbz) {
                    verifyNativeTargetCbz(dir / "${target.gid}.cbz", expected)
                } else {
                    expected.forEachIndexed { page, bytes ->
                        assertArrayEquals(bytes, (dir / perFilename(page, "png")).withRescueInput { it.readBytes() })
                    }
                }
                assertEquals(tokens, readCompatFromPath(dir / SpiderQueen.SPIDER_INFO_FILENAME)?.pTokenMap)
                assertArrayEquals(original, archive.withRescueInput { it.readBytes() })
            }
        } finally {
            IncrementalDownload.cancel()
            IncrementalDownload.awaitCompletion()
            for (gallery in listOf(book) + targets) {
                DownloadManager.deleteDownload(gallery.gid, deleteFiles = true)
            }
            Settings.saveAsCbz.value = previousFormat
            if (pipeSource) {
                selectDownloadRoot(previousLocation)
                resolver.call(authority, "reset", null, null)
            }
        }
    }

    private suspend fun selectDownloadRoot(root: Path) {
        downloadLocation = root
        withTimeout(10_000) {
            while (downloadLocation != root) delay(25)
        }
    }

    private fun writeNativeCbz(archive: Path, vararg pages: Pair<String, ByteArray>) {
        val sources = pages.map { (_, bytes) ->
            File.createTempFile("native-cbz-source-", ".png", appCtx.cacheDir).apply { writeBytes(bytes) }
        }
        try {
            val descriptors = sources.map { ParcelFileDescriptor.open(it, ParcelFileDescriptor.MODE_READ_ONLY) }
            try {
                archive.openFileDescriptor("wt").use { output ->
                    archiveFdBatch(
                        descriptors.map { it.fd }.toIntArray(),
                        pages.map { it.first }.toTypedArray(),
                        output.fd,
                        pages.size,
                        LongArray((pages.size + 1) * 2),
                    )
                }
            } finally {
                descriptors.forEach { it.close() }
            }
        } finally {
            sources.forEach { it.delete() }
        }
    }

    private fun verifyNativeTargetCbz(archive: Path, expected: List<ByteArray>) {
        // Validate the reader output independently with Java ZipFile against a tiny fixture.
        val local = File.createTempFile("native-cbz-target-", ".cbz", appCtx.cacheDir)
        try {
            archive.withRescueInput { input -> local.outputStream().use { input.copyTo(it) } }
            ZipFile(local).use { zip ->
                expected.forEachIndexed { page, bytes ->
                    val entry = requireNotNull(zip.getEntry(perFilename(page, "png")))
                    assertArrayEquals(bytes, zip.getInputStream(entry).use { it.readBytes() })
                }
            }
        } finally {
            local.delete()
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
