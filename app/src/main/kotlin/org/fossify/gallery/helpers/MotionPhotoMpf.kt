package org.fossify.gallery.helpers

import java.nio.ByteBuffer
import java.nio.ByteOrder

private const val TIFF_HEADER_SIZE = 8
private const val IFD_ENTRY_SIZE = 12
private const val MP_ENTRY_TAG = 0xb002
private const val MP_ENTRY_SIZE = 16

/** Xiaomi Ultra HDR can keep its MP index even if an editor strips the XMP motion photo directory. */
internal fun ByteBuffer.mpfImageEnd(): Long? {
    if (limit() < TIFF_HEADER_SIZE) return null
    val order = when (getShort(0).toInt()) {
        0x4949 -> ByteOrder.LITTLE_ENDIAN
        0x4d4d -> ByteOrder.BIG_ENDIAN
        else -> return null
    }
    // Never change byte order on the reader's shared header buffer.
    val tiff = duplicate().order(order)
    if (tiff.getShort(2).toInt() != 42) return null
    val directory = tiff.getInt(4)
    if (directory !in TIFF_HEADER_SIZE..limit() - 2) return null
    val count = tiff.getShort(directory).toInt() and 0xffff
    if (count > (limit() - directory - 2) / IFD_ENTRY_SIZE) return null
    for (i in 0 until count) {
        val entry = directory + 2 + i * IFD_ENTRY_SIZE
        if (tiff.getShort(entry).toInt() and 0xffff == MP_ENTRY_TAG && tiff.getShort(entry + 2).toInt() == 7) {
            return tiff.secondaryImageEnd(tiff.getInt(entry + 8), tiff.getInt(entry + 4))
        }
    }
    return null
}

private fun ByteBuffer.secondaryImageEnd(table: Int, bytes: Int): Long? {
    if (table !in TIFF_HEADER_SIZE..limit() || bytes !in (2 * MP_ENTRY_SIZE)..(limit() - table) || bytes % MP_ENTRY_SIZE != 0) return null
    // Entry zero is the primary JPEG. Secondary offsets are relative to the TIFF header.
    var end = 0L
    for (entry in table + MP_ENTRY_SIZE until table + bytes step MP_ENTRY_SIZE) {
        val size = getInt(entry + 4).toLong() and 0xffffffffL
        val offset = getInt(entry + 8).toLong() and 0xffffffffL
        if (size < 4 || offset < limit()) return null
        end = maxOf(end, offset + size)
    }
    return end
}
