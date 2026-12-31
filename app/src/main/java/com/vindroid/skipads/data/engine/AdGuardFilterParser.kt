package com.vindroid.skipads.data.engine

import com.vindroid.skipads.data.model.FilterRuleType
import com.vindroid.skipads.data.model.MatchResult
import com.vindroid.skipads.data.model.ParsedFilterRule
import com.vindroid.skipads.data.model.SkipAction
import com.vindroid.skipads.nativecore.NativeCore
import java.util.regex.PatternSyntaxException

/**
 * Parser and ReDoS-safe matcher for AdGuard / uBlock style filter rules,
 * cosmetic UI selectors, exception rules (@@), network domain markers (||domain^),
 * and regex rules (/pattern/i) with optional $app= / $action= modifiers.
 */
object AdGuardFilterParser {

    const val MAX_REGEX_LENGTH = 180
    const val MAX_RULES_LIMIT = 2000
    const val MAX_INPUT_SAMPLE_LENGTH = 512

    // Detects common catastrophic backtracking patterns before compiling untrusted regexes.
    private val NESTED_QUANTIFIER_REGEX = Regex(
        """\((?:[^()\\]|\\.)*(?:[+*]|\{\d+,\d*\})(?:[^()\\]|\\.)*\)\s*(?:[+*]|\{\d+,\d*\})"""
    )
    private val BACKREF_REGEX = Regex("""\\[1-9]""")
    private val UNBOUNDED_ALT_QUANTIFIER_REGEX = Regex(
        """\((?:[^()\\]|\\.)*\|(?:[^()\\]|\\.)*\)\s*(?:[+*]|\{\d{2,})"""
    )
    private val DOMAIN_RULE_REGEX = Regex("""^\|\|([a-zA-Z0-9.*-]+)\^?$""")
    private val HOSTS_LINE_REGEX = Regex("""^(?:0\.0\.0\.0|127\.0\.0\.1|::1?)\s+([A-Za-z0-9._-]+)(?:\s+#.*)?$""")
    private val BARE_DOMAIN_REGEX = Regex("""^[a-zA-Z0-9][a-zA-Z0-9-]*(?:\.[a-zA-Z0-9-]+)+$""")
    private val HOSTS_IGNORED = setOf("localhost", "localhost.localdomain", "local", "broadcasthost", "ip6-localhost", "ip6-loopback", "0.0.0.0")

    fun parseList(rawLines: Collection<String>): List<ParsedFilterRule> {
        return rawLines
            .asSequence()
            .take(MAX_RULES_LIMIT)
            .map { parseLine(it) }
            .filter { it.type != FilterRuleType.COMMENT }
            .toList()
    }

    fun parseTextBlock(rawText: String): List<ParsedFilterRule> {
        return parseList(rawText.lineSequence().toList())
    }

    fun parseLine(originalLine: String): ParsedFilterRule {
        if (NativeCore.available) {
            NativeCore.parseLine(originalLine)?.let { return it }
        }
        return parseLineKotlin(originalLine)
    }

    /** Original Kotlin parser, kept as the fallback when the native core cannot be loaded. */
    private fun parseLineKotlin(originalLine: String): ParsedFilterRule {
        val trimmed = originalLine.trim()
        if (trimmed.isEmpty() || trimmed.startsWith("!") || (trimmed.startsWith("#") && !trimmed.startsWith("##") && !trimmed.startsWith("#@#"))) {
            return ParsedFilterRule(raw = trimmed, type = FilterRuleType.COMMENT, pattern = "")
        }

        // hosts-file entry: "0.0.0.0 ads.example.com"
        HOSTS_LINE_REGEX.matchEntire(trimmed)?.let { m ->
            val host = m.groupValues[1].lowercase()
            if (host in HOSTS_IGNORED || !BARE_DOMAIN_REGEX.matches(host)) {
                return ParsedFilterRule(raw = trimmed, type = FilterRuleType.COMMENT, pattern = "")
            }
            return ParsedFilterRule(raw = trimmed, type = FilterRuleType.NETWORK_DOMAIN, pattern = host)
        }

        var working = trimmed
        var isException = false

        // Exception prefix (@@)
        if (working.startsWith("@@")) {
            isException = true
            working = working.removePrefix("@@").trim()
        }

        // Split optional modifiers after unescaped '$'
        val (bodyPart, modifierPart) = splitModifiers(working)
        val modifiers = parseModifiers(modifierPart)

        val scopedPackages = modifiers.packages.toMutableSet()
        var ruleBody = bodyPart.trim()

        // Handle AdGuard/uBlock cosmetic syntax: [pkg1,pkg2]##pattern or [pkg]#@#pattern
        val cosmeticExceptionIndex = ruleBody.indexOf("#@#")
        val cosmeticIndex = ruleBody.indexOf("##")
        when {
            cosmeticExceptionIndex >= 0 -> {
                isException = true
                val targetPrefix = ruleBody.substring(0, cosmeticExceptionIndex).trim()
                if (targetPrefix.isNotEmpty()) {
                    targetPrefix.split(",").map { it.trim().lowercase() }.filter { it.isNotEmpty() }.forEach {
                        scopedPackages.add(it)
                    }
                }
                ruleBody = ruleBody.substring(cosmeticExceptionIndex + 3).trim()
            }
            cosmeticIndex >= 0 -> {
                val targetPrefix = ruleBody.substring(0, cosmeticIndex).trim()
                if (targetPrefix.isNotEmpty()) {
                    targetPrefix.split(",").map { it.trim().lowercase() }.filter { it.isNotEmpty() }.forEach {
                        scopedPackages.add(it)
                    }
                }
                ruleBody = ruleBody.substring(cosmeticIndex + 2).trim()
            }
        }

        if (ruleBody.isEmpty()) {
            return ParsedFilterRule(
                raw = trimmed,
                type = FilterRuleType.INVALID,
                pattern = "",
                errorMessage = "Patrón vacío"
            )
        }

        // Network domain rule (||example.com^) — parsed accurately and flagged as network-only
        if (DOMAIN_RULE_REGEX.matches(ruleBody)) {
            val domain = ruleBody.removePrefix("||").removeSuffix("^").trim()
            return ParsedFilterRule(
                raw = trimmed,
                type = FilterRuleType.NETWORK_DOMAIN,
                pattern = domain.lowercase(),
                packages = scopedPackages,
                action = modifiers.action,
                actionExplicit = modifiers.actionExplicit,
                isImportant = modifiers.isImportant,
                networkAllow = isException
            )
        }

        // Bare host name ("ads.example.com" or "@@ads.example.com") is a DNS rule, not UI text.
        if (scopedPackages.isEmpty() && BARE_DOMAIN_REGEX.matches(ruleBody)) {
            return ParsedFilterRule(
                raw = trimmed,
                type = FilterRuleType.NETWORK_DOMAIN,
                pattern = ruleBody.lowercase(),
                isImportant = modifiers.isImportant,
                networkAllow = isException
            )
        }

        // Regex rule: /pattern/ or /pattern/i
        val regexMatch = parseRegexLiteral(ruleBody)
        if (regexMatch != null) {
            val (patternBody, inlineIgnoreCase) = regexMatch
            val safetyError = validateRegexSafety(patternBody)
            if (safetyError != null) {
                return ParsedFilterRule(
                    raw = trimmed,
                    type = FilterRuleType.INVALID,
                    pattern = patternBody,
                    errorMessage = safetyError
                )
            }
            val options = mutableSetOf<RegexOption>()
            if (inlineIgnoreCase || !modifiers.caseSensitive) {
                options.add(RegexOption.IGNORE_CASE)
            }
            return try {
                val compiled = Regex(patternBody, options)
                ParsedFilterRule(
                    raw = trimmed,
                    type = if (isException) FilterRuleType.EXCEPTION else FilterRuleType.REGEX,
                    pattern = patternBody,
                    packages = scopedPackages,
                    action = modifiers.action,
                actionExplicit = modifiers.actionExplicit,
                    caseSensitive = modifiers.caseSensitive && !inlineIgnoreCase,
                    isImportant = modifiers.isImportant,
                    compiledRegex = compiled,
                    dnsScope = modifiers.dns
                )
            } catch (e: PatternSyntaxException) {
                ParsedFilterRule(
                    raw = trimmed,
                    type = FilterRuleType.INVALID,
                    pattern = patternBody,
                    errorMessage = "Sintaxis regex inválida: ${e.description ?: "error"}"
                )
            }
        }

        // Plain keyword / cosmetic text rule
        return ParsedFilterRule(
            raw = trimmed,
            type = if (isException) FilterRuleType.EXCEPTION else FilterRuleType.TEXT,
            pattern = ruleBody,
            packages = scopedPackages,
            action = modifiers.action,
                actionExplicit = modifiers.actionExplicit,
            caseSensitive = modifiers.caseSensitive,
            isImportant = modifiers.isImportant
        )
    }

    fun matchText(
        rules: List<ParsedFilterRule>,
        candidateText: String,
        packageName: String
    ): MatchResult {
        if (NativeCore.available) {
            return NativeCore.matchText(rules, candidateText, packageName)
        }
        return matchTextKotlin(rules, candidateText, packageName)
    }

    private fun matchTextKotlin(
        rules: List<ParsedFilterRule>,
        candidateText: String,
        packageName: String
    ): MatchResult {
        val startNanos = System.nanoTime()
        if (candidateText.isBlank()) {
            return MatchResult(matched = false, elapsedMicros = (System.nanoTime() - startNanos) / 1000L)
        }
        val safeText = if (candidateText.length > MAX_INPUT_SAMPLE_LENGTH) {
            candidateText.substring(0, MAX_INPUT_SAMPLE_LENGTH)
        } else {
            candidateText
        }
        val pkgLower = packageName.trim().lowercase()

        // 1. Evaluate exception rules (@@ / #@\#) first unless overridden by $important
        val exceptionHit = rules.firstOrNull { rule ->
            rule.type == FilterRuleType.EXCEPTION &&
                matchesPackage(rule, pkgLower) &&
                matchesPattern(rule, safeText)
        }

        // 2. Evaluate active UI rules ($important rules override non-important exceptions)
        val orderedActive = rules.filter {
            (it.type == FilterRuleType.REGEX || it.type == FilterRuleType.TEXT) &&
                matchesPackage(it, pkgLower)
        }.sortedByDescending { it.isImportant }

        for (rule in orderedActive) {
            if (matchesPattern(rule, safeText)) {
                if (exceptionHit != null && !rule.isImportant) {
                    return MatchResult(
                        matched = false,
                        ruleLabel = exceptionHit.raw,
                        source = "Excepción @@",
                        blockedByException = true,
                        elapsedMicros = (System.nanoTime() - startNanos) / 1000L
                    )
                }
                return MatchResult(
                    matched = true,
                    ruleLabel = rule.raw,
                    source = if (rule.type == FilterRuleType.REGEX) "Filtro Regex" else "Filtro AdGuard",
                    action = rule.action,
                    actionExplicit = rule.actionExplicit,
                    elapsedMicros = (System.nanoTime() - startNanos) / 1000L
                )
            }
        }

        return MatchResult(matched = false, elapsedMicros = (System.nanoTime() - startNanos) / 1000L)
    }

    private fun matchesPackage(rule: ParsedFilterRule, pkgLower: String): Boolean {
        if (rule.packages.isEmpty()) return true
        if (pkgLower.isEmpty()) return false
        return rule.packages.any { rulePkg ->
            pkgLower == rulePkg || (rulePkg.endsWith(".*") && pkgLower.startsWith(rulePkg.removeSuffix("*")))
        }
    }

    private fun matchesPattern(rule: ParsedFilterRule, text: String): Boolean {
        return if (rule.compiledRegex != null) {
            rule.compiledRegex.containsMatchIn(text)
        } else {
            text.contains(rule.pattern, ignoreCase = !rule.caseSensitive)
        }
    }

    private fun validateRegexSafety(pattern: String): String? {
        if (pattern.isEmpty()) return "Regex vacía"
        if (pattern.length > MAX_REGEX_LENGTH) return "Regex demasiado larga (máx. $MAX_REGEX_LENGTH caracteres)"
        if (BACKREF_REGEX.containsMatchIn(pattern)) return "No se permiten backreferences (riesgo ReDoS)"
        if (NESTED_QUANTIFIER_REGEX.containsMatchIn(pattern)) return "Cuantificadores anidados inseguros (riesgo ReDoS)"
        if (UNBOUNDED_ALT_QUANTIFIER_REGEX.containsMatchIn(pattern)) return "Alternación con cuantificador riesgoso (riesgo ReDoS)"
        return null
    }

    private fun parseRegexLiteral(body: String): Pair<String, Boolean>? {
        if (!body.startsWith("/") || body.length < 2) return null
        val ignoreCaseSuffix = body.endsWith("/i")
        val plainSuffix = body.endsWith("/") && !ignoreCaseSuffix
        return when {
            ignoreCaseSuffix && body.length > 3 -> body.substring(1, body.length - 2) to true
            plainSuffix && body.length > 2 -> body.substring(1, body.length - 1) to false
            else -> null
        }
    }

    private fun splitModifiers(input: String): Pair<String, String> {
        var insideRegex = false
        var escaped = false
        for (i in input.indices) {
            val ch = input[i]
            if (escaped) {
                escaped = false
                continue
            }
            if (ch == '\\') {
                escaped = true
                continue
            }
            if (ch == '/') {
                if (insideRegex) {
                    insideRegex = false
                } else {
                    val isRegexStart = i == 0 ||
                        (i >= 2 && input.substring(i - 2, i) == "##") ||
                        (i >= 3 && input.substring(i - 3, i) == "#@#")
                    if (isRegexStart) {
                        insideRegex = true
                    }
                }
            } else if (ch == '$' && !insideRegex) {
                return input.substring(0, i) to input.substring(i + 1)
            }
        }
        return input to ""
    }

    private data class Modifiers(
        val packages: Set<String> = emptySet(),
        val action: SkipAction = SkipAction.CLICK,
        val actionExplicit: Boolean = false,
        val caseSensitive: Boolean = false,
        val isImportant: Boolean = false,
        val dns: Boolean = false
    )

    private fun parseModifiers(modStr: String): Modifiers {
        if (modStr.isBlank()) return Modifiers()
        val pkgs = mutableSetOf<String>()
        var action = SkipAction.CLICK
        var actionExplicit = false
        var caseSensitive = false
        var important = false
        var dns = false

        modStr.split(",").map { it.trim() }.filter { it.isNotEmpty() }.forEach { token ->
            when {
                token.startsWith("app=", ignoreCase = true) || token.startsWith("domain=", ignoreCase = true) -> {
                    val value = token.substringAfter("=")
                    value.split("|").map { it.trim().lowercase() }.filter { it.isNotEmpty() }.forEach {
                        pkgs.add(it)
                    }
                }
                token.startsWith("action=", ignoreCase = true) -> {
                    action = SkipAction.fromId(token.substringAfter("="))
                    actionExplicit = true
                }
                token.equals("match-case", ignoreCase = true) || token.equals("case", ignoreCase = true) -> {
                    caseSensitive = true
                }
                token.equals("important", ignoreCase = true) -> {
                    important = true
                }
                token.equals("dns", ignoreCase = true) -> {
                    dns = true
                }
            }
        }

        return Modifiers(
            packages = pkgs,
            action = action,
            actionExplicit = actionExplicit,
            caseSensitive = caseSensitive,
            isImportant = important,
            dns = dns
        )
    }

    /**
     * Curated starter AdGuard/uBlock-compatible rule pack for mobile UI ad skipping
     * (loaded only when the user explicitly requests it).
     */
    val STARTER_PACK_LINES: List<String> = listOf(
        "! SkipAds Advanced — Pack base compatible AdGuard / uBlock",
        "/^(saltar|omitir)(\\s+(anuncio|publicidad))?$/i\$action=click",
        "/^(skip)(\\s+ad(s)?)?$/i\$action=click",
        "/^(patrocinado|publicidad|sponsored)\$/i\$app=com.facebook.katana|com.instagram.android,action=close",
        "/^(anuncio|patrocinado|sponsored)\$/i\$app=com.google.android.googlequicksearchbox,action=close",
        "/(skip\\s+ad|saltar\\s+anuncio|omitir\\s+anuncio)/i\$app=com.google.android.youtube,action=click",
        "@@/(skip\\s+intro|saltar\\s+intro|omitir\\s+intro)/i",
        "! Regla de red (referencia — requiere DNS privado/VPN para bloqueo DNS)",
        "||doubleclick.net^"
    )
}
