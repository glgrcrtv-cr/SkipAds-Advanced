package com.vindroid.skipads.data.model

enum class SkipAction(val id: String, val label: String) {
    CLICK("click", "Toque"),
    BACK("back", "Atrás"),
    SCROLL_NEXT("scroll", "Deslizar"),
    CLOSE_AD("close", "Cerrar anuncio"),
    DISMISS("dismiss", "Ocultar");

    companion object {
        fun fromId(value: String?): SkipAction = when (value?.lowercase()?.trim()) {
            "back" -> BACK
            "scroll", "scroll_next", "swipe" -> SCROLL_NEXT
            "close", "close_ad", "sequence" -> CLOSE_AD
            "dismiss", "hide" -> DISMISS
            else -> CLICK
        }
    }
}

enum class TouchEngineMode(val id: String, val label: String, val description: String) {
    AUTO("auto", "Automático", "Usa Shizuku si está activo; si no, Accesibilidad."),
    SHIZUKU("shizuku", "Solo Shizuku", "Inyección directa por Binder de baja latencia."),
    ACCESSIBILITY("accessibility", "Accesibilidad", "Gestos nativos de Android sin Shizuku.");

    companion object {
        fun fromId(value: String?): TouchEngineMode =
            entries.firstOrNull { it.id.equals(value, ignoreCase = true) } ?: AUTO
    }
}

enum class ShizukuState {
    READY,
    PERMISSION_REQUIRED,
    UNAVAILABLE
}

enum class FilterRuleType(val label: String) {
    TEXT("Texto"),
    REGEX("Regex"),
    EXCEPTION("Excepción @@"),
    NETWORK_DOMAIN("Dominio (red)"),
    COMMENT("Comentario"),
    INVALID("Inválida")
}

data class ParsedFilterRule(
    val raw: String,
    val type: FilterRuleType,
    val pattern: String,
    val packages: Set<String> = emptySet(),
    val action: SkipAction = SkipAction.CLICK,
    // True only when the rule text itself carried an explicit $action= modifier.
    // When false, evaluateCandidate() may override `action` with the target
    // app's preset default instead of silently forcing CLICK.
    val actionExplicit: Boolean = false,
    val caseSensitive: Boolean = false,
    val isImportant: Boolean = false,
    val errorMessage: String? = null,
    val compiledRegex: Regex? = null,
    // NETWORK_DOMAIN only: true for @@||domain^ (allow-list entry for the DNS filter).
    val networkAllow: Boolean = false,
    // REGEX only: true when the rule carries the $dns modifier (apply to DNS host names).
    val dnsScope: Boolean = false
) {
    val isActiveUiRule: Boolean
        get() = type == FilterRuleType.TEXT || type == FilterRuleType.REGEX || type == FilterRuleType.EXCEPTION
}

data class LegacyCustomRule(
    val keyword: String,
    val className: String,
    val action: SkipAction
)

data class LegacyAppRule(
    val packageName: String,
    val type: String,
    val customRules: List<LegacyCustomRule> = emptyList()
)

data class AppPreset(
    val id: String,
    val displayName: String,
    val packageNames: Set<String>,
    val description: String,
    val defaultAction: SkipAction,
    val keywords: List<String>,
    val regexPatterns: List<String>,
    val enabled: Boolean = true
)

data class MatchResult(
    val matched: Boolean,
    val ruleLabel: String = "",
    val source: String = "",
    val action: SkipAction = SkipAction.CLICK,
    val actionExplicit: Boolean = false,
    val blockedByException: Boolean = false,
    val elapsedMicros: Long = 0L
)

data class SkipEventLog(
    val id: Long,
    val timestampMs: Long,
    val packageName: String,
    val matchedText: String,
    val ruleSource: String,
    val action: SkipAction,
    val engineUsed: String
)

data class EngineSettings(
    val touchMode: TouchEngineMode = TouchEngineMode.AUTO,
    val retryDelayMs: Long = 80L,
    val maxRetries: Int = 8,
    val cooldownMs: Long = 600L,
    val gestureDurationMs: Long = 70L,
    val scrollSwipeEnabled: Boolean = true,
    val closeSequenceEnabled: Boolean = false,
    val closeLogOverlay: Boolean = false,
    val adCoverEnabled: Boolean = true,
    val adCoverEffect: String = "blur"
)
