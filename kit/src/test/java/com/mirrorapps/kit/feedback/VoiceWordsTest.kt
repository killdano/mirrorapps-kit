package com.mirrorapps.kit.feedback

import org.junit.Assert.assertEquals
import org.junit.Test

/** A voice message's words joined to what was typed, as sent or put in the text box. */
class VoiceWordsTest {

    @Test fun `words alone become the text`() {
        assertEquals("the map froze", VoiceWords.append("", listOf("the map froze")))
    }

    @Test fun `words follow what was typed`() {
        assertEquals("Dash: the map froze", VoiceWords.append("Dash:  ", listOf(" the map froze ")))
    }

    @Test fun `empty and blank transcripts are skipped`() {
        assertEquals("typed", VoiceWords.append("typed", listOf("", "  ")))
        assertEquals("", VoiceWords.append("", listOf("")))
    }

    @Test fun `several voice messages keep their order`() {
        assertEquals("one two three", VoiceWords.append("one", listOf("two", "", "three")))
    }
}
