package com.clashflux.android.core

import com.clashflux.android.data.AppSettings
import com.clashflux.android.model.ProxyMode
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MihomoControllerClientConfigTest {
    @Test
    fun buildOverrideJson_includesConfiguredPortsAllowLanIpv6AndDnsIpv6() {
        val altMode = ProxyMode.entries.firstOrNull { it != ProxyMode.Rule } ?: ProxyMode.Rule
        val settings =
            AppSettings(
                allowLan = true,
                ipv6Enabled = true,
                logLevel = "debug",
                proxyMode = altMode,
                mixedPort = 9002,
                httpPort = 9000,
                socksPort = 9001,
            )

        val root = Json.parseToJsonElement(MihomoControllerClient.buildOverrideJson(settings)).jsonObject

        assertEquals(MihomoControllerClient.CONTROLLER_ADDRESS, root["external-controller"]!!.jsonPrimitive.content)
        assertEquals("", root["external-controller-tls"]!!.jsonPrimitive.content)
        assertEquals("", root["external-controller-unix"]!!.jsonPrimitive.content)
        assertEquals("", root["external-ui"]!!.jsonPrimitive.content)
        assertEquals("", root["external-ui-url"]!!.jsonPrimitive.content)
        assertTrue(root["secret"]!!.jsonPrimitive.content.isNotBlank())
        assertEquals(true, root["allow-lan"]!!.jsonPrimitive.boolean)
        assertEquals("*", root["bind-address"]!!.jsonPrimitive.content)
        assertEquals(true, root["ipv6"]!!.jsonPrimitive.boolean)
        assertEquals("debug", root["log-level"]!!.jsonPrimitive.content)
        assertEquals(altMode.coreValue, root["mode"]!!.jsonPrimitive.content)
        assertEquals(9002, root["mixed-port"]!!.jsonPrimitive.int)
        assertEquals(9000, root["port"]!!.jsonPrimitive.int)
        assertEquals(9001, root["socks-port"]!!.jsonPrimitive.int)
        assertEquals(0, root["redir-port"]!!.jsonPrimitive.int)
        assertEquals(0, root["tproxy-port"]!!.jsonPrimitive.int)
        assertEquals("", root["ss-config"]!!.jsonPrimitive.content)
        assertEquals("", root["vmess-config"]!!.jsonPrimitive.content)
        assertEquals(false, root["tuic-server"]!!.jsonObject["enable"]!!.jsonPrimitive.boolean)
        assertEquals(false, root["geo-auto-update"]!!.jsonPrimitive.boolean)
        assertEquals("strict", root["find-process-mode"]!!.jsonPrimitive.content)
        assertEquals(true, root["dns"]!!.jsonObject["ipv6"]!!.jsonPrimitive.boolean)

        val localOnlyRoot =
            Json
                .parseToJsonElement(
                    MihomoControllerClient.buildOverrideJson(settings.copy(allowLan = false)),
                ).jsonObject
        assertEquals(MihomoControllerClient.CONTROLLER_HOST, localOnlyRoot["bind-address"]!!.jsonPrimitive.content)
    }

    @Test
    fun patchConfigInternal_syncsBindAddressWithAllowLanAndOmitsWhenAllowLanNull() =
        runBlocking {
            val capturedPayloads = mutableListOf<String>()
            val client =
                OkHttpClient
                    .Builder()
                    .addInterceptor { chain ->
                        val request = chain.request()
                        val buffer = Buffer()
                        request.body?.writeTo(buffer)
                        capturedPayloads.add(buffer.readUtf8())
                        Response
                            .Builder()
                            .request(request)
                            .protocol(Protocol.HTTP_1_1)
                            .code(204)
                            .message("No Content")
                            .body("".toResponseBody("application/json".toMediaType()))
                            .build()
                    }.build()

            assertTrue(MihomoControllerClient.patchConfigInternal(allowLan = true, httpClient = client))
            assertTrue(MihomoControllerClient.patchConfigInternal(allowLan = false, httpClient = client))
            assertTrue(MihomoControllerClient.patchConfigInternal(mode = ProxyMode.Global, allowLan = null, httpClient = client))

            assertEquals(3, capturedPayloads.size)

            val lanEnabled = Json.parseToJsonElement(capturedPayloads[0]).jsonObject
            assertEquals(true, lanEnabled["allow-lan"]!!.jsonPrimitive.boolean)
            assertEquals("*", lanEnabled["bind-address"]!!.jsonPrimitive.content)

            val lanDisabled = Json.parseToJsonElement(capturedPayloads[1]).jsonObject
            assertEquals(false, lanDisabled["allow-lan"]!!.jsonPrimitive.boolean)
            assertEquals(MihomoControllerClient.CONTROLLER_HOST, lanDisabled["bind-address"]!!.jsonPrimitive.content)

            val lanOmitted = Json.parseToJsonElement(capturedPayloads[2]).jsonObject
            assertEquals(ProxyMode.Global.coreValue, lanOmitted["mode"]!!.jsonPrimitive.content)
            assertFalse("allowLan 为 null 时不应包含 allow-lan", lanOmitted.containsKey("allow-lan"))
            assertFalse("allowLan 为 null 时不应包含 bind-address", lanOmitted.containsKey("bind-address"))
        }
}
