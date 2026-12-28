package org.fossify.gallery.helpers

import java.nio.ByteBuffer
import java.nio.ByteOrder

private const val INDEX_HEADER = 12
private const val INDEX_ENTRY = 12
private const val MAX_ENTRIES = 256
private const val MOTION_TYPE = 0x0a30
private const val MOTION_NAME = "MotionPhoto_Data"
private const val RECORD_HEADER = 8 + MOTION_NAME.length
private const val POINTER_SIZE = 12

/** Samsung Extended Format offsets count backwards from SEFH. The index and its footer are outside the clip. */
internal fun samsungMotionPhoto(length: Long, indexSize: Int, read: (Long, Int) -> ByteBuffer): MotionPhotoVideo? {
    if (indexSize !in (INDEX_HEADER + INDEX_ENTRY)..(INDEX_HEADER + MAX_ENTRIES * INDEX_ENTRY)) return null
    val start = length - 8 - indexSize
    if (start < RECORD_HEADER + POINTER_SIZE) return null
    val index = read(start, indexSize)
    if (index.getInt(0) != 0x53454648) return null // SEFH
    index.order(ByteOrder.LITTLE_ENDIAN)
    val count = index.getInt(8)
    if (count !in 1..MAX_ENTRIES || INDEX_HEADER + count * INDEX_ENTRY != indexSize) return null

    for (i in 0 until count) {
        val entry = INDEX_HEADER + i * INDEX_ENTRY
        if (index.getShort(entry + 2).toInt() != MOTION_TYPE) continue
        val offset = start - index.unsignedInt(entry + 4)
        val size = index.unsignedInt(entry + 8)
        if (offset < 2 || size < RECORD_HEADER + POINTER_SIZE || size > start - offset) return null
        return read(offset, RECORD_HEADER + POINTER_SIZE).motionRecord(offset, size)
    }
    return null
}

private fun ByteBuffer.motionRecord(offset: Long, size: Long): MotionPhotoVideo? {
    order(ByteOrder.LITTLE_ENDIAN)
    if (getShort(2).toInt() != MOTION_TYPE || getInt(4) != MOTION_NAME.length) return null
    if (String(array(), 8, MOTION_NAME.length, Charsets.US_ASCII) != MOTION_NAME) return null

    // Older cameras store MP4 directly. Newer HEIF files use a big-endian pointer into the image's mpvd box.
    order(ByteOrder.BIG_ENDIAN)
    if (getInt(RECORD_HEADER) != 0x6d707632) return MotionPhotoVideo(offset + RECORD_HEADER, size - RECORD_HEADER)
    val from = unsignedInt(RECORD_HEADER + 4)
    val bytes = unsignedInt(RECORD_HEADER + 8)
    if (from < 12 || bytes < 16 || from + bytes > offset) return null
    return MotionPhotoVideo(from, bytes)
}

private fun ByteBuffer.unsignedInt(offset: Int) = getInt(offset).toLong() and 0xffffffffL
