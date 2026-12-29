package com.vindroid.skipads

import android.content.Intent
import android.net.Uri
import android.net.VpnService
import android.os.Bundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.animation.Crossfade
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Apps
import androidx.compose.material.icons.outlined.FilterAlt
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material.icons.outlined.Shield
import androidx.compose.material.icons.rounded.Apps
import androidx.compose.material.icons.rounded.FilterAlt
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material.icons.rounded.Shield
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationBarItemDefaults
import androidx.compose.material3.NavigationRail
import androidx.compose.material3.NavigationRailItem
import androidx.compose.material3.NavigationRailItemDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.vindroid.skipads.data.shizuku.ShizukuController
import com.vindroid.skipads.service.DnsFilterState
import com.vindroid.skipads.service.DnsFilterVpnService
import com.vindroid.skipads.ui.MainViewModel
import com.vindroid.skipads.ui.screens.AppsScreen
import com.vindroid.skipads.ui.screens.FiltersScreen
import com.vindroid.skipads.ui.screens.SettingsScreen
import com.vindroid.skipads.ui.screens.StatusScreen
import com.vindroid.skipads.ui.theme.EmeraldPulse
import com.vindroid.skipads.ui.theme.SkipAdsTheme

private enum class AppTab(
    val route: String,
    val labelRes: Int,
    val selectedIcon: ImageVector,
    val unselectedIcon: ImageVector
) {
    STATUS("status", R.string.nav_status, Icons.Rounded.Shield, Icons.Outlined.Shield),
    APPS("apps", R.string.nav_apps, Icons.Rounded.Apps, Icons.Outlined.Apps),
    FILTERS("filters", R.string.nav_filters, Icons.Rounded.FilterAlt, Icons.Outlined.FilterAlt),
    SETTINGS("settings", R.string.nav_settings, Icons.Rounded.Settings, Icons.Outlined.Settings)
}

class MainActivity : ComponentActivity() {

    private val viewModel: MainViewModel by viewModels()

    private val openDocumentLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        if (uri != null) {
            runCatching {
                contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            viewModel.importFile(uri)
        }
    }

    private val vpnPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == RESULT_OK) {
            DnsFilterVpnService.start(this)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        ShizukuController.registerListeners()

        setContent {
            SkipAdsTheme {
                SkipAdsApp(
                    viewModel = viewModel,
                    onOpenAccessibilitySettings = ::openAccessibilitySettings,
                    onLaunchFilePicker = ::launchRuleFilePicker,
                    onToggleDns = ::toggleDnsFilter
                )
            }
        }
    }

    override fun onResume() {
        super.onResume()
        viewModel.refreshSystemStates()
    }

    private fun openAccessibilitySettings() {
        runCatching {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        }.onFailure {
            startActivity(Intent(Settings.ACTION_SETTINGS))
        }
    }

    private fun toggleDnsFilter(enable: Boolean) {
        if (!enable) {
            DnsFilterVpnService.stop(this)
            return
        }
        val consent = VpnService.prepare(this)
        if (consent != null) {
            vpnPermissionLauncher.launch(consent)
        } else {
            DnsFilterVpnService.start(this)
        }
    }

    private fun launchRuleFilePicker(mimeTypes: Array<String>) {
        openDocumentLauncher.launch(mimeTypes)
    }
}

@Composable
private fun SkipAdsApp(
    viewModel: MainViewModel,
    onOpenAccessibilitySettings: () -> Unit,
    onLaunchFilePicker: (Array<String>) -> Unit,
    onToggleDns: (Boolean) -> Unit
) {
    var selectedTab by rememberSaveable { mutableStateOf(AppTab.STATUS) }
    val snackbarHostState = remember { SnackbarHostState() }

    val accessibilityEnabled by viewModel.accessibilityEnabled.collectAsStateWithLifecycle()
    val serviceConnected by viewModel.serviceConnected.collectAsStateWithLifecycle()
    val shizukuState by viewModel.shizukuState.collectAsStateWithLifecycle()
    val shizukuUid by viewModel.shizukuUid.collectAsStateWithLifecycle()
    val presets by viewModel.presets.collectAsStateWithLifecycle()
    val legacyRules by viewModel.legacyRules.collectAsStateWithLifecycle()
    val customFilters by viewModel.customFilters.collectAsStateWithLifecycle()
    val settings by viewModel.settings.collectAsStateWithLifecycle()
    val skipLogs by viewModel.skipLogs.collectAsStateWithLifecycle()
    val totalSkips by viewModel.totalSkips.collectAsStateWithLifecycle()
    val lastConfigSource by viewModel.lastConfigSource.collectAsStateWithLifecycle()
    val testResult by viewModel.testResult.collectAsStateWithLifecycle()
    val statusBanner by viewModel.statusBanner.collectAsStateWithLifecycle()
    val dnsRunning by DnsFilterState.running.collectAsStateWithLifecycle()
    val dnsRules by DnsFilterState.ruleCount.collectAsStateWithLifecycle()
    val dnsQueries by DnsFilterState.queries.collectAsStateWithLifecycle()
    val dnsBlocked by DnsFilterState.blocked.collectAsStateWithLifecycle()
    val dnsRecent by DnsFilterState.recentBlocked.collectAsStateWithLifecycle()
    val dnsError by DnsFilterState.error.collectAsStateWithLifecycle()

    LaunchedEffect(statusBanner) {
        val message = statusBanner ?: return@LaunchedEffect
        snackbarHostState.showSnackbar(message)
        viewModel.clearBanner()
    }

    BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
        val useRail = maxWidth >= 600.dp

        Scaffold(
            contentWindowInsets = WindowInsets.safeDrawing,
            containerColor = MaterialTheme.colorScheme.background,
            snackbarHost = { SnackbarHost(hostState = snackbarHostState) },
            bottomBar = {
                if (!useRail) {
                    NavigationBar(containerColor = MaterialTheme.colorScheme.surface) {
                        AppTab.entries.forEach { tab ->
                            val selected = selectedTab == tab
                            NavigationBarItem(
                                selected = selected,
                                onClick = { selectedTab = tab },
                                modifier = Modifier.testTag("nav_${tab.route}"),
                                icon = {
                                    Icon(
                                        imageVector = if (selected) tab.selectedIcon else tab.unselectedIcon,
                                        contentDescription = stringResource(tab.labelRes)
                                    )
                                },
                                label = { Text(stringResource(tab.labelRes)) },
                                colors = NavigationBarItemDefaults.colors(
                                    selectedIconColor = EmeraldPulse,
                                    selectedTextColor = EmeraldPulse,
                                    indicatorColor = MaterialTheme.colorScheme.primaryContainer
                                )
                            )
                        }
                    }
                }
            }
        ) { innerPadding ->
            Row(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(innerPadding)
            ) {
                if (useRail) {
                    NavigationRail(
                        modifier = Modifier.fillMaxHeight(),
                        containerColor = MaterialTheme.colorScheme.surface
                    ) {
                        AppTab.entries.forEach { tab ->
                            val selected = selectedTab == tab
                            NavigationRailItem(
                                selected = selected,
                                onClick = { selectedTab = tab },
                                modifier = Modifier.testTag("nav_${tab.route}"),
                                icon = {
                                    Icon(
                                        imageVector = if (selected) tab.selectedIcon else tab.unselectedIcon,
                                        contentDescription = stringResource(tab.labelRes)
                                    )
                                },
                                label = { Text(stringResource(tab.labelRes)) },
                                colors = NavigationRailItemDefaults.colors(
                                    selectedIconColor = EmeraldPulse,
                                    selectedTextColor = EmeraldPulse,
                                    indicatorColor = MaterialTheme.colorScheme.primaryContainer
                                )
                            )
                        }
                    }
                }

                Box(
                    modifier = Modifier.fillMaxSize(),
                    contentAlignment = Alignment.TopCenter
                ) {
                    Crossfade(
                        targetState = selectedTab,
                        modifier = Modifier
                            .fillMaxSize()
                            .widthIn(max = 720.dp),
                        label = "tab_crossfade"
                    ) { tab ->
                        when (tab) {
                            AppTab.STATUS -> StatusScreen(
                                accessibilityEnabled = accessibilityEnabled,
                                serviceConnected = serviceConnected,
                                shizukuState = shizukuState,
                                shizukuUid = shizukuUid,
                                settings = settings,
                                presets = presets,
                                customFilters = customFilters,
                                totalSkips = totalSkips,
                                skipLogs = skipLogs,
                                onOpenAccessibilitySettings = onOpenAccessibilitySettings,
                                onAuthorizeShizuku = viewModel::requestShizukuPermission,
                                onRefreshStates = viewModel::refreshSystemStates,
                                onSelectTouchMode = viewModel::updateTouchMode
                            )
                            AppTab.APPS -> AppsScreen(
                                presets = presets,
                                legacyRules = legacyRules,
                                lastConfigSource = lastConfigSource,
                                onTogglePreset = viewModel::togglePreset,
                                onImportJson = {
                                    onLaunchFilePicker(arrayOf("application/json", "text/plain"))
                                }
                            )
                            AppTab.FILTERS -> FiltersScreen(
                                customFilters = customFilters,
                                testResult = testResult,
                                onAddFilter = { viewModel.addCustomFilter(it) },
                                onRemoveFilter = viewModel::removeCustomFilter,
                                onImportFilterList = {
                                    onLaunchFilePicker(arrayOf("text/plain", "application/json", "text/*"))
                                },
                                onImportFromUrl = viewModel::importFromUrl,
                                dnsRunning = dnsRunning,
                                dnsRuleCount = dnsRules,
                                dnsQueries = dnsQueries,
                                dnsBlocked = dnsBlocked,
                                dnsRecent = dnsRecent,
                                dnsError = dnsError,
                                onToggleDns = onToggleDns,
                                onLoadStarterPack = viewModel::loadStarterFilterPack,
                                onTestRule = viewModel::testRuleMatch
                            )
                            AppTab.SETTINGS -> SettingsScreen(
                                settings = settings,
                                onUpdateSettings = viewModel::updateSettings,
                                onClearLogs = viewModel::clearLogs,
                                onClearFilters = viewModel::clearCustomFilters,
                                onResetSettings = viewModel::resetSettings
                            )
                        }
                    }
                }
            }
        }
    }
}
