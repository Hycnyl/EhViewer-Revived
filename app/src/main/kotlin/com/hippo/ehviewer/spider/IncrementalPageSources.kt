// Copyright 2026 Hycnyl. SPDX-License-Identifier: GPL-3.0-or-later
package com.hippo.ehviewer.spider

import com.ehviewer.core.files.SystemFileSystem
import com.ehviewer.core.files.exists
import com.ehviewer.core.files.metadataOrNull
import com.ehviewer.core.files.openFileDescriptor
import com.ehviewer.core.util.logcat
import com.hippo.ehviewer.EhApplication.Companion.imageCache
import com.hippo.ehviewer.client.getImageKey
import com.hippo.ehviewer.coil.read
import java.io.File
import java.io.InputStream
import java.util.zip.ZipFile
import java.util.zip.ZipInputStream
import kotlinx.coroutines.CancellationException
import okio.Path
import splitties.init.appCtx

internal enum class IncrementalStorage { Loose, Temporary, Archive, Cache }

internal data class IncrementalPage(
    val page: RescuePageName,
    val storage: IncrementalStorage,
    val path: Path? = null,
    val archiveName: String? = null,
)

internal data class IndexedDownloadPages(
    val gid: Long,
    val pages: List<IncrementalPage>,
    val archive: Path?,
    val archiveStamp: Pair<Long, Long>? = null,
    val archiveReadFailed: Boolean = false,
) {
    val observedPageCount = (pages.maxOfOrNull { it.page.index } ?: -1) + 1

    fun needsTokens(info: SpiderInfo?, confirmedPages: Int, cacheRange: Int, checkpoint: () -> Unit): Boolean {
        val limit = confirmedPages.takeIf { it > 0 } ?: MAX_RESCUE_PAGES
        val recorded = info?.authoritativePages ?: 0
        val confirmRange = if (confirmedPages > 0) recorded != confirmedPages else recorded == 0 || observedPageCount > recorded
        fun needsPage(index: Int) = confirmRange || info?.pTokenMap?.get(index)?.isGalleryPageToken() != true
        if (pages.any { image ->
                checkpoint()
                image.page.index < limit && needsPage(image.page.index) && (image.path == null || hasIncrementalLoosePage(image))
            }
        ) {
            return true
        }
        return (0 until minOf(limit, cacheRange)).any { index ->
            checkpoint()
            needsPage(index) && hasIncrementalCachedPage(gid, index)
        }
    }
}

internal fun indexDownloadPages(
    gid: Long,
    directory: Path?,
    temporary: Path?,
    archive: Path?,
    checkpoint: () -> Unit,
    previous: IndexedDownloadPages? = null,
): IndexedDownloadPages {
    val stamp = archive?.metadataOrNull()?.run {
        val length = size ?: return@run null
        val modified = lastModifiedAtMillis?.takeIf { it > 0 } ?: return@run null
        length to modified
    }
    val indexed = previous != null && stamp != null && stamp == previous.archiveStamp && previous.archive == archive && !previous.archiveReadFailed
    var archiveReadFailed = false
    val pages = buildList {
        fun addLoose(parent: Path?, storage: IncrementalStorage) {
            val files = parent?.let(SystemFileSystem::listOrNull).orEmpty().sortedBy { it.name }
            val names = files.mapTo(hashSetOf()) { it.name }
            for (file in files) {
                checkpoint()
                val page = parseRescuePageName(file.name) ?: continue
                if (rescueMarkerName(file.name) !in names) add(IncrementalPage(page, storage, file))
            }
        }
        addLoose(directory, IncrementalStorage.Loose)
        if (temporary != directory) addLoose(temporary, IncrementalStorage.Temporary)
        if (archive != null) {
            if (indexed) {
                addAll(checkNotNull(previous).pages.filter { it.storage == IncrementalStorage.Archive })
            } else {
                val entries = inspectIncrementalArchive(archive, checkpoint)
                archiveReadFailed = entries == null
                for ((name, count) in entries.orEmpty().groupingBy { it }.eachCount()) {
                    if (count != 1) continue
                    val page = parseRescuePageName(name) ?: continue
                    add(IncrementalPage(page, IncrementalStorage.Archive, archiveName = name))
                }
            }
        }
    }
    return IndexedDownloadPages(gid, pages, archive, stamp, archiveReadFailed)
}

private fun inspectIncrementalArchive(file: Path, checkpoint: () -> Unit): List<String>? = localCandidate {
    openIncrementalZip(file)?.use { zip ->
        zip.zip.entries().asSequence().filter { !it.isDirectory && it.size > 0 }.map { it.name }.toList()
    } ?: file.withRescueInput { stream ->
        ZipInputStream(stream).use { zip ->
            buildList {
                val discard = ByteArray(64 * 1024)
                while (true) {
                    checkpoint()
                    val entry = zip.nextEntry ?: break
                    var hasBytes = false
                    while (zip.read(discard) != -1) {
                        hasBytes = true
                        checkpoint()
                    }
                    if (hasBytes && !entry.isDirectory && parseRescuePageName(entry.name) != null) add(entry.name)
                }
            }
        }
    }
}

private class IncrementalZip(val zip: ZipFile, private val descriptor: AutoCloseable?) : AutoCloseable {
    override fun close() {
        try {
            zip.close()
        } finally {
            descriptor?.close()
        }
    }
}

// Seekable SAF descriptors can use the ZIP directory without allocating another archive.
private fun openIncrementalZip(file: Path): IncrementalZip? = localCandidate {
    if (file.isAbsolute) {
        IncrementalZip(ZipFile(file.toString()), null)
    } else {
        val fd = file.openFileDescriptor("r")
        try {
            IncrementalZip(ZipFile("/proc/self/fd/${fd.fd}"), fd)
        } catch (error: Throwable) {
            fd.close()
            throw error
        }
    }
}

internal fun hasIncrementalCachedPage(gid: Long, index: Int): Boolean = localCandidate {
    imageCache.read(getImageKey(gid, index)) {
        parseRescuePageName(perFilename(index, metadata.toFile().readText().trim())) != null &&
            data.withRescueInput { it.read() != -1 }
    }
} == true

internal fun hasIncrementalLoosePage(page: IncrementalPage): Boolean = localCandidate {
    val file = requireNotNull(page.path)
    !(file.parent!! / rescueMarkerName(file.name)).exists() && file.withRescueInput { it.read() != -1 }
} == true

internal fun <T> withIncrementalCachedPage(gid: Long, index: Int, block: (String, InputStream) -> T): T? = imageCache.read(getImageKey(gid, index)) {
    val name = parseRescuePageName(perFilename(index, metadata.toFile().readText().trim())) ?: return@read null
    data.withRescueInput { block(name.extension, it) }
}

internal fun withIncrementalArchive(
    archive: Path,
    pending: Map<String, List<Int>>,
    checkpoint: () -> Unit,
    stillNeeded: (Int) -> Boolean,
    onFailure: () -> Unit,
    copy: (InputStream, String, RescueFingerprint?, Int) -> Unit,
) {
    if (pending.isEmpty()) return
    val indexed = openIncrementalZip(archive)
    if (indexed != null) {
        indexed.use {
            for ((name, targets) in pending) {
                checkpoint()
                if (targets.none(stillNeeded)) continue
                val entry = it.zip.getEntry(name)
                if (entry == null) {
                    onFailure()
                    continue
                }
                val extension = parseRescuePageName(name)?.extension ?: continue
                val fingerprint = RescueFingerprint(entry.size, entry.crc).takeIf { pair -> pair.size > 0 && pair.crc >= 0 }
                for (target in targets) {
                    if (!stillNeeded(target)) continue
                    localCandidate(onFailure) { it.zip.getInputStream(entry).use { input -> copy(input, extension, fingerprint, target) } }
                }
            }
        }
        return
    }

    // A pipe has no central directory access. Read in order and spool only one matched
    // entry at a time, so repeated fingerprints still get independent target files.
    localCandidate(onFailure) {
        archive.withRescueInput { stream ->
            ZipInputStream(stream).use { zip ->
                val discard = ByteArray(64 * 1024)
                while (true) {
                    checkpoint()
                    val entry = zip.nextEntry ?: break
                    val targets = pending[entry.name].orEmpty().filter(stillNeeded)
                    val name = parseRescuePageName(entry.name)
                    if (targets.isEmpty() || name == null) {
                        while (zip.read(discard) != -1) checkpoint()
                        continue
                    }
                    val page = File.createTempFile("incremental-page-", ".tmp", appCtx.cacheDir)
                    try {
                        val fingerprint = localCandidate(onFailure) {
                            page.outputStream().use { readRescueBytes(zip, it, name.extension, checkpoint) }
                        } ?: continue
                        for (target in targets) {
                            localCandidate(onFailure) { page.inputStream().use { copy(it, name.extension, fingerprint, target) } }
                        }
                    } finally {
                        page.delete()
                    }
                }
            }
        }
    }
}

internal inline fun <T> localCandidate(onFailure: () -> Unit = {}, block: () -> T): T? = try {
    block()
} catch (cancelled: CancellationException) {
    throw cancelled
} catch (writeFailure: LocalPageDestinationException) {
    throw writeFailure
} catch (error: Exception) {
    logcat("IncrementalDownload", error)
    onFailure()
    null
}
