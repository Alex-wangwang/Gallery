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
                val slice = ByteArray(37) + photo + mp4 + ByteArray(5)
                assertEquals(expected, find(slice, 37, photo.size + mp4.size, scan = true))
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
    fun metadataStrippedScanAllowsJpegEoiInsideVideoTail() {
        val photo = jpeg("")
        for (suffix in listOf(byteArrayOf(0, 0), byteArrayOf(-1, -39))) {
            val mp4 = video() + box("free", ByteArray(6) + suffix)
            val bytes = photo + mp4
            val expected = MotionPhotoVideo(photo.size.toLong(), mp4.size.toLong())
            assertNull(find(bytes))
            assertEquals(expected, find(bytes, scan = true))
            assertEquals(expected, find(ByteArray(31) + bytes + video(), 31, bytes.size, scan = true))
        }
    }

    @Test
    fun jpegEoiSuffixDoesNotBypassFallbackVideoValidation() {
        val photo = jpeg("")
        val suffix = box("free", byteArrayOf(-1, -39))
        assertNull(find(photo, scan = true))
        assertNull(find(photo + suffix, scan = true))
        assertNull(find(photo + video(handler = "soun") + suffix, scan = true))
        assertNull(find(photo + video().copyOf(32) + suffix, scan = true))
        assertNull(find(photo + video() + suffix, length = photo.size, scan = true))

        // An MP4 stored inside a JPEG metadata segment is not an appended motion clip.
        val embedded = video()
        val size = ByteBuffer.allocate(2).putShort((embedded.size + 2).toShort()).array()
        val metadata = byteArrayOf(-1, -29) + size + embedded
        val still = photo.copyOfRange(0, 2) + metadata + photo.copyOfRange(2, photo.size)
        assertNull(find(still, scan = true))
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
    fun oppoStopsAtThePrimaryClipBeforeWatermarkAndSecondaryVideo() {
        val mp4 = video(largeMdat = true)
        val subVideo = video()
        val watermarked = box("\u0001\u0002\u0003?", ByteArray(17)) + subVideo + "wtmk".toByteArray()
        val photo = mpfPhoto("OpCamera:VideoLength='${mp4.size}'", ByteOrder.BIG_ENDIAN)
        val expected = MotionPhotoVideo(photo.size.toLong(), mp4.size.toLong())
        assertEquals(expected, find(photo + mp4 + watermarked))
        assertEquals(expected, find(photo + mp4 + subVideo, scan = true))
    }

    @Test
    fun pixelAndVivoRetainAllMp4BoxesAfterTheGainMap() {
        for (trailer in listOf(byteArrayOf(), box("uuid", ByteArray(32)) + box("uuid", ByteArray(16)))) {
            val clip = video() + trailer
            val xmp = """
                <Container:Item Item:Semantic="Primary" Item:Mime="image/jpeg"/>
                <Container:Item Item:Length="128" Item:Semantic="GainMap" Item:Mime="image/jpeg"/>
                <Container:Item Item:Mime="video/mp4" Item:Semantic="MotionPhoto" Item:Length="${clip.size}"/>
            """.trimIndent()
            val image = jpeg(xmp) + ByteArray(128)
            assertEquals(MotionPhotoVideo(image.size.toLong(), clip.size.toLong()), find(image + clip))
        }
    }

    @Test
    fun samsungSefSelectsFullClipAfterAutoplayAndExcludesTheIndex() {
        val mp4 = video(largeMdat = true)
        val preview = "MotionPhoto_AutoPlay".toByteArray() + video()
        val heic = box("ftyp", "heic0000mif1".toByteArray()) + box("mdat", ByteArray(15))
        for (image in listOf(jpeg(""), heic)) {
            val prefix = image + preview
            val photo = prefix + samsungRecord(mp4)
            val expected = MotionPhotoVideo(prefix.size + 24L, mp4.size.toLong())
            assertEquals(expected, find(photo))
            assertEquals(expected, find(ByteArray(29) + photo + ByteArray(9), 29, photo.size, scan = true))
        }
    }

    @Test
    fun samsungMpv2PointerIsRelativeToThePhotoAndBoundedByTheRecord() {
        val mp4 = video()
        val image = jpeg("")
        fun pointer(start: Int, length: Int) =
            ByteBuffer.allocate(12).put("mpv2".toByteArray()).putInt(start).putInt(length).array()
        val photo = image + mp4 + samsungRecord(pointer(image.size, mp4.size))
        assertEquals(MotionPhotoVideo(image.size.toLong(), mp4.size.toLong()), find(ByteArray(31) + photo, start = 31))
        assertNull(find(image + mp4 + samsungRecord(pointer(image.size, mp4.size + 1)), scan = true))
        assertNull(find(image + mp4 + samsungRecord(pointer(-1, mp4.size)), scan = true))
    }

    @Test
    fun samsungRejectsBrokenIndexesAndDoesNotPlayAnUnrelatedPreview() {
        val image = jpeg("") + video()
        val photo = image + samsungRecord(video())
        val indexFields = listOf(32, 24, 16, 12, 8).map { photo.size - it }
        for (field in listOf(image.size + 4, image.size + 8) + indexFields) {
            val broken = photo.copyOf()
            ByteBuffer.wrap(broken).putInt(field, -1)
            assertNull(find(broken, scan = true))
        }
        assertNull(find(image + samsungRecord(video(handler = "soun")), scan = true))
    }

    @Test
    fun huaweiLiveFooterLocatesVideoWithoutScanningAndExcludesExtensions() {
        val image = jpeg("") + "ctrace\u0000\u0000".toByteArray()
        val mp4 = video()
        val expected = MotionPhotoVideo(image.size.toLong(), mp4.size.toLong())
        val version = "v3_f36".padEnd(20).toByteArray()
        val records = box("\u0006\u0000\u0000\u0000", ByteArray(18)) + "v3_f31_c".padEnd(20).toByteArray()
        for (extension in listOf(byteArrayOf(), version, records)) {
            val photo = image + mp4 + extension + huaweiFooter(mp4.size + extension.size)
            assertEquals(expected, find(photo))
            assertEquals(expected, find(photo, scan = true))
        }
    }

    @Test
    fun huaweiLiveFooterAndVideoStayInsideTheProviderSlice() {
        val image = jpeg("") + ByteArray(17)
        val mp4 = video(largeMdat = true)
        val photo = image + mp4 + huaweiFooter(mp4.size)
        val wrapped = ByteArray(31) + photo + video() + huaweiFooter(mp4.size)
        val expected = MotionPhotoVideo(image.size.toLong(), mp4.size.toLong())
        assertEquals(expected, find(wrapped, 31, photo.size))
        assertEquals(expected, find(wrapped, 31, photo.size, scan = true))
        for (cut in 1..40) assertNull(find(wrapped, 31, photo.size - cut))
        assertNull(find(wrapped, 31, photo.size + 1))
        assertNull(find(image + mp4 + huaweiFooter(mp4.size + image.size + 1)))
    }

    @Test
    fun huaweiRejectsMalformedAndOutOfRangeLiveLengths() {
        val image = jpeg("")
        val mp4 = video()
        for (field in listOf(
            "LIVE_", "LIVE_0", "LIVE_15", "LIVE_-1", "LIVE_+${mp4.size}", "LIVE_999999999999999",
            "LIVE_1 00", "LIVE_00000000000000x", "LIVE_${mp4.size}\u0000", "LIVE_${mp4.size}\n", "live_${mp4.size}",
        )) {
            val footer = "0:1299".padEnd(20).toByteArray() + field.padEnd(20).toByteArray()
            assertNull(field, find(image + mp4 + footer))
        }
        assertNull(find(image + mp4 + huaweiFooter(mp4.size - 1)))
        assertNull(find(image + mp4 + huaweiFooter(mp4.size + 1)))
        for (end in 0..40) assertNull(find((image + huaweiFooter(mp4.size)).copyOf(image.size + end)))
    }

    @Test
    fun huaweiRequiresVideoTrackAndCompleteMp4Data() {
        val image = jpeg("")
        for (clip in listOf(video(handler = "soun"), video().dropLast(1).toByteArray(), ByteArray(100))) {
            assertNull(find(image + clip + huaweiFooter(clip.size)))
        }
        val mp4 = video()
        val truncated = mp4.dropLast(1).toByteArray()
        assertNull(find(image + truncated + huaweiFooter(mp4.size)))
        assertNull(find(image + truncated + huaweiFooter(truncated.size)))
    }

    @Test
    fun heicSkipsImagePayloadAndExcludesMpvdHeaderAndTrailer() {
        val heic = box("ftyp", "heic0000mif1".toByteArray()) + box("mdat", video())
        val mp4 = video()
        assertNull(find(heic, scan = true))
        val withTrailer = heic + box("mpvd", mp4) + box("free", ByteArray(4))
        assertEquals(MotionPhotoVideo(heic.size + 8L, mp4.size.toLong()), find(withTrailer))
        assertEquals(MotionPhotoVideo(heic.size.toLong(), mp4.size.toLong()), find(heic + mp4))
    }

    @Test
    fun avifReadsOnlyTheVideoInsideMpvdAndRespectsTheProviderSlice() {
        val image = box("ftyp", "avif0000mif1".toByteArray()) + box("mdat", video())
        val mp4 = video(largeMdat = true)
        val photo = image + box("mpvd", mp4)
        val slice = ByteArray(13) + photo + video()
        assertNull(find(image, scan = true))
        assertEquals(MotionPhotoVideo(image.size + 8L, mp4.size.toLong()), find(slice, 13, photo.size))
        assertNull(find(slice, 13, photo.size - 1, scan = true))
    }

    @Test
    fun scanSkipsFalseCandidatesAcrossEveryBoxHeaderSplit() {
        val mp4 = video()
        val prefix = jpeg("") + video(handler = "soun")
        // The search begins five bytes before the end of our JPEG, immediately after the SOS marker.
        for (split in 1..7) {
            val image = prefix + ByteArray(65536 - 5 - video().size - split)
            assertNull(find(image + mp4))
            assertEquals(MotionPhotoVideo(image.size.toLong(), mp4.size.toLong()), find(image + mp4, scan = true))
        }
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

    private fun find(
        bytes: ByteArray,
        start: Int = 0,
        length: Int = bytes.size - start,
        scan: Boolean = false,
    ): MotionPhotoVideo? {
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

    private fun samsungRecord(data: ByteArray): ByteArray {
        val record = ByteBuffer.allocate(24 + data.size).order(ByteOrder.LITTLE_ENDIAN)
        record.putShort(0).putShort(0x0a30).putInt(16).put("MotionPhoto_Data".toByteArray()).put(data)
        val index = ByteBuffer.allocate(32).order(ByteOrder.LITTLE_ENDIAN)
        index.put("SEFH".toByteArray()).putInt(107).putInt(1)
        index.putShort(0).putShort(0x0a30).putInt(record.capacity()).putInt(record.capacity())
        return record.array() + index.putInt(24).put("SEFT".toByteArray()).array()
    }

    private fun huaweiFooter(length: Int) =
        "839:1439".padEnd(20).toByteArray() + "LIVE_$length".padEnd(20).toByteArray()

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
