package com.clashflux.android.ui.components

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription

/**
 * Attaches an accessible custom action and optional touchscreen long-press gesture to a card
 * without registering a misleading no-op click action or fake clickable role.
 */
fun Modifier.accessibleCardLongPressAction(
    actionLabel: String,
    onAction: () -> Unit,
): Modifier =
    this
        .pointerInput(onAction) {
            detectTapGestures(
                onLongPress = { onAction() },
            )
        }.semantics {
            customActions =
                listOf(
                    CustomAccessibilityAction(label = actionLabel) {
                        onAction()
                        true
                    },
                )
        }

/**
 * Attaches primary click and secondary long-press actions with explicit TalkBack labels,
 * optional selection/state semantics, an explicit semantic [role], and a card-level custom
 * accessibility action for Switch Access and TalkBack local menus.
 */
@OptIn(ExperimentalFoundationApi::class)
fun Modifier.accessibleCardClickAndLongPress(
    onClickLabel: String,
    onLongClickLabel: String,
    onClick: () -> Unit,
    onLongClick: () -> Unit,
    role: Role? = Role.Button,
    selected: Boolean? = null,
    stateDescription: String? = null,
): Modifier =
    this
        .combinedClickable(
            role = role,
            onClick = onClick,
            onClickLabel = onClickLabel,
            onLongClick = onLongClick,
            onLongClickLabel = onLongClickLabel,
        ).semantics {
            if (selected != null) {
                this.selected = selected
            }
            if (stateDescription != null) {
                this.stateDescription = stateDescription
            }
            customActions =
                listOf(
                    CustomAccessibilityAction(label = onLongClickLabel) {
                        onLongClick()
                        true
                    },
                )
        }
