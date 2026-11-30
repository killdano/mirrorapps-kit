package com.mirrorapps.kit.feedback

import com.mirrorapps.kit.feedback.media.MediaKind

/**
 * The composer's rules, pure for tests. A picture or video never goes on
 * its own: the message needs words, typed or a voice message's.
 */
internal object ComposerRules {
    /**
     * Words for the message: typed text, or a voice message going with it
     * (its transcript becomes the text). [kinds] is what Send would carry.
     */
    fun hasWords(draft: String, kinds: List<MediaKind>): Boolean =
        draft.isNotBlank() || kinds.any { it == MediaKind.AUDIO }

    /** Send has something to send, and a picture or video has its words. */
    fun canSend(draft: String, kinds: List<MediaKind>): Boolean = hasWords(draft, kinds)

    /**
     * The text box's hint: asks for words while a picture or video is
     * waiting without them, else [default].
     */
    fun hint(draft: String, kinds: List<MediaKind>, default: String): String {
        if (hasWords(draft, kinds)) return default
        val pictures = kinds.count { it == MediaKind.IMAGE }
        val videos = kinds.count { it == MediaKind.VIDEO }
        return when {
            pictures + videos == 0 -> default
            videos == 0 -> if (pictures == 1) "Add a few words about the picture" else "Add a few words about the pictures"
            pictures == 0 -> if (videos == 1) "Add a few words about the video" else "Add a few words about the videos"
            else -> "Add a few words about what's attached"
        }
    }
}
