package com.example.carwithin

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AndroidUpdatesTagTest {
    @Test
    fun acceptsStableAndBetaReleaseTags() {
        assertTrue(AndroidUpdates.isSupportedTag("v1.0.7"))
        assertTrue(AndroidUpdates.isSupportedTag("v1.0.7-android"))
        assertTrue(AndroidUpdates.isSupportedTag("v1.0.7-beta.1"))
        assertTrue(AndroidUpdates.isSupportedTag("v1.0.7-beta.2"))
        assertTrue(AndroidUpdates.isSupportedTag("v1.0.7-rc.1"))
    }

    @Test
    fun rejectsMalformedOrUnknownPrereleaseTags() {
        assertFalse(AndroidUpdates.isSupportedTag("1.0.7-beta.1"))
        assertFalse(AndroidUpdates.isSupportedTag("v1.0.7-beta"))
        assertFalse(AndroidUpdates.isSupportedTag("v1.0.7-preview.1"))
        assertFalse(AndroidUpdates.isSupportedTag("v1.0"))
    }
}
