package org.fossify.gallery.helpers

import java.nio.ByteBuffer
import java.nio.ByteOrder

internal const val SEF_FOOTER = 8
private const val INDEX_HEADER = 12
private const val INDEX_ENTRY = 12
private const val INDEX_COUNT = 8
private const val ENTRY_OFFSET = 4
private const val ENTRY_SIZE = 8
private const val MAX_ENTRIES = 256
private const val MOTION_TYPE = 0x0a30
private const val MOTION_NAME = "MotionPhoto_Data"
private const val NAME_OFFSET = 8
private const val RECORD_HEADER = NAME_OFFSET + MOTION_NAME.length
private const val POINTER_SIZE = 12
private const val MIN_FILE_TYPE_BOX = 16

/** Samsung Extended Format offsets count backwards from SEFH. The index and its footer are outside the clip. */
internal fun samsungMotionPhoto(length: Long, indexSize: Int, read: (Long, Int) -> ByteBuffer): MotionPhotoVideo? {
    if (indexSize !in (INDEX_HEADER + INDEX_ENTRY)..(INDEX_HEADER + MAX_ENTRIES * INDEX_ENTRY)) return null
    val start = length - SEF_FOOTER - indexSize
    if (start < RECORD_HEADER + POINTER_SIZE) return null
    val index = read(start, indexSize).order(ByteOrder.LITTLE_ENDIAN)
    val entry = index.motionEntry() ?: return null
    val offset = start - index.unsignedInt(entry + ENTRY_OFFSET)
    val size = index.unsignedInt(entry + ENTRY_SIZE)
    if (offset < 2 || size < RECORD_HEADER + POINTER_SIZE || size > start - offset) return null
    return read(offset, RECORD_HEADER + POINTER_SIZE).motionRecord(offset, size)
}

private fun ByteBuffer.motionEntry(): Int? {
    if (fourCC(0) != "SEFH") return null
    val count = getInt(INDEX_COUNT)
    if (count !in 1..MAX_ENTRIES || INDEX_HEADER + count * INDEX_ENTRY != limit()) return null
    for (entry in INDEX_HEADER until limit() step INDEX_ENTRY) {
        if (getShort(entry + 2).toInt() == MOTION_TYPE) return entry
    }
    return null
}

private fun ByteBuffer.motionRecord(offset: Long, size: Long): MotionPhotoVideo? {
    order(ByteOrder.LITTLE_ENDIAN)
    if (getShort(2).toInt() != MOTION_TYPE || getInt(Int.SIZE_BYTES) != MOTION_NAME.length) return null
    if (String(array(), NAME_OFFSET, MOTION_NAME.length, Charsets.US_ASCII) != MOTION_NAME) return null

    // Older cameras store MP4 directly. Newer HEIF files use a big-endian pointer into the image's mpvd box.
    if (fourCC(RECORD_HEADER) != "mpv2") return MotionPhotoVideo(offset + RECORD_HEADER, size - RECORD_HEADER)
    return order(ByteOrder.BIG_ENDIAN).motionPointer(offset)
}

private fun ByteBuffer.motionPointer(recordStart: Long): MotionPhotoVideo? {
    val from = unsignedInt(RECORD_HEADER + Int.SIZE_BYTES)
    val bytes = unsignedInt(RECORD_HEADER + 2 * Int.SIZE_BYTES)
    if (from < POINTER_SIZE || bytes < MIN_FILE_TYPE_BOX || from + bytes > recordStart) return null
    return MotionPhotoVideo(from, bytes)
}

private fun ByteBuffer.unsignedInt(offset: Int) = getInt(offset).toUInt().toLong()
