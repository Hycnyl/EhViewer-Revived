// Copyright 2026 Hycnyl. SPDX-License-Identifier: GPL-3.0-or-later
package com.hippo.ehviewer.client.data

import com.ehviewer.core.util.logcat
import com.hippo.ehviewer.client.EhEngine
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import moe.tarsin.coroutines.runSuspendCatching

/** The two readers share facts for an open sheet, without sharing chain expansion. */
internal class GalleryVersionData(
    private val seed: GalleryVersionSeed,
    referer: String?,
    private val requestMetadata: suspend (List<GalleryVersionRef>) -> List<GalleryVersionMetadata> = { EhEngine.getGalleryVersionMetadata(it, referer) },
    private val requestGnd: suspend (GalleryVersionRef) -> GalleryVersionCandidates = { EhEngine.getGalleryVersionCandidates(it, referer) },
) {
    private val rows = ConcurrentHashMap<GalleryVersionRef, GalleryVersionMetadata>()
    private val lists = ConcurrentHashMap<GalleryVersionRef, GalleryVersionCandidates>()
    private val gndLock = Mutex()

    suspend fun metadata(refs: List<GalleryVersionRef>): List<GalleryVersionMetadata> = requestMetadata(refs).also { result ->
        result.forEach { row ->
            val ref = row.node?.ref ?: return@forEach
            if (ref.canRequest && ref in refs && row.rowStatus == GalleryVersionRowStatus.VALID) rows[ref] = row
        }
    }

    suspend fun gnd(first: GalleryVersionRef): GalleryVersionCandidates = gndLock.withLock {
        lists[first]?.let { return@withLock it }
        requestGnd(first).also { if (it.found) lists[first] = it }
    }

    private fun firstOf(ref: GalleryVersionRef): GalleryVersionRef? {
        val first = rows[ref]?.first?.ref ?: return null
        return first.takeIf { it.canRequest }
            ?: sequenceOf(seed.viewed.ref, ref).plus(rows.keys.asSequence()).filter { it.gid == first.gid && it.canRequest }.distinct().singleOrNull()
    }

    private fun knownFirst(target: GalleryVersionRef): GalleryVersionRef? {
        firstOf(target)?.let { return it }
        val viewed = seed.viewed.ref
        val first = firstOf(viewed) ?: return null
        val viewedRow = rows[viewed]
        return first.takeIf {
            target == first || target == viewed || target == viewedRow?.latest?.ref || target == viewedRow?.node?.parent?.ref ||
                seed.newer.any { node -> node.ref == target } || lists[first]?.items?.any { node -> node.ref == target } == true
        }
    }

    suspend fun incrementalCandidates(target: GalleryVersionRef): List<GalleryVersionNode> {
        if (!target.canRequest) return emptyList()
        val first = knownFirst(target) ?: run {
            if (!rows.containsKey(target)) metadata(listOf(target))
            knownFirst(target)
        } ?: return emptyList()

        val items = if (first == seed.viewed.ref && seed.newer.isNotEmpty()) {
            seed.newer
        } else {
            runSuspendCatching { gnd(first) }.onFailure { logcat("IncrementalDownload", it) }.getOrNull()?.items.orEmpty()
        }
        return (listOf(GalleryVersionNode(first)) + items)
            .filter { it.ref.canRequest && it.ref.gid != target.gid }
            .groupBy { it.ref.gid }
            .values.mapNotNull { versions ->
                val node = versions.distinctBy { it.ref }.singleOrNull() ?: return@mapNotNull null
                rows[node.ref]?.node ?: node
            }
    }
}
