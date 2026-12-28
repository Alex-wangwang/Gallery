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
    private val header = ByteBuffer.allocate(16)

    fun findVideo(allowScan: Boolean = false): MotionPhotoVideo? {
        if (start < 0 || length < 16 || length > channel.size() - start) return null
        val first = read(0, 12)
        val jpeg = first.getShort(0) == JPEG_SOI
        if (!jpeg && (first.code(4) != "ftyp" || first.code(8) !in HEIF_BRANDS)) return null

        val tail = read(length - 8, 8)
        val hasSef = tail.getInt(4) == SEF_TRAILER
        val canScan = allowScan && !hasSef && tail.getShort(6) != JPEG_EOI.toShort()
        if (hasSef) {
            // Samsung may put a short AutoPlay preview before the full clip. Never scan into that preview.
            samsungMotionPhoto(length, Integer.reverseBytes(tail.getInt(0))) { offset, size -> read(offset, size) }?.let {
                mp4At(it.offset, it.offset + it.length)?.let { video -> return video }
            }
        }
        return if (jpeg) jpegVideo(canScan) else heifVideo()
    }

    private fun jpegVideo(allowScan: Boolean): MotionPhotoVideo? {
        var position = 2L
        var indexedEnd: Long? = null
        // Skip EXIF thumbnails, ICC profiles and unrelated APP segments without loading them.
        repeat(MAX_SEGMENTS) {
            if (position > length - 4) return null
            val marker = read(position, 4)
            val type = marker.getShort(0).toInt() and 0xffff
            if (type == JPEG_SOS || type == JPEG_EOI) {
                // Prefer valid XMP even when the MP index appeared earlier in the JPEG header.
                val end = indexedEnd
                if (end != null && end >= position + 2 && end <= length - 16 && read(end - 2, 2).getShort(0) == JPEG_EOI.toShort()) {
                    mp4At(end, length)?.let { return it }
                }
                return if (allowScan) scanVideo(position + 2) else null
            }
            val size = marker.getShort(2).toInt() and 0xffff
            if (type !in 0xff01..0xfffe || size < 2 || position + 2 + size > length) return null
            if (type == JPEG_APP2 && indexedEnd == null && size > 6 && read(position + 4, 4).getInt(0) == MPF_SIGNATURE) {
                val tiff = position + 8
                indexedEnd = read(tiff, size - 6).mpfImageEnd()?.plus(tiff)
            }
            if (type == JPEG_APP1 && size > XMP_HEADER.size + 2 && isXmp(position + 4)) {
                val offset = position + 4 + XMP_HEADER.size
                val count = size - 2 - XMP_HEADER.size
                val xmp = String(read(offset, count).array(), 0, count, Charsets.UTF_8)
                for (videoLength in videoLengths(xmp)) {
                    val from = length - videoLength
                    if (videoLength > 0 && from >= offset + count) {
                        mp4At(from, length)?.let { return it }
                    }
                }
            }
            position += 2 + size
        }
        return null
    }

    private fun isXmp(position: Long) = read(position, XMP_HEADER.size).array().contentEquals(XMP_HEADER)

    private fun videoLengths(xmp: String): Sequence<Long> = sequence {
        // Xiaomi may store an HDR gain map before the video. Only the video item's length counts from EOF.
        for (item in ITEM.findAll(xmp)) {
            if (VIDEO_ITEM.containsMatchIn(item.value)) {
                ITEM_LENGTH.find(item.value)?.groupValues?.get(1)?.toLongOrNull()?.let { yield(it) }
            }
        }
        MICRO_VIDEO_OFFSET.find(xmp)?.groupValues?.get(1)?.toLongOrNull()?.let { yield(it) }
    }

    private fun heifVideo(): MotionPhotoVideo? {
        for (box in boxes(0, length)) {
            when {
                box.type == "mpvd" -> return mp4At(box.payload, box.end)
                box.type == "ftyp" && box.start != 0L -> return mp4At(box.start, length)
            }
        }
        return null
    }

    // Some exports strip the XMP or leave a stale offset. Only the opened photo gets this bounded fallback.
    private fun scanVideo(minOffset: Long): MotionPhotoVideo? {
        var position = maxOf(minOffset, length - SCAN_LIMIT)
        val block = ByteBuffer.allocate(SCAN_BLOCK)
        var attempts = 0
        while (position <= length - 12) {
            val count = minOf(length - position, SCAN_BLOCK.toLong()).toInt()
            val bytes = read(position, count, block).array()
            for (i in 4..count - 4) {
                if (bytes[i] == 'f'.code.toByte() && bytes[i + 1] == 't'.code.toByte() &&
                    bytes[i + 2] == 'y'.code.toByte() && bytes[i + 3] == 'p'.code.toByte()
                ) {
                    mp4At(position + i - 4, length)?.let { return it }
                    if (++attempts >= MAX_CANDIDATES) return null
                }
            }
            position += count - 7 // A box header may straddle two blocks.
        }
        return null
    }

    private fun mp4At(offset: Long, limit: Long): MotionPhotoVideo? {
        var hasVideo = false
        var hasData = false
        var end = offset
        for (box in boxes(offset, limit)) {
            if (box.start == offset && (box.type != "ftyp" || box.end - box.payload < 8)) return null
            // OPPO may append watermark data and a second MP4. Keep valid trailing boxes such as vivo's UUIDs.
            if (box.start != offset && (box.type == "ftyp" || box.type.any { it !in ' '..'~' })) break
            when (box.type) {
                "moov" -> hasVideo = hasVideo || hasVideoTrack(box)
                "mdat" -> hasData = hasData || box.end > box.payload
            }
            end = box.end
        }
        return if (hasVideo && hasData) MotionPhotoVideo(offset, end - offset) else null
    }

    private fun hasVideoTrack(movie: Box): Boolean {
        for (track in boxes(movie.payload, movie.end)) {
            if (track.type != "trak") continue
            for (media in boxes(track.payload, track.end)) {
                if (media.type != "mdia") continue
                for (handler in boxes(media.payload, media.end)) {
                    if (handler.type == "hdlr" && handler.end - handler.payload >= 12 && read(handler.payload + 8, 4).code(0) == "vide") {
                        return true
                    }
                }
            }
        }
        return false
    }

    private data class Box(val type: String, val start: Long, val payload: Long, val end: Long)

    private fun boxes(from: Long, limit: Long): Sequence<Box> = sequence {
        var position = from
        repeat(MAX_SEGMENTS) {
            if (position > limit - 8) return@sequence
            val data = read(position, 8)
            val type = data.code(4)
            val size = data.getInt(0).toLong() and 0xffffffffL
            val headerSize = if (size == 1L) 16 else 8
            if (headerSize > limit - position) return@sequence
            val boxSize = when (size) {
                0L -> limit - position
                1L -> read(position + 8, 8).getLong(0) // Xiaomi uses 64-bit mdat sizes even for short clips.
                else -> size
            }
            if (boxSize < headerSize || boxSize > limit - position) return@sequence
            yield(Box(type, position, position + headerSize, position + boxSize))
            position += boxSize
        }
    }

    private fun ByteBuffer.code(offset: Int) = String(array(), offset, 4, Charsets.ISO_8859_1)

    private fun read(position: Long, count: Int, buffer: ByteBuffer = if (count <= 16) header else ByteBuffer.allocate(count)): ByteBuffer {
        buffer.clear().limit(count)
        while (buffer.hasRemaining()) {
            if (channel.read(buffer, start + position + buffer.position()) <= 0) throw IOException("Incomplete photo")
        }
        return buffer
    }

    private companion object {
        val JPEG_SOI = 0xffd8.toShort()
        const val JPEG_SOS = 0xffda
        const val JPEG_EOI = 0xffd9
        const val JPEG_APP1 = 0xffe1
        const val JPEG_APP2 = 0xffe2
        const val MPF_SIGNATURE = 0x4d504600 // MPF followed by NUL
        const val SEF_TRAILER = 0x53454654 // SEFT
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
