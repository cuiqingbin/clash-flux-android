package com.clashflux.android.core

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.IpPrefix
import android.net.VpnService
import android.os.Build
import android.util.Log
import androidx.core.app.NotificationCompat
import com.clashflux.android.MainActivity
import com.clashflux.android.R
import com.clashflux.android.data.AppSettings
import java.net.InetAddress

internal interface VpnBuilderAdapter {
    fun setSession(session: String)

    fun setBlocking(blocking: Boolean)

    fun setMtu(mtu: Int)

    fun addAddress(
        address: String,
        prefixLength: Int,
    )

    fun addDnsServer(address: String)

    fun allowBypass()

    fun setMetered(isMetered: Boolean)

    fun addRoute(
        address: String,
        prefixLength: Int,
    )

    fun addRoute(
        address: InetAddress,
        prefixLength: Int,
    )

    fun excludeRoute(
        address: InetAddress,
        prefixLength: Int,
    )

    fun addDisallowedApplication(packageName: String)

    fun addAllowedApplication(packageName: String)
}

private class AndroidVpnBuilderAdapter(
    private val builder: VpnService.Builder,
) : VpnBuilderAdapter {
    override fun setSession(session: String) {
        builder.setSession(session)
    }

    override fun setBlocking(blocking: Boolean) {
        builder.setBlocking(blocking)
    }

    override fun setMtu(mtu: Int) {
        builder.setMtu(mtu)
    }

    override fun addAddress(
        address: String,
        prefixLength: Int,
    ) {
        builder.addAddress(address, prefixLength)
    }

    override fun addDnsServer(address: String) {
        builder.addDnsServer(address)
    }

    override fun allowBypass() {
        builder.allowBypass()
    }

    override fun setMetered(isMetered: Boolean) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            builder.setMetered(isMetered)
        }
    }

    override fun addRoute(
        address: String,
        prefixLength: Int,
    ) {
        builder.addRoute(address, prefixLength)
    }

    override fun addRoute(
        address: InetAddress,
        prefixLength: Int,
    ) {
        builder.addRoute(address, prefixLength)
    }

    override fun excludeRoute(
        address: InetAddress,
        prefixLength: Int,
    ) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            builder.excludeRoute(IpPrefix(address, prefixLength))
        }
    }

    override fun addDisallowedApplication(packageName: String) {
        builder.addDisallowedApplication(packageName)
    }

    override fun addAllowedApplication(packageName: String) {
        builder.addAllowedApplication(packageName)
    }
}

/**
 * TUN 隧道路由与分应用规则构建器，负责根据 [AppSettings] 装配 [VpnService.Builder]。
 */
internal object VpnTunnelBuilder {
    private const val TAG = "ClashVpnService"

    fun configureBuilder(
        builder: VpnService.Builder,
        packageName: String,
        settings: AppSettings,
    ): VpnService.Builder {
        configureBuilder(
            builder = AndroidVpnBuilderAdapter(builder),
            packageName = packageName,
            settings = settings,
        )
        return builder
    }

    internal fun configureBuilder(
        builder: VpnBuilderAdapter,
        packageName: String,
        settings: AppSettings,
        sdkInt: Int = Build.VERSION.SDK_INT,
        logWarning: (String) -> Unit = { message -> Log.w(TAG, message) },
    ) {
        builder.setSession("ClashFlux")
        builder.setBlocking(false)
        builder.setMtu(ClashVpnService.TUN_MTU)
        builder.addAddress(TunNetworkConfig.IPV4_ADDRESS, TunNetworkConfig.IPV4_PREFIX_LENGTH)
        builder.addDnsServer(TunNetworkConfig.IPV4_PORTAL)
        builder.allowBypass()

        if (sdkInt >= Build.VERSION_CODES.Q) {
            builder.setMetered(false)
        }

        if (settings.bypassLan) {
            if (sdkInt >= Build.VERSION_CODES.TIRAMISU) {
                builder.addRoute("0.0.0.0", 0)
                VpnRouteCalculator.ipv4ExcludeRoutesForBypass().forEach { route ->
                    runCatching {
                        builder.excludeRoute(route.address, route.prefixLength)
                    }
                }
            } else {
                // Android 8-12 lacks excludeRoute(): add complement public CIDRs + TUN DNS subnet
                VpnRouteCalculator.ipv4IncludeRoutesForLegacyBypass().forEach { route ->
                    builder.addRoute(route.address, route.prefixLength)
                }
            }
        } else {
            builder.addRoute("0.0.0.0", 0)
        }

        if (settings.ipv6Enabled) {
            try {
                builder.addAddress(TunNetworkConfig.IPV6_ADDRESS, TunNetworkConfig.IPV6_PREFIX_LENGTH)
                builder.addDnsServer(TunNetworkConfig.IPV6_PORTAL)
                if (settings.bypassLan) {
                    if (sdkInt >= Build.VERSION_CODES.TIRAMISU) {
                        builder.addRoute("::", 0)
                        VpnRouteCalculator.ipv6ExcludeRoutesForBypass().forEach { route ->
                            runCatching {
                                builder.excludeRoute(route.address, route.prefixLength)
                            }
                        }
                    } else {
                        VpnRouteCalculator.ipv6IncludeRoutesForLegacyBypass().forEach { route ->
                            builder.addRoute(route.address, route.prefixLength)
                        }
                    }
                } else {
                    builder.addRoute("::", 0)
                }
            } catch (e: Exception) {
                logWarning("Failed to add IPv6 to VPN: ${e.message}")
            }
        }

        applyPerAppProxyRules(builder, packageName, settings)
    }

    private fun applyPerAppProxyRules(
        builder: VpnBuilderAdapter,
        packageName: String,
        settings: AppSettings,
    ) {
        val plan =
            resolvePerAppProxyPlan(
                mode = settings.perAppMode,
                selectedPackages = settings.perAppPackages,
                selfPackageName = packageName,
            )
        applyPerAppProxyPlan(
            plan = plan,
            addDisallowed = { pkg -> runCatching { builder.addDisallowedApplication(pkg) }.isSuccess },
            addAllowed = { pkg -> runCatching { builder.addAllowedApplication(pkg) }.isSuccess },
        )
    }
}

/**
 * VPN 前台服务通知渠道与通知构造辅助组件。
 */
internal object VpnNotificationHelper {
    fun createNotificationChannel(context: Context) {
        val channel =
            NotificationChannel(
                ClashVpnService.CHANNEL_ID,
                "ClashFlux VPN 服务",
                NotificationManager.IMPORTANCE_LOW,
            ).apply {
                description = "显示当前代理连接状态与流量"
            }
        val manager = context.getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(channel)
    }

    fun updateForegroundNotification(
        context: Context,
        title: String,
        content: String,
    ) {
        val manager = context.getSystemService(NotificationManager::class.java)
        runCatching {
            manager.notify(ClashVpnService.NOTIFICATION_ID, buildNotification(context, title, content))
        }
    }

    fun buildNotification(
        context: Context,
        title: String,
        content: String,
    ): Notification {
        val openAppIntent =
            PendingIntent.getActivity(
                context,
                0,
                Intent(context, MainActivity::class.java),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )

        val stopIntent =
            PendingIntent.getService(
                context,
                1,
                Intent(context, ClashVpnService::class.java).apply { action = ClashVpnService.ACTION_STOP },
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )

        return NotificationCompat
            .Builder(context, ClashVpnService.CHANNEL_ID)
            .setContentTitle("ClashFlux: $title")
            .setContentText(content)
            .setSmallIcon(R.drawable.ic_qs_tile)
            .setContentIntent(openAppIntent)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "断开连接", stopIntent)
            .setOngoing(true)
            .build()
    }
}
