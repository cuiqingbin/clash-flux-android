package com.clashflux.android.ui.components

import android.content.ClipDescription
import org.junit.Assert.assertEquals
import org.junit.Test

class ClipboardHelperTest {

    @Test
    fun sensitiveClipExtraKey_returnsExpectedKeyAcrossSdkLevels() {
        assertEquals(EXTRA_IS_SENSITIVE_COMPAT, sensitiveClipExtraKey(sdkInt = 26))
        assertEquals(EXTRA_IS_SENSITIVE_COMPAT, sensitiveClipExtraKey(sdkInt = 32))
        assertEquals(ClipDescription.EXTRA_IS_SENSITIVE, sensitiveClipExtraKey(sdkInt = 33))
        assertEquals(ClipDescription.EXTRA_IS_SENSITIVE, sensitiveClipExtraKey(sdkInt = 36))
        assertEquals("android.content.extra.IS_SENSITIVE", ClipDescription.EXTRA_IS_SENSITIVE)
    }
}
