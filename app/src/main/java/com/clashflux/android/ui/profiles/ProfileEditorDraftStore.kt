package com.clashflux.android.ui.profiles

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.lifecycle.viewmodel.compose.LocalViewModelStoreOwner
import androidx.lifecycle.viewmodel.compose.viewModel
import com.clashflux.android.MainActivity
import com.clashflux.android.model.ClashRule
import com.clashflux.android.ui.main.MainViewModel

/**
 * 节点详情子表单草稿，覆盖 ProxyDetailEditDialog 全部 17 个字段与校验错误状态。
 */
internal data class ProxyFormDraft(
    val name: String = "",
    val type: String = "vless",
    val server: String = "",
    val port: String = "443",
    val credential: String = "",
    val secondarySecret: String = "",
    val username: String = "",
    val cipher: String = "aes-256-gcm",
    val alterId: String = "0",
    val network: String = "tcp",
    val wsPath: String = "",
    val wsHost: String = "",
    val grpcServiceName: String = "",
    val sni: String = "",
    val tlsEnabled: Boolean = false,
    val skipCertVerify: Boolean = false,
    val udpEnabled: Boolean = true,
    val fieldErrors: Map<ProxyFormField, String> = emptyMap(),
    val generalError: String? = null,
) {
    fun toFormInput(): ProxyFormInput =
        ProxyFormInput(
            name = name,
            type = type,
            server = server,
            port = port,
            credential = credential,
            secondarySecret = secondarySecret,
            username = username,
            cipher = cipher,
            alterId = alterId,
            network = network,
            wsPath = wsPath,
            wsHost = wsHost,
            grpcServiceName = grpcServiceName,
            sni = sni,
            tlsEnabled = tlsEnabled,
            skipCertVerify = skipCertVerify,
            udpEnabled = udpEnabled,
        )

    companion object {
        fun fromInitialProxy(initialProxy: Map<String, Any>?): ProxyFormDraft {
            val initialType = initialProxy?.get("type")?.toString()?.lowercase() ?: "vless"
            val initialWsOpts = initialProxy?.get("ws-opts") as? Map<*, *>
            val initialWsHeaders = initialWsOpts?.get("headers") as? Map<*, *>
            val initialGrpcOpts = initialProxy?.get("grpc-opts") as? Map<*, *>

            val initialCredential =
                when (initialType) {
                    "tuic", "vless", "vmess" -> {
                        initialProxy?.get("uuid")?.toString() ?: ""
                    }

                    else -> {
                        initialProxy?.get("password")?.toString()
                            ?: initialProxy?.get("uuid")?.toString()
                            ?: ""
                    }
                }

            return ProxyFormDraft(
                name = initialProxy?.get("name")?.toString() ?: "",
                type = initialType,
                server = initialProxy?.get("server")?.toString() ?: "",
                port = initialProxy?.get("port")?.toString() ?: defaultPortForType(initialType).toString(),
                credential = initialCredential,
                secondarySecret = if (initialType == "tuic") initialProxy?.get("password")?.toString() ?: "" else "",
                username = initialProxy?.get("username")?.toString() ?: "",
                cipher =
                    initialProxy?.get("cipher")?.toString()
                        ?: if (initialType == "vmess") "auto" else "aes-256-gcm",
                alterId = initialProxy?.get("alterId")?.toString() ?: "0",
                network = initialProxy?.get("network")?.toString()?.lowercase() ?: "tcp",
                wsPath = initialWsOpts?.get("path")?.toString() ?: "",
                wsHost = (initialWsHeaders?.get("Host") ?: initialWsHeaders?.get("host"))?.toString() ?: "",
                grpcServiceName = initialGrpcOpts?.get("grpc-service-name")?.toString() ?: "",
                sni =
                    initialProxy?.get("servername")?.toString()
                        ?: initialProxy?.get("sni")?.toString()
                        ?: "",
                tlsEnabled =
                    (initialProxy?.get("tls") as? Boolean)
                        ?: (initialType in setOf("trojan", "hysteria2", "tuic")),
                skipCertVerify = (initialProxy?.get("skip-cert-verify") as? Boolean) ?: false,
                udpEnabled = (initialProxy?.get("udp") as? Boolean) ?: true,
            )
        }
    }
}

/**
 * 大型异步配置编辑器的结构化内存草稿模型。
 */
internal sealed interface ProfileEditorDraft {
    val loadKey: String
    val profileId: String
    val saveError: String?

    fun withSaveError(saveError: String?): ProfileEditorDraft

    data class FileDraft(
        override val loadKey: String,
        override val profileId: String,
        val initialContent: String,
        val content: String = initialContent,
        val forceEditLargeFile: Boolean = false,
        override val saveError: String? = null,
    ) : ProfileEditorDraft {
        override fun withSaveError(saveError: String?): FileDraft = copy(saveError = saveError)
    }

    data class RulesDraft(
        override val loadKey: String,
        override val profileId: String,
        val initialRules: List<ClashRule>,
        val availablePolicies: List<String>,
        val rules: List<ClashRule> = initialRules,
        val selectedType: String = "DOMAIN-SUFFIX",
        val rulePayload: String = "",
        val payloadError: String? = null,
        val selectedPolicy: String = availablePolicies.firstOrNull() ?: "DIRECT",
        val noResolve: Boolean = false,
        val filterText: String = "",
        val isAdvancedMode: Boolean = false,
        val rawTextRules: String = "",
        override val saveError: String? = null,
    ) : ProfileEditorDraft {
        override fun withSaveError(saveError: String?): RulesDraft = copy(saveError = saveError)

        companion object {
            fun fromLoaded(
                loadKey: String,
                profileId: String,
                initialRules: List<ClashRule>,
                availablePolicies: List<String>,
                initialSelectedPolicy: String? = null,
            ): RulesDraft {
                val resolvedPolicy =
                    initialSelectedPolicy?.takeIf { availablePolicies.contains(it) }
                        ?: availablePolicies.firstOrNull()
                        ?: "DIRECT"
                return RulesDraft(
                    loadKey = loadKey,
                    profileId = profileId,
                    initialRules = initialRules,
                    availablePolicies = availablePolicies,
                    rules = initialRules,
                    selectedPolicy = resolvedPolicy,
                )
            }
        }
    }

    data class ProxiesDraft(
        override val loadKey: String,
        override val profileId: String,
        val nextRowId: Long,
        val proxyItems: List<EditableProxyItem>,
        val filterText: String = "",
        val editingRowId: Long? = null,
        val isAddingNewProxy: Boolean = false,
        val activeProxyFormDraft: ProxyFormDraft? = null,
        override val saveError: String? = null,
    ) : ProfileEditorDraft {
        override fun withSaveError(saveError: String?): ProxiesDraft = copy(saveError = saveError)

        companion object {
            fun fromLoaded(
                loadKey: String,
                profileId: String,
                initialProxies: List<Map<String, Any>>,
            ): ProxiesDraft =
                ProxiesDraft(
                    loadKey = loadKey,
                    profileId = profileId,
                    nextRowId = initialProxies.size.toLong(),
                    proxyItems =
                        initialProxies.mapIndexed { idx, map ->
                            toEditableProxyItem(rowId = idx.toLong(), map = map)
                        },
                )
        }
    }
}

/**
 * 托管在 ViewModel 上的独立内存草稿存储。
 *
 * 同一时刻仅保留当前活跃弹窗的一条草稿，避免大型 YAML/规则/节点对象在内存中累积，
 * 同时也避免将大对象写入 Android Bundle 触发 TransactionTooLargeException。
 */
class ProfileEditorDraftStore {
    private val lock = Any()
    private var activeDraft: ProfileEditorDraft? = null

    internal fun currentDraft(): ProfileEditorDraft? = synchronized(lock) { activeDraft }

    internal fun <D : ProfileEditorDraft> get(
        loadKey: String,
        draftClass: Class<D>,
    ): D? =
        synchronized(lock) {
            val current = activeDraft
            if (current != null && current.loadKey == loadKey && draftClass.isInstance(current)) {
                draftClass.cast(current)
            } else {
                null
            }
        }

    internal fun put(draft: ProfileEditorDraft) {
        synchronized(lock) {
            activeDraft = draft
        }
    }

    internal fun <D : ProfileEditorDraft> update(
        loadKey: String,
        draftClass: Class<D>,
        transform: (D) -> D,
    ): D? =
        synchronized(lock) {
            val current = activeDraft
            if (current != null && current.loadKey == loadKey && draftClass.isInstance(current)) {
                val updated = transform(draftClass.cast(current)!!)
                activeDraft = updated
                updated
            } else {
                null
            }
        }

    internal fun updateSaveError(
        loadKey: String,
        saveError: String?,
    ): ProfileEditorDraft? =
        synchronized(lock) {
            val current = activeDraft
            if (current != null && current.loadKey == loadKey) {
                val updated = current.withSaveError(saveError)
                activeDraft = updated
                updated
            } else {
                null
            }
        }

    fun clear(loadKey: String) {
        synchronized(lock) {
            if (activeDraft?.loadKey == loadKey) {
                activeDraft = null
            }
        }
    }

    fun clearForProfile(profileId: String) {
        synchronized(lock) {
            if (activeDraft?.profileId == profileId) {
                activeDraft = null
            }
        }
    }

    fun clearAll() {
        synchronized(lock) {
            activeDraft = null
        }
    }
}

/**
 * 优先从草稿存储恢复已加载草稿；若不存在则清理旧条目后从磁盘加载并缓存新草稿。
 */
internal suspend fun <T, D : ProfileEditorDraft> resolveOrLoadProfileEditorDraft(
    draftStore: ProfileEditorDraftStore,
    loadKey: String,
    draftClass: Class<D>,
    loadData: suspend () -> T,
    createDraft: (T) -> D,
): Result<D> {
    draftStore.get(loadKey, draftClass)?.let { existing ->
        return Result.success(existing)
    }
    draftStore.clearAll()
    return loadProfileEditorData(loadData).map { loaded ->
        createDraft(loaded).also(draftStore::put)
    }
}

/**
 * 在主界面宿主（MainActivity）中复用 MainViewModel 持有的草稿存储，
 * 在独立组件测试环境下回退到局部内存实例，避免意外触发 MainViewModel 初始化副作用。
 */
@Composable
internal fun rememberProfileEditorDraftStore(): ProfileEditorDraftStore {
    val owner = LocalViewModelStoreOwner.current
    val fallbackStore = remember { ProfileEditorDraftStore() }
    return if (owner is MainActivity) {
        viewModel<MainViewModel>(viewModelStoreOwner = owner).profileEditorDraftStore
    } else {
        fallbackStore
    }
}
