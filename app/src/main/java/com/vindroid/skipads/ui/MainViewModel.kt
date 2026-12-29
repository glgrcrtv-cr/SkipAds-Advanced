package com.vindroid.skipads.ui

import android.app.Application
import android.content.ComponentName
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import android.text.TextUtils
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.vindroid.skipads.Constants
import com.vindroid.skipads.data.engine.RuleRepository
import com.vindroid.skipads.data.model.AppPreset
import com.vindroid.skipads.data.model.EngineSettings
import com.vindroid.skipads.data.model.FilterRuleType
import com.vindroid.skipads.data.model.LegacyAppRule
import com.vindroid.skipads.data.model.MatchResult
import com.vindroid.skipads.data.model.ParsedFilterRule
import com.vindroid.skipads.data.model.ShizukuState
import com.vindroid.skipads.data.model.SkipEventLog
import com.vindroid.skipads.data.model.TouchEngineMode
import com.vindroid.skipads.data.shizuku.ShizukuController
import com.vindroid.skipads.service.SkipAdsService
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

class MainViewModel(application: Application) : AndroidViewModel(application) {

    private val repository = RuleRepository.getInstance(application)

    val presets: StateFlow<List<AppPreset>> = repository.presets
    val legacyRules: StateFlow<List<LegacyAppRule>> = repository.legacyRules
    val customFilters: StateFlow<List<ParsedFilterRule>> = repository.customFilters
    val settings: StateFlow<EngineSettings> = repository.settings
    val skipLogs: StateFlow<List<SkipEventLog>> = repository.skipLogs
    val totalSkips: StateFlow<Int> = repository.totalSkips
    val lastConfigSource: StateFlow<String> = repository.lastConfigSource
    val serviceConnected: StateFlow<Boolean> = repository.serviceConnected
    val shizukuState: StateFlow<ShizukuState> = ShizukuController.state
    val shizukuUid: StateFlow<Int?> = ShizukuController.shizukuUid

    private val _accessibilityEnabled = MutableStateFlow(false)
    val accessibilityEnabled: StateFlow<Boolean> = _accessibilityEnabled.asStateFlow()

    private val _statusBanner = MutableStateFlow<String?>(null)
    val statusBanner: StateFlow<String?> = _statusBanner.asStateFlow()

    private val _testResult = MutableStateFlow<MatchResult?>(null)
    val testResult: StateFlow<MatchResult?> = _testResult.asStateFlow()

    init {
        refreshSystemStates()
    }

    fun refreshSystemStates() {
        _accessibilityEnabled.value = isAccessibilityServiceEnabled()
        ShizukuController.refreshState()
    }

    fun requestShizukuPermission() {
        ShizukuController.requestPermission()
    }

    fun togglePreset(presetId: String, enabled: Boolean) {
        repository.togglePreset(presetId, enabled)
        notifyServiceRulesUpdated()
    }

    fun updateTouchMode(mode: TouchEngineMode) {
        repository.updateSettings { it.copy(touchMode = mode) }
        notifyServiceRulesUpdated()
    }

    fun updateSettings(transform: (EngineSettings) -> EngineSettings) {
        repository.updateSettings(transform)
        notifyServiceRulesUpdated()
    }

    fun addCustomFilter(rawLine: String): ParsedFilterRule {
        val result = repository.addCustomFilterLine(rawLine)
        when (result.type) {
            FilterRuleType.INVALID -> _statusBanner.value = result.errorMessage ?: "Regla inválida"
            FilterRuleType.COMMENT -> _statusBanner.value = "Los comentarios (!) no se guardan como regla activa."
            FilterRuleType.NETWORK_DOMAIN -> {
                _statusBanner.value = "Dominio guardado (solo referencia de red; requiere DNS privado/VPN)."
                notifyServiceRulesUpdated()
            }
            else -> {
                _statusBanner.value = "Regla ${result.type.label} añadida."
                notifyServiceRulesUpdated()
            }
        }
        return result
    }

    fun removeCustomFilter(rawLine: String) {
        repository.removeCustomFilterLine(rawLine)
        notifyServiceRulesUpdated()
    }

    fun loadStarterFilterPack() {
        val added = repository.loadStarterFilterPack()
        _statusBanner.value = if (added > 0) {
            "Se cargaron $added reglas AdGuard/Regex base."
        } else {
            "El pack base ya estaba cargado."
        }
        notifyServiceRulesUpdated()
    }

    fun importFile(uri: Uri) {
        repository.importFromUri(uri)
            .onSuccess { message ->
                _statusBanner.value = message
                notifyServiceRulesUpdated()
            }
            .onFailure { error ->
                _statusBanner.value = "Error al importar: ${error.message ?: "archivo inválido"}"
            }
    }

    fun importFromUrl(urlString: String) {
        if (urlString.isBlank()) return
        viewModelScope.launch {
            repository.importFromUrl(urlString)
                .onSuccess { message ->
                    _statusBanner.value = message
                    notifyServiceRulesUpdated()
                }
                .onFailure { error ->
                    _statusBanner.value = "Error al importar desde URL: ${error.message ?: "fallo de red"}"
                }
        }
    }

    fun testRuleMatch(sampleText: String, packageName: String) {
        _testResult.value = repository.evaluateCandidate(sampleText, packageName)
    }

    fun clearLogs() {
        repository.clearLogs()
        _statusBanner.value = "Registro de actividad limpiado."
    }

    fun clearCustomFilters() {
        repository.clearCustomFilters()
        _statusBanner.value = "Filtros personalizados eliminados."
        notifyServiceRulesUpdated()
    }

    fun resetSettings() {
        repository.resetSettings()
        _statusBanner.value = "Ajustes del motor restablecidos."
        notifyServiceRulesUpdated()
    }

    fun clearBanner() {
        _statusBanner.value = null
    }

    private fun notifyServiceRulesUpdated() {
        val ctx = getApplication<Application>()
        ctx.sendBroadcast(Intent(Constants.ACTION_RULE_UPDATE).setPackage(ctx.packageName))
    }

    private fun isAccessibilityServiceEnabled(): Boolean {
        val ctx = getApplication<Application>()
        val expectedComponent = ComponentName(ctx, SkipAdsService::class.java).flattenToString()
        val enabledServices = Settings.Secure.getString(
            ctx.contentResolver,
            Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
        ) ?: return false
        val splitter = TextUtils.SimpleStringSplitter(':')
        splitter.setString(enabledServices)
        while (splitter.hasNext()) {
            if (splitter.next().equals(expectedComponent, ignoreCase = true)) {
                return true
            }
        }
        return false
    }
}
