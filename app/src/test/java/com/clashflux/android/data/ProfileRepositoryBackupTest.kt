package com.clashflux.android.data

import com.clashflux.android.core.ClashConfigEditor
import com.clashflux.android.core.NetworkClients
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread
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

class ProfileRepositoryBackupTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun prepareRuntimeYaml_stripsDesktopTunAndAppliesCustomPortsAndLanBypass() {
        val raw = """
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

        val runtime = ProfileRepository.prepareRuntimeYaml(
            rawProfileYaml = raw,
            bypassLan = true,
            mixedPort = 8892,
            httpPort = 8890,
            socksPort = 8891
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
    fun writeProfileYaml_createsBackupAndRestoreRollsBackPreviousContent() = runTest {
        val repo = ProfileRepository(tempFolder.root)
        val v1 = """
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
    fun deleteProfile_removesYamlAndBakFiles() = runTest {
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
    fun addProfile_rejectsResponseExceedingContentLengthLimit() = runTest {
        val oversized = ProfileRepository.MAX_SUBSCRIPTION_BYTES + 1024L
        ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { server ->
            val worker = thread(isDaemon = true) {
                runCatching {
                    server.accept().use { client ->
                        val reader = BufferedReader(InputStreamReader(client.getInputStream()))
                        while (true) {
                            val line = reader.readLine() ?: break
                            if (line.isEmpty()) break
                        }
                        val response = "HTTP/1.1 200 OK\r\n" +
                            "Content-Type: text/plain\r\n" +
                            "Content-Length: $oversized\r\n" +
                            "Connection: close\r\n\r\n"
                        client.getOutputStream().write(response.toByteArray(Charsets.US_ASCII))
                        client.getOutputStream().flush()
                    }
                }
            }

            val loopbackClient = NetworkClients.baseClient.newBuilder()
                .followRedirects(false)
                .followSslRedirects(false)
                .build()
            val repo = ProfileRepository(
                baseDir = tempFolder.root,
                httpClient = loopbackClient,
                allowCleartextForTesting = true
            )
            val result = repo.addProfile("Oversized", "http://127.0.0.1:${server.localPort}/sub")
            worker.join(2_000L)

            assertTrue(result.isFailure)
            assertTrue(result.exceptionOrNull()?.message.orEmpty().contains("大小限制"))
        }
    }

    @Test
    fun addProfile_abortsChunkedStreamExceeding16MbLimit() = runTest {
        ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { server ->
            val worker = thread(isDaemon = true) {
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
                            ("HTTP/1.1 200 OK\r\n" +
                                "Content-Type: text/plain\r\n" +
                                "Transfer-Encoding: chunked\r\n" +
                                "Connection: close\r\n\r\n").toByteArray(Charsets.US_ASCII)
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

            val loopbackClient = NetworkClients.baseClient.newBuilder()
                .followRedirects(false)
                .followSslRedirects(false)
                .build()
            val repo = ProfileRepository(
                baseDir = tempFolder.root,
                httpClient = loopbackClient,
                allowCleartextForTesting = true
            )
            val result = repo.addProfile("ChunkedOversized", "http://127.0.0.1:${server.localPort}/chunked")
            worker.join(5_000L)

            assertTrue(result.isFailure)
            assertTrue(result.exceptionOrNull()?.message.orEmpty().contains("大小限制"))
        }
    }

    @Test
    fun loadProfiles_quarantinesCorruptIndexAndRecoversFromBackup() = runBlocking {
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
    fun unrecoverableCorruptIndex_quarantinesAndRefusesSilentOverwriteOnWritePath() = runBlocking {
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
        assertTrue(writeAttempt.exceptionOrNull()?.message.orEmpty().contains("损坏"))
        // Orphan YAML must not be left behind
        val orphanYamls = File(dir, "profiles").listFiles().orEmpty()
        assertTrue("No orphan YAML should remain on failed write", orphanYamls.isEmpty())
    }

    @Test
    fun updateProfile_abortsWhenExistingYamlIsMissingOrCorruptToProtectCustomRules() = runBlocking {
        val dir = tempFolder.newFolder("update_abort_custom")
        val validYaml = """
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

        val client = ProfileRepository.defaultHttpClient().newBuilder()
            .addInterceptor { chain ->
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body(validYaml.toResponseBody("text/yaml".toMediaType()))
                    .build()
            }
            .build()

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
    fun readProfileYamlAndDeleteProfile_concurrentAccessAndAtomicWritesDoNotCollide() = runBlocking {
        val dir = tempFolder.newFolder("concurrent_repo")
        val repo = ProfileRepository(dir)
        val yaml = "mixed-port: 7892\nrules:\n  - MATCH,DIRECT\n"
        val (_, created) = repo.importLocalYamlProfile("Concurrent", yaml).getOrThrow()

        val readJob = async(Dispatchers.IO) {
            repeat(15) {
                repo.readProfileYaml(created.id)
            }
        }
        val deleteJob = async(Dispatchers.IO) {
            repo.deleteProfile(created.id).getOrThrow()
        }
        awaitAll(readJob, deleteJob)
        assertEquals("", repo.readProfileYaml(created.id))

        // Concurrent writeTextAtomic calls to the same target file must not collide on temp file names
        val target = File(dir, "concurrent_target.yaml")
        val writers = (1..12).map { idx ->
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
    fun addProfile_cancellingCoroutineCancelsInFlightOkHttpCall() = runBlocking {
        val dir = tempFolder.newFolder("cancel_fetch")
        val requestStarted = CountDownLatch(1)
        val callCanceled = AtomicBoolean(false)
        val blockingClient = OkHttpClient.Builder()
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
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body("rules:\n  - MATCH,DIRECT\n".toResponseBody("text/yaml".toMediaType()))
                    .build()
            }
            .build()

        val repo = ProfileRepository(dir, httpClient = blockingClient, allowCleartextForTesting = true)
        val job = launch(Dispatchers.IO) {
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
    fun restoreProfileBackup_validatesLargeBackupWithoutBlockingConcurrentReads() = runBlocking {
        val dir = tempFolder.newFolder("out_of_lock_restore")
        val repo = ProfileRepository(dir)
        val largeV1 = buildString(120_000) {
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
    fun updateProfile_shortCircuitsParseRulesWithoutCustomMarkerAndReusesBackupContent() = runBlocking {
        val dir = tempFolder.newFolder("update_no_custom_short_circuit")
        var responseYaml = """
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
        val client = OkHttpClient.Builder()
            .addInterceptor { chain ->
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body(responseYaml.toResponseBody("text/yaml".toMediaType()))
                    .build()
            }
            .build()

        val repo = ProfileRepository(dir, httpClient = client, allowCleartextForTesting = true)
        val (_, created) = repo.addProfile("NoCustomSub", "https://sub.example.com/no-custom.yaml").getOrThrow()

        responseYaml = responseYaml.replace("NodeV1", "NodeV2").replace("v1.example.com", "v2.example.com")
        com.clashflux.android.core.ClashConfigEditor.resetParseCountersForTesting()
        repo.updateProfile(created.id).getOrThrow()

        assertEquals(
            "updateProfile without '# custom' must skip parseRules completely",
            0,
            com.clashflux.android.core.ClashConfigEditor.rulesParseCount.get()
        )
        assertTrue(repo.readProfileYaml(created.id).contains("NodeV2"))
        assertTrue("Backup must be created from previous in-memory content", repo.hasProfileBackup(created.id))
        val bakFile = File(File(created.filePath).parentFile, "${File(created.filePath).name}.bak")
        assertTrue(bakFile.readText().contains("NodeV1"))
    }

    @Test
    fun updateProfile_mergesCustomRulesOutOfLockAndRetriesOnConcurrentModification() = runBlocking {
        val dir = tempFolder.newFolder("update_custom_retry")
        val v1Yaml = """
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
        val v2Yaml = """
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
        val client = OkHttpClient.Builder()
            .addInterceptor { chain ->
                if (interceptSecondFetch) {
                    fetchStarted.countDown()
                    releaseFetch.await(2, TimeUnit.SECONDS)
                }
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body(responseYaml.toResponseBody("text/yaml".toMediaType()))
                    .build()
            }
            .build()

        val repo = ProfileRepository(dir, httpClient = client, allowCleartextForTesting = true)
        val (_, created) = repo.addProfile("CustomSub", "https://sub.example.com/custom.yaml").getOrThrow()

        responseYaml = v2Yaml
        interceptSecondFetch = true
        val updateDeferred = async(Dispatchers.IO) { repo.updateProfile(created.id) }
        assertTrue(fetchStarted.await(2, TimeUnit.SECONDS))

        // Concurrent local edit adding a second custom rule while subscription fetch is in flight
        val locallyEdited = v1Yaml.replace(
            "  - MATCH,DIRECT",
            "  - DOMAIN-SUFFIX,custom2.example.com,DIRECT # custom\n  - MATCH,DIRECT"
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
}
