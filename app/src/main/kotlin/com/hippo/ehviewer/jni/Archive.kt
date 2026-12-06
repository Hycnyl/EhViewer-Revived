package com.hippo.ehviewer.jni

import java.nio.ByteBuffer

external fun releaseByteBuffer(buffer: ByteBuffer)
external fun openArchive(fd: Int, size: Long, sortEntries: Boolean): Int
external fun extractToByteBuffer(index: Int): ByteBuffer?
external fun extractToFd(index: Int, fd: Int): Boolean
external fun getExtension(index: Int): String
external fun needPassword(): Boolean
external fun providePassword(str: String): Boolean
external fun closeArchive()

// Optional length/CRC32 pairs for each entry followed by the complete ZIP.
external fun archiveFdBatch(fdBatch: IntArray, names: Array<String>, arcFd: Int, size: Int, fingerprints: LongArray? = null)

// Independent descriptor-backed ZIP access for incremental reuse.
internal external fun openIncrementalZip(fd: Int): Long
internal external fun nextIncrementalZipEntry(handle: Long): String?
internal external fun readIncrementalZipEntry(handle: Long, buffer: ByteArray, offset: Int, length: Int): Int
internal external fun closeIncrementalZip(handle: Long)
