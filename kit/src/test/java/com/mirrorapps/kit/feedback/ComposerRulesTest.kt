package com.mirrorapps.kit.feedback

import com.mirrorapps.kit.feedback.media.MediaKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** A picture or video never goes without words; a voice message counts as words. */
class ComposerRulesTest {
    private val image = MediaKind.IMAGE
    private val video = MediaKind.VIDEO
    private val voice = MediaKind.AUDIO
    private val default = "Describe the problem"

    @Test fun `text alone can be sent`() {
        assertTrue(ComposerRules.canSend("the map froze", emptyList()))
    }

    @Test fun `nothing at all can't be sent`() {
        assertFalse(ComposerRules.canSend("", emptyList()))
        assertFalse(ComposerRules.canSend("   ", emptyList()))
    }

    @Test fun `a picture alone can't be sent`() {
        assertFalse(ComposerRules.canSend("", listOf(image)))
        assertFalse(ComposerRules.canSend(" \n", listOf(image, image)))
    }

    @Test fun `a video alone can't be sent`() {
        assertFalse(ComposerRules.canSend("", listOf(video)))
    }

    @Test fun `a picture with words can be sent`() {
        assertTrue(ComposerRules.canSend("this screen", listOf(image)))
    }

    @Test fun `a voice message counts as words`() {
        assertTrue(ComposerRules.canSend("", listOf(voice)))
        assertTrue(ComposerRules.canSend("", listOf(image, voice)))
        assertTrue(ComposerRules.canSend("", listOf(video, voice)))
    }

    @Test fun `the hint asks for words about what's waiting`() {
        assertEquals("Add a few words about the picture", ComposerRules.hint("", listOf(image), default))
        assertEquals("Add a few words about the pictures", ComposerRules.hint("", listOf(image, image), default))
        assertEquals("Add a few words about the video", ComposerRules.hint("", listOf(video), default))
        assertEquals("Add a few words about what's attached", ComposerRules.hint("", listOf(image, video), default))
    }

    @Test fun `the usual hint otherwise`() {
        assertEquals(default, ComposerRules.hint("", emptyList(), default))
        assertEquals(default, ComposerRules.hint("", listOf(voice), default))
        assertEquals(default, ComposerRules.hint("", listOf(image, voice), default))
    }

    @Test fun `a keyboard's Enter sends`() {
        assertEquals(EnterKey.SEND, ComposerRules.enterKey(fromKeyboard = true, shift = false))
    }

    @Test fun `a keyboard's Shift+Enter is a new line`() {
        assertEquals(EnterKey.NEW_LINE, ComposerRules.enterKey(fromKeyboard = true, shift = true))
    }

    @Test fun `the on-screen keyboard's Enter is left to the text box`() {
        assertEquals(EnterKey.TEXT_BOX, ComposerRules.enterKey(fromKeyboard = false, shift = false))
        assertEquals(EnterKey.TEXT_BOX, ComposerRules.enterKey(fromKeyboard = false, shift = true))
    }

    @Test fun `a new line goes where the cursor is`() {
        assertEquals(Pair("the map\n froze", 8), ComposerRules.newLine("the map froze", 7, 7))
        assertEquals(Pair("the map froze\n", 14), ComposerRules.newLine("the map froze", 13, 13))
        assertEquals(Pair("\nthe map", 1), ComposerRules.newLine("the map", 0, 0))
        assertEquals(Pair("\n", 1), ComposerRules.newLine("", 0, 0))
    }

    @Test fun `a new line replaces the selected words`() {
        assertEquals(Pair("the \n froze", 5), ComposerRules.newLine("the map froze", 4, 7))
        assertEquals(Pair("the \n froze", 5), ComposerRules.newLine("the map froze", 7, 4))
    }

    @Test fun `a cursor past the end stays in the text`() {
        assertEquals(Pair("ab\n", 3), ComposerRules.newLine("ab", 5, 9))
        assertEquals(Pair("\nab", 1), ComposerRules.newLine("ab", -1, -1))
    }
}
