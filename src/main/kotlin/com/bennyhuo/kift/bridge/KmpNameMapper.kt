package com.bennyhuo.kift.bridge

/**
 * Pure naming and parameter matching helpers for Kotlin/Native <-> ObjC/Swift mapping.
 */
object KmpNameMapper {
    /**
     * Computes the Kotlin/Native and JVM facade class name for a Kotlin source filename
     * (e.g. `Utils.kt` -> `UtilsKt`, `utils.kt` -> `UtilsKt`, `123.kt` -> `_123Kt`).
     */
    fun facadeName(ktFileName: String?): String {
        if (ktFileName.isNullOrEmpty()) return ""
        var base = ktFileName
        val slash = maxOf(base.lastIndexOf('/'), base.lastIndexOf('\\'))
        if (slash >= 0) base = base.substring(slash + 1)
        if (base.endsWith(".kt")) base = base.removeSuffix(".kt")
        else if (base.endsWith(".kts")) base = base.removeSuffix(".kts")
        if (base.isEmpty()) return "Kt"

        val sb = StringBuilder(base.length + 3)
        for (i in base.indices) {
            val c = base[i]
            when {
                c == '$' -> sb.append('_')
                i == 0 && Character.isLetter(c) -> sb.append(Character.toUpperCase(c))
                Character.isLetterOrDigit(c) || c == '_' -> sb.append(c)
                else -> sb.append('_')
            }
        }
        if (Character.isDigit(sb[0])) {
            sb.insert(0, '_')
        }
        sb.append("Kt")
        return sb.toString()
    }

    /**
     * Generates candidate Kotlin declaration/facade names for a Swift/ObjC identifier,
     * including prefix-stripped variants for KMP frameworks with custom `baseName` prefixes.
     */
    fun candidateKotlinNames(externalName: String?, prefixes: Collection<String>?): List<String> {
        if (externalName.isNullOrEmpty()) return emptyList()
        val candidates = linkedSetOf(externalName)
        if (prefixes != null) {
            for (prefix in prefixes) {
                if (prefix.isEmpty()) continue
                if (externalName.startsWith(prefix) && externalName.length > prefix.length) {
                    candidates.add(externalName.substring(prefix.length))
                }
            }
        }
        return candidates.toList()
    }

    /**
     * Matches Swift call argument labels against Kotlin function parameters,
     * accounting for default parameters, varargs, and trailing `completionHandler` for suspend functions.
     */
    fun acceptsCallLabels(
        paramNames: List<String>?,
        hasDefault: List<Boolean>?,
        isVararg: List<Boolean>?,
        swiftLabels: List<String>?
    ): Boolean {
        if (paramNames == null || swiftLabels == null) return false
        if (matchExact(paramNames, hasDefault, isVararg, swiftLabels)) return true
        if (swiftLabels.isNotEmpty() && swiftLabels.last() == "completionHandler" && swiftLabels.size - 1 <= paramNames.size) {
            return matchExact(paramNames, hasDefault, isVararg, swiftLabels.subList(0, swiftLabels.size - 1))
        }
        return false
    }

    private fun matchExact(
        paramNames: List<String>,
        hasDefault: List<Boolean>?,
        isVararg: List<Boolean>?,
        labels: List<String>
    ): Boolean {
        var reachable = BooleanArray(labels.size + 1)
        reachable[0] = true
        for (p in paramNames.indices) {
            val param = paramNames[p]
            val optional = hasDefault != null && p < hasDefault.size && hasDefault[p]
            val variadic = isVararg != null && p < isVararg.size && isVararg[p]
            val next = BooleanArray(reachable.size)
            for (i in reachable.indices) {
                if (!reachable[i]) continue
                if (optional || variadic) next[i] = true
                if (i < labels.size && (param == labels[i] || labels[i] == "_")) {
                    var consumed = i + 1
                    next[consumed] = true
                    if (variadic) {
                        while (consumed < labels.size && labels[consumed] == "_") {
                            next[++consumed] = true
                        }
                    }
                }
            }
            reachable = next
        }
        return reachable[labels.size]
    }
}
