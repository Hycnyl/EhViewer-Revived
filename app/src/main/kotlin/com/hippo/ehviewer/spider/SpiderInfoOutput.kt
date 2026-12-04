// Copyright 2026 Hycnyl. SPDX-License-Identifier: GPL-3.0-or-later
package com.hippo.ehviewer.spider

import android.os.ParcelFileDescriptor
import com.ehviewer.core.files.SystemFileSystem
import com.ehviewer.core.files.exists
import com.ehviewer.core.files.isFile
import com.ehviewer.core.files.moveTo
import com.ehviewer.core.files.openFileDescriptor
import com.ehviewer.core.files.read
import com.ehviewer.core.util.logcat
import com.hippo.ehviewer.spider.SpiderQueen.Companion.SPIDER_INFO_FILENAME
import kotlinx.io.readByteArray
import okio.Path

private fun Path.transactionMarker() = parent!! / ".ehviewer.writing"
private fun Path.previousMetadata() = parent!! / ".ehviewer.previous"

internal fun Path.readableSpiderInfoPath(): Path = if (name == SPIDER_INFO_FILENAME && !isAbsolute && parent != null && transactionMarker().exists()) {
    previousMetadata()
} else {
    this
}

/** The caller serializes access to the gallery. The gallery directory must already exist. */
internal fun SpiderInfo.writeSafely(file: Path, checkpoint: () -> Unit = {}) {
    require(file.name == SPIDER_INFO_FILENAME)
    val directory = checkNotNull(file.parent)
    val existing = readCompatFromPath(file)
    check(existing == null || (existing.gid == gid && (existing.token == token || existing.token.isEmpty()))) {
        "SpiderInfo belongs to a different gallery"
    }
    check(!(directory / rescueMarkerName(file.name)).exists()) { "SpiderInfo export is incomplete" }
    val bytes = encodeForStorage()
    val staged = directory / ".ehviewer.staging"
    try {
        checkpoint()
        writeVerifiedMetadata(staged, bytes)
        val verified = decodeSpiderInfo(staged.read { readByteArray() })
        check(verified.gid == gid && verified.token == token)
        checkpoint()
        if (file.isAbsolute) {
            staged moveTo file
        } else {
            publishSafMetadata(file, bytes, checkpoint)
        }
    } finally {
        removeMetadataFile(staged)
    }
}

private fun publishSafMetadata(file: Path, bytes: ByteArray, checkpoint: () -> Unit) {
    val marker = file.transactionMarker()
    val backup = file.previousMetadata()
    val interrupted = marker.exists()
    val previous = when {
        interrupted && backup.exists() -> backup.read { readByteArray() }
        !interrupted && file.exists() -> file.read { readByteArray() }
        else -> null
    }
    if (!interrupted) {
        if (previous != null) {
            writeVerifiedMetadata(backup, previous)
        } else {
            SystemFileSystem.delete(backup)
        }
        checkpoint()
        writeVerifiedMetadata(marker, byteArrayOf(1))
    }
    try {
        checkpoint()
        writeVerifiedMetadata(file, bytes)
        SystemFileSystem.delete(marker, mustExist = true)
    } catch (error: Throwable) {
        // If restoring fails, the marker keeps readers on the verified backup.
        runCatching {
            if (previous != null) writeVerifiedMetadata(file, previous) else SystemFileSystem.delete(file)
            SystemFileSystem.delete(marker, mustExist = true)
        }.onSuccess {
            removeMetadataFile(backup)
        }.onFailure { error.addSuppressed(it) }
        throw error
    }
    removeMetadataFile(backup)
}

private fun writeVerifiedMetadata(file: Path, bytes: ByteArray) {
    check(!file.exists() || file.isFile) { "Metadata path is not a file" }
    ParcelFileDescriptor.AutoCloseOutputStream(file.openFileDescriptor("wt")).use {
        it.write(bytes)
        if (file.isAbsolute) it.fd.sync()
    }
    check(file.read { readByteArray().contentEquals(bytes) }) { "SpiderInfo verification failed" }
}

private fun removeMetadataFile(file: Path) {
    if (file.isFile) runCatching { SystemFileSystem.delete(file) }.onFailure { logcat("SpiderInfo", it) }
}
