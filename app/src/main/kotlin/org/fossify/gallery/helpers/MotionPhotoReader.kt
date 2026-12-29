package org.fossify.gallery.helpers

import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel

/** The MP4 byte range, relative to the start of the photo. */
internal data class MotionPhotoVideo(val offset: Long, val length: Long)

/** A provider may expose just one slice of a larger file. All offsets below are relative to that slice. */
internal class MotionPhotoReader(
    private val channel: FileChannel,
    private val start: Long = 0,
    private val length: Long = channel.size() - start,
) {
    private val header = ByteBuffer.allocate(HEADER_SIZE)
    private val mp4 = MotionPhotoMp4 { position, size -> read(position, size) }

    fun findVideo(allowScan: Boolean = false): MotionPhotoVideo? {
        if (start < 0 || length < HEADER_SIZE || length > channel.size() - start) return null
        val first = read(0, HEADER_SIZE)
        val jpeg = first.getShort(0) == JPEG_SOI
        if (!jpeg && !first.isHeif()) return null

        val tail = read(length - SEF_FOOTER, SEF_FOOTER)
        val hasSef = tail.fourCC(Int.SIZE_BYTES) == "SEFT"
        // A valid MP4 payload can also end with JPEG's EOI bytes.
        val canScan = allowScan && !hasSef
        if (hasSef) {
            // Samsung may put a short AutoPlay preview before the full clip. Never scan into that preview.
            val indexSize = Integer.reverseBytes(tail.getInt(0))
            val clip = samsungMotionPhoto(length, indexSize) { offset, size -> read(offset, size) }
            if (clip != null) mp4.videoAt(clip.offset, clip.offset + clip.length)?.let { return it }
        }
        return if (jpeg) jpegVideo(canScan) else mp4.heifVideo(length)
    }

    private fun ByteBuffer.isHeif() = fourCC(Int.SIZE_BYTES) == "ftyp" && fourCC(2 * Int.SIZE_BYTES) in HEIF_BRANDS

    private fun huaweiVideo(): MotionPhotoVideo? {
        val clip = huaweiMotionPhoto(length) { offset, size -> read(offset, size) } ?: return null
        return mp4.videoAt(clip.offset, clip.offset + clip.length)
    }

    private fun jpegVideo(allowScan: Boolean): MotionPhotoVideo? {
        huaweiVideo()?.let { return it }
        var position = 2L
        var indexedEnd: Long? = null
        // Skip EXIF thumbnails, ICC profiles and unrelated APP segments without loading them.
        var segments = 0
        while (segments < MAX_SEGMENTS && position <= length - JPEG_HEADER) {
            val marker = read(position, JPEG_HEADER)
            val type = marker.getShort(0).toUShort().toInt()
            if (type == JPEG_SOS || type == JPEG_EOI) {
                return afterJpegHeader(indexedEnd, position + 2, allowScan)
            }
            val size = marker.getShort(2).toUShort().toInt()
            if (type !in JPEG_MARKERS || size < 2 || size > length - position - 2) break
            val data = position + JPEG_HEADER
            when (type) {
                JPEG_APP1 -> xmpVideo(data, size - 2)?.let { return it }
                JPEG_APP2 -> indexedEnd = indexedEnd ?: mpfEnd(data, size - 2)
            }
            position += 2 + size
            segments++
        }
        return null
    }

    private fun mpfEnd(data: Long, size: Int): Long? {
        if (size <= Int.SIZE_BYTES || read(data, Int.SIZE_BYTES).getInt(0) != MPF_SIGNATURE) return null
        val tiff = data + Int.SIZE_BYTES
        return read(tiff, size - Int.SIZE_BYTES).mpfImageEnd()?.plus(tiff)
    }

    private fun afterJpegHeader(end: Long?, minimum: Long, allowScan: Boolean): MotionPhotoVideo? {
        // Prefer valid XMP even when the MP index appeared earlier in the JPEG header.
        if (end != null && end in minimum..length - HEADER_SIZE && read(end - 2, 2).getShort(0) == JPEG_EOI.toShort()) {
            mp4.videoAt(end, length)?.let { return it }
        }
        return if (allowScan) scanVideo(minimum) else null
    }

    private fun xmpVideo(data: Long, size: Int): MotionPhotoVideo? {
        if (size <= XMP_HEADER.size || !read(data, XMP_HEADER.size).array().contentEquals(XMP_HEADER)) return null
        val count = size - XMP_HEADER.size
        val xmp = String(read(data + XMP_HEADER.size, count).array(), 0, count, Charsets.UTF_8)
        for (videoLength in videoLengths(xmp)) {
            val from = length - videoLength
            if (videoLength > 0 && from >= data + size) mp4.videoAt(from, length)?.let { return it }
        }
        return null
    }

    private fun videoLengths(xmp: String): Sequence<Long> = sequence {
        // Xiaomi may store an HDR gain map before the video. Only the video item's length counts from EOF.
        for (item in ITEM.findAll(xmp)) {
            if (VIDEO_ITEM.containsMatchIn(item.value)) {
                ITEM_LENGTH.find(item.value)?.groupValues?.get(1)?.toLongOrNull()?.let { yield(it) }
            }
        }
        MICRO_VIDEO_OFFSET.find(xmp)?.groupValues?.get(1)?.toLongOrNull()?.let { yield(it) }
    }

    // Some exports strip the XMP or leave a stale offset. Only the opened photo gets this bounded fallback.
    private fun scanVideo(minOffset: Long): MotionPhotoVideo? {
        var position = maxOf(minOffset, length - SCAN_LIMIT)
        val block = ByteBuffer.allocate(SCAN_BLOCK)
        var attempts = 0
        while (position <= length - HEADER_SIZE) {
            val count = minOf(length - position, SCAN_BLOCK.toLong()).toInt()
            for (index in read(position, count, block).fileTypeOffsets()) {
                val clip = mp4.videoAt(position + index, length)
                if (clip != null) return clip
                if (++attempts >= MAX_CANDIDATES) return null
            }
            position += count - SCAN_OVERLAP
        }
        return null
    }

    private fun read(
        position: Long,
        count: Int,
        buffer: ByteBuffer = if (count <= HEADER_SIZE) header else ByteBuffer.allocate(count),
    ): ByteBuffer {
        buffer.clear().limit(count)
        while (buffer.hasRemaining()) {
            if (channel.read(buffer, start + position + buffer.position()) <= 0) throw IOException("Incomplete photo")
        }
        return buffer
    }

    private companion object {
        const val HEADER_SIZE = 16
        const val JPEG_HEADER = 4
        val JPEG_MARKERS = 0xff01..0xfffe
        const val SCAN_OVERLAP = 2 * Int.SIZE_BYTES - 1 // A box header may straddle two blocks.
        val JPEG_SOI = 0xffd8.toShort()
        const val JPEG_SOS = 0xffda
        const val JPEG_EOI = 0xffd9
        const val JPEG_APP1 = 0xffe1
        const val JPEG_APP2 = 0xffe2
        const val MPF_SIGNATURE = 0x4d504600 // MPF followed by NUL
        const val MAX_SEGMENTS = 256
        const val MAX_CANDIDATES = 16
        const val SCAN_LIMIT = 32L * 1024 * 1024
        const val SCAN_BLOCK = 64 * 1024
        val HEIF_BRANDS = setOf("heic", "heix", "hevc", "hevx", "mif1", "msf1", "avif")
        val XMP_HEADER = "http://ns.adobe.com/xap/1.0/\u0000".toByteArray()
        val ITEM = Regex("""<\w+:Item\s[^>]*>""")
        val VIDEO_ITEM = Regex("""(?:Mime\s*=\s*["']video/mp4|Semantic\s*=\s*["']MotionPhoto)["']""")
        val ITEM_LENGTH = Regex("""\bLength\s*=\s*["'](\d+)["']""")
        val MICRO_VIDEO_OFFSET = Regex("""\bMicroVideoOffset\s*(?:=\s*["']|>\s*)(\d+)""")
    }
}
