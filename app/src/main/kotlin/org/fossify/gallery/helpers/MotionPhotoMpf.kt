package org.fossify.gallery.helpers

import java.nio.ByteBuffer
import java.nio.ByteOrder

private const val TIFF_HEADER_SIZE = 8
private const val TIFF_LITTLE_ENDIAN = 0x4949
private const val TIFF_BIG_ENDIAN = 0x4d4d
private const val TIFF_MAGIC = 42
private const val TIFF_UNDEFINED = 7
private const val IFD_ENTRY_SIZE = 12
private const val IFD_COUNT = 4
private const val IFD_VALUE = 8
private const val MP_ENTRY_TAG = 0xb002
private const val MP_ENTRY_SIZE = 16
private const val MP_IMAGE_SIZE = 4
private const val MP_IMAGE_OFFSET = 8
private const val MIN_JPEG_SIZE = 4 // SOI and EOI markers

/** Xiaomi Ultra HDR can keep its MP index even if an editor strips the XMP motion photo directory. */
internal fun ByteBuffer.mpfImageEnd(): Long? {
    if (limit() < TIFF_HEADER_SIZE) return null
    val order = when (getShort(0).toInt()) {
        TIFF_LITTLE_ENDIAN -> ByteOrder.LITTLE_ENDIAN
        TIFF_BIG_ENDIAN -> ByteOrder.BIG_ENDIAN
        else -> return null
    }
    // Never change byte order on the reader's shared header buffer.
    val tiff = duplicate().order(order)
    if (tiff.getShort(2).toInt() != TIFF_MAGIC) return null
    return tiff.imageEndFromDirectory(tiff.getInt(Int.SIZE_BYTES))
}

private fun ByteBuffer.imageEndFromDirectory(directory: Int): Long? {
    if (directory !in TIFF_HEADER_SIZE..limit() - 2) return null
    val count = getShort(directory).toUShort().toInt()
    if (count > (limit() - directory - 2) / IFD_ENTRY_SIZE) return null
    for (i in 0 until count) {
        val entry = directory + 2 + i * IFD_ENTRY_SIZE
        if (getShort(entry).toUShort().toInt() == MP_ENTRY_TAG && getShort(entry + 2).toInt() == TIFF_UNDEFINED) {
            return secondaryImageEnd(getInt(entry + IFD_VALUE), getInt(entry + IFD_COUNT))
        }
    }
    return null
}

private fun ByteBuffer.secondaryImageEnd(table: Int, bytes: Int): Long? {
    if (table !in TIFF_HEADER_SIZE..limit()) return null
    if (bytes !in (2 * MP_ENTRY_SIZE)..(limit() - table) || bytes % MP_ENTRY_SIZE != 0) return null
    // Entry zero is the primary JPEG. Secondary offsets are relative to the TIFF header.
    var end = 0L
    for (entry in table + MP_ENTRY_SIZE until table + bytes step MP_ENTRY_SIZE) {
        val size = getInt(entry + MP_IMAGE_SIZE).toUInt().toLong()
        val offset = getInt(entry + MP_IMAGE_OFFSET).toUInt().toLong()
        if (size < MIN_JPEG_SIZE || offset < limit()) return null
        end = maxOf(end, offset + size)
    }
    return end
}
