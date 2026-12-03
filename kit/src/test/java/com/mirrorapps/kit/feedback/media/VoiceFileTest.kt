package com.mirrorapps.kit.feedback.media

import java.io.ByteArrayOutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** What a finished voice recording's container says, from made-up Ogg and MP4 files. */
class VoiceFileTest {

    // ---- Ogg Opus ----------------------------------------------------------

    @Test fun `ogg opus with sound`() {
        val c = check(ogg(PRE_SKIP + 48_000L * 27))
        assertEquals("ogg", c.container)
        assertTrue(c.opusHead)
        assertEquals(27_000L, c.soundMs)
        assertEquals(-1L, c.payloadBytes)
        assertTrue(c.whole)
    }

    @Test fun `ogg with only its headers holds no sound`() {
        val c = check(ogg(lastGranule = null))
        assertTrue(c.opusHead)
        assertEquals(0L, c.soundMs)
        assertTrue(c.whole)
    }

    @Test fun `a last page that ends no packet is skipped`() {
        val b = cat(ogg(PRE_SKIP + 48_000L), page(0, -1L, 3, ByteArray(300) { 7 }))
        assertEquals(1_000L, check(b).soundMs)
    }

    @Test fun `ogg that isn't opus says no length`() {
        val first = page(2, 0L, 0, "Vorbis..".toByteArray(Charsets.ISO_8859_1) + ByteArray(20))
        val c = check(cat(first, page(4, 96_000L, 1, ByteArray(100))))
        assertEquals("ogg", c.container)
        assertFalse(c.opusHead)
        assertEquals(-1L, c.soundMs)
    }

    // ---- MP4 ---------------------------------------------------------------

    @Test fun `mp4 with sound`() {
        val c = check(cat(ftyp(), moov(mvhd0(timescale = 44_100, duration = 44_100L * 27)), mdat(1_000)))
        assertEquals("mp4", c.container)
        assertFalse(c.opusHead)
        assertEquals(27_000L, c.soundMs)
        assertEquals(1_000L, c.payloadBytes)
        assertTrue(c.whole)
    }

    @Test fun `mp4 with moov after mdat and a 64-bit mdat size`() {
        val c = check(cat(ftyp(), box("free", ByteArray(8)), mdat64(2_048), moov(mvhd1(timescale = 1_000, duration = 5_500))))
        assertEquals(2_048L, c.payloadBytes)
        assertEquals(5_500L, c.soundMs)
        assertTrue(c.whole)
    }

    @Test fun `mp4 with an empty mdat holds no sound`() {
        val c = check(cat(ftyp(), moov(mvhd0(timescale = 1_000, duration = 0)), mdat(0)))
        assertEquals(0L, c.payloadBytes)
        assertEquals(0L, c.soundMs)
        assertTrue(c.whole)
    }

    @Test fun `mp4 cut short`() {
        val full = cat(ftyp(), moov(mvhd0(timescale = 1_000, duration = 3_000)), mdat(4_000))
        val c = check(full.copyOf(full.size - 100))
        assertEquals("mp4", c.container)
        assertFalse(c.whole)
        assertEquals(3_000L, c.soundMs)
        assertEquals(0L, c.payloadBytes)
    }

    @Test fun `mp4 without moov says no length`() {
        val c = check(cat(ftyp(), mdat(500)))
        assertEquals(-1L, c.soundMs)
        assertEquals(500L, c.payloadBytes)
    }

    @Test fun `neither ogg nor mp4`() {
        val c = check(ByteArray(64) { it.toByte() })
        assertEquals("", c.container)
        assertEquals(-1L, c.soundMs)
        assertFalse(c.whole)
    }

    @Test fun `an empty file`() {
        assertEquals("", check(ByteArray(0)).container)
    }

    // ---- Made-up files -----------------------------------------------------

    private fun check(b: ByteArray) = VoiceFile.check(b.size.toLong()) { offset, count ->
        if (offset >= b.size) ByteArray(0) else b.copyOfRange(offset.toInt(), minOf(b.size.toLong(), offset + count).toInt())
    }

    private fun cat(vararg parts: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        parts.forEach { out.write(it) }
        return out.toByteArray()
    }

    private fun le(v: Long, bytes: Int) = ByteArray(bytes) { (v ushr (8 * it)).toByte() }

    private fun be(v: Long, bytes: Int) = ByteArray(bytes) { (v ushr (8 * (bytes - 1 - it))).toByte() }

    private fun ascii(s: String) = s.toByteArray(Charsets.ISO_8859_1)

    /** One Ogg page holding [payload] (under 255 bytes per segment, so lacing is simple). */
    private fun page(type: Int, granule: Long, seq: Int, payload: ByteArray): ByteArray {
        val lacing = ArrayList<Byte>()
        var left = payload.size
        do {
            val n = minOf(255, left)
            lacing += n.toByte()
            left -= n
        } while (n == 255)
        return cat(
            ascii("OggS"), byteArrayOf(0, type.toByte()), le(granule, 8), le(0x5EED, 4), le(seq.toLong(), 4),
            le(0, 4), byteArrayOf(lacing.size.toByte()), lacing.toByteArray(), payload,
        )
    }

    /** An Ogg Opus stream: its two header pages, then one audio page ending at [lastGranule] (none if null). */
    private fun ogg(lastGranule: Long?): ByteArray {
        val head = cat(ascii("OpusHead"), byteArrayOf(1, 1), le(PRE_SKIP, 2), le(48_000, 4), le(0, 2), byteArrayOf(0))
        val tags = cat(ascii("OpusTags"), le(4, 4), ascii("test"), le(0, 4))
        val pages = mutableListOf(page(2, 0, 0, head), page(0, 0, 1, tags))
        if (lastGranule != null) pages += page(4, lastGranule, 2, ByteArray(200) { 0x55 })
        return cat(*pages.toTypedArray())
    }

    private fun box(type: String, body: ByteArray) = cat(be(8L + body.size, 4), ascii(type), body)

    private fun ftyp() = box("ftyp", cat(ascii("isom"), be(0, 4), ascii("isom"), ascii("mp42")))

    private fun moov(mvhd: ByteArray) = box("moov", cat(mvhd, box("trak", ByteArray(16))))

    private fun mvhd0(timescale: Long, duration: Long) =
        box("mvhd", cat(byteArrayOf(0, 0, 0, 0), be(0, 4), be(0, 4), be(timescale, 4), be(duration, 4), ByteArray(80)))

    private fun mvhd1(timescale: Long, duration: Long) =
        box("mvhd", cat(byteArrayOf(1, 0, 0, 0), be(0, 8), be(0, 8), be(timescale, 4), be(duration, 8), ByteArray(80)))

    private fun mdat(payload: Int) = box("mdat", ByteArray(payload) { 0x21 })

    private fun mdat64(payload: Int) = cat(be(1, 4), ascii("mdat"), be(16L + payload, 8), ByteArray(payload) { 0x21 })

    private companion object {
        const val PRE_SKIP = 312L
    }
}
