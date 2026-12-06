// Copyright 2026 Hycnyl. SPDX-License-Identifier: GPL-3.0-or-later
package com.hippo.ehviewer.download

import android.os.Handler
import android.os.Looper
import android.widget.Toast
import com.ehviewer.core.database.model.DownloadInfo
import com.ehviewer.core.files.exists
import com.ehviewer.core.files.isDirectory
import com.ehviewer.core.files.mkdirs
import com.ehviewer.core.i18n.R
import com.ehviewer.core.model.BaseGalleryInfo
import com.ehviewer.core.util.logcat
import com.hippo.ehviewer.Settings
import com.hippo.ehviewer.client.data.GalleryVersionNode
import com.hippo.ehviewer.spider.COMIC_INFO_FILE
import com.hippo.ehviewer.spider.IndexedDownloadPages
import com.hippo.ehviewer.spider.MAX_RESCUE_PAGES
import com.hippo.ehviewer.spider.SpiderDen
import com.hippo.ehviewer.spider.SpiderInfo
import com.hippo.ehviewer.spider.SpiderInfoFetch
import com.hippo.ehviewer.spider.SpiderInfoFile
import com.hippo.ehviewer.spider.SpiderQueen.Companion.SPIDER_INFO_FILENAME
import com.hippo.ehviewer.spider.authoritativePages
import com.hippo.ehviewer.spider.encodeForStorage
import com.hippo.ehviewer.spider.fetchSpiderInfo
import com.hippo.ehviewer.spider.indexDownloadPages
import com.hippo.ehviewer.spider.localCandidate
import com.hippo.ehviewer.spider.mergeMissingFrom
import com.hippo.ehviewer.spider.readCachedSpiderInfo
import com.hippo.ehviewer.spider.sameStoredMetadata
import com.hippo.ehviewer.spider.saveToCache
import com.hippo.ehviewer.spider.storedSpiderInfoSources
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeMark
import kotlin.time.TimeSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import moe.tarsin.coroutines.runSuspendCatching
import okio.Path
import splitties.init.appCtx

internal enum class IncrementalPhase { Versions, Matching, Copying, Queueing, Queued, NoMatch, Cancelled, Busy, Failed }

internal data class IncrementalStatus(
    val target: BaseGalleryInfo,
    val phase: IncrementalPhase = IncrementalPhase.Versions,
    val sourceCount: Int = 0,
    val planned: Int = 0,
    val reused: Int = 0,
    val remaining: Int = 0,
    val detail: String? = null,
) {
    val active get() = phase in IncrementalPhase.Versions..IncrementalPhase.Queueing
}

internal data class IncrementalRequest(
    val target: BaseGalleryInfo,
    val label: String?,
    val pauseActiveSources: Boolean,
    val versions: suspend () -> List<GalleryVersionNode>,
)

internal typealias IncrementalMetadataRequest = suspend (Long, String, Int, Int, suspend () -> Unit) -> SpiderInfoFetch

internal object IncrementalDownload {
    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private val mutableState = MutableStateFlow<IncrementalStatus?>(null)
    val state = mutableState.asStateFlow()

    private var worker: Job? = null
    private var participants = emptySet<Long>()
    val active get() = state.value?.active == true

    @Synchronized
    fun start(
        request: IncrementalRequest,
        metadataRequest: IncrementalMetadataRequest = { gid, token, pages, previews, beforeRequest ->
            fetchSpiderInfo(gid, token, knownPages = pages, knownPreviewPerPage = previews, beforeRequest = beforeRequest)
        },
    ): Boolean {
        if (worker?.isCompleted == false) return false
        mutableState.value = IncrementalStatus(request.target)
        participants = setOf(request.target.gid)
        val job = scope.launch(start = CoroutineStart.LAZY) {
            try {
                prepare(request, metadataRequest)
            } catch (changed: IncrementalDestinationChanged) {
                update(IncrementalPhase.Failed, changed.message)
            } catch (cancelled: CancellationException) {
                update(IncrementalPhase.Cancelled)
                throw cancelled
            } catch (_: GalleryBusyException) {
                update(IncrementalPhase.Busy)
            } catch (error: Exception) {
                logcat("IncrementalDownload", error)
                update(IncrementalPhase.Failed, error.localizedMessage)
            }
        }
        worker = job
        job.invokeOnCompletion {
            synchronized(this) {
                if (worker === job) {
                    if (active) update(IncrementalPhase.Cancelled)
                    worker = null
                    participants = emptySet()
                }
            }
        }
        job.start()
        return true
    }

    @Synchronized
    fun cancel() {
        worker?.cancel()
    }

    suspend fun cancelFor(gids: Set<Long>) {
        val job = synchronized(this) { worker?.takeIf { participants.any { it in gids } } }
        job?.cancelAndJoin()
    }

    suspend fun awaitCompletion() {
        synchronized(this) { worker }?.join()
    }

    private fun update(phase: IncrementalPhase, detail: String? = null) {
        mutableState.update { it?.copy(phase = phase, detail = detail) }
    }

    private suspend fun prepare(request: IncrementalRequest, metadataRequest: IncrementalMetadataRequest) {
        val target = request.target
        val context = currentCoroutineContext()
        val checkpoint = { context.ensureActive() }
        val root = downloadLocation
        val cbz = Settings.saveAsCbz.value
        val rateLimit = maxOf(1.seconds, Settings.downloadDelay.value.milliseconds)
        var lastRequest: TimeMark? = null

        suspend fun fetch(gid: Long, token: String, pages: Int, previews: Int): SpiderInfoFetch? = runSuspendCatching {
            metadataRequest(gid, token, pages, previews) {
                lastRequest?.let { delay(rateLimit - it.elapsedNow()) }
                lastRequest = TimeSource.Monotonic.markNow()
            }
        }.onFailure { logcat("IncrementalDownload", it) }.getOrNull()

        val candidates = request.versions().filter { it.ref.gid != target.gid }.distinctBy { it.ref.gid }.sortedBy { it.ref.gid }
        val local = candidates.filter { it.ref.canRequest && DownloadManager.getDownloadInfo(it.ref.gid)?.token == it.ref.token }
        synchronized(this) { participants = local.mapTo(mutableSetOf(target.gid)) { it.ref.gid } }
        if (local.isEmpty()) {
            update(IncrementalPhase.NoMatch)
            return
        }

        val activeSources = local.filter { DownloadManager.getDownloadState(it.ref.gid).isQueuedDownload }.mapTo(mutableSetOf()) { it.ref.gid }
        val sourceNodes = local.filter { request.pauseActiveSources || it.ref.gid !in activeSources }
        val sourceIds = sourceNodes.map { it.ref.gid }

        var registration: DownloadInfo? = null
        var result: IncrementalCopyResult? = null
        DownloadManager.withCachedPageExport(target.gid, "Incremental target is in use") {
            update(IncrementalPhase.Matching)
            val entry = DownloadManager.registerIncrementalTarget(target, request.label, root)
            registration = entry
            val name = checkNotNull(entry.dirname)
            val directory = root / name
            val temporary = entry.tempDownloadDir
            val output = if (cbz) checkNotNull(temporary) else directory
            val validateTarget = {
                checkpoint()
                if (root != downloadLocation || DownloadManager.getDownloadInfo(target.gid) !== entry ||
                    entry.dirname != name
                ) {
                    throw IncrementalDestinationChanged()
                }
            }
            fun validateDirectory() {
                validateTarget()
                if (!directory.isDirectory) throw IncrementalDestinationChanged()
            }
            val targetLocal = readIncrementalMetadata(target.gid, target.token, directory)
            val knownPages = targetLocal.merged?.authoritativePages?.takeIf { it > 0 } ?: target.pages
            val targetRemote = if (targetLocal.merged?.pTokenMap?.size == knownPages && knownPages > 0 && targetLocal.merged.authoritativePages > 0) {
                null
            } else {
                fetch(target.gid, target.token, knownPages, targetLocal.merged?.previewPerPage ?: -1)
            }
            val targetMeta = mergeIncrementalMetadata(target.gid, target.token, knownPages, targetLocal, targetRemote)
            if (targetMeta == null || targetMeta.authoritativePages == 0) return@withCachedPageExport
            validateDirectory()
            targetLocal.save(targetMeta, checkpoint = validateTarget, requireSidecar = true)
            DownloadManager.noteIncrementalTargetPages(entry, targetMeta.authoritativePages)
            if (!(directory / COMIC_INFO_FILE).exists()) SpiderDen(entry, directory).writeComicInfo(fetchMetadata = false)
            if (!output.isDirectory) output.mkdirs()
            check(output.isDirectory) { "Incremental image directory is unavailable" }

            if (request.pauseActiveSources) DownloadManager.pauseIncrementalSources(activeSources)
            val indexed = DownloadManager.withIncrementalSources(sourceIds) { held ->
                sourceNodes.filter { it.ref.gid in held }.mapNotNull { node -> indexSource(root, node, checkpoint) }
            }
            if (indexed.isEmpty() || targetMeta.pTokenMap.isEmpty()) return@withCachedPageExport
            val online = buildMap {
                for (source in indexed) {
                    checkpoint()
                    val localInfo = source.metadata.merged
                    if (source.files.needsTokens(localInfo, source.knownPages, checkpoint)) {
                        fetch(source.entry.gid, source.entry.token, source.knownPages, localInfo?.previewPerPage ?: -1)?.let { put(source.entry.gid, it) }
                    }
                }
            }
            result = DownloadManager.withIncrementalSources(indexed.map { it.entry.gid }) { held ->
                val books = indexed.filter { it.entry.gid in held }.mapNotNull { source ->
                    val current = DownloadManager.incrementalSource(source.node.ref, root)
                    if (current !== source.entry || current.dirname != source.dirname || current.archiveFile != source.files.archive) return@mapNotNull null
                    val fetched = online[current.gid]
                    val snapshot = if (fetched != null) readIncrementalMetadata(current.gid, current.token, source.directory) else source.metadata
                    val metadata = mergeIncrementalMetadata(current.gid, current.token, source.knownPages, snapshot, fetched) ?: return@mapNotNull null
                    if (fetched != null) snapshot.save(metadata, checkpoint = validateTarget)
                    IncrementalBook(metadata, source.files)
                }
                validateDirectory()
                mutableState.update { it?.copy(phase = IncrementalPhase.Copying, sourceCount = books.size, remaining = targetMeta.authoritativePages) }
                val reusedPages = reuseIncrementalPages(targetMeta, directory, temporary, output, books, checkpoint, validateTarget) { reused, planned ->
                    mutableState.update { it?.copy(reused = reused, planned = planned) }
                }
                validateDirectory()
                reusedPages
            }
        }

        val copy = result
        if (copy == null || copy.reused == 0) {
            update(IncrementalPhase.NoMatch)
            return
        }
        val entry = checkNotNull(registration)
        mutableState.update { it?.copy(phase = IncrementalPhase.Queueing, reused = copy.reused, remaining = copy.remaining) }
        checkpoint()
        if (root != downloadLocation || !DownloadManager.queueIncrementalTarget(entry)) throw IncrementalDestinationChanged()
        update(IncrementalPhase.Queued)
        Handler(Looper.getMainLooper()).post {
            Toast.makeText(appCtx, appCtx.getString(R.string.incremental_summary, copy.reused, copy.remaining), Toast.LENGTH_SHORT).show()
        }
    }
}

private class IncrementalDestinationChanged : CancellationException("Download directory or registration changed")

private data class IncrementalSource(
    val node: GalleryVersionNode,
    val entry: DownloadInfo,
    val dirname: String?,
    val directory: Path?,
    val metadata: IncrementalMetadata,
    val files: IndexedDownloadPages,
    val knownPages: Int,
)

private suspend fun indexSource(root: Path, node: GalleryVersionNode, checkpoint: () -> Unit): IncrementalSource? {
    val entry = DownloadManager.incrementalSource(node.ref, root) ?: return null
    val dirname = entry.dirname
    val directory = dirname?.let { root / it }?.takeIf { it.isDirectory }
    val metadata = readIncrementalMetadata(entry.gid, entry.token, directory)
    if (directory != null) {
        val comic = readDirectoryIdentity(null, directory / COMIC_INFO_FILE)
        val sidecar = metadata.file?.info
        if (comic != null && (comic.gid != entry.gid || comic.token != entry.token)) return null
        if (comic == null && sidecar != null && (sidecar.gid != entry.gid || sidecar.token != entry.token)) return null
    }
    val files = indexDownloadPages(entry.gid, directory, entry.tempDownloadDir, entry.archiveFile, checkpoint)
    val total = metadata.merged?.authoritativePages?.takeIf { it > 0 } ?: node.pages?.takeIf { it in 1..MAX_RESCUE_PAGES }
        ?: entry.pages.coerceIn(0, MAX_RESCUE_PAGES)
    return IncrementalSource(node, entry, dirname, directory, metadata, files, total)
}

private data class IncrementalMetadata(
    val file: SpiderInfoFile?,
    val cached: SpiderInfo?,
    val merged: SpiderInfo?,
) {
    fun save(info: SpiderInfo, checkpoint: () -> Unit, requireSidecar: Boolean = false) {
        val writeFile = file != null && (file.interrupted || !info.sameStoredMetadata(file.info))
        val writeCache = !info.sameStoredMetadata(cached)
        if (!writeFile && !writeCache) return
        checkpoint()
        val encoded = info.encodeForStorage()
        if (writeFile) {
            if (requireSidecar) {
                checkNotNull(file).writeSafely(info, encoded, checkpoint = checkpoint)
            } else {
                localCandidate { checkNotNull(file).writeSafely(info, encoded, checkpoint = checkpoint) }
            }
        }
        if (writeCache) info.saveToCache(encoded)
    }
}

private fun readIncrementalMetadata(gid: Long, token: String, directory: Path?): IncrementalMetadata {
    val file = directory?.resolve(SPIDER_INFO_FILENAME)?.let(::SpiderInfoFile)
    val cached = readCachedSpiderInfo(gid)
    val stored = storedSpiderInfoSources(gid, token, file, cached)
    return IncrementalMetadata(file, cached?.first, stored.firstOrNull()?.mergeMissingFrom(stored.drop(1)))
}

private fun mergeIncrementalMetadata(gid: Long, token: String, knownPages: Int, local: IncrementalMetadata, online: SpiderInfoFetch?): SpiderInfo? {
    val response = online?.info
    val older = listOfNotNull(local.merged)
    if (response != null) return if (online.complete) response else response.mergeMissingFrom(older)
    if (local.merged?.authoritativePages?.let { it > 0 } == true) return local.merged
    return if (knownPages in 1..MAX_RESCUE_PAGES) SpiderInfo(gid, token, knownPages).mergeMissingFrom(older) else local.merged
}
