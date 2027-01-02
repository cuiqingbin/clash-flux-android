package com.clashflux.android.ui.profiles

import android.content.ActivityNotFoundException
import androidx.compose.runtime.saveable.SaverScope
import androidx.compose.ui.unit.dp
import com.clashflux.android.ui.components.shouldStackResponsiveHeader
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ProfilesScreenStateTest {
    private val saverScope = SaverScope { true }

    @Test
    fun profileDialogStateSaver_roundTripsAllSevenModalVariantsAndNull() {
        val states =
            listOf(
                null,
                ProfileDialogState.ActionMenu("p-1"),
                ProfileDialogState.EditInfo("p-2"),
                ProfileDialogState.EditFile("p-3"),
                ProfileDialogState.EditRules("p-4"),
                ProfileDialogState.EditProxies("p-5"),
                ProfileDialogState.DeleteConfirm("p-6"),
                ProfileDialogState.RestoreConfirm("p:7:with:colons"),
            )

        states.forEach { state ->
            val saved = with(ProfileDialogStateSaver) { saverScope.save(state) }
            val restored = saved?.let { ProfileDialogStateSaver.restore(it) }
            assertEquals(state, restored)
        }
    }

    @Test
    fun profileDialogStateSaver_returnsNullForMalformedOrUnknownSavedData() {
        assertNull(ProfileDialogStateSaver.restore(emptyList<String>()))
        assertNull(ProfileDialogStateSaver.restore(listOf("menu")))
        assertNull(ProfileDialogStateSaver.restore(listOf("unknown_kind", "p-1")))
    }

    @Test
    fun profileWidthHelpers_deductPaddingClampAtZeroAndRespectThresholds() {
        assertEquals(0.dp, computeProfilesHeaderAvailableWidth(16.dp))
        assertEquals(320.dp, computeProfilesHeaderAvailableWidth(352.dp))
        assertEquals(0.dp, computeProfileCardHeaderAvailableWidth(48.dp))
        assertEquals(339.dp, computeProfileCardHeaderAvailableWidth(403.dp))
        assertEquals(340.dp, computeProfileCardHeaderAvailableWidth(404.dp))

        assertTrue(
            shouldStackResponsiveHeader(
                availableWidth = computeProfileCardHeaderAvailableWidth(403.dp),
                stackThreshold = 340.dp,
                fontScale = 1.0f,
                fontScaleStackThreshold = 1.5f,
            ),
        )
        assertFalse(
            shouldStackResponsiveHeader(
                availableWidth = computeProfileCardHeaderAvailableWidth(404.dp),
                stackThreshold = 340.dp,
                fontScale = 1.0f,
                fontScaleStackThreshold = 1.5f,
            ),
        )
        assertTrue(
            shouldStackResponsiveHeader(
                availableWidth = computeProfileCardHeaderAvailableWidth(500.dp),
                stackThreshold = 340.dp,
                fontScale = 1.5f,
                fontScaleStackThreshold = 1.5f,
            ),
        )
    }

    @Test
    fun dispatchExportProfileLaunch_rollsBackPendingProfileIdWhenActivityNotFound() {
        val pendingHistory = mutableListOf<String?>()
        var pendingProfileId: String? = null
        var dismissedMenu = false
        var failedError: RuntimeException? = null

        val launched =
            dispatchExportProfileLaunch(
                profileId = "profile-42",
                suggestedFileName = "my-profile.yaml",
                setPendingExportProfileId = {
                    pendingProfileId = it
                    pendingHistory.add(it)
                },
                onBeforeLaunch = { dismissedMenu = true },
                launchCreateDocument = { throw ActivityNotFoundException("no documents ui") },
                onLaunchFailed = { failedError = it },
            )

        assertFalse(launched)
        assertTrue(dismissedMenu)
        assertEquals(listOf("profile-42", null), pendingHistory)
        assertNull(pendingProfileId)
        assertTrue(failedError is ActivityNotFoundException)
    }

    @Test
    fun dispatchExportProfileLaunch_preservesNormalLaunchAndRollsBackOnRuntimeException() {
        var pendingProfileId: String? = null
        val launchedFiles = mutableListOf<String>()
        var failureCount = 0

        val ok =
            dispatchExportProfileLaunch(
                profileId = "profile-1",
                suggestedFileName = "ok.yaml",
                setPendingExportProfileId = { pendingProfileId = it },
                onBeforeLaunch = {},
                launchCreateDocument = { launchedFiles.add(it) },
                onLaunchFailed = { failureCount++ },
            )
        assertTrue(ok)
        assertEquals("profile-1", pendingProfileId)
        assertEquals(listOf("ok.yaml"), launchedFiles)
        assertEquals(0, failureCount)

        val failed =
            dispatchExportProfileLaunch(
                profileId = "profile-2",
                suggestedFileName = "bad.yaml",
                setPendingExportProfileId = { pendingProfileId = it },
                onBeforeLaunch = {},
                launchCreateDocument = { throw IllegalStateException("launcher error") },
                onLaunchFailed = { failureCount++ },
            )
        assertFalse(failed)
        assertNull(pendingProfileId)
        assertEquals(1, failureCount)
    }

    @Test
    fun dispatchOpenDocumentLaunch_handlesSuccessAndCapturesActivityNotFound() {
        var launchCalls = 0
        var capturedError: RuntimeException? = null

        assertTrue(
            dispatchOpenDocumentLaunch(
                launchOpenDocument = { launchCalls++ },
                onLaunchFailed = { capturedError = it },
            ),
        )
        assertEquals(1, launchCalls)
        assertNull(capturedError)

        assertFalse(
            dispatchOpenDocumentLaunch(
                launchOpenDocument = { throw ActivityNotFoundException("missing file picker") },
                onLaunchFailed = { capturedError = it },
            ),
        )
        assertTrue(capturedError is ActivityNotFoundException)
    }
}
