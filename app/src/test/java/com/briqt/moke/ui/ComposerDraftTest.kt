package com.briqt.moke.ui

import org.junit.Assert.assertEquals
import org.junit.Test

class ComposerDraftTest {
    @Test fun `draft gets a separating space only when needed`() {
        assertEquals("/a.png ", appendToDraft("", "/a.png "))
        assertEquals("look /a.png ", appendToDraft("look", "/a.png "))
        assertEquals("look /a.png ", appendToDraft("look ", "/a.png "))
        assertEquals("line\n/a.png ", appendToDraft("line\n", "/a.png "))
        assertEquals("look", appendToDraft("look", ""))
    }
}
