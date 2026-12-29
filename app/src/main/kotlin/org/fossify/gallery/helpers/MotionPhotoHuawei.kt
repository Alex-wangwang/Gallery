package org.fossify.gallery.helpers

import java.nio.ByteBuffer

private const val FOOTER_SIZE = 40
private const val LENGTH_FIELD_SIZE = 20
private const val MIN_FILE_TYPE_BOX = 16
private val VIDEO_LENGTH = Regex("LIVE_([0-9]+) *")

/** Huawei's LIVE_ length counts backwards from the 40-byte footer, including optional extension records. */
internal fun huaweiMotionPhoto(length: Long, read: (Long, Int) -> ByteBuffer): MotionPhotoVideo? {
    val end = length - FOOTER_SIZE
    if (end < MIN_FILE_TYPE_BOX) return null
    val field = read(length - LENGTH_FIELD_SIZE, LENGTH_FIELD_SIZE)
    val text = String(field.array(), 0, LENGTH_FIELD_SIZE, Charsets.US_ASCII)
    val size = VIDEO_LENGTH.matchEntire(text)?.groupValues?.get(1)?.toLongOrNull() ?: return null
    if (size < MIN_FILE_TYPE_BOX || size > end - MIN_FILE_TYPE_BOX) return null
    return MotionPhotoVideo(end - size, size)
}
