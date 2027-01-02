package com.clashflux.android.core

import com.clashflux.android.data.PerAppMode

/**
 * 纯 Kotlin 分应用 VPN 规则规划：当白名单为空或所有允许包名均绑定失败时，回退为仅排除自身应用。
 */
internal sealed interface PerAppProxyPlan {
    data class DisallowPackages(
        val packages: List<String>,
    ) : PerAppProxyPlan

    data class AllowPackagesWithFallback(
        val allowedPackages: List<String>,
        val fallbackDisallowedSelf: String,
    ) : PerAppProxyPlan
}

internal fun resolvePerAppProxyPlan(
    mode: PerAppMode,
    selectedPackages: Set<String>,
    selfPackageName: String,
): PerAppProxyPlan =
    when (mode) {
        PerAppMode.ALL -> {
            PerAppProxyPlan.DisallowPackages(listOf(selfPackageName))
        }

        PerAppMode.BYPASS_SELECTED -> {
            PerAppProxyPlan.DisallowPackages(
                buildList {
                    add(selfPackageName)
                    selectedPackages.filter { it != selfPackageName }.forEach { add(it) }
                },
            )
        }

        PerAppMode.PROXY_SELECTED -> {
            val allowed = selectedPackages.filter { it != selfPackageName }
            if (allowed.isEmpty()) {
                PerAppProxyPlan.DisallowPackages(listOf(selfPackageName))
            } else {
                PerAppProxyPlan.AllowPackagesWithFallback(
                    allowedPackages = allowed,
                    fallbackDisallowedSelf = selfPackageName,
                )
            }
        }
    }

internal fun applyPerAppProxyPlan(
    plan: PerAppProxyPlan,
    addDisallowed: (String) -> Boolean,
    addAllowed: (String) -> Boolean,
) {
    when (plan) {
        is PerAppProxyPlan.DisallowPackages -> {
            plan.packages.forEach { addDisallowed(it) }
        }

        is PerAppProxyPlan.AllowPackagesWithFallback -> {
            var addedAny = false
            plan.allowedPackages.forEach { pkg ->
                if (addAllowed(pkg)) {
                    addedAny = true
                }
            }
            if (!addedAny) {
                addDisallowed(plan.fallbackDisallowedSelf)
            }
        }
    }
}
