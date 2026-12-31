package com.clashflux.android.ui.components

import android.annotation.SuppressLint
import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.os.Build
import android.os.PersistableBundle
import android.widget.Toast

internal const val EXTRA_IS_SENSITIVE_COMPAT = "android.content.extra.IS_SENSITIVE"

@SuppressLint("InlinedApi")
internal fun sensitiveClipExtraKey(sdkInt: Int = Build.VERSION.SDK_INT): String =
    if (sdkInt >= Build.VERSION_CODES.TIRAMISU) {
        ClipDescription.EXTRA_IS_SENSITIVE
    } else {
        EXTRA_IS_SENSITIVE_COMPAT
    }

fun readClipboardText(context: Context): String {
    val clip = context.getSystemService(ClipboardManager::class.java)?.primaryClip ?: return ""
    if (clip.itemCount <= 0) return ""
    return clip
        .getItemAt(0)
        .coerceToText(context)
        ?.toString()
        .orEmpty()
}

fun copyToClipboard(
    context: Context,
    label: String,
    text: String,
    toastMessage: String? = null,
    isSensitive: Boolean = false,
) {
    val cm = context.getSystemService(ClipboardManager::class.java) ?: return
    val clip = ClipData.newPlainText(label, text)
    if (isSensitive) {
        clip.description.extras =
            PersistableBundle().apply {
                putBoolean(sensitiveClipExtraKey(), true)
            }
    }
    cm.setPrimaryClip(clip)
    if (!toastMessage.isNullOrBlank()) {
        Toast.makeText(context, toastMessage, Toast.LENGTH_SHORT).show()
    }
}
