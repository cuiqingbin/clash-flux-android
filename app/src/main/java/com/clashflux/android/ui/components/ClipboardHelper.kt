package com.clashflux.android.ui.components

import android.annotation.SuppressLint
import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.os.Build
import android.os.PersistableBundle
import android.util.Log
import android.widget.Toast
import kotlinx.coroutines.CancellationException

private const val CLIPBOARD_TAG = "ClipboardHelper"
internal const val EXTRA_IS_SENSITIVE_COMPAT = "android.content.extra.IS_SENSITIVE"
internal const val CLIPBOARD_COPY_FAILED_MESSAGE = "复制失败，内容可能过大或剪贴板不可用"

@SuppressLint("InlinedApi")
internal fun sensitiveClipExtraKey(sdkInt: Int = Build.VERSION.SDK_INT): String =
    if (sdkInt >= Build.VERSION_CODES.TIRAMISU) {
        ClipDescription.EXTRA_IS_SENSITIVE
    } else {
        EXTRA_IS_SENSITIVE_COMPAT
    }

internal fun readClipboardTextSafely(
    readText: () -> String?,
    onError: (RuntimeException) -> Unit = {},
): String =
    try {
        readText().orEmpty()
    } catch (e: CancellationException) {
        throw e
    } catch (e: SecurityException) {
        onError(e)
        ""
    } catch (e: RuntimeException) {
        onError(e)
        ""
    }

internal fun writeClipboardSafely(
    writeClip: () -> Unit,
    onSuccess: () -> Unit = {},
    onError: (RuntimeException) -> Unit = {},
): Boolean =
    try {
        writeClip()
        onSuccess()
        true
    } catch (e: CancellationException) {
        throw e
    } catch (e: SecurityException) {
        onError(e)
        false
    } catch (e: RuntimeException) {
        onError(e)
        false
    }

fun readClipboardText(context: Context): String =
    readClipboardTextSafely(
        readText = {
            val clip = context.getSystemService(ClipboardManager::class.java)?.primaryClip ?: return@readClipboardTextSafely ""
            if (clip.itemCount <= 0) return@readClipboardTextSafely ""
            clip
                .getItemAt(0)
                .coerceToText(context)
                ?.toString()
                .orEmpty()
        },
        onError = { error ->
            runCatching { Log.w(CLIPBOARD_TAG, "读取剪贴板内容失败", error) }
        },
    )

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
    writeClipboardSafely(
        writeClip = { cm.setPrimaryClip(clip) },
        onSuccess = {
            if (!toastMessage.isNullOrBlank()) {
                runCatching { Toast.makeText(context, toastMessage, Toast.LENGTH_SHORT).show() }
            }
        },
        onError = { error ->
            runCatching { Log.e(CLIPBOARD_TAG, "写入剪贴板失败", error) }
            runCatching { Toast.makeText(context, CLIPBOARD_COPY_FAILED_MESSAGE, Toast.LENGTH_SHORT).show() }
        },
    )
}
