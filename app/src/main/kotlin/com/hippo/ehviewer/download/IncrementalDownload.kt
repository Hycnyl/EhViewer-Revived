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
import com.hippo.ehviewer.client.data.GalleryVersionChain
import com.hippo.ehviewer.client.data.GalleryVersionNode
import com.hippo.ehviewer.client.data.GalleryVersionRef
import com.hippo.ehviewer.client.data.relatedVersionRefs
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
import com.hippo.ehviewer.spider.isGalleryPageToken
import com.hippo.ehviewer.spider.localCandidate
import com.hippo.ehviewer.spider.mergeMissingFrom
import com.hippo.ehviewer.spider.readCachedSpiderInfo
import com.hippo.ehviewer.spider.sameStoredMetadata
import com.hippo.ehviewer.spider.saveToCache
import com.hippo.ehviewer.spider.storedSpiderInfoSources
import java.io.IOException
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
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import moe.tarsin.coroutines.runSuspendCatching
import okio.Path
import splitties.init.appCtx

internal enum class IncrementalPhase { Versions, Confirming, Pausing, Metadata, Matching, Copying, Queueing, Queued, Cancelled, Busy, Failed }

internal enum class IncrementalFailure { DestinationChanged, Storage, Other }

internal enum class IncrementalSourceIssue { Busy, Changed, MissingTokens, Network, ReadFailed, NoMatch }

internal data class IncrementalSourceOffer(val node: GalleryVersionNode, val title: String, val downloadState: Int) {
    val ref get() = node.ref
    val needsPause get() = downloadState.isQueuedDownload
}

internal data class IncrementalSourceStatus(
    val offer: IncrementalSourceOffer,
    val available: Boolean = false,
    val paused: Boolean = false,
    val reused: Int = 0,
    val issues: Set<IncrementalSourceIssue> = emptySet(),
)

internal data class IncrementalStatus(
    val target: BaseGalleryInfo,
    val phase: IncrementalPhase,
    val sources: Map<Long, IncrementalSourceStatus> = emptyMap(),
    val total: Int? = null,
    val existing: Int = 0,
    val planned: Int = 0,
    val reused: Int = 0,
    val detail: String? = null,
    val failure: IncrementalFailure? = null,
    val identity: GalleryVersionRef = GalleryVersionRef(target.gid, target.token),
) {
    val active get() = phase in IncrementalPhase.Versions..IncrementalPhase.Queueing
    val preparing get() = phase in IncrementalPhase.Pausing..IncrementalPhase.Queueing
    val remaining get() = total?.let { (it - existing - reused).coerceAtLeast(0) }

    fun isTarget(ref: GalleryVersionRef) = identity == ref
}

internal data class IncrementalRequest(
    val target: BaseGalleryInfo,
    val label: String?,
    val sources: List<IncrementalSourceOffer>,
    val authorizedPauses: Set<GalleryVersionRef> = emptySet(),
    val confirmedTargetPages: Int = 0,
    val identity: GalleryVersionRef = GalleryVersionRef(target.gid, target.token),
)

internal fun authorizedIncrementalPauses(sources: List<IncrementalSourceOffer>, selected: Set<GalleryVersionRef>) =
    sources.filter { it.needsPause && it.ref in selected }.mapTo(mutableSetOf()) { it.ref }

internal typealias IncrementalMetadataRequest = suspend (Long, String, Int, Int, suspend () -> Unit) -> SpiderInfoFetch

internal object IncrementalDownload {
    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private val mutableState = MutableStateFlow<IncrementalStatus?>(null)
    val state = mutableState.asStateFlow()

    private val locationChange = Mutex()
    private var movingLocation = false
    private var worker: Job? = null
    private var confirmation: CompletableDeferred<IncrementalRequest>? = null
    val preparing get() = state.value?.preparing == true

    private val fetchMetadata: IncrementalMetadataRequest = { gid, token, pages, previews, beforeRequest ->
        fetchSpiderInfo(gid, token, knownPages = pages, knownPreviewPerPage = previews, beforeRequest = beforeRequest)
    }

    @Synchronized
    fun analyze(target: BaseGalleryInfo, loadChain: suspend () -> GalleryVersionChain): Boolean {
        if (movingLocation || worker?.isCompleted == false) return false
        val response = CompletableDeferred<IncrementalRequest>()
        val identity = GalleryVersionRef(target.gid, target.token)
        confirmation = response
        launchTask(IncrementalStatus(target, IncrementalPhase.Versions, identity = identity)) {
            val chain = loadChain()
            val versions = relatedVersionRefs(chain.nodes, identity).mapNotNull { chain.nodes[it.gid] }
            val sources = DownloadManager.findIncrementalSources(versions)
            val total = chain.nodes[target.gid]?.takeIf { it.ref == identity }?.pages?.takeIf { it in 1..MAX_RESCUE_PAGES }
            mutableState.value = IncrementalStatus(target, IncrementalPhase.Confirming, sources.statuses(), total, identity = identity)
            prepare(response.await(), fetchMetadata)
        }
        return true
    }

    @Synchronized
    fun confirm(ref: GalleryVersionRef, label: String?, authorized: Set<GalleryVersionRef>, reuseSources: Boolean): Boolean {
        val current = state.value?.takeIf { it.isTarget(ref) && it.phase == IncrementalPhase.Confirming } ?: return false
        val response = confirmation ?: return false
        val offers = current.sources.values.map { it.offer }.takeIf { reuseSources }.orEmpty()
        val allowed = authorizedIncrementalPauses(offers, authorized)
        if (current.target.gid != ref.gid || current.target.token != ref.token) return false
        mutableState.value = current.copy(phase = IncrementalPhase.Pausing)
        return response.complete(IncrementalRequest(current.target, label, offers, allowed, current.total ?: 0, ref))
    }

    @Synchronized
    fun dismissBeforeConfirmation(ref: GalleryVersionRef) {
        val current = state.value ?: return
        if (current.isTarget(ref) && current.phase in IncrementalPhase.Versions..IncrementalPhase.Confirming) worker?.cancel()
    }

    @Synchronized
    fun start(request: IncrementalRequest, metadataRequest: IncrementalMetadataRequest = fetchMetadata): Boolean {
        if (movingLocation || worker?.isCompleted == false) return false
        launchTask(IncrementalStatus(request.target, IncrementalPhase.Pausing, request.sources.statuses(), identity = request.identity)) {
            prepare(request, metadataRequest)
        }
        return true
    }

    // Caller holds this object's monitor when replacing the task.
    private fun launchTask(initial: IncrementalStatus, work: suspend () -> Unit) {
        mutableState.value = initial
        val job = scope.launch(start = CoroutineStart.LAZY) {
            try {
                work()
            } catch (changed: IncrementalDestinationChanged) {
                update(IncrementalPhase.Failed, changed.message, IncrementalFailure.DestinationChanged)
            } catch (cancelled: CancellationException) {
                if (state.value?.active == true) update(IncrementalPhase.Cancelled)
                throw cancelled
            } catch (_: GalleryBusyException) {
                update(IncrementalPhase.Busy)
            } catch (error: Exception) {
                logcat("IncrementalDownload", error)
                val problem = if (error is IOException || error is SecurityException) IncrementalFailure.Storage else IncrementalFailure.Other
                update(IncrementalPhase.Failed, error.localizedMessage, problem)
            }
        }
        worker = job
        job.invokeOnCompletion {
            synchronized(this) {
                if (worker === job) {
                    if (state.value?.active == true) update(IncrementalPhase.Cancelled)
                    worker = null
                    confirmation = null
                }
            }
        }
        job.start()
    }

    @Synchronized
    fun cancel() {
        worker?.cancel()
    }

    suspend fun cancelFor(gids: Set<Long>) {
        val job = synchronized(this) { worker?.takeIf { state.value?.identity?.gid?.let(gids::contains) == true } }
        job?.cancelAndJoin()
    }

    suspend fun cancelAndAwait() {
        synchronized(this) { worker }?.cancelAndJoin()
    }

    suspend fun awaitCompletion() {
        synchronized(this) { worker }?.join()
    }

    suspend fun <T> withDownloadLocationChange(action: suspend () -> T): T = locationChange.withLock {
        val current = synchronized(this) {
            movingLocation = true
            worker
        }
        try {
            current?.cancelAndJoin()
            action()
        } finally {
            synchronized(this) { movingLocation = false }
        }
    }

    private fun update(phase: IncrementalPhase, detail: String? = null, failure: IncrementalFailure? = null) {
        mutableState.update { it?.copy(phase = phase, detail = detail, failure = failure) }
    }

    private fun noteSource(gid: Long, change: (IncrementalSourceStatus) -> IncrementalSourceStatus) {
        mutableState.update { current ->
            val previous = current?.sources?.get(gid) ?: return@update current
            val updated = change(previous)
            if (previous == updated) current else current.copy(sources = current.sources + (gid to updated))
        }
    }

    private fun noteIssue(gid: Long, issue: IncrementalSourceIssue) = noteSource(gid) { it.copy(issues = it.issues + issue) }

    private suspend fun prepare(request: IncrementalRequest, metadataRequest: IncrementalMetadataRequest) {
        val target = request.target
        val identity = request.identity
        if (!identity.canRequest || target.gid != identity.gid || target.token != identity.token) throw IncrementalDestinationChanged()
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
            }.also { reply ->
                check(reply.info.gid == gid && reply.info.token == token && reply.info.authoritativePages > 0)
            }
        }.onFailure { logcat("IncrementalDownload", it) }.getOrNull()

        DownloadManager.withIncrementalTarget(target.gid) { release ->
            val entry = DownloadManager.registerIncrementalTarget(target, request.label, root)
            val name = checkNotNull(entry.dirname)
            val directory = root / name
            val temporary = entry.tempDownloadDir
            val archive = entry.archiveFile
            val validateTarget = {
                checkpoint()
                if (root != downloadLocation || DownloadManager.getDownloadInfo(target.gid) !== entry ||
                    entry.token != identity.token || entry.dirname != name || !directory.isDirectory
                ) {
                    throw IncrementalDestinationChanged()
                }
            }

            update(IncrementalPhase.Metadata)
            val targetLocal = readIncrementalMetadata(target.gid, target.token, directory)
            val known = request.confirmedTargetPages.takeIf { it in 1..MAX_RESCUE_PAGES } ?: targetLocal.merged?.authoritativePages ?: 0
            val local = targetLocal.merged
            val needsTokens = request.sources.isNotEmpty() && (local == null || local.authoritativePages != known || local.pTokenMap.size != known || known == 0)
            val needsAuthority = known == 0 && (local?.cachedPageCount ?: 0) > 0
            val response = if (archive == null && (needsTokens || needsAuthority)) {
                fetch(target.gid, target.token, known, local?.previewPerPage ?: -1)
            } else {
                null
            }
            val metadata = when {
                response?.complete == true -> response.info
                response != null -> response.info.mergeMissingFrom(listOfNotNull(local))
                known > 0 && local?.authoritativePages == known -> local
                known > 0 -> SpiderInfo(target.gid, target.token, known).mergeMissingFrom(listOfNotNull(local))
                else -> null
            }
            val total = metadata?.authoritativePages?.takeIf { it > 0 }
            val existing = if (total != null) {
                countExistingTargetPages(target.gid, total, indexDownloadPages(target.gid, directory, temporary, archive, checkpoint), checkpoint)
            } else {
                emptySet()
            }
            if (metadata != null) {
                validateTarget()
                val stored = metadata.retainKnownLocalTokens(local, metadata.authoritativePages, existing::contains)
                targetLocal.save(stored, checkpoint = validateTarget, requireSidecar = true)
                DownloadManager.noteIncrementalTargetPages(entry, metadata.authoritativePages)
                if (!(directory / COMIC_INFO_FILE).exists()) SpiderDen(entry, directory).writeComicInfo(fetchMetadata = false)
            }
            mutableState.update { it?.copy(total = total, existing = existing.size) }
            if (archive == null && metadata != null && existing.size < metadata.authoritativePages &&
                metadata.pTokenMap.isNotEmpty() && request.sources.isNotEmpty()
            ) {
                val output = if (cbz) checkNotNull(temporary) else directory
                validateTarget()
                if (!output.isDirectory) output.mkdirs()
                if (!output.isDirectory) throw IOException("Incremental image directory is unavailable")
                val allowed = authorizedIncrementalPauses(request.sources, request.authorizedPauses)
                if (allowed.isNotEmpty()) {
                    update(IncrementalPhase.Pausing)
                    DownloadManager.pauseIncrementalSources(allowed) { gid -> noteSource(gid) { it.copy(paused = true) } }
                }
                update(IncrementalPhase.Matching)
                prepareSources(root, request.sources, checkpoint, validateTarget, ::fetch) { books ->
                    reuseIncrementalPages(
                        metadata,
                        existing,
                        output,
                        books,
                        checkpoint,
                        validateTarget,
                        onPlan = { planned, matched ->
                            mutableState.update { it?.copy(phase = IncrementalPhase.Copying, planned = planned) }
                            for (book in books) {
                                val gid = book.metadata.gid
                                if (gid !in matched) noteIssue(gid, IncrementalSourceIssue.NoMatch)
                            }
                        },
                        onCopy = { gid ->
                            mutableState.update { current ->
                                val live = checkNotNull(current)
                                val source = live.sources.getValue(gid)
                                live.copy(reused = live.reused + 1, sources = live.sources + (gid to source.copy(reused = source.reused + 1)))
                            }
                        },
                        onReadFailure = { noteIssue(it, IncrementalSourceIssue.ReadFailed) },
                    )
                }
            }

            update(IncrementalPhase.Queueing)
            validateTarget()
            if (!DownloadManager.queueIncrementalTarget(entry, identity, root, name, release, onCommitted = { update(IncrementalPhase.Queued) })) {
                throw IncrementalDestinationChanged()
            }
        }
        val result = checkNotNull(state.value)
        Handler(Looper.getMainLooper()).post {
            val remaining = result.remaining
            val message = if (result.reused > 0 && remaining != null) {
                appCtx.getString(R.string.incremental_summary, result.reused, remaining)
            } else {
                appCtx.getString(R.string.incremental_queued_without_reuse)
            }
            Toast.makeText(appCtx, message, Toast.LENGTH_SHORT).show()
        }
    }

    private suspend fun prepareSources(
        root: Path,
        offers: List<IncrementalSourceOffer>,
        checkpoint: () -> Unit,
        validateTarget: () -> Unit,
        fetch: suspend (Long, String, Int, Int) -> SpiderInfoFetch?,
        copy: (List<IncrementalBook>) -> Unit,
    ) {
        val gids = offers.map { it.ref.gid }

        suspend fun snapshots(held: Set<Long>, previous: Map<Long, IncrementalSource> = emptyMap()) = offers.mapNotNull { offer ->
            checkpoint()
            val gid = offer.ref.gid
            if (gid !in held) {
                noteIssue(gid, IncrementalSourceIssue.Busy)
                return@mapNotNull null
            }
            noteSource(gid) { it.copy(issues = it.issues - IncrementalSourceIssue.Busy) }
            val prior = previous[gid]
            val indexed = localCandidate(onFailure = { noteIssue(gid, IncrementalSourceIssue.ReadFailed) }) {
                indexSource(root, offer.node, checkpoint, prior)
            }
            if (indexed == null || (prior != null && prior.directory != indexed.directory)) noteIssue(gid, IncrementalSourceIssue.Changed)
            indexed
        }

        fun use(sources: List<IncrementalSource>, received: Map<Long, SpiderInfoFetch>) {
            val books = sources.mapNotNull { source ->
                checkpoint()
                val gid = source.entry.gid
                if (source.files.archiveReadFailed) noteIssue(gid, IncrementalSourceIssue.ReadFailed)
                val response = received[gid]
                val book = source.asBook(response, checkpoint, validateTarget)
                if (book == null || source.files.pages.any {
                        it.page.index < book.pageLimit && book.metadata.pTokenMap[it.page.index]?.isGalleryPageToken() != true
                    }
                ) {
                    noteIssue(gid, IncrementalSourceIssue.MissingTokens)
                }
                if (book != null) noteSource(gid) { it.copy(available = true) }
                book
            }
            copy(books)
        }

        val (before, requests) = DownloadManager.withIncrementalSources(gids) { held ->
            val indexed = snapshots(held)
            val requests = indexed.filter { source ->
                source.files.needsTokens(source.metadata.merged, source.confirmedPages, source.cacheRange, checkpoint)
            }
            if (requests.isEmpty()) use(indexed, emptyMap())
            indexed.associateBy { it.entry.gid } to requests
        }
        if (requests.isEmpty()) return

        update(IncrementalPhase.Metadata)
        val received = buildMap {
            for (source in requests) {
                checkpoint()
                val gid = source.entry.gid
                val result = fetch(gid, source.entry.token, source.trustedPages, source.metadata.merged?.previewPerPage ?: -1)
                if (result == null || result.failure != null) noteIssue(gid, IncrementalSourceIssue.Network)
                if (result != null) put(gid, result)
            }
        }
        update(IncrementalPhase.Matching)
        DownloadManager.withIncrementalSources(gids) { held -> use(snapshots(held, before), received) }
    }
}

private fun List<IncrementalSourceOffer>.statuses() = associate { it.ref.gid to IncrementalSourceStatus(it) }

private class IncrementalDestinationChanged : CancellationException("Download directory or registration changed")

private data class IncrementalSource(
    val entry: DownloadInfo,
    val directory: Path?,
    val metadata: IncrementalMetadata,
    val files: IndexedDownloadPages,
    val confirmedPages: Int,
    val activity: Triple<Int, Int, Int>,
) {
    private val recordedPages get() = metadata.merged?.authoritativePages ?: 0
    val cacheRange get() = maxOf(confirmedPages, recordedPages, metadata.merged?.cachedPageCount ?: 0, files.observedPageCount, entry.pages.coerceIn(0, MAX_RESCUE_PAGES))

    // Database/ComicInfo counts can describe an incomplete import, so only the version API
    // total or compatible SpiderInfo may validate a fast-path MPV response.
    val trustedPages get() = confirmedPages.takeIf { it > 0 } ?: recordedPages.takeIf { it >= files.observedPageCount } ?: 0

    fun asBook(response: SpiderInfoFetch?, checkpoint: () -> Unit, validateTarget: () -> Unit): IncrementalBook? {
        val local = metadata.merged
        val fetched = response?.info
        val merged = when {
            response?.complete == true -> response.info
            fetched != null -> fetched.mergeMissingFrom(listOfNotNull(local))
            else -> local
        } ?: return null
        val limit = fetched?.authoritativePages?.takeIf { it > 0 } ?: confirmedPages.takeIf { it > 0 }
            ?: recordedPages.takeIf { it > 0 } ?: cacheRange
        val indexed = files.pages.mapTo(hashSetOf()) { it.page.index }
        val actual = merged.retainKnownLocalTokens(local, limit) { index ->
            checkpoint()
            index in indexed || hasIncrementalCachedPage(entry.gid, index)
        }
        if (fetched != null) metadata.save(actual, checkpoint = validateTarget)
        val usable = actual.pTokenMap.any { (index, token) ->
            checkpoint()
            index in 0 until limit && token.isGalleryPageToken() && (index in indexed || hasIncrementalCachedPage(entry.gid, index))
        }
        return if (usable) IncrementalBook(actual, files, limit) else null
    }
}

// Preserve the recorded token of a known local image when a cloud reply differs.
private fun SpiderInfo.retainKnownLocalTokens(local: SpiderInfo?, limit: Int, hasPage: (Int) -> Boolean): SpiderInfo {
    val retained = local?.pTokenMap.orEmpty().filter { (index, token) ->
        index in 0 until limit && token.isGalleryPageToken() && pTokenMap[index] != token && hasPage(index)
    }
    if (retained.isEmpty()) return this
    return SpiderInfo(gid, token, pages, HashMap(pTokenMap + retained), previewPerPage, cachedPageCount)
}

private suspend fun indexSource(root: Path, node: GalleryVersionNode, checkpoint: () -> Unit, previous: IncrementalSource?): IncrementalSource? {
    val entry = DownloadManager.incrementalSource(node.ref, root) ?: return null
    if (previous != null && previous.entry !== entry) return null
    val directory = entry.dirname?.let { root / it }?.takeIf { it.isDirectory }
    val metadata = readIncrementalMetadata(entry.gid, entry.token, directory)
    if (directory != null) {
        val comic = readDirectoryIdentity(null, directory / COMIC_INFO_FILE)
        val sidecar = metadata.file?.info
        if (comic != null && (comic.gid != entry.gid || comic.token != entry.token)) return null
        if (comic == null && sidecar != null && (sidecar.gid != entry.gid || sidecar.token != entry.token)) return null
    }
    val activity = Triple(entry.state, entry.legacy, entry.downloaded)
    val reusable = previous?.takeIf { it.directory == directory && it.activity == activity }?.files
    val files = indexDownloadPages(entry.gid, directory, entry.tempDownloadDir, entry.archiveFile, checkpoint, reusable)
    return IncrementalSource(entry, directory, metadata, files, node.pages?.takeIf { it in 1..MAX_RESCUE_PAGES } ?: 0, activity)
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
