package com.clashflux.android.ui.components

import android.content.ClipDescription
import kotlinx.coroutines.CancellationException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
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

    @Test
    fun readClipboardTextSafely_returnsEmptyAndInvokesErrorCallbackOnSecurityOrRuntimeException() {
        assertEquals("https://example.com/sub.yaml", readClipboardTextSafely(readText = { "https://example.com/sub.yaml" }))
        assertEquals("", readClipboardTextSafely(readText = { null }))

        var securityErr: RuntimeException? = null
        val secResult =
            readClipboardTextSafely(
                readText = { throw SecurityException("denied content uri") },
                onError = { securityErr = it },
            )
        assertEquals("", secResult)
        assertTrue(securityErr is SecurityException)

        var runtimeErr: RuntimeException? = null
        val rtResult =
            readClipboardTextSafely(
                readText = { throw RuntimeException("TransactionTooLargeException") },
                onError = { runtimeErr = it },
            )
        assertEquals("", rtResult)
        assertTrue(runtimeErr is RuntimeException)

        var caughtCancel = false
        try {
            readClipboardTextSafely(readText = { throw CancellationException("cancelled") })
        } catch (_: CancellationException) {
            caughtCancel = true
        }
        assertTrue("CancellationException must propagate", caughtCancel)
    }

    @Test
    fun writeClipboardSafely_suppressesSuccessCallbackAndReportsErrorOnException() {
        var successCount = 0
        var capturedError: RuntimeException? = null

        val ok =
            writeClipboardSafely(
                writeClip = {},
                onSuccess = { successCount++ },
                onError = { capturedError = it },
            )
        assertTrue(ok)
        assertEquals(1, successCount)
        assertNull(capturedError)

        val failedRuntime =
            writeClipboardSafely(
                writeClip = { throw RuntimeException("binder transaction failed") },
                onSuccess = { successCount++ },
                onError = { capturedError = it },
            )
        assertFalse(failedRuntime)
        assertEquals(1, successCount)
        assertTrue(capturedError is RuntimeException)

        capturedError = null
        val failedSecurity =
            writeClipboardSafely(
                writeClip = { throw SecurityException("clipboard denied") },
                onSuccess = { successCount++ },
                onError = { capturedError = it },
            )
        assertFalse(failedSecurity)
        assertEquals(1, successCount)
        assertTrue(capturedError is SecurityException)

        var caughtCancel = false
        try {
            writeClipboardSafely(writeClip = { throw CancellationException("cancelled") })
        } catch (_: CancellationException) {
            caughtCancel = true
        }
        assertTrue("CancellationException must propagate", caughtCancel)
    }
}
