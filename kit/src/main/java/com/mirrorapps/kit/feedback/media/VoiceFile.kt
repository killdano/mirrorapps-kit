package com.mirrorapps.kit.feedback.media

import java.io.File
import java.io.RandomAccessFile

/**
 * What a finished voice recording's container says about it, for the log:
 * enough to tell a recording with sound in it from one the recorder only
 * wrote headers to (the backend's speech-to-text calls that "empty").
 *
 * Pure apart from [check] on a [File]: it reads through [Bytes], so tests
 * hand it made-up files (VoiceFileTest).
 */
object VoiceFile {

    /** Reads up to [count] bytes at [offset]; fewer, or none, past the end. */
    fun interface Bytes {
        fun read(offset: Long, count: Int): ByteArray
    }

    /**
     * @property container `ogg`, `mp4`, or "" when it's neither.
     * @property opusHead Ogg: its first packet is an Opus header.
     * @property soundMs How long the container says the sound is, or -1
     *   when it doesn't say (or can't be read).
     * @property payloadBytes MP4: bytes of coded audio (the `mdat` boxes'
     *   contents). Ogg: -1.
     * @property whole The container is complete: MP4 boxes that add up to
     *   the file's length, an Ogg stream whose last page was found.
     */
    data class Check(
        val container: String,
        val opusHead: Boolean,
        val soundMs: Long,
        val payloadBytes: Long,
        val whole: Boolean,
    )

    /** Checks a recording on disk. */
    fun check(file: File): Check = RandomAccessFile(file, "r").use { f ->
        val length = f.length()
        check(length) { offset, count ->
            if (offset < 0 || offset >= length || count <= 0) {
                ByteArray(0)
            } else {
                val b = ByteArray(minOf(count.toLong(), length - offset).toInt())
                f.seek(offset)
                f.readFully(b)
                b
            }
        }
    }

    /** Checks a recording [length] bytes long, read through [bytes]. */
    fun check(length: Long, bytes: Bytes): Check {
        val head = bytes.read(0, 512)
        return when {
            ascii(head, 0, 4) == "OggS" -> ogg(length, head, bytes)
            ascii(head, 4, 8) == "ftyp" -> mp4(length, bytes)
            else -> Check("", opusHead = false, soundMs = -1, payloadBytes = -1, whole = false)
        }
    }

    // ---- Ogg ---------------------------------------------------------------

    /** Opus granule positions always count 48 kHz samples (RFC 7845). */
    private const val OPUS_RATE = 48_000L

    /** How far back from the end to look for the last page (pages are under 64 KiB). */
    private const val OGG_TAIL = 65_536 + 512

    private fun ogg(length: Long, head: ByteArray, bytes: Bytes): Check {
        // First page: 27-byte header, then its segment table, then the packet.
        val segments = if (head.size > 26) u8(head, 26) else 0
        val packet = 27 + segments
        val opus = ascii(head, packet, packet + 8) == "OpusHead"
        val preSkip = if (opus && head.size >= packet + 12) u16le(head, packet + 10).toLong() else 0L

        val tailStart = maxOf(0L, length - OGG_TAIL)
        val tail = bytes.read(tailStart, (length - tailStart).toInt())
        val granule = lastGranule(tail)
        val soundMs = when {
            !opus || granule == null -> -1L
            granule <= preSkip -> 0L
            else -> (granule - preSkip) * 1000L / OPUS_RATE
        }
        return Check("ogg", opusHead = opus, soundMs = soundMs, payloadBytes = -1, whole = granule != null)
    }

    /**
     * The granule position of the last page in [tail] that ends a packet
     * (-1 means no packet ends on that page), or null if there's no page.
     */
    private fun lastGranule(tail: ByteArray): Long? {
        var i = tail.size - 27
        while (i >= 0) {
            if (tail[i] == 'O'.code.toByte() && ascii(tail, i, i + 4) == "OggS" &&
                tail[i + 4].toInt() == 0 && u8(tail, i + 5) <= 7
            ) {
                val g = s64le(tail, i + 6)
                if (g != -1L) return g
            }
            i--
        }
        return null
    }

    // ---- MP4 ---------------------------------------------------------------

    /** Top-level boxes read at most; a recording has four or five. */
    private const val MAX_BOXES = 64

    private fun mp4(length: Long, bytes: Bytes): Check {
        var offset = 0L
        var payload = 0L
        var moovAt = -1L
        var moovHeader = 0
        var whole = false
        var boxes = 0
        while (boxes < MAX_BOXES) {
            if (offset == length) {
                whole = true
                break
            }
            val h = bytes.read(offset, 16)
            if (h.size < 8) break
            var size = u32(h, 0)
            var header = 8
            if (size == 1L) {
                if (h.size < 16) break
                size = s64be(h, 8)
                header = 16
            } else if (size == 0L) {
                size = length - offset // runs to the end of the file
            }
            if (size < header || offset + size > length) break
            when (ascii(h, 4, 8)) {
                "mdat" -> payload += size - header
                "moov" -> if (moovAt < 0) {
                    moovAt = offset
                    moovHeader = header
                }
            }
            offset += size
            boxes++
        }
        val soundMs = if (moovAt >= 0) movieMs(bytes.read(moovAt + moovHeader, 48)) else -1L
        return Check("mp4", opusHead = false, soundMs = soundMs, payloadBytes = payload, whole = whole)
    }

    /** The movie's length from `mvhd` (the first box in `moov`), or -1. */
    private fun movieMs(b: ByteArray): Long {
        if (b.size < 12 || ascii(b, 4, 8) != "mvhd") return -1
        // version (1), flags (3), then creation and modification times,
        // 4 bytes each in version 0 and 8 in version 1.
        return if (u8(b, 8) == 1) {
            if (b.size < 40) return -1
            ms(s64be(b, 32), u32(b, 28))
        } else {
            if (b.size < 28) return -1
            val d = u32(b, 24)
            if (d == 0xFFFF_FFFFL) -1 else ms(d, u32(b, 20))
        }
    }

    private fun ms(duration: Long, timescale: Long): Long =
        if (timescale <= 0 || duration < 0) -1 else duration * 1000L / timescale

    // ---- Bytes -------------------------------------------------------------

    private fun ascii(b: ByteArray, from: Int, to: Int): String {
        if (from < 0 || to > b.size || from >= to) return ""
        val c = CharArray(to - from) { (b[from + it].toInt() and 0xff).toChar() }
        return String(c)
    }

    private fun u8(b: ByteArray, i: Int): Int = b[i].toInt() and 0xff

    private fun u16le(b: ByteArray, i: Int): Int = u8(b, i) or (u8(b, i + 1) shl 8)

    private fun u32(b: ByteArray, i: Int): Long =
        (u8(b, i).toLong() shl 24) or (u8(b, i + 1).toLong() shl 16) or
            (u8(b, i + 2).toLong() shl 8) or u8(b, i + 3).toLong()

    private fun s64be(b: ByteArray, i: Int): Long = (u32(b, i) shl 32) or u32(b, i + 4)

    private fun s64le(b: ByteArray, i: Int): Long {
        var v = 0L
        for (k in 7 downTo 0) v = (v shl 8) or u8(b, i + k).toLong()
        return v
    }
}
