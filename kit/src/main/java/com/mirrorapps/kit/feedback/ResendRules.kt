package com.mirrorapps.kit.feedback

/**
 * What happens to a message whose reply never came back (the hub's answer
 * was lost on the way: see [FeedbackEvent.Error.lost]). Pure, for tests.
 *
 * The kit sends it again by itself, at most [MAX_AUTO] times: at once while
 * the app is on screen, once while it's away (the phone may still let it
 * through), and after that when the app is back on screen. Then the message
 * offers "Send again".
 */
internal object ResendRules {
    /** Automatic resends of one message before it waits for the user. */
    const val MAX_AUTO = 2

    /** The pause before an automatic resend. */
    const val PAUSE_MS = 3_000L

    enum class Next {
        /** Send it again after [PAUSE_MS]. */
        NOW,

        /** Send it again when the app is back on screen. */
        WHEN_BACK,

        /** Leave it to the user: the message shows "Send again". */
        ASK,
    }

    /**
     * [resent] is how many times the kit has already sent this message
     * again by itself; [onScreen], whether the app is in front of the user
     * now (not behind another app, not with the screen off).
     */
    fun next(resent: Int, onScreen: Boolean): Next = when {
        resent >= MAX_AUTO -> Next.ASK
        onScreen -> Next.NOW
        resent == 0 -> Next.NOW
        else -> Next.WHEN_BACK
    }
}
