// Copyright 2026 Hycnyl. SPDX-License-Identifier: GPL-3.0-or-later
package com.hippo.ehviewer.spider

import android.graphics.Bitmap
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.provider.DocumentsContract
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.ehviewer.core.database.model.DownloadInfo
import com.ehviewer.core.files.SystemFileSystem
import com.ehviewer.core.files.openFileDescriptor
import com.ehviewer.core.files.toOkioPath
import com.ehviewer.core.files.toUri
import com.ehviewer.core.model.BaseGalleryInfo
import com.hippo.ehviewer.Settings
import com.hippo.ehviewer.client.data.GalleryVersionNode
import com.hippo.ehviewer.client.data.GalleryVersionRef
import com.hippo.ehviewer.download.DownloadManager
import com.hippo.ehviewer.download.IncrementalDownload
import com.hippo.ehviewer.download.IncrementalPhase
import com.hippo.ehviewer.download.IncrementalRequest
import com.hippo.ehviewer.download.downloadLocation
import com.hippo.ehviewer.jni.archiveFdBatch
import java.io.File
import kotlin.random.Random
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okio.Path
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import splitties.init.appCtx

@RunWith(AndroidJUnit4::class)
class IncrementalIoMeasurement {
    @Test
    fun measureNativeCbzReuse() = runBlocking<Unit>(Dispatchers.IO) {
        checkNotNull(appCtx.getExternalFilesDir(null)).resolve("download").mkdirs()
        val previousRoot = downloadLocation
        val previousFormat = Settings.saveAsCbz.value
        val rpc = appCtx.contentResolver
        val authority = Uri.parse("content://${SpiderInfoTestProvider.AUTHORITY}")
        val tree = DocumentsContract.buildTreeDocumentUri(SpiderInfoTestProvider.AUTHORITY, "root")
        val root = DocumentsContract.buildDocumentUriUsingTree(tree, "root").toOkioPath()
        val pages = 320
        val count = InstrumentationRegistry.getArguments().getString("iterations")?.toInt() ?: 1
        val build = InstrumentationRegistry.getArguments().getString("measurementBuild") ?: "baseline"
        val source = BaseGalleryInfo(System.nanoTime(), "abcdef1234", title = "320-page source", pages = pages)
        val files = List(4) { File.createTempFile("reuse-bench-", ".jpg", appCtx.cacheDir) }
        var selectedRoot = false
        try {
            rpc.call(authority, "reset", null, null)
            selectRoot(root)
            selectedRoot = true
            val sourceDir = register(root, source)
            val cbz = sourceDir / "${source.gid}.cbz"
            val pixels = IntArray(800 * 1100)
            val rng = Random(13)
            val bitmap = Bitmap.createBitmap(800, 1100, Bitmap.Config.ARGB_8888)
            try {
                for (image in files) {
                    for (i in pixels.indices) pixels[i] = rng.nextInt() or 0xff000000.toInt()
                    bitmap.setPixels(pixels, 0, 800, 0, 0, 800, 1100)
                    image.outputStream().use { check(bitmap.compress(Bitmap.CompressFormat.JPEG, 88, it)) }
                }
            } finally {
                bitmap.recycle()
            }
            val fds = List(pages) { i -> ParcelFileDescriptor.open(files[i % files.size], ParcelFileDescriptor.MODE_READ_ONLY) }
            val measures = LongArray((pages + 1) * 2)
            try {
                cbz.openFileDescriptor("wt").use { output ->
                    archiveFdBatch(fds.map { it.fd }.toIntArray(), Array(pages) { perFilename(it, "jpg") }, output.fd, pages, measures)
                }
            } finally {
                fds.forEach { it.close() }
            }
            files.forEach { it.delete() }
            val bytes = (0 until pages).sumOf { measures[it * 2] }
            val fingerprints = (0 until pages).associateWith { "%010x".format(it + 1) }.toMutableMap()
            SpiderInfo(source.gid, source.token, pages, fingerprints).write(sourceDir / SpiderQueen.SPIDER_INFO_FILENAME)
            rpc.call(authority, "pipeDocument", DocumentsContract.getDocumentId(cbz.toUri()), null)

            repeat(count) { n ->
                for (packed in listOf(true, false)) {
                    Settings.saveAsCbz.value = packed
                    Settings.saveAsCbz.valueFlow().first { it == packed }
                    val target = BaseGalleryInfo(System.nanoTime(), source.token, title = "Measured output", pages = pages)
                    try {
                        register(root, target)
                        assertTrue(SpiderInfo(target.gid, target.token, pages, fingerprints.toMutableMap()).saveToCache())
                        val request = IncrementalRequest(target, null, false) {
                            listOf(GalleryVersionNode(GalleryVersionRef(source.gid, source.token), pages = pages))
                        }
                        val startedCopying = async(start = CoroutineStart.UNDISPATCHED) {
                            withTimeout(120_000) {
                                IncrementalDownload.state.first { it?.target?.gid == target.gid && it.phase == IncrementalPhase.Copying }
                            }
                            SystemClock.elapsedRealtimeNanos()
                        }
                        rpc.call(authority, "resetStats", null, null)
                        val start = SystemClock.elapsedRealtimeNanos()
                        assertTrue(IncrementalDownload.start(request) { _, _, _, _, _ -> error("Unexpected metadata fetch") })
                        withTimeout(120_000) { IncrementalDownload.awaitCompletion() }
                        val end = SystemClock.elapsedRealtimeNanos()
                        val stats = checkNotNull(rpc.call(authority, "stats", null, null))
                        val result = checkNotNull(IncrementalDownload.state.value)
                        assertEquals(IncrementalPhase.Queued, result.phase)
                        assertEquals(pages, result.reused)
                        assertEquals(0, result.remaining)
                        val mode = if (packed) "private" else "saf"
                        val totalMs = (end - start) / 1_000_000
                        val copyMs = (end - startedCopying.await()) / 1_000_000
                        val queries = stats.getLong("queries")
                        val reads = stats.getLong("reads")
                        val writes = stats.getLong("writes")
                        Log.i("IncrementalIoMeasurement", "MEASURE build=$build target=$mode run=$n pages=$pages bytes=$bytes totalMs=$totalMs copyMs=$copyMs query=$queries read=$reads write=$writes")
                        withTimeout(120_000) {
                            while (DownloadManager.getDownloadState(target.gid) != DownloadInfo.STATE_FINISH) delay(50)
                            SpiderQueen.awaitRetired(target.gid)
                        }
                    } finally {
                        IncrementalDownload.cancel()
                        IncrementalDownload.awaitCompletion()
                        DownloadManager.deleteDownload(target.gid, deleteFiles = true)
                    }
                }
            }
        } finally {
            files.forEach { it.delete() }
            if (selectedRoot) DownloadManager.deleteDownload(source.gid, deleteFiles = true)
            selectRoot(previousRoot)
            Settings.saveAsCbz.value = previousFormat
            rpc.call(authority, "reset", null, null)
        }
    }

    private suspend fun selectRoot(root: Path) {
        downloadLocation = root
        withTimeout(10_000) {
            while (root != downloadLocation) delay(25)
        }
    }

    private suspend fun register(root: Path, gallery: BaseGalleryInfo): Path {
        val dir = root / "${gallery.gid}-benchmark"
        SystemFileSystem.createDirectory(dir, mustCreate = true)
        writeComicInfo(gallery.getComicInfo(), dir / COMIC_INFO_FILE)
        check(DownloadManager.restoreFromDirectory(root, gallery, dir.name))
        return dir
    }
}
