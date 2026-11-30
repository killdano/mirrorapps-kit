package com.mirrorapps.kit.feedback.media

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Shared pictures: screenshots keep their size and stay lossless; huge photos are halved. */
class CleanPictureRulesTest {

    @Test fun `phone screenshots keep their full size`() {
        assertEquals(1, CleanPictureRules.sampleSize(1080, 2400))
        assertEquals(1, CleanPictureRules.sampleSize(2176, 1812))
        // A long scrolling screenshot.
        assertEquals(1, CleanPictureRules.sampleSize(1080, 12000))
    }

    @Test fun `a 12 MP photo keeps its size`() {
        assertEquals(1, CleanPictureRules.sampleSize(4000, 3000))
    }

    @Test fun `a 50 MP photo is halved`() {
        assertEquals(2, CleanPictureRules.sampleSize(8160, 6120))
    }

    @Test fun `a 200 MP photo is quartered`() {
        assertEquals(4, CleanPictureRules.sampleSize(16320, 12240))
    }

    @Test fun `no size, no scaling`() {
        assertEquals(1, CleanPictureRules.sampleSize(0, 0))
        assertEquals(1, CleanPictureRules.sampleSize(-1, 100))
    }

    @Test fun `screenshots and drawings stay lossless`() {
        assertTrue(CleanPictureRules.lossless("image/png"))
        assertTrue(CleanPictureRules.lossless("IMAGE/PNG"))
        assertTrue(CleanPictureRules.lossless("image/gif"))
        assertTrue(CleanPictureRules.lossless("image/bmp"))
    }

    @Test fun `photos become JPEG`() {
        assertFalse(CleanPictureRules.lossless("image/jpeg"))
        assertFalse(CleanPictureRules.lossless("image/heif"))
        assertFalse(CleanPictureRules.lossless("image/webp"))
        assertFalse(CleanPictureRules.lossless(null))
    }
}
