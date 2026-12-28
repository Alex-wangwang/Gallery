package org.fossify.gallery.helpers

import java.nio.ByteBuffer

private const val BOX_HEADER = 2 * Int.SIZE_BYTES
private const val LARGE_HEADER = BOX_HEADER + Long.SIZE_BYTES
private const val HANDLER_TYPE = 2 * Int.SIZE_BYTES
private const val MAX_BOXES = 256
private const val FTYP = 0x66747970

/** Checks ISO BMFF structure without reading the encoded video or any HEIF image payload. */
internal class MotionPhotoMp4(private val read: (Long, Int) -> ByteBuffer) {
    private data class Box(val type: String, val start: Long, val payload: Long, val end: Long)

    fun heifVideo(length: Long): MotionPhotoVideo? {
        for (box in boxes(0, length)) {
            when {
                box.type == "mpvd" -> return videoAt(box.payload, box.end)
                box.type == "ftyp" && box.start != 0L -> return videoAt(box.start, length)
            }
        }
        return null
    }

    fun videoAt(offset: Long, limit: Long): MotionPhotoVideo? {
        var hasVideo = false
        var hasData = false
        var end = offset
        for (box in boxes(offset, limit)) {
            if (box.start == offset && !box.isFileType()) return null
            // OPPO may append watermark data and a second MP4. Keep valid trailing boxes such as vivo's UUIDs.
            if (box.start != offset && box.isTrailer()) break
            when (box.type) {
                "moov" -> hasVideo = hasVideo || hasVideoTrack(box)
                "mdat" -> hasData = hasData || box.end > box.payload
            }
            end = box.end
        }
        return if (hasVideo && hasData) MotionPhotoVideo(offset, end - offset) else null
    }

    private fun Box.isFileType() = type == "ftyp" && end - payload >= 2 * Int.SIZE_BYTES

    private fun Box.isTrailer() = type == "ftyp" || type.any { it !in ' '..'~' }

    private fun Box.children(type: String) = boxes(payload, end).filter { it.type == type }

    private fun hasVideoTrack(movie: Box) = movie.children("trak")
        .flatMap { it.children("mdia") }
        .flatMap { it.children("hdlr") }
        .any { handler ->
            val type = handler.payload + HANDLER_TYPE
            type <= handler.end - Int.SIZE_BYTES && read(type, Int.SIZE_BYTES).fourCC(0) == "vide"
        }

    private fun boxes(from: Long, limit: Long): Sequence<Box> = sequence {
        var position = from
        repeat(MAX_BOXES) {
            if (position > limit - BOX_HEADER) return@sequence
            val data = read(position, BOX_HEADER)
            val type = data.fourCC(Int.SIZE_BYTES)
            val size = data.getInt(0).toUInt().toLong()
            val headerSize = if (size == 1L) LARGE_HEADER else BOX_HEADER
            if (headerSize > limit - position) return@sequence
            // Xiaomi uses 64-bit mdat sizes even for short clips.
            val boxSize = when (size) {
                0L -> limit - position
                1L -> read(position + BOX_HEADER, Long.SIZE_BYTES).getLong(0)
                else -> size
            }
            if (boxSize < headerSize || boxSize > limit - position) return@sequence
            yield(Box(type, position, position + headerSize, position + boxSize))
            position += boxSize
        }
    }
}

internal fun ByteBuffer.fourCC(offset: Int) = String(array(), offset, Int.SIZE_BYTES, Charsets.ISO_8859_1)

internal fun ByteBuffer.fileTypeOffsets(): Sequence<Int> = sequence {
    val bytes = array()
    for (index in Int.SIZE_BYTES..limit() - Int.SIZE_BYTES) {
        if (bytes[index] == 'f'.code.toByte() && getInt(index) == FTYP) yield(index - Int.SIZE_BYTES)
    }
}
