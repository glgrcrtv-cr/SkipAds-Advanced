package com.vindroid.skipads.nativecore

import android.util.Log
import com.vindroid.skipads.data.model.FilterRuleType
import com.vindroid.skipads.data.model.MatchResult
import com.vindroid.skipads.data.model.ParsedFilterRule
import com.vindroid.skipads.data.model.SkipAction

/**
 * Bridge to the Rust core (`native/`, libskipads_core.so): filter parser/matcher and DNS filter
 * packet engine. If the library cannot be loaded (e.g. a 32-bit device) [available] is false and
 * callers keep using the original Kotlin implementation, so behaviour is the same either way.
 */
object NativeCore {
    private const val TAG = "SkipAds.Native"

    val available: Boolean by lazy {
        try {
            System.loadLibrary("skipads_core")
            val version = nativeVersion()
            Log.d(TAG, "native core loaded: $version")
            version != null
        } catch (t: Throwable) {
            Log.w(TAG, "native core unavailable, using Kotlin fallback: ${t.message}")
            false
        }
    }

    @JvmStatic external fun nativeVersion(): String?
    @JvmStatic external fun nativeParseLine(line: String): Array<String>?
    @JvmStatic external fun nativeRulesCreate(lines: Array<String>): Long
    @JvmStatic external fun nativeRulesFree(handle: Long)
    @JvmStatic external fun nativeMatch(handle: Long, text: String, pkg: String): Array<String>?
    @JvmStatic external fun nativeDnsCreate(rulesHandle: Long): Long
    @JvmStatic external fun nativeDnsRuleCount(handle: Long): Int
    @JvmStatic external fun nativeDnsFree(handle: Long)
    @JvmStatic external fun nativeDnsProcess(handle: Long, packet: ByteArray, length: Int): ByteArray?
    @JvmStatic external fun nativeBuildReply(srcIp: ByteArray, srcPort: Int, payload: ByteArray, length: Int): ByteArray?

    fun parseLine(line: String): ParsedFilterRule? {
        val f = nativeParseLine(line) ?: return null
        if (f.size < 11) return null
        val type = runCatching { FilterRuleType.valueOf(f[1]) }.getOrNull() ?: return null
        return ParsedFilterRule(
            raw = f[0],
            type = type,
            pattern = f[2],
            packages = f[3].split('\n').filter { it.isNotEmpty() }.toSet(),
            action = SkipAction.fromId(f[4]),
            actionExplicit = f[5] == "1",
            caseSensitive = f[6] == "1",
            isImportant = f[7] == "1",
            errorMessage = f[8].ifEmpty { null },
            networkAllow = f[9] == "1",
            dnsScope = f[10] == "1"
        )
    }

    // The matcher works on a native copy of the rule list; it is rebuilt only when the list changes.
    private var cachedRules: List<ParsedFilterRule>? = null
    private var cachedHandle = 0L

    @Synchronized
    private fun handleFor(rules: List<ParsedFilterRule>): Long {
        if (rules !== cachedRules) {
            val old = cachedHandle
            cachedHandle = nativeRulesCreate(rules.map { it.raw }.toTypedArray())
            cachedRules = rules
            if (old != 0L) nativeRulesFree(old)
        }
        return cachedHandle
    }

    fun matchText(rules: List<ParsedFilterRule>, text: String, pkg: String): MatchResult {
        val start = System.nanoTime()
        val handle = handleFor(rules)
        val f = if (handle != 0L) nativeMatch(handle, text, pkg) else null
        val elapsed = (System.nanoTime() - start) / 1000L
        if (f == null || f.size < 6) return MatchResult(matched = false, elapsedMicros = elapsed)
        return MatchResult(
            matched = f[0] == "1",
            ruleLabel = f[1],
            source = f[2],
            action = SkipAction.fromId(f[3]),
            actionExplicit = f[4] == "1",
            blockedByException = f[5] == "1",
            elapsedMicros = elapsed
        )
    }

    /** Native DNS blocklist for [rules]; returns 0 when it cannot be built. */
    fun buildDnsBlocklist(rules: List<ParsedFilterRule>): Long {
        val rulesHandle = nativeRulesCreate(rules.map { it.raw }.toTypedArray())
        if (rulesHandle == 0L) return 0L
        return try {
            nativeDnsCreate(rulesHandle)
        } finally {
            nativeRulesFree(rulesHandle)
        }
    }
}
