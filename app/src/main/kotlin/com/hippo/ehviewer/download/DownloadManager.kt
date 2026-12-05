/*
 * Copyright 2016 Hippo Seven
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.hippo.ehviewer.download

import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.util.SparseLongArray
import android.widget.Toast
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisallowComposableCalls
import androidx.compose.runtime.Stable
import androidx.compose.runtime.State
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.core.util.size
import arrow.fx.coroutines.parMapNotNull
import com.ehviewer.core.data.model.asEntity
import com.ehviewer.core.database.model.DownloadArtist
import com.ehviewer.core.database.model.DownloadInfo
import com.ehviewer.core.database.model.DownloadLabel
import com.ehviewer.core.files.SystemFileSystem
import com.ehviewer.core.files.delete
import com.ehviewer.core.files.exists
import com.ehviewer.core.files.find
import com.ehviewer.core.files.isDirectory
import com.ehviewer.core.files.metadataOrNull
import com.ehviewer.core.files.mkdirs
import com.ehviewer.core.files.toOkioPath
import com.ehviewer.core.files.toUri
import com.ehviewer.core.i18n.R
import com.ehviewer.core.model.BaseGalleryInfo
import com.ehviewer.core.model.GalleryInfo
import com.ehviewer.core.preferences.edit
import com.ehviewer.core.util.logcat
import com.ehviewer.core.util.mapNotNull
import com.hippo.ehviewer.EhDB
import com.hippo.ehviewer.Settings
import com.hippo.ehviewer.client.EhUtils
import com.hippo.ehviewer.client.data.GalleryVersionNode
import com.hippo.ehviewer.client.data.GalleryVersionRef
import com.hippo.ehviewer.client.exception.FatalException
import com.hippo.ehviewer.spider.COMIC_INFO_FILE
import com.hippo.ehviewer.spider.SpeedTracker
import com.hippo.ehviewer.spider.SpiderDen
import com.hippo.ehviewer.spider.SpiderQueen
import com.hippo.ehviewer.spider.SpiderQueen.Companion.SPIDER_INFO_FILENAME
import com.hippo.ehviewer.spider.SpiderQueen.OnSpiderListener
import com.hippo.ehviewer.spider.completedArchive
import com.hippo.ehviewer.spider.downloadDirname
import com.hippo.ehviewer.spider.matchesIdentity
import com.hippo.ehviewer.spider.readComicInfo
import com.hippo.ehviewer.spider.readCompatFromPath
import com.hippo.ehviewer.spider.readFromCache
import com.hippo.ehviewer.spider.toSimpleTags
import com.hippo.ehviewer.spider.trustedPageCount
import com.hippo.ehviewer.util.AppConfig
import com.hippo.ehviewer.util.FileUtils
import com.hippo.ehviewer.util.insertWith
import com.hippo.ehviewer.util.runAssertingNotMainThread
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.transform
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import logcat.LogPriority
import moe.tarsin.coroutines.runSuspendCatching
import okio.Path
import okio.Path.Companion.toOkioPath
import okio.Path.Companion.toPath
import splitties.init.appCtx

object DownloadManager : OnSpiderListener, CoroutineScope {
    override val coroutineContext = Dispatchers.IO + Job()

    // All download info list
    private val allInfoList = runAssertingNotMainThread { EhDB.getAllDownloadInfo() as MutableList }

    val downloadInfoList: List<DownloadInfo>
        get() = allInfoList

    // All download info map
    private val mAllInfoMap = ConcurrentHashMap(allInfoList.associateBy { it.gid })

    // All labels without default label
    // Create the SnapshotStateList first in case the database query is time-consuming
    val labelList = mutableStateListOf<DownloadLabel>().apply {
        addAll(runAssertingNotMainThread { EhDB.getAllDownloadLabelList() })
    }

    // Store download info wait to start
    private val mWaitList = ArrayDeque<DownloadInfo>()
    private var mDownloadListener: DownloadListener? = null
    private var mCurrentTask: DownloadInfo? = null
    private var mCurrentSpider: SpiderQueen? = null

    @Volatile
    private var currentAttempt = Any()

    private val mutableNotifyFlow = MutableSharedFlow<DownloadInfo>(extraBufferCapacity = 1)
    val notifyFlow = mutableNotifyFlow.asSharedFlow()

    private val mutex = Mutex()

    // Preserve the original ordering of queue requests. Export I/O never holds this lock.
    private val queueRequestMutex = Mutex()

    internal suspend fun <T> withCachedPageExport(gid: Long, activeMessage: String, action: suspend () -> T): T = galleryWorkGate.withExport(
        gid,
        activeMessage,
        isIdle = { isGalleryIdle(gid) },
        action = action,
    )

    private suspend fun isGalleryIdle(gid: Long): Boolean = mutex.withLock {
        mCurrentTask?.gid != gid && mWaitList.none { it.gid == gid } && !getDownloadState(gid).isQueuedDownload
    }

    internal suspend fun <T> withIncrementalSources(gids: Collection<Long>, action: suspend (Set<Long>) -> T): T = galleryWorkGate.withAvailableExports(gids, ::isGalleryIdle, action)

    internal suspend fun findIncrementalSources(versions: List<GalleryVersionNode>): List<IncrementalSourceOffer> = mutex.withLock {
        versions.mapNotNull { node ->
            val info = mAllInfoMap[node.ref.gid]?.takeIf { it.token == node.ref.token } ?: return@mapNotNull null
            IncrementalSourceOffer(node, EhUtils.getSuitableTitle(info), info.state)
        }
    }

    internal suspend fun <T> withIncrementalTarget(gid: Long, action: suspend (release: () -> Unit) -> T): T = galleryWorkGate.withReleasableExport(gid, "Incremental target is in use", { isGalleryIdle(gid) }, action)

    internal suspend fun pauseIncrementalSources(authorized: Set<GalleryVersionRef>, onPaused: (Long) -> Unit) {
        val paused = mutableListOf<DownloadInfo>()
        try {
            queueRequestMutex.withLock {
                mutex.withLock {
                    for (identity in authorized.sortedBy { it.gid }) {
                        currentCoroutineContext().ensureActive()
                        val queued = mAllInfoMap[identity.gid] ?: continue
                        if (queued.token != identity.token || !queued.state.isQueuedDownload) continue
                        if (mCurrentTask !== queued && mWaitList.none { it === queued }) continue
                        withContext(NonCancellable) {
                            stopDownloadInternal(identity.gid)?.let {
                                paused += it
                                onPaused(it.gid)
                            }
                        }
                    }
                }
            }
        } finally {
            if (paused.isNotEmpty()) {
                launch {
                    paused.forEach { mutableNotifyFlow.emit(it) }
                    ensureDownload()
                }
            }
        }
        paused.forEach { SpiderQueen.awaitRetired(it.gid) }
    }

    internal suspend fun incrementalSource(ref: GalleryVersionRef, root: Path): DownloadInfo? = sortMutex.withLock {
        val item = mAllInfoMap[ref.gid]?.takeIf { it.token == ref.token } ?: return@withLock null
        val name = EhDB.getDownloadDirname(item.gid)
        if (root != downloadLocation || item.dirname != name) return@withLock null
        if (name == null) return@withLock item
        val directory = root / name
        val gidInName = name.substringBefore('-').toLongOrNull()
        item.takeIf {
            (gidInName == null || gidInName == item.gid) && directory.parent == root && directory.name == name &&
                !EhDB.directoryOwnedByAnotherDownload(name, item.gid)
        }
    }

    internal suspend fun registerIncrementalTarget(info: BaseGalleryInfo, label: String?, root: Path): DownloadInfo {
        val entry = sortMutex.withLock {
            check(root == downloadLocation && root.isDirectory)
            val existing = mAllInfoMap[info.gid]
            check(existing == null || (existing.token == info.token && existing.state != DownloadInfo.STATE_FINISH && !existing.state.isQueuedDownload))
            val mapped = EhDB.getDownloadDirname(info.gid)
            val name = mapped ?: FileUtils.sanitizeFilename("${info.gid}-${EhUtils.getSuitableTitle(info)}")
            val directory = root / name
            check(directory.parent == root && directory.name == name && !EhDB.directoryOwnedByAnotherDownload(name, info.gid))
            check(existing?.dirname == null || existing.dirname == name)
            if (directory.exists()) {
                check(directory.isDirectory)
                val local = readDirectoryIdentity(directory)
                val hasIdentityFile = directory.find(SPIDER_INFO_FILENAME) != null || directory.find(COMIC_INFO_FILE) != null
                check((local?.gid == info.gid && local.token == info.token) || (existing != null && !hasIdentityFile))
            } else {
                directory.mkdirs()
                check(directory.isDirectory) { "Download directory is unavailable" }
            }
            if (existing != null) {
                if (mapped == null) EhDB.putDownloadDirname(info.gid, name)
                existing.dirname = name
                existing
            } else {
                DownloadInfo(info.asEntity(), name).also {
                    it.label = label?.takeIf(::containLabel)
                    EhDB.putRestoredDownload(it, name)
                    allInfoList.insertWith(it, sortMode.comparator())
                    mAllInfoMap[info.gid] = it
                }
            }
        }
        mutableNotifyFlow.emit(entry)
        return entry
    }

    internal suspend fun noteIncrementalTargetPages(entry: DownloadInfo, pages: Int) {
        if (entry.pages != pages) {
            entry.pages = pages
            EhDB.putGalleryInfo(entry.galleryInfo)
        }
    }

    internal suspend fun queueIncrementalTarget(
        entry: DownloadInfo,
        target: GalleryVersionRef,
        root: Path,
        dirname: String,
        release: () -> Unit,
        onCommitted: () -> Unit,
    ): Boolean {
        val queued = queueRequestMutex.withLock {
            mutex.withLock {
                sortMutex.withLock targetCheck@{
                    val directory = root / dirname
                    if (root != downloadLocation || mAllInfoMap[target.gid] !== entry || entry.gid != target.gid ||
                        entry.token != target.token || entry.dirname != dirname || EhDB.getDownloadDirname(entry.gid) != dirname ||
                        EhDB.directoryOwnedByAnotherDownload(dirname, entry.gid) || !directory.isDirectory ||
                        entry.state.isQueuedDownload || entry.state == DownloadInfo.STATE_FINISH
                    ) {
                        return@targetCheck false
                    }
                    check(canQueueGallery(entry)) { appCtx.getString(R.string.cached_export_offline_only) }
                    currentCoroutineContext().ensureActive()
                    withContext(NonCancellable) {
                        enqueueLocked(entry)
                        release()
                        onCommitted()
                    }
                    true
                }
            }
        }
        if (queued) {
            // The scheduler obtains the queue mutex itself and belongs to DownloadManager.
            launch {
                mutableNotifyFlow.emit(entry)
                ensureDownload()
            }
        }
        return queued
    }

    private fun notifyExportBusy() {
        Handler(Looper.getMainLooper()).post {
            Toast.makeText(appCtx, R.string.cached_export_queue_busy, Toast.LENGTH_LONG).show()
        }
    }

    private suspend fun canQueueGallery(info: GalleryInfo): Boolean {
        val existing = getDownloadInfo(info.gid)?.takeIf { it.token == info.token }
        // Standard archives use the original queue fast path, including rescued GID.cbz.
        if (existing?.archiveFile != null) return true
        val dirname = existing?.dirname ?: EhDB.getDownloadDirname(info.gid)
        val state = dirname?.let { readCompatFromPath(downloadLocation / it / SPIDER_INFO_FILENAME) }?.takeIf { it.matchesIdentity(info) }
            ?: readFromCache(info.gid)?.takeIf { it.matchesIdentity(info) }
        if (state == null || state.cachedPageCount == 0) return true
        val pages = maxOf(info.pages, existing?.pages ?: 0)
        if (pages in state.cachedPageCount..100_000) {
            if (existing != null) existing.pages = pages
            return true
        }
        Handler(Looper.getMainLooper()).post {
            Toast.makeText(appCtx, R.string.cached_export_offline_only, Toast.LENGTH_LONG).show()
        }
        return false
    }

    private val sortMutex = Mutex()

    internal suspend fun snapshotSpiderInfoRefresh(): Pair<Path, List<SpiderInfoRefreshTarget>> = sortMutex.withLock {
        val root = downloadLocation
        val targets = downloadInfoList.map { item ->
            SpiderInfoRefreshTarget(item, item.token, item.dirname ?: EhDB.getDownloadDirname(item.gid), EhUtils.getSuitableTitle(item))
        }
        root to targets
    }

    internal suspend fun <T> withSpiderInfoRefreshTarget(
        root: Path,
        target: SpiderInfoRefreshTarget,
        action: suspend (Path, Boolean) -> T,
    ): T = withCachedPageExport(target.gid, "Gallery is in use") {
        sortMutex.withLock {
            val live = mAllInfoMap[target.gid] ?: throw SpiderInfoRefreshBlocked(SpiderInfoRefreshProblem.Directory)
            val name = target.dirname ?: throw SpiderInfoRefreshBlocked(SpiderInfoRefreshProblem.Directory)
            if (live !== target.registration || live.token != target.token || root != downloadLocation ||
                (live.dirname != null && live.dirname != name) || EhDB.getDownloadDirname(target.gid) != name ||
                EhDB.directoryOwnedByAnotherDownload(name, target.gid)
            ) {
                throw SpiderInfoRefreshBlocked(SpiderInfoRefreshProblem.Directory)
            }
            val directory = root / name
            if (directory.parent != root || directory.name != name || name == "." || name == ".." || !root.isDirectory) {
                throw SpiderInfoRefreshBlocked(SpiderInfoRefreshProblem.Directory)
            }
            val metadata = directory.metadataOrNull()
            if (metadata?.isDirectory == false || (metadata == null && live.state == DownloadInfo.STATE_FINISH)) {
                throw SpiderInfoRefreshBlocked(SpiderInfoRefreshProblem.Directory)
            }
            action(directory, metadata != null)
        }
    }

    private val sortMode
        get() = SortMode.from(Settings.downloadSortMode.value)

    var isInitialized by mutableStateOf(false)
        private set

    init {
        launch {
            val mode = sortMode
            if (mode != SortMode.Default) sortDownloads(mode)
            isInitialized = true
        }
    }

    fun containLabel(label: String?): Boolean {
        if (label == null) {
            return false
        }
        return labelList.any { it.label == label }
    }

    fun containDownloadInfo(gid: Long) = mAllInfoMap.containsKey(gid)

    fun getDownloadInfo(gid: Long) = mAllInfoMap[gid]

    fun getDownloadState(gid: Long): Int {
        val info = mAllInfoMap[gid]
        return info?.state ?: DownloadInfo.STATE_INVALID
    }

    fun setDownloadListener(listener: DownloadListener?) {
        mDownloadListener = listener
    }

    private suspend fun ensureDownload() {
        mutex.withLock {
            if (mCurrentTask != null) {
                // Only one download
                return
            }

            // Get download from wait list
            if (!mWaitList.isEmpty()) {
                val info = mWaitList.removeFirst()
                currentAttempt = Any()
                mCurrentTask = info
                with(info) {
                    archiveFile?.let {
                        return onFinish(pages, pages, pages, failed = false)
                    }
                    state = DownloadInfo.STATE_DOWNLOAD
                    speed = -1
                    remaining = -1
                    total = -1
                    finished = 0
                    downloaded = 0
                    legacy = -1
                }
                val spider = SpiderQueen.obtainSpiderQueen(info, SpiderQueen.MODE_DOWNLOAD)
                mCurrentSpider = spider
                spider.addOnSpiderListener(this)
                // Update in DB
                EhDB.putDownloadInfo(info)
                // Start speed count
                mSpeedReminder.start()
                // Notify start downloading
                mDownloadListener?.onStart(info)
                // Notify state update
                mutableNotifyFlow.emit(info)
                spider.startDownload()
            }
        }
    }

    private suspend fun enqueueLocked(info: DownloadInfo) {
        val previous = info.state
        withContext(NonCancellable) {
            info.state = DownloadInfo.STATE_WAIT
            try {
                EhDB.putDownloadInfo(info)
            } catch (error: Exception) {
                info.state = previous
                throw error
            }
            mWaitList.addLast(info)
        }
    }

    suspend fun startDownload(galleryInfo: BaseGalleryInfo, label: String?) {
        var queued: DownloadInfo? = null
        var history: DownloadInfo? = null
        queueRequestMutex.withLock {
            if (!galleryWorkGate.withDownload(galleryInfo.gid) {
                    if (canQueueGallery(galleryInfo)) {
                        queued = mutex.withLock queue@{
                            val existing = mAllInfoMap[galleryInfo.gid]
                            if (existing?.state?.isQueuedDownload == true) return@queue null
                            if (existing != null) {
                                enqueueLocked(existing)
                                existing
                            } else {
                                sortMutex.withLock {
                                    val info = DownloadInfo(galleryInfo.asEntity(), galleryInfo.downloadDirname())
                                    info.label = label
                                    enqueueLocked(info)
                                    allInfoList.insertWith(info, sortMode.comparator())
                                    mAllInfoMap[info.gid] = info
                                    history = info
                                    info
                                }
                            }
                        }
                    }
                }
            ) {
                notifyExportBusy()
            }
        }
        queued?.let { mutableNotifyFlow.emit(it) }
        if (queued != null) ensureDownload()
        history?.let { EhDB.putHistoryInfo(it) }
    }

    suspend fun startRangeDownload(gidList: LongArray) = queueDownloads(includeFinished = true) {
        gidList.distinct().mapNotNull(mAllInfoMap::get)
    }

    private suspend fun queueDownloads(includeFinished: Boolean, select: suspend () -> List<DownloadInfo>) {
        val queued = queueRequestMutex.withLock {
            var blocked = false
            val added = select().filter { info ->
                info.state == DownloadInfo.STATE_NONE || info.state == DownloadInfo.STATE_FAILED ||
                    (includeFinished && info.state == DownloadInfo.STATE_FINISH)
            }.mapNotNull { info ->
                var ready = false
                if (!galleryWorkGate.withDownload(info.gid) {
                        if (canQueueGallery(info)) {
                            mutex.withLock {
                                if (!info.state.isQueuedDownload) {
                                    enqueueLocked(info)
                                    ready = true
                                }
                            }
                        }
                    }
                ) {
                    blocked = true
                }
                info.takeIf { ready }
            }
            if (blocked) notifyExportBusy()
            added
        }
        queued.forEach { mutableNotifyFlow.emit(it) }
        if (queued.isNotEmpty()) ensureDownload()
    }

    @Stable
    @Composable
    fun collectDownloadState(gid: Long): State<Int> = remember {
        notifyFlow.transform { if (it.gid == gid) emit(getDownloadState(gid)) }
    }.collectAsState(getDownloadState(gid))

    @Stable
    @Composable
    fun collectContainDownloadInfo(gid: Long): State<Boolean> = remember {
        notifyFlow.transform { if (it.gid == gid) emit(containDownloadInfo(gid)) }
    }.collectAsState(containDownloadInfo(gid))

    @Stable
    @Composable
    inline fun <T> updatedDownloadInfo(info: DownloadInfo, crossinline transform: @DisallowComposableCalls DownloadInfo.() -> T): T = remember {
        notifyFlow.transform { if (it.gid == info.gid) emit(transform(it)) }
    }.collectAsState(transform(info)).value

    suspend fun startAllDownload() = queueDownloads(includeFinished = false) {
        sortMutex.withLock { allInfoList.toList() }
    }

    suspend fun addDownload(downloadInfoList: List<DownloadInfo>) = sortMutex.withLock {
        val comparator = sortMode.comparator()
        downloadInfoList.forEach { info ->
            if (containDownloadInfo(info.gid)) return@forEach

            // Ensure download state
            if (DownloadInfo.STATE_WAIT == info.state || DownloadInfo.STATE_DOWNLOAD == info.state) {
                info.state = DownloadInfo.STATE_NONE
            }

            // Add to all download list and map
            allInfoList.insertWith(info, comparator)
            mAllInfoMap[info.gid] = info

            // Save to
            EhDB.putDownloadInfo(info)
            EhDB.putDownloadArtist(info.gid, info.artistInfoList)
        }
    }

    suspend fun addDownloadLabel(downloadLabelList: List<DownloadLabel>) {
        val offset = downloadLabelList.size
        downloadLabelList.forEachIndexed { index, label ->
            if (!containLabel(label.label)) {
                label.position = index + offset
                labelList.add(EhDB.addDownloadLabel(label))
            }
        }
    }

    // The same objects are referenced by the list, GID index, and selected-item UI.
    internal suspend fun reattachDownloadDirectory(root: Path, gallery: GalleryInfo, directory: Path): Boolean = withCachedPageExport(gallery.gid, "Download is in use") {
        val info = sortMutex.withLock {
            val item = getDownloadInfo(gallery.gid) ?: return@withLock null
            if (root != downloadLocation || directory.parent != root || item.token != gallery.token) return@withLock null
            val name = directory.name
            val persisted = EhDB.getDownloadDirname(item.gid)
            if (persisted == name && item.dirname == name) return@withLock null
            if (listOfNotNull(item.dirname, persisted).any { it != name && (root / it).exists() }) return@withLock null
            if (allInfoList.any { it.gid != item.gid && it.dirname == name } || EhDB.directoryOwnedByAnotherDownload(name, item.gid)) return@withLock null
            if (!matchesDownloadDirectory(root, gallery, directory)) return@withLock null
            EhDB.putDownloadDirname(item.gid, name)
            item.dirname = name
            item
        } ?: return@withCachedPageExport false
        mutableNotifyFlow.emit(info)
        true
    }

    internal suspend fun isRedundantDirectory(root: Path, file: Path): Boolean = sortMutex.withLock {
        isUnclaimedDirectory(root, file)
    }

    private suspend fun isUnclaimedDirectory(root: Path, file: Path): Boolean {
        val gid = file.name.substringBefore('-').toLongOrNull() ?: return false
        if (root != downloadLocation || file.parent != root || !file.isDirectory) return false
        if (allInfoList.any { it.dirname == file.name } || EhDB.directoryOwnedByAnotherDownload(file.name, null)) return false
        val currentDir = getDownloadInfo(gid)?.dirname
        if (containDownloadInfo(gid) && (currentDir == null || !(root / currentDir).isDirectory)) return false
        // A provider failing to list the folder is different from a folder with no metadata.
        val children = SystemFileSystem.listOrNull(file) ?: return false
        val hasDifferentArchive = children.any { child ->
            val name = child.name
            val archiveGid = name.substringBeforeLast('.').toLongOrNull()
            archiveGid != null && archiveGid != gid && (name.endsWith(".cbz", ignoreCase = true) || name.endsWith(".zip", ignoreCase = true))
        }
        if (hasDifferentArchive) return false
        val state = children.firstOrNull { it.name == SPIDER_INFO_FILENAME }
        val comic = children.firstOrNull { it.name == COMIC_INFO_FILE }
        val identity = readDirectoryIdentity(state, comic)
        if (identity == null && (state != null || comic != null)) return false
        if (identity != null && (identity.gid != gid || containDownloadInfo(identity.gid))) return false
        return root == downloadLocation
    }

    internal suspend fun deleteRedundantDirectory(root: Path, file: Path): Boolean {
        val gid = file.name.substringBefore('-').toLongOrNull() ?: return false
        return withCachedPageExport(gid, "Download is in use") {
            sortMutex.withLock {
                if (!isUnclaimedDirectory(root, file)) return@withLock false
                file.delete()
                !file.exists()
            }
        }
    }

    internal suspend fun restoreFromDirectory(root: Path, gallery: BaseGalleryInfo, dirname: String): Boolean = withCachedPageExport(gallery.gid, "Download is in use") {
        val directory = root / dirname
        if (directory.name != dirname) return@withCachedPageExport false
        val inserted = restoreDownload(gallery, dirname) { matchesDownloadDirectory(root, gallery, directory) }
        if (inserted) {
            runSuspendCatching { SpiderDen(gallery, directory).writeComicInfo(false) }.onFailure { logcat(it) }
        }
        inserted
    }

    internal suspend fun restoreDownload(galleryInfo: BaseGalleryInfo, dirname: String, validateDirectory: suspend () -> Boolean = { true }): Boolean {
        val info = sortMutex.withLock {
            if (containDownloadInfo(galleryInfo.gid) || allInfoList.any { it.dirname == dirname } ||
                EhDB.directoryOwnedByAnotherDownload(dirname, galleryInfo.gid) || !validateDirectory()
            ) {
                return@withLock null
            }
            DownloadInfo(galleryInfo.asEntity(), dirname).also {
                it.state = DownloadInfo.STATE_NONE
                EhDB.putRestoredDownload(it, dirname)
                allInfoList.insertWith(it, sortMode.comparator())
                mAllInfoMap[galleryInfo.gid] = it
            }
        } ?: return false
        mutableNotifyFlow.emit(info)
        return true
    }

    private suspend fun matchesDownloadDirectory(root: Path, gallery: GalleryInfo, directory: Path): Boolean {
        if (root != downloadLocation || directory.parent != root || !directory.isDirectory) return false
        val identity = readDirectoryIdentity(directory) ?: return false
        return identity.gid == gallery.gid && identity.token == gallery.token && root == downloadLocation
    }

    suspend fun stopDownload(gid: Long) {
        IncrementalDownload.cancelFor(setOf(gid))
        val info = queueRequestMutex.withLock { mutex.withLock { stopDownloadInternal(gid) } }
        if (info != null) {
            // Update listener
            mutableNotifyFlow.emit(info)
            // Ensure download
            ensureDownload()
        }
    }

    suspend fun stopRangeDownload(gidList: LongArray) {
        IncrementalDownload.cancelFor(gidList.toSet())
        queueRequestMutex.withLock { mutex.withLock { stopRangeDownloadInternal(gidList) } }

        // Update listener
        gidList.mapNotNull { mAllInfoMap[it] }.forEach {
            mutableNotifyFlow.emit(it)
        }

        // Ensure download
        ensureDownload()
    }

    suspend fun stopAllDownload() {
        IncrementalDownload.cancelAndAwait()
        queueRequestMutex.withLock {
            mutex.withLock {
                // Stop all in wait list
                for (info in mWaitList) {
                    info.state = DownloadInfo.STATE_NONE
                    // Update in DB
                    EhDB.putDownloadInfo(info)

                    // Notify
                    mutableNotifyFlow.emit(info)
                }
                mWaitList.clear()

                // Stop current
                val info = stopCurrentDownloadInternal()
                info?.let { mutableNotifyFlow.emit(it) }
            }
        }
    }

    suspend fun deleteDownload(gid: Long, deleteFiles: Boolean = false) = deleteRangeDownload(longArrayOf(gid), deleteFiles)

    suspend fun deleteRangeDownload(gidList: LongArray, deleteFiles: Boolean = false) {
        val gids = gidList.toSet()
        IncrementalDownload.cancelFor(gids)
        galleryWorkGate.withRemoval(gids) {
            queueRequestMutex.withLock {
                mutex.withLock { stopRangeDownloadInternal(gidList) }
                if (deleteFiles) gids.forEach { SpiderQueen.stopSidecarWrites(it) }
                val removed = sortMutex.withLock {
                    val items = gids.mapNotNull(mAllInfoMap::get)
                    EhDB.removeDownloadInfo(items)
                    items.forEach { mAllInfoMap.remove(it.gid) }
                    allInfoList.removeAll(items.toSet())
                    items
                }
                for (info in removed) {
                    if (deleteFiles) {
                        info.downloadDir?.delete()
                        info.tempDownloadDir?.delete()
                        EhDB.removeDownloadDirname(info.gid)
                    }
                    mutableNotifyFlow.emit(info)
                }
                ensureDownload()
            }
        }
    }

    suspend fun sortDownloads(mode: SortMode) = sortMutex.withLock {
        allInfoList.sortWith(mode.comparator())
    }

    suspend fun resetAllReadingProgress() = runCatching {
        EhDB.clearProgressInfo()
    }.onFailure { logcat(it) }

    // Update in DB
    // Update listener
    // No ensureDownload
    private suspend fun stopDownloadInternal(gid: Long): DownloadInfo? {
        // Check current task
        if (mCurrentTask?.gid == gid) {
            // Stop current
            return stopCurrentDownloadInternal()
        }
        val iterator = mWaitList.iterator()
        while (iterator.hasNext()) {
            val info = iterator.next()
            if (info.gid == gid) {
                // Remove from wait list
                iterator.remove()
                // Update state
                info.state = DownloadInfo.STATE_NONE
                // Update in DB
                EhDB.putDownloadInfo(info)
                return info
            }
        }
        return null
    }

    // Update in DB
    // Update mDownloadListener
    private suspend fun stopCurrentDownloadInternal(): DownloadInfo? {
        val info = mCurrentTask
        val spider = mCurrentSpider
        // Release spider
        if (spider != null) {
            spider.removeOnSpiderListener(this@DownloadManager)
            SpiderQueen.releaseSpiderQueen(spider, SpiderQueen.MODE_DOWNLOAD)
        }
        mCurrentTask = null
        mCurrentSpider = null
        // Stop speed reminder
        mSpeedReminder.stop()
        if (info == null) {
            return null
        }

        // Update state
        info.state = DownloadInfo.STATE_NONE
        // Update in DB
        EhDB.putDownloadInfo(info)
        // Listener
        mDownloadListener?.onCancel(info)
        return info
    }

    // Update in DB
    // Update mDownloadListener
    private suspend fun stopRangeDownloadInternal(gidList: LongArray) {
        // Two way
        if (gidList.size < mWaitList.size) {
            for (element in gidList) {
                stopDownloadInternal(element)
            }
        } else {
            // Check current task
            if (mCurrentTask != null && gidList.contains(mCurrentTask!!.gid)) {
                // Stop current
                stopCurrentDownloadInternal()
            }

            // Check all in wait list
            val iterator = mWaitList.iterator()
            while (iterator.hasNext()) {
                val info = iterator.next()
                if (gidList.contains(info.gid)) {
                    // Remove from wait list
                    iterator.remove()
                    // Update state
                    info.state = DownloadInfo.STATE_NONE
                    // Update in DB
                    EhDB.putDownloadInfo(info)
                }
            }
        }
    }

    /**
     * @param label Not allow new label
     */
    suspend fun changeLabel(list: Collection<DownloadInfo>, label: String?) {
        if (null != label && !containLabel(label)) {
            logcat(TAG, LogPriority.ERROR) { "Not exits label: $label" }
            return
        }
        list.forEach {
            it.label = label
        }
        EhDB.updateDownloadInfo(list)
    }

    suspend fun addLabel(label: String?) {
        if (label == null || containLabel(label)) {
            return
        }
        labelList.add(EhDB.addDownloadLabel(DownloadLabel(label, labelList.size)))
    }

    suspend fun renameLabel(from: String, to: String) {
        val index = labelList.indexOfFirst { it.label == from }
        if (index != -1) {
            val exist = labelList.removeAt(index)
            val new = exist.copy(label = to)
            labelList.add(index, new)
            EhDB.updateDownloadLabel(new)
            sortMutex.withLock {
                allInfoList.forEach {
                    if (it.label == from) {
                        it.label = to
                    }
                }
            }
        }
    }

    suspend fun deleteLabel(label: String) {
        with(labelList) {
            val index = indexOfFirst { it.label == label }
            val item = get(index)
            EhDB.removeDownloadLabel(item)
            subList(index + 1, size).forEach {
                it.position--
            }
            removeAt(index)
        }
        sortMutex.withLock {
            allInfoList.forEach {
                if (it.label == label) {
                    it.label = null
                }
            }
        }
    }

    suspend fun readMetadataFromLocal() {
        val list = sortMutex.withLock {
            allInfoList.mapNotNull {
                val updateGallery = it.pages == 0 || it.simpleTags == null
                val updateArtist = it.artistInfoList.isEmpty()
                if (updateGallery || updateArtist) {
                    Triple(it, updateGallery, updateArtist)
                } else {
                    null
                }
            }
        }.parMapNotNull(concurrency = 5) { (info, updateGallery, updateArtist) ->
            info.downloadDir?.run {
                val localState = find(SPIDER_INFO_FILENAME)?.let { readCompatFromPath(it) }?.takeIf { it.matchesIdentity(info) }
                val comicInfo = find(COMIC_INFO_FILE)?.let { readComicInfo(it) }?.takeIf {
                    (localState?.cachedPageCount ?: 0) == 0 || it.trustedPageCount(info) != null
                }
                if (comicInfo != null) {
                    val galleryInfo = if (updateGallery) {
                        comicInfo.pageCount.takeIf { it in 1..100_000 }?.let { info.pages = it }
                        info.simpleTags = comicInfo.toSimpleTags()
                        info.galleryInfo
                    } else {
                        null
                    }

                    val artistList = if (updateArtist && comicInfo.penciller != null) {
                        info.artistInfoList = DownloadArtist.from(info.gid, comicInfo.penciller)
                        info.gid to info.artistInfoList
                    } else {
                        null
                    }

                    if (galleryInfo != null || artistList != null) {
                        galleryInfo to artistList
                    } else {
                        null
                    }
                } else if (info.pages == 0) {
                    val galleryInfo = localState?.takeIf { it.cachedPageCount == 0 && it.pages in 1..100_000 }?.run {
                        info.pages = pages
                        info.galleryInfo
                    }

                    galleryInfo?.let { it to null }
                } else {
                    null
                }
            }
        }

        val galleryInfoList = buildList {
            list.forEach { (info, artists) ->
                info?.let {
                    add(it)
                }
                artists?.let { (gid, updateList) ->
                    EhDB.putDownloadArtist(gid, updateList)
                }
            }
        }
        if (galleryInfoList.isNotEmpty()) EhDB.updateGalleryInfo(galleryInfoList)
    }

    val isIdle: Boolean
        get() = mCurrentTask == null && mWaitList.isEmpty()

    override fun onGetPages(pages: Int) {
        launch {
            mCurrentTask?.let { info ->
                info.total = pages
                mutableNotifyFlow.emit(info)
            } ?: logcat(TAG, LogPriority.ERROR) { "Current task is null, but it should not be" }
        }
    }

    override fun onFatal(error: FatalException) {
        launch {
            mDownloadListener?.onFatal(error)
            stopAllDownload()
        }
    }

    override fun onPageDownload(
        index: Int,
        contentLength: Long,
        receivedSize: Long,
        bytesRead: Int,
    ) {
        launch {
            mSpeedReminder.onDownload(index, contentLength, receivedSize, bytesRead)
        }
    }

    override fun onPageSuccess(index: Int, finished: Int, downloaded: Int, total: Int) {
        launch {
            mSpeedReminder.onDone(index)
            mCurrentTask?.let { info ->
                info.finished = finished
                info.downloaded = downloaded
                info.total = total
                mDownloadListener?.onDownload(info)
                mutableNotifyFlow.emit(info)
            } ?: logcat(TAG, LogPriority.ERROR) { "Current task is null, but it should not be" }
        }
    }

    override fun onPageFailure(
        index: Int,
        error: String?,
        finished: Int,
        downloaded: Int,
        total: Int,
    ) {
        launch {
            mSpeedReminder.onDone(index)
            mCurrentTask?.let { info ->
                info.finished = finished
                info.downloaded = downloaded
                info.total = total
                mutableNotifyFlow.emit(info)
            } ?: logcat(TAG, LogPriority.ERROR) { "Current task is null, but it should not be" }
        }
    }

    override fun onFinish(finished: Int, downloaded: Int, total: Int, failed: Boolean) {
        val attempt = currentAttempt
        launch {
            mutex.withLock {
                val info = mCurrentTask ?: return@launch
                if (attempt !== currentAttempt) return@launch
                mSpeedReminder.onFinish()
                mCurrentSpider?.let { spider ->
                    mCurrentSpider = null
                    spider.removeOnSpiderListener(DownloadManager)
                    SpiderQueen.releaseSpiderQueen(spider, SpiderQueen.MODE_DOWNLOAD)
                }
                mCurrentTask = null
                mSpeedReminder.stop()
                info.finished = finished
                info.downloaded = downloaded
                info.total = total
                info.legacy = total - finished
                info.state = if (failed) DownloadInfo.STATE_FAILED else DownloadInfo.STATE_FINISH
                EhDB.putDownloadInfo(info)
                mDownloadListener?.onFinish(info)
                mutableNotifyFlow.emit(info)
            }
            ensureDownload()
        }
    }

    interface DownloadListener {
        /**
         * Fatal error
         */
        fun onFatal(error: FatalException)

        /**
         * Start download
         */
        fun onStart(info: DownloadInfo)

        /**
         * Update download speed
         */
        fun onDownload(info: DownloadInfo)

        /**
         * Download done
         */
        fun onFinish(info: DownloadInfo)

        /**
         * Download done
         */
        fun onCancel(info: DownloadInfo)
    }

    private val mSpeedReminder = object {
        private val contentLengthMap = SparseLongArray()
        private val receivedSizeMap = SparseLongArray()
        private val tracker = SpeedTracker()
        private val mutex = Mutex()
        private var currentJob: Job? = null
        fun start() {
            if (currentJob == null) {
                currentJob = launch {
                    tracker.speedFlow().collect(::updateSpeed)
                }
            }
        }

        suspend fun stop() {
            tracker.reset()
            mutex.withLock {
                contentLengthMap.clear()
                receivedSizeMap.clear()
            }
            currentJob?.cancel()
            currentJob = null
        }

        suspend fun onDownload(index: Int, contentLength: Long, receivedSize: Long, bytesRead: Int) {
            mutex.withLock {
                contentLengthMap.put(index, contentLength)
                receivedSizeMap.put(index, receivedSize)
            }
            tracker.track(bytesRead)
        }

        suspend fun onDone(index: Int) {
            mutex.withLock {
                contentLengthMap.delete(index)
                receivedSizeMap.delete(index)
            }
        }

        suspend fun onFinish() {
            mutex.withLock {
                contentLengthMap.clear()
                receivedSizeMap.clear()
            }
        }

        private suspend fun updateSpeed(speed: Long) {
            mCurrentTask?.let { info ->
                info.speed = speed

                // Calculate remaining
                if (info.total <= 0) {
                    info.remaining = -1
                } else if (speed == 0L) {
                    info.remaining = 300L * 24L * 60L * 60L * 1000L // 300 days
                } else {
                    var downloadingCount = 0
                    var downloadingContentLengthSum = 0L
                    var totalSize = 0L
                    mutex.withLock {
                        for (i in 0..<contentLengthMap.size) {
                            val contentLength = contentLengthMap.valueAt(i)
                            val receivedSize = receivedSizeMap.valueAt(i)
                            downloadingCount++
                            downloadingContentLengthSum += contentLength
                            totalSize += contentLength - receivedSize
                        }
                    }
                    if (downloadingCount != 0) {
                        totalSize += downloadingContentLengthSum * (info.total - info.downloaded - downloadingCount) / downloadingCount
                        info.remaining = totalSize / speed * 1000
                    }
                }
                mDownloadListener?.onDownload(info)
                mutableNotifyFlow.emit(info)
            }
        }
    }

    private const val TAG = "DownloadManager"
}

var downloadLocation: Path
    get() = with(Settings) {
        if (downloadScheme != null) {
            Uri.Builder().apply {
                scheme(downloadScheme)
                encodedAuthority(downloadAuthority)
                encodedPath(downloadPath)
                encodedQuery(downloadQuery)
                encodedFragment(downloadFragment)
            }.build().toOkioPath()
        } else {
            AppConfig.defaultDownloadDir?.toOkioPath() ?: "".toPath()
        }
    }
    set(value) = with(value.toUri()) {
        Settings.edit {
            downloadScheme = scheme
            downloadAuthority = encodedAuthority
            downloadPath = encodedPath
            downloadQuery = encodedQuery
            downloadFragment = encodedFragment
        }
    }

val DownloadInfo.downloadDir get() = dirname?.let { downloadLocation / it }
val DownloadInfo.archiveFile get() = downloadDir?.run { completedArchive("$gid.cbz") ?: completedArchive("$gid.zip") }
val GalleryInfo.tempDownloadDir get() = AppConfig.externalTempPersistDir?.let { it / "$gid" }

internal val Int.isQueuedDownload get() = this == DownloadInfo.STATE_WAIT || this == DownloadInfo.STATE_DOWNLOAD
