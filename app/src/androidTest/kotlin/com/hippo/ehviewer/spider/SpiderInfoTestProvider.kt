// Copyright 2026 Hycnyl. SPDX-License-Identifier: GPL-3.0-or-later
package com.hippo.ehviewer.spider

import android.content.ContentProvider
import android.content.ContentValues
import android.database.MatrixCursor
import android.net.Uri
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import java.io.File
import java.io.FileNotFoundException

/** A test-only SAF provider backed by a private fixture directory. */
class SpiderInfoTestProvider : ContentProvider() {
    private val root get() = File(requireNotNull(context).cacheDir, "spider-info-saf")

    @Volatile
    private var interrupted = false

    override fun onCreate() = true

    private fun resolve(uri: Uri): File {
        val parts = DocumentsContract.getDocumentId(uri).split('/')
        require(parts.firstOrNull() == "root" && parts.drop(1).none { it.isBlank() || it == ".." || it == "." })
        return parts.drop(1).fold(root) { dir, part -> File(dir, part) }
    }

    override fun query(uri: Uri, projection: Array<out String>?, selection: String?, selectionArgs: Array<out String>?, sortOrder: String?) = MatrixCursor(
        projection ?: arrayOf(Document.COLUMN_MIME_TYPE, Document.COLUMN_LAST_MODIFIED),
    ).apply {
        val file = resolve(uri)
        if (file.exists()) {
            addRow(
                columnNames.map {
                    when (it) {
                        Document.COLUMN_MIME_TYPE -> if (file.isDirectory) Document.MIME_TYPE_DIR else "application/octet-stream"
                        Document.COLUMN_DISPLAY_NAME -> file.name
                        Document.COLUMN_LAST_MODIFIED -> file.lastModified()
                        else -> null
                    }
                },
            )
        }
    }

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        val file = resolve(uri)
        if (interrupted && file.name == SpiderQueen.SPIDER_INFO_FILENAME && 'w' in mode) {
            file.writeBytes(byteArrayOf(0, 1))
            throw FileNotFoundException("Test storage interrupted after truncation")
        }
        return ParcelFileDescriptor.open(file, ParcelFileDescriptor.parseMode(mode))
    }

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle = Bundle().apply {
        when (method) {
            "reset" -> {
                interrupted = false
                root.deleteRecursively()
                check(root.mkdirs())
            }
            "interrupt" -> interrupted = true
            "resume" -> interrupted = false
            "android:createDocument" -> {
                val input = requireNotNull(extras)
                val parent = requireNotNull(input.getParcelable<Uri>("uri"))
                val name = requireNotNull(input.getString(Document.COLUMN_DISPLAY_NAME))
                check(name.isNotBlank() && name != "." && name != ".." && '/' !in name)
                val file = File(resolve(parent), name)
                check(file.createNewFile())
                val uri = DocumentsContract.buildDocumentUriUsingTree(parent, DocumentsContract.getDocumentId(parent) + "/" + name)
                putParcelable("uri", uri)
            }
            "android:deleteDocument" -> {
                val file = resolve(requireNotNull(extras?.getParcelable<Uri>("uri")))
                check(!file.exists() || file.delete())
            }
            else -> error("Unexpected provider call $method")
        }
    }

    override fun getType(uri: Uri) = "application/octet-stream"
    override fun insert(uri: Uri, values: ContentValues?): Uri? = throw UnsupportedOperationException()
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = throw UnsupportedOperationException()
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int = throw UnsupportedOperationException()

    companion object {
        const val AUTHORITY = "com.hippo.ehviewer.test.spiderinfo"
    }
}
