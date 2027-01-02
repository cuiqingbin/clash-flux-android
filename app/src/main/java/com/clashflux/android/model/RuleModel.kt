package com.clashflux.android.model

import kotlinx.serialization.Serializable
import java.util.concurrent.atomic.AtomicLong

@Serializable
data class ClashRule(
    val id: String = nextRuleId(),
    val type: String, // DOMAIN, DOMAIN-SUFFIX, DOMAIN-KEYWORD, IP-CIDR, IP-CIDR6, GEOIP, GEOSITE, PROCESS-NAME, AND, OR, NOT, MATCH
    val payload: String = "", // e.g. challenges.cloudflare.com, 192.168.0.0/16, CN, ((DOMAIN,a.com),(NETWORK,tcp))
    val policy: String, // e.g. DIRECT, REJECT, 🚀 节点选择
    val noResolve: Boolean = false,
    val isCustom: Boolean = false,
    val extraFlags: List<String> = emptyList(),
) {
    fun toRuleLine(): String {
        val customMarker = if (isCustom) " # custom" else ""
        val ruleExpr =
            if (type.equals("MATCH", ignoreCase = true)) {
                "MATCH,$policy"
            } else if (extraFlags.isEmpty()) {
                if (noResolve) {
                    "$type,$payload,$policy,no-resolve"
                } else {
                    "$type,$payload,$policy"
                }
            } else {
                val dedupedFlags = ArrayList<String>(extraFlags.size)
                for (i in extraFlags.indices) {
                    val trimmed = extraFlags[i].trim()
                    if (trimmed.isEmpty() || trimmed.equals("no-resolve", ignoreCase = true)) continue
                    if (!containsIgnoreCase(dedupedFlags, trimmed)) {
                        dedupedFlags.add(trimmed)
                    }
                }
                buildString {
                    append(type)
                    append(',')
                    append(payload)
                    append(',')
                    append(policy)
                    for (i in dedupedFlags.indices) {
                        append(',')
                        append(dedupedFlags[i])
                    }
                    if (noResolve) {
                        append(",no-resolve")
                    }
                }
            }
        val escaped = ruleExpr.replace("'", "''")
        return "  - '$escaped'$customMarker"
    }

    companion object {
        // 进程内无锁单调计数器，替代热循环中的 SecureRandom UUID 分配
        private val nextIdCounter = AtomicLong(0L)

        internal fun nextRuleId(): String = nextIdCounter.incrementAndGet().toString()

        private fun containsIgnoreCase(
            list: List<String>,
            candidate: String,
        ): Boolean {
            for (i in list.indices) {
                if (list[i].equals(candidate, ignoreCase = true)) return true
            }
            return false
        }

        private fun stripControlChars(s: String): String {
            for (i in s.indices) {
                val c = s[i]
                if (c < ' ' && c != '\t') {
                    val sb = StringBuilder(s.length)
                    sb.append(s, 0, i)
                    for (j in i + 1 until s.length) {
                        val cj = s[j]
                        if (cj >= ' ' || cj == '\t') {
                            sb.append(cj)
                        }
                    }
                    return sb.toString()
                }
            }
            return s
        }

        private fun stripInlineComment(line: String): Pair<String, Boolean> {
            var inSingle = false
            var inDouble = false
            for (i in line.indices) {
                val c = line[i]
                when {
                    c == '\'' && !inDouble -> {
                        inSingle = !inSingle
                    }

                    c == '"' && !inSingle -> {
                        inDouble = !inDouble
                    }

                    c == '#' && !inSingle && !inDouble -> {
                        val comment = line.substring(i)
                        return line.substring(0, i) to comment.contains("custom", ignoreCase = true)
                    }
                }
            }
            return line to false
        }

        private fun unquoteOuter(value: String): String {
            val trimmed = value.trim()
            if (trimmed.length >= 2) {
                if (trimmed.startsWith("'") && trimmed.endsWith("'")) {
                    return trimmed.substring(1, trimmed.length - 1).replace("''", "'").trim()
                }
                if (trimmed.startsWith("\"") && trimmed.endsWith("\"")) {
                    return trimmed.substring(1, trimmed.length - 1).trim()
                }
            }
            return trimmed
        }

        /**
         * Split on top-level commas only so compound rules like AND,((DOMAIN,a), (NETWORK,tcp)),PROXY keep their payload intact.
         */
        private fun splitTopLevelCommas(input: String): List<String> {
            val parts = ArrayList<String>(4)
            val current = StringBuilder()
            var parenDepth = 0
            var inSingle = false
            var inDouble = false
            for (c in input) {
                when {
                    c == '\'' && !inDouble -> {
                        inSingle = !inSingle
                        current.append(c)
                    }

                    c == '"' && !inSingle -> {
                        inDouble = !inDouble
                        current.append(c)
                    }

                    !inSingle && !inDouble && c == '(' -> {
                        parenDepth++
                        current.append(c)
                    }

                    !inSingle && !inDouble && c == ')' -> {
                        if (parenDepth > 0) parenDepth--
                        current.append(c)
                    }

                    !inSingle && !inDouble && parenDepth == 0 && c == ',' -> {
                        parts.add(unquoteOuter(current.toString()))
                        current.clear()
                    }

                    else -> {
                        current.append(c)
                    }
                }
            }
            if (current.isNotEmpty()) {
                parts.add(unquoteOuter(current.toString()))
            }
            return parts
        }

        fun fromLine(
            rawLine: String,
            generateId: Boolean = true,
        ): ClashRule? {
            val sanitized = stripControlChars(rawLine)
            val (beforeComment, isCustom) = stripInlineComment(sanitized)
            var cleanLine = beforeComment.trim()
            if (cleanLine.isEmpty()) return null
            if (cleanLine.startsWith("-")) {
                cleanLine = cleanLine.removePrefix("-").trim()
            }
            if (cleanLine.isEmpty()) return null
            cleanLine = unquoteOuter(cleanLine)

            val parts = splitTopLevelCommas(cleanLine)
            if (parts.size >= 2) {
                val type = parts[0].uppercase()
                val ruleId = if (generateId) nextRuleId() else ""
                if (type == "MATCH") {
                    return ClashRule(
                        id = ruleId,
                        type = "MATCH",
                        payload = "",
                        policy = parts[1],
                        isCustom = isCustom,
                    )
                } else if (parts.size == 3) {
                    return ClashRule(
                        id = ruleId,
                        type = type,
                        payload = parts[1],
                        policy = parts[2],
                        noResolve = false,
                        isCustom = isCustom,
                        extraFlags = emptyList(),
                    )
                } else if (parts.size > 3) {
                    var hasNoResolve = false
                    var extraFlags: MutableList<String>? = null
                    for (i in 3 until parts.size) {
                        val trimmedFlag = parts[i].trim()
                        if (trimmedFlag.isEmpty()) continue
                        if (trimmedFlag.equals("no-resolve", ignoreCase = true)) {
                            hasNoResolve = true
                        } else {
                            val list = extraFlags
                            if (list == null) {
                                extraFlags = ArrayList<String>(parts.size - i).apply { add(trimmedFlag) }
                            } else if (!containsIgnoreCase(list, trimmedFlag)) {
                                list.add(trimmedFlag)
                            }
                        }
                    }
                    return ClashRule(
                        id = ruleId,
                        type = type,
                        payload = parts[1],
                        policy = parts[2],
                        noResolve = hasNoResolve,
                        isCustom = isCustom,
                        extraFlags = extraFlags ?: emptyList(),
                    )
                }
            }
            return null
        }
    }
}
