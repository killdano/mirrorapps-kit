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
}
