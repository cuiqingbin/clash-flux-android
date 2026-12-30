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

/**
 * TUN 隧道路由与分应用规则构建器，负责根据 [AppSettings] 装配 [VpnService.Builder]。
 */
internal object VpnTunnelBuilder {

    private const val TAG = "ClashVpnService"

    fun configureBuilder(
        builder: VpnService.Builder,
        packageName: String,
        settings: AppSettings
    ): VpnService.Builder {
        builder
            .setSession("ClashFlux")
            .setBlocking(false)
            .setMtu(ClashVpnService.TUN_MTU)
            .addAddress(TunNetworkConfig.IPV4_ADDRESS, TunNetworkConfig.IPV4_PREFIX_LENGTH)
            .addDnsServer(TunNetworkConfig.IPV4_PORTAL)
            .allowBypass()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            builder.setMetered(false)
        }

        if (settings.bypassLan) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                builder.addRoute("0.0.0.0", 0)
                VpnRouteCalculator.ipv4ExcludeRoutesForBypass().forEach { route ->
                    runCatching {
                        builder.excludeRoute(IpPrefix(route.address, route.prefixLength))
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
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        builder.addRoute("::", 0)
                        VpnRouteCalculator.ipv6ExcludeRoutesForBypass().forEach { route ->
                            runCatching {
                                builder.excludeRoute(IpPrefix(route.address, route.prefixLength))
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
                Log.w(TAG, "Failed to add IPv6 to VPN: ${e.message}")
            }
        }

        applyPerAppProxyRules(builder, packageName, settings)
        return builder
    }

    private fun applyPerAppProxyRules(
        builder: VpnService.Builder,
        packageName: String,
        settings: AppSettings
    ) {
        val plan = resolvePerAppProxyPlan(
            mode = settings.perAppMode,
            selectedPackages = settings.perAppPackages,
            selfPackageName = packageName
        )
        applyPerAppProxyPlan(
            plan = plan,
            addDisallowed = { pkg -> runCatching { builder.addDisallowedApplication(pkg) }.isSuccess },
            addAllowed = { pkg -> runCatching { builder.addAllowedApplication(pkg) }.isSuccess }
        )
    }
}

/**
 * VPN 前台服务通知渠道与通知构造辅助组件。
 */
internal object VpnNotificationHelper {

    fun createNotificationChannel(context: Context) {
        val channel = NotificationChannel(
            ClashVpnService.CHANNEL_ID,
            "ClashFlux VPN 服务",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "显示当前代理连接状态与流量"
        }
        val manager = context.getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(channel)
    }

    fun updateForegroundNotification(context: Context, title: String, content: String) {
        val manager = context.getSystemService(NotificationManager::class.java)
        runCatching {
            manager.notify(ClashVpnService.NOTIFICATION_ID, buildNotification(context, title, content))
        }
    }

    fun buildNotification(context: Context, title: String, content: String): Notification {
        val openAppIntent = PendingIntent.getActivity(
            context,
            0,
            Intent(context, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val stopIntent = PendingIntent.getService(
            context,
            1,
            Intent(context, ClashVpnService::class.java).apply { action = ClashVpnService.ACTION_STOP },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        return NotificationCompat.Builder(context, ClashVpnService.CHANNEL_ID)
            .setContentTitle("ClashFlux: $title")
            .setContentText(content)
            .setSmallIcon(R.drawable.ic_qs_tile)
            .setContentIntent(openAppIntent)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "断开连接", stopIntent)
            .setOngoing(true)
            .build()
    }
}
