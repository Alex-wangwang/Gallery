package org.fossify.gallery.helpers

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.nio.ByteBuffer
import java.nio.ByteOrder

class MotionPhotoReaderTest {
    @get:Rule val folder = TemporaryFolder()

    @Test
    fun xiaomiUltraHdrUsesVideoLengthNotGainMapLength() {
        val mp4 = video(largeMdat = true)
        val xmp = """
            <rdf:Description GCamera:MotionPhoto="1">
              <Container:Item Item:Mime="image/jpeg" Item:Semantic="Primary"/>
              <Container:Item Item:Mime="image/jpeg" Item:Length="519891" Item:Semantic="GainMap"/>
              <Container:Item Item:Mime="video/mp4" Item:Semantic="MotionPhoto"
                              Item:Length="${mp4.size}" Item:Padding="0"/>
            </rdf:Description>
        """.trimIndent()
        val photo = jpeg(xmp) + ByteArray(519891)
        assertEquals(MotionPhotoVideo(photo.size.toLong(), mp4.size.toLong()), find(photo + mp4))
    }

    @Test
    fun xiaomiMpfLocatesVideoAfterTheGainMapWithoutReliableXmp() {
        val mp4 = video(largeMdat = true)
        for (order in listOf(ByteOrder.BIG_ENDIAN, ByteOrder.LITTLE_ENDIAN)) {
            for (xmp in listOf("", "GCamera:MicroVideoOffset='42'")) {
                val photo = mpfPhoto(xmp, order)
                val expected = MotionPhotoVideo(photo.size.toLong(), mp4.size.toLong())
                assertEquals(expected, find(photo + mp4))
                assertEquals(expected, find(ByteArray(37) + photo + mp4 + ByteArray(5), 37, photo.size + mp4.size, scan = true))
                assertNull(find(photo))
                assertNull(find(photo + video(handler = "soun")))
                assertNull(find(photo.dropLast(1).toByteArray() + byteArrayOf(0) + mp4))
            }
        }
    }

    @Test
    fun brokenMpfEntriesStayInsideTheAppSegmentAndPhotoSlice() {
        val mp4 = video()
        val photo = mpfPhoto("", ByteOrder.BIG_ENDIAN)
        for (field in listOf(4, 14, 18, 46, 50)) {
            for (value in listOf(0, -1, Int.MAX_VALUE)) {
                val broken = photo.copyOf()
                ByteBuffer.wrap(broken).putInt(10 + field, value)
                assertNull(find(broken + mp4))
            }
        }
        assertNull(find(photo + mp4, length = photo.size + mp4.size - 1))
    }

    @Test
    fun microVideoOffsetCountsFromEndEvenWithXiaomiExtraData() {
        val mp4 = video()
        for (xmp in listOf(
            "GCamera:MicroVideo='1' GCamera:MicroVideoOffset='${mp4.size}'",
            "<Camera:MicroVideoOffset>${mp4.size}</Camera:MicroVideoOffset>",
            "<GContainer:Item GContainerItem:Length='${mp4.size}' GContainerItem:Mime='video/mp4'/>",
        )) {
            val photo = jpeg(xmp) + "watermark".toByteArray()
            assertEquals(MotionPhotoVideo(photo.size.toLong(), mp4.size.toLong()), find(photo + mp4))
        }
    }

    @Test
    fun metadataStrippedOnlyScansWhenOpenedAndFindsSplitHeader() {
        val mp4 = video()
        val photo = jpeg("") + ByteArray(65529)
        assertNull(find(photo + mp4))
        assertEquals(MotionPhotoVideo(photo.size.toLong(), mp4.size.toLong()), find(photo + mp4, scan = true))
    }

    @Test
    fun contentProviderSliceRespectsBothBounds() {
        val mp4 = video()
        val photo = jpeg("GCamera:MicroVideoOffset='${mp4.size}'")
        val bytes = ByteArray(53) + photo + mp4 + ByteArray(67)
        val length = photo.size + mp4.size
        assertEquals(MotionPhotoVideo(photo.size.toLong(), mp4.size.toLong()), find(bytes, start = 53, length = length))
        assertNull(find(bytes, start = 53, length = length - 1, scan = true))
        assertNull(find(bytes, start = -1))
        assertNull(find(bytes, start = 1, length = bytes.size))
    }

    @Test
    fun heicSkipsImagePayloadAndExcludesMpvdHeaderAndTrailer() {
        val heic = box("ftyp", "heic0000mif1".toByteArray()) + box("mdat", video())
        val mp4 = video()
        assertNull(find(heic, scan = true))
        assertEquals(MotionPhotoVideo(heic.size + 8L, mp4.size.toLong()), find(heic + box("mpvd", mp4) + box("free", ByteArray(4))))
        assertEquals(MotionPhotoVideo(heic.size.toLong(), mp4.size.toLong()), find(heic + mp4))
    }

    @Test
    fun ignoresStillsFalseSignaturesAndAudioOnlyFiles() {
        val audio = video(handler = "soun")
        val still = jpeg("GCamera:MicroVideoOffset='${audio.size}'")
        assertNull(find(still, scan = true))
        assertNull(find(still + audio, scan = true))
        assertNull(find(still + "noise....ftypmp42....moov....mdat....vide".toByteArray(), scan = true))
        assertNull(find(video(), scan = true))
        assertNull(find(jpeg("<Container:Item Item:Mime='image/jpeg' Item:Length='${audio.size}'/>") + video()))
    }

    @Test
    fun malformedSizesAndTruncatedFilesAreNotPlayable() {
        val mp4 = video(largeMdat = true)
        val photo = jpeg("GCamera:MicroVideoOffset='9999999999999999999999999'")
        assertNull(find(photo + mp4))
        assertNull(find(photo + mp4.copyOf(mp4.size - 1), scan = true))
        assertNull(find(photo + mp4.copyOf(32) + ByteArray(300), scan = true))
        for (size in listOf(0L, 1L, -1L, 8L, Long.MAX_VALUE)) {
            val broken = mp4.copyOf()
            ByteBuffer.wrap(broken).putLong(broken.size - 12, size)
            assertNull(find(photo + broken, scan = true))
        }
        for (end in photo.indices) assertNull(find(photo.copyOf(end), scan = true))
    }

    private fun find(bytes: ByteArray, start: Int = 0, length: Int = bytes.size - start, scan: Boolean = false): MotionPhotoVideo? {
        val file = folder.newFile()
        file.writeBytes(bytes)
        return file.inputStream().use { MotionPhotoReader(it.channel, start.toLong(), length.toLong()).findVideo(scan) }
    }

    private fun jpeg(xmp: String): ByteArray {
        val metadata = "http://ns.adobe.com/xap/1.0/\u0000$xmp".toByteArray()
        val header = byteArrayOf(-1, -40, -1, -31, 0, 8) + "Exif\u0000\u0000".toByteArray() + byteArrayOf(-1, -31)
        val size = ByteBuffer.allocate(2).putShort((metadata.size + 2).toShort()).array()
        return header + size + metadata + byteArrayOf(-1, -38, 0, 2, 0, -1, -39)
    }

    private fun mpfPhoto(xmp: String, order: ByteOrder): ByteArray {
        val image = jpeg(xmp)
        val gainMap = jpeg("")
        val index = ByteBuffer.allocate(58).order(order)
        val gainMapOffset = index.capacity() + image.size - 2
        index.putShort(if (order == ByteOrder.BIG_ENDIAN) 0x4d4d else 0x4949).putShort(42).putInt(8)
        index.putShort(1).putShort(0xb002.toShort()).putShort(7).putInt(32).putInt(26).putInt(0)
        index.putInt(0x30000).putInt(gainMapOffset + 10).putInt(0).putInt(0)
        index.putInt(0).putInt(gainMap.size).putInt(gainMapOffset).putInt(0)
        val app2 = byteArrayOf(-1, -30, 0, 64) + "MPF\u0000".toByteArray() + index.array()
        return image.copyOfRange(0, 2) + app2 + image.copyOfRange(2, image.size) + gainMap
    }

    private fun video(handler: String = "vide", largeMdat: Boolean = false): ByteArray {
        val ftyp = box("ftyp", "mp420000isommp42".toByteArray())
        val hdlr = box("hdlr", ByteArray(8) + handler.toByteArray())
        val moov = box("moov", box("trak", box("mdia", hdlr)))
        val data = ByteArray(4)
        val mdat = if (largeMdat) {
            ByteBuffer.allocate(16).putInt(1).put("mdat".toByteArray()).putLong(20).array() + data
        } else {
            box("mdat", data)
        }
        return if (largeMdat) ftyp + moov + mdat else ftyp + mdat + moov
    }

    private fun box(type: String, payload: ByteArray) =
        ByteBuffer.allocate(8).putInt(payload.size + 8).put(type.toByteArray()).array() + payload
}
