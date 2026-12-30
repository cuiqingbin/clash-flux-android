package com.clashflux.android.ui.settings

import com.clashflux.android.core.MihomoControllerClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SettingsValidationTest {

    @Test
    fun `validateProxyPortsInput accepts valid distinct ports within 1024 to 65535`() {
        val result = validateProxyPortsInput("7892", "7890", "7891")
        assertTrue(result.isValid)
        assertEquals(7892, result.mixedPort)
        assertEquals(7890, result.httpPort)
        assertEquals(7891, result.socksPort)
        assertNull(result.mixedError)
        assertNull(result.httpError)
        assertNull(result.socksError)
    }

    @Test
    fun `validateProxyPortsInput rejects out-of-range and non-numeric ports`() {
        val low = validateProxyPortsInput("1023", "7890", "7891")
        assertFalse(low.isValid)
        assertEquals("端口必须为 1024 到 65535 之间的数字", low.mixedError)

        val high = validateProxyPortsInput("7892", "65536", "")
        assertFalse(high.isValid)
        assertNull(high.mixedError)
        assertEquals("端口必须为 1024 到 65535 之间的数字", high.httpError)
        assertEquals("端口必须为 1024 到 65535 之间的数字", high.socksError)
    }

    @Test
    fun `validateProxyPortsInput rejects conflicts with controller port 9090`() {
        val controllerPort = MihomoControllerClient.CONTROLLER_PORT.toString()
        val res = validateProxyPortsInput(controllerPort, controllerPort, controllerPort)
        assertFalse(res.isValid)
        val expected = "端口不能与控制端口 (${MihomoControllerClient.CONTROLLER_PORT}) 冲突"
        assertEquals(expected, res.mixedError)
        assertEquals(expected, res.httpError)
        assertEquals(expected, res.socksError)
    }

    @Test
    fun `validateProxyPortsInput rejects duplicate ports across mixed http and socks`() {
        val dupMixedHttp = validateProxyPortsInput("7890", "7890", "7891")
        assertFalse(dupMixedHttp.isValid)
        assertNull(dupMixedHttp.mixedError)
        assertEquals("不能与混合端口重复", dupMixedHttp.httpError)
        assertNull(dupMixedHttp.socksError)

        val dupMixedSocks = validateProxyPortsInput("7890", "7891", "7890")
        assertFalse(dupMixedSocks.isValid)
        assertEquals("不能与混合端口重复", dupMixedSocks.socksError)

        val dupHttpSocks = validateProxyPortsInput("7892", "7891", "7891")
        assertFalse(dupHttpSocks.isValid)
        assertNull(dupHttpSocks.httpError)
        assertEquals("不能与 HTTP 端口重复", dupHttpSocks.socksError)
        assertNotNull(dupHttpSocks.socksError)
    }
}
