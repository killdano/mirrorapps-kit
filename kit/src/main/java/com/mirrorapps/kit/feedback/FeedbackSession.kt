package com.mirrorapps.kit.feedback

import android.app.Activity
import android.app.ActivityManager
import android.app.Application
import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import android.os.Bundle
import com.mirrorapps.kit.LogsMode
import com.mirrorapps.kit.MirrorAppsKit
import com.mirrorapps.kit.feedback.media.CleanPicture
import com.mirrorapps.kit.feedback.media.HttpMediaClient
import com.mirrorapps.kit.feedback.media.MediaClient
import com.mirrorapps.kit.feedback.media.MediaKind
import com.mirrorapps.kit.feedback.media.MediaReader
import com.mirrorapps.kit.feedback.media.MediaSource
import com.mirrorapps.kit.feedback.media.MediaUpload
import com.mirrorapps.kit.feedback.media.Thumbnails
import com.mirrorapps.kit.feedback.media.VoiceRecorder
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.io.IOException

/**
 * The one Feedback conversation, shared by every screen that shows the tab
 * (a home tab, a full-screen activity from a paywall), so switching screens
 * never loses a reply in flight.
 *
 * Memory only. The transcript, the session id and the last bundle are gone
 * on New chat, after [IDLE_RESET_MS] without activity, or
 * when the process dies. Media leaves the phone only when the user attaches
 * it, and goes to the backend the moment it's attached (so a voice message's
 * transcript can come back before sending). A picture shared from another
 * app ([attachShared]) and a video the host made ([attachVideo]) are the
 * exceptions: they stay on the phone until Send.
 *
 * A picture or video never goes on its own: Send needs words with it,
 * typed or a voice message's ([ComposerRules]).
 *
 * A message whose reply never came back (the user left the app and the
 * phone cut it off, the connection dropped, server trouble) isn't dropped:
 * the kit sends it again by itself, also when the app comes back on screen
 * ([ResendRules]), and after that the message offers "Send again".
 */
object FeedbackSession {
    private const val TAG = "FeedbackSession"

    /** A conversation left this long starts over the next time the tab opens. */
    private const val IDLE_RESET_MS = 30L * 60L * 1000L

    /** SPEC: at most this many media ids per message. */
    const val MAX_MEDIA = 10

    /** How long to wait for a voice message's transcript. */
    private const val TRANSCRIPT_WAIT_MS = 3L * 60L * 1000L
    private const val TRANSCRIPT_POLL_MS = 3_000L

    /** Status line when a sent voice message's words didn't come back. */
    private const val NO_WORDS = "Couldn't make out the voice message's words. The recording was sent as it is."

    enum class Role { USER, AGENT, STATUS }

    data class Item(
        val id: Int,
        val role: Role,
        val text: String,
        /** Agent offered to show what was sent: render a View chip. */
        val offersPreview: Boolean = false,
        /**
         * What the user attached to this message without a preview, as
         * labels ("Voice 0:12"). Pictures and videos show as [thumbs].
         */
        val attachments: List<String> = emptyList(),
        /** Previews of the pictures and videos the user attached, in order. */
        val thumbs: List<Bitmap> = emptyList(),
        /** Sent before its voice message's words came back: they're still coming. */
        val transcribing: Boolean = false,
        /** Its reply never came back (see [unanswered]). */
        val noReply: Boolean = false,
    )

    enum class AttachState {
        /**
         * A shared picture being copied cleanly, or the host's video being
         * taken over (see [attachShared], [attachVideo]).
         */
        PREPARING,

        /** A shared picture or the host's video on the phone, waiting for Send to upload it. */
        WAITING,
        UPLOADING,
        TRANSCRIBING,
        READY,
        FAILED,
    }

    /** Media in the composer, waiting to go with the next message. */
    data class Attachment(
        val id: Int,
        val kind: MediaKind,
        val label: String,
        val state: AttachState,
        val progress: Float = 0f,
        val mediaId: String? = null,
        val error: String? = null,
        /** A small preview of a picture or video, once it's been read. */
        val thumb: Bitmap? = null,
        /** Shown instead of "Ready": a voice message that came back without words. */
        val note: String? = null,
        /**
         * A shared picture, or the host's video, kept on the phone: it
         * uploads when the user taps Send (again, after a failed upload),
         * and goes with that message.
         */
        val held: Boolean = false,
    ) {
        /** Uploaded: it can go with a message (a transcript may still be coming). */
        val sendable: Boolean get() = mediaId != null && (state == AttachState.READY || state == AttachState.TRANSCRIBING)

        /** Goes with the next Send: uploaded, or held on the phone until then. */
        val going: Boolean get() = sendable || (held && state != AttachState.PREPARING)
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private val _items = MutableStateFlow<List<Item>>(emptyList())
    val items: StateFlow<List<Item>> = _items

    private val _busy = MutableStateFlow(false)
    val busy: StateFlow<Boolean> = _busy

    /** The agent's reason, while the full-logs dialog should be showing. */
    private val _consentReason = MutableStateFlow<String?>(null)
    val consentReason: StateFlow<String?> = _consentReason

    /** Exactly what was last sent, for the View chip. */
    private val _lastBundle = MutableStateFlow<JSONObject?>(null)
    val lastBundle: StateFlow<JSONObject?> = _lastBundle

    /** The text box. Here rather than in the screen so a transcript can fill it. */
    private val _draft = MutableStateFlow("")
    val draft: StateFlow<String> = _draft

    private val _attachments = MutableStateFlow<List<Attachment>>(emptyList())
    val attachments: StateFlow<List<Attachment>> = _attachments

    /** When the voice message being recorded started, or null. */
    private val _recordingSince = MutableStateFlow<Long?>(null)
    val recordingSince: StateFlow<Long?> = _recordingSince

    /** Send was tapped and held pictures and videos are uploading before the message goes. */
    private val _sending = MutableStateFlow(false)
    val sending: StateFlow<Boolean> = _sending

    /**
     * The chat item of the message whose reply never came back and that can
     * be sent again ([sendAgain]), or null. Only the latest message can:
     * sending a new one drops the offer.
     */
    private val _unanswered = MutableStateFlow<Int?>(null)
    val unanswered: StateFlow<Int?> = _unanswered

    /**
     * The host's "Logs in bug reports" setting, for the choice at the top of
     * the chat. Read on first use and again whenever the chat comes on
     * screen, because the host may change it elsewhere.
     */
    private val _logsMode = MutableStateFlow(LogsMode.REDACTED)
    private var logsModeRead = false
    val logsMode: StateFlow<LogsMode> get() {
        if (!logsModeRead) {
            logsModeRead = true
            _logsMode.value = hostLogsMode()
        }
        return _logsMode
    }

    /**
     * The hub app id this chat talks as: [com.mirrorapps.kit.FeedbackOptions.app],
     * else the host's first app. Read after init.
     */
    private val _app = MutableStateFlow("")
    val app: StateFlow<String> get() {
        if (_app.value.isEmpty()) _app.value = initialApp()
        return _app
    }

    private var sessionId: String? = null
    private var nextId = 0

    /** One message as it goes to the hub, kept so it can go again. */
    private class Outgoing(
        val itemId: Int,
        val app: String,
        val text: String,
        val media: List<String>,
        /** The bundle of a chat's first message: it goes again while the hub hasn't named a session. */
        val bundle: JSONObject?,
    ) {
        /** Times the kit has sent it again by itself ([ResendRules]). */
        var resent = 0
    }

    /** What came of one request to the hub. */
    private class Reply(
        /** The agent asked for full logs, with this reason. */
        val consent: String?,
        /** Why no answer came back, or null when one did. */
        val lost: String?,
    )

    /** The message behind [unanswered]. */
    private var waitingToResend: Outgoing? = null

    /** Send [waitingToResend] again when the app is back on screen. */
    private var resendWhenBack = false
    private var watching = false
    private var lastActivityMs = 0L
    private val uploads = HashMap<Int, Job>()

    /** Held pictures' clean copies and held videos, by attachment id (see [attachShared], [attachVideo]). */
    private class Held(val file: File, val source: MediaSource)
    private val held = HashMap<Int, Held>()
    private var heldSwept = false

    /**
     * Voice messages still being transcribed, by attachment id: their words,
     * or "" when none come. A message sent before they're back waits for them.
     */
    private val transcripts = HashMap<Int, CompletableDeferred<String>>()
    private var voice: VoiceRecorder? = null

    /** True when replies come from the host's stand-in. */
    val usingStandIn: Boolean
        get() = MirrorAppsKit.config.feedback.standIn() != null

    private var http: FeedbackTransport? = null
    private var httpMedia: MediaClient? = null

    private fun transport(): FeedbackTransport {
        MirrorAppsKit.config.feedback.standIn()?.let { return it }
        val config = MirrorAppsKit.config
        return http ?: HttpFeedbackTransport(
            sharedClient = config.httpClient,
            messageUrl = "${config.baseUrl}/v1/feedback/message",
            consentUrl = "${config.baseUrl}/v1/feedback/consent",
            installId = MirrorAppsKit.installId(),
            accessCode = { config.credentialNow() },
        ).also { http = it }
    }

    private fun media(): MediaClient {
        MirrorAppsKit.config.feedback.standIn()?.let { return it }
        val config = MirrorAppsKit.config
        return httpMedia ?: HttpMediaClient(
            sharedClient = config.httpClient,
            base = config.baseUrl,
            credential = { config.credentialNow() },
        ).also { httpMedia = it }
    }

    private val log get() = MirrorAppsKit.log

    // -------------------------------------------------------------------------
    // Chat
    // -------------------------------------------------------------------------

    /** Call when the chat comes on screen. */
    fun onShown(context: Context? = null) {
        _logsMode.value = hostLogsMode()
        if (resendWhenBack && context != null) {
            backOnScreen(context, "chat shown")
            return
        }
        if (!_busy.value && _items.value.isNotEmpty() &&
            System.currentTimeMillis() - lastActivityMs > IDLE_RESET_MS
        ) {
            reset()
        }
    }

    /** New chat. Drops the transcript, the session and the bundle; the composer stays. */
    fun reset() {
        if (_busy.value) return
        sessionId = null
        dropResend()
        _items.value = emptyList()
        _consentReason.value = null
        _lastBundle.value = null
        log.d(TAG, "reset")
    }

    private fun initialApp(): String {
        val config = MirrorAppsKit.config
        return config.feedback.app?.takeIf { it.isNotBlank() } ?: config.apps.first().id
    }

    /**
     * The user picked Full, Redacted or None at the top of the chat. Saved
     * through the host; a chat's first message sends its logs this way.
     */
    fun chooseLogs(mode: LogsMode) {
        runCatching { MirrorAppsKit.config.feedback.setLogsMode(mode) }
        _logsMode.value = hostLogsMode()
        log.i(TAG, "logs: ${_logsMode.value.wire} (chosen in chat)")
    }

    fun setDraft(text: String) {
        _draft.value = text
    }

    /**
     * Ready to send: words (typed, or a voice message), with any pictures
     * and videos; nothing still uploading or being prepared; not recording.
     */
    fun canSend(): Boolean {
        if (_busy.value || _sending.value || _recordingSince.value != null) return false
        val atts = _attachments.value
        if (atts.any { it.state == AttachState.UPLOADING || it.state == AttachState.PREPARING }) return false
        return ComposerRules.canSend(_draft.value, atts.filter { it.going }.map { it.kind })
    }

    /**
     * Enter on a keyboard: sends when the Send button would, and does
     * nothing otherwise. Logged, so a report shows the key arrived.
     */
    fun sendFromKeyboard(context: Context) {
        val ready = canSend()
        log.i(TAG, "keyboard Enter: " + if (ready) "send" else "nothing to send yet")
        if (ready) send(context)
    }

    /** The text box's hint: asks for words while a picture or video waits without them. */
    fun hint(default: String): String = ComposerRules.hint(
        _draft.value,
        _attachments.value.filter { it.going || it.state == AttachState.PREPARING || it.state == AttachState.UPLOADING }.map { it.kind },
        default,
    )

    /**
     * Sends the text box and the uploaded attachments. A voice message still
     * being transcribed holds the message (shown at once, marked
     * "Transcribing…") until its words are back, so they go as its text.
     * Held pictures and videos upload first, the words staying in the box
     * meanwhile; if one doesn't make it, nothing is sent and it says why.
     */
    fun send(context: Context) {
        if (!canSend()) return
        val ctx = context.applicationContext
        val holding = _attachments.value.filter { it.held }.map { it.id }
        if (holding.isNotEmpty()) {
            uploadHeldThenSend(ctx, holding)
            return
        }
        val text = _draft.value.trim()
        val sending = _attachments.value.filter { it.sendable }.take(MAX_MEDIA)
        val mediaIds = sending.mapNotNull { it.mediaId }
        val waiting = sending.mapNotNull { transcripts[it.id] }
        watchApp(ctx)
        // A new message: an older one without a reply keeps its note but
        // can't be sent again after it.
        dropResend()
        _draft.value = ""
        // Sent ones leave the composer; failed ones go too (nothing to retry).
        _attachments.value = _attachments.value.filter { a ->
            a.state != AttachState.FAILED && sending.none { it.id == a.id }
        }
        _busy.value = true
        lastActivityMs = System.currentTimeMillis()
        val itemId = nextId++
        append(
            Item(
                itemId,
                Role.USER,
                text,
                attachments = sending.filter { it.thumb == null }.map { it.label },
                thumbs = sending.mapNotNull { it.thumb },
                transcribing = waiting.isNotEmpty(),
            ),
        )
        val about = app.value
        scope.launch {
            val consent = try {
                var full = text
                if (waiting.isNotEmpty()) {
                    log.i(TAG, "send: waiting for ${waiting.size} voice transcript(s)")
                    val words = waiting.map { it.await() }
                    full = VoiceWords.append(text, words)
                    update(itemId) { it.copy(text = full, transcribing = false) }
                    val heard = words.count { it.isNotBlank() }
                    log.i(TAG, "send: $heard of ${waiting.size} transcript(s) back, ${full.length} chars")
                    if (heard < waiting.size) status(NO_WORDS)
                    lastActivityMs = System.currentTimeMillis()
                }
                val bundle = if (sessionId == null) {
                    DiagnosticBundle.build(ctx, about, hostLogsMode()).also { _lastBundle.value = it }
                } else null
                log.i(TAG, "send: app=$about first=${bundle != null} media=${mediaIds.size} standIn=$usingStandIn")
                deliver(Outgoing(itemId, about, full, mediaIds, bundle))
            } finally {
                _busy.value = false
            }
            askConsent(consent, ctx)
        }
    }

    /**
     * Sends the message whose reply never came back ([unanswered]) again:
     * the user tapped "Send again". It goes as it went before, with the same
     * words and attachments.
     */
    fun sendAgain(context: Context) {
        val out = waitingToResend ?: return
        if (_busy.value || _sending.value) return
        // The user asked: the kit may again send it by itself if this one is lost too.
        out.resent = 0
        log.i(TAG, "send again: tapped")
        resend(context.applicationContext, out)
    }

    private fun resend(ctx: Context, out: Outgoing) {
        dropResend()
        update(out.itemId) { it.copy(noReply = false) }
        _busy.value = true
        lastActivityMs = System.currentTimeMillis()
        scope.launch {
            val consent = try {
                deliver(out)
            } finally {
                _busy.value = false
            }
            askConsent(consent, ctx)
        }
    }

    /**
     * Sends [out] and shows the reply. A reply that never comes back is sent
     * again as [ResendRules] says, or left for "Send again". Returns the
     * reason the agent asked for full logs, if it did. Runs while [_busy].
     */
    private suspend fun deliver(out: Outgoing): String? {
        while (true) {
            // The hub may have named a session before the answer was lost:
            // then it has the bundle already, and the message joins that chat.
            val sid = sessionId
            val message = FeedbackMessage(out.app, sid, out.text, if (sid == null) out.bundle else null, out.media)
            val reply = collectReply(transport().send(message))
            val why = reply.lost ?: return reply.consent
            val onScreen = onScreen()
            val next = ResendRules.next(out.resent, onScreen)
            log.w(
                TAG,
                "reply lost: $why (app ${if (onScreen) "on screen" else "away"}, sent again ${out.resent}x so far) -> " +
                    when (next) {
                        ResendRules.Next.NOW -> "sending again in ${ResendRules.PAUSE_MS / 1000} s"
                        ResendRules.Next.WHEN_BACK -> "sending again when the app is back on screen"
                        ResendRules.Next.ASK -> "offering Send again"
                    },
            )
            when (next) {
                ResendRules.Next.NOW -> {
                    out.resent++
                    delay(ResendRules.PAUSE_MS)
                    lastActivityMs = System.currentTimeMillis()
                }
                ResendRules.Next.WHEN_BACK -> {
                    out.resent++
                    offerResend(out, whenBack = true)
                    return null
                }
                ResendRules.Next.ASK -> {
                    offerResend(out, whenBack = false)
                    status(why)
                    return null
                }
            }
        }
    }

    /** Marks [out] as without a reply, offering "Send again" (and, [whenBack], sending it then). */
    private fun offerResend(out: Outgoing, whenBack: Boolean) {
        update(out.itemId) { it.copy(noReply = true) }
        waitingToResend = out
        resendWhenBack = whenBack
        _unanswered.value = out.itemId
    }

    private fun dropResend() {
        waitingToResend = null
        resendWhenBack = false
        _unanswered.value = null
    }

    /** The app came back on screen: a message waiting for that goes again now. */
    private fun backOnScreen(ctx: Context, how: String) {
        if (!resendWhenBack) return
        val out = waitingToResend ?: return
        if (_busy.value || _sending.value) return
        log.i(TAG, "send again: app back on screen ($how)")
        resend(ctx.applicationContext, out)
    }

    /**
     * Whether the app is in front of the user: not behind another app and
     * not with the screen off. True when the phone won't say.
     */
    private fun onScreen(): Boolean = runCatching {
        val info = ActivityManager.RunningAppProcessInfo()
        ActivityManager.getMyMemoryState(info)
        info.importance <= ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND
    }.getOrDefault(true)

    /**
     * Notices the app coming back on screen (any of the host's screens, not
     * only the chat), for [resendWhenBack]. Once per process, on the first
     * message sent.
     */
    private fun watchApp(ctx: Context) {
        if (watching) return
        val app = ctx.applicationContext as? Application ?: return
        watching = true
        app.registerActivityLifecycleCallbacks(object : Application.ActivityLifecycleCallbacks {
            override fun onActivityStarted(activity: Activity) = backOnScreen(activity, "app opened")
            override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit
            override fun onActivityResumed(activity: Activity) = Unit
            override fun onActivityPaused(activity: Activity) = Unit
            override fun onActivityStopped(activity: Activity) {
                if (_busy.value) log.i(TAG, "left the app while a reply is on its way")
            }
            override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
            override fun onActivityDestroyed(activity: Activity) = Unit
        })
    }

    /**
     * The user's answer to the full-logs dialog. Allow is standing
     * permission: it moves "Logs in bug reports" to Full, so later reports
     * don't ask again.
     */
    fun answerConsent(context: Context, granted: Boolean) {
        _consentReason.value = null
        val sid = sessionId ?: return
        val ctx = context.applicationContext
        if (granted) {
            runCatching { MirrorAppsKit.config.feedback.setLogsMode(LogsMode.FULL) }
            _logsMode.value = hostLogsMode()
        }
        log.i(TAG, "consent: granted=$granted")
        sendConsent(ctx, sid, granted)
    }

    private fun sendConsent(ctx: Context, sid: String, granted: Boolean) {
        _busy.value = true
        lastActivityMs = System.currentTimeMillis()
        val about = app.value
        scope.launch {
            val reply = try {
                val bundle = if (granted) {
                    DiagnosticBundle.build(ctx, about, LogsMode.FULL).also { _lastBundle.value = it }
                } else null
                collectReply(transport().consent(about, sid, granted, bundle))
            } finally {
                _busy.value = false
            }
            reply.lost?.let { status(it) }
            askConsent(reply.consent, ctx)
        }
    }

    private fun hostLogsMode(): LogsMode =
        runCatching { MirrorAppsKit.config.feedback.logsMode() }.getOrDefault(LogsMode.REDACTED)

    /**
     * Shows one reply as it streams in. Says why no answer came back when
     * the hub's answer was lost on the way ([FeedbackEvent.Error.lost]) and
     * nothing of it had arrived; the caller decides what to do then.
     */
    private suspend fun collectReply(reply: Flow<FeedbackEvent>): Reply {
        val agentId = nextId++
        append(Item(agentId, Role.AGENT, ""))
        val started = System.currentTimeMillis()
        var pendingConsent: String? = null
        // Something of the agent's turn arrived: its words, its outcome, or
        // the hub's own error (a daily cap, an expired chat).
        var answered = false
        var lost: String? = null
        try {
            reply.collect { event ->
                lastActivityMs = System.currentTimeMillis()
                when (event) {
                    is FeedbackEvent.Session -> sessionId = event.sessionId
                    is FeedbackEvent.Delta -> {
                        if (event.text.isNotEmpty()) answered = true
                        update(agentId) { it.copy(text = it.text + event.text) }
                    }
                    is FeedbackEvent.OfferPreview -> update(agentId) { it.copy(offersPreview = true) }
                    is FeedbackEvent.ConsentRequest -> {
                        answered = true
                        pendingConsent = event.reason
                    }
                    is FeedbackEvent.Outcome -> {
                        answered = true
                        when (event.kind) {
                            "filed" -> status("Sent as a bug report")
                            "resolved" -> status("Marked as solved")
                            else -> Unit
                        }
                    }
                    is FeedbackEvent.Error -> if (event.lost) {
                        lost = event.message
                    } else {
                        answered = true
                        status(event.message)
                    }
                    is FeedbackEvent.Done -> Unit
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log.w(TAG, "reply failed", e)
            lost = "Couldn't reach Feedback. Check your connection and try again."
        } finally {
            _items.value = _items.value.filterNot { it.id == agentId && it.text.isEmpty() && !it.offersPreview }
        }
        val secs = (System.currentTimeMillis() - started) / 1000
        if (lost != null && answered) {
            // The answer got here; only the end of the stream didn't.
            log.w(TAG, "reply: ${secs}s, arrived but the stream stopped early")
            lost = null
        } else {
            log.i(TAG, "reply: ${secs}s" + if (lost != null) ", none came back" else "")
        }
        return Reply(pendingConsent, lost)
    }

    /** The agent asked for full logs: ask the user, or answer yes at once when logs are already Full. */
    private fun askConsent(reason: String?, ctx: Context) {
        if (reason == null) return
        val sid = sessionId ?: return
        // Already on Full: the user said yes once, don't ask again.
        if (hostLogsMode() == LogsMode.FULL) {
            log.i(TAG, "consent: auto (logs already Full)")
            sendConsent(ctx, sid, granted = true)
        } else {
            _consentReason.value = reason
        }
    }

    // -------------------------------------------------------------------------
    // Media
    // -------------------------------------------------------------------------

    /** A picture or video from the picker: read it and upload it now. */
    fun attach(context: Context, uri: Uri, kind: MediaKind) {
        if (_attachments.value.size >= MAX_MEDIA) {
            status("That's the most attachments one message can carry.")
            return
        }
        val ctx = context.applicationContext
        val id = nextId++
        add(Attachment(id, kind, labelFor(kind, 0L), AttachState.UPLOADING))
        uploads[id] = scope.launch {
            // The preview first: it's quick, and the picker's permission to
            // read the file may not outlast the upload.
            val thumb = withContext(Dispatchers.IO) { Thumbnails.load(ctx, uri, kind) }
            if (thumb != null) change(id) { it.copy(thumb = thumb) }
            val source = withContext(Dispatchers.IO) {
                runCatching { MediaReader.read(ctx, uri, kind) }.getOrNull()
            }
            if (source == null) {
                change(id) { it.copy(state = AttachState.FAILED, error = "Couldn't read that file.") }
                return@launch
            }
            change(id) { it.copy(label = labelFor(kind, source.durationMs)) }
            upload(id, source)
        }
    }

    /** Starts a voice message. The caller has the RECORD_AUDIO permission. */
    fun startVoice(context: Context): Boolean {
        if (_recordingSince.value != null) return true
        if (_attachments.value.size >= MAX_MEDIA) {
            status("That's the most attachments one message can carry.")
            return false
        }
        val r = voice ?: VoiceRecorder(context.applicationContext).also { voice = it }
        if (!r.start()) {
            status("Couldn't use the microphone.")
            return false
        }
        _recordingSince.value = r.startedAt
        return true
    }

    /** Stops the voice message and uploads it; its transcript fills the text box. */
    fun stopVoice() {
        val r = voice ?: return
        _recordingSince.value = null
        val source = r.stop() ?: return
        val id = nextId++
        add(Attachment(id, MediaKind.AUDIO, labelFor(MediaKind.AUDIO, source.durationMs), AttachState.UPLOADING))
        uploads[id] = scope.launch { upload(id, source) }
    }

    fun cancelVoice() {
        voice?.cancel()
        _recordingSince.value = null
    }

    /** Takes an attachment out of the composer, stopping its upload. A held picture or video never leaves the phone. */
    fun removeAttachment(id: Int) {
        uploads.remove(id)?.cancel()
        held.remove(id)?.file?.delete()
        _attachments.value = _attachments.value.filterNot { it.id == id }
    }

    /**
     * A picture another app shared to the host. [file] is the host's own
     * copy (made while the sharing app's permission lasted); the kit makes a
     * clean copy of it with no hidden details ([CleanPicture]) and deletes
     * [file]. The picture joins the draft and stays on the phone until the
     * user taps Send, and goes only with their words. [recordedAt] is when
     * it was taken, when the host knows. False when the composer is full
     * (the host deletes [file] then).
     */
    fun attachShared(context: Context, file: File, recordedAt: Long? = null): Boolean {
        if (_attachments.value.size >= MAX_MEDIA) return false
        val ctx = context.applicationContext
        val dir = heldDir(ctx)
        val id = nextId++
        add(Attachment(id, MediaKind.IMAGE, labelFor(MediaKind.IMAGE, 0L), AttachState.PREPARING, held = true))
        lastActivityMs = System.currentTimeMillis()
        uploads[id] = scope.launch {
            val copy = File(dir, "held-$id-${System.currentTimeMillis()}")
            try {
                val thumb = withContext(Dispatchers.IO) { Thumbnails.loadFile(file) }
                if (thumb != null) change(id) { it.copy(thumb = thumb) }
                val clean = withContext(Dispatchers.Default) { CleanPicture.write(file, copy) }
                if (clean == null) {
                    change(id) { it.copy(state = AttachState.FAILED, held = false, error = unreadable(MediaKind.IMAGE)) }
                    return@launch
                }
                val source = MediaReader.fromFile(
                    copy,
                    MediaKind.IMAGE,
                    clean.contentType,
                    recordedAt ?: System.currentTimeMillis(),
                    0L,
                )
                held[id] = Held(copy, source)
                change(id) { it.copy(state = AttachState.WAITING) }
                log.i(TAG, "shared picture: in the draft, on the phone until Send")
            } finally {
                file.delete()
                if (id !in held) copy.delete()
                // Send waits while it's preparing, so no upload has taken this slot.
                uploads.remove(id)
            }
        }
        return true
    }

    /**
     * A video the host made itself, an MP4 in its own storage. It joins the
     * draft the way a picture from [attachShared] does: it stays on the
     * phone until the user taps Send, and goes only with their words. The
     * kit takes [file] over and deletes it once it's uploaded or taken out.
     * [recordedAt] is when the recording started (phone clock, ms). False
     * when the composer is full (the host keeps [file] then).
     */
    fun attachVideo(context: Context, file: File, recordedAt: Long, durationMs: Long): Boolean {
        if (_attachments.value.size >= MAX_MEDIA) return false
        val dir = heldDir(context.applicationContext)
        val id = nextId++
        add(Attachment(id, MediaKind.VIDEO, labelFor(MediaKind.VIDEO, durationMs), AttachState.PREPARING, held = true))
        lastActivityMs = System.currentTimeMillis()
        uploads[id] = scope.launch {
            val own = File(dir, "held-$id-${System.currentTimeMillis()}.mp4")
            try {
                val thumb = withContext(Dispatchers.IO) {
                    if (!file.renameTo(own)) file.copyTo(own, overwrite = true)
                    Thumbnails.loadVideo(own)
                }
                held[id] = Held(own, MediaReader.fromFile(own, MediaKind.VIDEO, "video/mp4", recordedAt, durationMs))
                change(id) { it.copy(state = AttachState.WAITING, thumb = thumb) }
                log.i(TAG, "host's video: ${own.length()}B, ${durationMs}ms, in the draft, on the phone until Send")
            } catch (e: IOException) {
                log.w(TAG, "host's video: couldn't take it over (${e.javaClass.simpleName})")
                change(id) { it.copy(state = AttachState.FAILED, held = false, error = unreadable(MediaKind.VIDEO)) }
            } finally {
                file.delete()
                if (id !in held) own.delete()
                // Send waits while it's preparing, so no upload has taken this slot.
                uploads.remove(id)
            }
        }
        return true
    }

    private fun unreadable(kind: MediaKind) =
        if (kind == MediaKind.VIDEO) "Couldn't read that video." else "Couldn't read that picture."

    /**
     * Where held pictures' clean copies and held videos live. Emptied on
     * first use in each process: the chat is memory only, so anything
     * already there is what a dead process left behind.
     */
    private fun heldDir(ctx: Context): File {
        val dir = File(ctx.cacheDir, "kit_media/held").apply { mkdirs() }
        if (!heldSwept) {
            heldSwept = true
            dir.listFiles()?.forEach { it.delete() }
        }
        return dir
    }

    /**
     * Send with held pictures or videos: uploads them (their rows show the
     * progress, the words stay in the box), then sends as usual. When one
     * fails or is taken out meanwhile, nothing is sent: the failed one says
     * why and goes again on the next Send.
     */
    private fun uploadHeldThenSend(ctx: Context, ids: List<Int>) {
        _sending.value = true
        lastActivityMs = System.currentTimeMillis()
        log.i(TAG, "send: uploading ${ids.size} held attachment(s) first")
        scope.launch {
            try {
                val jobs = ids.mapNotNull { id ->
                    val h = held[id]
                    if (h == null) {
                        // Its copy is gone: say so rather than hold every Send.
                        change(id) { it.copy(state = AttachState.FAILED, held = false, error = unreadable(it.kind)) }
                        return@mapNotNull null
                    }
                    change(id) { it.copy(state = AttachState.UPLOADING, progress = 0f, error = null) }
                    scope.launch { upload(id, h.source) }.also { uploads[id] = it }
                }
                jobs.joinAll()
            } finally {
                _sending.value = false
            }
            val ok = ids.all { id -> _attachments.value.any { it.id == id && it.sendable } }
            if (ok) {
                send(ctx)
            } else {
                log.w(TAG, "send: a held attachment didn't upload; the message waits in the box")
            }
        }
    }

    private suspend fun upload(id: Int, source: MediaSource) {
        val result = media().upload(source, app.value) { p ->
            scope.launch { change(id) { it.copy(progress = p) } }
        }
        when (result) {
            // A held one stays held: the next Send tries it again.
            is MediaUpload.Failed -> change(id) { it.copy(state = AttachState.FAILED, error = result.message) }
            is MediaUpload.Done -> {
                val transcribing = result.status == "transcribing"
                // A held one is uploaded now: its copy is no longer needed.
                held.remove(id)?.file?.delete()
                change(id) {
                    it.copy(
                        state = if (transcribing && source.kind == MediaKind.AUDIO) AttachState.TRANSCRIBING else AttachState.READY,
                        mediaId = result.mediaId,
                        progress = 1f,
                        held = false,
                    )
                }
                if (transcribing && source.kind == MediaKind.AUDIO) {
                    val words = CompletableDeferred<String>()
                    transcripts[id] = words
                    try {
                        words.complete(awaitTranscript(id, result.mediaId))
                    } finally {
                        // Removed from the composer (cancelled): a message
                        // waiting on it goes without its words.
                        words.complete("")
                        transcripts.remove(id)
                    }
                }
            }
        }
        uploads.remove(id)
    }

    /**
     * Polls until the voice message is transcribed and returns its words, or
     * "" when there are none. While the attachment is still in the composer,
     * the words go in the text box; once it's been sent, the waiting message
     * takes them (see [send]).
     */
    private suspend fun awaitTranscript(id: Int, mediaId: String): String {
        val until = System.currentTimeMillis() + TRANSCRIPT_WAIT_MS
        while (System.currentTimeMillis() < until) {
            delay(TRANSCRIPT_POLL_MS)
            val s = media().state(mediaId) ?: continue
            when (s.status) {
                "transcribing", "uploading" -> continue
                "ready" -> {
                    val words = s.transcript?.trim().orEmpty()
                    val inComposer = _attachments.value.any { it.id == id }
                    if (words.isNotEmpty() && inComposer) {
                        _draft.value = VoiceWords.append(_draft.value, listOf(words))
                    }
                    change(id) {
                        it.copy(state = AttachState.READY, note = if (words.isEmpty()) "No words heard" else null)
                    }
                    log.i(TAG, "voice transcript: ${words.length} chars${if (inComposer) "" else " (message waiting)"}")
                    return words
                }
                else -> {
                    // No words (the backend couldn't transcribe it): the
                    // recording can still go with the message.
                    change(id) { it.copy(state = AttachState.READY, note = "Couldn't transcribe") }
                    log.w(TAG, "voice transcript: ${s.status}${s.error?.let { " (${it.take(160)})" }.orEmpty()}")
                    return ""
                }
            }
        }
        change(id) { it.copy(state = AttachState.READY, note = "Couldn't transcribe") }
        log.w(TAG, "voice transcript: still not ready, sending without it")
        return ""
    }

    private fun labelFor(kind: MediaKind, durationMs: Long): String {
        val name = when (kind) {
            MediaKind.IMAGE -> "Picture"
            MediaKind.VIDEO -> "Video"
            MediaKind.AUDIO -> "Voice"
        }
        if (durationMs <= 0) return name
        val s = (durationMs + 500) / 1000
        return "$name ${s / 60}:${(s % 60).toString().padStart(2, '0')}"
    }

    // -------------------------------------------------------------------------

    private fun status(text: String) {
        append(Item(nextId++, Role.STATUS, text))
    }

    private fun append(item: Item) {
        _items.value = _items.value + item
    }

    private fun update(id: Int, change: (Item) -> Item) {
        _items.value = _items.value.map { if (it.id == id) change(it) else it }
    }

    private fun add(a: Attachment) {
        _attachments.value = _attachments.value + a
    }

    private fun change(id: Int, f: (Attachment) -> Attachment) {
        _attachments.value = _attachments.value.map { if (it.id == id) f(it) else it }
    }
}
