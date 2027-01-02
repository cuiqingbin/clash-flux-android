package com.clashflux.android.ui.main

import android.app.Application
import android.content.Context
import android.content.pm.ApplicationInfo
import android.util.Log
import android.widget.Toast
import androidx.compose.ui.graphics.ImageBitmap
import androidx.lifecycle.AndroidViewModel
import com.clashflux.android.core.ClashVpnService
import com.clashflux.android.data.ProfileRepository
import com.clashflux.android.data.SettingsRepository
import com.clashflux.android.ui.profiles.ProfileEditorDraftStore
import com.clashflux.android.ui.settings.PerAppIconCache
import com.clashflux.android.ui.settings.PerAppInstalledAppsCache
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

internal class MainViewModelDelegate(
    private val coordinator: MainCoordinator,
    autoStart: Boolean = true,
) : MainCoordinatorApi by coordinator {
    init {
        if (autoStart) {
            coordinator.start(autoLoadSavedProfiles = true)
        }
    }
}

class MainViewModel private constructor(
    application: Application,
    private val coordinatorScope: CoroutineScope,
    delegate: MainViewModelDelegate,
) : AndroidViewModel(application),
    MainCoordinatorApi by delegate {
    private class RuntimeBundle(
        val scope: CoroutineScope,
        val delegate: MainViewModelDelegate,
    )

    private constructor(
        application: Application,
        bundle: RuntimeBundle,
    ) : this(
        application = application,
        coordinatorScope = bundle.scope,
        delegate = bundle.delegate,
    )

    constructor(application: Application) : this(
        application = application,
        bundle = createRuntimeBundle(application.applicationContext),
    )

    val currentSpeed = ClashVpnService.currentSpeed
    val sessionTraffic = ClashVpnService.sessionTraffic
    val totalTraffic = ClashVpnService.totalTraffic
    val connectedDurationSeconds = ClashVpnService.connectedDurationSeconds
    val speedHistory = ClashVpnService.speedHistory
    val appliedRouteSnapshot = ClashVpnService.appliedRouteSnapshot

    // 跨配置变更存活的独立配置编辑草稿存储
    val profileEditorDraftStore = ProfileEditorDraftStore()

    // 分应用代理已安装应用列表缓存（带短 TTL，避免页面退出重进重复全量 PackageManager IPC）
    val perAppAppsCache = PerAppInstalledAppsCache<Pair<String, ApplicationInfo>>()

    // 分应用代理图标有界并发加载与受控容量内存缓存（跨页面重进与配置变更复用，onCleared 统一释放）
    val perAppIconCache = PerAppIconCache<ImageBitmap>()

    override fun onCleared() {
        perAppAppsCache.invalidate()
        perAppIconCache.clear()
        profileEditorDraftStore.clearAll()
        coordinatorScope.cancel()
        super.onCleared()
    }

    companion object {
        private const val TAG = "MainViewModel"

        private fun createRuntimeBundle(appContext: Context): RuntimeBundle {
            lateinit var scope: CoroutineScope
            val exceptionHandler =
                CoroutineExceptionHandler { _, throwable ->
                    if (throwable is CancellationException) return@CoroutineExceptionHandler
                    Log.e(TAG, "Uncaught coroutine exception in MainCoordinator", throwable)
                    scope.launch(Dispatchers.Main) {
                        Toast
                            .makeText(
                                appContext,
                                "操作失败: ${throwable.message ?: "未知错误"}",
                                Toast.LENGTH_SHORT,
                            ).show()
                    }
                }
            scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate + exceptionHandler)
            val coordinator =
                MainCoordinator(
                    scope = scope,
                    ioDispatcher = Dispatchers.IO,
                    settingsStore = SettingsRepository.getInstance(appContext),
                    profileStore = ProfileRepository.getInstance(appContext),
                    env = AndroidMainRuntimeEnvironment(appContext),
                )
            return RuntimeBundle(
                scope = scope,
                delegate = MainViewModelDelegate(coordinator, autoStart = true),
            )
        }
    }
}
