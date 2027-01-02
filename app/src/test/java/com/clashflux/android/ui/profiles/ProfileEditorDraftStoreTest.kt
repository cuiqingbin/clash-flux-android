package com.clashflux.android.ui.profiles

import com.clashflux.android.model.ClashRule
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ProfileEditorDraftStoreTest {
    @Test
    fun fileDraft_preservesLargeContentForceEditAndSaveError() {
        val store = ProfileEditorDraftStore()
        val largeYaml = "port: 7890\n" + "# ".repeat(150_000)
        assertTrue(largeYaml.length > 250_000)

        val initial =
            ProfileEditorDraft.FileDraft(
                loadKey = "file:p1",
                profileId = "p1",
                initialContent = largeYaml,
            )
        store.put(initial)

        val updated =
            store.update("file:p1", ProfileEditorDraft.FileDraft::class.java) { current ->
                current.copy(
                    content = current.content + "\nallow-lan: true",
                    forceEditLargeFile = true,
                )
            }
        assertNotNull(updated)
        store.updateSaveError("file:p1", "配置文件保存失败，请检查配置内容或重试（当前修改已保留）")

        val restored = store.get("file:p1", ProfileEditorDraft.FileDraft::class.java)
        assertNotNull(restored)
        assertEquals(largeYaml + "\nallow-lan: true", restored?.content)
        assertTrue(restored?.forceEditLargeFile == true)
        assertEquals("配置文件保存失败，请检查配置内容或重试（当前修改已保留）", restored?.saveError)
    }

    @Test
    fun rulesDraft_preservesVisualAndAdvancedFieldsAndPolicyFallback() {
        val store = ProfileEditorDraftStore()
        val initialRules =
            listOf(
                ClashRule(id = "r1", type = "DOMAIN-SUFFIX", payload = "example.com", policy = "DIRECT"),
            )
        val policies = listOf("DIRECT", "PROXY", "HK-01")
        val initial =
            ProfileEditorDraft.RulesDraft.fromLoaded(
                loadKey = "quick-rule:p1:HK-01",
                profileId = "p1",
                initialRules = initialRules,
                availablePolicies = policies,
                initialSelectedPolicy = "HK-01",
            )
        assertEquals("HK-01", initial.selectedPolicy)
        store.put(initial)

        val addedRule = ClashRule(id = "r2", type = "IP-CIDR", payload = "1.1.1.0/24", policy = "HK-01", noResolve = true)
        store.update("quick-rule:p1:HK-01", ProfileEditorDraft.RulesDraft::class.java) { current ->
            current.copy(
                rules = listOf(addedRule) + current.rules,
                selectedType = "IP-CIDR",
                rulePayload = "8.8.8.0/24",
                payloadError = "请输入规则内容",
                selectedPolicy = "PROXY",
                noResolve = true,
                filterText = "example",
                isAdvancedMode = true,
                rawTextRules = "IP-CIDR,1.1.1.0/24,HK-01,no-resolve\nDOMAIN-SUFFIX,example.com,DIRECT",
                saveError = "分流规则保存失败",
            )
        }

        val restored = store.get("quick-rule:p1:HK-01", ProfileEditorDraft.RulesDraft::class.java)
        assertNotNull(restored)
        assertEquals(2, restored?.rules?.size)
        assertEquals("IP-CIDR", restored?.selectedType)
        assertEquals("8.8.8.0/24", restored?.rulePayload)
        assertEquals("请输入规则内容", restored?.payloadError)
        assertEquals("PROXY", restored?.selectedPolicy)
        assertTrue(restored?.noResolve == true)
        assertEquals("example", restored?.filterText)
        assertTrue(restored?.isAdvancedMode == true)
        assertEquals("IP-CIDR,1.1.1.0/24,HK-01,no-resolve\nDOMAIN-SUFFIX,example.com,DIRECT", restored?.rawTextRules)
        assertEquals("分流规则保存失败", restored?.saveError)
    }

    @Test
    fun proxiesDraft_preservesOuterListAndAll17InnerFormFieldsAndErrors() {
        val store = ProfileEditorDraftStore()
        val initialProxies =
            listOf(
                mapOf<String, Any>(
                    "name" to "HK-01",
                    "type" to "vmess",
                    "server" to "hk.example.com",
                    "port" to 443,
                    "uuid" to "11111111-1111-1111-1111-111111111111",
                    "cipher" to "auto",
                    "alterId" to 0,
                    "network" to "ws",
                    "ws-opts" to
                        mapOf(
                            "path" to "/ws",
                            "headers" to mapOf("Host" to "cdn.example.com"),
                        ),
                    "servername" to "sni.example.com",
                    "tls" to true,
                    "skip-cert-verify" to false,
                    "udp" to true,
                ),
            )
        val initial =
            ProfileEditorDraft.ProxiesDraft.fromLoaded(
                loadKey = "proxies:p1",
                profileId = "p1",
                initialProxies = initialProxies,
            )
        store.put(initial)

        val editedForm =
            ProxyFormDraft(
                name = "JP-Edited",
                type = "tuic",
                server = "jp.example.com",
                port = "8443",
                credential = "22222222-2222-2222-2222-222222222222",
                secondarySecret = "tuic-secret",
                username = "user-a",
                cipher = "chacha20-ietf-poly1305",
                alterId = "16",
                network = "grpc",
                wsPath = "/alt",
                wsHost = "alt.example.com",
                grpcServiceName = "grpc-svc",
                sni = "jp-sni.example.com",
                tlsEnabled = true,
                skipCertVerify = true,
                udpEnabled = false,
                fieldErrors = mapOf(ProxyFormField.PORT to "端口错误"),
                generalError = "表单校验失败",
            )
        store.update("proxies:p1", ProfileEditorDraft.ProxiesDraft::class.java) { current ->
            current.copy(
                nextRowId = 2L,
                filterText = "JP",
                editingRowId = 0L,
                isAddingNewProxy = false,
                activeProxyFormDraft = editedForm,
                saveError = "节点列表保存失败",
            )
        }

        val restored = store.get("proxies:p1", ProfileEditorDraft.ProxiesDraft::class.java)
        assertNotNull(restored)
        assertEquals(2L, restored?.nextRowId)
        assertEquals("JP", restored?.filterText)
        assertEquals(0L, restored?.editingRowId)
        assertFalse(restored?.isAddingNewProxy == true)
        assertEquals("节点列表保存失败", restored?.saveError)
        assertEquals(editedForm, restored?.activeProxyFormDraft)

        // 验证 fromInitialProxy 映射完整字段
        val mapped = ProxyFormDraft.fromInitialProxy(initialProxies.first())
        assertEquals("HK-01", mapped.name)
        assertEquals("vmess", mapped.type)
        assertEquals("hk.example.com", mapped.server)
        assertEquals("443", mapped.port)
        assertEquals("11111111-1111-1111-1111-111111111111", mapped.credential)
        assertEquals("auto", mapped.cipher)
        assertEquals("0", mapped.alterId)
        assertEquals("ws", mapped.network)
        assertEquals("/ws", mapped.wsPath)
        assertEquals("cdn.example.com", mapped.wsHost)
        assertEquals("sni.example.com", mapped.sni)
        assertTrue(mapped.tlsEnabled)
        assertFalse(mapped.skipCertVerify)
        assertTrue(mapped.udpEnabled)
    }

    @Test
    fun singleEntryStore_overwritesPreviousUnrelatedDraftToAvoidMemoryAccumulation() {
        val store = ProfileEditorDraftStore()
        store.put(
            ProfileEditorDraft.FileDraft(
                loadKey = "file:p1",
                profileId = "p1",
                initialContent = "old-yaml",
                content = "edited-yaml",
            ),
        )

        store.put(
            ProfileEditorDraft.RulesDraft.fromLoaded(
                loadKey = "rules:p2",
                profileId = "p2",
                initialRules = emptyList(),
                availablePolicies = listOf("DIRECT"),
            ),
        )

        assertNull(store.get("file:p1", ProfileEditorDraft.FileDraft::class.java))
        assertNotNull(store.get("rules:p2", ProfileEditorDraft.RulesDraft::class.java))
    }

    @Test
    fun resolveOrLoadProfileEditorDraft_skipsDiskLoadWhenDraftExistsAndClearsOldOnSwitch() =
        runTest {
            val store = ProfileEditorDraftStore()
            var loadCount = 0

            val first =
                resolveOrLoadProfileEditorDraft(
                    draftStore = store,
                    loadKey = "file:p1",
                    draftClass = ProfileEditorDraft.FileDraft::class.java,
                    loadData = {
                        loadCount++
                        "disk-v1"
                    },
                    createDraft = { content ->
                        ProfileEditorDraft.FileDraft(
                            loadKey = "file:p1",
                            profileId = "p1",
                            initialContent = content,
                        )
                    },
                )
            assertTrue(first.isSuccess)
            assertEquals(1, loadCount)

            store.update("file:p1", ProfileEditorDraft.FileDraft::class.java) {
                it.copy(content = "unsaved-edit")
            }

            // 模拟配置变更后重新进入宿主：应命中草稿且跳过磁盘加载
            val restored =
                resolveOrLoadProfileEditorDraft(
                    draftStore = store,
                    loadKey = "file:p1",
                    draftClass = ProfileEditorDraft.FileDraft::class.java,
                    loadData = {
                        loadCount++
                        "disk-v2"
                    },
                    createDraft = { content ->
                        ProfileEditorDraft.FileDraft(
                            loadKey = "file:p1",
                            profileId = "p1",
                            initialContent = content,
                        )
                    },
                )
            assertTrue(restored.isSuccess)
            assertEquals(1, loadCount)
            assertEquals("unsaved-edit", restored.getOrNull()?.content)

            // 切换至不相关弹窗：即使新加载失败，旧草稿也应被立即清理以释放内存
            val failedSwitch =
                resolveOrLoadProfileEditorDraft(
                    draftStore = store,
                    loadKey = "file:p2",
                    draftClass = ProfileEditorDraft.FileDraft::class.java,
                    loadData = {
                        loadCount++
                        throw IllegalStateException("磁盘读取失败")
                    },
                    createDraft = { content ->
                        ProfileEditorDraft.FileDraft(
                            loadKey = "file:p2",
                            profileId = "p2",
                            initialContent = content,
                        )
                    },
                )
            assertTrue(failedSwitch.isFailure)
            assertEquals(2, loadCount)
            assertNull(store.currentDraft())
        }

    @Test
    fun clearOperations_removeMatchingDraftByLoadKeyOrProfileId() {
        val store = ProfileEditorDraftStore()
        val colonProfileId = "p:7:with:colons"
        store.put(
            ProfileEditorDraft.RulesDraft.fromLoaded(
                loadKey = "quick-rule:$colonProfileId:HK-01",
                profileId = colonProfileId,
                initialRules = emptyList(),
                availablePolicies = listOf("DIRECT", "HK-01"),
                initialSelectedPolicy = "HK-01",
            ),
        )

        // 不匹配的 profileId 或 loadKey 不会误删当前草稿
        store.clear("quick-rule:other:HK-01")
        store.clearForProfile("other")
        assertNotNull(store.currentDraft())

        // 删除目标配置时按 profileId 清理
        store.clearForProfile(colonProfileId)
        assertNull(store.currentDraft())

        // 按 loadKey 精确清理
        store.put(
            ProfileEditorDraft.FileDraft(
                loadKey = "file:p1",
                profileId = "p1",
                initialContent = "port: 7890",
            ),
        )
        store.clear("file:p1")
        assertNull(store.currentDraft())
    }
}
