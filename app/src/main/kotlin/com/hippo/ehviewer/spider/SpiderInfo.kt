package com.hippo.ehviewer.spider

import com.ehviewer.core.files.metadataOrNull
import com.ehviewer.core.files.read
import com.ehviewer.core.files.write
import com.ehviewer.core.model.GalleryInfo
import com.ehviewer.core.model.GalleryPreview
import com.ehviewer.core.util.logcat
import com.hippo.ehviewer.coil.edit
import com.hippo.ehviewer.coil.existingDataFiles
import com.hippo.ehviewer.coil.read
import com.hippo.ehviewer.ktbuilder.diskCache
import com.hippo.ehviewer.legacy.readLegacySpiderInfo
import kotlinx.io.readByteArray
import kotlinx.serialization.Serializable
import kotlinx.serialization.cbor.Cbor
import kotlinx.serialization.decodeFromByteArray
import kotlinx.serialization.encodeToByteArray
import okio.Path
import okio.Path.Companion.toOkioPath
import splitties.init.appCtx

@Serializable
class SpiderInfo(
    val gid: Long,

    val token: String,

    val pages: Int,

    val pTokenMap: MutableMap<Int, String> = hashMapOf(),

    var previewPerPage: Int = -1,

    // Rescue-only reading range, not an authoritative gallery total. Legacy clients see
    // pages=0 on disk, rather than mistaking this bound for a completed gallery.
    val cachedPageCount: Int = 0,
)

private val cbor = Cbor {
    ignoreUnknownKeys = true
}

internal fun SpiderInfo.encodeForStorage(): ByteArray {
    val stored = if (cachedPageCount > 0) SpiderInfo(gid, token, 0, pTokenMap, previewPerPage, cachedPageCount) else this
    return cbor.encodeToByteArray(stored)
}

internal fun decodeSpiderInfo(bytes: ByteArray): SpiderInfo = cbor.decodeFromByteArray(bytes)

fun SpiderInfo.write(file: Path) {
    val bytes = encodeForStorage()
    file.write { write(bytes) }
}

internal val SpiderInfo.authoritativePages: Int
    get() = pages.takeIf { cachedPageCount == 0 && it in 1..MAX_RESCUE_PAGES } ?: 0

internal fun SpiderInfo.mergeMissingFrom(older: SpiderInfo?): SpiderInfo {
    val compatible = older?.takeIf {
        it.gid == gid && it.token == token &&
            (authoritativePages == 0 || it.authoritativePages == 0 || it.authoritativePages == authoritativePages) &&
            (it.authoritativePages == 0 || it.authoritativePages >= cachedPageCount)
    }
    val total = authoritativePages.takeIf { it > 0 } ?: compatible?.authoritativePages ?: 0
    val localRange = if (total > 0) 0 else rescuePageCount(cachedPageCount, compatible?.cachedPageCount ?: 0)
    val limit = rescuePageCount(total, localRange).takeIf { it > 0 } ?: MAX_RESCUE_PAGES
    val tokens = hashMapOf<Int, String>()
    compatible?.pTokenMap?.forEach { (index, token) ->
        if (index in 0 until limit && token.isGalleryPageToken()) tokens[index] = token
    }
    pTokenMap.forEach { (index, token) ->
        if (index in 0 until limit && token.isGalleryPageToken()) tokens[index] = token
    }
    val previews = previewPerPage.takeIf { it in 1..MAX_RESCUE_PAGES } ?: compatible?.previewPerPage ?: -1
    return SpiderInfo(gid, token, total, tokens, previews, localRange)
}

internal fun SpiderInfo.forLocalReading(info: GalleryInfo): SpiderInfo {
    if (cachedPageCount == 0) return this
    require(cachedPageCount in 1..MAX_RESCUE_PAGES)
    val verified = info.pages.takeIf { it in cachedPageCount..MAX_RESCUE_PAGES }
    return SpiderInfo(gid, token, verified ?: cachedPageCount, pTokenMap, previewPerPage, if (verified == null) cachedPageCount else 0)
}

fun SpiderInfo.saveToCache(): Boolean = runCatching {
    val key = gid.toString()
    val bytes = encodeForStorage()
    spiderInfoCache.edit(key) {
        data.write { write(bytes) }
    } && spiderInfoCache.read(key) {
        data.read { readByteArray().contentEquals(bytes) }
    } == true
}.onFailure { logcat(it) }.getOrDefault(false)

private val spiderInfoCache by lazy {
    diskCache {
        directory(appCtx.cacheDir.toOkioPath() / "spider_info_v2_1")
        maxSizeBytes(1024L * 1024 * 1024)
    }
}

private fun readCachedSpiderInfo(gid: Long): Pair<SpiderInfo, Long>? = spiderInfoCache.read(gid.toString()) {
    runCatching {
        data.read { decodeSpiderInfo(readByteArray()) } to (data.metadataOrNull()?.lastModifiedAtMillis ?: 0)
    }.onFailure { logcat(it) }.getOrNull()
}

fun readFromCache(gid: Long): SpiderInfo? = readCachedSpiderInfo(gid)?.first

fun readCompatFromPath(file: Path): SpiderInfo? {
    val source = file.readableSpiderInfoPath()
    return runCatching {
        source.read { decodeSpiderInfo(readByteArray()) }
    }.getOrNull() ?: runCatching {
        source.readLegacySpiderInfo()
    }.getOrNull()
}

internal fun readMergedSpiderInfo(gid: Long, token: String, file: Path?): SpiderInfo? {
    val local = file?.let(::readCompatFromPath)?.takeIf { it.gid == gid && it.token == token }
    val cached = runCatching { readCachedSpiderInfo(gid) }.onFailure { logcat("SpiderInfo", it) }.getOrNull()
        ?.takeIf { (info, _) -> info.gid == gid && info.token == token }
    if (local == null) return cached?.first?.mergeMissingFrom(null)
    val localTime = file.readableSpiderInfoPath().metadataOrNull()?.lastModifiedAtMillis ?: 0L
    val newer = cached?.takeIf { (info, time) ->
        time > localTime &&
            (local.authoritativePages == 0 || info.authoritativePages == 0 || info.authoritativePages == local.authoritativePages) &&
            (info.authoritativePages == 0 || info.authoritativePages >= local.cachedPageCount)
    }?.first
    return newer?.mergeMissingFrom(local) ?: local.mergeMissingFrom(cached?.first)
}

internal fun readCachedSpiderPageCounts(checkpoint: () -> Unit): Map<Long, Int> = buildMap {
    for (file in spiderInfoCache.existingDataFiles()) {
        checkpoint()
        val info = runCatching { file.read { cbor.decodeFromByteArray<SpiderInfo>(readByteArray()) } }.getOrNull() ?: continue
        if (info.gid > 0) put(info.gid, maxOf(get(info.gid) ?: 0, rescuePageCount(info.pages, info.cachedPageCount)))
    }
}

internal fun previewPageCapacity(previews: List<GalleryPreview>, page: Int): Int? {
    val positions = previews.mapTo(sortedSetOf()) { it.position }
    val first = positions.firstOrNull() ?: return null
    if (first < 0 || positions.last() - first + 1 != positions.size) return null
    return if (page == 0) {
        positions.size.takeIf { first == 0 }
    } else {
        (first / page).takeIf { first % page == 0 && it >= positions.size }
    }
}

private val galleryPageToken = Regex("[0-9a-f]{10}")

internal fun String.isGalleryPageToken(): Boolean = galleryPageToken.matches(this)
