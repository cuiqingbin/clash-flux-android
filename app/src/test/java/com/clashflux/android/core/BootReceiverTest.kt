package com.clashflux.android.core

import android.content.Intent
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BootReceiverTest {

    @Test
    fun isSupportedBootAction_acceptsOnlySystemBootCompleted() {
        assertTrue(BootReceiver.isSupportedBootAction(Intent.ACTION_BOOT_COMPLETED))
        assertFalse(BootReceiver.isSupportedBootAction("android.intent.action.QUICKBOOT_POWERON"))
        assertFalse(BootReceiver.isSupportedBootAction("com.htc.intent.action.QUICKBOOT_POWERON"))
        assertFalse(BootReceiver.isSupportedBootAction(null))
        assertFalse(BootReceiver.isSupportedBootAction(""))
        assertFalse(BootReceiver.isSupportedBootAction("com.clashflux.android.CUSTOM_ACTION"))
    }
}
