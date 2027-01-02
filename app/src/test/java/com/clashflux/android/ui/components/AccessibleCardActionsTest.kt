package com.clashflux.android.ui.components

import androidx.compose.ui.Modifier
import androidx.compose.ui.node.ModifierNodeElement
import androidx.compose.ui.node.SemanticsModifierNode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsConfiguration
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AccessibleCardActionsTest {
    private fun Modifier.collectSemanticsConfiguration(): SemanticsConfiguration {
        val configuration = SemanticsConfiguration()
        foldIn(Unit) { _, element ->
            if (element is ModifierNodeElement<*>) {
                val node = element.create()
                if (node is SemanticsModifierNode) {
                    with(node) {
                        configuration.applySemantics()
                    }
                }
            }
        }
        return configuration
    }

    @Test
    fun `accessibleCardLongPressAction binds custom action label and callback without click semantics`() {
        var actionCount = 0
        val modifier =
            Modifier.accessibleCardLongPressAction(
                actionLabel = "删除订阅",
                onAction = { actionCount++ },
            )

        val semantics = modifier.collectSemanticsConfiguration()
        val customActions = semantics.getOrNull(SemanticsActions.CustomActions)
        assertNotNull(customActions)
        assertEquals(1, customActions?.size)
        val action = customActions?.single()
        assertEquals("删除订阅", action?.label)
        assertTrue(action?.action?.invoke() == true)
        assertEquals(1, actionCount)

        // 长按卡片不伪造点击动作或按钮角色
        assertNull(semantics.getOrNull(SemanticsActions.OnClick))
        assertNull(semantics.getOrNull(SemanticsProperties.Role))
    }

    @Test
    fun `accessibleCardClickAndLongPress binds custom action optional selected and stateDescription`() {
        var clickCount = 0
        var longClickCount = 0
        val modifier =
            Modifier.accessibleCardClickAndLongPress(
                onClickLabel = "切换节点",
                onLongClickLabel = "查看详情",
                onClick = { clickCount++ },
                onLongClick = { longClickCount++ },
                role = Role.RadioButton,
                selected = true,
                stateDescription = "已选中",
            )

        val semantics = modifier.collectSemanticsConfiguration()
        assertEquals(true, semantics.getOrNull(SemanticsProperties.Selected))
        assertEquals("已选中", semantics.getOrNull(SemanticsProperties.StateDescription))

        val customActions = semantics.getOrNull(SemanticsActions.CustomActions)
        assertNotNull(customActions)
        assertEquals(1, customActions?.size)
        val customAction = customActions?.single()
        assertEquals("查看详情", customAction?.label)
        assertTrue(customAction?.action?.invoke() == true)
        assertEquals(1, longClickCount)
        assertEquals(0, clickCount)

        // 未传可选参数时不写入 Selected 与 StateDescription
        val minimalSemantics =
            Modifier
                .accessibleCardClickAndLongPress(
                    onClickLabel = "打开",
                    onLongClickLabel = "更多操作",
                    onClick = {},
                    onLongClick = {},
                ).collectSemanticsConfiguration()
        assertNull(minimalSemantics.getOrNull(SemanticsProperties.Selected))
        assertNull(minimalSemantics.getOrNull(SemanticsProperties.StateDescription))
        assertEquals(
            "更多操作",
            minimalSemantics.getOrNull(SemanticsActions.CustomActions)?.single()?.label,
        )
    }
}
