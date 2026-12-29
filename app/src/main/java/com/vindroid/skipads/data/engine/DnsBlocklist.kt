package com.vindroid.skipads.data.engine

import com.vindroid.skipads.data.model.FilterRuleType
import com.vindroid.skipads.data.model.ParsedFilterRule

/**
 * Immutable host-name matcher built from the user's filter rules, used by the local DNS filter.
 *
 * Rules that apply:
 *  - `||example.com^`, `example.com`, hosts-file lines  -> block example.com and every sub-domain
 *  - `||ads*.example.com^`                              -> wildcard block
 *  - `@@||example.com^`, `@@example.com`                -> allow (wins over block rules)
 *  - `/regex/` with `$dns`, or any unscoped regex that escapes a dot (`\.`) -> tested against the host
 */
class DnsBlocklist private constructor(
    private val blockExact: Map<String, String>,
    private val allowExact: Set<String>,
    private val blockWildcards: List<Pair<String, Regex>>,
    private val allowWildcards: List<Regex>,
    private val regexRules: List<Pair<String, Regex>>
) {
    val ruleCount: Int = blockExact.size + blockWildcards.size + regexRules.size

    /** Returns the raw rule that blocks [rawHost], or null when the host must be resolved normally. */
    fun blockingRule(rawHost: String): String? {
        val host = rawHost.trim().trimEnd('.').lowercase()
        if (host.isEmpty() || host.length > MAX_HOST_LENGTH) return null

        // Allow-list first.
        var suffix = host
        while (true) {
            if (suffix in allowExact) return null
            val dot = suffix.indexOf('.')
            if (dot < 0) break
            suffix = suffix.substring(dot + 1)
        }
        if (allowWildcards.any { it.containsMatchIn(host) }) return null

        suffix = host
        while (true) {
            blockExact[suffix]?.let { return it }
            val dot = suffix.indexOf('.')
            if (dot < 0) break
            suffix = suffix.substring(dot + 1)
        }
        blockWildcards.firstOrNull { it.second.containsMatchIn(host) }?.let { return it.first }
        regexRules.firstOrNull { it.second.containsMatchIn(host) }?.let { return it.first }
        return null
    }

    companion object {
        private const val MAX_HOST_LENGTH = 253
        val EMPTY = DnsBlocklist(emptyMap(), emptySet(), emptyList(), emptyList(), emptyList())

        fun build(rules: List<ParsedFilterRule>): DnsBlocklist {
            val blockExact = LinkedHashMap<String, String>()
            val allowExact = HashSet<String>()
            val blockWild = ArrayList<Pair<String, Regex>>()
            val allowWild = ArrayList<Regex>()
            val regexRules = ArrayList<Pair<String, Regex>>()

            for (rule in rules) {
                when (rule.type) {
                    FilterRuleType.NETWORK_DOMAIN -> {
                        val domain = rule.pattern.lowercase().trim('.')
                        if (domain.isEmpty()) continue
                        if ('*' in domain) {
                            val body = domain.split('*').joinToString("[a-z0-9.-]*") { Regex.escape(it) }
                            val regex = Regex("(^|\\.)$body$")
                            if (rule.networkAllow) allowWild.add(regex) else blockWild.add(rule.raw to regex)
                        } else if (rule.networkAllow) {
                            allowExact.add(domain)
                        } else {
                            blockExact.putIfAbsent(domain, rule.raw)
                        }
                    }
                    FilterRuleType.REGEX -> {
                        val regex = rule.compiledRegex ?: continue
                        if (rule.packages.isNotEmpty()) continue
                        if (rule.dnsScope || rule.pattern.contains("\\.")) {
                            regexRules.add(rule.raw to regex)
                        }
                    }
                    else -> Unit
                }
            }
            return DnsBlocklist(blockExact, allowExact, blockWild, allowWild, regexRules)
        }
    }
}
