// Copyright 2026 Hycnyl. SPDX-License-Identifier: GPL-3.0-or-later
package com.hippo.ehviewer.download

import com.ehviewer.core.files.exists
import com.hippo.ehviewer.spider.IncrementalPage
import com.hippo.ehviewer.spider.IncrementalStorage
import com.hippo.ehviewer.spider.IndexedDownloadPages
import com.hippo.ehviewer.spider.RescueFingerprint
import com.hippo.ehviewer.spider.RescuePageName
import com.hippo.ehviewer.spider.SpiderInfo
import com.hippo.ehviewer.spider.authoritativePages
import com.hippo.ehviewer.spider.commitLocalPage
import com.hippo.ehviewer.spider.destinationOperation
import com.hippo.ehviewer.spider.hasIncrementalCachedPage
import com.hippo.ehviewer.spider.hasIncrementalLoosePage
import com.hippo.ehviewer.spider.isGalleryPageToken
import com.hippo.ehviewer.spider.localCandidate
import com.hippo.ehviewer.spider.perFilename
import com.hippo.ehviewer.spider.rescueMarkerName
import com.hippo.ehviewer.spider.withIncrementalArchive
import com.hippo.ehviewer.spider.withIncrementalCachedPage
import com.hippo.ehviewer.spider.withRescueInput
import java.io.InputStream
import okio.Path

internal data class IncrementalBook(
    val metadata: SpiderInfo,
    val files: IndexedDownloadPages,
    val pageLimit: Int = metadata.authoritativePages.takeIf { it > 0 } ?: metadata.cachedPageCount,
)
internal data class IncrementalCandidate(val gid: Long, val image: IncrementalPage)

internal fun indexReuseCandidates(
    books: List<IncrementalBook>,
    wanted: Set<String>,
    cacheAvailable: (Long, Int) -> Boolean,
): Map<String, List<IncrementalCandidate>> {
    val byFingerprint = linkedMapOf<String, MutableList<IncrementalCandidate>>()
    for ((info, files, limit) in books.sortedBy { it.metadata.gid }) {
        for (image in files.pages) {
            val token = info.pTokenMap[image.page.index] ?: continue
            if (image.page.index in 0 until limit && token in wanted) {
                byFingerprint.getOrPut(token, ::mutableListOf).add(IncrementalCandidate(info.gid, image))
            }
        }
        for ((index, token) in info.pTokenMap) {
            if (index in 0 until limit && token in wanted && cacheAvailable(info.gid, index)) {
                val cache = IncrementalPage(RescuePageName(index, ""), IncrementalStorage.Cache)
                byFingerprint.getOrPut(token, ::mutableListOf).add(IncrementalCandidate(info.gid, cache))
            }
        }
    }
    return byFingerprint.mapValues { (_, candidates) -> candidates.sortedWith(compareBy({ it.image.storage }, { it.gid }, { it.image.page.index })) }
}

internal fun countExistingTargetPages(
    gid: Long,
    total: Int,
    targetFiles: IndexedDownloadPages,
    checkpoint: () -> Unit,
): Set<Int> {
    val existing = targetFiles.pages.asSequence().filter { image ->
        checkpoint()
        image.page.index in 0 until total && (image.storage == IncrementalStorage.Archive || hasIncrementalLoosePage(image))
    }.mapTo(mutableSetOf()) { it.page.index }
    for (index in 0 until total) {
        checkpoint()
        if (index !in existing && hasIncrementalCachedPage(gid, index)) existing += index
    }
    return existing
}

/** Each destination is committed independently. A failed candidate leaves the next one eligible. */
internal fun reuseIncrementalPages(
    target: SpiderInfo,
    existing: Set<Int>,
    output: Path,
    books: List<IncrementalBook>,
    checkpoint: () -> Unit,
    validateTarget: () -> Unit,
    onPlan: (Int, Set<Long>) -> Unit,
    onCopy: (Long) -> Unit,
    onReadFailure: (Long) -> Unit,
) {
    val matches = target.pTokenMap.entries.filter { (index, token) ->
        checkpoint()
        index in 0 until target.authoritativePages && index !in existing && token.isGalleryPageToken()
    }.groupBy({ it.value }, { it.key })
    val candidates = indexReuseCandidates(books, matches.keys) { gid, index ->
        checkpoint()
        hasIncrementalCachedPage(gid, index)
    }
    val planned = candidates.keys.sumOf { matches.getValue(it).size }
    val copied = mutableSetOf<Int>()
    onPlan(planned, candidates.values.asSequence().flatten().mapTo(mutableSetOf()) { it.gid })

    fun copy(gid: Long, index: Int, extension: String, input: InputStream, fingerprint: RescueFingerprint? = null) {
        if (index in copied) return
        checkpoint()
        val destination = output / perFilename(index, extension)
        if (destinationOperation { destination.exists() || (output / rescueMarkerName(destination.name)).exists() }) return
        commitLocalPage(input, destination, extension, fingerprint, checkpoint, beforePublish = validateTarget)
        copied += index
        onCopy(gid)
    }

    for ((token, pool) in candidates) {
        for (index in matches.getValue(token)) {
            for (source in pool) {
                val path = source.image.path ?: break
                if (index in copied) break
                checkpoint()
                localCandidate(onFailure = { onReadFailure(source.gid) }) {
                    if ((path.parent!! / rescueMarkerName(path.name)).exists()) {
                        onReadFailure(source.gid)
                    } else {
                        path.withRescueInput { copy(source.gid, index, source.image.page.extension, it) }
                    }
                }
            }
        }
    }

    val archiveRequests = mutableMapOf<Long, MutableMap<String, MutableList<Int>>>()
    for ((fingerprint, pool) in candidates) {
        val pending = matches.getValue(fingerprint).filterNot { it in copied }
        if (pending.isEmpty()) continue
        for (source in pool) {
            val name = source.image.archiveName ?: continue
            archiveRequests.getOrPut(source.gid, ::linkedMapOf).getOrPut(name, ::mutableListOf).addAll(pending)
        }
    }
    for (book in books.sortedBy { it.metadata.gid }) {
        val archive = book.files.archive ?: continue
        val request = archiveRequests[book.metadata.gid] ?: continue
        if (request.values.none { targets -> targets.any { it !in copied } }) continue
        val gid = book.metadata.gid
        withIncrementalArchive(archive, request, checkpoint, stillNeeded = { it !in copied }, onFailure = { onReadFailure(gid) }) { input, extension, fingerprint, targetIndex ->
            copy(gid, targetIndex, extension, input, fingerprint)
        }
    }

    for ((token, pool) in candidates) {
        for (index in matches.getValue(token)) {
            for (source in pool) {
                if (index in copied) break
                if (source.image.storage != IncrementalStorage.Cache) continue
                checkpoint()
                val loaded = localCandidate {
                    withIncrementalCachedPage(source.gid, source.image.page.index) { extension, input -> copy(source.gid, index, extension, input) }
                }
                if (loaded == null) onReadFailure(source.gid)
            }
        }
    }
}
