package com.clashflux.android.data

import com.clashflux.android.core.VlessParser
import java.net.URI

/**
 * Parses subscription HTTP headers (`Subscription-Userinfo`, `Content-Disposition`) and derives
 * human-readable profile names from raw user inputs.
 */
internal object SubscriptionHeaderParser {
    /**
     * Parses `Subscription-Userinfo` headers such as:
     * `upload=1024; download=2048; total=10737418240; expire=1790000000`
     * Normalizes [SubscriptionUserInfo.expireTimestamp] to epoch milliseconds cleanly.
     */
    internal fun parseSubscriptionUserInfo(header: String?): SubscriptionUserInfo {
        if (header.isNullOrBlank()) return SubscriptionUserInfo()
        var upload = 0L
        var download = 0L
        var total = 0L
        var expire = 0L

        header.split(";").forEach { part ->
            val eqIdx = part.indexOf('=')
            if (eqIdx > 0) {
                val key = part.substring(0, eqIdx).trim().lowercase()
                val value = part.substring(eqIdx + 1).trim().toLongOrNull() ?: 0L
                when (key) {
                    "upload" -> {
                        upload = value.coerceAtLeast(0L)
                    }

                    "download" -> {
                        download = value.coerceAtLeast(0L)
                    }

                    "total" -> {
                        total = value.coerceAtLeast(0L)
                    }

                    "expire" -> {
                        expire =
                            when {
                                value <= 0L -> 0L
                                value < 100_000_000_000L -> value * 1000L
                                else -> value
                            }
                    }
                }
            }
        }
        return SubscriptionUserInfo(
            uploadBytes = upload,
            downloadBytes = download,
            totalBytes = total,
            expireTimestamp = expire,
        )
    }

    internal fun deriveNameFromInput(rawInput: String): String {
        val clean = rawInput.trim()
        if (clean.startsWith("http://", true) || clean.startsWith("https://", true)) {
            return try {
                URI(clean).host?.takeIf { it.isNotBlank() } ?: "远程订阅"
            } catch (_: Exception) {
                "远程订阅"
            }
        }
        if (VlessParser.isNodeUri(clean)) {
            // 惰性读取首条非空节点行，避免对大批量多行粘贴内容整串拆分列表
            val firstLine = clean.lineSequence().firstOrNull { it.isNotBlank() } ?: ""
            val hashPart = firstLine.substringAfter('#', "").trim()
            if (hashPart.isNotEmpty()) {
                val decoded = VlessParser.percentDecodeUtf8(hashPart)
                if (decoded.isNotBlank()) return decoded.take(32)
            }
            return "导入节点"
        }
        return "本地配置"
    }

    internal fun parseContentDispositionName(header: String?): String? {
        if (header.isNullOrBlank()) return null
        val filenameStar =
            Regex("""filename\*\s*=\s*(?:UTF-8''|utf-8'')?([^;\r\n]+)""")
                .find(header)
                ?.groupValues
                ?.getOrNull(1)
                ?.trim()
                ?.trim('"', '\'')
        val rawName =
            filenameStar ?: Regex("""filename\s*=\s*"?([^";\r\n]+)"?""")
                .find(header)
                ?.groupValues
                ?.getOrNull(1)
                ?.trim()
        val decoded = rawName?.let { VlessParser.percentDecodeUtf8(it) }
        return decoded
            ?.removeSuffix(".yaml")
            ?.removeSuffix(".yml")
            ?.trim()
            ?.takeIf { it.isNotBlank() }
    }

    internal fun stripSingleLineControl(input: String): String = input.filter { it >= ' ' }.trim()
}
