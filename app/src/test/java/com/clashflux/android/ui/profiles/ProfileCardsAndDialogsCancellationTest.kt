package com.clashflux.android.ui.profiles

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class ProfileCardsAndDialogsCancellationTest {
    @Test
    fun `runProfileFileIo propagates CancellationException and wraps normal exceptions`() =
        runTest {
            try {
                runProfileFileIo {
                    throw CancellationException("io cancelled")
                }
                fail("Expected CancellationException to propagate")
            } catch (expected: CancellationException) {
                assertEquals("io cancelled", expected.message)
            }

            val failed =
                runProfileFileIo {
                    throw IllegalStateException("disk error")
                }
            assertTrue(failed.isFailure)
            assertEquals("disk error", failed.exceptionOrNull()?.message)
        }

    @Test
    fun `loadProfileEditorData propagates CancellationException and wraps normal exceptions`() =
        runTest {
            try {
                loadProfileEditorData<String> {
                    throw CancellationException("load cancelled")
                }
                fail("Expected CancellationException to propagate")
            } catch (expected: CancellationException) {
                assertEquals("load cancelled", expected.message)
            }

            val failed =
                loadProfileEditorData<String> {
                    throw IllegalArgumentException("bad yaml")
                }
            assertTrue(failed.isFailure)
            assertEquals("bad yaml", failed.exceptionOrNull()?.message)
        }

    @Test
    fun `saveProfileEditorData propagates CancellationException resets saving state and falls back to false on normal failure`() =
        runTest {
            var saving = true
            try {
                saveProfileEditorData(
                    onSave = { _: String -> throw CancellationException("save cancelled") },
                    updatedData = "yaml",
                    onFinally = { saving = false },
                )
                fail("Expected CancellationException to propagate")
            } catch (expected: CancellationException) {
                assertEquals("save cancelled", expected.message)
            }
            assertFalse("isSaving must be reset in finally when cancelled", saving)

            saving = true
            val ok =
                saveProfileEditorData(
                    onSave = { _: String -> throw IllegalStateException("write failed") },
                    updatedData = "yaml",
                    onFinally = { saving = false },
                )
            assertFalse(ok)
            assertFalse(saving)
        }
}
