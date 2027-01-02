package com.clashflux.android.core

import com.clashflux.android.data.PerAppMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class VpnPerAppProxyPlanTest {
    private val selfPkg = "com.clashflux.android"

    @Test
    fun `resolvePerAppProxyPlan builds expected plans across all modes`() {
        assertEquals(
            PerAppProxyPlan.DisallowPackages(listOf(selfPkg)),
            resolvePerAppProxyPlan(PerAppMode.ALL, setOf("com.example.a"), selfPkg),
        )

        assertEquals(
            PerAppProxyPlan.DisallowPackages(listOf(selfPkg, "com.example.a", "com.example.b")),
            resolvePerAppProxyPlan(
                PerAppMode.BYPASS_SELECTED,
                linkedSetOf(selfPkg, "com.example.a", "com.example.b"),
                selfPkg,
            ),
        )

        // 白名单为空或仅包含自身时回退为排除自身
        assertEquals(
            PerAppProxyPlan.DisallowPackages(listOf(selfPkg)),
            resolvePerAppProxyPlan(PerAppMode.PROXY_SELECTED, emptySet(), selfPkg),
        )
        assertEquals(
            PerAppProxyPlan.DisallowPackages(listOf(selfPkg)),
            resolvePerAppProxyPlan(PerAppMode.PROXY_SELECTED, setOf(selfPkg), selfPkg),
        )

        assertEquals(
            PerAppProxyPlan.AllowPackagesWithFallback(
                allowedPackages = listOf("com.example.a"),
                fallbackDisallowedSelf = selfPkg,
            ),
            resolvePerAppProxyPlan(
                PerAppMode.PROXY_SELECTED,
                linkedSetOf(selfPkg, "com.example.a"),
                selfPkg,
            ),
        )
    }

    @Test
    fun `applyPerAppProxyPlan applies disallow allow and fallback paths accurately`() {
        val disallowed = mutableListOf<String>()
        val allowed = mutableListOf<String>()

        applyPerAppProxyPlan(
            plan = PerAppProxyPlan.DisallowPackages(listOf(selfPkg, "com.example.bypass")),
            addDisallowed = { pkg ->
                disallowed.add(pkg)
                true
            },
            addAllowed = { pkg ->
                allowed.add(pkg)
                true
            },
        )
        assertEquals(listOf(selfPkg, "com.example.bypass"), disallowed)
        assertTrue(allowed.isEmpty())

        // 至少一个允许包成功时不触发回退排除
        disallowed.clear()
        allowed.clear()
        applyPerAppProxyPlan(
            plan = PerAppProxyPlan.AllowPackagesWithFallback(listOf("com.missing", "com.ok"), selfPkg),
            addDisallowed = { pkg ->
                disallowed.add(pkg)
                true
            },
            addAllowed = { pkg ->
                allowed.add(pkg)
                pkg == "com.ok"
            },
        )
        assertEquals(listOf("com.missing", "com.ok"), allowed)
        assertTrue(disallowed.isEmpty())

        // 全部允许包失败时回退至排除自身应用
        disallowed.clear()
        allowed.clear()
        applyPerAppProxyPlan(
            plan = PerAppProxyPlan.AllowPackagesWithFallback(listOf("com.missing1", "com.missing2"), selfPkg),
            addDisallowed = { pkg ->
                disallowed.add(pkg)
                true
            },
            addAllowed = { pkg ->
                allowed.add(pkg)
                false
            },
        )
        assertEquals(listOf("com.missing1", "com.missing2"), allowed)
        assertEquals(listOf(selfPkg), disallowed)
    }
}
