package com.clashflux.android.ui.profiles

import androidx.compose.runtime.saveable.SaverScope
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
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
}
