package com.mirrorapps.kit.feedback

/** A voice message's words joined to what the user typed. Pure, for tests. */
internal object VoiceWords {
    /** [text], then each non-blank entry of [words], one space apart. */
    fun append(text: String, words: List<String>): String {
        val parts = words.map { it.trim() }.filter { it.isNotEmpty() }
        val head = text.trimEnd()
        return (if (head.isEmpty()) parts else listOf(head) + parts).joinToString(" ")
    }
}
