package com.mirrorapps.kit.feedback

import com.mirrorapps.kit.feedback.ResendRules.Next
import org.junit.Assert.assertEquals
import org.junit.Test

class ResendRulesTest {

    @Test fun `on screen it goes again at once, twice, then asks`() {
        assertEquals(Next.NOW, ResendRules.next(resent = 0, onScreen = true))
        assertEquals(Next.NOW, ResendRules.next(resent = 1, onScreen = true))
        assertEquals(Next.ASK, ResendRules.next(resent = 2, onScreen = true))
    }

    @Test fun `away it tries once, then waits for the app to be back`() {
        assertEquals(Next.NOW, ResendRules.next(resent = 0, onScreen = false))
        assertEquals(Next.WHEN_BACK, ResendRules.next(resent = 1, onScreen = false))
        assertEquals(Next.ASK, ResendRules.next(resent = 2, onScreen = false))
    }

    @Test fun `lost while away, then again once back, it asks`() {
        // Lost away: once more at once; lost away again: wait; sent again
        // on return (the second resend); lost on screen: the user decides.
        var resent = 0
        assertEquals(Next.NOW, ResendRules.next(resent, onScreen = false)); resent++
        assertEquals(Next.WHEN_BACK, ResendRules.next(resent, onScreen = false)); resent++
        assertEquals(Next.ASK, ResendRules.next(resent, onScreen = true))
    }
}
