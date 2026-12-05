// Copyright 2026 Hycnyl. SPDX-License-Identifier: GPL-3.0-or-later
package com.hippo.ehviewer.download

import com.ehviewer.core.database.model.DownloadInfo
import com.hippo.ehviewer.client.data.GalleryVersionLink
import com.hippo.ehviewer.client.data.GalleryVersionLoader
import com.hippo.ehviewer.client.data.GalleryVersionMetadata
import com.hippo.ehviewer.client.data.GalleryVersionNode
import com.hippo.ehviewer.client.data.GalleryVersionRef
import com.hippo.ehviewer.client.data.GalleryVersionSeed
import com.hippo.ehviewer.client.data.relatedVersionRefs
import com.hippo.ehviewer.spider.IncrementalPage
import com.hippo.ehviewer.spider.IncrementalStorage
import com.hippo.ehviewer.spider.IndexedDownloadPages
import com.hippo.ehviewer.spider.RescuePageName
import com.hippo.ehviewer.spider.SpiderInfo
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class IncrementalReuseTest {
    private fun ref(gid: Long) = GalleryVersionRef(gid, gid.toString(16).padStart(10, '0'))

    private fun node(gid: Long, previous: Long?, verified: Boolean = true) = GalleryVersionNode(
        ref(gid),
        parent = previous?.let { GalleryVersionLink.to(ref(it)) } ?: GalleryVersionLink.None,
        parentVerified = verified,
    )

    @Test
    fun verifiedParentPathsAllowBothDirectionsAndSkipUnverifiedBranches() {
        val chain = listOf(node(1, null), node(3, 1), node(5, 3), node(7, 5), node(9, 7, verified = false)).associateBy { it.ref.gid }
        assertEquals(listOf(ref(1), ref(3), ref(5)), relatedVersionRefs(chain, ref(7)))
        assertEquals(listOf(ref(3), ref(5), ref(7)), relatedVersionRefs(chain, ref(1)))
        assertTrue(relatedVersionRefs(chain, ref(9)).isEmpty())
        assertTrue(relatedVersionRefs(chain + (1L to node(1, 7)), ref(5)).isEmpty())
    }

    @Test
    fun fingerprintIndexKeepsCandidatesInStorageOrderAndRespectsAuthoritativeBounds() {
        val token = "0123456789"
        val book1 = IncrementalBook(
            SpiderInfo(10, ref(10).token!!, 600, mutableMapOf(0 to token, 649 to token)),
            IndexedDownloadPages(
                10,
                listOf(
                    IncrementalPage(RescuePageName(0, "png"), IncrementalStorage.Archive, archiveName = "00000001.png"),
                    IncrementalPage(RescuePageName(649, "png"), IncrementalStorage.Loose),
                ),
                null,
            ),
        )
        val book2 = IncrementalBook(
            SpiderInfo(11, ref(11).token!!, 2, mutableMapOf(1 to token)),
            IndexedDownloadPages(11, listOf(IncrementalPage(RescuePageName(1, "webp"), IncrementalStorage.Loose)), null),
        )
        val candidates = indexReuseCandidates(listOf(book1, book2), setOf(token)) { gid, index -> gid == 10L && index == 0 }.getValue(token)
        assertEquals(listOf(11L, 10L, 10L), candidates.map { it.gid })
        assertEquals(listOf(IncrementalStorage.Loose, IncrementalStorage.Archive, IncrementalStorage.Cache), candidates.map { it.image.storage })
        assertEquals(listOf(1, 0, 0), candidates.map { it.image.page.index })
    }

    @Test
    fun reservationsSkipActiveSourcesAndLeaveOtherQueuesAvailable() = runBlocking {
        val gate = GalleryWorkGate()
        val reader = Job()
        gate.observe(2L, reader)
        try {
            gate.withAvailableExports(listOf(3L, 2L, 1L), isIdle = { it != 3L }) { available ->
                assertEquals(setOf(1L), available)
                assertFalse(gate.withDownload(1L) { error("Exclusive work is held") })
                assertTrue(gate.withDownload(4L) {})
            }
            assertTrue(gate.withDownload(1L) {})
        } finally {
            reader.complete()
        }
    }

    @Test
    fun expansionSharesInFlightMetadataAndKeepsTheCollapsedView() = runBlocking {
        val first = node(1, null).copy(metadataLoaded = true)
        val middle = node(3, 1).copy(metadataLoaded = true)
        val tip = node(5, 3).copy(metadataLoaded = true)
        val rows = listOf(first, middle, tip).associateBy { it.ref }
        val entered = CompletableDeferred<Unit>()
        val allow = CompletableDeferred<Unit>()
        val batches = mutableListOf<List<GalleryVersionRef>>()
        val loader = GalleryVersionLoader(
            GalleryVersionSeed(first.copy(metadataLoaded = false), listOf(middle, tip).map { GalleryVersionNode(it.ref) }),
            fetch = { refs ->
                batches += refs
                if (middle.ref in refs) {
                    entered.complete(Unit)
                    allow.await()
                }
                refs.map { GalleryVersionMetadata(it.gid, rows.getValue(it), GalleryVersionLink.to(first.ref), GalleryVersionLink.to(tip.ref)) }
            },
        )
        loader.loadKeys()
        assertEquals(listOf(1L, 5L), loader.state.value.visibleNodes(expanded = false).map { it.ref.gid })
        withTimeout(5_000) {
            val analysis = async { loader.expand() }
            entered.await()
            val expansion = async(start = CoroutineStart.UNDISPATCHED) { loader.expand() }
            analysis.cancelAndJoin()
            allow.complete(Unit)
            val chain = expansion.await()
            assertTrue(chain.traceComplete)
            assertEquals(listOf(1L, 5L), chain.visibleNodes(expanded = false).map { it.ref.gid })
            assertEquals(listOf(1L, 3L, 5L), chain.visibleNodes(expanded = true).map { it.ref.gid })
            assertEquals(1, batches.count { middle.ref in it })
            assertSame(chain, loader.expand())
        }
    }

    @Test
    fun handoffReleasesOnlyItsOwnClaimAndAdmitsReadersAfterQueueCommit() = runBlocking {
        val gate = GalleryWorkGate()
        var queued = false
        var started = false
        withTimeout(5_000) {
            gate.withReleasableExport(1L, "busy", isIdle = { true }) { release ->
                val reader = async(start = CoroutineStart.UNDISPATCHED) {
                    gate.withReader(1L) {
                        assertTrue(queued)
                        started = true
                    }
                }
                assertFalse(started)
                assertFalse(gate.withDownload(1L) { error("Premature queue entry") })
                queued = true
                release()
                gate.withRemoval(listOf(1L)) {
                    release()
                    assertFalse(gate.withDownload(1L) { error("The new removal claim was released") })
                }
                reader.await()
                assertTrue(started)
            }
        }
    }

    @Test
    fun pauseAuthorizationIsLimitedToOriginalActiveIdentities() {
        val waiting = IncrementalSourceOffer(node(1, null), "Waiting", DownloadInfo.STATE_WAIT)
        val idle = IncrementalSourceOffer(node(3, 1), "Idle", DownloadInfo.STATE_NONE)
        val running = IncrementalSourceOffer(node(5, 3), "Running", DownloadInfo.STATE_DOWNLOAD)
        val selected = setOf(waiting.ref, idle.ref, running.ref.copy(token = "123456789a"))
        assertEquals(setOf(waiting.ref), authorizedIncrementalPauses(listOf(waiting, idle, running), selected))
    }
}
