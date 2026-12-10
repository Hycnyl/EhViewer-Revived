// Copyright 2026 Hycnyl. SPDX-License-Identifier: GPL-3.0-or-later
package com.hippo.ehviewer.download

import android.os.Handler
import android.os.Looper
import android.widget.Toast
import com.ehviewer.core.database.model.DownloadInfo
import com.ehviewer.core.files.exists
import com.ehviewer.core.files.isDirectory
import com.ehviewer.core.files.metadataOrNull
import com.ehviewer.core.files.mkdirs
import com.ehviewer.core.i18n.R
import com.ehviewer.core.model.BaseGalleryInfo
import com.ehviewer.core.util.logcat
import com.hippo.ehviewer.Settings
import com.hippo.ehviewer.client.EhUtils
import com.hippo.ehviewer.client.data.GalleryVersionNode
import com.hippo.ehviewer.client.data.GalleryVersionRef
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
import com.hippo.ehviewer.spider.hasIncrementalCachedPage
import com.hippo.ehviewer.spider.indexDownloadPages
import com.hippo.ehviewer.spider.localCandidate
import com.hippo.ehviewer.spider.mergeMissingFrom
import com.hippo.ehviewer.spider.readCachedSpiderInfo
import com.hippo.ehviewer.spider.recoverDownloadPageCopies
import com.hippo.ehviewer.spider.sameStoredMetadata
import com.hippo.ehviewer.spider.saveToCache
import com.hippo.ehviewer.spider.storedSpiderInfoSources
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeMark
import kotlin.time.TimeSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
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

internal enum class IncrementalStep { Prepare, Preview, Execute }

internal enum class IncrementalPhase(val step: IncrementalStep? = null) {
    Versions(IncrementalStep.Prepare),
    Matching(IncrementalStep.Preview),
    Review(IncrementalStep.Preview),
    Rechecking(IncrementalStep.Execute),
    Copying(IncrementalStep.Execute),
    Queueing(IncrementalStep.Execute),
    Queued,
    NoSource,
    NoMatch,
    Cancelled,
    Busy,
    Failed,
}

internal data class IncrementalSourcePreview(val ref: GalleryVersionRef, val title: String, val state: Int)

internal data class IncrementalPreview(
    val sources: List<IncrementalSourcePreview>,
    val existing: Int,
    val planned: Int,
    val plannedWithoutPausing: Int,
    val total: Int,
)

internal data class IncrementalStatus(
    val target: BaseGalleryInfo,
    val phase: IncrementalPhase = IncrementalPhase.Versions,
    val step: IncrementalStep = phase.step ?: IncrementalStep.Prepare,
    val preview: IncrementalPreview? = null,
    val planned: Int = 0,
    val reused: Int = 0,
    val remaining: Int = 0,
    val detail: String? = null,
) {
    val active get() = phase in IncrementalPhase.Versions..IncrementalPhase.Queueing
    val canRunInBackground get() = active && step == IncrementalStep.Execute
}

internal data class IncrementalRequest(
    val target: BaseGalleryInfo,
    val candidates: suspend () -> List<GalleryVersionNode>,
)

private data class IncrementalApproval(val label: String?, val pause: Set<GalleryVersionRef>)

internal typealias IncrementalMetadataRequest = suspend (Long, String, Int, Int, suspend () -> Unit) -> SpiderInfoFetch

internal object IncrementalDownload {
    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private val mutableState = MutableStateFlow<IncrementalStatus?>(null)
    val state = mutableState.asStateFlow()

    private var worker: Job? = null
    private var confirmation: CompletableDeferred<IncrementalApproval>? = null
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
        val approval = CompletableDeferred<IncrementalApproval>()
        confirmation = approval
        val job = scope.launch(start = CoroutineStart.LAZY) {
            try {
                prepare(request, metadataRequest, approval)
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
                    confirmation = null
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

    @Synchronized
    fun approve(status: IncrementalStatus, label: String?, pauseSources: Boolean): Boolean {
        if (state.value !== status || status.phase != IncrementalPhase.Review) return false
        val preview = checkNotNull(status.preview)
        if (!pauseSources && preview.plannedWithoutPausing == 0) return false
        val authorized = if (pauseSources) {
            preview.sources.filter { it.state.isQueuedDownload }.mapTo(mutableSetOf()) { it.ref }
        } else {
            emptySet()
        }
        return confirmation?.complete(IncrementalApproval(label, authorized)) == true
    }

    @Synchronized
    fun cancel(status: IncrementalStatus) {
        if (state.value?.target === status.target) worker?.cancel()
    }

    suspend fun cancelFor(gids: Set<Long>) {
        val job = synchronized(this) { worker?.takeIf { participants.any { it in gids } } }
        job?.cancelAndJoin()
    }

    suspend fun awaitCompletion() {
        synchronized(this) { worker }?.join()
    }

    private fun update(phase: IncrementalPhase, detail: String? = null) {
        mutableState.update { it?.copy(phase = phase, step = phase.step ?: it.step, detail = detail) }
    }

    private suspend fun prepare(
        request: IncrementalRequest,
        metadataRequest: IncrementalMetadataRequest,
        confirmation: CompletableDeferred<IncrementalApproval>,
    ) {
        val target = request.target
        val context = currentCoroutineContext()
        val checkpoint = { context.ensureActive() }
        val root = downloadLocation
        val rateLimit = maxOf(1.seconds, Settings.downloadDelay.value.milliseconds)
        var lastRequest: TimeMark? = null

        suspend fun fetch(gid: Long, token: String, pages: Int, previews: Int): SpiderInfoFetch? = runSuspendCatching {
            metadataRequest(gid, token, pages, previews) {
                lastRequest?.let { delay(rateLimit - it.elapsedNow()) }
                lastRequest = TimeSource.Monotonic.markNow()
            }
        }.onFailure { logcat("IncrementalDownload", it) }.getOrNull()

        val local = request.candidates().filter { node ->
            val registered = DownloadManager.getDownloadInfo(node.ref.gid)
            node.ref.canRequest && node.ref.gid != target.gid && registered != null && registered.token == node.ref.token &&
                registered.state != DownloadInfo.STATE_INVALID
        }.distinctBy { it.ref.gid }.sortedBy { it.ref.gid }
        if (local.isEmpty()) {
            update(IncrementalPhase.NoSource)
            return
        }

        update(IncrementalPhase.Matching)
        val sources = local.mapNotNull { node -> indexSource(root, node, checkpoint) }
        if (sources.isEmpty()) {
            update(IncrementalPhase.NoSource)
            return
        }
        val destination = DownloadManager.inspectIncrementalTarget(target, root)
        val directory = destination.second
        val temporary = target.tempDownloadDir
        val targetLocal = readIncrementalMetadata(target.gid, target.token, directory.takeIf { it.isDirectory })
        val knownPages = targetLocal.merged?.authoritativePages?.takeIf { it > 0 } ?: target.pages
        val targetRemote = if (targetLocal.merged?.pTokenMap?.size == knownPages && knownPages > 0 && targetLocal.merged.authoritativePages > 0) {
            null
        } else {
            fetch(target.gid, target.token, knownPages, targetLocal.merged?.previewPerPage ?: -1)
        }
        val targetMeta = mergeIncrementalMetadata(target.gid, target.token, knownPages, targetLocal, targetRemote)
        if (targetMeta == null || targetMeta.authoritativePages == 0 || targetMeta.pTokenMap.isEmpty()) {
            update(IncrementalPhase.NoMatch)
            return
        }
        val online = buildMap {
            for (source in sources) {
                checkpoint()
                val localInfo = source.metadata.merged
                if (source.files.needsTokens(localInfo, source.knownPages, checkpoint)) {
                    fetch(source.entry.gid, source.entry.token, source.knownPages, localInfo?.previewPerPage ?: -1)?.let { put(source.entry.gid, it) }
                }
            }
        }
        val books = sources.mapNotNull { source ->
            val metadata = mergeIncrementalMetadata(source.entry.gid, source.entry.token, source.knownPages, source.metadata, online[source.entry.gid])
            metadata?.let { IncrementalBook(it, source.files) }
        }
        val targetPages = findIncrementalTargetPages(targetMeta, directory, temporary, checkpoint)
        val cachedPage = { gid: Long, page: Int ->
            checkpoint()
            hasIncrementalCachedPage(gid, page)
        }
        val plan = buildReusePlan(targetMeta, targetPages, books, cachedPage)
        if (plan.matchCount == 0) {
            update(IncrementalPhase.NoMatch)
            return
        }

        val matchedGids = plan.sourceIds
        val matchingSources = sources.filter { it.entry.gid in matchedGids }
        val previews = matchingSources.map {
            IncrementalSourcePreview(it.node.ref, EhUtils.getSuitableTitle(it.entry), it.entry.state)
        }
        val activeSources = previews.filter { it.state.isQueuedDownload }
        val preview = IncrementalPreview(
            previews,
            plan.existing.size,
            plan.matchCount,
            plan.countWithout(activeSources.mapTo(mutableSetOf()) { it.ref.gid }),
            targetMeta.authoritativePages,
        )
        mutableState.update { it?.copy(phase = IncrementalPhase.Review, preview = preview) }
        val approval = confirmation.await()
        checkpoint()
        val excluded = activeSources.filter { it.ref !in approval.pause }.mapTo(mutableSetOf()) { it.ref.gid }
        val approvedSources = matchingSources.filter { it.entry.gid !in excluded }
        val approvedPages = plan.matches.filterKeys { token -> plan.candidates.getValue(token).any { it.gid !in excluded } }
        synchronized(this) { participants = approvedSources.mapTo(mutableSetOf(target.gid)) { it.entry.gid } }
        update(IncrementalPhase.Rechecking)

        var registration: DownloadInfo? = null
        val result = DownloadManager.withCachedPageExport(target.gid, "Incremental target is in use") {
            val (currentRecord, currentDirectory) = DownloadManager.inspectIncrementalTarget(target, root)
            if (currentRecord !== destination.first || currentDirectory != directory) throw IncrementalDestinationChanged()
            val currentTarget = readIncrementalMetadata(target.gid, target.token, directory.takeIf { it.isDirectory })
            val currentInfo = currentTarget.merged
            val currentMetadata = if (currentInfo != null && !currentInfo.sameStoredMetadata(targetLocal.merged)) {
                currentInfo.mergeMissingFrom(listOf(targetMeta))
            } else {
                targetMeta
            }
            if (currentMetadata.authoritativePages != targetMeta.authoritativePages) throw IncrementalDestinationChanged()

            DownloadManager.pauseIncrementalSources(approval.pause)
            DownloadManager.withIncrementalSources(approvedSources.map { it.entry.gid }) sourcesClaim@{ held ->
                val currentBooks = approvedSources.filter { it.entry.gid in held }.mapNotNull { source ->
                    val snapshot = indexSource(root, source.node, checkpoint, source) ?: return@mapNotNull null
                    val fetched = online[snapshot.entry.gid]
                    val live = snapshot.metadata.merged
                    val metadata = if (live != null && !live.sameStoredMetadata(source.metadata.merged)) {
                        live.mergeMissingFrom(listOfNotNull(fetched?.info))
                    } else {
                        mergeIncrementalMetadata(snapshot.entry.gid, snapshot.entry.token, snapshot.knownPages, snapshot.metadata, fetched)
                    } ?: return@mapNotNull null
                    if (fetched != null) snapshot.metadata.save(metadata, checkpoint)
                    IncrementalBook(metadata, snapshot.files)
                }
                if (currentBooks.isEmpty()) return@sourcesClaim null
                val entry = DownloadManager.registerIncrementalTarget(target, approval.label, root, destination)
                registration = entry
                val name = directory.name
                val validateTarget = {
                    checkpoint()
                    if (root != downloadLocation || DownloadManager.getDownloadInfo(target.gid) !== entry || entry.dirname != name) {
                        throw IncrementalDestinationChanged()
                    }
                }
                val output = if (Settings.saveAsCbz.value) checkNotNull(entry.tempDownloadDir) else directory
                validateTarget()
                if (!directory.isDirectory) throw IncrementalDestinationChanged()
                val storage = if (currentTarget.file != null) currentTarget else readIncrementalMetadata(target.gid, target.token, directory)
                storage.save(currentMetadata, checkpoint = validateTarget, requireSidecar = true)
                DownloadManager.noteIncrementalTargetPages(entry, currentMetadata.authoritativePages)
                if (!(directory / COMIC_INFO_FILE).exists()) SpiderDen(entry, directory).writeComicInfo(fetchMetadata = false)
                if (!output.isDirectory) output.mkdirs()
                check(output.isDirectory) { "Incremental image directory is unavailable" }
                for (dir in listOfNotNull(directory, temporary).distinct()) recoverDownloadPageCopies(dir, checkpoint)

                val existing = findIncrementalTargetPages(currentMetadata, directory, temporary, checkpoint)
                val executionPlan = buildReusePlan(currentMetadata, existing, currentBooks, cachedPage, approvedPages)
                mutableState.update {
                    it?.copy(phase = IncrementalPhase.Copying, remaining = currentMetadata.authoritativePages - existing.size)
                }
                val copied = executeReusePlan(executionPlan, output, currentBooks, checkpoint, validateTarget) { reused, planned ->
                    mutableState.update { it?.copy(reused = reused, planned = planned, remaining = currentMetadata.authoritativePages - existing.size - reused) }
                }
                validateTarget()
                if (!directory.isDirectory) throw IncrementalDestinationChanged()
                copied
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
    val archiveModifiedAt: Long?,
    val metadata: IncrementalMetadata,
    val files: IndexedDownloadPages,
    val knownPages: Int,
)

private suspend fun indexSource(
    root: Path,
    node: GalleryVersionNode,
    checkpoint: () -> Unit,
    previous: IncrementalSource? = null,
): IncrementalSource? {
    val entry = DownloadManager.incrementalSource(node.ref, root) ?: return null
    val dirname = entry.dirname
    if (previous != null && (entry !== previous.entry || dirname != previous.dirname)) return null
    val directory = dirname?.let { root / it }?.takeIf { it.isDirectory }
    val metadata = readIncrementalMetadata(entry.gid, entry.token, directory)
    if (directory != null) {
        val comic = readDirectoryIdentity(null, directory / COMIC_INFO_FILE)
        val sidecar = metadata.file?.info
        if (comic != null && (comic.gid != entry.gid || comic.token != entry.token)) return null
        if (comic == null && sidecar != null && (sidecar.gid != entry.gid || sidecar.token != entry.token)) return null
    }
    val archive = entry.archiveFile
    val lastModified = archive?.metadataOrNull()?.lastModifiedAtMillis?.takeIf { it > 0 }
    val files = if (previous != null && previous.files.archive == archive && (archive == null || lastModified != null && lastModified == previous.archiveModifiedAt)) {
        previous.files
    } else {
        indexDownloadPages(entry.gid, directory, entry.tempDownloadDir, archive, checkpoint)
    }
    val total = metadata.merged?.authoritativePages?.takeIf { it > 0 } ?: node.pages?.takeIf { it in 1..MAX_RESCUE_PAGES }
        ?: entry.pages.coerceIn(0, MAX_RESCUE_PAGES)
    return IncrementalSource(node, entry, dirname, lastModified, metadata, files, total)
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
