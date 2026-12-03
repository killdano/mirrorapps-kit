package com.mirrorapps.kit.feedback.media

import android.content.Context
import android.media.MediaRecorder
import android.os.Build
import androidx.annotation.RequiresApi
import com.mirrorapps.kit.MirrorAppsKit
import java.io.File

/**
 * A voice message for the Feedback tab. One at a time. Needs RECORD_AUDIO,
 * which the tab asks for when the microphone is tapped.
 *
 * Recorded as Opus in Ogg (`.ogg`, `audio/ogg`) from Android 10: the
 * backend's speech-to-text reads Ogg Opus natively, and answered "empty
 * file" for the AAC-in-MP4 recordings this used to make. AAC in MP4
 * (`.m4a`, `audio/mp4`) is the fallback, before Android 10 or when the
 * phone can't record Opus. [stop] logs what the finished file holds
 * ([VoiceFile]), so an empty recording shows in the host's log.
 */
class VoiceRecorder(private val context: Context) {
    private var recorder: MediaRecorder? = null
    private var file: File? = null
    private var format = Format.AAC

    /** When the current recording started (phone clock, ms), or 0. */
    var startedAt = 0L
        private set

    val isRecording: Boolean get() = recorder != null

    /** Starts recording. False if the microphone couldn't be opened. */
    fun start(): Boolean {
        if (recorder != null) return true
        val dir = File(context.cacheDir, "kit_voice").apply { mkdirs() }
        // Leftovers from a recording the process didn't live to send.
        dir.listFiles()?.forEach { runCatching { it.delete() } }
        for (f in formats()) {
            val out = File(dir, "voice-${System.currentTimeMillis()}.${f.extension}")
            val r = newRecorder()
            try {
                r.setAudioSource(MediaRecorder.AudioSource.MIC)
                if (f == Format.OPUS && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) setOpus(r) else setAac(r)
                r.setAudioChannels(1)
                r.setOutputFile(out.absolutePath)
                r.prepare()
                r.start()
            } catch (e: Exception) {
                MirrorAppsKit.log.w(TAG, "voice: couldn't start ${if (f == Format.OPUS) "ogg opus" else "mp4 aac"}", e)
                runCatching { r.release() }
                out.delete()
                continue
            }
            startedAt = System.currentTimeMillis()
            recorder = r
            file = out
            format = f
            MirrorAppsKit.log.i(TAG, "voice: recording ${if (f == Format.OPUS) "ogg opus" else "mp4 aac"}")
            return true
        }
        return false
    }

    /**
     * Stops and returns the recording, or null if there's nothing usable
     * (too short for the encoder to have written anything).
     */
    fun stop(): MediaSource? {
        val r = recorder ?: return null
        val out = file
        val started = startedAt
        val f = format
        recorder = null
        file = null
        startedAt = 0L
        var stopError: String? = null
        val ok = try {
            r.stop()
            true
        } catch (e: RuntimeException) {
            // MediaRecorder throws when stopped before any audio was written.
            stopError = e.javaClass.simpleName
            false
        } finally {
            runCatching { r.release() }
        }
        val duration = System.currentTimeMillis() - started
        if (!ok || out == null || !out.exists() || out.length() == 0L) {
            MirrorAppsKit.log.i(
                TAG,
                "voice: nothing recorded after ${duration}ms (stop ${stopError ?: "ok"}, ${out?.length() ?: 0}B)",
            )
            out?.delete()
            return null
        }
        logRecording(out, f, duration)
        return MediaReader.fromFile(out, MediaKind.AUDIO, f.contentType, started, duration)
    }

    /** Stops and throws the recording away. */
    fun cancel() {
        val r = recorder ?: return
        val out = file
        recorder = null
        file = null
        startedAt = 0L
        runCatching { r.stop() }
        runCatching { r.release() }
        out?.delete()
        MirrorAppsKit.log.i(TAG, "voice: cancelled")
    }

    /**
     * One line on what the finished file holds (the words stay literal
     * here: a host's log filter keeps only words from its log calls), and a
     * warning when the container says there's no sound in it.
     */
    private fun logRecording(out: File, f: Format, duration: Long) {
        val c = try {
            VoiceFile.check(out)
        } catch (e: Exception) {
            null
        }
        MirrorAppsKit.log.i(
            TAG,
            "voice: ${duration}ms, ${out.length()}B, " + when {
                c == null -> "unreadable"
                c.container == "ogg" ->
                    "ogg, opus header ${if (c.opusHead) "ok" else "missing"}, sound ${c.soundMs}ms"
                c.container == "mp4" -> "mp4, mdat ${c.payloadBytes}B, sound ${c.soundMs}ms"
                else -> "unknown container (recorded as ${if (f == Format.OPUS) "ogg opus" else "mp4 aac"})"
            } + if (c != null && c.container.isNotEmpty() && !c.whole) ", cut short" else "",
        )
        if (c != null && (c.soundMs == 0L || (c.container == "mp4" && c.payloadBytes == 0L))) {
            MirrorAppsKit.log.w(TAG, "voice: the recording holds no sound")
        }
    }

    @RequiresApi(Build.VERSION_CODES.Q)
    private fun setOpus(r: MediaRecorder) {
        r.setOutputFormat(MediaRecorder.OutputFormat.OGG)
        r.setAudioEncoder(MediaRecorder.AudioEncoder.OPUS)
        // Opus runs at 48 kHz inside; every Opus encoder takes it.
        r.setAudioSamplingRate(48_000)
        r.setAudioEncodingBitRate(32_000)
    }

    private fun setAac(r: MediaRecorder) {
        r.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
        r.setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
        r.setAudioSamplingRate(44_100)
        r.setAudioEncodingBitRate(64_000)
    }

    /** The formats to try, best first. */
    private fun formats(): List<Format> =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) listOf(Format.OPUS, Format.AAC) else listOf(Format.AAC)

    @Suppress("DEPRECATION")
    private fun newRecorder(): MediaRecorder =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) MediaRecorder(context) else MediaRecorder()

    private enum class Format(val extension: String, val contentType: String) {
        OPUS("ogg", "audio/ogg"),
        AAC("m4a", "audio/mp4"),
    }

    private companion object {
        const val TAG = "FeedbackMedia"
    }
}
