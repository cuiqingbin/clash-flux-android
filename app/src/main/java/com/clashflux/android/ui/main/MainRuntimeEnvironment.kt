package com.clashflux.android.ui.main

import com.clashflux.android.core.MihomoControllerClient
import com.clashflux.android.core.YamlProxyGroupParser
import com.clashflux.android.data.AppSettings
import com.clashflux.android.data.PerAppMode
import com.clashflux.android.data.ThemeMode
import com.clashflux.android.data.VpnRouteSnapshot
import com.clashflux.android.model.ClashRule
import com.clashflux.android.model.ConnectionItem
import com.clashflux.android.model.ConnectionStatus
import com.clashflux.android.model.LogEntry
import com.clashflux.android.model.Profile
import com.clashflux.android.model.ProxyGroup
import com.clashflux.android.model.ProxyMode
import com.clashflux.android.model.TrafficStats
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow

/**
 * VPN 服务状态流、错误通知与启停控制窄接口。
 */
interface VpnServiceEnvironment {
    val serviceState: StateFlow<ConnectionStatus>
    val appliedRouteSnapshot: StateFlow<VpnRouteSnapshot?>
    val serviceErrors: StateFlow<String?>
    val isVpnRunning: Boolean

    fun clearServiceError()

    fun ensureTotalTrafficLoaded()

    fun startVpn()

    fun stopVpn()

    fun restartVpn()
}

/**
 * Mihomo 内核初始化、配置加载、设置热更新与 Geo 数据库更新窄接口。
 */
interface CoreControlEnvironment {
    suspend fun initCore()

    suspend fun loadCoreConfig(path: String): Boolean

    fun lastCoreLoadError(): String? = null

    suspend fun applySettingsUpdate(settings: AppSettings): Boolean

    /**
     * 应用运行时设置并在热更新失败时至多执行一次配置回退重载。
     *
     * 默认实现兼容仅覆写单参 [applySettingsUpdate] 的环境实现：当热更新失败且存在有效
     * [fallbackConfigPath] 时回退调用一次 [loadCoreConfig]；由内核层统一负责回退重载的实现
     * 可直接覆写本方法以避免双重重载。
     */
    suspend fun applySettingsUpdate(
        settings: AppSettings,
        fallbackConfigPath: String?,
    ): Boolean {
        if (applySettingsUpdate(settings)) return true
        return if (!fallbackConfigPath.isNullOrBlank()) {
            loadCoreConfig(fallbackConfigPath)
        } else {
            false
        }
    }

    suspend fun updateGeoDatabase(): Boolean
}

/**
 * 代理组查询、选择器持久化与节点切换窄接口。
 */
interface ProxyControlEnvironment {
    fun getSelectorChoice(groupName: String): String?

    fun putSelectorChoice(
        groupName: String,
        nodeName: String,
    )

    fun patchNativeSelector(
        groupName: String,
        nodeName: String,
    ): Boolean

    suspend fun queryLiveProxies(): Map<String, MihomoControllerClient.LiveProxyInfo>?

    suspend fun queryNativeGroupNames(): List<String>

    suspend fun queryNativeGroupSnapshot(groupName: String): YamlProxyGroupParser.BridgeGroupSnapshot?

    suspend fun selectControllerProxy(
        groupName: String,
        nodeName: String,
    ): Boolean
}

/**
 * 代理组与单节点延迟测速探针窄接口。
 */
interface ProxyDelayEnvironment {
    suspend fun isControllerReachable(): Boolean = false

    suspend fun testControllerGroupDelay(groupName: String): Map<String, Int>?

    suspend fun testControllerProxyDelay(proxyName: String): MihomoControllerClient.ProxyDelayResult

    suspend fun nativeHealthCheckGroup(groupName: String): Map<String, Int>

    suspend fun measureDirectHttpDelay(): Int

    suspend fun measureTcpConnectDelay(
        host: String,
        port: Int,
    ): Int
}

/**
 * 活跃连接查询与关闭控制窄接口。
 */
interface ConnectionControlEnvironment {
    suspend fun getLiveConnections(): List<ConnectionItem>?

    suspend fun closeControllerConnection(id: String): Boolean

    suspend fun closeAllControllerConnections(): Boolean
}

/**
 * 内核日志事件流窄接口。
 */
interface LogStreamEnvironment {
    val logEvents: Flow<LogEntry>
}

/**
 * 轻量级 UI 反馈提示窄接口。
 */
interface UiFeedbackEnvironment {
    suspend fun showToast(
        message: String,
        long: Boolean = false,
    )
}

/**
 * 聚合全部领域窄接口的主运行时环境契约，兼容既有调用方与测试夹具，
 * 使 [MainCoordinator] 可在纯 JVM 环境下无框架依赖完成单元测试。
 */
interface MainRuntimeEnvironment :
    VpnServiceEnvironment,
    CoreControlEnvironment,
    ProxyControlEnvironment,
    ProxyDelayEnvironment,
    ConnectionControlEnvironment,
    LogStreamEnvironment,
    UiFeedbackEnvironment

/**
 * 用户暂停仪表盘实时遥测时冻结的流量快照。
 */
data class TelemetrySnapshot(
    val currentSpeed: TrafficStats,
    val sessionTraffic: TrafficStats,
    val totalTraffic: TrafficStats,
    val speedHistory: List<TrafficStats>,
)

/**
 * 主界面与协调层共享的公开状态流与交互契约，用于通过接口委托消除 ViewModel 转发样板。
 */
interface MainCoordinatorApi {
    val status: StateFlow<ConnectionStatus>
    val settingsState: StateFlow<AppSettings>
    val selectedMode: StateFlow<ProxyMode>
    val profiles: StateFlow<List<Profile>>
    val proxyGroups: StateFlow<List<ProxyGroup>>
    val connections: StateFlow<List<ConnectionItem>>
    val isConnectionsPaused: StateFlow<Boolean>
    val isTelemetryPaused: StateFlow<Boolean>
    val pausedTelemetrySnapshot: StateFlow<TelemetrySnapshot?>
    val logs: StateFlow<List<LogEntry>>
    val isAddingProfile: StateFlow<Boolean>
    val busyProfileIds: StateFlow<Set<String>>
    val isUpdatingGeo: StateFlow<Boolean>
    val hasPendingVpnRestart: StateFlow<Boolean>

    fun setConnectionsMonitoringActive(active: Boolean)

    fun setLogsMonitoringActive(active: Boolean)

    fun setConnectionsPaused(paused: Boolean)

    fun toggleConnectionsPaused()

    fun setTelemetryPaused(
        paused: Boolean,
        snapshot: TelemetrySnapshot? = null,
    )

    fun toggleTelemetryPaused(snapshot: TelemetrySnapshot)

    fun startVpnService()

    fun stopVpnService()

    fun restartVpnIfRunning()

    fun cancelConnecting()

    fun setProxyMode(mode: ProxyMode)

    fun setAllowLan(enabled: Boolean)

    fun setIpv6Enabled(enabled: Boolean)

    fun setLogLevel(level: String)

    fun setStartOnBoot(enabled: Boolean)

    fun setBypassLan(enabled: Boolean)

    fun setAutoUpdateProfiles(enabled: Boolean)

    suspend fun setProxyPorts(
        mixedPort: Int,
        httpPort: Int,
        socksPort: Int,
    ): Result<Unit>

    fun updateGeoDatabase()

    fun setPerAppMode(mode: PerAppMode)

    fun togglePerAppPackage(packageName: String)

    fun setPerAppPackages(packages: Set<String>)

    fun setHideSystemApps(hide: Boolean)

    fun setThemeMode(mode: ThemeMode)

    fun setDynamicColor(enabled: Boolean)

    fun selectNode(
        groupName: String,
        nodeName: String,
    )

    fun testGroupDelay(groupName: String)

    fun testNodeDelay(
        groupName: String,
        nodeName: String,
    )

    fun selectProfile(profileId: String)

    suspend fun addProfile(
        name: String,
        url: String,
    ): Result<Unit>

    suspend fun importLocalProfile(
        name: String,
        yamlText: String,
    ): Result<Unit>

    fun updateProfile(profileId: String)

    fun updateAllRemoteProfiles()

    fun editProfileInfo(
        profileId: String,
        name: String,
        url: String,
    )

    fun deleteProfile(profileId: String)

    suspend fun hasProfileBackup(profileId: String): Boolean

    suspend fun restoreProfileBackup(profileId: String): Boolean

    suspend fun loadProfileYaml(profileId: String): String

    suspend fun saveProfileYaml(
        profileId: String,
        content: String,
    ): Boolean

    suspend fun loadProfileRulesData(profileId: String): Pair<List<ClashRule>, List<String>>

    suspend fun saveProfileRules(
        profileId: String,
        rules: List<ClashRule>,
    ): Boolean

    suspend fun loadProfileProxies(profileId: String): List<Map<String, Any>>

    suspend fun saveProfileProxies(
        profileId: String,
        proxies: List<Map<String, Any>>,
    ): Boolean

    fun closeConnection(connectionId: String)

    fun closeAllConnections()

    fun clearLogs()
}
