package com.vindroid.skipads.data.engine

import android.content.Context
import android.content.SharedPreferences
import android.net.Uri
import android.util.Log
import com.vindroid.skipads.data.model.AppPreset
import com.vindroid.skipads.data.model.EngineSettings
import com.vindroid.skipads.data.model.LegacyAppRule
import com.vindroid.skipads.data.model.LegacyCustomRule
import com.vindroid.skipads.data.model.MatchResult
import com.vindroid.skipads.data.model.ParsedFilterRule
import com.vindroid.skipads.data.model.SkipAction
import com.vindroid.skipads.data.model.SkipEventLog
import com.vindroid.skipads.data.model.TouchEngineMode
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader

class RuleRepository private constructor(context: Context) {

    private val appContext = context.applicationContext
    private val prefs: SharedPreferences =
        appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private val _presets = MutableStateFlow(loadPresets())
    val presets: StateFlow<List<AppPreset>> = _presets.asStateFlow()

    private val _legacyRules = MutableStateFlow(loadLegacyRules())
    val legacyRules: StateFlow<List<LegacyAppRule>> = _legacyRules.asStateFlow()

    private val _customFilters = MutableStateFlow(loadCustomFilters())
    val customFilters: StateFlow<List<ParsedFilterRule>> = _customFilters.asStateFlow()

    private val _settings = MutableStateFlow(loadSettings())
    val settings: StateFlow<EngineSettings> = _settings.asStateFlow()

    private val _skipLogs = MutableStateFlow(loadLogs())
    val skipLogs: StateFlow<List<SkipEventLog>> = _skipLogs.asStateFlow()

    private val _totalSkips = MutableStateFlow(prefs.getInt(KEY_TOTAL_SKIPS, 0))
    val totalSkips: StateFlow<Int> = _totalSkips.asStateFlow()

    private val _lastConfigSource = MutableStateFlow(prefs.getString(KEY_LAST_SOURCE, "") ?: "")
    val lastConfigSource: StateFlow<String> = _lastConfigSource.asStateFlow()

    private val _serviceConnected = MutableStateFlow(false)
    val serviceConnected: StateFlow<Boolean> = _serviceConnected.asStateFlow()

    private var compiledPresetRegexCache: Map<String, List<Regex>> = compilePresetRegexes(_presets.value)

    fun setServiceConnected(connected: Boolean) {
        _serviceConnected.value = connected
    }

    fun getManagedPackages(): Set<String> {
        val pkgs = mutableSetOf<String>()
        _presets.value.filter { it.enabled }.forEach { pkgs.addAll(it.packageNames) }
        _legacyRules.value.forEach { pkgs.add(it.packageName.lowercase()) }
        _customFilters.value.filter { it.isActiveUiRule }.forEach { rule ->
            pkgs.addAll(rule.packages)
        }
        return pkgs
    }

    fun hasGlobalFilterRules(): Boolean {
        return _customFilters.value.any { it.isActiveUiRule && it.packages.isEmpty() }
    }

    fun togglePreset(presetId: String, enabled: Boolean) {
        val updated = _presets.value.map {
            if (it.id == presetId) it.copy(enabled = enabled) else it
        }
        _presets.value = updated
        compiledPresetRegexCache = compilePresetRegexes(updated)
        val disabledIds = updated.filterNot { it.enabled }.map { it.id }.toSet()
        prefs.edit().putStringSet(KEY_DISABLED_PRESETS, disabledIds).apply()
    }

    fun updateSettings(transform: (EngineSettings) -> EngineSettings) {
        val updated = transform(_settings.value)
        _settings.value = updated
        prefs.edit()
            .putString(KEY_TOUCH_MODE, updated.touchMode.id)
            .putLong(KEY_RETRY_DELAY, updated.retryDelayMs)
            .putInt(KEY_MAX_RETRIES, updated.maxRetries)
            .putLong(KEY_COOLDOWN, updated.cooldownMs)
            .putLong(KEY_GESTURE_DURATION, updated.gestureDurationMs)
            .putBoolean(KEY_SCROLL_SWIPE, updated.scrollSwipeEnabled)
            .putBoolean(KEY_CLOSE_SEQUENCE, updated.closeSequenceEnabled)
            .putBoolean(KEY_CLOSE_LOG_OVERLAY, updated.closeLogOverlay)
            .putBoolean(KEY_AD_COVER, updated.adCoverEnabled)
            .putString(KEY_AD_COVER_EFFECT, updated.adCoverEffect)
            .apply()
    }

    fun addCustomFilterLine(line: String): ParsedFilterRule {
        val parsed = AdGuardFilterParser.parseLine(line)
        if (parsed.type != com.vindroid.skipads.data.model.FilterRuleType.COMMENT &&
            parsed.type != com.vindroid.skipads.data.model.FilterRuleType.INVALID
        ) {
            val currentRaw = _customFilters.value.map { it.raw }.toMutableList()
            if (!currentRaw.contains(parsed.raw)) {
                currentRaw.add(0, parsed.raw)
                saveCustomFilterLines(currentRaw.take(AdGuardFilterParser.MAX_RULES_LIMIT))
            }
        }
        return parsed
    }

    fun removeCustomFilterLine(raw: String) {
        val updated = _customFilters.value.filterNot { it.raw == raw }.map { it.raw }
        saveCustomFilterLines(updated)
    }

    fun loadStarterFilterPack(): Int {
        val existing = _customFilters.value.map { it.raw }.toMutableList()
        var added = 0
        AdGuardFilterParser.STARTER_PACK_LINES.forEach { line ->
            val parsed = AdGuardFilterParser.parseLine(line)
            if (parsed.type != com.vindroid.skipads.data.model.FilterRuleType.COMMENT &&
                parsed.type != com.vindroid.skipads.data.model.FilterRuleType.INVALID &&
                !existing.contains(parsed.raw)
            ) {
                existing.add(parsed.raw)
                added++
            }
        }
        saveCustomFilterLines(existing.take(AdGuardFilterParser.MAX_RULES_LIMIT))
        _lastConfigSource.value = "Pack base AdGuard/Regex"
        prefs.edit().putString(KEY_LAST_SOURCE, _lastConfigSource.value).apply()
        return added
    }

    fun clearCustomFilters() {
        saveCustomFilterLines(emptyList())
    }

    fun importFromUri(uri: Uri): Result<String> {
        return try {
            val content = readBoundedText(uri, MAX_IMPORT_BYTES)
            mergeImportedContent(content, uri.lastPathSegment ?: "Lista AdGuard")
        } catch (e: Exception) {
            Log.e(TAG, "Error importing file", e)
            Result.failure(e)
        }
    }

    /**
     * Fetches a plain-text AdGuard/uBlock/Regex rule list (e.g. a raw.githubusercontent.com
     * URL) over HTTPS and merges it with the existing custom filters, same as importFromUri.
     * Runs on Dispatchers.IO; call from a coroutine (e.g. viewModelScope.launch).
     */
    suspend fun importFromUrl(urlString: String): Result<String> = withContext(Dispatchers.IO) {
        try {
            val trimmedUrl = urlString.trim()
            val url = runCatching { java.net.URL(trimmedUrl) }.getOrNull()
                ?: return@withContext Result.failure(IllegalArgumentException("URL inválida."))
            if (!url.protocol.equals("https", ignoreCase = true)) {
                return@withContext Result.failure(IllegalArgumentException("Solo se permiten URLs https://"))
            }
            val connection = (url.openConnection() as java.net.HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 10_000
                readTimeout = 15_000
                instanceFollowRedirects = true
                setRequestProperty("User-Agent", "SkipAds-Advanced")
                setRequestProperty("Accept", "text/plain, */*;q=0.8")
            }
            try {
                val code = connection.responseCode
                if (code !in 200..299) {
                    return@withContext Result.failure(java.io.IOException("El servidor respondió HTTP $code"))
                }
                val content = readBoundedText(connection.inputStream, MAX_IMPORT_BYTES)
                val label = url.host ?: trimmedUrl
                mergeImportedContent(content, label)
            } finally {
                connection.disconnect()
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error importing from URL", e)
            Result.failure(e)
        }
    }

    private fun mergeImportedContent(content: String, sourceLabel: String): Result<String> {
        val trimmed = content.trim()
        if (trimmed.isEmpty()) {
            return Result.failure(IllegalArgumentException("El contenido está vacío."))
        }
        return if (trimmed.startsWith("[")) {
            val parsedLegacy = parseLegacyJson(trimmed)
            prefs.edit()
                .putString(KEY_LEGACY_JSON, trimmed)
                .putString(KEY_LAST_SOURCE, sourceLabel)
                .apply()
            _legacyRules.value = parsedLegacy
            _lastConfigSource.value = sourceLabel
            Result.success("Se importaron ${parsedLegacy.size} reglas JSON clásicas.")
        } else {
            val lines = trimmed.lineSequence()
                .take(AdGuardFilterParser.MAX_RULES_LIMIT)
                .toList()
            val parsed = AdGuardFilterParser.parseList(lines)
            val validLines = parsed
                .filter { it.type != com.vindroid.skipads.data.model.FilterRuleType.INVALID }
                .map { it.raw }
            val merged = (validLines + _customFilters.value.map { it.raw })
                .distinct()
                .take(AdGuardFilterParser.MAX_RULES_LIMIT)
            saveCustomFilterLines(merged)
            _lastConfigSource.value = sourceLabel
            prefs.edit().putString(KEY_LAST_SOURCE, sourceLabel).apply()
            val invalidCount = parsed.count { it.type == com.vindroid.skipads.data.model.FilterRuleType.INVALID }
            Result.success("Importadas ${validLines.size} reglas AdGuard/Regex ($invalidCount omitidas) desde $sourceLabel.")
        }
    }

    fun evaluateCandidate(text: String, packageName: String, className: String = ""): MatchResult {
        val startNanos = System.nanoTime()
        if (text.isBlank()) return MatchResult(matched = false)
        val pkgLower = packageName.lowercase().trim()
        val clsLower = className.lowercase().trim()

        // 1. User AdGuard / uBlock / Regex filters (highest priority so @@ exceptions work everywhere)
        val filterMatch = AdGuardFilterParser.matchText(_customFilters.value, text, pkgLower)
        if (filterMatch.blockedByException) {
            return filterMatch
        }
        if (filterMatch.matched) {
            // A custom rule with no explicit $action= defaults to CLICK in the parser.
            // That must not silently shadow a preset's SCROLL_NEXT (e.g. Facebook/Instagram
            // Reels) just because the same text also matched a user hide/cosmetic rule.
            if (!filterMatch.actionExplicit) {
                val preset = _presets.value.firstOrNull { it.enabled && it.packageNames.contains(pkgLower) }
                if (preset != null) {
                    val isHideKeyword = text.contains("Ocultar", true) || text.contains("Hide", true)
                    val resolvedAction = if (isHideKeyword) SkipAction.CLICK else preset.defaultAction
                    return filterMatch.copy(action = resolvedAction)
                }
            }
            return filterMatch
        }

        // 2. Legacy SkipAds JSON rules
        val legacyRule = _legacyRules.value.firstOrNull { it.packageName.equals(pkgLower, ignoreCase = true) }
        if (legacyRule != null) {
            if (legacyRule.type == "default") {
                if (text.contains(DEFAULT_KEYWORD, ignoreCase = true)) {
                    return MatchResult(
                        matched = true,
                        ruleLabel = DEFAULT_KEYWORD,
                        source = "JSON clásico",
                        action = SkipAction.CLICK,
                        elapsedMicros = (System.nanoTime() - startNanos) / 1000L
                    )
                }
            } else {
                legacyRule.customRules.firstOrNull { rule ->
                    (rule.className.isEmpty() || clsLower == rule.className.lowercase()) &&
                        text.contains(rule.keyword, ignoreCase = true)
                }?.let { hit ->
                    return MatchResult(
                        matched = true,
                        ruleLabel = hit.keyword,
                        source = "JSON clásico",
                        action = hit.action,
                        elapsedMicros = (System.nanoTime() - startNanos) / 1000L
                    )
                }
            }
        }

        // 3. Built-in presets (YouTube, Instagram, Facebook, Google Discover)
        val preset = _presets.value.firstOrNull { it.enabled && it.packageNames.contains(pkgLower) }
        if (preset != null) {
            val regexes = compiledPresetRegexCache[preset.id].orEmpty()
            regexes.firstOrNull { it.containsMatchIn(text.trim()) }?.let { matchedRegex ->
                val resolvedAction = when {
                    text.contains("Ocultar", true) || text.contains("Hide", true) -> SkipAction.CLICK
                    // YouTube's default is the skip-button click; sponsored cards need the close sequence.
                    preset.id == BuiltInPresets.ID_YOUTUBE && SPONSORED_LABEL.matches(text.trim()) -> SkipAction.CLOSE_AD
                    else -> preset.defaultAction
                }
                return MatchResult(
                    matched = true,
                    ruleLabel = matchedRegex.pattern,
                    source = "Preset ${preset.displayName}",
                    action = resolvedAction,
                    elapsedMicros = (System.nanoTime() - startNanos) / 1000L
                )
            }
            // Keyword must be (almost) the whole text: "anuncios" inside a settings label is not an ad.
            preset.keywords.firstOrNull { kw -> text.contains(kw, ignoreCase = true) && text.trim().length <= kw.length + 4 }?.let { kw ->
                val resolvedAction = if (kw.equals("Ocultar anuncio", true) || kw.equals("Hide ad", true)) {
                    SkipAction.CLICK
                } else {
                    preset.defaultAction
                }
                return MatchResult(
                    matched = true,
                    ruleLabel = kw,
                    source = "Preset ${preset.displayName}",
                    action = resolvedAction,
                    elapsedMicros = (System.nanoTime() - startNanos) / 1000L
                )
            }
        }

        return MatchResult(
            matched = false,
            elapsedMicros = (System.nanoTime() - startNanos) / 1000L
        )
    }

    fun recordSkipEvent(
        packageName: String,
        matchedText: String,
        ruleSource: String,
        action: SkipAction,
        engineUsed: String
    ) {
        val nextCount = _totalSkips.value + 1
        _totalSkips.value = nextCount
        val entry = SkipEventLog(
            id = System.nanoTime(),
            timestampMs = System.currentTimeMillis(),
            packageName = packageName,
            matchedText = matchedText.take(60),
            ruleSource = ruleSource,
            action = action,
            engineUsed = engineUsed
        )
        val updatedLogs = (listOf(entry) + _skipLogs.value).take(MAX_LOGS)
        _skipLogs.value = updatedLogs
        prefs.edit()
            .putInt(KEY_TOTAL_SKIPS, nextCount)
            .putString(KEY_LOGS_JSON, serializeLogs(updatedLogs))
            .apply()
    }

    fun clearLogs() {
        _skipLogs.value = emptyList()
        prefs.edit().remove(KEY_LOGS_JSON).apply()
    }

    fun resetSettings() {
        val defaults = EngineSettings()
        _settings.value = defaults
        prefs.edit()
            .putString(KEY_TOUCH_MODE, defaults.touchMode.id)
            .putLong(KEY_RETRY_DELAY, defaults.retryDelayMs)
            .putInt(KEY_MAX_RETRIES, defaults.maxRetries)
            .putLong(KEY_COOLDOWN, defaults.cooldownMs)
            .putLong(KEY_GESTURE_DURATION, defaults.gestureDurationMs)
            .putBoolean(KEY_SCROLL_SWIPE, defaults.scrollSwipeEnabled)
            .putBoolean(KEY_CLOSE_SEQUENCE, defaults.closeSequenceEnabled)
            .putBoolean(KEY_CLOSE_LOG_OVERLAY, defaults.closeLogOverlay)
            .putBoolean(KEY_AD_COVER, defaults.adCoverEnabled)
            .putString(KEY_AD_COVER_EFFECT, defaults.adCoverEffect)
            .apply()
    }

    private fun saveCustomFilterLines(lines: List<String>) {
        val parsed = AdGuardFilterParser.parseList(lines)
        _customFilters.value = parsed
        val array = JSONArray()
        lines.forEach { array.put(it) }
        prefs.edit().putString(KEY_CUSTOM_FILTERS, array.toString()).apply()
    }

    private fun loadPresets(): List<AppPreset> {
        val disabled = prefs.getStringSet(KEY_DISABLED_PRESETS, emptySet()) ?: emptySet()
        return BuiltInPresets.defaultPresets.map { preset ->
            preset.copy(enabled = !disabled.contains(preset.id))
        }
    }

    private fun compilePresetRegexes(presets: List<AppPreset>): Map<String, List<Regex>> {
        return presets.associate { preset ->
            preset.id to preset.regexPatterns.mapNotNull { pattern ->
                runCatching { Regex(pattern, RegexOption.IGNORE_CASE) }.getOrNull()
            }
        }
    }

    private fun loadLegacyRules(): List<LegacyAppRule> {
        val raw = prefs.getString(KEY_LEGACY_JSON, "").orEmpty()
        return if (raw.isBlank()) emptyList() else runCatching { parseLegacyJson(raw) }.getOrDefault(emptyList())
    }

    private fun parseLegacyJson(rawJson: String): List<LegacyAppRule> {
        val arr = JSONArray(rawJson)
        val result = mutableListOf<LegacyAppRule>()
        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i) ?: continue
            val pkg = obj.optString("package", "").trim().lowercase()
            if (pkg.isEmpty()) continue
            val type = obj.optString("rule", "default").lowercase()
            val customs = mutableListOf<LegacyCustomRule>()
            if (type == "custom") {
                val customArr = obj.optJSONArray("custom_rules") ?: JSONArray()
                for (j in 0 until customArr.length()) {
                    val c = customArr.optJSONObject(j) ?: continue
                    val kw = c.optString("keyword", DEFAULT_KEYWORD)
                    val cls = c.optString("class", "")
                    val act = SkipAction.fromId(c.optString("action", "click"))
                    customs.add(LegacyCustomRule(kw, cls, act))
                }
            }
            result.add(LegacyAppRule(pkg, type, customs))
        }
        return result
    }

    private fun loadCustomFilters(): List<ParsedFilterRule> {
        val raw = prefs.getString(KEY_CUSTOM_FILTERS, "").orEmpty()
        if (raw.isBlank()) return emptyList()
        return try {
            val arr = JSONArray(raw)
            val lines = buildList {
                for (i in 0 until arr.length()) {
                    add(arr.optString(i, ""))
                }
            }
            AdGuardFilterParser.parseList(lines)
        } catch (e: JSONException) {
            Log.e(TAG, "Error loading custom filters", e)
            emptyList()
        }
    }

    private fun loadSettings(): EngineSettings {
        // One-time switch to the "scroll only + blur" mode; the user can change it afterwards.
        if (!prefs.getBoolean(KEY_MODE_SCROLL_BLUR, false)) {
            prefs.edit()
                .putBoolean(KEY_CLOSE_SEQUENCE, false)
                .putBoolean(KEY_AD_COVER, true)
                .putString(KEY_AD_COVER_EFFECT, "blur")
                .putBoolean(KEY_SCROLL_SWIPE, true)
                .putBoolean(KEY_MODE_SCROLL_BLUR, true)
                .apply()
        }
        return EngineSettings(
            touchMode = TouchEngineMode.fromId(prefs.getString(KEY_TOUCH_MODE, TouchEngineMode.AUTO.id)),
            retryDelayMs = prefs.getLong(KEY_RETRY_DELAY, 80L),
            maxRetries = prefs.getInt(KEY_MAX_RETRIES, 8),
            cooldownMs = prefs.getLong(KEY_COOLDOWN, 600L),
            gestureDurationMs = prefs.getLong(KEY_GESTURE_DURATION, 70L),
            scrollSwipeEnabled = prefs.getBoolean(KEY_SCROLL_SWIPE, true),
            closeSequenceEnabled = prefs.getBoolean(KEY_CLOSE_SEQUENCE, false),
            closeLogOverlay = prefs.getBoolean(KEY_CLOSE_LOG_OVERLAY, false),
            adCoverEnabled = prefs.getBoolean(KEY_AD_COVER, true),
            adCoverEffect = prefs.getString(KEY_AD_COVER_EFFECT, "blur") ?: "blur"
        )
    }

    private fun loadLogs(): List<SkipEventLog> {
        val raw = prefs.getString(KEY_LOGS_JSON, "").orEmpty()
        if (raw.isBlank()) return emptyList()
        return try {
            val arr = JSONArray(raw)
            buildList {
                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i) ?: continue
                    add(
                        SkipEventLog(
                            id = obj.optLong("id", i.toLong()),
                            timestampMs = obj.optLong("ts", 0L),
                            packageName = obj.optString("pkg", ""),
                            matchedText = obj.optString("txt", ""),
                            ruleSource = obj.optString("src", ""),
                            action = SkipAction.fromId(obj.optString("act", "click")),
                            engineUsed = obj.optString("eng", "Accesibilidad")
                        )
                    )
                }
            }
        } catch (e: JSONException) {
            emptyList()
        }
    }

    private fun serializeLogs(logs: List<SkipEventLog>): String {
        val arr = JSONArray()
        logs.forEach { log ->
            val obj = JSONObject()
                .put("id", log.id)
                .put("ts", log.timestampMs)
                .put("pkg", log.packageName)
                .put("txt", log.matchedText)
                .put("src", log.ruleSource)
                .put("act", log.action.id)
                .put("eng", log.engineUsed)
            arr.put(obj)
        }
        return arr.toString()
    }

    private fun readBoundedText(uri: Uri, maxBytes: Int): String {
        val stream = appContext.contentResolver.openInputStream(uri)
            ?: throw IllegalStateException("No se pudo abrir el archivo seleccionado.")
        return readBoundedText(stream, maxBytes, "El archivo excede el límite permitido (2 MB).")
    }

    private fun readBoundedText(
        stream: java.io.InputStream,
        maxBytes: Int,
        limitMessage: String = "El contenido excede el límite permitido (2 MB)."
    ): String {
        stream.use { input ->
            BufferedReader(InputStreamReader(input, Charsets.UTF_8)).use { reader ->
                val sb = StringBuilder()
                val buffer = CharArray(4096)
                var totalRead = 0
                while (true) {
                    val read = reader.read(buffer)
                    if (read == -1) break
                    totalRead += read
                    if (totalRead > maxBytes) {
                        throw IllegalArgumentException(limitMessage)
                    }
                    sb.append(buffer, 0, read)
                }
                return sb.toString()
            }
        }
    }

    companion object {
        private const val TAG = "SkipAds.RuleRepository"
        private const val PREFS_NAME = "app_rules"
        private const val KEY_LEGACY_JSON = "config_data"
        private const val KEY_CUSTOM_FILTERS = "custom_filters_v2"
        private const val KEY_DISABLED_PRESETS = "disabled_presets_v2"
        private const val KEY_TOUCH_MODE = "touch_mode_v2"
        private const val KEY_RETRY_DELAY = "retry_delay_ms_v2"
        private const val KEY_MAX_RETRIES = "max_retries_v2"
        private const val KEY_COOLDOWN = "cooldown_ms_v2"
        private const val KEY_GESTURE_DURATION = "gesture_duration_ms_v2"
        private const val KEY_SCROLL_SWIPE = "scroll_swipe_v2"
        private val SPONSORED_LABEL = Regex("^(patrocinado|sponsored|publicidad)$", RegexOption.IGNORE_CASE)
        private const val KEY_CLOSE_SEQUENCE = "close_sequence_v1"
        private const val KEY_CLOSE_LOG_OVERLAY = "close_log_overlay_v1"
        private const val KEY_AD_COVER = "ad_cover_v1"
        private const val KEY_AD_COVER_EFFECT = "ad_cover_effect_v1"
        private const val KEY_MODE_SCROLL_BLUR = "mode_scroll_blur_v1"
        private const val KEY_TOTAL_SKIPS = "total_skips_v2"
        private const val KEY_LOGS_JSON = "logs_json_v2"
        private const val KEY_LAST_SOURCE = "last_source_v2"
        private const val DEFAULT_KEYWORD = "跳过"
        private const val MAX_LOGS = 40
        private const val MAX_IMPORT_BYTES = 2 * 1024 * 1024

        @Volatile
        private var instance: RuleRepository? = null

        fun getInstance(context: Context): RuleRepository {
            return instance ?: synchronized(this) {
                instance ?: RuleRepository(context).also { instance = it }
            }
        }
    }
}
