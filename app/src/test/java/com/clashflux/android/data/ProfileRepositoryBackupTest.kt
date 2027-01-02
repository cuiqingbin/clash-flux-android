package com.clashflux.android.data

import com.clashflux.android.core.ClashConfigEditor
import com.clashflux.android.core.NetworkClients
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

class ProfileRepositoryBackupTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun prepareRuntimeYaml_stripsDesktopTunAndAppliesCustomPortsAndLanBypass() {
        val raw =
            """
            tun:
              enable: true
              stack: gvisor
            proxies:
              - name: Node1
                type: ss
                server: 1.2.3.4
                port: 8388
                cipher: aes-128-gcm
                password: pwd
            rules:
              - MATCH,DIRECT
            """.trimIndent()

        val runtime =
            ProfileRepository.prepareRuntimeYaml(
                rawProfileYaml = raw,
                bypassLan = true,
                mixedPort = 8892,
                httpPort = 8890,
                socksPort = 8891,
            )

        assertFalse(runtime.lines().any { it.trimStart().startsWith("tun:") })
        assertTrue(runtime.contains("port: 8890"))
        assertTrue(runtime.contains("socks-port: 8891"))
        assertTrue(runtime.contains("mixed-port: 8892"))
        assertTrue(runtime.contains("IP-CIDR,192.168.0.0/16,DIRECT,no-resolve"))
        assertTrue(runtime.contains("GEOIP,lan,DIRECT,no-resolve"))
        assertEquals(null, ClashConfigEditor.validateYamlSyntax(runtime))
    }

    @Test
    fun writeProfileYaml_createsBackupAndRestoreRollsBackPreviousContent() =
        runTest {
            val repo = ProfileRepository(tempFolder.root)
            val v1 =
                """
                mixed-port: 7892
                proxies:
                  - name: NodeV1
                    type: ss
                    server: 1.1.1.1
                    port: 443
                    cipher: aes-128-gcm
                    password: v1
                rules:
                  - MATCH,DIRECT
                """.trimIndent()
            val v2 = v1.replace("NodeV1", "NodeV2")

            val (_, created) = repo.importLocalYamlProfile("Local", v1).getOrThrow()
            assertFalse(repo.hasProfileBackup(created.id))

            repo.writeProfileYaml(created.id, v2).getOrThrow()
            assertTrue(repo.hasProfileBackup(created.id))
            assertTrue(repo.readProfileYaml(created.id).contains("NodeV2"))

            val restored = repo.restoreProfileBackup(created.id).getOrThrow()
            assertEquals(created.id, restored.id)
            assertTrue(repo.readProfileYaml(created.id).contains("NodeV1"))
            assertFalse(repo.hasProfileBackup(created.id))
        }

    @Test
    fun deleteProfile_removesYamlAndBakFiles() =
        runTest {
            val repo = ProfileRepository(tempFolder.root)
            val v1 = "mixed-port: 7892\nrules:\n  - MATCH,DIRECT\n"
            val v2 = "mixed-port: 7893\nrules:\n  - MATCH,DIRECT\n"

            val (_, created) = repo.importLocalYamlProfile("ToDelete", v1).getOrThrow()
            repo.writeProfileYaml(created.id, v2).getOrThrow()
            val yamlFile = File(created.filePath)
            val bakFile = File("${created.filePath}.bak")
            assertTrue(yamlFile.exists())
            assertTrue(bakFile.exists())

            val (remaining, _) = repo.deleteProfile(created.id).getOrThrow()
            assertTrue(remaining.isEmpty())
            assertFalse(yamlFile.exists())
            assertFalse(bakFile.exists())
        }

    @Test
    fun addProfile_rejectsResponseExceedingContentLengthLimit() =
        runTest {
            val oversized = ProfileRepository.MAX_SUBSCRIPTION_BYTES + 1024L
            ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { server ->
                val worker =
                    thread(isDaemon = true) {
                        runCatching {
                            server.accept().use { client ->
                                val reader = BufferedReader(InputStreamReader(client.getInputStream()))
                                while (true) {
                                    val line = reader.readLine() ?: break
                                    if (line.isEmpty()) break
                                }
                                val response =
                                    "HTTP/1.1 200 OK\r\n" +
                                        "Content-Type: text/plain\r\n" +
                                        "Content-Length: $oversized\r\n" +
                                        "Connection: close\r\n\r\n"
                                client.getOutputStream().write(response.toByteArray(Charsets.US_ASCII))
                                client.getOutputStream().flush()
                            }
                        }
                    }

                val loopbackClient =
                    NetworkClients.baseClient
                        .newBuilder()
                        .followRedirects(false)
                        .followSslRedirects(false)
                        .build()
                val repo =
                    ProfileRepository(
                        baseDir = tempFolder.root,
                        httpClient = loopbackClient,
                        allowCleartextForTesting = true,
                    )
                val result = repo.addProfile("Oversized", "http://127.0.0.1:${server.localPort}/sub")
                worker.join(2_000L)

                assertTrue(result.isFailure)
                assertTrue(
                    result
                        .exceptionOrNull()
                        ?.message
                        .orEmpty()
                        .contains("大小限制"),
                )
            }
        }

    @Test
    fun addProfile_abortsChunkedStreamExceeding16MbLimit() =
        runTest {
            ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { server ->
                val worker =
                    thread(isDaemon = true) {
                        runCatching {
                            server.accept().use { client ->
                                client.soTimeout = 5_000
                                val reader = BufferedReader(InputStreamReader(client.getInputStream()))
                                while (true) {
                                    val line = reader.readLine() ?: break
                                    if (line.isEmpty()) break
                                }
                                val out = client.getOutputStream()
                                out.write(
                                    (
                                        "HTTP/1.1 200 OK\r\n" +
                                            "Content-Type: text/plain\r\n" +
                                            "Transfer-Encoding: chunked\r\n" +
                                            "Connection: close\r\n\r\n"
                                    ).toByteArray(Charsets.US_ASCII),
                                )
                                val chunkData = ByteArray(64 * 1024) { 'a'.code.toByte() }
                                val chunkHeader = "${chunkData.size.toString(16)}\r\n".toByteArray(Charsets.US_ASCII)
                                val chunkTail = "\r\n".toByteArray(Charsets.US_ASCII)
                                val chunksNeeded = (ProfileRepository.MAX_SUBSCRIPTION_BYTES / chunkData.size).toInt() + 2
                                repeat(chunksNeeded) {
                                    out.write(chunkHeader)
                                    out.write(chunkData)
                                    out.write(chunkTail)
                                }
                                out.write("0\r\n\r\n".toByteArray(Charsets.US_ASCII))
                                out.flush()
                            }
                        }
                    }

                val loopbackClient =
                    NetworkClients.baseClient
                        .newBuilder()
                        .followRedirects(false)
                        .followSslRedirects(false)
                        .build()
                val repo =
                    ProfileRepository(
                        baseDir = tempFolder.root,
                        httpClient = loopbackClient,
                        allowCleartextForTesting = true,
                    )
                val result = repo.addProfile("ChunkedOversized", "http://127.0.0.1:${server.localPort}/chunked")
                worker.join(5_000L)

                assertTrue(result.isFailure)
                assertTrue(
                    result
                        .exceptionOrNull()
                        ?.message
                        .orEmpty()
                        .contains("大小限制"),
                )
            }
        }

    @Test
    fun loadProfiles_quarantinesCorruptIndexAndRecoversFromBackup() =
        runBlocking {
            val dir = tempFolder.newFolder("corrupt_with_bak")
            val repo = ProfileRepository(dir)
            val yaml = "mixed-port: 7892\nrules:\n  - MATCH,DIRECT\n"

            val (_, first) = repo.importLocalYamlProfile("First", yaml).getOrThrow()
            val (_, second) = repo.importLocalYamlProfile("Second", yaml).getOrThrow()
            assertEquals(2, repo.loadProfiles().size)

            val indexFile = File(dir, "profiles.json")
            val bakFile = File(dir, "profiles.json.bak")
            assertTrue("profiles.json.bak should be created on index updates", bakFile.exists())

            // Corrupt profiles.json while backup holds the previous valid snapshot
            indexFile.writeText("{corrupt json!!!")

            val recovered = repo.loadProfiles()
            assertTrue("Should recover profiles from .bak", recovered.isNotEmpty())
            assertTrue(recovered.any { it.id == first.id })
            val quarantined = dir.listFiles()?.filter { it.name.startsWith("profiles.json.corrupt.") }.orEmpty()
            assertEquals("Corrupt index must be quarantined", 1, quarantined.size)
            assertEquals("{corrupt json!!!", quarantined.single().readText())
            // Re-saved valid index should now be readable again
            assertTrue(second.id.isNotBlank())
            assertTrue(indexFile.exists())
        }

    @Test
    fun unrecoverableCorruptIndex_quarantinesAndRefusesSilentOverwriteOnWritePath() =
        runBlocking {
            val dir = tempFolder.newFolder("corrupt_no_bak")
            val indexFile = File(dir, "profiles.json")
            indexFile.writeText("NOT_JSON_AT_ALL")

            val repo = ProfileRepository(dir)
            // Read path quarantines corrupt file and returns empty list
            val loaded = repo.loadProfiles()
            assertTrue(loaded.isEmpty())
            val quarantined = dir.listFiles()?.filter { it.name.startsWith("profiles.json.corrupt.") }.orEmpty()
            assertEquals(1, quarantined.size)

            // Subsequent write path refuses to silently overwrite without user intervention
            val yaml = "mixed-port: 7892\nrules:\n  - MATCH,DIRECT\n"
            val writeAttempt = repo.importLocalYamlProfile("NewAfterCorrupt", yaml)
            assertTrue("Write path must refuse silent overwrite after unrecoverable corruption", writeAttempt.isFailure)
            assertTrue(
                writeAttempt
                    .exceptionOrNull()
                    ?.message
                    .orEmpty()
                    .contains("损坏"),
            )
            // Orphan YAML must not be left behind
            val orphanYamls = File(dir, "profiles").listFiles().orEmpty()
            assertTrue("No orphan YAML should remain on failed write", orphanYamls.isEmpty())
        }

    @Test
    fun updateProfile_abortsWhenExistingYamlIsMissingOrCorruptToProtectCustomRules() =
        runBlocking {
            val dir = tempFolder.newFolder("update_abort_custom")
            val validYaml =
                """
                mode: rule
                proxies:
                  - name: Node1
                    type: trojan
                    server: n1.example.com
                    port: 443
                    password: pwd
                proxy-groups:
                  - name: Proxy
                    type: select
                    proxies: [Node1, DIRECT]
                rules:
                  - MATCH,Proxy
                """.trimIndent()

            val client =
                ProfileRepository
                    .defaultHttpClient()
                    .newBuilder()
                    .addInterceptor { chain ->
                        Response
                            .Builder()
                            .request(chain.request())
                            .protocol(Protocol.HTTP_1_1)
                            .code(200)
                            .message("OK")
                            .body(validYaml.toResponseBody("text/yaml".toMediaType()))
                            .build()
                    }.build()

            val repo = ProfileRepository(dir, httpClient = client)
            val (_, created) = repo.addProfile("RemoteSub", "https://sub.example.com/config.yaml").getOrThrow()

            // Make the existing YAML unreadable by replacing it with a directory so readText fails
            val yamlFile = File(created.filePath)
            assertTrue(yamlFile.delete())
            assertTrue(yamlFile.mkdir())

            val result = repo.updateProfile(created.id)
            assertTrue("updateProfile must abort when existing YAML cannot be read", result.isFailure)
            assertTrue(yamlFile.isDirectory)
        }

    @Test
    fun readProfileYamlAndDeleteProfile_concurrentAccessAndAtomicWritesDoNotCollide() =
        runBlocking {
            val dir = tempFolder.newFolder("concurrent_repo")
            val repo = ProfileRepository(dir)
            val yaml = "mixed-port: 7892\nrules:\n  - MATCH,DIRECT\n"
            val (_, created) = repo.importLocalYamlProfile("Concurrent", yaml).getOrThrow()

            val readJob =
                async(Dispatchers.IO) {
                    repeat(15) {
                        repo.readProfileYaml(created.id)
                    }
                }
            val deleteJob =
                async(Dispatchers.IO) {
                    repo.deleteProfile(created.id).getOrThrow()
                }
            awaitAll(readJob, deleteJob)
            assertEquals("", repo.readProfileYaml(created.id))

            // Concurrent writeTextAtomic calls to the same target file must not collide on temp file names
            val target = File(dir, "concurrent_target.yaml")
            val writers =
                (1..12).map { idx ->
                    async(Dispatchers.IO) {
                        ProfileRepository.writeTextAtomic(target, "version: $idx\n")
                    }
                }
            writers.awaitAll()
            assertTrue(target.exists())
            assertTrue(target.readText().startsWith("version: "))
            val leftoverTmps = dir.listFiles()?.filter { it.name.endsWith(".tmp") }.orEmpty()
            assertTrue("No leftover .tmp files should remain", leftoverTmps.isEmpty())
        }

    @Test
    fun addProfile_cancellingCoroutineCancelsInFlightOkHttpCall() =
        runBlocking {
            val dir = tempFolder.newFolder("cancel_fetch")
            val requestStarted = CountDownLatch(1)
            val callCanceled = AtomicBoolean(false)
            val blockingClient =
                OkHttpClient
                    .Builder()
                    .addInterceptor { chain ->
                        requestStarted.countDown()
                        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
                        while (!chain.call().isCanceled() && System.nanoTime() < deadline) {
                            Thread.sleep(10)
                        }
                        if (chain.call().isCanceled()) {
                            callCanceled.set(true)
                            throw java.io.IOException("Canceled")
                        }
                        Response
                            .Builder()
                            .request(chain.request())
                            .protocol(Protocol.HTTP_1_1)
                            .code(200)
                            .message("OK")
                            .body("rules:\n  - MATCH,DIRECT\n".toResponseBody("text/yaml".toMediaType()))
                            .build()
                    }.build()

            val repo = ProfileRepository(dir, httpClient = blockingClient, allowCleartextForTesting = true)
            val job =
                launch(Dispatchers.IO) {
                    repo.addProfile("SlowSub", "https://sub.example.com/slow.yaml")
                }
            assertTrue("HTTP call should start", requestStarted.await(2, TimeUnit.SECONDS))
            job.cancel()
            job.join()

            val waitDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
            while (!callCanceled.get() && System.nanoTime() < waitDeadline) {
                Thread.sleep(10)
            }
            assertTrue("Cancelling addProfile coroutine must cancel OkHttp Call", callCanceled.get())
        }

    @Test
    fun restoreProfileBackup_validatesLargeBackupWithoutBlockingConcurrentReads() =
        runBlocking {
            val dir = tempFolder.newFolder("out_of_lock_restore")
            val repo = ProfileRepository(dir)
            val largeV1 =
                buildString(120_000) {
                    appendLine("mixed-port: 7892")
                    appendLine("proxies:")
                    appendLine("  - name: NodeV1")
                    appendLine("    type: ss")
                    appendLine("    server: 1.1.1.1")
                    appendLine("    port: 443")
                    appendLine("    cipher: aes-128-gcm")
                    appendLine("    password: v1")
                    appendLine("rules:")
                    repeat(3_000) { appendLine("  - DOMAIN-SUFFIX,site$it.example.com,DIRECT") }
                    appendLine("  - MATCH,DIRECT")
                }
            val v2 = "mixed-port: 7892\nproxies: []\nrules:\n  - MATCH,DIRECT\n"
            val (_, created) = repo.importLocalYamlProfile("LargeLocal", largeV1).getOrThrow()
            repo.writeProfileYaml(created.id, v2).getOrThrow()
            assertTrue(repo.hasProfileBackup(created.id))

            val restoreDeferred = async(Dispatchers.IO) { repo.restoreProfileBackup(created.id) }
            val readDeferred = async(Dispatchers.IO) { repo.loadProfiles() }
            val restored = restoreDeferred.await().getOrThrow()
            val loaded = readDeferred.await()

            assertEquals(created.id, restored.id)
            assertEquals(1, loaded.size)
            assertTrue(repo.readProfileYaml(created.id).contains("NodeV1"))
            assertFalse(repo.hasProfileBackup(created.id))
        }

    @Test
    fun updateProfile_shortCircuitsParseRulesWithoutCustomMarkerAndReusesBackupContent() =
        runBlocking {
            val dir = tempFolder.newFolder("update_no_custom_short_circuit")
            var responseYaml =
                """
                mode: rule
                proxies:
                  - name: NodeV1
                    type: trojan
                    server: n1.example.com
                    port: 443
                    password: pwd
                rules:
                  - DOMAIN-SUFFIX,v1.example.com,DIRECT
                  - MATCH,DIRECT
                """.trimIndent()
            val client =
                OkHttpClient
                    .Builder()
                    .addInterceptor { chain ->
                        Response
                            .Builder()
                            .request(chain.request())
                            .protocol(Protocol.HTTP_1_1)
                            .code(200)
                            .message("OK")
                            .body(responseYaml.toResponseBody("text/yaml".toMediaType()))
                            .build()
                    }.build()

            val repo = ProfileRepository(dir, httpClient = client, allowCleartextForTesting = true)
            val (_, created) = repo.addProfile("NoCustomSub", "https://sub.example.com/no-custom.yaml").getOrThrow()

            responseYaml = responseYaml.replace("NodeV1", "NodeV2").replace("v1.example.com", "v2.example.com")
            com.clashflux.android.core.ClashConfigEditor
                .resetParseCountersForTesting()
            repo.updateProfile(created.id).getOrThrow()

            assertEquals(
                "updateProfile without '# custom' must skip parseRules completely",
                0,
                com.clashflux.android.core.ClashConfigEditor.rulesParseCount
                    .get(),
            )
            assertTrue(repo.readProfileYaml(created.id).contains("NodeV2"))
            assertTrue("Backup must be created from previous in-memory content", repo.hasProfileBackup(created.id))
            val bakFile = File(File(created.filePath).parentFile, "${File(created.filePath).name}.bak")
            assertTrue(bakFile.readText().contains("NodeV1"))
        }

    @Test
    fun updateProfile_mergesCustomRulesOutOfLockAndRetriesOnConcurrentModification() =
        runBlocking {
            val dir = tempFolder.newFolder("update_custom_retry")
            val v1Yaml =
                """
                mode: rule
                proxies:
                  - name: NodeV1
                    type: trojan
                    server: n1.example.com
                    port: 443
                    password: pwd
                rules:
                  - DOMAIN-SUFFIX,custom1.example.com,DIRECT # custom
                  - MATCH,DIRECT
                """.trimIndent()
            val v2Yaml =
                """
                mode: rule
                proxies:
                  - name: NodeV2
                    type: trojan
                    server: n2.example.com
                    port: 443
                    password: pwd
                rules:
                  - DOMAIN-SUFFIX,remote.example.com,DIRECT
                  - MATCH,DIRECT
                """.trimIndent()

            var responseYaml = v1Yaml
            val fetchStarted = CountDownLatch(1)
            val releaseFetch = CountDownLatch(1)
            var interceptSecondFetch = false
            val client =
                OkHttpClient
                    .Builder()
                    .addInterceptor { chain ->
                        if (interceptSecondFetch) {
                            fetchStarted.countDown()
                            releaseFetch.await(2, TimeUnit.SECONDS)
                        }
                        Response
                            .Builder()
                            .request(chain.request())
                            .protocol(Protocol.HTTP_1_1)
                            .code(200)
                            .message("OK")
                            .body(responseYaml.toResponseBody("text/yaml".toMediaType()))
                            .build()
                    }.build()

            val repo = ProfileRepository(dir, httpClient = client, allowCleartextForTesting = true)
            val (_, created) = repo.addProfile("CustomSub", "https://sub.example.com/custom.yaml").getOrThrow()

            responseYaml = v2Yaml
            interceptSecondFetch = true
            val updateDeferred = async(Dispatchers.IO) { repo.updateProfile(created.id) }
            assertTrue(fetchStarted.await(2, TimeUnit.SECONDS))

            // Concurrent local edit adding a second custom rule while subscription fetch is in flight
            val locallyEdited =
                v1Yaml.replace(
                    "  - MATCH,DIRECT",
                    "  - DOMAIN-SUFFIX,custom2.example.com,DIRECT # custom\n  - MATCH,DIRECT",
                )
            repo.writeProfileYaml(created.id, locallyEdited).getOrThrow()
            releaseFetch.countDown()

            val readDeferred = async(Dispatchers.IO) { repo.loadProfiles() }
            val result = updateDeferred.await()
            assertTrue(result.isSuccess)
            assertEquals(1, readDeferred.await().size)

            val mergedYaml = repo.readProfileYaml(created.id)
            assertTrue(mergedYaml.contains("NodeV2"))
            assertTrue(mergedYaml.contains("custom1.example.com"))
            assertTrue(mergedYaml.contains("custom2.example.com"))
            assertTrue(mergedYaml.contains("remote.example.com"))
        }

    @Test
    fun deleteProfile_preservesYamlAndBackupFilesWhenIndexWriteFails() =
        runBlocking {
            val dir = tempFolder.newFolder("delete_index_fail")
            val repo = ProfileRepository(dir)
            val v1 = "mixed-port: 7892\nrules:\n  - MATCH,DIRECT\n"
            val v2 = "mixed-port: 7893\nrules:\n  - MATCH,DIRECT\n"

            val (_, created) = repo.importLocalYamlProfile("KeepOnFail", v1).getOrThrow()
            repo.writeProfileYaml(created.id, v2).getOrThrow()
            val yamlFile = File(created.filePath)
            val bakFile = File("${created.filePath}.bak")
            assertTrue(yamlFile.exists())
            assertTrue(bakFile.exists())

            // 将 profiles.json.bak 预置为非空目录，使 writeProfilesUnlocked 写备份时稳定失败
            val indexBakDir = File(dir, "profiles.json.bak")
            if (indexBakDir.exists()) indexBakDir.deleteRecursively()
            assertTrue(indexBakDir.mkdirs())
            File(indexBakDir, "blocker").writeText("block")

            val deleteResult = repo.deleteProfile(created.id)
            assertTrue("索引写入失败时 deleteProfile 应返回失败", deleteResult.isFailure)
            assertTrue("索引写入失败不得提前删除 .yaml", yamlFile.exists())
            assertTrue("索引写入失败不得提前删除 .yaml.bak", bakFile.exists())
            assertEquals(1, repo.loadProfiles().size)
        }

    @Test
    fun updateProfile_sameContentRollbackKeepsV2InsteadOfStaleV1Backup() =
        runBlocking {
            val dir = tempFolder.newFolder("update_rollback_same_content")
            val v1 = "mode: rule\nproxies:\n  - name: NodeV1\n    type: trojan\n    server: n1.example.com\n    port: 443\n    password: pwd\nrules:\n  - MATCH,DIRECT\n"
            val v2 = v1.replace("NodeV1", "NodeV2")

            var remoteResponse = v1
            var userInfoHeader: String? = null
            val client =
                OkHttpClient
                    .Builder()
                    .addInterceptor { chain ->
                        val builder =
                            Response
                                .Builder()
                                .request(chain.request())
                                .protocol(Protocol.HTTP_1_1)
                                .code(200)
                                .message("OK")
                                .body(remoteResponse.toResponseBody("text/yaml".toMediaType()))
                        userInfoHeader?.let { builder.header("Subscription-Userinfo", it) }
                        builder.build()
                    }.build()

            val repo = ProfileRepository(dir, httpClient = client, allowCleartextForTesting = true)
            val (_, created) = repo.addProfile("SameContentSub", "https://sub.example.com/config.yaml").getOrThrow()

            // 本地编辑为 v2，此时 .bak 保存的是旧版 v1
            repo.writeProfileYaml(created.id, v2).getOrThrow()
            val yamlFile = File(created.filePath)
            val bakFile = File("${created.filePath}.bak")
            assertTrue(yamlFile.readText().contains("NodeV2"))
            assertTrue(bakFile.readText().contains("NodeV1"))

            // 远端返回与当前一致的 v2（附带流量头使索引内容变化），同时使写 profiles.json.bak 失败触发回滚
            remoteResponse = v2
            userInfoHeader = "upload=100; download=200; total=1000; expire=1893456000"
            val indexBakDir = File(dir, "profiles.json.bak")
            if (indexBakDir.exists()) indexBakDir.deleteRecursively()
            assertTrue(indexBakDir.mkdirs())
            File(indexBakDir, "blocker").writeText("block")

            val updateResult = repo.updateProfile(created.id)
            assertTrue("索引写入失败时 updateProfile 应返回失败", updateResult.isFailure)
            assertTrue("回滚必须恢复更新前的 v2，而不能被陈旧 .bak 中的 v1 覆盖", yamlFile.readText().contains("NodeV2"))
            assertFalse(yamlFile.readText().contains("NodeV1"))
        }

    @Test
    fun loadProfiles_quarantinesZeroByteAndWhitespaceIndexAndRecoversFromBackup() =
        runBlocking {
            val dir = tempFolder.newFolder("blank_index_recover")
            val repo = ProfileRepository(dir)
            val yaml = "mixed-port: 7892\nrules:\n  - MATCH,DIRECT\n"

            val (_, first) = repo.importLocalYamlProfile("First", yaml).getOrThrow()
            repo.importLocalYamlProfile("Second", yaml).getOrThrow()
            val indexFile = File(dir, "profiles.json")
            assertTrue(File(dir, "profiles.json.bak").exists())

            // 1. 0 字节 profiles.json 必须隔离并从 .bak 恢复
            indexFile.writeText("")
            val recoveredFromZero = repo.loadProfiles()
            assertTrue(recoveredFromZero.any { it.id == first.id })
            assertEquals(1, dir.listFiles()?.count { it.name.startsWith("profiles.json.corrupt.") } ?: 0)

            // 2. 纯空白 profiles.json 同样必须隔离并从 .bak 恢复
            indexFile.writeText("   \n\t  ")
            val recoveredFromWhitespace = repo.loadProfiles()
            assertTrue(recoveredFromWhitespace.any { it.id == first.id })
            assertEquals(2, dir.listFiles()?.count { it.name.startsWith("profiles.json.corrupt.") } ?: 0)
        }

    @Test
    fun unrecoverableCorruptIndex_guardPersistsAcrossProcessRestart() =
        runBlocking {
            val dir = tempFolder.newFolder("corrupt_guard_restart")
            val indexFile = File(dir, "profiles.json")
            indexFile.writeText("CORRUPT_NO_BACKUP")

            val firstInstance = ProfileRepository(dir)
            assertTrue(firstInstance.loadProfiles().isEmpty())
            assertFalse(indexFile.exists())
            assertEquals(1, dir.listFiles()?.count { it.name.startsWith("profiles.json.corrupt.") } ?: 0)

            // 模拟应用进程重启：使用全新的 ProfileRepository 实例尝试写入，仍必须拒绝静默覆盖
            val restartedInstance = ProfileRepository(dir)
            val writeAfterRestart =
                restartedInstance.importLocalYamlProfile(
                    "AfterRestart",
                    "mixed-port: 7892\nrules:\n  - MATCH,DIRECT\n",
                )
            assertTrue("进程重启后写路径仍必须拒绝静默覆盖", writeAfterRestart.isFailure)
            assertTrue(
                writeAfterRestart
                    .exceptionOrNull()
                    ?.message
                    .orEmpty()
                    .contains("损坏"),
            )
            assertTrue(File(dir, "profiles").listFiles().orEmpty().isEmpty())
        }

    @Test
    fun writeProfileYaml_outOfLockAllowsConcurrentReadsAndCleansTempFilesOnConcurrentDelete() =
        runBlocking {
            val dir = tempFolder.newFolder("write_out_of_lock_delete")
            val repo = ProfileRepository(dir)
            val v1 = "mixed-port: 7892\nrules:\n  - MATCH,DIRECT\n"
            val v2 = "mixed-port: 7893\nrules:\n  - MATCH,DIRECT\n"
            val (_, created) = repo.importLocalYamlProfile("ConcurrentWrite", v1).getOrThrow()

            // 阶段二全局锁外期间并发调用 loadProfiles / selectProfile / hasProfileBackup 不应被阻塞；
            // 同配置并发 deleteProfile 由按配置互斥锁串行化，写入完成后立即执行删除且不残留孤立 YAML 或 .tmp 文件
            var concurrentLoadedSize = 0
            var concurrentSelectedId: String? = null
            var concurrentHasBackup = true
            var deleteJob: kotlinx.coroutines.Deferred<Result<Pair<List<com.clashflux.android.model.Profile>, com.clashflux.android.model.Profile?>>>? = null
            val result =
                repo.writeProfileYamlInternal(created.id, v2) {
                    concurrentLoadedSize = repo.loadProfiles().size
                    concurrentSelectedId =
                        repo
                            .selectProfile(created.id)
                            .getOrThrow()
                            .second
                            ?.id
                    concurrentHasBackup = repo.hasProfileBackup(created.id)
                    deleteJob =
                        kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.IO).async {
                            repo.deleteProfile(created.id)
                        }
                }

            assertTrue("写入应先完成再由按配置锁移交并发删除", result.isSuccess)
            val deleteResult = requireNotNull(deleteJob).await()
            assertTrue("并发删除应在写入释放按配置锁后成功完成", deleteResult.isSuccess)
            assertEquals(1, concurrentLoadedSize)
            assertEquals(created.id, concurrentSelectedId)
            assertFalse(concurrentHasBackup)
            assertFalse("已删除的配置不得残留孤立 YAML", File(created.filePath).exists())
            assertFalse("已删除的配置不得残留 .bak 备份", File("${created.filePath}.bak").exists())
            assertFalse("删除完成后不得残留 profileWriteMutexes 条目", repo.hasProfileWriteMutexForTesting(created.id))
            val leftoverTmps = File(dir, "profiles").listFiles().orEmpty().filter { it.name.endsWith(".tmp") }
            assertTrue("并发删除后不得残留 .tmp 临时文件", leftoverTmps.isEmpty())
        }

    @Test
    fun writeProfileYaml_retriesOnceOnFingerprintConflictAndFailsCleanlyOnPersistentConflict() =
        runBlocking {
            val dir = tempFolder.newFolder("write_fingerprint_retry")
            val repo = ProfileRepository(dir)
            val v1 = "mixed-port: 7892\nrules:\n  - MATCH,DIRECT\n"
            val (_, created) = repo.importLocalYamlProfile("RetryProfile", v1).getOrThrow()
            val yamlFile = File(created.filePath)

            // 1. 仅第一次阶段二期间发生外部指纹变化 -> 自动重试一次并成功
            var singleConflictHooks = 0
            val retrySuccess =
                repo.writeProfileYamlInternal(created.id, "mixed-port: 8892\nrules:\n  - MATCH,DIRECT\n") {
                    singleConflictHooks++
                    if (singleConflictHooks == 1) {
                        yamlFile.writeText("mixed-port: 7999\n# concurrent modification\nrules:\n  - MATCH,DIRECT\n")
                        yamlFile.setLastModified(System.currentTimeMillis() + 5_000L)
                    }
                }
            assertTrue("单次指纹冲突重试一次后应成功", retrySuccess.isSuccess)
            assertEquals(2, singleConflictHooks)
            assertTrue(repo.readProfileYaml(created.id).contains("mixed-port: 8892"))
            assertTrue(repo.hasProfileBackup(created.id))

            // 2. 连续两次阶段二期间都发生指纹变化 -> 最多重试一次后返回明确失败且清理临时文件
            var persistentConflictHooks = 0
            val retryFail =
                repo.writeProfileYamlInternal(created.id, "mixed-port: 9992\nrules:\n  - MATCH,DIRECT\n") {
                    persistentConflictHooks++
                    yamlFile.writeText("mixed-port: ${7000 + persistentConflictHooks}\n# conflict-$persistentConflictHooks\nrules:\n  - MATCH,DIRECT\n")
                    yamlFile.setLastModified(System.currentTimeMillis() + 10_000L + persistentConflictHooks * 2_000L)
                }
            assertTrue("连续两次指纹冲突应返回失败", retryFail.isFailure)
            assertEquals(2, persistentConflictHooks)
            assertTrue(
                retryFail
                    .exceptionOrNull()
                    ?.message
                    .orEmpty()
                    .contains("并发修改"),
            )
            val leftoverTmps = File(dir, "profiles").listFiles().orEmpty().filter { it.name.endsWith(".tmp") }
            assertTrue("冲突失败后不得残留 .tmp 临时文件", leftoverTmps.isEmpty())
        }

    @Test
    fun indexCache_avoidsRedundantDiskReadsAndInvalidatesOnExternalModification() =
        runBlocking {
            val dir = tempFolder.newFolder("index_cache_test")
            val repo = ProfileRepository(dir)
            val yaml = "mixed-port: 7892\nrules:\n  - MATCH,DIRECT\n"
            val (_, first) = repo.importLocalYamlProfile("First", yaml).getOrThrow()
            val (_, second) = repo.importLocalYamlProfile("Second", yaml).getOrThrow()

            // 正常连续元数据更新应全部命中索引缓存，不再触发 writeProfilesUnlocked 回退读盘
            repo.resetIndexWriteDiskReadCountForTesting()
            repo.selectProfile(first.id).getOrThrow()
            repo.editProfileInfo(second.id, "SecondRenamed", "").getOrThrow()
            repo.selectProfile(second.id).getOrThrow()
            assertEquals("正常索引写入应复用内存快照缓存，0 次冗余读盘", 0, repo.indexWriteDiskReadCountForTesting())

            // 模拟外部直接修改 profiles.json（改变长度与修改时间），验证 writeProfilesUnlocked 缓存失效回退读盘
            val indexStore = ProfileIndexStore(dir)
            val loadedBeforeExternalEdit = indexStore.readProfilesUnlocked(failOnUnrecoverableCorruption = true)
            indexStore.indexWriteDiskReadCountForTesting.set(0)

            val indexFile = File(dir, "profiles.json")
            val externallyFormatted = indexFile.readText() + "   \n"
            indexFile.writeText(externallyFormatted)
            indexFile.setLastModified(System.currentTimeMillis() + 5_000L)

            indexStore.writeProfilesUnlocked(loadedBeforeExternalEdit.map { it.copy(isSelected = it.id == first.id) })
            assertEquals(
                "外部修改 profiles.json 后应使缓存失效并触发 1 次回退读盘",
                1,
                indexStore.indexWriteDiskReadCountForTesting.get(),
            )
            assertEquals(externallyFormatted, File(dir, "profiles.json.bak").readText())
        }

    @Test
    fun updateProfileInternal_outOfLockAllowsConcurrentReadsAndCleansTempFilesOnConflictOrCancel() =
        runBlocking {
            val dir = tempFolder.newFolder("update_out_of_lock")
            val v1 = "mode: rule\nproxies:\n  - name: NodeV1\n    type: trojan\n    server: n1.example.com\n    port: 443\n    password: pwd\nrules:\n  - MATCH,DIRECT\n"
            val v2 = v1.replace("NodeV1", "NodeV2")
            var remoteResponse = v1
            val client =
                OkHttpClient
                    .Builder()
                    .addInterceptor { chain ->
                        Response
                            .Builder()
                            .request(chain.request())
                            .protocol(Protocol.HTTP_1_1)
                            .code(200)
                            .message("OK")
                            .body(remoteResponse.toResponseBody("text/yaml".toMediaType()))
                            .build()
                    }.build()
            val repo = ProfileRepository(dir, httpClient = client, allowCleartextForTesting = true)
            val (_, created) = repo.addProfile("OutOfLockSub", "https://sub.example.com/config.yaml").getOrThrow()
            val yamlFile = File(created.filePath)

            // 1. 阶段二全局锁外期间并发调用 loadProfiles / selectProfile / hasProfileBackup 不被阻塞
            remoteResponse = v2
            var concurrentLoadedSize = 0
            var concurrentSelectedId: String? = null
            var concurrentHasBackup = true
            val okResult =
                repo.updateProfileInternal(created.id) {
                    concurrentLoadedSize = repo.loadProfiles().size
                    concurrentSelectedId =
                        repo
                            .selectProfile(created.id)
                            .getOrThrow()
                            .second
                            ?.id
                    concurrentHasBackup = repo.hasProfileBackup(created.id)
                }
            assertTrue("updateProfileInternal 应成功", okResult.isSuccess)
            assertEquals(1, concurrentLoadedSize)
            assertEquals(created.id, concurrentSelectedId)
            assertFalse(concurrentHasBackup)
            assertTrue(repo.readProfileYaml(created.id).contains("NodeV2"))
            assertTrue(repo.hasProfileBackup(created.id))
            assertTrue(File(dir, "profiles").listFiles().orEmpty().none { it.name.endsWith(".tmp") })

            // 2. 单次指纹冲突自动重试一次并成功，不残留 .tmp
            remoteResponse = v1.replace("NodeV1", "NodeV3")
            var conflictHookCalls = 0
            val retryOk =
                repo.updateProfileInternal(created.id) {
                    conflictHookCalls++
                    if (conflictHookCalls == 1) {
                        yamlFile.writeText(v2 + "\n# concurrent-edit\n")
                        yamlFile.setLastModified(System.currentTimeMillis() + 5_000L)
                    }
                }
            assertTrue("单次指纹冲突重试一次后应成功", retryOk.isSuccess)
            assertEquals(2, conflictHookCalls)
            assertTrue(repo.readProfileYaml(created.id).contains("NodeV3"))
            assertTrue(File(dir, "profiles").listFiles().orEmpty().none { it.name.endsWith(".tmp") })

            // 3. 阶段二被取消时立即清理预写 .tmp 文件
            remoteResponse = v1.replace("NodeV1", "NodeV4")
            var cancelled = false
            try {
                repo.updateProfileInternal(created.id) {
                    throw kotlinx.coroutines.CancellationException("cancelled during stage two")
                }
            } catch (_: kotlinx.coroutines.CancellationException) {
                cancelled = true
            }
            assertTrue("CancellationException 必须向外传播", cancelled)
            assertTrue(File(dir, "profiles").listFiles().orEmpty().none { it.name.endsWith(".tmp") })
        }

    @Test
    fun restoreProfileBackupInternal_outOfLockAllowsConcurrentReadsAndHandlesConflictAndLargePayload() =
        runBlocking {
            val dir = tempFolder.newFolder("restore_out_of_lock")
            val repo = ProfileRepository(dir)
            // 构造多 MB 级别备份文件，验证锁外预写不阻塞并发读
            val largeCommentBlock =
                buildString {
                    repeat(40_000) { idx ->
                        append("# padding-line-for-large-profile-backup-benchmark-")
                        append(idx)
                        append('\n')
                    }
                }
            val largeV1 = "mixed-port: 7892\n$largeCommentBlock\nrules:\n  - MATCH,DIRECT\n"
            val v2 = "mixed-port: 7899\nrules:\n  - MATCH,DIRECT\n"
            val (_, created) = repo.importLocalYamlProfile("LargeRestore", largeV1).getOrThrow()
            repo.writeProfileYaml(created.id, v2).getOrThrow()
            assertTrue(repo.hasProfileBackup(created.id))

            var concurrentReadElapsedMs = Long.MAX_VALUE
            var concurrentLoadedCount = 0
            val restoreResult =
                repo.restoreProfileBackupInternal(created.id) {
                    val startNs = System.nanoTime()
                    concurrentLoadedCount = repo.loadProfiles().size
                    repo.selectProfile(created.id).getOrThrow()
                    concurrentReadElapsedMs = (System.nanoTime() - startNs) / 1_000_000L
                }

            assertTrue("restoreProfileBackupInternal 应成功", restoreResult.isSuccess)
            assertEquals(1, concurrentLoadedCount)
            assertTrue("大文件恢复阶段二期间并发读不应被阻塞，实际耗时 ${concurrentReadElapsedMs}ms", concurrentReadElapsedMs < 2_000L)
            assertFalse("恢复完成后 .bak 应被清理", repo.hasProfileBackup(created.id))
            assertTrue(repo.readProfileYaml(created.id).contains("mixed-port: 7892"))
            assertTrue(File(dir, "profiles").listFiles().orEmpty().none { it.name.endsWith(".tmp") })

            // 再次生成备份并验证指纹冲突自动重试一次且无 .tmp 残留
            repo.writeProfileYaml(created.id, v2).getOrThrow()
            val bakFile = File("${created.filePath}.bak")
            var conflictHooks = 0
            val retryRestore =
                repo.restoreProfileBackupInternal(created.id) {
                    conflictHooks++
                    if (conflictHooks == 1) {
                        bakFile.writeText("mixed-port: 7895\nrules:\n  - MATCH,DIRECT\n")
                        bakFile.setLastModified(System.currentTimeMillis() + 5_000L)
                    }
                }
            assertTrue("备份指纹单次冲突重试一次后应成功", retryRestore.isSuccess)
            assertEquals(2, conflictHooks)
            assertTrue(repo.readProfileYaml(created.id).contains("mixed-port: 7895"))
            assertTrue(File(dir, "profiles").listFiles().orEmpty().none { it.name.endsWith(".tmp") })
        }
}
