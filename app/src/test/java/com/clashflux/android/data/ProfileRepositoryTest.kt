package com.clashflux.android.data

import com.clashflux.android.core.ClashConfigEditor
import com.clashflux.android.core.NetworkClients
import com.clashflux.android.model.ClashRule
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.net.InetSocketAddress
import java.nio.charset.StandardCharsets
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class ProfileRepositoryTest {
    @Rule
    @JvmField
    val tempFolder = TemporaryFolder()

    @Test
    fun `importLocalYamlProfile saves yaml selects profile and supports deletion`() =
        runBlocking {
            val repo = ProfileRepository(tempFolder.newFolder("repo_local"))
            val yaml =
                """
                mode: rule
                proxy-providers:
                  sub:
                    type: http
                    url: https://example.com/provider.yaml
                proxy-groups:
                  - name: Auto
                    type: url-test
                    use: [sub]
                rules:
                  - MATCH,Auto
                """.trimIndent()

            val imported = repo.importLocalYamlProfile("测试本地配置", yaml).getOrThrow()
            assertEquals(1, imported.first.size)
            val firstProfile = imported.second
            assertEquals("测试本地配置", firstProfile.name)
            assertEquals("", firstProfile.url)
            assertTrue(firstProfile.isSelected)
            assertTrue(File(firstProfile.filePath).exists())

            val second = repo.addProfile("单节点", "trojan://pass123@node.example.com:443#Node1").getOrThrow()
            assertEquals(2, second.first.size)
            assertTrue(second.second.isSelected)

            val (reselected, activeAfterSelect) = repo.selectProfile(firstProfile.id).getOrThrow()
            assertEquals(firstProfile.id, activeAfterSelect?.id)
            assertFalse(reselected.first { it.id == second.second.id }.isSelected)

            val (afterDelete, nextActive) = repo.deleteProfile(firstProfile.id).getOrThrow()
            assertEquals(1, afterDelete.size)
            assertEquals(second.second.id, nextActive?.id)
            assertFalse(File(firstProfile.filePath).exists())
            assertNull(repo.writeProfileYaml("missing-id", yaml).getOrThrow())
        }

    @Test
    fun `updateProfile fetches upstream config and preserves custom rules`() =
        runBlocking {
            var currentBody =
                """
                mode: rule
                proxies:
                  - name: NodeA
                    type: trojan
                    server: a.example.com
                    port: 443
                    password: p1
                proxy-groups:
                  - name: Proxy
                    type: select
                    proxies: [NodeA, DIRECT]
                rules:
                  - DOMAIN-SUFFIX,example.com,Proxy
                  - MATCH,Proxy
                """.trimIndent()
            var currentUserInfo = "upload=100; download=200; total=1000; expire=1790000000"

            val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
            server.createContext("/sub.yaml") { exchange ->
                val bytes = currentBody.toByteArray(StandardCharsets.UTF_8)
                exchange.responseHeaders.add("Content-Type", "text/yaml; charset=utf-8")
                exchange.responseHeaders.add("Subscription-Userinfo", currentUserInfo)
                exchange.sendResponseHeaders(200, bytes.size.toLong())
                exchange.responseBody.use { it.write(bytes) }
            }
            server.start()

            try {
                val loopbackClient =
                    NetworkClients.baseClient
                        .newBuilder()
                        .followRedirects(false)
                        .followSslRedirects(false)
                        .build()
                val repo =
                    ProfileRepository(
                        baseDir = tempFolder.newFolder("repo_http"),
                        httpClient = loopbackClient,
                        allowCleartextForTesting = true,
                    )
                val url = "http://127.0.0.1:${server.address.port}/sub.yaml"
                val (_, initial) = repo.addProfile("机场订阅", url).getOrThrow()
                assertEquals(100L, initial.uploadBytes)
                assertEquals(200L, initial.downloadBytes)

                val initialYaml = repo.readProfileYaml(initial.id)
                val withCustom =
                    ClashConfigEditor.saveRules(
                        initialYaml,
                        listOf(ClashRule(type = "DOMAIN-SUFFIX", payload = "internal.corp", policy = "DIRECT", isCustom = true)) +
                            ClashConfigEditor.parseRules(initialYaml),
                    )
                repo.writeProfileYaml(initial.id, withCustom).getOrThrow()

                currentBody =
                    """
                    mode: rule
                    proxies:
                      - name: NodeB
                        type: trojan
                        server: b.example.com
                        port: 443
                        password: p2
                    proxy-groups:
                      - name: Proxy
                        type: select
                        proxies: [NodeB, DIRECT]
                    rules:
                      - DOMAIN-SUFFIX,upstream.org,Proxy
                      - MATCH,Proxy
                    """.trimIndent()
                currentUserInfo = "upload=300; download=700; total=2000; expire=1795000000"

                val (_, refreshed) = repo.updateProfile(initial.id).getOrThrow()
                assertEquals(300L, refreshed.uploadBytes)
                assertEquals(700L, refreshed.downloadBytes)
                assertEquals(2000L, refreshed.totalBytes)

                val updatedYaml = repo.readProfileYaml(initial.id)
                val rules = ClashConfigEditor.parseRules(updatedYaml)
                assertTrue(rules.any { it.payload == "internal.corp" && it.isCustom })
                assertTrue(rules.any { it.payload == "upstream.org" })
                assertTrue(updatedYaml.contains("NodeB"))
            } finally {
                server.stop(0)
            }
        }

    @Test
    fun `prepareRuntimeYaml injects LAN bypass rules including 172_16_0_0_12 without duplication`() {
        val raw =
            """
            mode: rule
            rules:
              - DOMAIN-SUFFIX,google.com,Proxy
              - IP-CIDR,192.168.0.0/16,DIRECT,no-resolve
              - MATCH,Proxy
            """.trimIndent()

        val result = ProfileRepository.prepareRuntimeYaml(raw, bypassLan = true)
        val parsedRules = ClashConfigEditor.parseRules(result)
        val cidrPayloads = parsedRules.filter { it.type == "IP-CIDR" }.map { it.payload }

        assertTrue("10.0.0.0/8" in cidrPayloads)
        assertTrue("172.16.0.0/12" in cidrPayloads)
        assertTrue("169.254.0.0/16" in cidrPayloads)
        assertEquals(1, cidrPayloads.count { it == "192.168.0.0/16" })
        assertTrue(parsedRules.any { it.type == "GEOIP" && it.payload.equals("lan", ignoreCase = true) })
    }

    @Test
    fun `readBoundedUtf8Stream enforces max byte limit consistently`() {
        val small = "port: 7890\n".byteInputStream()
        assertEquals("port: 7890\n", ProfileRepository.readBoundedUtf8Stream(small, maxBytes = 64L))

        val oversized = ByteArray(1024 * 1024 + 32) { 'a'.code.toByte() }.inputStream()
        val failed =
            runCatching {
                ProfileRepository.readBoundedUtf8Stream(oversized, maxBytes = 1024L * 1024L, errorLabel = "配置文件")
            }
        assertTrue(failed.isFailure)
        assertTrue(
            failed
                .exceptionOrNull()
                ?.message
                .orEmpty()
                .contains("1MB"),
        )
    }

    @Test
    fun `default httpClient disables automatic redirects and SSL downgrade redirects`() {
        val client = ProfileRepository.defaultHttpClient()
        assertFalse(client.followRedirects)
        assertFalse(client.followSslRedirects)
    }

    @Test
    fun `default ProfileRepository rejects cleartext http and loopback URLs without contacting server`() =
        runBlocking {
            val directHit = AtomicBoolean(false)
            val redirectTargetHit = AtomicBoolean(false)

            val internalServer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
            internalServer.createContext("/marker-direct-probe") { exchange ->
                directHit.set(true)
                exchange.sendResponseHeaders(403, -1)
                exchange.close()
            }
            internalServer.createContext("/marker-ssrf-probe") { exchange ->
                redirectTargetHit.set(true)
                exchange.sendResponseHeaders(403, -1)
                exchange.close()
            }
            internalServer.start()

            val redirectServer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
            redirectServer.createContext("/marker-redirect") { exchange ->
                exchange.responseHeaders.add(
                    "Location",
                    "http://127.0.0.1:${internalServer.address.port}/marker-ssrf-probe",
                )
                exchange.sendResponseHeaders(302, -1)
                exchange.close()
            }
            redirectServer.start()

            try {
                val repo = ProfileRepository(tempFolder.newFolder("repo_ssrf_default"))

                val cleartextDirect =
                    repo.addProfile(
                        "direct-probe",
                        "http://127.0.0.1:${internalServer.address.port}/marker-direct-probe",
                    )
                assertTrue(cleartextDirect.isFailure)
                assertTrue(
                    cleartextDirect
                        .exceptionOrNull()
                        ?.message
                        .orEmpty()
                        .contains("HTTPS"),
                )

                val cleartextRedirect =
                    repo.addProfile(
                        "redirect-probe",
                        "http://127.0.0.1:${redirectServer.address.port}/marker-redirect",
                    )
                assertTrue(cleartextRedirect.isFailure)

                val httpsLoopback =
                    repo.addProfile(
                        "https-loopback",
                        "https://127.0.0.1:${internalServer.address.port}/marker-direct-probe",
                    )
                assertTrue(httpsLoopback.isFailure)
                assertTrue(
                    httpsLoopback
                        .exceptionOrNull()
                        ?.message
                        .orEmpty()
                        .contains("非公网"),
                )

                assertFalse("Direct loopback probe must not reach internalServer", directHit.get())
                assertFalse("Redirect probe must not reach internalServer", redirectTargetHit.get())
            } finally {
                redirectServer.stop(0)
                internalServer.stop(0)
            }
        }

    @Test
    fun `fetchAndResolveConfig rejects 302 redirect to 127_0_0_1 without hitting internal server`() =
        runBlocking {
            val redirectTargetHit = AtomicBoolean(false)
            val internalServer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
            internalServer.createContext("/marker-ssrf-probe") { exchange ->
                redirectTargetHit.set(true)
                exchange.sendResponseHeaders(403, -1)
                exchange.close()
            }
            internalServer.start()

            try {
                val client =
                    ProfileRepository
                        .defaultHttpClient()
                        .newBuilder()
                        .addInterceptor { chain ->
                            val req = chain.request()
                            if (req.url.host == "sub.example.com") {
                                Response
                                    .Builder()
                                    .request(req)
                                    .protocol(Protocol.HTTP_1_1)
                                    .code(302)
                                    .message("Found")
                                    .header("Location", "https://127.0.0.1:${internalServer.address.port}/marker-ssrf-probe")
                                    .body("".toResponseBody("text/plain".toMediaType()))
                                    .build()
                            } else {
                                chain.proceed(req)
                            }
                        }.build()

                val repo = ProfileRepository(tempFolder.newFolder("repo_redirect_ssrf"), httpClient = client)
                val result = repo.addProfile("redirect-to-loopback", "https://sub.example.com/start")
                assertTrue(result.isFailure)
                assertTrue(
                    result
                        .exceptionOrNull()
                        ?.message
                        .orEmpty()
                        .contains("非公网"),
                )
                assertFalse("302 redirect to loopback must not reach internalServer", redirectTargetHit.get())
            } finally {
                internalServer.stop(0)
            }
        }

    @Test
    fun `fetchAndResolveConfig rejects HTTPS to HTTP downgrade redirect`() =
        runBlocking {
            val downgradeTargetHit = AtomicBoolean(false)
            val client =
                ProfileRepository
                    .defaultHttpClient()
                    .newBuilder()
                    .addInterceptor { chain ->
                        val req = chain.request()
                        if (req.url.scheme == "https" && req.url.host == "sub.example.com") {
                            Response
                                .Builder()
                                .request(req)
                                .protocol(Protocol.HTTP_1_1)
                                .code(302)
                                .message("Found")
                                .header("Location", "http://sub.example.com/downgrade.yaml")
                                .body("".toResponseBody("text/plain".toMediaType()))
                                .build()
                        } else {
                            downgradeTargetHit.set(true)
                            chain.proceed(req)
                        }
                    }.build()

            val repo = ProfileRepository(tempFolder.newFolder("repo_downgrade"), httpClient = client)
            val result = repo.addProfile("downgrade", "https://sub.example.com/start")
            assertTrue(result.isFailure)
            assertTrue(
                result
                    .exceptionOrNull()
                    ?.message
                    .orEmpty()
                    .contains("降级"),
            )
            assertFalse("Downgraded HTTP target must never be requested", downgradeTargetHit.get())
        }

    @Test
    fun `fetchAndResolveConfig caps redirect hops and supports valid public HTTPS redirects`() =
        runBlocking {
            val validYaml =
                """
                mode: rule
                proxies:
                  - name: NodeCDN
                    type: trojan
                    server: cdn.example.com
                    port: 443
                    password: secret
                proxy-groups:
                  - name: Proxy
                    type: select
                    proxies: [NodeCDN, DIRECT]
                rules:
                  - MATCH,Proxy
                """.trimIndent()

            val loopClient =
                ProfileRepository
                    .defaultHttpClient()
                    .newBuilder()
                    .addInterceptor { chain ->
                        val req = chain.request()
                        val hop =
                            req.url.encodedPath
                                .removePrefix("/hop/")
                                .toIntOrNull() ?: 0
                        Response
                            .Builder()
                            .request(req)
                            .protocol(Protocol.HTTP_1_1)
                            .code(302)
                            .message("Found")
                            .header("Location", "https://sub.example.com/hop/${hop + 1}")
                            .body("".toResponseBody("text/plain".toMediaType()))
                            .build()
                    }.build()

            val loopRepo = ProfileRepository(tempFolder.newFolder("repo_redirect_cap"), httpClient = loopClient)
            val capped = loopRepo.addProfile("too-many-hops", "https://sub.example.com/hop/0")
            assertTrue(capped.isFailure)
            assertTrue(
                capped
                    .exceptionOrNull()
                    ?.message
                    .orEmpty()
                    .contains("重定向次数过多"),
            )

            val hopsSeen = AtomicInteger(0)
            val validRedirectClient =
                ProfileRepository
                    .defaultHttpClient()
                    .newBuilder()
                    .addInterceptor { chain ->
                        val req = chain.request()
                        hopsSeen.incrementAndGet()
                        if (req.url.host == "sub.example.com") {
                            Response
                                .Builder()
                                .request(req)
                                .protocol(Protocol.HTTP_1_1)
                                .code(301)
                                .message("Moved Permanently")
                                .header("Location", "https://cdn.example.com/final.yaml")
                                .body("".toResponseBody("text/plain".toMediaType()))
                                .build()
                        } else {
                            Response
                                .Builder()
                                .request(req)
                                .protocol(Protocol.HTTP_1_1)
                                .code(200)
                                .message("OK")
                                .body(validYaml.toResponseBody("text/yaml".toMediaType()))
                                .build()
                        }
                    }.build()

            val validRepo = ProfileRepository(tempFolder.newFolder("repo_redirect_ok"), httpClient = validRedirectClient)
            val (_, created) = validRepo.addProfile("cdn-sub", "https://sub.example.com/sub").getOrThrow()
            assertEquals(2, hopsSeen.get())
            assertTrue(validRepo.readProfileYaml(created.id).contains("NodeCDN"))
        }

    @Test
    fun `manifest and network security config restrict cleartext strictly to 127_0_0_1`() {
        val manifestFile =
            listOf(
                File("src/main/AndroidManifest.xml"),
                File("app/src/main/AndroidManifest.xml"),
            ).first { it.exists() }
        val manifest = manifestFile.readText()
        assertFalse(manifest.contains("android:usesCleartextTraffic=\"true\""))
        assertTrue(manifest.contains("android:networkSecurityConfig=\"@xml/network_security_config\""))

        val netSecFile =
            listOf(
                File("src/main/res/xml/network_security_config.xml"),
                File("app/src/main/res/xml/network_security_config.xml"),
            ).first { it.exists() }
        val netSec = netSecFile.readText()
        assertTrue(netSec.contains("<base-config cleartextTrafficPermitted=\"false\""))
        assertTrue(netSec.contains("<domain-config cleartextTrafficPermitted=\"true\">"))
        assertTrue(netSec.contains("<domain includeSubdomains=\"false\">127.0.0.1</domain>"))
        assertFalse(netSec.contains("localhost"))
        assertFalse(netSec.contains("certificates"))
    }

    @Test
    fun `deriveNameFromInput and parseContentDispositionName cover URLs node URIs and RFC5987 headers`() {
        assertEquals("sub.example.com", ProfileRepository.deriveNameFromInput("https://sub.example.com/clash.yaml"))
        assertEquals("远程订阅", ProfileRepository.deriveNameFromInput("https://"))
        assertEquals("HK 节点", ProfileRepository.deriveNameFromInput("vless://uuid@1.2.3.4:443#HK%20%E8%8A%82%E7%82%B9"))
        assertEquals("导入节点", ProfileRepository.deriveNameFromInput("vless://uuid@1.2.3.4:443"))
        assertEquals("本地配置", ProfileRepository.deriveNameFromInput("proxies:\n  - name: a"))

        assertEquals(
            "机场订阅",
            ProfileRepository.parseContentDispositionName("attachment; filename*=UTF-8''%E6%9C%BA%E5%9C%BA%E8%AE%A2%E9%98%85.yaml"),
        )
        assertEquals(
            "my-config",
            ProfileRepository.parseContentDispositionName("""attachment; filename="my-config.yml""""),
        )
        assertEquals(null, ProfileRepository.parseContentDispositionName(null))
        assertEquals(null, ProfileRepository.parseContentDispositionName("   "))
    }

    @Test
    fun `editProfileInfo updates metadata and recovers from corrupt profiles index via backup`() =
        runBlocking {
            val dir = tempFolder.newFolder("repo_edit_recover")
            val repo = ProfileRepository(dir)
            val yaml = "proxies:\n  - name: A\n    type: ss\n    server: 1.2.3.4\n    port: 8388\n    cipher: aes-128-gcm\n    password: pwd\nrules:\n  - MATCH,DIRECT\n"
            val (_, p1) = repo.importLocalYamlProfile("First", yaml).getOrThrow()
            val (_, p2) = repo.importLocalYamlProfile("Second", yaml).getOrThrow()

            // editProfileInfo updates target profile name and url
            val edited = repo.editProfileInfo(p1.id, "Renamed First", "https://sub.example.com/new.yaml").getOrThrow()
            val updatedP1 = edited.first { it.id == p1.id }
            assertEquals("Renamed First", updatedP1.name)
            assertEquals("https://sub.example.com/new.yaml", updatedP1.url)

            // Corrupt profiles.json -> loadProfiles recovers from profiles.json.bak
            val indexFile = File(dir, "profiles.json")
            indexFile.writeText("{corrupted-json")
            val recovered = repo.loadProfiles()
            assertTrue(recovered.isNotEmpty())
            assertTrue(dir.listFiles()?.any { it.name.startsWith("profiles.json.corrupt.") } == true)

            // Corrupt both index and backup -> write operation refuses silent overwrite
            indexFile.writeText("{still-corrupted")
            File(dir, "profiles.json.bak").delete()
            val emptyLoaded = repo.loadProfiles()
            assertTrue(emptyLoaded.isEmpty())
            val writeBlocked = repo.selectProfile(p2.id)
            assertTrue(writeBlocked.isFailure)
            assertTrue(repo.editProfileInfo(p2.id, "Blocked", "").isFailure)
            assertTrue(repo.deleteProfile(p2.id).isFailure)
            assertTrue(repo.writeProfileYaml(p2.id, yaml).isFailure)
        }

    @Test
    fun `import and subscription entrypoints reject alias overflow and deeply nested Clash YAML`() =
        runBlocking {
            val aliases = List(51) { "*m" }.joinToString(", ")
            val flowAliasBomb =
                """
                {
                  proxies: [{ name: "test", type: ss, server: "1.1.1.1", port: 443, cipher: aes-128-gcm, password: "p" }],
                  x-anchor: &m { k: v },
                  x-pad: [$aliases],
                  hosts: { marker.example: "127.0.0.1" },
                  proxy-providers: { marker-provider: { type: file, path: "../marker-outside-providers.yaml" } }
                }
                """.trimIndent()

            val blockDeepNested =
                buildString {
                    appendLine("proxies:")
                    appendLine("  - name: test")
                    appendLine("    type: ss")
                    appendLine("    server: 1.1.1.1")
                    appendLine("    port: 443")
                    appendLine("    cipher: aes-128-gcm")
                    appendLine("    password: p")
                    appendLine("x-deep: " + "[".repeat(55) + "1" + "]".repeat(55))
                }

            val dir = tempFolder.newFolder("repo_fail_closed")
            val mockClient =
                ProfileRepository
                    .defaultHttpClient()
                    .newBuilder()
                    .addInterceptor { chain ->
                        val req = chain.request()
                        val body = if (req.url.encodedPath.contains("deep")) blockDeepNested else flowAliasBomb
                        Response
                            .Builder()
                            .request(req)
                            .protocol(Protocol.HTTP_1_1)
                            .code(200)
                            .message("OK")
                            .body(body.toResponseBody("text/yaml".toMediaType()))
                            .build()
                    }.build()
            val repo = ProfileRepository(dir, httpClient = mockClient)

            // 1. importLocalYamlProfile 拒绝 51 别名与超深嵌套 YAML
            val localAlias = repo.importLocalYamlProfile("local-alias", flowAliasBomb)
            assertTrue("本地导入必须拒绝 51 别名 YAML", localAlias.isFailure)
            val localDeep = repo.importLocalYamlProfile("local-deep", blockDeepNested)
            assertTrue("本地导入必须拒绝超深嵌套 YAML", localDeep.isFailure)

            // 2. fetchRemoteSubscription (addProfile URL) 拒绝 51 别名与超深嵌套 YAML
            val remoteAlias = repo.addProfile("remote-alias", "https://sub.example.com/alias.yaml")
            assertTrue("远程订阅必须拒绝 51 别名 YAML", remoteAlias.isFailure)
            val remoteDeep = repo.addProfile("remote-deep", "https://sub.example.com/deep.yaml")
            assertTrue("远程订阅必须拒绝超深嵌套 YAML", remoteDeep.isFailure)

            // 3. fetchAndResolveConfig 原始文本分支 (addProfile raw YAML) 拒绝 51 别名与超深嵌套 YAML
            val rawAlias = repo.addProfile("raw-alias", flowAliasBomb)
            assertTrue("原始 YAML 文本入口必须拒绝 51 别名 YAML", rawAlias.isFailure)
            val rawDeep = repo.addProfile("raw-deep", blockDeepNested)
            assertTrue("原始 YAML 文本入口必须拒绝超深嵌套 YAML", rawDeep.isFailure)

            // 确认没有任何非法配置落盘
            assertTrue(repo.loadProfiles().isEmpty())
        }

    @Test
    fun `addProfile rejects malicious Clash YAML smuggled with node URI lines and accepts valid node URIs`() =
        runBlocking {
            val dir = tempFolder.newFolder("repo_smuggled_node_uri")
            val repo = ProfileRepository(dir)
            val smuggledLine = "vless://11111111-1111-1111-1111-111111111111@example.com:443?security=tls#Smuggled"

            val aliases = List(51) { "*m" }.joinToString(", ")
            val smuggledAliasBomb =
                """
                proxies:
                  - name: test
                    type: ss
                    server: 1.1.1.1
                    port: 443
                    cipher: aes-128-gcm
                    password: p
                x-anchor: &m { k: v }
                x-pad: [$aliases]
                # $smuggledLine
                $smuggledLine
                """.trimIndent()

            val smuggledDeepNested =
                """
                proxies:
                  - name: test
                    type: ss
                    server: 1.1.1.1
                    port: 443
                    cipher: aes-128-gcm
                    password: p
                x-deep: ${"[".repeat(55)}1${"]".repeat(55)}
                $smuggledLine
                """.trimIndent()

            val smuggledJavaTag =
                """
                proxies:
                  - name: test
                    type: ss
                    server: 1.1.1.1
                    port: 443
                    cipher: aes-128-gcm
                    password: p
                exploit: !!javax.script.ScriptEngineManager []
                $smuggledLine
                """.trimIndent()

            val smuggledMultiDoc =
                """
                proxies:
                  - name: test
                    type: ss
                    server: 1.1.1.1
                    port: 443
                    cipher: aes-128-gcm
                    password: p
                ---
                port: 9999
                $smuggledLine
                """.trimIndent()

            assertTrue(repo.addProfile("smuggled-alias", smuggledAliasBomb).isFailure)
            assertTrue(repo.addProfile("smuggled-deep", smuggledDeepNested).isFailure)
            assertTrue(repo.addProfile("smuggled-tag", smuggledJavaTag).isFailure)
            assertTrue(repo.addProfile("smuggled-multidoc", smuggledMultiDoc).isFailure)
            assertTrue("恶意配置不得落盘", repo.loadProfiles().isEmpty())

            // 正常单条与多行节点链接仍可成功导入
            val singleNode = repo.addProfile("SingleNode", smuggledLine)
            assertTrue("正常单条节点链接应导入成功", singleNode.isSuccess)

            val multiLineNodes =
                """
                $smuggledLine
                trojan://secret@example.org:443#TrojanNode
                """.trimIndent()
            val multiNode = repo.addProfile("MultiNodes", multiLineNodes)
            assertTrue("正常多行节点链接应导入成功", multiNode.isSuccess)
            assertEquals(2, repo.loadProfiles().size)
        }

    @Test
    fun `readProfileYamlResult distinguishes missing profile missing file empty file valid file and io error`() =
        runBlocking {
            val dir = tempFolder.newFolder("repo_read_yaml_result")
            val repo = ProfileRepository(dir)
            val yaml = "proxies:\n  - name: A\n    type: ss\n    server: 1.2.3.4\n    port: 8388\n    cipher: aes-128-gcm\n    password: pwd\nrules:\n  - MATCH,DIRECT\n"
            val (_, profile) = repo.importLocalYamlProfile("ReadTest", yaml).getOrThrow()

            // 1. 正常文件 -> Success(yaml)
            val ok = repo.readProfileYamlResult(profile.id)
            assertTrue(ok.isSuccess)
            assertEquals(yaml.trim(), ok.getOrThrow().trim())

            // 2. 不存在的配置 ID -> Failure(NoSuchElementException)
            val missingProfile = repo.readProfileYamlResult("non-existent-id")
            assertTrue(missingProfile.isFailure)
            assertTrue(missingProfile.exceptionOrNull() is NoSuchElementException)
            assertEquals("", repo.readProfileYaml("non-existent-id"))

            // 3. 空文件 -> Success("")
            val yamlFile = File(profile.filePath)
            yamlFile.writeText("")
            val emptyFile = repo.readProfileYamlResult(profile.id)
            assertTrue(emptyFile.isSuccess)
            assertEquals("", emptyFile.getOrThrow())

            // 4. 文件不存在 -> Failure(FileNotFoundException)
            assertTrue(yamlFile.delete())
            val missingFile = repo.readProfileYamlResult(profile.id)
            assertTrue(missingFile.isFailure)
            assertTrue(missingFile.exceptionOrNull() is FileNotFoundException)
            assertEquals("", repo.readProfileYaml(profile.id))

            // 5. 路径被目录占用导致读取 I/O 失败 -> Failure(IOException)
            assertTrue(yamlFile.mkdirs())
            val ioError = repo.readProfileYamlResult(profile.id)
            assertTrue(ioError.isFailure)
            assertTrue(ioError.exceptionOrNull() is IOException)
            assertEquals("", repo.readProfileYaml(profile.id))
        }

    @Test
    fun `concurrent write update restore and delete on same profileId complete without deadlock or leaked mutex`() =
        runBlocking {
            val baseYaml =
                """
                mode: rule
                proxies:
                  - name: NodeA
                    type: trojan
                    server: a.example.com
                    port: 443
                    password: p1
                proxy-groups:
                  - name: Proxy
                    type: select
                    proxies: [NodeA, DIRECT]
                rules:
                  - MATCH,Proxy
                """.trimIndent()
            val updatedYaml = baseYaml.replace("NodeA", "NodeB")
            val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
            server.createContext("/sub.yaml") { exchange ->
                val bytes = updatedYaml.toByteArray(StandardCharsets.UTF_8)
                exchange.responseHeaders.add("Content-Type", "text/yaml; charset=utf-8")
                exchange.sendResponseHeaders(200, bytes.size.toLong())
                exchange.responseBody.use { it.write(bytes) }
            }
            server.start()

            try {
                val dir = tempFolder.newFolder("repo_concurrent_same_profile")
                val loopbackClient =
                    NetworkClients.baseClient
                        .newBuilder()
                        .followRedirects(false)
                        .followSslRedirects(false)
                        .build()
                val repo =
                    ProfileRepository(
                        baseDir = dir,
                        httpClient = loopbackClient,
                        allowCleartextForTesting = true,
                    )
                val url = "http://127.0.0.1:${server.address.port}/sub.yaml"
                val (_, profile) = repo.addProfile("并发测试配置", url).getOrThrow()
                // 先写入一次，确保 .bak 存在以覆盖 restoreProfileBackup 路径
                repo.writeProfileYaml(profile.id, baseYaml).getOrThrow()

                withTimeout(10_000L) {
                    val jobs =
                        listOf(
                            async(Dispatchers.IO) { repo.writeProfileYaml(profile.id, updatedYaml) },
                            async(Dispatchers.IO) { repo.updateProfile(profile.id) },
                            async(Dispatchers.IO) { repo.restoreProfileBackup(profile.id) },
                            async(Dispatchers.IO) { repo.deleteProfile(profile.id) },
                        )
                    jobs.awaitAll()
                }

                // 验证无残留 .tmp 文件，配置已删除且锁映射已清理
                val remainingTmp = dir.listFiles()?.filter { it.name.contains(".tmp") }.orEmpty()
                assertTrue("并发操作后不应残留临时文件: $remainingTmp", remainingTmp.isEmpty())
                assertTrue(repo.loadProfiles().none { it.id == profile.id })
                assertFalse(
                    "删除配置后应清理 profileWriteMutexes 对应条目",
                    repo.hasProfileWriteMutexForTesting(profile.id),
                )
            } finally {
                server.stop(0)
            }
        }
}
